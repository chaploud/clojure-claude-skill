(ns clojure-skill.tmp
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(defn sanitize [s]
  (-> s
      (str/replace #"[^\p{Alnum}._-]+" "_")
      (str/replace #"_{2,}" "_")))

(defn- hex-digest [algorithm ^String s]
  (let [digest (.digest (java.security.MessageDigest/getInstance algorithm) (.getBytes s))]
    (format (str "%0" (* 2 (count digest)) "x") (BigInteger. 1 digest))))

(defn sha1 [s] (hex-digest "SHA-1" s))

;; Every command runs as agent -> shell -> bb, so the grandparent outlives the
;; individual invocations and identifies the agent session.
(defn- gpid-id []
  (try
    (when-let [gp (some-> (java.lang.ProcessHandle/current) .parent (.orElse nil) .parent (.orElse nil))]
      (str "gpid-" (.pid gp)
           (some->> (.. gp info startInstant (orElse nil)) (str "-"))))
    (catch Exception _ nil)))

(defn- base-dir []
  (fs/path (or (System/getenv "XDG_RUNTIME_DIR") (System/getProperty "java.io.tmpdir")) "clojure-skill"))

(defn session-root [{:keys [session-id]}]
  (str (fs/path (base-dir)
                (str (sanitize (or session-id (gpid-id) "global"))
                     "-proj-" (sha1 (str (fs/normalize (fs/absolutize (System/getProperty "user.dir")))))))))

;; Keyed by agent session only: the working directory would split one REPL
;; session in two after a `cd`. Outside session-root so the Stop hook, which
;; fires every turn, does not forget the session between turns.
(defn- nrepl-dir []
  (fs/path (base-dir) (str (sanitize (or (gpid-id) "global")) "-nrepl")))

(defn nrepl-target-file [{:keys [host port]}]
  (str (fs/path (nrepl-dir) (format "target-%s-%s.edn" (sanitize (or host "127.0.0.1")) port))))

(defn backup-path [ctx absolute-file]
  (let [abs (fs/normalize (fs/absolutize absolute-file))
        h (hex-digest "SHA-256" (str abs))]
    (str (fs/path (session-root ctx) "backups" (subs h 0 2) (subs h 2 4)
                  (str h "--" (sanitize (or (fs/file-name abs) "unnamed")))))))

(defn list-nrepl-session-files []
  (let [dir (nrepl-dir)]
    (if (fs/exists? dir)
      (vec (keep #(try (edn/read-string (slurp (str %) :encoding "UTF-8")) (catch Exception _ nil))
                 (fs/glob dir "target-*.edn")))
      [])))

;; A hook that received an explicit session id and a command that fell back to
;; the process id write under different roots, so both are removed.
(defn cleanup-session! [{:keys [session-id]}]
  (let [session-ids (vec (distinct (remove nil? [session-id (gpid-id)])))]
    (reduce (fn [report sess-id]
              (let [dir (session-root {:session-id sess-id})]
                (try
                  (if (fs/exists? dir)
                    (do (fs/delete-tree dir) (update report :deleted conj dir))
                    (update report :skipped conj dir))
                  (catch Exception e
                    (update report :errors conj {:path dir :error (ex-message e)})))))
            {:attempted session-ids :deleted [] :skipped [] :errors []}
            session-ids)))
