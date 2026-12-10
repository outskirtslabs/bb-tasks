(ns ol.bb-tasks.deps-list-test
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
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

(deftest inspect-formats-tree-flat-and-why-with-runtime-default
  (let [seen-opts (atom nil)]
    (with-redefs [sut/fetch-tree! (fn [opts]
                                    (reset! seen-opts opts)
                                    sample-tree)]
      (testing "tree output defaults to runtime only (empty aliases)"
        (let [out (with-out-str (is (= 0 (sut/inspect! []))))]
          (is (= {:aliases []} @seen-opts))
          (is (str/includes? out "├── org.clojure/spec.alpha 0.5.238"))
          (is (str/includes? out "└── com.example/util 0.2.0"))))

      (testing "flat output is sorted, distinct, and supports --all"
        (let [out (with-out-str (is (= 0 (sut/inspect! ["flat" "--all"]))))]
          (is (= {:aliases [] :all? true} @seen-opts))
          (is (= ["com.example/app 1.0.0"
                  "com.example/util 0.2.0"
                  "org.clojure/clojure 1.12.0"
                  "org.clojure/core.specs.alpha 0.4.74"
                  "org.clojure/spec.alpha 0.5.238"]
                 (str/split-lines out)))))

      (testing "why output prints chains and accepts --aliases"
        (let [out (with-out-str (is (= 0 (sut/inspect! ["why" "com.example/util" "--aliases" ":dev,:test"]))))]
          (is (= {:aliases [:dev :test]} @seen-opts))
          (is (= "com.example/app 1.0.0\n└── com.example/util 0.2.0\n" out))))

      (testing "--help prints usage and returns 0"
        (let [out (with-out-str (is (= 0 (sut/inspect! ["--help"]))))]
          (is (str/includes? out "Usage: bb deps"))))

      (testing "combining --all and --aliases returns 1"
        (let [err (java.io.StringWriter.)]
          (binding [*err* err]
            (is (= 1 (sut/inspect! ["--all" "--aliases" ":dev"]))))
          (is (str/includes? (str err) "Cannot combine"))))

      (testing "invalid arguments print usage to stderr and return 1"
        (let [err (java.io.StringWriter.)]
          (binding [*err* err]
            (is (= 1 (sut/inspect! ["bogus"]))))
          (is (str/includes? (str err) "Usage: bb deps")))))))

(deftest build-tree-command-handles-runtime-aliases-and-all
  (let [tmp (fs/create-temp-dir {:prefix "bb-tasks-deps-list-"})]
    (try
      (spit (str (fs/path tmp "deps.edn"))
            (pr-str {:deps    {'com.example/runtime {:mvn/version "1.0.0"}}
                     :aliases {:dev   {:extra-deps {'dev/tool {:mvn/version "0.1.0"}}}
                               :test  {:extra-deps {'test/runner {:mvn/version "0.2.0"}}}
                               :build {:deps {'build/tool {:mvn/version "0.3.0"}}}
                               :neil  {:project {:name 'com.example/app}}}}))
      (testing "runtime default passes no :aliases"
        (is (= ["clojure" "-X:deps" "tree"]
               (sut/build-tree-command {:project-root (str tmp)}))))

      (testing "explicit :aliases passes :aliases"
        (is (= ["clojure" "-X:deps" "tree" ":aliases" "[:dev :test]"]
               (sut/build-tree-command {:project-root (str tmp) :aliases [:dev :test]}))))

      (testing ":all? passes :extra-deps aliases via :aliases and :deps/:replace-deps via :extra"
        (let [cmd   (sut/build-tree-command {:project-root (str tmp) :all? true})
              pairs (apply hash-map (map edn/read-string (drop 3 cmd)))]
          (is (= ["clojure" "-X:deps" "tree"] (subvec cmd 0 3)))
          (is (= [:dev :test] (:aliases pairs)))
          (is (= {:deps {'build/tool {:mvn/version "0.3.0"}}} (:extra pairs)))))
      (finally
        (fs/delete-tree tmp)))))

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

      (testing "--aliases forwards single keyword or comma-separated aliases to fetch-tree!"
        (let [out (with-out-str (is (= 0 (sut/inspect! ["count" "--aliases" ":dev"]))))]
          (is (= {:aliases [:dev]} @seen-opts))
          (is (= "2 dependencies (1 direct, 1 transitive)\n" out)))
        (let [out (with-out-str (is (= 0 (sut/inspect! ["count" "--aliases" ":dev,:test"]))))]
          (is (= {:aliases [:dev :test]} @seen-opts))
          (is (= "2 dependencies (1 direct, 1 transitive)\n" out))))

      (testing "--all sets :all? true"
        (let [out (with-out-str (is (= 0 (sut/inspect! ["count" "--all"]))))]
          (is (= {:aliases [] :all? true} @seen-opts))
          (is (= "2 dependencies (1 direct, 1 transitive)\n" out))))

      (testing "invalid count flag returns 1 with usage"
        (let [err (java.io.StringWriter.)]
          (binding [*err* err]
            (is (= 1 (sut/inspect! ["count" "--bogus"]))))
          (is (str/includes? (str err) "Usage: bb deps")))))))
