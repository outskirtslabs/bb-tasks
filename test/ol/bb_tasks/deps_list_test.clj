(ns ol.bb-tasks.deps-list-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ol.bb-tasks.deps-list :as sut]))

(def sample-tree
  (str/join
   "\n"
   ["org.clojure/clojure 1.12.0"
    "  . org.clojure/spec.alpha 0.5.238"
    "  . org.clojure/core.specs.alpha 0.4.74"
    "com.example/app 1.0.0"
    "  . org.clojure/clojure 1.12.0"
    "    X org.clojure/spec.alpha 0.5.238 :older-version"
    "  . com.example/util 0.2.0"]))

(deftest dependency-lines-parses-depth-and-skips-omitted
  (is (= [{:depth 0 :dependency "org.clojure/clojure 1.12.0"}
          {:depth 1 :dependency "org.clojure/spec.alpha 0.5.238"}
          {:depth 1 :dependency "org.clojure/core.specs.alpha 0.4.74"}
          {:depth 0 :dependency "com.example/app 1.0.0"}
          {:depth 1 :dependency "org.clojure/clojure 1.12.0"}
          {:depth 1 :dependency "com.example/util 0.2.0"}]
         (sut/dependency-lines sample-tree))))

(deftest dependency-paths-finds-all-matching-chains
  (let [lines (sut/dependency-lines sample-tree)]
    (is (= [["org.clojure/clojure 1.12.0"]
            ["com.example/app 1.0.0" "org.clojure/clojure 1.12.0"]]
           (sut/dependency-paths lines "org.clojure/clojure")))
    (is (= [["com.example/app 1.0.0" "com.example/util 0.2.0"]]
           (sut/dependency-paths lines "com.example/util")))))

(deftest inspect-formats-tree-flat-and-why
  (with-redefs [sut/fetch-tree! (constantly sample-tree)]
    (testing "tree output"
      (let [out (with-out-str (is (= 0 (sut/inspect! []))))]
        (is (str/includes? out "├── org.clojure/spec.alpha 0.5.238"))
        (is (str/includes? out "└── com.example/util 0.2.0"))))

    (testing "flat output is sorted and distinct"
      (let [out (with-out-str (is (= 0 (sut/inspect! ["flat"]))))]
        (is (= ["com.example/app 1.0.0"
                "com.example/util 0.2.0"
                "org.clojure/clojure 1.12.0"
                "org.clojure/core.specs.alpha 0.4.74"
                "org.clojure/spec.alpha 0.5.238"]
               (str/split-lines out)))))

    (testing "why output prints chains"
      (let [out (with-out-str (is (= 0 (sut/inspect! ["why" "com.example/util"]))))]
        (is (= "com.example/app 1.0.0\n└── com.example/util 0.2.0\n" out))))

    (testing "invalid arguments print usage to stderr and return 1"
      (let [err (java.io.StringWriter.)]
        (binding [*err* err]
          (is (= 1 (sut/inspect! ["bogus"]))))
        (is (str/includes? (str err) "Usage: bb deps"))))))
