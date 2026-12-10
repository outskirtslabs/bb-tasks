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

(deftest dependency-counts-and-formatting
  (let [clojure-only (str/join "\n"
                               ["org.clojure/clojure 1.12.8"
                                "  . org.clojure/spec.alpha 0.5.238"
                                "  . org.clojure/core.specs.alpha 0.4.74"])
        one-direct   (str clojure-only "\ncom.example/only 0.1.0")
        overlapping  (str/join "\n"
                               ["org.clojure/clojure 1.12.8"
                                "  . org.clojure/spec.alpha 0.5.238"
                                "  . org.clojure/core.specs.alpha 0.4.74"
                                "com.example/a 1.0.0"
                                "  . com.example/b 2.0.0"
                                "  . com.example/c 3.0.0"
                                "com.example/b 2.0.0"])]
    (is (= {:total 0 :direct 0 :transitive 0}
           (sut/dependency-counts (sut/dependency-lines clojure-only))))
    (is (= "0 dependencies"
           (sut/format-counts (sut/dependency-counts (sut/dependency-lines clojure-only)))))

    (is (= {:total 1 :direct 1 :transitive 0}
           (sut/dependency-counts (sut/dependency-lines one-direct))))
    (is (= "1 dependency (1 direct, 0 transitive)"
           (sut/format-counts (sut/dependency-counts (sut/dependency-lines one-direct)))))

    (testing "dependency appearing both directly and transitively counts once as direct"
      (is (= {:total 3 :direct 2 :transitive 1}
             (sut/dependency-counts (sut/dependency-lines overlapping))))
      (is (= "3 dependencies (2 direct, 1 transitive)"
             (sut/format-counts (sut/dependency-counts (sut/dependency-lines overlapping))))))

    (testing "including clojure counts clojure and its bundled spec deps"
      (is (= {:total 3 :direct 1 :transitive 2}
             (sut/dependency-counts (sut/dependency-lines clojure-only) #{}))))))

(deftest inspect-count-defaults-to-runtime-and-supports-flags
  (let [seen-opts (atom nil)]
    (with-redefs [sut/fetch-tree! (fn [opts]
                                    (reset! seen-opts opts)
                                    sample-tree)]
      (testing "default count uses empty aliases (runtime only) and excludes clojure"
        (let [out (with-out-str (is (= 0 (sut/inspect! ["count"]))))]
          (is (= {:aliases []} @seen-opts))
          (is (= "2 dependencies (1 direct, 1 transitive)\n" out))))

      (testing "--include-clojure includes clojure and spec deps"
        (let [out (with-out-str (is (= 0 (sut/inspect! ["count" "--include-clojure"]))))]
          (is (= {:aliases []} @seen-opts))
          (is (= "5 dependencies (2 direct, 3 transitive)\n" out))))

      (testing "--aliases forwards aliases to fetch-tree!"
        (let [out (with-out-str (is (= 0 (sut/inspect! ["count" "--aliases" ":dev,:test"]))))]
          (is (= {:aliases [:dev :test]} @seen-opts))
          (is (= "2 dependencies (1 direct, 1 transitive)\n" out))))

      (testing "invalid count flag returns 1 with usage"
        (let [err (java.io.StringWriter.)]
          (binding [*err* err]
            (is (= 1 (sut/inspect! ["count" "--bogus"]))))
          (is (str/includes? (str err) "Usage: bb deps")))))))
