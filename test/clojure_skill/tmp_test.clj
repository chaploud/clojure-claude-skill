(ns clojure-skill.tmp-test
  (:require [clojure.test :refer [deftest is]]
            [clojure-skill.tmp :as tmp]))

(deftest the-nrepl-session-file-does-not-depend-on-the-working-directory
  (let [here (System/getProperty "user.dir")
        target {:host "127.0.0.1" :port 7888}
        a (tmp/nrepl-target-file target)]
    (try
      (System/setProperty "user.dir" "/")
      (is (= a (tmp/nrepl-target-file target)))
      (finally (System/setProperty "user.dir" here)))))

(deftest the-nrepl-session-file-is-outside-what-the-stop-hook-deletes
  (is (not (.startsWith (tmp/nrepl-target-file {:host "h" :port 1}) (tmp/session-root {})))))
