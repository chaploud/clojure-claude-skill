(ns clojure-skill.cider
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure-skill.nrepl-client :as nc]))

(def middleware-hint
  (str "This op needs the cider-nrepl middleware. Add it to the alias you start "
       "the REPL with:\n"
       "  {:aliases {:nrepl {:extra-deps {nrepl/nrepl {:mvn/version \"1.4.0\"}\n"
       "                                  cider/cider-nrepl {:mvn/version \"0.62.2\"}}\n"
       "                     :main-opts [\"-m\" \"nrepl.cmdline\"\n"
       "                                 \"--middleware\" \"[cider.nrepl/cider-middleware]\"]}}}"))

(def ^:private static-alternatives
  {"info" "clj-skill lsp definition --file FILE --line N --col N"
   "fn-refs" "clj-skill lsp references --file FILE --line N --col N"
   "fn-deps" "clj-skill find '(SYM &)' src"
   "apropos" "clj-skill find '(defn NAME &)' src"})

(defn- missing-op [op {:keys [ops env-type]}]
  (ex-info (str/join "\n" (concat [(format "op %s is not available on this nREPL server." op)
                                   (format "Available ops: %s" (str/join ", " (sort ops)))]
                                  (when-let [alt (static-alternatives op)]
                                    [(format "Static alternative: %s" alt)])
                                  [""
                                   (if (= env-type :bb)
                                     "babashka's built-in nREPL server does not implement it, and cider-nrepl cannot be loaded into babashka."
                                     middleware-hint)]))
           {}))

(defn with-session [{:keys [host port timeout-ms]} f]
  (try
    (nc/with-connection host port timeout-ms
      (fn [conn]
        (let [session (nc/ensure-session conn)]
          (f (assoc conn :session-id (:session-id session)) session))))
    (catch java.net.SocketTimeoutException _
      (throw (ex-info (format (str "no reply from %s:%s within %d ms. The session runs one evaluation at a time, "
                                   "so it may be busy: retry, raise --timeout, or `clj-skill repl reset -p %s`")
                              host port timeout-ms port)
                      {})))
    (catch java.net.ConnectException _
      (throw (ex-info (format "connection refused: %s:%s — run `clj-skill repl ports` to find a running server"
                              host port)
                      {})))))

;; cider-nrepl reports a failed op as `<op>-error`. Without checking, an errored
;; op reads like one that ran and found nothing. `no-error` is analyze-last-stacktrace
;; finding no exception.
(defn error-status? [status]
  (or (and (str/ends-with? status "-error") (not= status "no-error"))
      (contains? #{"error" "unknown-op" "namespace-not-found" "interrupted"} status)))

(defn- messages! [conn session op-map]
  (let [op (get op-map "op")]
    (when-not (contains? (:ops session) op)
      (throw (missing-op op session)))
    (let [msgs (vec (nc/messages-for-id conn op-map))
          r (nc/merge-response msgs)
          failed (filter error-status? (:status r))]
      (when (seq failed)
        (throw (ex-info (str/join "\n" (remove nil? [(format "op %s failed: %s" op (str/join ", " failed))
                                                      (some-> (or (:err r) (:ex r)) str str/trim str/split-lines first)
                                                      (when (some #{"namespace-not-found"} failed)
                                                        "require the namespace first: clj-skill repl eval \"(require 'NS)\"")]))
                        {})))
      msgs)))

(defn- send-op! [conn session op-map]
  (nc/merge-response (messages! conn session op-map)))

(defn- current-ns [session ns]
  (or ns (:ns session) "user"))

;; ============================================================================
;; Location formatting
;; ============================================================================

;; A location inside a jar keeps its jar:file:…!/inner form as /abs/to.jar:inner
;; so the archive and the entry stay distinguishable. A var defined at the REPL
;; has an empty file-url.
(defn- url->path [url]
  (when (and (string? url) (seq url))
    (cond
      (str/starts-with? url "jar:file:") (-> url
                                             (str/replace-first #"^jar:file:" "")
                                             (str/replace "!/" ":"))
      (str/starts-with? url "file:") (str/replace-first url #"^file:" "")
      :else url)))

(defn- one-line [s]
  (when s (str/join " " (map str/trim (str/split-lines (str/trim s))))))

(defn- format-location [{:strs [file-url file line name doc]}]
  (format "%s:%s: %s%s"
          (or (url->path file-url) file "?")
          (or line "?")
          name
          (if (and doc (not= doc "(not documented)"))
            (str "  ;; " (first (str/split-lines doc)))
            "")))

;; ============================================================================
;; Commands
;; ============================================================================

(defn ops [opts]
  (with-session opts
    (fn [conn {:keys [env-type ops]}]
      (let [cljs? (nc/cljs-session? conn)]
        (println (format ";; env: %s%s" (name env-type) (if cljs? " (evaluating ClojureScript)" "")))
        (println (str ";; cider-nrepl: " (cond
                                           (contains? ops "fn-refs") "yes"
                                           (= env-type :bb) "built into babashka, partially: the ops listed below"
                                           :else "no")))
        (when cljs?
          (println ";; refs and deps read JVM vars and cannot answer here — use `clj-skill lsp references`"))
        (run! println (sort ops))
        0))))

(defn- java-doc [fragments]
  (-> (str/join (map #(get % "content") fragments))
      (str/replace #"<[^>]+>" "")
      (str/replace #"\s+" " ")
      str/trim
      not-empty))

(defn info [opts sym {:keys [ns]}]
  (with-session opts
    (fn [conn session]
      (let [ns (current-ns session ns)
            r (send-op! conn session {"op" "info" "sym" sym "ns" ns})
            location (format "%s:%s:%s:" (or (url->path (:file r)) "?") (or (:line r) "?") (or (:column r) "?"))]
        (cond
          (:class r)
          (do (println (str/join " " (remove nil? [location
                                                   (str (:class r) (some->> (:member r) (str "/")))
                                                   (one-line (:arglists-str r))])))
              (some-> (java-doc (:doc-first-sentence-fragments r)) println))

          (:name r)
          (do (println (str/join " " (remove nil? [location
                                                   (if (:ns r) (str (:ns r) "/" (:name r)) (:name r))
                                                   (one-line (or (:arglists-str r) (:forms-str r)))])))
              (some-> (:doc r) println))

          :else
          (throw (ex-info (format "%s not found in %s — it may not be defined, or its namespace may not be loaded (--ns NS)"
                                  sym ns)
                          {})))
        0))))

(defn- xref [op opts sym {:keys [ns]} result-key empty-msg]
  (with-session opts
    (fn [conn session]
      (let [ns (current-ns session ns)
            r (send-op! conn session {"op" op "sym" sym "ns" ns})]
        (cond
          (seq (get r result-key))
          (do (run! (comp println format-location) (get r result-key)) 0)

          ;; Probed only once the answer is empty: an empty answer is the one a
          ;; ClojureScript session or an unresolved symbol makes silently wrong.
          (nc/cljs-session? conn)
          (throw (ex-info (str (format "%s cannot be answered for ClojureScript: it reads Clojure vars on the JVM, so it reports no %s whatever the truth is.\n"
                                       op empty-msg)
                               "use the static index instead: clj-skill lsp references --file FILE --line N --col N")
                          {}))

          (not (:name (nc/send-op conn {"op" "info" "sym" sym "ns" ns})))
          (throw (ex-info (format "%s does not resolve in %s — check the spelling, require its namespace, or pass --ns"
                                  sym ns)
                          {}))

          :else
          (do (println (format ";; no %s for %s" empty-msg sym)) 0))))))

(defn refs [opts sym flags]
  (xref "fn-refs" opts sym flags :fn-refs "callers"))

(defn deps [opts sym flags]
  (xref "fn-deps" opts sym flags :fn-deps "callees"))

(defn apropos [opts pattern _flags]
  (with-session opts
    (fn [conn session]
      (if-let [entries (seq (:apropos-matches (send-op! conn session {"op" "apropos" "query" pattern})))]
        (doseq [{:strs [name type doc]} entries]
          (println (format "%s  %s%s" name (or type "")
                           (if doc (str "  ;; " (first (str/split-lines doc))) ""))))
        (println (format ";; nothing matches %s" pattern)))
      0)))

(defn ns-vars [opts ns-name _flags]
  (with-session opts
    (fn [conn session]
      (if-let [vars (seq (:ns-vars-with-meta (send-op! conn session {"op" "ns-vars-with-meta" "ns" ns-name})))]
        (doseq [[var-name meta-map] (sort-by key vars)]
          (println (format "%s/%s %s" ns-name (name var-name)
                           (or (one-line (get meta-map "arglists")) ""))))
        (println (format ";; %s has no public vars" ns-name)))
      0)))

;; ============================================================================
;; Tests
;; ============================================================================

;; cider-nrepl sends nested contexts already joined into one string, so joining
;; it as a collection would split it character by character.
(defn- context-label [context]
  (let [text (if (string? context) context (str/join " / " context))]
    (some-> (not-empty (str/trim (str/replace text #"\s+" " "))) (->> (str " ")))))

;; cider-nrepl gives only a file name, and for an error the name of the file
;; that threw rather than the test's, so the test var's own file is looked up.
(defn- print-test-failures [results file-of]
  (doseq [[test-ns vars] results
          [var-name assertions] vars
          {:strs [type file line expected actual error message context]} assertions
          :when (#{"fail" "error"} type)]
    (println (format "%s:%s: %s %s/%s%s"
                     (or (file-of (name test-ns) (name var-name)) file "?") (or line "?")
                     (str/upper-case type)
                     (name test-ns) (name var-name)
                     (or (context-label context) "")))
    (when (seq message) (println (str "  " (str/trim message))))
    (when expected (println (str "  expected: " (str/trim expected))))
    (when actual (println (str "  actual:   " (str/trim actual))))
    (when error (println (str "  error:    " (str/trim error))))))

(defn- failed? [{:strs [fail error]}]
  (pos? (+ (or fail 0) (or error 0))))

(defn- report-run
  "none-ran, when given, is why running no tests is a failure: a misspelled or
  never-required namespace must not read as a green run."
  [{:keys [results summary]} file-of none-ran]
  (print-test-failures results file-of)
  (println (format ";; %d test(s), %d assertion(s): %d pass, %d fail, %d error"
                   (get summary "var" 0) (get summary "test" 0) (get summary "pass" 0)
                   (get summary "fail" 0) (get summary "error" 0)))
  (cond
    (failed? summary) 1
    (and none-ran (zero? (get summary "var" 0)))
    (do (binding [*out* *err*] (println none-ran)) 1)
    :else 0))

(defn- var-file [conn]
  (memoize (fn [ns var-name]
             (let [r (nc/send-op conn {"op" "info" "ns" ns "sym" var-name})]
               (or (url->path (:file-url r)) (url->path (:file r)))))))

(defn- test-query [targets]
  (let [{vars true namespaces false} (group-by #(str/includes? % "/") targets)]
    (cond
      (empty? targets) {"ns-query" {"project?" "true"}}
      (empty? vars) {"ns-query" {"exactly" (vec namespaces)}}
      (empty? namespaces) {"ns-query" {"exactly" (vec (distinct (map #(first (str/split % #"/" 2)) vars)))}
                           "exactly" (vec vars)}
      :else (throw (ex-info "give namespaces or ns/var names, not both" {})))))

(defn- require-loaded!
  "Fail unless every namespace targets name is loaded: babashka's nREPL never
  answers a test query for one that is not, and the session stays busy."
  [conn targets]
  (when (seq targets)
    (let [nss (distinct (map #(first (str/split % #"/" 2)) targets))
          missing (nc/eval-in-clone conn (format "(some->> '[%s] (remove find-ns) seq (clojure.string/join \", \"))"
                                                 (str/join " " nss)))]
      (when missing
        (let [missing (edn/read-string missing)]
          (throw (ex-info (format "not loaded: %s — require it first, e.g. clj-skill repl eval \"(require '%s)\""
                                  missing (first (str/split missing #", ")))
                          {})))))))

(defn run-tests [opts targets _flags]
  (with-session opts
    (fn [conn session]
      (require-loaded! conn targets)
      (report-run (send-op! conn session {"op" "test-var-query" "var-query" (test-query targets)})
                  (var-file conn)
                  (if (seq targets)
                    (format "no tests ran in %s: it defines no deftest, or the code under test is not loaded — require it first"
                            (str/join ", " targets))
                    "no tests ran: cider only sees namespaces the REPL has loaded — require the test namespaces first")))))

(defn retest [opts _flags]
  (with-session opts
    (fn [conn session]
      (report-run (send-op! conn session {"op" "retest"}) (var-file conn) nil))))

;; ============================================================================
;; Stacktrace
;; ============================================================================

(defn- project-frame? [{:strs [flags]}]
  (contains? (set flags) "project"))

(defn- format-frame [{:strs [file-url file line name]}]
  (format "%s:%s: %s" (or (url->path file-url) file "?") (or line "?") name))

;; cider-nrepl sends one message per cause; merged into one response their
;; classes and messages would run together.
(defn stacktrace [opts {:keys [all]}]
  (with-session opts
    (fn [conn session]
      (let [causes (filter :class (messages! conn session {"op" "analyze-last-stacktrace"}))
            frames (mapcat :stacktrace causes)]
        (if (empty? causes)
          (println ";; no exception recorded in this session")
          (do
            (doseq [[i {:keys [class message data phase stacktrace]}] (map-indexed vector causes)]
              (println (format "%s%s: %s" (if (pos? i) "Caused by: " "") class message))
              (when (seq data) (println (str "  data: " data)))
              (when (seq phase) (println (str "  phase: " phase)))
              (run! (comp println format-frame) (if all stacktrace (filter project-frame? stacktrace))))
            (when (and (not all) (not-any? project-frame? frames))
              (println (format ";; no project frames among %d — rerun with --all" (count frames))))))
        0))))

;; ============================================================================
;; Inspect
;; ============================================================================

;; The rendering mixes plain strings with `(:value "text" idx)` and `(:newline)`
;; markers; the index is what `inspect-push` navigates by, so it stays visible.
(defn- render-inspect [rendered]
  (str/join
   (for [item rendered]
     (cond
       (string? item) item
       (and (seq? item) (= :newline (first item))) "\n"
       (and (seq? item) (= :value (first item))) (str (second item) "<" (nth item 2) ">")
       :else (pr-str item)))))

(defn inspect [opts code _flags]
  (with-session opts
    (fn [conn session]
      (when-not (contains? (:ops session) "inspect-push")
        (throw (missing-op "inspect-push" session)))
      (let [r (nc/send-op conn {"op" "eval" "code" code "inspect" "true"})]
        (if-let [rendered (some-> (last (:value r)) edn/read-string)]
          (do (println (render-inspect rendered))
              (println ";; <N> marks an index for `inspect-push`")
              0)
          (throw (ex-info (str/trim (or (not-empty (str (:err r) (:out r)))
                                        "the expression produced no inspectable value"))
                          {})))))))
