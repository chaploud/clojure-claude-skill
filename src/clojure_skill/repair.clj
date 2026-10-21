(ns clojure-skill.repair
  "Delimiter repair and formatting for Clojure source, in place or as a filter.

  Formatting happens only where a cljfmt config file applies: reformatting a
  project that uses another formatter, or none, would rewrite most of its files."
  (:require [babashka.fs :as fs]
            [cljfmt.config :as cljfmt-config]
            [cljfmt.core :as cljfmt]
            [clojure.string :as str]
            [clojure-skill.delimiter-repair :refer [fix-delimiters]]
            [clojure-skill.files :as files]))

(def ^:private config-for
  "cljfmt configuration for source in dir, or nil when no config file applies."
  (memoize (fn [dir]
             (some-> (cljfmt-config/find-config-file (str (or dir "."))) str cljfmt-config/load-config))))

(defn repair-string
  "Repair one piece of source, and format it unless format? is false or no
  cljfmt config applies.

  Returns {:text ... :delimiter-fixed ... :formatted ...}, or nil when the
  delimiters cannot be balanced. :dir is where to look for .cljfmt.edn."
  ([source] (repair-string source {}))
  ([source {:keys [dir format?] :or {format? true}}]
   (when-let [balanced (fix-delimiters source)]
     (let [config (when format? (config-for dir))
           text (if config
                  (files/with-line-endings-of source (cljfmt/reformat-string balanced config))
                  balanced)]
       {:text text
        :delimiter-fixed (not= balanced source)
        :formatted (not= text balanced)
        :format-config? (some? config)}))))

(defn repair-file!
  "Repair and format path in place.

  Returns {:success :delimiter-fixed :formatted :message :fault}. :fault is
  :delimiters when the file's delimiters could not be balanced and :unexpected
  for anything else — the caller reverts only for the former, since reverting a
  file because the formatter crashed would discard a good edit."
  ([path] (repair-file! path {}))
  ([path opts]
   (try
     (let [source (slurp path :encoding "UTF-8")]
       (if-let [{:keys [text delimiter-fixed formatted format-config?]}
                (repair-string source (assoc opts :dir (fs/parent path)))]
         (do
           (when (not= text source)
             (spit path text :encoding "UTF-8"))
           {:success true
            :delimiter-fixed delimiter-fixed
            :formatted formatted
            :format-config? format-config?
            :message (cond delimiter-fixed "delimiters repaired"
                           formatted "formatted"
                           :else "no changes needed")})
         {:success false
          :fault :delimiters
          :delimiter-fixed false
          :formatted false
          :message "delimiters could not be balanced"}))
     (catch Exception e
       {:success false
        :fault :unexpected
        :delimiter-fixed false
        :formatted false
        :message (str "could not repair: " (ex-message e))}))))

(defn- run-stdin []
  (if-let [{:keys [text]} (repair-string (slurp *in*))]
    (do (print text) (flush) 0)
    (do (binding [*out* *err*]
          (println "could not balance delimiters; input left unchanged"))
        1)))

(defn- run-file [path]
  (cond
    (not (fs/exists? path))
    (do (binding [*out* *err*] (println (str path ": no such file"))) 1)

    (not (files/clojure-file? path))
    (do (binding [*out* *err*] (println (str path ": not a Clojure file"))) 1)

    :else
    (let [{:keys [success delimiter-fixed formatted format-config? message]} (repair-file! path)
          tags (remove nil? [(when delimiter-fixed "delimiter-fixed")
                             (when formatted "formatted")
                             (when (and success (not format-config?))
                               "not formatted: no cljfmt config applies")])]
      (println (format "%s: %s%s" path message
                       (if (seq tags) (str " [" (str/join ", " tags) "]") "")))
      (if success 0 1))))

(defn run
  "Repair the given files in place, or filter stdin to stdout when none are given."
  [paths]
  (if (empty? paths)
    (run-stdin)
    (if (some pos? (mapv run-file paths)) 1 0)))
