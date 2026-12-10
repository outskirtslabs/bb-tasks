(ns ol.bb-tasks.sbom-test
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ol.bb-tasks.sbom :as sut]))

(deftest project-metadata-derives-neil-and-falls-back-on-todo
  (testing "uses valid :neil metadata including SPDX license for libraries"
    (let [tmp (fs/create-temp-dir {:prefix "bb-tasks-sbom-"})]
      (try
        (spit (str (fs/path tmp "deps.edn"))
              (pr-str {:aliases {:neil {:project {:name    'com.outskirtslabs/sfv
                                                  :license {:id "MIT"}
                                                  :version "0.2.0"}}}}))
        (is (= {:group   "com.outskirtslabs"
                :name    "sfv"
                :version "0.2.0"
                :type    "library"
                :license "MIT"
                :purl    "pkg:maven/com.outskirtslabs/sfv@0.2.0?type=jar&repository_url=https://repo.clojars.org/"}
               (sut/project-metadata (str tmp) "deps.edn")))
        (is (= "target/sfv-0.2.0.cdx.json"
               (sut/default-out-file (sut/project-metadata (str tmp) "deps.edn"))))
        (finally
          (fs/delete-tree tmp)))))

  (testing "ignores TODO placeholders and falls back to directory name"
    (let [tmp (fs/create-temp-dir {:prefix "bb-tasks-sbom-todo-"})
          dir-name (str (fs/file-name tmp))]
      (try
        (spit (str (fs/path tmp "deps.edn"))
              (pr-str {:aliases {:neil {:project {:name    'com.outskirtslabs/TODO
                                                  :license {:id "TODO"}
                                                  :version "0.0.TODO"}}}}))
        (let [meta (sut/project-metadata (str tmp) "deps.edn")]
          (is (= dir-name (:group meta)))
          (is (= dir-name (:name meta)))
          (is (= "application" (:type meta)))
          (is (nil? (:license meta)))
          (is (str/starts-with? (:purl meta) (str "pkg:generic/" dir-name "/" dir-name "@"))))
        (finally
          (fs/delete-tree tmp))))))

(deftest build-command-constructs-isolated-sdeps-invocation
  (let [tmp (fs/create-temp-dir {:prefix "bb-tasks-sbom-cmd-"})]
    (try
      (spit (str (fs/path tmp "deps.edn"))
            (pr-str {:aliases {:neil {:project {:name    'com.outskirtslabs/example
                                                :version "1.2.3"}}}}))
      (testing "defaults to runtime-only aliases [] and streams raw JSON via stdout silently"
        (let [cmd   (sut/build-command {:project-root (str tmp)})
              sdeps (edn/read-string (nth cmd 4))
              pairs (apply hash-map (map edn/read-string (drop 6 cmd)))]
          (is (= ["clojure" "-Srepro" "-J-Dcdxgen.progress.silent=true" "-Sdeps"]
                 (subvec cmd 0 4)))
          (is (= "-T:cdxgen" (nth cmd 5)))
          (is (= sut/default-cdxgen-dep (get-in sdeps [:aliases :cdxgen :replace-deps])))
          (is (= [] (get-in sdeps [:aliases :cdxgen :replace-paths])))
          (is (= [] (:aliases pairs)))
          (is (= "-" (:out-file pairs)))
          (is (= "com.outskirtslabs" (:group pairs)))
          (is (= "example" (:name pairs)))
          (is (= "1.2.3" (:version pairs)))
          (is (= "library" (:type pairs)))))

      (testing ":aliases :all omits :aliases so clj-cdxgen includes every alias"
        (let [cmd   (sut/build-command {:project-root (str tmp) :aliases :all})
              pairs (apply hash-map (map edn/read-string (drop 6 cmd)))]
          (is (not (contains? pairs :aliases)))))
      (finally
        (fs/delete-tree tmp)))))

(deftest normalize-bom-fixes-cdxgen-defects
  (let [self-ref "pkg:maven/com.outskirtslabs/sfv@0.2.0?type=jar&repository_url=https://repo.clojars.org/"
        raw      {:bomFormat    "CycloneDX"
                  :specVersion  "1.6"
                  :serialNumber "urn:uuid:8e967257-36da-4858-b1c1-60722d9fc469"
                  :metadata     {:tools     {:components [{:name "clj-cdxgen" :version "unknown"}]}
                                 :component {:bom-ref self-ref :name "sfv" :version "0.2.0"}}
                  :components   [{:bom-ref self-ref
                                  :name    "sfv"
                                  :version "0.2.0"
                                  :hashes  [{:alg "SHA-256" :content "0.2.0"}]}
                                 {:bom-ref "pkg:maven/org.clojure/clojure@1.12.8"
                                  :name    "clojure"
                                  :hashes  [{:alg     "SHA-256"
                                             :content "7fbd2337e34ac57cb501d1b2238ca2544535e2cd62de271d3800f8d2afcfffb7"}]}]}]
    (testing "drops invalid self SHA-256 when no JAR is present, sets tool version, license, and fresh UUID"
      (let [fixed (sut/normalize-bom raw {:tool-version "0.1.13" :license "MIT"})]
        (is (not= (:serialNumber raw) (:serialNumber fixed)))
        (is (str/starts-with? (:serialNumber fixed) "urn:uuid:"))
        (is (= "0.1.13" (get-in fixed [:metadata :tools :components 0 :version])))
        (is (= [{:license {:id "MIT"}}] (get-in fixed [:metadata :component :licenses])))
        (is (= [{:license {:id "MIT"}}] (get-in fixed [:components 0 :licenses])))
        (is (not (contains? (get-in fixed [:components 0]) :hashes)))
        (is (= "7fbd2337e34ac57cb501d1b2238ca2544535e2cd62de271d3800f8d2afcfffb7"
               (get-in fixed [:components 1 :hashes 0 :content])))))

    (testing "replaces bogus self SHA-256 with real JAR digest when provided"
      (let [jar-sha (apply str (repeat 64 "a"))
            fixed   (sut/normalize-bom raw {:serial-number   "urn:uuid:test"
                                            :tool-version    "0.1.13"
                                            :artifact-sha256 jar-sha})]
        (is (= "urn:uuid:test" (:serialNumber fixed)))
        (is (= [{:alg "SHA-256" :content jar-sha}]
               (get-in fixed [:components 0 :hashes])))))))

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
