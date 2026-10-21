(ns clojure-skill.nrepl-client
  (:require [babashka.fs :as fs]
            [bencode.core :as b]
            [clojure.edn :as edn]
            [clojure.walk :as walk]
            [clojure-skill.tmp :as tmp]))

;; Only the top-level keys become keywords: op responses nest maps whose keys
;; are data (test namespaces, var names), and callers destructure those with :strs.
(defn read-msg [msg]
  (reduce-kv (fn [m k v] (assoc m (keyword k) v))
             {}
             (walk/postwalk #(if (bytes? %) (String. ^bytes % "UTF-8") %) msg)))

(defn coerce-long [x]
  (if (string? x) (Long/parseLong x) x))

(defn next-id []
  (str (java.util.UUID/randomUUID)))

(defn write-bencode-msg [out msg]
  (b/write-bencode out msg)
  (.flush out))

(defn- take-upto [pred coll]
  (lazy-seq
   (when-let [s (seq coll)]
     (cons (first s) (when-not (pred (first s)) (take-upto pred (rest s)))))))

(defn with-connection [host port timeout-ms f]
  (with-open [s (doto (java.net.Socket.)
                  (.connect (java.net.InetSocketAddress. host (coerce-long port)) timeout-ms)
                  (.setSoTimeout timeout-ms))]
    (f {:host host
        :port port
        :output (java.io.BufferedOutputStream. (.getOutputStream s))
        :input (java.io.PushbackInputStream. (.getInputStream s))})))

;; Lazy, so an eval's output can be printed as it arrives. Reading past a closed
;; connection throws EOFException, which callers report as a protocol error.
(defn messages-for-id [{:keys [input output session-id]} op-map]
  (let [id (get op-map "id" (next-id))
        session (get op-map "session" session-id)]
    (write-bencode-msg output (cond-> (assoc op-map "id" id) session (assoc "session" session)))
    (->> (repeatedly #(read-msg (b/read-bencode input)))
         (filter #(and (= id (:id %)) (or (nil? session) (= session (:session %)))))
         (take-upto #(some #{"done"} (:status %))))))

(defn merge-response [responses]
  (reduce
   (fn [m [k v]]
     (case k
       (:id :ns) (assoc m k v)
       :value (update m k (fnil conj []) v)
       :status (update m k (fnil into #{}) v)
       :session (update m k (fnil conj #{}) v)
       (if (string? v)
         (update m k #(str % v))
         (assoc m k v))))
   {} (apply concat responses)))

(defn send-op [conn op-map]
  (merge-response (messages-for-id conn op-map)))

(defn slurp-nrepl-session [host port]
  (try
    (let [session-file (tmp/nrepl-target-file {:host host :port port})]
      (when (fs/exists? session-file)
        (edn/read-string (slurp session-file :encoding "UTF-8"))))
    (catch Exception _ nil)))

(defn spit-nrepl-session [session-data host port]
  (let [session-file (tmp/nrepl-target-file {:host host :port port})]
    (fs/create-dirs (fs/parent session-file))
    (spit session-file (str (pr-str (assoc session-data :host host :port port)) "\n") :encoding "UTF-8")))

(defn delete-nrepl-session [host port]
  (fs/delete-if-exists (tmp/nrepl-target-file {:host host :port port})))

(defn ls-sessions [host port]
  (try
    (with-connection host port 500 #(:sessions (send-op % {"op" "ls-sessions"})))
    (catch Exception _ nil)))

;; Babashka reports a clojure version too, so it is checked first.
(defn detect-env-type [{:keys [versions]}]
  (cond
    (contains? versions "babashka") :bb
    (contains? versions "clojure") :clj
    (contains? versions "basilisp") :basilisp
    (contains? versions "sci-nrepl") :scittle
    :else :unknown))

(defn- shadow-cljs? [conn]
  (try
    (= "shadow.user" (:ns (send-op conn {"op" "eval" "code" "1"})))
    (catch Exception _ false)))

(defn describe-session [conn]
  (let [resp (send-op conn {"op" "describe"})]
    {:env-type (if (shadow-cljs? conn) :shadow (detect-env-type resp))
     :ops (set (map name (keys (:ops resp))))}))

;; Asked in a throwaway clone: in the caller's session the probe's compile error
;; on Clojure would replace *e, and `cider stacktrace` would report it instead of
;; the user's exception. A clone inherits the session's ClojureScript REPL.
(defn eval-in-clone
  "The printed value of code evaluated in a throwaway copy of the session, or nil."
  [conn code]
  (let [probe (assoc conn :session-id (:new-session (send-op conn {"op" "clone"})))]
    (try
      (let [v (last (:value (send-op probe {"op" "eval" "code" code})))]
        (when-not (contains? #{nil "nil"} v) v))
      (finally (send-op probe {"op" "close"})))))

(defn cljs-session? [conn]
  (boolean (eval-in-clone conn "*clojurescript-version*")))

;; The session file is keyed by host:port and shared by every subcommand, which
;; is what lets `cider stacktrace` see the exception `repl eval` just raised.
(defn ensure-session [{:keys [host port] :as conn}]
  (let [stored (slurp-nrepl-session host port)
        stored-id (:session-id stored)
        active (when stored-id (:sessions (send-op conn {"op" "ls-sessions"})))]
    (if (and stored-id (some #{stored-id} active) (:ops stored))
      stored
      (do
        (when stored-id (delete-nrepl-session host port))
        (let [data (merge {:session-id (:new-session (send-op conn {"op" "clone"}))}
                          (describe-session conn))]
          (spit-nrepl-session data host port)
          data)))))
