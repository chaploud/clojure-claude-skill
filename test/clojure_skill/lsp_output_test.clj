(ns clojure-skill.lsp-output-test
  "The shapes an agent parses out of `clj-skill lsp`."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure-skill.lsp :as lsp]
            [clojure-skill.lsp-bridge :as bridge]))

(def ^:private print-diagnostic #'lsp/print-diagnostic)
(def ^:private uri-key->path #'lsp/uri-key->path)

(defn- rendered [diagnostic]
  (str/trim (with-out-str (print-diagnostic "f.clj" diagnostic))))

(deftest diagnostics-report-1-based-coordinates
  (testing "LSP counts from zero; editors, ripgrep and the rest of this tool do not"
    (is (= "f.clj:1:1: error: x"
           (rendered {:range {:start {:line 0 :character 0}} :severity 1 :message "x"})))
    (is (= "f.clj:10:5: warning: y"
           (rendered {:range {:start {:line 9 :character 4}} :severity 2 :message "y"})))))

(deftest an-unknown-severity-is-labelled-rather-than-dropped
  (is (str/includes? (rendered {:range {:start {:line 0 :character 0}} :severity 9 :message "z"})
                     "unknown")))

(deftest a-file-uri-that-arrived-as-a-json-key-becomes-a-usable-path
  (testing "keywordizing file:///a/b.clj splits it, so reading the name alone
            loses the leading directory"
    (is (= "/a/b.clj" (uri-key->path (keyword "file:///a/b.clj"))))
    (is (= "/a/b.clj" (uri-key->path (keyword "file:/a/b.clj"))))))

(deftest a-path-becomes-the-uri-clojure-lsp-publishes-under
  (testing "diagnostics are looked up by this string, and File.toURI's file:/a
            never equals clojure-lsp's file:///a"
    (is (= "file:///a/b.clj" (bridge/file->uri "/a/b.clj")))))

(deftest location-uris-are-percent-decoded
  (is (= "/a b/c.clj" (bridge/uri->file "file:///a%20b/c.clj")))
  (is (= "/a/b.clj" (bridge/uri->file "file:/a/b.clj")))
  (is (= "/m 2/x.jar:clojure/core.clj"
         (bridge/uri->file "zipfile:///m%202/x.jar::clojure/core.clj")))
  (is (= "/m 2/x.jar:clojure/core.clj"
         (bridge/uri->file "jar:file:/m%202/x.jar!/clojure/core.clj")))
  (is (= "/a b/c.clj" (uri-key->path (keyword "file:///a%20b/c.clj")))))

(deftest hover-drops-the-clojuredocs-examples-but-keeps-the-source
  (is (= "sig\n\ndoc\n\n----\n\n*src*"
         ((var-get #'lsp/without-examples)
          "sig\n\ndoc\n\n__Examples:__\n\n```clojure\n(str)\n```\n---\nmore\n\n__See also:__\n\nx\n\n----\n\n*src*"))))
