(ns clojure-skill.hook-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [clojure-skill.hook :as hook]))

(defn- temp-clj [content]
  (let [f (str (fs/create-temp-file {:suffix ".cljs"}))]
    (spit f content)
    f))

(defn- edit! [file session before after]
  (spit file before)
  (hook/process-hook {:hook_event_name "PreToolUse" :tool_name "Edit"
                      :session_id session :tool_input {:file_path file}})
  (spit file after)
  (hook/process-hook {:hook_event_name "PostToolUse" :tool_name "Edit" :session_id session
                      :tool_input {:file_path file} :tool_response {:ok true}}))

(deftest a-balanced-write-is-left-to-the-permission-flow
  (testing "allow would skip the user's prompt"
    (is (nil? (hook/process-hook {:hook_event_name "PreToolUse" :tool_name "Write"
                                  :tool_input {:file_path "a.clj" :content "(defn f [x]\n  (inc x"}})))))

(deftest an-unfixable-write-is-denied
  (is (= "deny" (get-in (hook/process-hook {:hook_event_name "PreToolUse" :tool_name "Write"
                                            :tool_input {:file_path "a.clj" :content "(def a \"oops)"}})
                        [:hookSpecificOutput :permissionDecision]))))

(deftest a-write-repaired-on-disk-tells-the-agent-to-re-read
  (let [f (temp-clj "(defn f [x]\n  (inc x")
        out (hook/process-hook {:hook_event_name "PostToolUse" :tool_name "Write"
                                :tool_input {:file_path f} :tool_response {:ok true}})]
    (is (= "(defn f [x]\n  (inc x))" (slurp f)))
    (is (re-find #"Re-read" (get-in out [:hookSpecificOutput :additionalContext])))))

(deftest an-edit-to-a-file-with-a-javascript-only-regex-stands
  (let [f (temp-clj "")
        out (edit! f "hook-test-regex" "(def r #\"[^]\")\n(def x 1)\n" "(def r #\"[^]\")\n(def x 2)\n")]
    (is (nil? out))
    (is (= "(def r #\"[^]\")\n(def x 2)\n" (slurp f)))))

(deftest an-unfixable-edit-is-rolled-back
  (let [f (temp-clj "")
        out (edit! f "hook-test-revert" "(def a 1)\n" "(def a \"oops)\n")]
    (is (= "block" (:decision out)))
    (is (= "(def a 1)\n" (slurp f)))))
