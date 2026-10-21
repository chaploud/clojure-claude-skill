(ns clojure-skill.lsp-bridge
  "A long-lived process per project that keeps clojure-lsp's index warm and
  answers `clj-skill lsp` queries over a localhost port. Before each query it
  re-reads the source files changed since the last one."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure-skill.tmp :as tmp])
  (:import [java.io OutputStream]
           [java.net ServerSocket Socket InetAddress]
           [java.nio ByteBuffer]
           [java.nio.channels FileChannel]
           [java.nio.charset StandardCharsets]
           [java.nio.file StandardOpenOption]))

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
    jar:file:…jar!/inner  -> /abs/to.jar:inner"
  [uri]
  (if-let [[_ scheme path] (re-matches #"(file|zipfile|jar:file):(.*)" uri)]
    (let [decoded (.getPath (java.net.URI. (str "file:" path)))]
      (case scheme
        "file" decoded
        "zipfile" (str/replace decoded "::" ":")
        "jar:file" (str/replace decoded "!/" ":")))
    uri))

(defn start-lsp-process [project-root]
  (let [pb (ProcessBuilder. ["clojure-lsp" "--stdio"])]
    (.directory pb (io/file project-root))
    ;; clojure-lsp resolves its own classpath
    (.remove (.environment pb) "CLASSPATH")
    ;; a stderr pipe nobody drains fills up and deadlocks clojure-lsp
    (.redirectError pb java.lang.ProcessBuilder$Redirect/INHERIT)
    (.start pb)))

(defn initialize-lsp
  "Send initialize and initialized, returning once clojure-lsp has indexed the
  project."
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
    (loop []
      (let [msg (read-lsp-message lsp-in)]
        (cond
          (= ::eof msg) (throw (ex-info "clojure-lsp exited during initialize" {}))
          (= ::malformed msg) (recur)

          (= (:id msg) id)
          (do (write-lsp-message lsp-out (make-lsp-notification "initialized" {}))
              msg)

          (= (:method msg) "textDocument/publishDiagnostics")
          (let [{:keys [uri diagnostics]} (:params msg)]
            (swap! diagnostics-cache assoc uri diagnostics)
            (recur))

          :else (recur))))))

(defn start-lsp-reader-loop
  "Background thread that delivers responses to their pending requests and
  caches published diagnostics."
  [lsp-in]
  (future
    (try
      (loop []
        (let [msg (read-lsp-message lsp-in)]
          (cond
            (= ::eof msg) (reset! lsp-alive? false)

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
                    (deliver p diagnostics))))
              (recur)))))
      (catch Exception _
        (reset! lsp-alive? false)))))

(defn send-lsp-request!
  "Send a request to clojure-lsp and wait for its response.

  Throws rather than returning nil on failure: a timeout or a JSON-RPC error
  would otherwise be indistinguishable from an empty result, and the caller
  would report \"no references\" for a query that never ran."
  [lsp-out method params & {:keys [timeout-ms] :or {timeout-ms 30000}}]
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
;; Keeping clojure-lsp in step with the disk
;; ============================================================================

(defn- lint-files!
  "Have clojure-lsp re-read files from disk, and return their fresh diagnostics
  by URI.

  Opening a file is what makes clojure-lsp re-analyse it, and its
  publishDiagnostics is the only signal that the analysis finished. The bridge
  is not a file watcher, so without this every answer comes from the index as it
  was when the bridge started."
  [lsp-out files & {:keys [timeout-ms] :or {timeout-ms 30000}}]
  (let [uris (mapv file->uri files)
        waiters (into {} (for [uri uris] [uri (promise)]))
        deadline (+ (System/currentTimeMillis) timeout-ms)]
    (swap! diagnostics-waiters merge waiters)
    (try
      (doseq [[file uri] (map vector files uris)]
        (write-lsp-message lsp-out (make-lsp-notification
                                    "textDocument/didOpen"
                                    {:textDocument {:uri uri :languageId "clojure"
                                                    :version 1 :text (slurp file)}})))
      (into {} (for [[uri p] waiters]
                 (let [result (deref p (max 0 (- deadline (System/currentTimeMillis))) ::timeout)]
                   (when (= ::timeout result)
                     (throw (ex-info (format "clojure-lsp did not re-analyse %s within %dms"
                                             (uri->file uri) timeout-ms)
                                     {:uri uri})))
                   [uri result])))
      (finally
        (swap! diagnostics-waiters #(apply dissoc % uris))
        (doseq [uri uris]
          (write-lsp-message lsp-out (make-lsp-notification
                                      "textDocument/didClose"
                                      {:textDocument {:uri uri}})))))))

(def ^:private source-paths (atom []))

(def ^:private source-mtimes
  "Modification time of every source file as clojure-lsp last read it."
  (atom {}))

(def ^:private failed-mtimes
  "Modification time of each file clojure-lsp did not finish re-reading. It is
  reported on every answer until the file changes again, and only then retried:
  retrying every query would cost a batch timeout each time."
  (atom {}))

(defn- scan-sources [paths]
  (into {} (for [dir paths
                 :when (fs/directory? dir)
                 f (fs/glob dir "**.{clj,cljs,cljc,cljd,bb}")]
             [(str f) (.toMillis (fs/last-modified-time f))])))

(def ^:private sync-budget-ms 20000)
(def ^:private sync-batch 20)

;; Measured on ~1800 files: re-reading runs at ~20 files/s, indexing from
;; scratch at ~40 files/s. Past this many changes (a branch switch) a fresh
;; index is faster and answers in one wait instead of several stale ones.
(def reindex-threshold 400)

(defn- sync-sources!
  "Bring clojure-lsp's index up to date with the source files changed, added or
  deleted since it last read them.

  Files are re-read in small batches, each recorded as soon as it is done, and
  only for sync-budget-ms; what is left is reported as pending and re-read by
  the next query. A batch clojure-lsp does not finish is reported as failed
  rather than retried forever. Past reindex-threshold changes nothing is
  re-read: the caller restarts the bridge instead."
  [lsp-out]
  (locking source-mtimes
    (let [seen @source-mtimes
          now (scan-sources @source-paths)
          stuck (count (for [[f t] now :when (and (not= t (get seen f)) (= t (@failed-mtimes f)))] f))
          changed (for [[f t] now :when (and (not= t (get seen f)) (not= t (@failed-mtimes f)))] f)
          deleted (remove now (keys seen))
          deadline (+ (System/currentTimeMillis) sync-budget-ms)]
      (if (> (count changed) reindex-threshold)
        {:reindex (count changed)}
        (do
          (when (seq deleted)
            (write-lsp-message lsp-out (make-lsp-notification
                                        "workspace/didChangeWatchedFiles"
                                        {:changes (for [f deleted] {:uri (file->uri f) :type 3})}))
            (swap! source-mtimes #(apply dissoc % deleted)))
          (loop [batches (partition-all sync-batch changed)
                 result {:synced (count deleted) :failed stuck :pending 0}]
            (cond
              (empty? batches) result

              (> (System/currentTimeMillis) deadline)
              (assoc result :pending (count (apply concat batches)))

              :else
              (let [batch (first batches)
                    ok? (try (lint-files! lsp-out batch) true
                             (catch clojure.lang.ExceptionInfo _ false))]
                (if ok?
                  (do (swap! source-mtimes merge (select-keys now batch))
                      (swap! failed-mtimes #(apply dissoc % batch)))
                  (swap! failed-mtimes merge (select-keys now batch)))
                (recur (rest batches)
                       (update result (if ok? :synced :failed) + (count batch)))))))))))

(defn- record-sources!
  "Remember the sources as clojure-lsp indexed them. A file modified after
  `started-ms` may have been read before the change, so it is left out and the
  first query re-reads it."
  [lsp-out started-ms]
  (reset! source-paths (-> (send-lsp-request! lsp-out "clojure/serverInfo/raw" nil)
                           (get-in [:result :final-settings :source-paths])))
  (reset! source-mtimes (into {} (remove (fn [[_ t]] (>= t started-ms))
                                         (scan-sources @source-paths)))))

;; ============================================================================
;; Client Command Handlers
;; ============================================================================

(defn handle-diagnostics
  "Diagnostics for one file, linted as it is now, or every cached one."
  [lsp-out {:keys [file]}]
  (if file
    {:diagnostics (get (lint-files! lsp-out [file]) (file->uri file))
     :file file}
    {:diagnostics @diagnostics-cache}))

(defn- position-params
  "LSP params for a request at file/line/col.

  Clients speak 1-based line and column, as editors and ripgrep do; LSP counts
  from zero."
  [{:keys [file line col]}]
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

(defn- definitions [lsp-out request]
  (let [result (:result (send-lsp-request! lsp-out "textDocument/definition"
                                           (position-params request)))]
    ;; clojure-lsp answers with a single location or a vector of them
    (mapv location->result (if (map? result) [result] result))))

(defn handle-references [lsp-out request]
  (let [resp (send-lsp-request! lsp-out "textDocument/references"
                                (assoc (position-params request)
                                       :context {:includeDeclaration true}))]
    {:references (mapv location->result (:result resp))
     :definitions (definitions lsp-out request)}))

(defn handle-hover [lsp-out request]
  (let [resp (send-lsp-request! lsp-out "textDocument/hover" (position-params request))]
    {:hover (get-in resp [:result :contents])}))

(defn handle-client-command
  "Dispatch a client command, reporting a failure as {:error msg} rather than
  as an empty result."
  [lsp-out root {:keys [command] :as request}]
  (try
    (if (= "status" command)
      {:status (if @lsp-alive? "running" "lsp-terminated")
       :root root
       :pid (.pid (java.lang.ProcessHandle/current))
       :version @code-version
       :diagnostics-count (count @diagnostics-cache)}
      (do
        (when-not @lsp-alive?
          (throw (ex-info "clojure-lsp is no longer running; restart the bridge with `clj-skill lsp stop` then retry" {})))
        (let [synced (when (#{"diagnostics" "references" "definition" "hover"} command)
                       (sync-sources! lsp-out))]
          (assoc (case command
                   "diagnostics" (handle-diagnostics lsp-out request)
                   "references" (handle-references lsp-out request)
                   "definition" {:definitions (definitions lsp-out request)}
                   "hover" (handle-hover lsp-out request)
                   "stop" {:status "stopping"}
                   {:error (str "unknown command: " command)})
                 :sync synced))))
    (catch Exception e
      {:error (ex-message e)})))

;; ============================================================================
;; Bridge process
;; ============================================================================

(defn cache-dir []
  (str (fs/path (or (System/getenv "XDG_CACHE_HOME") (fs/path (fs/home) ".cache"))
                "clj-skill" "lsp-bridge")))

(defn- cache-file [root ext]
  (str (fs/path (cache-dir) (str (tmp/sha1 (str root)) ext))))

(defn log-file
  "Where the bridge writes its output. Kept outside the project, where a new file
  would show up as untracked in every repo that ignores only .lsp/.cache."
  [root]
  (cache-file root ".log"))

(defn state-file
  "Locked by the bridge for root for as long as it runs, and holding
  {:pid … :port …} once it listens. The OS releases the lock however the bridge
  dies, so a second bridge for the same root can never start beside it."
  [root]
  (cache-file root ".edn"))

(defn read-state [root]
  (try (edn/read-string (slurp (state-file root))) (catch Exception _ nil)))

(def idle-exit-ms
  "A bridge nobody has queried for this long exits, releasing clojure-lsp's
  memory; the next query starts a new one."
  (* 30 60 1000))

(def ^:private last-request-ms (atom (System/currentTimeMillis)))

(defn- write-state! [^FileChannel ch state]
  (.truncate ch 0)
  (.write ch (ByteBuffer/wrap (.getBytes (pr-str state) StandardCharsets/UTF_8)) 0))

(defn- exit-when-abandoned!
  "Exit once nobody has queried for idle-exit-ms, or the project or the state
  file no longer leads clients here."
  [root port]
  (future
    (loop []
      (Thread/sleep (min 60000 idle-exit-ms))
      (if (or (> (- (System/currentTimeMillis) @last-request-ms) idle-exit-ms)
              (not (fs/directory? root))
              (not= port (:port (read-state root))))
        (System/exit 0)
        (recur)))))

(defn- handle-client-connection [lsp-out root ^Socket client]
  (with-open [client client
              in (io/reader (.getInputStream client))
              out (io/writer (.getOutputStream client))]
    (when-let [line (.readLine in)]
      (reset! last-request-ms (System/currentTimeMillis))
      (let [request (try (json/parse-string line true) (catch Exception _ {}))]
        (.write out (json/generate-string (handle-client-command lsp-out root request)))
        (.write out "\n")
        (.flush out)
        (when (= "stop" (:command request))
          (System/exit 0))))))

(defn run-bridge
  "Serve clojure-lsp's answers for root on a localhost port, unless another
  bridge already holds root's state file."
  [root]
  (fs/create-dirs (cache-dir))
  (let [ch (FileChannel/open (fs/path (state-file root))
                             (into-array [StandardOpenOption/CREATE StandardOpenOption/WRITE]))
        pid (.pid (java.lang.ProcessHandle/current))]
    (if-not (.tryLock ch)
      (println "another bridge already serves" root)
      (let [started-ms (System/currentTimeMillis)
            _ (write-state! ch {:pid pid})
            _ (println "lsp-bridge indexing" root)
            lsp-process (start-lsp-process root)
            lsp-out (.getOutputStream lsp-process)
            lsp-in (.getInputStream lsp-process)
            _ (initialize-lsp lsp-out lsp-in root)
            _ (start-lsp-reader-loop lsp-in)
            _ (record-sources! lsp-out started-ms)
            server (ServerSocket. 0 50 (InetAddress/getLoopbackAddress))
            port (.getLocalPort server)]
        (.addShutdownHook (Runtime/getRuntime)
                          (Thread. (fn []
                                     (try (write-state! ch {}) (catch Exception _ nil))
                                     (.destroy lsp-process))))
        (write-state! ch {:pid pid :port port})
        (println "lsp-bridge listening on 127.0.0.1:" port)
        (exit-when-abandoned! root port)
        (loop []
          (let [client (.accept server)]
            (.setSoTimeout client 10000)
            (future (handle-client-connection lsp-out root client)))
          (recur))))))

(defn warm-cache
  "Run a one-shot full-deps clojure-lsp stdio session to persist a
  server-reusable analysis cache, then exit.

  clojure-lsp writes .lsp/.cache/db.transit.json only during startup analysis,
  and only the server path analyses :project-and-full-dependencies — the CLI's
  `diagnostics` writes a :project-only cache the server cannot reuse. Running
  this ahead of time (at login, or after creating a worktree) is what makes the
  first bridge or editor start fast."
  [project-root]
  (let [lsp-process (start-lsp-process project-root)
        lsp-out (.getOutputStream lsp-process)
        lsp-in (.getInputStream lsp-process)]
    (println (str "Warming clojure-lsp cache for " project-root " ..."))
    (initialize-lsp lsp-out lsp-in project-root)
    ;; the cache is flushed on shutdown, not on kill
    (try
      (write-lsp-message lsp-out (make-lsp-request "shutdown" nil))
      (Thread/sleep 1000)
      (write-lsp-message lsp-out (make-lsp-notification "exit" {}))
      (catch Exception _ nil))
    (Thread/sleep 500)
    (.destroy lsp-process)
    (println "Cache warmed.")))

(defn run
  "CLI entry: `start ROOT` (spawned by `clj-skill lsp`) or `warm [ROOT]`."
  [[command root]]
  (let [root (or root (System/getProperty "user.dir"))]
    (case command
      "start" (do (run-bridge root) 0)
      "warm" (do (warm-cache root) 0)
      (do (binding [*out* *err*]
            (println (str "unknown lsp-bridge command: " command))
            (println "expected one of: start, warm"))
          1))))
