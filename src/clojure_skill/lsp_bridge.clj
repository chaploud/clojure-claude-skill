(ns clojure-skill.lsp-bridge
  "TCP bridge server wrapping clojure-lsp in LSP stdio mode.

  Architecture:
  - Starts clojure-lsp as a subprocess communicating via stdio (JSON-RPC)
  - Listens on a localhost TCP port for client queries
  - Caches textDocument/publishDiagnostics notifications, and lints a single
    queried file afresh by opening it
  - Translates simple client commands into LSP requests

  Files written:
  - .lsp/.clj-lsp-bridge.port  — TCP port number
  - .lsp/.clj-lsp-bridge.pid   — bridge process PID"
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure-skill.tmp :as tmp])
  (:import [java.io OutputStream]
           [java.net ServerSocket Socket InetAddress]
           [java.nio.charset StandardCharsets]))

(def code-version
  "Hash of this file's source, which is all the code a running bridge executes.

  A bridge outlives the clj-skill that started it, so without this an updated
  clj-skill keeps talking to a bridge still running the old code."
  (delay (some-> (io/resource "clojure_skill/lsp_bridge.clj") slurp tmp/sha1)))

;; ============================================================================
;; LSP JSON-RPC Framing
;; ============================================================================

(defn write-lsp-message
  "Write a JSON-RPC message with Content-Length header to an OutputStream."
  [^OutputStream out msg-map]
  (let [json-str (json/generate-string msg-map)
        bytes (.getBytes json-str StandardCharsets/UTF_8)
        header (str "Content-Length: " (alength bytes) "\r\n\r\n")]
    (locking out
      (.write out (.getBytes header StandardCharsets/UTF_8))
      (.write out bytes)
      (.flush out))))

(defn- read-header-line
  "Read one CRLF-terminated header line as a string, or ::eof at end of stream."
  [^java.io.InputStream in]
  (let [buf (java.io.ByteArrayOutputStream.)]
    (loop [prev -1]
      (let [b (.read in)]
        (cond
          (neg? b) (if (zero? (.size buf)) ::eof (.toString buf "US-ASCII"))
          (and (= 10 b) (= 13 prev)) (let [s (.toString buf "US-ASCII")]
                                       (subs s 0 (max 0 (dec (count s)))))
          :else (do (.write buf b) (recur b)))))))

(defn- read-body
  "Read exactly n bytes and decode them as UTF-8.

  Content-Length counts bytes, not characters. Reading through a Reader instead
  would consume the wrong amount for any message containing non-ASCII text — one
  such message desynchronises the framing and the bridge never answers again."
  [^java.io.InputStream in n]
  (let [buf (byte-array n)]
    (loop [off 0]
      (if (< off n)
        (let [read (.read in buf off (- n off))]
          (when (neg? read)
            (throw (ex-info "truncated LSP message body" {:expected n :got off})))
          (recur (+ off read)))
        (String. buf StandardCharsets/UTF_8)))))

(defn read-lsp-message
  "Read one JSON-RPC message from the LSP process's stdout.

  Returns the parsed message, ::eof when clojure-lsp closed the stream, or
  ::malformed when a message could not be read. The two failures are kept apart
  because ::eof means the server is gone for good while ::malformed is one bad
  message the reader can skip."
  [^java.io.InputStream in]
  (try
    (loop [content-length nil]
      (let [line (read-header-line in)]
        (cond
          (= ::eof line) ::eof

          (str/blank? line)
          (if content-length
            (let [body (read-body in content-length)]
              ;; Parsed in its own try: Jackson's parse error is an IOException,
              ;; so letting it reach the outer handler would report one bad
              ;; message as a dead server and stop the reader loop for good.
              (try
                (json/parse-string body true)
                (catch Exception _ ::malformed)))
            (recur nil))

          :else
          (let [[_ len-str] (re-matches #"(?i)Content-Length:\s*(\d+)" line)]
            (recur (if len-str (parse-long len-str) content-length))))))
    (catch java.io.IOException _ ::eof)
    (catch Exception _ ::malformed)))

;; ============================================================================
;; LSP Request/Response Management
;; ============================================================================

(def ^:private request-id (atom 0))

(defn next-request-id []
  (swap! request-id inc))

(def ^:private pending-requests
  "Map of request-id -> promise for pending LSP responses"
  (atom {}))

(def ^:private diagnostics-cache
  "Map of file-uri -> diagnostics vector"
  (atom {}))

(def ^:private diagnostics-waiters
  "Map of file-uri -> promise delivered by the next publishDiagnostics for it."
  (atom {}))

(def ^:private lsp-alive?
  "False once the reader loop has seen clojure-lsp close its stream.

  Without this the bridge keeps answering queries with empty results after the
  server dies, and every answer reads as \"nothing found\"."
  (atom true))

(defn make-lsp-request
  "Create an LSP JSON-RPC request map."
  [method params]
  (let [id (next-request-id)]
    {:jsonrpc "2.0"
     :id id
     :method method
     :params params}))

(defn make-lsp-notification
  "Create an LSP JSON-RPC notification map (no id)."
  [method params]
  {:jsonrpc "2.0"
   :method method
   :params params})

;; ============================================================================
;; LSP Process Management
;; ============================================================================

(defn file->uri
  "The URI clojure-lsp uses for path.

  Path.toUri rather than File.toURI: the latter writes `file:/a` where clojure-lsp
  writes `file:///a`, and diagnostics are looked up by that string."
  [path]
  (str (.toUri (fs/path path))))

(defn uri->file
  "Turn an LSP location URI into a readable path.

  A definition inside a dependency keeps both halves visible — the jar and the
  entry within it — rather than being reported as an opaque archive URI.

    file:…                -> /abs/path
    zipfile:…jar::inner   -> /abs/to.jar:inner
    jar:file:…jar!/inner  -> /abs/to.jar:inner

  Each scheme is matched without fixing the number of slashes after it, because
  clojure-lsp emits file:/// while the JDK's own jar URIs use a single slash."
  [uri]
  (cond
    (str/starts-with? uri "jar:file:")
    (-> uri (str/replace-first #"^jar:file:/*" "/") (str/replace "!/" ":"))

    (str/starts-with? uri "zipfile:")
    (-> uri (str/replace-first #"^zipfile:/*" "/") (str/replace "::" ":"))

    (str/starts-with? uri "file:")
    (str/replace-first uri #"^file:/*" "/")

    :else uri))

(defn start-lsp-process
  "Start clojure-lsp as subprocess in stdio mode.
  Returns process object."
  [project-root]
  (let [pb (ProcessBuilder. ["clojure-lsp" "--stdio"])
        _ (.directory pb (io/file project-root))
        env (.environment pb)]
    ;; Don't inherit the parent's CLASSPATH: clojure-lsp resolves its own.
    (.remove env "CLASSPATH")
    ;; clojure-lsp's stderr goes to ours rather than to a pipe nobody drains —
    ;; a full pipe buffer would deadlock the subprocess.
    (.redirectError pb java.lang.ProcessBuilder$Redirect/INHERIT)
    (.start pb)))

(defn initialize-lsp
  "Send initialize and initialized to clojure-lsp.
  Returns the initialize response."
  [lsp-out lsp-in project-root]
  (let [init-req (make-lsp-request
                  "initialize"
                  {:processId (.pid (java.lang.ProcessHandle/current))
                   :rootUri (file->uri project-root)
                   :capabilities
                   {:textDocument
                    {:publishDiagnostics {:relatedInformation true}
                     :hover {:contentFormat ["markdown" "plaintext"]}
                     :definition {:linkSupport true}
                     :references {}}}})
        id (:id init-req)]
    (write-lsp-message lsp-out init-req)
    ;; Read messages until we get the initialize response
    (loop []
      (let [msg (read-lsp-message lsp-in)]
        (cond
          (= ::eof msg) (throw (ex-info "clojure-lsp exited during initialize" {}))
          (= ::malformed msg) (recur)

          ;; Got our response
          (= (:id msg) id)
          (do
            ;; Send initialized notification
            (write-lsp-message lsp-out (make-lsp-notification "initialized" {}))
            msg)

          ;; Cache diagnostics that arrive during init
          (= (:method msg) "textDocument/publishDiagnostics")
          (let [uri (get-in msg [:params :uri])
                diags (get-in msg [:params :diagnostics])]
            (swap! diagnostics-cache assoc uri diags)
            (recur))

          :else (recur))))))

;; ============================================================================
;; LSP Message Router (reads from LSP process)
;; ============================================================================

(defn start-lsp-reader-loop
  "Background thread that reads messages from clojure-lsp and routes them:
  - Responses (with :id) -> deliver to pending-requests promise
  - Diagnostics notifications -> cache
  - Other notifications -> ignore"
  [lsp-in]
  (future
    (try
      (loop []
        (let [msg (read-lsp-message lsp-in)]
          (cond
            (= ::eof msg) (reset! lsp-alive? false)

            ;; one unreadable message is survivable; keep reading
            (= ::malformed msg) (recur)

            :else
            (do
              (cond
                (:id msg)
                (when-let [p (get @pending-requests (:id msg))]
                  (deliver p msg)
                  (swap! pending-requests dissoc (:id msg)))

                (= (:method msg) "textDocument/publishDiagnostics")
                (let [{:keys [uri diagnostics]} (:params msg)]
                  (swap! diagnostics-cache assoc uri diagnostics)
                  (when-let [p (get @diagnostics-waiters uri)]
                    (deliver p diagnostics)))

                :else nil)
              (recur)))))
      (catch Exception _
        (reset! lsp-alive? false)))))

(defn send-lsp-request!
  "Send a request to clojure-lsp and wait for its response.

  Throws rather than returning nil on failure: a timeout, a dead server or a
  JSON-RPC error would otherwise be indistinguishable from an empty result, and
  the caller would report \"no references\" for a query that never ran."
  [lsp-out method params & {:keys [timeout-ms] :or {timeout-ms 30000}}]
  (when-not @lsp-alive?
    (throw (ex-info "clojure-lsp is no longer running; restart the bridge with `clj-skill lsp stop` then retry"
                    {:method method})))
  (let [req (make-lsp-request method params)
        id (:id req)
        p (promise)]
    (swap! pending-requests assoc id p)
    (write-lsp-message lsp-out req)
    (let [result (deref p timeout-ms ::timeout)]
      (swap! pending-requests dissoc id)
      (cond
        (= result ::timeout)
        (throw (ex-info (format "clojure-lsp did not answer %s within %dms — restart it with `clj-skill lsp stop` and retry"
                                method timeout-ms)
                        {:method method}))

        (:error result)
        (throw (ex-info (format "clojure-lsp rejected %s: %s" method
                                (get-in result [:error :message] "unknown error"))
                        {:method method}))

        :else result))))

;; ============================================================================
;; Client Command Handlers
;; ============================================================================

(defn- lint-file!
  "Diagnostics for file as it is on disk now.

  The file is opened in clojure-lsp and its fresh publishDiagnostics awaited,
  because the cache holds what clojure-lsp saw at startup: the bridge does not
  watch files, so a file edited since would be reported with its old, possibly
  empty, diagnostics."
  [lsp-out file & {:keys [timeout-ms] :or {timeout-ms 30000}}]
  (when-not @lsp-alive?
    (throw (ex-info "clojure-lsp is no longer running; restart the bridge with `clj-skill lsp stop` then retry"
                    {:file file})))
  (let [uri (file->uri file)
        p (promise)]
    (swap! diagnostics-waiters assoc uri p)
    (try
      (write-lsp-message lsp-out (make-lsp-notification
                                  "textDocument/didOpen"
                                  {:textDocument {:uri uri :languageId "clojure"
                                                  :version 1 :text (slurp file)}}))
      (let [result (deref p timeout-ms ::timeout)]
        (when (= ::timeout result)
          (throw (ex-info (format "clojure-lsp published no diagnostics for %s within %dms" file timeout-ms)
                          {:file file})))
        result)
      (finally
        (swap! diagnostics-waiters dissoc uri)
        (write-lsp-message lsp-out (make-lsp-notification
                                    "textDocument/didClose"
                                    {:textDocument {:uri uri}}))))))

(defn handle-diagnostics
  "Diagnostics for one file, linted as it is now, or every cached one."
  [lsp-out {:keys [file]}]
  (if file
    {:diagnostics (lint-file! lsp-out file)
     :file file}
    {:diagnostics @diagnostics-cache}))

(defn- position-params
  "LSP params for a request at file/line/col.

  Clients speak 1-based line and column, as editors and ripgrep do; LSP counts
  from zero."
  [file line col]
  {:textDocument {:uri (file->uri file)}
   :position {:line (dec line) :character (dec col)}})

(defn- location->result
  "An LSP Location as a 1-based, path-shaped map."
  [loc]
  {:file (uri->file (:uri loc))
   :line (inc (get-in loc [:range :start :line]))
   :col (inc (get-in loc [:range :start :character]))
   :end-line (inc (get-in loc [:range :end :line]))
   :end-col (inc (get-in loc [:range :end :character]))})

(defn handle-references
  "Locations that reference the symbol at the given position."
  [lsp-out {:keys [file line col]}]
  (let [resp (send-lsp-request! lsp-out "textDocument/references"
                                (assoc (position-params file line col)
                                       :context {:includeDeclaration true}))]
    {:references (mapv location->result (:result resp))}))

(defn handle-definition
  "Location the symbol at the given position is defined at."
  [lsp-out {:keys [file line col]}]
  (let [result (:result (send-lsp-request! lsp-out "textDocument/definition"
                                           (position-params file line col)))]
    ;; clojure-lsp answers with a single location or a vector of them
    {:definitions (mapv location->result (if (map? result) [result] result))}))

(defn handle-hover
  "Documentation for the symbol at the given position."
  [lsp-out {:keys [file line col]}]
  (let [resp (send-lsp-request! lsp-out "textDocument/hover"
                                (position-params file line col))]
    {:hover (get-in resp [:result :contents])}))

(defn handle-client-command
  "Dispatch a client command, reporting a failed LSP request as {:error msg}
  rather than as an empty result."
  [lsp-out {:keys [command] :as request}]
  (try
    (case command
      "status" {:status (if @lsp-alive? "running" "lsp-terminated")
                :version @code-version
                :diagnostics-count (count @diagnostics-cache)}
      "diagnostics" (handle-diagnostics lsp-out request)
      "references" (handle-references lsp-out request)
      "definition" (handle-definition lsp-out request)
      "hover" (handle-hover lsp-out request)
      "stop" {:status "stopping"}
      {:error (str "unknown command: " command)})
    (catch Exception e
      {:error (ex-message e)})))

;; ============================================================================
;; TCP Server for Client Connections
;; ============================================================================

(defn handle-client-connection
  "Handle a single client TCP connection.
  Reads JSON command, executes, writes JSON response."
  [lsp-out ^Socket client-socket]
  (try
    (with-open [in (io/reader (.getInputStream client-socket))
                out (io/writer (.getOutputStream client-socket))]
      (let [line (.readLine in)]
        (when line
          (let [request (json/parse-string line true)
                response (handle-client-command lsp-out request)]
            (.write out (json/generate-string response))
            (.write out "\n")
            (.flush out)))))
    (catch Exception e
      (try
        (with-open [out (io/writer (.getOutputStream client-socket))]
          (.write out (json/generate-string {:error (.getMessage e)}))
          (.write out "\n")
          (.flush out))
        (catch Exception _ nil)))
    (finally
      (.close client-socket))))

(defn start-tcp-server
  "Start TCP server listening on localhost with random port.
  Returns [server-socket port]."
  []
  (let [server (ServerSocket. 0 50 (InetAddress/getByName "127.0.0.1"))
        port (.getLocalPort server)]
    [server port]))

;; ============================================================================
;; PID/Port File Management
;; ============================================================================

(defn lsp-dir [project-root]
  (str (fs/path project-root ".lsp")))

(defn pid-file [project-root]
  (str (fs/path (lsp-dir project-root) ".clj-lsp-bridge.pid")))

(defn port-file [project-root]
  (str (fs/path (lsp-dir project-root) ".clj-lsp-bridge.port")))

(defn write-pid-port-files!
  "Write PID and port files to .lsp/ directory."
  [project-root port]
  (let [dir (lsp-dir project-root)]
    (fs/create-dirs dir)
    (spit (pid-file project-root) (str (.pid (java.lang.ProcessHandle/current))))
    (spit (port-file project-root) (str port))))

(defn cleanup-pid-port-files!
  "Remove PID and port files."
  [project-root]
  (fs/delete-if-exists (pid-file project-root))
  (fs/delete-if-exists (port-file project-root)))

(defn read-bridge-pid
  "Read bridge PID from file. Returns nil if not found."
  [project-root]
  (try
    (when (fs/exists? (pid-file project-root))
      (parse-long (str/trim (slurp (pid-file project-root)))))
    (catch Exception _ nil)))

(defn read-bridge-port
  "Read bridge port from file. Returns nil if not found."
  [project-root]
  (try
    (when (fs/exists? (port-file project-root))
      (parse-long (str/trim (slurp (port-file project-root)))))
    (catch Exception _ nil)))

;; ============================================================================
;; Bridge Stop
;; ============================================================================

(defn stop-bridge
  "Stop a running bridge by PID."
  [project-root]
  (when-let [pid (read-bridge-pid project-root)]
    (try
      (when-let [ph (java.lang.ProcessHandle/of pid)]
        (when-let [handle (.orElse ph nil)]
          (.destroy handle)
          (println (str "Stopped bridge (PID " pid ")"))))
      (catch Exception e
        (println (str "Warning: could not stop PID " pid ": " (.getMessage e)))))
    (cleanup-pid-port-files! project-root)))

;; ============================================================================
;; Cache Warm (one-shot, no TCP server)
;; ============================================================================

(defn warm-cache
  "Run a one-shot full-deps clojure-lsp stdio session to persist a
  server-reusable analysis cache, then exit.

  clojure-lsp writes .lsp/.cache/db.transit.json only during startup analysis,
  and only the server path analyses :project-and-full-dependencies — the CLI's
  `diagnostics` writes a :project-only cache the server cannot reuse. Running
  this ahead of time (at login, or after creating a worktree) is what makes the
  first bridge or editor start fast."
  [project-root]
  (let [project-root (or project-root (System/getProperty "user.dir"))
        lsp-process (start-lsp-process project-root)
        lsp-out (.getOutputStream lsp-process)
        lsp-in (.getInputStream lsp-process)]
    (println (str "Warming clojure-lsp cache for " project-root " ..."))
    ;; initialize only answers once analysis, and the cache write, are done
    (initialize-lsp lsp-out lsp-in project-root)
    ;; shutdown/exit before killing the process, so the cache is flushed
    (try
      (write-lsp-message lsp-out (make-lsp-request "shutdown" nil))
      (Thread/sleep 1000)
      (write-lsp-message lsp-out (make-lsp-notification "exit" {}))
      (catch Exception _ nil))
    (Thread/sleep 500)
    (.destroy lsp-process)
    (println "Cache warmed.")))

;; ============================================================================
;; Main Bridge Loop
;; ============================================================================

(defn run-bridge
  "Main bridge entry point. Starts clojure-lsp, TCP server, and serves clients."
  [project-root]
  (let [project-root (or project-root (System/getProperty "user.dir"))
        _ (println (str "Starting clj-lsp-bridge for " project-root))

        ;; Stop any existing bridge
        _ (stop-bridge project-root)

        ;; Start clojure-lsp subprocess
        lsp-process (start-lsp-process project-root)
        lsp-out (.getOutputStream lsp-process)
        lsp-in (.getInputStream lsp-process)

        ;; Initialize LSP protocol
        _ (println "Initializing clojure-lsp...")
        _init-resp (initialize-lsp lsp-out lsp-in project-root)
        _ (println "clojure-lsp initialized.")

        ;; Start background reader loop
        _reader-future (start-lsp-reader-loop lsp-in)

        ;; Start TCP server
        [^ServerSocket server-socket tcp-port] (start-tcp-server)
        _ (write-pid-port-files! project-root tcp-port)
        _ (println (str "Bridge listening on 127.0.0.1:" tcp-port))

        ;; Shutdown hook
        running (atom true)]

    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. (fn []
                                 (reset! running false)
                                 (try (.close server-socket) (catch Exception _ nil))
                                 (try (.destroy lsp-process) (catch Exception _ nil))
                                 (cleanup-pid-port-files! project-root))))

    ;; Accept client connections
    (try
      (while @running
        (try
          (let [client (.accept server-socket)]
            (.setSoTimeout client 10000)
            (future (handle-client-connection lsp-out client)))
          (catch java.net.SocketException _
            ;; Server socket closed during shutdown
            (reset! running false))))
      (finally
        (try (.close server-socket) (catch Exception _ nil))
        (try (.destroy lsp-process) (catch Exception _ nil))
        (cleanup-pid-port-files! project-root)))))

(defn run
  "CLI entry: `start [ROOT]`, `stop [ROOT]` or `warm [ROOT]`.

  Spawned by `clj-skill lsp` rather than invoked by hand."
  [[command root]]
  (let [root (or root (System/getProperty "user.dir"))]
    (case command
      "start" (do (run-bridge root) 0)
      "stop" (do (stop-bridge root) 0)
      "warm" (do (warm-cache root) 0)
      (do (binding [*out* *err*]
            (println (str "unknown lsp-bridge command: " command))
            (println "expected one of: start, stop, warm"))
          1))))
