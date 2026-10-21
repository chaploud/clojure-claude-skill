(ns clojure-skill.repl-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure-skill.repl :as repl]))

(deftest listening-ports-are-read-from-lsof-output
  (is (= [7888 7889]
         (repl/parse-lsof-ports
          (str "java 1 me 5u IPv6 0t0 TCP *:7888 (LISTEN)\n"
               "bb   2 me 6u IPv4 0t0 TCP 127.0.0.1:7889 (LISTEN)\n")))))

(deftest established-connections-are-not-mistaken-for-servers
  (is (empty? (repl/parse-lsof-ports "java 1 me 7u IPv4 0t0 TCP 127.0.0.1:5000->127.0.0.1:6000 (ESTABLISHED)"))))

(deftest a-port-listed-twice-is-reported-once
  (testing "lsof prints one row per address family for a dual-stack listener"
    (is (= [7888] (repl/parse-lsof-ports
                   (str "java 1 me 5u IPv6 0t0 TCP *:7888 (LISTEN)\n"
                        "java 1 me 6u IPv4 0t0 TCP *:7888 (LISTEN)\n"))))))

(deftest a-bracketed-ipv6-address-is-a-listening-port
  (testing "a server bound only to ::1 would otherwise be invisible to discovery"
    (is (= [7888] (repl/parse-lsof-ports "java 1 me 5u IPv6 0t0 TCP [::1]:7888 (LISTEN)")))
    (is (= [7888] (repl/parse-lsof-ports "java 1 me 5u IPv6 0t0 TCP [::]:7888 (LISTEN)")))))

(deftest no-output-yields-no-ports
  (is (empty? (repl/parse-lsof-ports nil)))
  (is (empty? (repl/parse-lsof-ports ""))))

(deftest an-exception-in-any-form-fails-the-eval
  (is (repl/failed-eval? {:ex "class java.lang.ArithmeticException" :status ["eval-error"]}))
  (is (repl/failed-eval? {:status ["eval-error" "done"]}))
  (is (not (repl/failed-eval? {:value "1" :ns "user"})))
  (is (not (repl/failed-eval? {:status ["done"]}))))

(deftest output-past-the-cap-is-cut-and-says-how-much-was-dropped
  (let [out (with-out-str (repl/print-messages [{:out "abcdef"} {:value "123"}] :clj 4 (atom false)))]
    (is (str/starts-with? out "abcd\n"))
    (is (not (str/includes? out "123")))
    (is (str/includes? out "output truncated: 9 more characters"))))

(deftest a-cap-of-zero-prints-everything
  (is (str/includes? (with-out-str (repl/print-messages [{:out (apply str (repeat 10 "x"))}] :clj 0 (atom false)))
                     "xxxxxxxxxx")))

(deftest the-namespace-divider-is-printed-once-with-the-final-namespace
  (let [out (with-out-str (repl/print-messages [{:value "1" :ns "user"} {:value "2" :ns "demo.core"}] :clj 100 (atom false)))]
    (is (= 1 (count (re-seq #"\*========" out))))
    (is (str/includes? out "demo.core | clj"))))

(deftest reading-stops-once-the-deadline-has-passed
  (testing "a form that keeps printing after the interrupt must not hold the command"
    (let [timed-out? (atom false)
          msgs (map-indexed (fn [i m] (when (= i 2) (reset! timed-out? true)) m)
                            (repeat {:out "spam\n"}))]
      (is (= 2 (count (re-seq #"spam" (with-out-str (repl/print-messages msgs :clj 0 timed-out?)))))))))

(deftest only-jvm-and-babashka-listeners-are-candidates
  (is (= [7888] (repl/parse-lsof-ports
                 (str "java   1 me 5u IPv6 0t0 TCP *:7888 (LISTEN)\n"
                      "Python 2 bbuser 6u IPv4 0t0 TCP 127.0.0.1:8000 (LISTEN)\n")))))

(deftest a-server-started-in-a-parent-directory-belongs-to-this-one
  (let [servers [{:port 1 :project-dir "/w/app"} {:port 2 :project-dir "/w/other"} {:port 3}]]
    (is (= [1] (map :port (filter :matches-cwd (repl/mark-this-project servers "/w/app/src/demo")))))
    (is (= [1] (map :port (filter :matches-cwd (repl/mark-this-project servers "/w/app")))))))

(deftest a-sibling-whose-name-extends-the-project-dir-is-not-inside-it
  (is (empty? (filter :matches-cwd (repl/mark-this-project [{:port 1 :project-dir "/w/app"}] "/w/app2")))))

(deftest the-deepest-enclosing-server-wins-and-a-tie-stays-ambiguous
  (is (= [2] (map :port (filter :matches-cwd (repl/mark-this-project [{:port 1 :project-dir "/w"} {:port 2 :project-dir "/w/app"}] "/w/app/src")))))
  (is (= [1 2] (map :port (filter :matches-cwd (repl/mark-this-project [{:port 1 :project-dir "/w/app"} {:port 2 :project-dir "/w/app"}] "/w/app/src"))))))
