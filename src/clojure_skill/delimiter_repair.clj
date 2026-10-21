(ns clojure-skill.delimiter-repair
  "Delimiter checks and repair, kept apart from cljfmt so that callers which only
  check do not pay for loading it."
  (:require [edamame.core :as e]
            [parinferish.core :as parinferish]))

(def ^:private reader-opts
  {:all true
   :features #{:bb :clj :cljs :cljr :cljd :default}
   :read-cond :allow
   :readers (fn [_tag] (fn [data] data))
   ;; Kept as text: Java cannot compile some ClojureScript regexes, e.g. #"[^]"
   :regex identity
   :auto-resolve name})

(defn delimiter-problem
  "Where s's delimiters stop balancing, or nil when they do.

  Returns edamame's error data: :row/:col of the failure and, when a delimiter
  was left open, :edamame/opened-delimiter with its :edamame/opened-delimiter-loc.
  The opener is what matters to a reader — the failure itself is usually at the
  end of the file."
  [s]
  (try
    (e/parse-string-all s reader-opts)
    nil
    (catch clojure.lang.ExceptionInfo ex
      (let [data (ex-data ex)]
        (when (and (= :edamame/error (:type data))
                   (contains? data :edamame/opened-delimiter))
          (assoc data :message (ex-message ex)))))
    (catch Exception _ nil)))

(defn delimiter-error? [s]
  (some? (delimiter-problem s)))

(defn fix-delimiters
  "s with its delimiters balanced from indentation, s itself when it has no
  delimiter error, or nil when it cannot be repaired."
  [s]
  (if (delimiter-error? s)
    (when-let [text (try (parinferish/flatten (parinferish/parse s {:mode :indent}))
                         (catch Exception _ nil))]
      (when-not (delimiter-error? text)
        text))
    s))
