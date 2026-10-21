(ns clojure-skill.files-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [clojure-skill.files :as files]))

(deftest recognises-every-clojure-dialect
  (doseq [ext ["clj" "cljs" "cljc" "cljd" "bb" "lpy" "edn"]]
    (is (files/clojure-file? (str "a/b." ext)) ext))
  (is (not (files/clojure-file? "a/b.md")))
  (is (not (files/clojure-file? "a/b.java"))))

(deftest extension-check-is-case-insensitive
  (is (files/clojure-file? "A.CLJ")))

(deftest recognises-a-babashka-script-without-an-extension
  (let [file (fs/create-temp-file)]
    (try
      (spit (str file) "#!/usr/bin/env bb\n(println 1)\n")
      (is (files/clojure-file? (str file)))
      (finally (fs/delete-if-exists file)))))

(deftest a-file-given-explicitly-is-kept-whatever-its-name
  (testing "so that `outline some-script` works on an extensionless file"
    (let [file (fs/create-temp-file)]
      (try
        (is (= [(str file)] (files/source-files [(str file)])))
        (finally (fs/delete-if-exists file))))))

(deftest walking-a-directory-skips-build-and-vendor-output
  (let [dir (fs/create-temp-dir)]
    (try
      (fs/create-dirs (fs/path dir "src"))
      (fs/create-dirs (fs/path dir "node_modules"))
      (fs/create-dirs (fs/path dir "target"))
      (spit (str (fs/path dir "src" "a.clj")) "(ns a)")
      (spit (str (fs/path dir "node_modules" "b.clj")) "(ns b)")
      (spit (str (fs/path dir "target" "c.clj")) "(ns c)")
      (spit (str (fs/path dir "src" "d.md")) "not clojure")
      (is (= 1 (count (files/source-files [(str dir)]))))
      (finally (fs/delete-tree dir)))))

(defn- with-tree [files f]
  (let [dir (fs/create-temp-dir)]
    (try
      (doseq [[path content] files]
        (fs/create-dirs (fs/parent (fs/path dir path)))
        (spit (str (fs/path dir path)) content))
      (f dir)
      (finally (fs/delete-tree dir)))))

(defn- names [paths] (set (map #(str (fs/file-name %)) paths)))

(deftest a-project-inside-a-directory-named-like-build-output-is-still-walked
  (with-tree {"out/proj/src/a.clj" "(ns a)"}
    (fn [dir]
      (is (= #{"a.clj"} (names (files/source-files [(str (fs/path dir "out" "proj"))]))))
      (is (= #{"a.clj"} (names (files/source-files [(str (fs/path dir "out"))])))
          "the directory named is walked even if its own name is ignored"))))

(deftest another-git-checkout-below-the-root-is-not-walked
  (testing "a worktree under .claude/worktrees would repeat every match"
    (with-tree {"src/a.clj" "(ns a)"
                ".claude/worktrees/w/.git" "gitdir: elsewhere"
                ".claude/worktrees/w/src/a.clj" "(ns a)"}
      (fn [dir] (is (= 1 (count (files/source-files [(str dir)]))))))))

(deftest a-babashka-script-without-an-extension-is-found-by-walking
  (with-tree {"bin/deploy" "#!/usr/bin/env bb\n(println 1)\n"
              "bin/blob" "no newline and not a script"
              "bin/blank-first-line" "\n(println 1)"}
    (fn [dir] (is (= #{"deploy"} (names (files/source-files [(str dir)])))))))

(deftest a-symlink-loop-does-not-repeat-files
  (with-tree {"a/x.clj" "(ns x)"}
    (fn [dir]
      (fs/create-sym-link (fs/path dir "a" "up") (fs/path dir))
      (is (= 1 (count (files/source-files [(str dir)])))))))
