(ns ol.bb-tasks.datomic-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ol.bb-tasks.datomic :as sut]))

(deftest transactor-properties-uses-configured-data-dir
  (testing "default data dir"
    (let [props (sut/transactor-properties "dev" 4334)]
      (is (str/includes? props "sql-url=jdbc:sqlite:./data/dev/sqlite.db"))
      (is (str/includes? props "data-dir=./data/dev/data"))))

  (testing "custom relative data dir"
    (let [props (sut/transactor-properties "var/datomic" "staging" 4336)]
      (is (str/includes? props "port=4336"))
      (is (str/includes? props "sql-url=jdbc:sqlite:./var/datomic/staging/sqlite.db"))
      (is (str/includes? props "data-dir=./var/datomic/staging/data")))))

(deftest create-and-list-respect-custom-data-dir
  (let [tmp-dir (str (fs/create-temp-dir {:prefix "bb-tasks-datomic-"}))
        calls   (atom [])]
    (try
      (with-redefs [sut/run        (fn [& args] (swap! calls conj args))
                    sut/port-taken? (constantly false)]
        (sut/dispatch! {:data-dir tmp-dir} ["create" "alpha" "--port" "4339"])
        (is (fs/exists? (fs/path tmp-dir "alpha" "transactor.properties")))
        (is (fs/exists? (fs/path tmp-dir "alpha" "logback.xml")))
        (is (= 1 (count @calls)))
        (is (= "sqlite3" (second (first @calls))))
        (is (= (str (fs/path tmp-dir "alpha" "sqlite.db")) (nth (first @calls) 2)))
        (let [out (with-out-str (sut/dispatch! {:data-dir tmp-dir} ["list"]))]
          (is (str/includes? out "alpha"))
          (is (str/includes? out "sqlite"))
          (is (str/includes? out "4339"))
          (is (str/includes? out (str (fs/path tmp-dir "alpha" "sqlite.db")))))
        (let [cli-out (with-out-str (sut/-main "list" "--data-dir" tmp-dir))]
          (is (str/includes? cli-out "alpha"))))
      (finally
        (fs/delete-tree tmp-dir)))))

(deftest main-accepts-leading-options-map
  (let [out (with-out-str (sut/-main {:data-dir "state/datomic"} "help"))]
    (is (str/includes? out "./state/datomic/<name>/sqlite.db"))
    (is (str/includes? out "jdbc:sqlite:./state/datomic/dev/sqlite.db"))))

(deftest list-handles-missing-data-dir
  (let [missing (str (fs/path (fs/temp-dir) (str "nonexistent-datomic-" (random-uuid))))]
    (is (= "" (with-out-str (sut/dispatch! {:data-dir missing} ["list"]))))))
