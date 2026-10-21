(ns clojure-skill.nrepl-client-test
  (:require [bencode.core :as b]
            [clojure.test :refer [deftest is]]
            [clojure-skill.nrepl-client :as nc]))

(defn- conn-replying [& msgs]
  (let [buf (java.io.ByteArrayOutputStream.)]
    (doseq [m msgs] (b/write-bencode buf m))
    {:input (java.io.PushbackInputStream. (java.io.ByteArrayInputStream. (.toByteArray buf)))
     :output (java.io.ByteArrayOutputStream.)}))

(deftest the-reply-ends-at-done-without-reading-the-next-message
  (is (= #{"done"}
         (:status (nc/send-op (conn-replying {"id" "1" "status" ["done"]}) {"op" "describe" "id" "1"})))))

(deftest replies-to-other-ids-are-skipped
  (is (= ["2"] (:value (nc/send-op (conn-replying {"id" "x" "value" "1"} {"id" "1" "value" "2" "status" ["done"]})
                                   {"op" "eval" "id" "1"})))))

(deftest babashka-is-not-mistaken-for-a-jvm-clojure
  (is (= :bb (nc/detect-env-type {:versions {"babashka" {} "clojure" {}}})))
  (is (= :clj (nc/detect-env-type {:versions {"clojure" {} "nrepl" {}}})))
  (is (= :unknown (nc/detect-env-type {:versions {}}))))
