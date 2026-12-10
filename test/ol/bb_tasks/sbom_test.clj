(ns ol.bb-tasks.sbom-test
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ol.bb-tasks.sbom :as sut]))

(deftest project-metadata-derives-neil-and-falls-back-on-todo
  (testing "uses valid :neil metadata for libraries"
    (let [tmp (fs/create-temp-dir {:prefix "bb-tasks-sbom-"})]
      (try
        (spit (str (fs/path tmp "deps.edn"))
              (pr-str {:aliases {:neil {:project {:name    'com.outskirtslabs/sfv
                                                  :version "0.2.0"}}}}))
        (is (= {:group   "com.outskirtslabs"
                :name    "sfv"
                :version "0.2.0"
                :type    "library"
                :purl    "pkg:maven/com.outskirtslabs/sfv@0.2.0?type=jar&repository_url=https://repo.clojars.org/"}
               (sut/project-metadata (str tmp) "deps.edn")))
        (finally
          (fs/delete-tree tmp)))))

  (testing "ignores TODO placeholders and falls back to directory name"
    (let [tmp (fs/create-temp-dir {:prefix "bb-tasks-sbom-todo-"})
          dir-name (str (fs/file-name tmp))]
      (try
        (spit (str (fs/path tmp "deps.edn"))
              (pr-str {:aliases {:neil {:project {:name    'com.outskirtslabs/TODO
                                                  :version "0.0.TODO"}}}}))
        (let [meta (sut/project-metadata (str tmp) "deps.edn")]
          (is (= dir-name (:group meta)))
          (is (= dir-name (:name meta)))
          (is (= "application" (:type meta)))
          (is (str/starts-with? (:purl meta) (str "pkg:generic/" dir-name "/" dir-name "@"))))
        (finally
          (fs/delete-tree tmp))))))

(deftest build-command-constructs-isolated-sdeps-invocation
  (let [tmp (fs/create-temp-dir {:prefix "bb-tasks-sbom-cmd-"})]
    (try
      (spit (str (fs/path tmp "deps.edn"))
            (pr-str {:aliases {:neil {:project {:name    'com.outskirtslabs/example
                                                :version "1.2.3"}}}}))
      (testing "defaults to runtime-only aliases [] and sbom.json"
        (let [cmd   (sut/build-command {:project-root (str tmp)})
              sdeps (edn/read-string (nth cmd 3))
              pairs (apply hash-map (map edn/read-string (drop 5 cmd)))]
          (is (= ["clojure" "-Srepro" "-Sdeps"] (subvec cmd 0 3)))
          (is (= "-T:cdxgen" (nth cmd 4)))
          (is (= sut/default-cdxgen-dep (get-in sdeps [:aliases :cdxgen :replace-deps])))
          (is (= [] (get-in sdeps [:aliases :cdxgen :replace-paths])))
          (is (= [] (:aliases pairs)))
          (is (= "sbom.json" (:out-file pairs)))
          (is (= "com.outskirtslabs" (:group pairs)))
          (is (= "example" (:name pairs)))
          (is (= "1.2.3" (:version pairs)))
          (is (= "library" (:type pairs)))))

      (testing "stdout mode silences cdxgen progress noise"
        (let [cmd (sut/build-command {:project-root (str tmp) :out-file "-"})]
          (is (some #{"-J-Dcdxgen.progress.silent=true"} cmd))))

      (testing ":aliases :all omits :aliases so clj-cdxgen includes every alias"
        (let [cmd   (sut/build-command {:project-root (str tmp) :aliases :all})
              pairs (apply hash-map (map edn/read-string (drop 5 cmd)))]
          (is (not (contains? pairs :aliases)))))
      (finally
        (fs/delete-tree tmp)))))

(deftest dispatch-parses-flags-and-handles-help
  (testing "--help prints usage and returns 0"
    (let [out (with-out-str (is (= 0 (sut/dispatch! ["--help"]))))]
      (is (str/includes? out "Usage: bb sbom"))))

  (testing "unknown flag prints error to stderr and returns 1"
    (let [err (java.io.StringWriter.)]
      (binding [*err* err]
        (is (= 1 (sut/dispatch! ["--bogus"]))))
      (is (str/includes? (str err) "Error:"))))

  (testing "forwards parsed options to generate!"
    (let [seen (atom nil)]
      (with-redefs [sut/generate! (fn [opts] (reset! seen opts) 0)]
        (is (= 0 (sut/dispatch! ["-o" "-" "--aliases" ":dev,:test" "--no-pretty"])))
        (is (= "-" (:out-file @seen)))
        (is (= [:dev :test] (:aliases @seen)))
        (is (= false (:pretty? @seen)))

        (is (= 0 (sut/dispatch! ["--aliases" "all" "--exclude-aliases" ":dev"])))
        (is (= :all (:aliases @seen)))
        (is (= [:dev] (:exclude-aliases @seen)))

        (is (= 0 (sut/dispatch! ["--aliases" ":dev"])))
        (is (= [:dev] (:aliases @seen)))

        (is (= 0 (sut/dispatch! ["--all"])))
        (is (= :all (:aliases @seen)))))))
