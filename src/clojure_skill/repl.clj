(ns clojure-skill.repl
  "Evaluating code in a running nREPL server, and finding one to talk to.

  Sessions persist per host:port, so vars and requires survive across
  invocations, and every subcommand shares the same session."
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.string :as str]
            [clojure-skill.delimiter-repair :refer [fix-delimiters]]
            [clojure-skill.nrepl-client :as nc]
            [clojure-skill.tmp :as tmp]))

;; ============================================================================
;; Stored connections
;; ============================================================================

(defn validate-stored-connection
  "Check that a stored connection still answers and still knows its session.

  Stale session files are left alone: a server that is merely down should not
  cost the user their session id when it comes back."
  [{:keys [host port session-id env-type]}]
  (try
    (if-let [active (nc/ls-sessions host port)]
      (if (some #{session-id} active)
        {:status :active :host host :port port :session-id session-id :env-type env-type}
        {:status :invalid :host host :port port :reason "session expired"})
      {:status :invalid :host host :port port :reason "server unreachable"})
    (catch Exception e
      {:status :invalid :host host :port port :reason (ex-message e)})))

(defn list-connected
  "Stored connections that are still reachable with a live session."
  []
  (->> (tmp/list-nrepl-session-files {})
       (map validate-stored-connection)
       (filter #(= :active (:status %)))
       vec))

;; ============================================================================
;; Port discovery
;; ============================================================================

(def ^:private project-dir-expr
  "Expression that yields the server's working directory, by environment."
  {:basilisp "(import os)\n(os/getcwd)"
   :default "(System/getProperty \"user.dir\")"})

(defn- read-nrepl-port-file []
  (try
    (when (fs/exists? ".nrepl-port")
      (parse-long (str/trim (slurp ".nrepl-port" :encoding "UTF-8"))))
    (catch Exception _ nil)))

(defn parse-lsof-ports
  "Listening TCP ports in lsof output.

  Covers the three address forms lsof prints — `*:7888`, `127.0.0.1:7888` and the
  bracketed IPv6 `[::1]:7888` — because a server bound only to ::1 would
  otherwise be invisible to discovery."
  [lsof-output]
  (when lsof-output
    (->> (str/split-lines lsof-output)
         (keep (fn [line]
                 (when-let [[_ port] (re-find #"TCP\s+(?:\*|\[[0-9a-fA-F:]*\]|[\d.]+):(\d+)\s+\(LISTEN\)" line)]
                   (parse-long port))))
         distinct
         vec)))

(defn- listening-jvm-ports
  "Ports that a JVM or Babashka process is listening on, via lsof.

  Returns nil when lsof could not be run at all, which the caller reports
  separately: a missing lsof and an idle machine lead to different next steps."
  []
  (try
    (let [{:keys [out]} (process/sh ["sh" "-c" "lsof -nP -iTCP -sTCP:LISTEN | grep -Ei 'java|clojure|babashka|bb|nrepl'"])]
      (or (parse-lsof-ports out) []))
    (catch Exception _ nil)))

(def ^:private probe-timeout-ms
  "How long a candidate port gets to answer. Generous enough that a busy JVM
  nREPL is not written off as unreachable."
  1500)

(defn- probe-port
  "Describe the nREPL server on port, or mark it invalid when it does not answer."
  [host port source current-dir]
  (try
    (nc/with-connection host port probe-timeout-ms
      (fn [conn]
        (if (:sessions (nc/send-op conn {"op" "ls-sessions"}))
          (let [{:keys [env-type ops]} (nc/describe-session conn)
                expr (get project-dir-expr env-type (:default project-dir-expr))
                project-dir (some-> (last (:value (nc/send-op conn {"op" "eval" "code" expr})))
                                    (str/replace #"^\"|\"$" ""))]
            {:host host :port port :source source :valid true
             :env-type env-type
             :cider? (contains? ops "fn-refs")
             :project-dir project-dir
             :matches-cwd (= project-dir current-dir)})
          {:host host :port port :source source :valid false})))
    (catch Exception e
      {:host host :port port :source source :valid false :error (ex-message e)})))

(defn discover
  "Probe every port that looks like it might host an nREPL server.

  Candidates come from a .nrepl-port file and from JVM/Babashka processes that
  lsof reports as listening."
  []
  (let [port-file-port (read-nrepl-port-file)
        current-dir (System/getProperty "user.dir")
        lsof-ports (listening-jvm-ports)
        candidates (distinct (concat (when port-file-port [port-file-port])
                                     lsof-ports))]
    (with-meta
      (vec (pmap #(probe-port "localhost" %
                              (if (= % port-file-port) :nrepl-port-file :lsof)
                              current-dir)
                 candidates))
      {:lsof-available (some? lsof-ports)})))

;; ============================================================================
;; Evaluation
;; ============================================================================

(defn- cljs-mode?
  "Whether a shadow-cljs session is jacked into a CLJS build, or nil when the
  probe itself failed. Reporting a failed probe as not-in-CLJS-mode would send
  the caller to switch a REPL that is already switched."
  [conn]
  (try
    (boolean (seq (:value (nc/send-op conn {"op" "eval" "code" "cljs.user/*clojurescript-version*"}))))
    (catch Exception _ nil)))

(defn- print-shadow-mode [cljs-mode?]
  (println (case cljs-mode?
             true ";; shadow-cljs repl is in CLJS mode"
             false (str ";; shadow-cljs repl is NOT in CLJS mode\n"
                        ";; (shadow/active-builds) lists builds; (shadow/repl <build-id>) jacks in")
             ";; could not determine whether the shadow-cljs repl is in CLJS mode")))

(defn failed-eval? [msg]
  (boolean (or (:ex msg) (some #{"eval-error"} (:status msg)))))

(def default-max-output 50000)

(defn print-messages
  "Stops reading once timed-out? is set, so a form that keeps printing after the
  interrupt cannot hold the command past its deadline."
  [messages env-type max-output timed-out?]
  (let [budget (volatile! (if (pos? max-output) max-output Long/MAX_VALUE))
        dropped (volatile! 0)
        ;; shadow-cljs prints its prompt without a trailing newline, which would
        ;; otherwise run into `=>`.
        line-open? (volatile! false)
        emit! (fn [stream text]
                (let [shown (subs text 0 (min (count text) @budget))]
                  (vswap! budget - (count shown))
                  (vswap! dropped + (- (count text) (count shown)))
                  (when (seq shown)
                    (binding [*out* stream] (print shown) (flush))
                    (vreset! line-open? (not (str/ends-with? shown "\n"))))))
        result (reduce (fn [acc msg]
                         (if @timed-out?
                           (reduced acc)
                           (do
                             (doseq [[stream text] [[*out* (:out msg)] [*err* (:err msg)]] :when text]
                               (emit! stream text))
                             (when-let [value (:value msg)]
                               (when @line-open? (println) (vreset! line-open? false))
                               (emit! *out* (str "=> " value "\n")))
                             (cond-> acc
                               (:ns msg) (assoc :ns (:ns msg))
                               (failed-eval? msg) (assoc :failed? true)
                               (some #{"interrupted"} (:status msg)) (assoc :interrupted? true)))))
                       {} messages)]
    (when @line-open? (println))
    (when (pos? @dropped)
      (println (format ";; output truncated: %d more characters not shown (--max-output 0 prints everything)"
                       @dropped)))
    (when (:ns result)
      (println (format "*======== %s | %s ========*" (:ns result) (name env-type))))
    result))

(defn- timed-out [timeout-ms port]
  (binding [*out* *err*]
    (println (format "timed out after %d ms; sent an nREPL interrupt" timeout-ms))
    (println (format "a form that ignores interrupts keeps the session busy: if the next eval times out too, `clj-skill repl reset -p %s` starts a fresh one"
                     port)))
  124)

(defn eval-code
  "Evaluate code on host:port, repairing unbalanced delimiters first.

  timeout-ms is a deadline for the whole evaluation, not an idle timeout: a form
  that keeps printing would otherwise never time out."
  [{:keys [host port code timeout-ms max-output]}]
  (let [repaired (fix-delimiters code)
        sent (or repaired code)]
    ;; Say so when the code sent differs from the code given: otherwise the
    ;; caller reasons about the result of an expression it never wrote.
    (when (not= (str/trim sent) (str/trim code))
      (println ";; delimiters repaired before eval:")
      (println sent))
    (try
      (nc/with-connection host port timeout-ms
        (fn [conn]
          (let [{:keys [session-id env-type] :as session} (nc/ensure-session conn)
                conn (assoc conn :session-id session-id)
                _ (when (= env-type :shadow) (print-shadow-mode (cljs-mode? conn)))
                eval-id (nc/next-id)
                interrupt! #(nc/write-bencode-msg (:output conn) {"op" "interrupt"
                                                                  "session" session-id
                                                                  "interrupt-id" eval-id})
                timed-out? (atom false)
                messages (nc/messages-for-id conn {"op" "eval" "code" sent "id" eval-id})
                watchdog (future (Thread/sleep (long timeout-ms))
                                 (reset! timed-out? true)
                                 (interrupt!))]
            (try
              (let [{:keys [ns failed? interrupted?]}
                    (print-messages messages env-type (or max-output default-max-output) timed-out?)]
                (future-cancel watchdog)
                (when ns (nc/spit-nrepl-session (assoc session :ns ns) host port))
                (cond
                  @timed-out? (timed-out timeout-ms port)
                  (or failed? interrupted?) 1
                  :else 0))
              (catch java.net.SocketTimeoutException _
                (interrupt!)
                (timed-out timeout-ms port))
              (finally (future-cancel watchdog))))))
      (catch java.net.ConnectException _
        (binding [*out* *err*]
          (println (format "connection refused: %s:%s" host port))
          (println "run `clj-skill repl ports` to find a running server."))
        1)
      (catch java.io.EOFException e
        (binding [*out* *err*]
          (println (format "nREPL protocol error: %s" (ex-message e)))
          (println (format "the server at %s:%s may not speak bencode, or the session went stale." host port))
          (println (format "try: clj-skill repl reset -p %s" port)))
        1)
      (catch Exception e
        (binding [*out* *err*]
          (println (format "nREPL error talking to %s:%s: %s" host port (ex-message e))))
        1))))

(defn reset-session
  "Close the stored session on the server, and forget it so the next call clones
  a fresh one."
  [host port]
  (let [session-id (:session-id (nc/slurp-nrepl-session host port))]
    (nc/delete-nrepl-session host port)
    (cond
      (nil? session-id)
      (do (println (format ";; no stored session for %s:%s" host port)) 0)

      (try (nc/with-connection host port 2000
             #(nc/send-op (assoc % :session-id session-id) {"op" "close"}))
           (catch Exception _ nil))
      (do (println (format ";; closed session %s on %s:%s" session-id host port)) 0)

      :else
      (do (binding [*out* *err*]
            (println (format "%s:%s did not answer: the stored session was forgotten but not closed on the server"
                             host port)))
          1))))

;; ============================================================================
;; Reporting
;; ============================================================================

(defn print-connected []
  (let [connections (list-connected)]
    (if (empty? connections)
      (println ";; no active nREPL connections")
      (doseq [{:keys [host port env-type session-id]} connections]
        (println (format "%s:%s (%s) session=%s" host port
                         (name (or env-type :unknown)) session-id)))))
  0)

(defn print-ports []
  (let [discovered (discover)
        {valid true invalid false} (group-by (comp boolean :valid) discovered)]
    (if (empty? valid)
      (println (if (:lsof-available (meta discovered))
                 ";; no nREPL servers found"
                 ";; no nREPL servers found — lsof could not be run, so only .nrepl-port was checked"))
      (doseq [{:keys [host port env-type cider? project-dir matches-cwd]} valid]
        (println (format "%s:%s (%s%s)%s" host port
                         (name (or env-type :unknown))
                         (if cider? ", cider-nrepl" "")
                         (cond
                           matches-cwd "  <- this project"
                           project-dir (str "  " project-dir)
                           :else "")))))
    (doseq [{:keys [host port error]} invalid]
      (binding [*out* *err*]
        (println (format ";; %s:%s did not answer (%s)" host port (or error "no response"))))))
  0)
