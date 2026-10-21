(ns clojure-skill.lsp-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [clojure-skill.lsp :as lsp]))

(deftest the-project-root-is-the-nearest-ancestor-holding-a-marker
  (let [dir (fs/create-temp-dir)]
    (try
      (fs/create-dirs (fs/path dir "sub" "deep"))
      (spit (str (fs/path dir "deps.edn")) "{}")
      (spit (str (fs/path dir "sub" "deep" "a.clj")) "(ns a)")
      (is (= (str (fs/real-path dir))
             (lsp/detect-project-root (str (fs/path dir "sub" "deep" "a.clj")))))
      (finally (fs/delete-tree dir)))))

(deftest a-nested-project-wins-over-the-one-containing-it
  (testing "so a monorepo sub-project gets its own bridge"
    (let [dir (fs/create-temp-dir)]
      (try
        (fs/create-dirs (fs/path dir "app"))
        (spit (str (fs/path dir "deps.edn")) "{}")
        (spit (str (fs/path dir "app" "bb.edn")) "{}")
        (spit (str (fs/path dir "app" "a.clj")) "(ns a)")
        (is (= (str (fs/real-path (fs/path dir "app")))
               (lsp/detect-project-root (str (fs/path dir "app" "a.clj")))))
        (finally (fs/delete-tree dir))))))

(deftest a-directory-inside-a-project-resolves-to-the-project
  (testing "so `cd src && clj-skill lsp status` finds the bridge started from the root"
    (let [dir (fs/create-temp-dir)]
      (try
        (fs/create-dirs (fs/path dir "src" "app"))
        (spit (str (fs/path dir "deps.edn")) "{}")
        (is (= (str (fs/real-path dir))
               (lsp/detect-project-root (str (fs/path dir "src" "app")))))
        (finally (fs/delete-tree dir))))))

(deftest an-explicit-root-wins-and-is-made-real
  (let [dir (fs/create-temp-dir)]
    (try
      (is (= (str (fs/real-path dir)) (lsp/resolve-root {:project-root (str dir)})))
      (finally (fs/delete-tree dir)))))

(deftest a-file-outside-any-project-is-refused
  (testing "falling back to the working directory would index $HOME"
    (let [dir (fs/create-temp-dir)]
      (try
        (spit (str (fs/path dir "a.clj")) "(ns a)")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"--project-root"
                              (lsp/resolve-root {:file (str (fs/path dir "a.clj"))})))
        (finally (fs/delete-tree dir))))))

(deftest a-missing-file-is-named-as-missing
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no such file: /no/such.clj"
                        (lsp/resolve-root {:file "/no/such.clj"}))))

(deftest the-queried-symbol-is-the-one-under-the-column
  (let [text "(defn greet [n] (c/greet n))"]
    (is (= "defn" (lsp/symbol-at text 2)))
    (is (= "greet" (lsp/symbol-at text 7)))
    (is (= "greet" (lsp/symbol-at text 11)))
    (is (= "c/greet" (lsp/symbol-at text 18)))
    (testing "a delimiter, whitespace or a column past the end is no symbol"
      (is (nil? (lsp/symbol-at text 1)))
      (is (nil? (lsp/symbol-at text 6)))
      (is (nil? (lsp/symbol-at text 99))))))

(deftest a-branch-switch-reindexes-instead-of-answering-stale
  (testing "re-reading thousands of files one by one takes several stale answers"
    (let [calls (atom [])
          replies (atom [{:sync {:reindex 1700}} {:sync {:synced 0} :references []}])]
      (with-redefs [clojure-skill.lsp/ensure! (fn [_] (swap! calls conj :ensure))
                    clojure-skill.lsp/stop! (fn [_] (swap! calls conj :stop))
                    clojure-skill.lsp/send-command (fn [_ _] (swap! calls conj :send)
                                                     (let [r (first @replies)] (swap! replies rest) r))]
        (let [resp (with-out-str (is (= [] (:references (#'clojure-skill.lsp/query "/r" {:command "references"})))))]
          (is (re-find #"1700 files changed" resp))
          (is (= [:ensure :send :stop :ensure :send] @calls)))))))
