(ns clojure-skill.lsp
  "Static code intelligence, answered by clojure-lsp through lsp-bridge.

  The bridge is started per project and reused, because clojure-lsp's startup
  analysis is what makes the first query expensive; the project root is found by
  walking up from the queried file or the working directory, so several projects
  added with /add-dir each get their own."
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure-skill.lsp-bridge :as bridge])
  (:import [java.net Socket]))

(def project-markers
  "Files that mark a Clojure project root, in priority order."
  ["deps.edn" "project.clj" "bb.edn" "shadow-cljs.edn"])

(defn- existing-path [path]
  (if (fs/exists? path)
    (str (fs/real-path path))
    (throw (ex-info (str "no such file: " path) {:path path}))))

(defn detect-project-root
  "Nearest directory at or above path holding a project marker.

  Symlinks are resolved first so that a file reached through a link and the same
  file reached directly do not start two bridges for one project."
  [path]
  (let [real (fs/path (existing-path path))]
    (loop [dir (if (fs/directory? real) real (fs/parent real))]
      (when (and dir (not= (str dir) "/"))
        (if (some #(fs/exists? (fs/path dir %)) project-markers)
          (str dir)
          (recur (fs/parent dir)))))))

(defn resolve-root
  "Project root for a query: an explicit root, else the project holding the
  queried file, else the one holding the working directory.

  Refuses rather than falling back to the working directory, which can be $HOME:
  clojure-lsp would index all of it and write .lsp/ there."
  [{:keys [project-root file]}]
  (when file (existing-path file))
  (if project-root
    (existing-path project-root)
    (let [from (or file (System/getProperty "user.dir"))]
      (or (detect-project-root from)
          (throw (ex-info (format "no %s at or above %s — pass --project-root"
                                  (str/join ", " project-markers) from)
                          {}))))))

;; ============================================================================
;; Bridge lifecycle
;; ============================================================================

(defn send-command
  "Send one JSON command to the bridge and return its parsed response.

  Throws on every failure rather than returning nil. A query that never reached
  clojure-lsp must not print the same thing as a query that ran and found
  nothing — an agent reads \"no references\" as permission to delete the var."
  [root command-map]
  (let [port (or (:port (bridge/read-state root))
                 (throw (ex-info (format "no bridge is running for %s" root) {:root root})))
        resp (try
               (with-open [sock (Socket. "127.0.0.1" (int port))
                           out (io/writer (.getOutputStream sock))
                           in (io/reader (.getInputStream sock))]
                 (.setSoTimeout sock 120000)
                 (.write out (json/generate-string command-map))
                 (.write out "\n")
                 (.flush out)
                 (some-> (.readLine in) (json/parse-string true)))
               (catch Exception e
                 (throw (ex-info (str "bridge error: " (ex-message e)) {:root root}))))]
    (when-not resp
      (throw (ex-info "bridge closed the connection without answering" {:root root})))
    (when-let [error (:error resp)]
      (throw (ex-info (str error) {:root root})))
    resp))

(defn- bridge-status
  "The status answer of the bridge serving root, or nil when none does.

  The root is compared because the state file can outlive its bridge, and the
  port it names may since have gone to another project's bridge."
  [root]
  (let [resp (try (send-command root {:command "status"}) (catch Exception _ nil))]
    (when (= root (:root resp)) resp)))

(defn- current? [status]
  (= @bridge/code-version (:version status)))

(defn- legacy-pid-file [root] (fs/path root ".lsp" ".clj-lsp-bridge.pid"))

(defn- bridge-processes
  "Live bridge processes started for exactly root, found by their arguments.

  Only `stop` needs this, for bridges started before the state file existed and
  for a bridge still indexing, which cannot be asked to stop yet."
  [root]
  (->> (java.lang.ProcessHandle/allProcesses)
       .toList
       (filter #(= ["lsp-bridge" "start" root]
                   (some->> (.orElse (.arguments (.info ^java.lang.ProcessHandle %)) nil) (take-last 3))))
       vec))

(defn- exited?
  "Whether handle finished within timeout-ms."
  [^java.lang.ProcessHandle handle timeout-ms]
  (try
    (.get (.onExit handle) timeout-ms java.util.concurrent.TimeUnit/MILLISECONDS)
    true
    (catch java.util.concurrent.TimeoutException _ false)
    (catch Exception _ (not (.isAlive handle)))))

(defn- terminate!
  "SIGTERM first so the bridge's shutdown hook stops clojure-lsp; children are
  collected beforehand because a dead parent no longer reports them."
  [^java.lang.ProcessHandle handle]
  (let [children (vec (.toList (.descendants handle)))]
    (.destroy handle)
    (when-not (exited? handle 5000)
      (.destroyForcibly handle))
    (doseq [^java.lang.ProcessHandle child children
            :when (.isAlive child)]
      (.destroy child)
      (when-not (exited? child 1000)
        (.destroyForcibly child)))))

(defn- stop!
  "Stop every bridge for root and return their pids."
  [root]
  (let [answering (:pid (bridge-status root))]
    (when answering
      (try (send-command root {:command "stop"}) (catch Exception _ nil))
      (some-> (java.lang.ProcessHandle/of answering) (.orElse nil) (exited? 10000)))
    (let [scanned (vec (for [handle (bridge-processes root)]
                         (do (terminate! handle) (.pid ^java.lang.ProcessHandle handle))))]
      (fs/delete-if-exists (legacy-pid-file root))
      (fs/delete-if-exists (fs/path root ".lsp" ".clj-lsp-bridge.port"))
      (cond->> scanned answering (cons answering)))))

(def ^:private start-timeout-ms 600000)
(def ^:private start-poll-ms 500)
(def ^:private progress-every-ms 15000)

(defn- alive? [pid]
  (boolean (some-> pid java.lang.ProcessHandle/of (.orElse nil) .isAlive)))

(defn- start!
  "Start the bridge for root in the background and wait until it answers.

  A bridge that loses the race for the state file exits at once; the wait goes
  on as long as the one that won is still indexing."
  [root]
  (println (format ";; clojure-lsp is indexing %s — the first query waits for this." root))
  (println ";; run `clj-skill lsp-bridge warm ROOT` ahead of time to avoid the wait.")
  (flush)
  (let [log (fs/file (bridge/log-file root))
        _ (fs/create-dirs (fs/parent log))
        ;; Not our stdout: the bridge outlives this process, and a `… | head`
        ;; would never see EOF while it holds the pipe open.
        proc (process/process ["clj-skill" "lsp-bridge" "start" root]
                              {:dir root :out log :err log})
        fail #(do (binding [*out* *err*] (println (str % " — see " log))) 1)]
    (loop [waited 0]
      (let [status (bridge-status root)]
        (cond
          (current? status)
          (do (println (format ";; bridge listening on port %s after %ds"
                               (:port (bridge/read-state root)) (quot waited 1000)))
              0)

          (not (or (process/alive? proc) (alive? (:pid (bridge/read-state root)))))
          (fail "the bridge exited before it finished indexing")

          (>= waited start-timeout-ms)
          (fail (format "clojure-lsp did not finish indexing within %ds" (quot start-timeout-ms 1000)))

          :else
          (do (when (and (pos? waited) (zero? (mod waited progress-every-ms)))
                (println (format ";; still indexing (%ds)…" (quot waited 1000)))
                (flush))
              (Thread/sleep start-poll-ms)
              (recur (+ waited start-poll-ms))))))))

(defn- ensure!
  "Start the bridge unless one running the current code answers, and abort when
  it cannot be started, so a query never runs against a bridge that failed to
  come up."
  [root]
  (let [status (bridge-status root)]
    (when-not (current? status)
      (when (or status (fs/exists? (legacy-pid-file root)))
        (println ";; the running bridge predates this clj-skill; restarting it")
        (stop! root))
      (when-not (zero? (start! root))
        (throw (ex-info (str "could not start the clojure-lsp bridge for " root) {:root root}))))))

(defn- query
  "Run a command against an up-to-date bridge. The answer carries :stale when
  some changed files could not be re-read first, and the command then exits
  non-zero after printing it."
  [root command-map]
  (ensure! root)
  (let [resp (send-command root command-map)
        resp (if-let [n (get-in resp [:sync :reindex])]
               (do (println (format ";; %d files changed since the index was built (a branch switch?) — indexing again from scratch, which is faster than re-reading them" n))
                   (flush)
                   (stop! root)
                   (ensure! root)
                   (send-command root command-map))
               resp)
        {:keys [synced pending failed] :or {synced 0 pending 0 failed 0}} (:sync resp)]
    (when (pos? synced)
      (println (format ";; re-read %d changed file(s)" synced)))
    (if (pos? (+ pending failed))
      (do (binding [*out* *err*]
            (when (pos? pending)
              (println (format "%d changed file(s) were not re-read in time; this answer may be stale — run it again" pending)))
            (when (pos? failed)
              (println (format (str "clojure-lsp did not finish re-reading %d changed file(s), so this answer may be stale."
                                    " They are retried once they change again; `clj-skill lsp stop` re-indexes now, and %s has why.")
                               failed (bridge/log-file root)))))
          (assoc resp :stale true))
      resp)))

;; ============================================================================
;; Queries
;; ============================================================================

(def ^:private severities {1 "error" 2 "warning" 3 "info" 4 "hint"})

(defn- uri-key->path
  "Path for a file URI that arrived as a JSON key.

  The URI is read back off the keyword rather than through `name`: keywordizing
  \"file:///a/b.clj\" splits it into the namespace \"file:\" and the name
  \"//a/b.clj\", so `name` alone yields a path with the leading directory gone."
  [uri-key]
  (bridge/uri->file (subs (str uri-key) 1)))

(defn- print-diagnostic [path {:keys [range severity message]}]
  (let [{:keys [line character]} (:start range)]
    (println (format "%s:%d:%d: %s: %s"
                     path (inc line) (inc character)
                     (get severities severity "unknown") message))))

(defn diagnostics
  "Print clojure-lsp's diagnostics for one file, or for every file it has
  analysed, after a count by severity.

  Exits non-zero only when there is an error: warnings and the info-level
  \"unused public var\" are reported on almost every file."
  [root {:keys [file]}]
  (let [file (some-> file existing-path)
        resp (query root (cond-> {:command "diagnostics"} file (assoc :file file)))
        by-file (if file
                  {file (:diagnostics resp)}
                  (update-keys (:diagnostics resp) uri-key->path))
        ;; Errors first: a missing closer produces one error and a trail of
        ;; warnings it caused, and a caller that truncates the output must still
        ;; see the cause.
        reported (sort-by (fn [[path {:keys [severity range]}]]
                            [(or severity 5) path
                             (get-in range [:start :line]) (get-in range [:start :character])])
                          (for [[path diags] by-file
                                d diags]
                            [path d]))
        counts (frequencies (map #(get severities (:severity (second %)) "unknown") reported))]
    (if (seq reported)
      (println (format ";; %s in %d file(s)"
                       (str/join ", " (for [s ["error" "warning" "info" "hint" "unknown"]
                                            :when (counts s)]
                                        (str (counts s) " " s)))
                       (count (distinct (map first reported)))))
      (println (if file (format ";; no diagnostics for %s" file) ";; no diagnostics")))
    (doseq [[path d] reported]
      (print-diagnostic path d))
    (if (or (counts "error") (:stale resp)) 1 0)))

(defn symbol-at
  "The symbol whose characters include 1-based col in text, or nil."
  [text col]
  (let [m (re-matcher #"[^\s,()\[\]{}\"';@^`~]+" text)]
    (loop []
      (when (.find m)
        (cond
          (<= (.start m) (dec col) (dec (.end m))) (.group m)
          (< (dec col) (.start m)) nil
          :else (recur))))))

(defn- position
  "The queried position, checked against the file so that a typo in it is an
  error rather than an empty answer."
  [{:keys [file line col]}]
  (let [path (existing-path file)
        line (parse-long (str line))
        col (parse-long (str col))
        lines (str/split-lines (slurp path))
        text (when (<= 1 line (count lines)) (nth lines (dec line)))]
    (when-not text
      (throw (ex-info (format "%s has %d lines; --line %d is outside it" file (count lines) line) {})))
    (let [sym (symbol-at text col)]
      (when-not sym
        (throw (ex-info (format "no symbol at %d:%d (%s)" line col
                                (if (<= 1 col (count text))
                                  (str "'" (nth text (dec col)) "'")
                                  "past the end of the line"))
                        {})))
      (println (str ";; symbol: " sym))
      {:file path :line line :col col :symbol sym})))

(defn- source-line [path line]
  (try
    (with-open [r (io/reader path)]
      (some-> (nth (line-seq r) (dec line) nil) str/trim))
    (catch Exception _ nil)))

(defn- print-locations [locations definitions]
  (let [definition? (set (map (juxt :file :line :col) definitions))]
    (doseq [{:keys [file line col] :as loc} locations]
      (println (str (format "%s:%d:%d:" file line col)
                    (when (definition? ((juxt :file :line :col) loc)) " [definition]")
                    (some->> (source-line file line) (str " ")))))))

(defn- print-empty [root sym what]
  (println (str ";; " what))
  (println (format ";; cross-check: rg -nw -F '%s' '%s'" (last (str/split sym #"/")) root)))

(defn references [root opts]
  (let [pos (position opts)
        resp (query root (assoc pos :command "references"))]
    (if (seq (:references resp))
      (print-locations (:references resp) (:definitions resp))
      (print-empty root (:symbol pos) "no references"))
    (if (:stale resp) 1 0)))

(defn definition [root opts]
  (let [pos (position opts)
        resp (query root (assoc pos :command "definition"))]
    (if (seq (:definitions resp))
      (print-locations (:definitions resp) nil)
      (print-empty root (:symbol pos) "definition not found"))
    (if (:stale resp) 1 0)))

(defn- without-examples
  "Hover text without the ClojureDocs examples clojure-lsp appends to core
  functions, which run to hundreds of lines."
  [s]
  (str/replace s #"(?s)\n__Examples:__.*?(?=\n----\n|$)" ""))

(defn hover [root opts]
  (let [resp (query root (assoc (position opts) :command "hover"))
        contents (:hover resp)]
    (println (cond
               (empty? contents) ";; no hover info"
               (string? contents) (without-examples contents)
               (:value contents) (without-examples (:value contents))
               :else (json/generate-string contents {:pretty true})))
    (if (:stale resp) 1 0)))

;; ============================================================================
;; Lifecycle commands
;; ============================================================================

(defn start [root]
  (let [status (bridge-status root)]
    (if (current? status)
      (do (println (format ";; bridge already running for %s (pid %s, port %s)"
                           root (:pid status) (:port (bridge/read-state root))))
          0)
      (do (ensure! root) 0))))

(defn stop [root]
  (let [pids (stop! root)]
    (println (if (seq pids)
               (format ";; bridge stopped for %s (log: %s)" root (bridge/log-file root))
               (format ";; no bridge running for %s" root)))
    0))

(defn status [root]
  (let [status (bridge-status root)
        indexing (when-not status (:pid (bridge/read-state root)))]
    (cond
      status
      (do (println (format ";; bridge %s for %s (pid %s, port %s), %s file(s) with diagnostics"
                           (:status status) root (:pid status) (:port (bridge/read-state root))
                           (:diagnostics-count status 0)))
          (when-not (current? status)
            (println ";; it runs code older than this clj-skill; the next query restarts it")))

      (alive? indexing)
      (println (format ";; bridge (pid %s) is still indexing %s" indexing root))

      :else
      (println (format ";; no bridge running for %s" root)))
    (println (format ";; log: %s" (bridge/log-file root)))
    (if (or (nil? status) (= "running" (:status status))) 0 1)))
