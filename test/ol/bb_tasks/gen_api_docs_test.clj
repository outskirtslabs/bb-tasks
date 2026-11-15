(ns ol.bb-tasks.gen-api-docs-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ol.bb-tasks.gen-api-docs :as sut]))

(deftest merge-ns-defs-collapses-identical-lang-variants
  (let [merged (#'sut/merge-ns-defs
                [{:name 'ol.dirs
                  :lang :clj
                  :filename "src/ol/dirs.cljc"
                  :row 1
                  :end-row 12
                  :doc "Shared namespace doc."
                  :meta {}}
                 {:name 'ol.dirs
                  :lang :cljs
                  :filename "src/ol/dirs.cljc"
                  :row 1
                  :end-row 12
                  :doc "Shared namespace doc."
                  :meta {}}])]
    (is (= 1 (count merged)))
    (is (= 'ol.dirs (:name (first merged))))
    (is (= [:clj :cljs] (:platforms (first merged))))
    (is (= 1 (count (:variant-groups (first merged)))))))

(deftest merge-var-defs-groups-platform-variants-under-one-entry
  (testing "identical variants collapse into one rendered entry"
    (let [merged (#'sut/merge-var-defs
                  [{:ns 'ol.dirs
                    :name 'config-home
                    :lang :clj
                    :filename "src/ol/dirs.cljc"
                    :row 21
                    :end-row 26
                    :doc "Shared doc."
                    :arglist-strs ["[]" "[application]"]
                    :meta {}}
                   {:ns 'ol.dirs
                    :name 'config-home
                    :lang :cljs
                    :filename "src/ol/dirs.cljc"
                    :row 21
                    :end-row 26
                    :doc "Shared doc."
                    :arglist-strs ["[]" "[application]"]
                    :meta {}}])
          page (#'sut/render-var-entry
                (first merged)
                'ol.dirs
                {'ol.dirs merged}
                [{:name 'ol.dirs}]
                "https://github.com/outskirtslabs/ol.dirs"
                "main"
                ".")]
      (is (= 1 (count merged)))
      (is (= 1 (count (re-seq #"(?m)^== config-home$" page))))
      (is (str/includes? page "_platforms: clj, cljs_"))
      (is (not (str/includes? page "=== clj")))
      (is (not (str/includes? page "=== cljs")))))
  (testing "different variants render platform subsections under one anchor"
    (let [merged (#'sut/merge-var-defs
                  [{:ns 'ol.dirs
                    :name 'runtime-dir
                    :lang :clj
                    :filename "src/ol/dirs/runtime/current.clj"
                    :row 10
                    :end-row 12
                    :doc "JVM variant."
                    :arglist-strs ["[]"]
                    :meta {}}
                   {:ns 'ol.dirs
                    :name 'runtime-dir
                    :lang :cljs
                    :filename "src/ol/dirs/runtime/current.cljs"
                    :row 10
                    :end-row 12
                    :doc "Node variant."
                    :arglist-strs ["[]" "[application]"]
                    :meta {}}])
          page (#'sut/render-var-entry
                (first merged)
                'ol.dirs
                {'ol.dirs merged}
                [{:name 'ol.dirs}]
                "https://github.com/outskirtslabs/ol.dirs"
                "main"
                ".")]
      (is (= 1 (count merged)))
      (is (= 1 (count (re-seq #"\[#runtime-dir\]" page))))
      (is (= 1 (count (re-seq #"(?m)^== runtime-dir$" page))))
      (is (str/includes? page "=== clj"))
      (is (str/includes? page "=== cljs"))
      (is (str/includes? page "JVM variant."))
      (is (str/includes? page "Node variant.")))))

(deftest process-docstring-converts-markdown-pipe-tables
  (let [docstring (str "Before table.\n\n"
                       "| key | description |\n"
                       "|-----|-------------|\n"
                       "| `:max-tokens` | Requested output cap. |\n"
                       "| `:temperature` | Sampling temperature. |\n\n"
                       "After table.")
        rendered (#'sut/process-docstring docstring 'ol.llx.ai {} [])]
    (is (str/includes? rendered "Before table.\n\n[options=\"header\"]\n|===\n| key | description"))
    (is (str/includes? rendered "| `:max-tokens` | Requested output cap."))
    (is (str/includes? rendered "| `:temperature` | Sampling temperature."))
    (is (str/includes? rendered "|===\n\nAfter table."))
    (is (not (str/includes? rendered "|-----|-------------|")))))

(deftest process-docstring-keeps-fenced-pipe-tables-inside-code-blocks
  (let [docstring (str "```md\n"
                       "| key | description |\n"
                       "|-----|-------------|\n"
                       "| foo | bar |\n"
                       "```\n")
        rendered (#'sut/process-docstring docstring 'ol.llx.ai {} [])]
    (is (str/includes? rendered "[source,md]\n----\n| key | description |\n|-----|-------------|\n| foo | bar |\n----"))
    (is (not (str/includes? rendered "[options=\"header\"]")))))

(deftest process-docstring-does-not-convert-non-table-pipe-text
  (let [docstring (str "This line uses pipes but is not a table: a | b | c\n"
                       "| still not |\n")
        rendered (#'sut/process-docstring docstring 'ol.llx.ai {} [])]
    (is (= docstring rendered))
    (is (not (str/includes? rendered "|===")))))

(deftest process-docstring-converts-tables-with-alignment-markers
  (let [docstring (str "| key | description |\n"
                       "|:----|------------:|\n"
                       "| foo | bar |\n")
        rendered (#'sut/process-docstring docstring 'ol.llx.ai {} [])]
    (is (str/includes? rendered "[options=\"header\"]\n|===\n| key | description\n| foo | bar\n|==="))
    (is (not (str/includes? rendered "|:----|------------:|")))))

(deftest process-docstring-strips-a-common-indent-of-five
  (let [docstring (str "Accepts output.\n"
                       "  \n"
                       "     Second paragraph.\n"
                       "       - nested item\n"
                       "\n"
                       "     ## Notes\n"
                       "     Last line.")
        rendered (#'sut/process-docstring docstring 'ol.llx.ai {} [])]
    (is (= (str "Accepts output.\n"
                "\n"
                "Second paragraph.\n"
                "  - nested item\n"
                "\n"
                "==== Notes\n"
                "Last line.")
           rendered))))

(deftest process-docstring-keeps-relative-indent-in-fenced-code
  (let [docstring (str "Starts a server.\n\n"
                       "     ```clojure\n"
                       "     (start!\n"
                       "       handler)\n"
                       "     ```")
        rendered (#'sut/process-docstring docstring 'ol.llx.ai {} [])]
    (is (= "Starts a server.\n\n[source,clojure]\n----\n(start!\n  handler)\n----"
           rendered))))

(deftest process-docstring-strips-a-common-indent-of-two
  (let [docstring (str "Starts a server.\n\n"
                       "  Options:\n"
                       "    :port - TCP port\n\n"
                       "  ```clojure\n"
                       "  (start!\n"
                       "    handler)\n"
                       "  ```")
        rendered (#'sut/process-docstring docstring 'ol.llx.ai {} [])]
    (is (= (str "Starts a server.\n\n"
                "Options:\n"
                "  :port - TCP port\n\n"
                "[source,clojure]\n----\n(start!\n  handler)\n----")
           rendered))))

(deftest process-docstring-keeps-hash-lines-in-fenced-code
  (let [docstring "Runs.\n\n  ```bash\n  # install deps\n  bb run\n  ```"
        rendered (#'sut/process-docstring docstring 'ol.llx.ai {} [])]
    (is (= "Runs.\n\n[source,bash]\n----\n# install deps\nbb run\n----"
           rendered))))

(deftest process-docstring-converts-an-indented-opening-fence
  (let [docstring "Foo.\n\n  ```clojure\n  (foo)\n```"
        rendered (#'sut/process-docstring docstring 'ol.llx.ai {} [])]
    (is (= "Foo.\n\n[source,clojure]\n----\n  (foo)\n----"
           rendered))))

(deftest process-docstring-strips-an-indented-first-line
  (is (= "Foo.\nbar"
         (#'sut/process-docstring "  Foo.\n  bar" 'ol.llx.ai {} []))))

(deftest process-docstring-keeps-all-indents-when-a-line-is-at-column-zero
  (is (= "Foo.\n  bar\nbaz"
         (#'sut/process-docstring "Foo.\n  bar\nbaz" 'ol.llx.ai {} []))))

(def clave-api-index
  {:api-index/version 1
   :component "ol.clave"
   :version "next"
   :namespaces {"ol.clave.certificate"
                {:page "api/ol-clave-certificate.adoc"
                 :vars {"validate-solvers" "validate-solvers"}}}})

(deftest process-docstring-resolves-external-api-index-wikilinks
  (let [docstring "See [[ol.clave.certificate]] and [[ol.clave.certificate/validate-solvers]]."
        rendered (#'sut/process-docstring
                  docstring
                  'ol.busker.config
                  {}
                  ['ol.busker.config]
                  {:external-api-indexes [clave-api-index]})]
    (is (= "See xref:next@ol.clave::api/ol-clave-certificate.adoc[`ol.clave.certificate`] and xref:next@ol.clave::api/ol-clave-certificate.adoc#validate-solvers[`ol.clave.certificate/validate-solvers`]."
           rendered))))

(deftest process-docstring-throws-for-missing-external-var
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo
       #"Unresolved external API var wikilink"
       (#'sut/process-docstring
        "See [[ol.clave.certificate/nope]]."
        'ol.busker.config
        {}
        ['ol.busker.config]
        {:external-api-indexes [clave-api-index]}))))

(deftest process-docstring-throws-for-missing-external-namespace-under-known-component
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo
       #"Unresolved external API namespace wikilink"
       (#'sut/process-docstring
        "See [[ol.clave.nope]]."
        'ol.busker.config
        {}
        ['ol.busker.config]
        {:external-api-indexes [clave-api-index]}))))

(deftest process-docstring-throws-for-missing-local-var-in-known-namespace
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo
       #"Unresolved local API var wikilink"
       (#'sut/process-docstring
        "See [[ol.busker/nope]]."
        'ol.busker.config
        {'ol.busker [{:name 'start!}]}
        ['ol.busker.config 'ol.busker]))))

(deftest process-docstring-leaves-unregistered-wikilinks-as-code
  (let [rendered (#'sut/process-docstring
                  "See [[reitit.core/router]]."
                  'ol.busker.config
                  {}
                  ['ol.busker.config]
                  {:external-api-indexes [clave-api-index]})]
    (is (= "See `reitit.core/router`." rendered))))

(deftest process-docstring-can-throw-for-any-unresolved-wikilink-in-strict-mode
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo
       #"Unresolved API wikilink"
       (#'sut/process-docstring
        "See [[reitit.core/router]]."
        'ol.busker.config
        {}
        ['ol.busker.config]
        {:external-api-indexes [clave-api-index]
         :fail-on-unresolved-wikilinks? true}))))

(deftest build-api-index-records-pages-and-var-anchors
  (let [index (#'sut/build-api-index
               "ol.busker"
               "next"
               [{:name 'ol.busker}
                {:name 'ol.busker.config}]
               {'ol.busker [{:name 'start!}]
                'ol.busker.config [{:name 'parse-config} {:name 'reload?}]})]
    (is (= {:api-index/version 1
            :component "ol.busker"
            :version "next"
            :namespaces {"ol.busker" {:page "api/ol-busker.adoc"
                                       :vars {"start!" "start-BANG-"}}
                         "ol.busker.config" {:page "api/ol-busker-config.adoc"
                                             :vars {"parse-config" "parse-config"
                                                    "reload?" "reload-QMARK-"}}}}
           index))))
