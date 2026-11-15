(ns ol.bb-tasks.gen-api-docs
  "Generate AsciiDoc API reference pages from Clojure source using clj-kondo.

  Produces one .adoc page per public namespace and a nav partial for Antora.

  All options have smart defaults -- in most cases no arguments are needed:
    (generate! {})

  Or with explicit overrides:
    (generate! {:project-root \"/path/to/project\"
                :source-paths [\"src\"]
                :antora-start-path \"doc\"
                :github-repo \"https://github.com/org/repo\"
                :git-branch \"main\"})"
  (:require [babashka.pods :as pods]
            [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [ol.bb-tasks.util :as util]))

;; Pod must also be declared in consuming project's bb.edn:
;;   :pods {clj-kondo/clj-kondo {:version "2026.01.19"}}
(pods/load-pod 'clj-kondo/clj-kondo "2026.01.19")
(require '[pod.borkdude.clj-kondo :as clj-kondo])

;; -- Filtering ----------------------------------------------------------------

(defn- skip-ns? [ns-def]
  (or (get-in ns-def [:meta :no-doc])
      (get-in ns-def [:meta :skip-wiki])))

(defn- skip-var? [v]
  (or (:private v)
      (get-in v [:meta :no-doc])
      (get-in v [:meta :skip-wiki])
      ;; filter out defrecord factory fns (map->X, ->X for records)
      (and (= 'clojure.core/deftype (:defined-by v))
           (let [n (str (:name v))]
             (or (str/starts-with? n "->")
                 (str/starts-with? n "map->"))))
      ;; filter out deftype class names (no arglists, defined-by deftype)
      (and (= 'clojure.core/deftype (:defined-by v))
           (nil? (:arglist-strs v)))))

;; -- Variant merging ----------------------------------------------------------

(def ^:private lang-priority
  {:clj 0
   :cljs 1
   :cljd 2})

(defn- lang-sort-key
  [lang]
  (get lang-priority lang 99))

(defn- sort-platforms
  [langs]
  (->> langs
       distinct
       (sort-by lang-sort-key)
       vec))

(defn- platform-label
  [platforms]
  (str/join ", " (map name platforms)))

(defn- variant-groups
  [entries signature-fn]
  (->> entries
       (group-by signature-fn)
       vals
       (map (fn [variants]
              (let [sorted (sort-by #(vector (lang-sort-key (:lang %))
                                             (:row %)
                                             (:filename %))
                                    variants)
                    base (first sorted)]
                (assoc base
                       :variants sorted
                       :platforms (sort-platforms (keep :lang sorted))))))
       (sort-by #(vector (lang-sort-key (first (:platforms %)))
                         (:row %)
                         (:filename %)))
       vec))

(defn- merge-by-identity
  [entries identity-fn signature-fn sort-fn]
  (->> entries
       (group-by identity-fn)
       vals
       (map (fn [variants]
              (let [groups (variant-groups variants signature-fn)
                    primary (first groups)]
                (assoc primary
                       :variant-groups groups
                       :platforms (sort-platforms (mapcat :platforms groups))))))
       sort-fn
       vec))

(defn- ns-variant-signature
  [ns-def]
  (select-keys ns-def [:doc :filename :row :end-row :meta]))

(defn- var-variant-signature
  [v]
  (select-keys v [:doc :arglist-strs :filename :row :end-row :meta :defined-by :deprecated]))

(defn- merge-ns-defs
  [ns-defs]
  (merge-by-identity ns-defs :name ns-variant-signature #(sort-by :name %)))

(defn- merge-var-defs
  [var-defs]
  (merge-by-identity var-defs
                     (juxt :ns :name)
                     var-variant-signature
                     #(sort-by (juxt :ns :row :name) %)))

;; -- Protocol member grouping -------------------------------------------------

(defn- protocol-var? [v]
  (= 'clojure.core/defprotocol (:defined-by v)))

(defn- group-protocol-members
  "Given vars for a namespace, return a seq of maps:
   - regular vars as-is (with :kind :var)
   - protocol vars with :kind :protocol and :members [...]"
  [vars]
  (let [protocol-defs (->> vars
                            (filter protocol-var?)
                            (remove :arglist-strs))
        protocol-name-set (set (map :name protocol-defs))
        protocol-methods (->> vars
                              (filter protocol-var?)
                              (filter :arglist-strs)
                              (remove #(contains? protocol-name-set (:name %))))
        protos-with-members
        (for [p protocol-defs]
          (let [members (->> protocol-methods
                             (filter #(= (:filename %) (:filename p)))
                             (filter #(and (>= (:row %) (:row p))
                                           (<= (:row %) (:end-row p))))
                             (sort-by :row))]
            (assoc p :kind :protocol :members members)))
        proto-map (into {} (map (fn [p] [(:name p) p]) protos-with-members))
        regular (->> vars
                     (remove protocol-var?)
                     (map #(assoc % :kind :var)))]
    (->> (concat regular (vals proto-map))
         (sort-by :row))))

;; -- Naming helpers -----------------------------------------------------------

(defn- ns->slug
  "ol.client-ip.core -> ol-client-ip-core"
  [ns-sym]
  (str/replace (str ns-sym) #"\." "-"))

(defn- var->anchor
  "Munge a var name for use as an AsciiDoc anchor ID."
  [var-name]
  (-> (str var-name)
      (munge)
      (str/replace "_" "-")))

(defn- filename-relative
  "Get filename relative to project root."
  [project-root abs-path]
  (str (fs/relativize project-root abs-path)))

(defn- source-url
  "Build GitHub source URL with line range."
  [github-repo git-branch project-root v]
  (let [rel (filename-relative project-root (:filename v))]
    (str github-repo "/blob/" git-branch "/" rel
         "#L" (:row v) "-L" (:end-row v))))

;; -- API indexes --------------------------------------------------------------

(defn- build-api-index
  [component version kept-ns-defs vars-by-ns]
  {:api-index/version 1
   :component component
   :version version
   :namespaces
   (into (sorted-map)
         (for [ns-def (sort-by :name kept-ns-defs)
               :let [ns-sym (:name ns-def)
                     ns-name (str ns-sym)
                     vars (get vars-by-ns ns-sym)]]
           [ns-name
            {:page (str "api/" (ns->slug ns-sym) ".adoc")
             :vars (into (sorted-map)
                         (for [v (sort-by :name vars)]
                           [(str (:name v)) (var->anchor (:name v))]))}]))})

(defn- normalize-api-index
  [api-index source]
  (when-not (map? api-index)
    (throw (ex-info "API index must be an EDN map"
                    {:source source
                     :api-index api-index})))
  (when-not (= 1 (:api-index/version api-index))
    (throw (ex-info "Unsupported API index version"
                    {:source source
                     :api-index/version (:api-index/version api-index)})))
  (when-not (string? (:component api-index))
    (throw (ex-info "API index is missing string :component"
                    {:source source})))
  (when-not (map? (:namespaces api-index))
    (throw (ex-info "API index is missing map :namespaces"
                    {:source source
                     :component (:component api-index)})))
  (assoc api-index
         :namespace-prefixes (vec (or (:namespace-prefixes api-index)
                                      [(:component api-index)]))
         :source source))

(defn- many
  [x]
  (cond
    (nil? x) []
    (sequential? x) x
    :else [x]))

(defn- resolve-input-path
  [project-root path]
  (let [file (java.io.File. (str path))]
    (str (if (.isAbsolute file)
           file
           (fs/path project-root path)))))

(defn- load-api-index
  [project-root path]
  (let [path (resolve-input-path project-root path)]
    (when-not (fs/exists? path)
      (throw (ex-info "External API index path does not exist"
                      {:path path})))
    (normalize-api-index (edn/read-string (slurp path)) path)))

(defn- load-external-api-indexes
  [project-root opts]
  (vec
   (concat
    (map #(normalize-api-index % "opts/:external-api-indexes")
         (many (:external-api-indexes opts)))
    (map #(load-api-index project-root %)
         (many (:external-api-index-paths opts))))))

(defn- write-edn!
  [path data]
  (spit path
        (with-out-str
          (binding [*print-namespace-maps* false]
            (pp/pprint data)))))

(defn- xref-version-prefix
  [version]
  (when (and (string? version)
             (not (str/blank? version)))
    (str version "@")))

(defn- external-api-xref
  [api-index page anchor ref-text]
  (str "xref:"
       (xref-version-prefix (:version api-index))
       (:component api-index)
       "::"
       page
       (when anchor (str "#" anchor))
       "[`" ref-text "`]"))

(defn- external-prefix-match?
  [api-index ns-name]
  (some (fn [prefix]
          (or (= ns-name prefix)
              (str/starts-with? ns-name (str prefix "."))))
        (or (:namespace-prefixes api-index)
            [(:component api-index)])))

(defn- external-index-for-ns
  [external-api-indexes ns-name]
  (or (some #(when (contains? (:namespaces %) ns-name) %)
            external-api-indexes)
      (some #(when (external-prefix-match? % ns-name) %)
            external-api-indexes)))

;; -- Docstring processing -----------------------------------------------------

(defn- convert-fenced-code-blocks
  "Convert markdown fenced code blocks to AsciiDoc listing blocks."
  [s]
  (if (nil? s) ""
      (-> s
          (str/replace #"(?m)(?:^ *)?```(\w+)\n([\s\S]*?)```"
                       (fn [[_ lang body]]
                         (str "[source," lang "]\n----\n" (str/trimr body) "\n----")))
          (str/replace #"(?m)(?:^ *)?```\n([\s\S]*?)```"
                       (fn [[_ body]]
                         (str "----\n" (str/trimr body) "\n----"))))))

(def ^:private md-table-row-re
  #"^\s*\|.*\|\s*$")

(def ^:private md-table-separator-re
  #"^\s*\|(?:\s*:?-{3,}:?\s*\|)+\s*$")

(defn- md-table-row?
  [line]
  (boolean (re-matches md-table-row-re line)))

(defn- md-table-separator-row?
  [line]
  (boolean (re-matches md-table-separator-re line)))

(defn- split-md-table-row
  [line]
  (let [trimmed (str/trim line)
        cells (subs trimmed 1 (dec (count trimmed)))]
    (mapv str/trim (str/split cells #"(?<!\\)\|"))))

(defn- render-asciidoc-table
  [rows]
  (str "[options=\"header\"]\n"
       "|===\n"
       (str/join "\n" (map #(str "| " (str/join " | " %)) rows))
       "\n|==="))

(defn- convert-md-tables
  "Convert markdown pipe tables to AsciiDoc tables.

   Only converts canonical GFM-style tables with:
   - a header row
   - a separator row containing dashes / alignment markers
   - zero or more contiguous body rows

   Listing blocks delimited by ---- are left untouched."
  [s]
  (if (nil? s) ""
      (let [lines (str/split s #"\n" -1)
            line-count (count lines)]
        (loop [idx 0
               in-listing? false
               out []]
          (if (>= idx line-count)
            (str/join "\n" out)
            (let [line (nth lines idx)]
              (cond
                (= "----" line)
                (recur (inc idx) (not in-listing?) (conj out line))

                in-listing?
                (recur (inc idx) in-listing? (conj out line))

                (and (< (inc idx) line-count)
                     (md-table-row? line)
                     (md-table-separator-row? (nth lines (inc idx))))
                (let [header (split-md-table-row line)
                      [table-lines next-idx]
                      (loop [table-lines [line]
                             row-idx (+ idx 2)]
                        (if (and (< row-idx line-count)
                                 (md-table-row? (nth lines row-idx))
                                 (not (md-table-separator-row? (nth lines row-idx))))
                          (recur (conj table-lines (nth lines row-idx)) (inc row-idx))
                          [table-lines row-idx]))
                      rows (mapv split-md-table-row table-lines)
                      consistent-width? (every? #(= (count header) (count %)) rows)]
                  (if consistent-width?
                    (recur next-idx in-listing? (conj out (render-asciidoc-table rows)))
                    (recur next-idx
                           in-listing?
                           (into out (subvec lines idx next-idx)))))

                :else
                (recur (inc idx) in-listing? (conj out line)))))))))

(defn- unresolved-wikilink!
  [message data]
  (throw (ex-info message data)))

(defn- fallback-or-throw
  [ref-text current-ns xref-ctx]
  (if (:fail-on-unresolved-wikilinks? xref-ctx)
    (unresolved-wikilink! "Unresolved API wikilink"
                          {:ref ref-text
                           :current-ns current-ns})
    (str "`" ref-text "`")))

(defn- resolve-external-namespace-ref
  [api-index ns-name ref-text]
  (if-let [entry (get-in api-index [:namespaces ns-name])]
    (external-api-xref api-index (:page entry) nil ref-text)
    (unresolved-wikilink! "Unresolved external API namespace wikilink"
                          {:ref ref-text
                           :namespace ns-name
                           :component (:component api-index)
                           :source (:source api-index)})))

(defn- resolve-external-var-ref
  [api-index ns-name var-name ref-text]
  (if-let [entry (get-in api-index [:namespaces ns-name])]
    (if-let [anchor (get-in entry [:vars var-name])]
      (external-api-xref api-index (:page entry) anchor ref-text)
      (unresolved-wikilink! "Unresolved external API var wikilink"
                            {:ref ref-text
                             :namespace ns-name
                             :var var-name
                             :component (:component api-index)
                             :source (:source api-index)}))
    (unresolved-wikilink! "Unresolved external API namespace wikilink"
                          {:ref ref-text
                           :namespace ns-name
                           :component (:component api-index)
                           :source (:source api-index)})))

(defn- resolve-var-references
  "Resolve [[var-name]] wikilink patterns to AsciiDoc xrefs."
  ([s current-ns all-vars-by-ns all-ns-names]
   (resolve-var-references s current-ns all-vars-by-ns all-ns-names {}))
  ([s current-ns all-vars-by-ns all-ns-names xref-ctx]
   (if (nil? s) ""
       (let [var-index (reduce (fn [idx [ns-sym vars]]
                                 (reduce (fn [idx2 v]
                                           (update idx2 (str (:name v)) (fnil conj #{}) ns-sym))
                                         idx vars))
                               {} all-vars-by-ns)
             local-vars-by-ns (into {}
                                    (map (fn [[ns-sym vars]]
                                           [ns-sym (set (map #(str (:name %)) vars))])
                                         all-vars-by-ns))
             ns-name-set (set (map str all-ns-names))
             external-api-indexes (:external-api-indexes xref-ctx)
             resolve-ref (fn [ref-text]
                           (cond
                             ;; Qualified: ns/var
                             (str/includes? ref-text "/")
                             (let [[ns-part var-part] (str/split ref-text #"/" 2)
                                   ns-sym (symbol ns-part)]
                               (cond
                                 (contains? ns-name-set ns-part)
                                 (if (contains? (get local-vars-by-ns ns-sym #{}) var-part)
                                   (str "xref:api/" (ns->slug ns-sym) ".adoc#" (var->anchor var-part)
                                        "[`" ref-text "`]")
                                   (unresolved-wikilink! "Unresolved local API var wikilink"
                                                         {:ref ref-text
                                                          :namespace ns-part
                                                          :var var-part
                                                          :current-ns current-ns}))

                                 (external-index-for-ns external-api-indexes ns-part)
                                 (resolve-external-var-ref (external-index-for-ns external-api-indexes ns-part)
                                                           ns-part
                                                           var-part
                                                           ref-text)

                                 :else
                                 (fallback-or-throw ref-text current-ns xref-ctx)))

                             ;; Namespace reference
                             (contains? ns-name-set ref-text)
                             (str "xref:api/" (ns->slug (symbol ref-text)) ".adoc[`" ref-text "`]")

                             (external-index-for-ns external-api-indexes ref-text)
                             (resolve-external-namespace-ref (external-index-for-ns external-api-indexes ref-text)
                                                             ref-text
                                                             ref-text)

                             ;; Same-namespace var
                             (contains? var-index ref-text)
                             (let [nses (get var-index ref-text)]
                               (if (contains? nses current-ns)
                                 (str "<<" (var->anchor ref-text) ",`" ref-text "`>>")
                                 (let [target-ns (first (sort-by str nses))]
                                   (str "xref:api/" (ns->slug target-ns) ".adoc#" (var->anchor ref-text)
                                        "[`" ref-text "`]"))))

                             :else
                             (fallback-or-throw ref-text current-ns xref-ctx)))]
         (-> s
             (str/replace #"\[\[([^\]]+)\]\]" (fn [[_ ref]] (resolve-ref ref))))))))

(defn- convert-md-heading-line
  [line]
  (-> line
      (str/replace #"^#### " "====== ")
      (str/replace #"^### " "===== ")
      (str/replace #"^## " "==== ")
      (str/replace #"^# " "=== ")))

(defn- convert-md-headings
  "Convert markdown headings (## Foo) to AsciiDoc (=== Foo).
   Bumps heading level by 2 so ## becomes ==== (level 4) to nest under var == headings.

   Listing blocks delimited by ---- are left untouched."
  [s]
  (if (nil? s) ""
      (loop [[line & more :as lines] (str/split s #"\n" -1)
             in-listing? false
             out []]
        (if (empty? lines)
          (str/join "\n" out)
          (recur more
                 (if (= "----" line) (not in-listing?) in-listing?)
                 (conj out (if in-listing? line (convert-md-heading-line line))))))))

(defn- leading-spaces
  [line]
  (count (re-find #"^ *" line)))

(defn- dedent-docstring
  "Remove the leading whitespace of line 1 and the smallest common indent of lines 2..n.
   Blank lines do not count toward the indent."
  [s]
  (if (nil? s) ""
      (let [[first-line & more] (str/split s #"\n" -1)
            indents (map leading-spaces (remove str/blank? more))
            indent (if (seq indents) (apply min indents) 0)]
        (str/join "\n" (cons (str/triml first-line)
                             (map #(subs % (min indent (leading-spaces %))) more))))))

(defn- process-docstring
  ([s current-ns all-vars-by-ns all-ns-names]
   (process-docstring s current-ns all-vars-by-ns all-ns-names {}))
  ([s current-ns all-vars-by-ns all-ns-names xref-ctx]
   (-> s
       (dedent-docstring)
       (convert-fenced-code-blocks)
       (convert-md-tables)
       (convert-md-headings)
       (resolve-var-references current-ns all-vars-by-ns all-ns-names xref-ctx))))

;; -- AsciiDoc rendering -------------------------------------------------------

(defn- render-arglist
  [var-name arglist-str]
  (let [args (-> arglist-str
                 (str/replace #"^\[" "")
                 (str/replace #"\]$" "")
                 str/trim)]
    (if (str/blank? args)
      (str "(" var-name ")")
      (str "(" var-name " " args ")"))))

(defn- render-arglists-block [var-name arglist-strs]
  (when (seq arglist-strs)
    (let [lines (map #(render-arglist (str var-name) %) arglist-strs)]
      (str "[source,clojure]\n----\n"
           (str/join "\n" lines)
           "\n----"))))

(defn- render-meta-line [v]
  (let [parts (cond-> []
                (= 'clojure.core/defmacro (:defined-by v))
                (conj "macro")
                (= :protocol (:kind v))
                (conj "protocol")
                (:deprecated v)
                (conj "deprecated")
                (get-in v [:meta :added])
                (conj (str "added in " (get-in v [:meta :added]))))]
    (when (seq parts)
      (str "_" (str/join " | " parts) "_"))))

(defn- variant-doc-str
  ([variant current-ns vars-by-ns kept-ns-defs]
   (variant-doc-str variant current-ns vars-by-ns kept-ns-defs {}))
  ([variant current-ns vars-by-ns kept-ns-defs xref-ctx]
   (when-let [doc (:doc variant)]
     (process-docstring doc current-ns vars-by-ns (map :name kept-ns-defs) xref-ctx))))

(defn- source-links
  [variant-group github-repo git-branch project-root]
  (->> (:variants variant-group)
       (map (fn [variant]
              {:platform (:lang variant)
               :url (source-url github-repo git-branch project-root variant)}))
       distinct))

(defn- render-source-links
  [variant-group github-repo git-branch project-root]
  (let [links (source-links variant-group github-repo git-branch project-root)]
    (cond
      (empty? links)
      nil

      (= 1 (count links))
      (str "[.api-source]\nlink:" (:url (first links)) "[source,window=_blank]")

      :else
      (str "[.api-source]\n"
           (str/join " +\n"
                     (map (fn [{:keys [platform url]}]
                            (str (name platform) ": "
                                 "link:" url "[source,window=_blank]"))
                          links))))))

(defn- render-platform-line
  [platforms]
  (when (seq platforms)
    (str "_platforms: " (platform-label platforms) "_")))

(defn- render-entry-variant-group
  [heading-level heading name-str variant current-ns vars-by-ns kept-ns-defs github-repo git-branch project-root xref-ctx]
  (str/join "\n"
            (filterv some?
                     [(when heading
                        (str "[discrete]\n" heading-level " " heading))
                      ""
                      (render-platform-line (:platforms variant))
                      ""
                      (render-arglists-block name-str (:arglist-strs variant))
                      ""
                      (variant-doc-str variant current-ns vars-by-ns kept-ns-defs xref-ctx)
                      ""
                      (render-source-links variant github-repo git-branch project-root)])))

(defn- render-var-entry
  ([v current-ns vars-by-ns kept-ns-defs github-repo git-branch project-root]
   (render-var-entry v current-ns vars-by-ns kept-ns-defs github-repo git-branch project-root {}))
  ([v current-ns vars-by-ns kept-ns-defs github-repo git-branch project-root xref-ctx]
   (let [anchor (var->anchor (str (:name v)))
         name-str (str (:name v))
         meta-line (render-meta-line v)
         variant-groups (or (:variant-groups v) [(assoc v :variants [v] :platforms (sort-platforms [(:lang v)]))])
         body (if (= 1 (count variant-groups))
                (render-entry-variant-group nil nil name-str (first variant-groups)
                                            current-ns vars-by-ns kept-ns-defs github-repo git-branch project-root xref-ctx)
                (str/join "\n\n"
                          (map #(render-entry-variant-group "===" (platform-label (:platforms %)) name-str %
                                                            current-ns vars-by-ns kept-ns-defs github-repo git-branch project-root xref-ctx)
                               variant-groups)))]
     (str/join "\n"
               (filterv some?
                        [(str "[#" anchor "]")
                         (str "== " name-str)
                         ""
                         meta-line
                         ""
                         body])))))

(defn- render-protocol-member
  ([m vars-by-ns kept-ns-defs]
   (render-protocol-member m vars-by-ns kept-ns-defs {}))
  ([m vars-by-ns kept-ns-defs xref-ctx]
   (let [anchor (var->anchor (str (:name m)))
         name-str (str (:name m))
         arglists (:arglist-strs m)
         doc-str (when (:doc m)
                   (process-docstring (:doc m) (:ns m) vars-by-ns (map :name kept-ns-defs) xref-ctx))]
     (str/join "\n"
               (filterv some?
                        [(str "[#" anchor "]")
                         (str "=== " name-str)
                         ""
                         (render-arglists-block name-str arglists)
                         ""
                         doc-str])))))

(defn- render-protocol-entry
  ([v current-ns vars-by-ns kept-ns-defs github-repo git-branch project-root]
   (render-protocol-entry v current-ns vars-by-ns kept-ns-defs github-repo git-branch project-root {}))
  ([v current-ns vars-by-ns kept-ns-defs github-repo git-branch project-root xref-ctx]
   (let [anchor (var->anchor (str (:name v)))
         name-str (str (:name v))
         doc-str (when (:doc v)
                   (process-docstring (:doc v) current-ns vars-by-ns (map :name kept-ns-defs) xref-ctx))
         meta-line "_protocol_"
         src-link (str "[.api-source]\nlink:" (source-url github-repo git-branch project-root v) "[source,window=_blank]")
         members-str (when (seq (:members v))
                       (str/join "\n\n'''\n\n"
                                 (map #(render-protocol-member % vars-by-ns kept-ns-defs xref-ctx) (:members v))))]
     (str/join "\n"
               (filterv some?
                        [(str "[#" anchor "]")
                         (str "== " name-str)
                         ""
                         doc-str
                         ""
                         meta-line
                         ""
                         src-link
                         ""
                         (when members-str (str "\n" members-str))])))))

(defn- render-ns-page
  ([ns-def vars vars-by-ns kept-ns-defs github-repo git-branch project-root]
   (render-ns-page ns-def vars vars-by-ns kept-ns-defs github-repo git-branch project-root {}))
  ([ns-def vars vars-by-ns kept-ns-defs github-repo git-branch project-root xref-ctx]
   (let [ns-name (str (:name ns-def))
         grouped (group-protocol-members vars)
         meta-line (when (get-in ns-def [:meta :added])
                     (str "_added in " (get-in ns-def [:meta :added]) "_"))
         variant-groups (or (:variant-groups ns-def) [(assoc ns-def :variants [ns-def] :platforms (sort-platforms [(:lang ns-def)]))])
         docs-str (if (= 1 (count variant-groups))
                    (let [variant (first variant-groups)]
                      (str/join "\n"
                                (filterv some?
                                         [(render-platform-line (:platforms variant))
                                          ""
                                          (variant-doc-str variant (:name ns-def) vars-by-ns kept-ns-defs xref-ctx)])))
                    (str/join "\n\n"
                              (map (fn [variant]
                                     (str "[discrete]\n=== " (platform-label (:platforms variant)) "\n\n"
                                          (or (variant-doc-str variant (:name ns-def) vars-by-ns kept-ns-defs xref-ctx)
                                              "")))
                                   variant-groups)))
         entries (map (fn [v]
                        (if (= :protocol (:kind v))
                          (render-protocol-entry v (:name ns-def) vars-by-ns kept-ns-defs github-repo git-branch project-root xref-ctx)
                          (render-var-entry v (:name ns-def) vars-by-ns kept-ns-defs github-repo git-branch project-root xref-ctx)))
                      grouped)]
     (str "= " ns-name "\n"
          (when (not (str/blank? docs-str)) (str "\n" docs-str "\n"))
          (when meta-line (str "\n" meta-line "\n"))
          "\n"
          (str/join "\n\n'''\n\n" entries)
          "\n"))))

;; -- Nav rendering (hierarchical) ---------------------------------------------

(defn- ns-segments [ns-name]
  (str/split (str ns-name) #"\."))

(defn- longest-common-prefix-segments [segment-seqs]
  (if (empty? segment-seqs)
    []
    (let [min-len (apply min (map count segment-seqs))
          first-seq (first segment-seqs)]
      (loop [i 0]
        (if (>= i min-len)
          (vec (take i first-seq))
          (let [seg (nth first-seq i)]
            (if (every? #(= seg (nth % i)) segment-seqs)
              (recur (inc i))
              (vec (take i first-seq)))))))))

(defn- add-to-trie [trie segments ns-def]
  (if (empty? segments)
    (assoc trie :ns-def ns-def)
    (update-in trie [:children (first segments)]
               (fnil add-to-trie {})
               (rest segments) ns-def)))

(defn- build-ns-trie [ns-defs common-prefix]
  (let [prefix-len (count common-prefix)]
    (reduce
      (fn [trie ns-def]
        (let [segments (ns-segments (:name ns-def))
              suffix (vec (drop prefix-len segments))]
          (add-to-trie trie suffix ns-def)))
      {}
      ns-defs)))

(defn- render-nav-tree [node depth]
  (when-let [children (seq (:children node))]
    (let [sorted-children (sort-by key children)]
      (vec
        (mapcat
          (fn [[segment child]]
            (let [stars (apply str (repeat depth "*"))
                  has-ns? (:ns-def child)
                  entry (if has-ns?
                          (let [slug (ns->slug (:name (:ns-def child)))]
                            (str stars " xref:api/" slug ".adoc[" segment "]"))
                          (str stars " " segment))]
              (cons entry (render-nav-tree child (inc depth)))))
          sorted-children)))))

(defn- namespace-nav-lines [kept-ns-defs]
  (if (empty? kept-ns-defs)
    []
    (let [all-segments (mapv #(ns-segments (:name %)) kept-ns-defs)
          common-prefix (longest-common-prefix-segments all-segments)
          trie (build-ns-trie kept-ns-defs common-prefix)]
      (if (empty? common-prefix)
        (or (render-nav-tree trie 1) [])
        (let [prefix-str (str/join "." common-prefix)]
          (if (and (empty? (:children trie)) (:ns-def trie))
            (let [slug (ns->slug (:name (:ns-def trie)))]
              [(str "* xref:api/" slug ".adoc[" prefix-str "]")])
            (let [root-line (if (:ns-def trie)
                              (let [slug (ns->slug (:name (:ns-def trie)))]
                                (str "* xref:api/" slug ".adoc[" prefix-str "]"))
                              (str "* " prefix-str))
                  children-lines (or (render-nav-tree trie 2) [])]
              (vec (cons root-line children-lines)))))))))

(defn- render-nav [kept-ns-defs]
  (let [lines (namespace-nav-lines kept-ns-defs)
        nested-lines (map #(str "*" %) lines)]
    (str "* xref:api.adoc[API Reference]\n"
         (when (seq nested-lines)
           (str (str/join "\n" nested-lines) "\n")))))

(defn- doc-summary [doc-str]
  (when doc-str
    (let [normalized (->> (str/split-lines doc-str)
                          (map str/trim)
                          (remove str/blank?)
                          (str/join " ")
                          (#(str/replace % #"\s+" " "))
                          str/trim)
          first-sentence (some-> (re-find #"(?s)^(.+?\.)" normalized)
                                 second
                                 str/trim)]
      (not-empty first-sentence))))

(defn- escape-table-cell [s]
  (-> s
      (str/replace "|" "\\|")
      (str/replace #"\n" " ")))

(defn- render-api-index-page [kept-ns-defs]
  (if (empty? kept-ns-defs)
    "= API Reference\n\nNo public namespaces were found for this component version.\n"
    (let [ns-count (count kept-ns-defs)
          rows (->> kept-ns-defs
                    (map (fn [ns-def]
                           (let [ns-name (str (:name ns-def))
                                 slug (ns->slug (:name ns-def))
                                 summary (or (doc-summary (:doc ns-def))
                                             "-")]
                             (str "| xref:api/" slug ".adoc[`" ns-name "`]\n"
                                  "| " (escape-table-cell summary)))))
                    (str/join "\n\n"))]
      (str "= API Reference\n\n"
           "This release publishes " ns-count " namespace"
           (when (not= ns-count 1) "s")
           ".\n\n"
           "[cols=\"1,3\",options=\"header\",stripes=hover]\n"
           "|===\n"
           "| Namespace | Summary\n\n"
           rows "\n\n"
           "|===\n"))))

;; -- Antora config ------------------------------------------------------------

(defn- parse-simple-yaml
  "Parse simple top-level `key: value` pairs from YAML."
  [text]
  (reduce
   (fn [acc raw-line]
     (let [line (str/trim raw-line)]
       (cond
         (or (str/blank? line)
             (str/starts-with? line "#")
             (str/starts-with? line "---"))
         acc

         :else
         (if-let [[_ key raw-value] (re-matches #"([A-Za-z0-9_-]+):\s*(.*)" line)]
           (let [value (cond
                         (or (= raw-value "true") (= raw-value "false"))
                         (= raw-value "true")

                         (and (str/starts-with? raw-value "'")
                              (str/ends-with? raw-value "'")
                              (>= (count raw-value) 2))
                         (subs raw-value 1 (dec (count raw-value)))

                         (and (str/starts-with? raw-value "\"")
                              (str/ends-with? raw-value "\"")
                              (>= (count raw-value) 2))
                         (subs raw-value 1 (dec (count raw-value)))

                         :else raw-value)]
             (assoc acc (keyword key) value))
           acc))))
   {}
   (str/split-lines text)))

(defn- load-antora-config
  [antora-file]
  (when-not (fs/exists? antora-file)
    (throw (ex-info "Missing Antora config file"
                    {:file antora-file})))
  (let [cfg (parse-simple-yaml (slurp antora-file))]
    (when-not (string? (:name cfg))
      (throw (ex-info "doc/antora.yml is missing required top-level key `name`"
                      {:file antora-file})))
    cfg))

;; -- Public API ---------------------------------------------------------------

(defn generate!
  "Generate AsciiDoc API reference pages from Clojure source.

  All options have smart defaults:
    :project-root                  -- default \".\"
    :source-paths                  -- default from deps.edn :paths, fallback [\"src\"]
    :antora-start-path             -- default \"doc\"
    :github-repo                   -- default from git remote (upstream > origin)
    :git-branch                    -- default from current git branch
    :external-api-index-paths      -- explicit paths to other projects' doc/api-index.edn files
    :external-api-indexes          -- already-loaded API index maps
    :fail-on-unresolved-wikilinks? -- throw for any unresolved [[...]] reference"
  [opts]
  (let [project-root (str (fs/absolutize (or (:project-root opts) ".")))
        source-paths (mapv #(str (fs/path project-root %))
                           (or (:source-paths opts)
                               (util/source-paths-from-deps-edn project-root)))
        antora-start-path (or (:antora-start-path opts) "doc")
        antora-file (str (fs/path project-root antora-start-path "antora.yml"))
        antora-config (load-antora-config antora-file)
        antora-module-root (str (fs/path project-root antora-start-path "modules" "ROOT"))
        api-page-file (str (fs/path antora-module-root "pages" "api.adoc"))
        api-dir-index-file (str (fs/path antora-module-root "pages" "api" "index.adoc"))
        api-edn-index-file (str (fs/path project-root antora-start-path "api-index.edn"))
        pages-dir (str (fs/path antora-module-root "pages" "api"))
        partials-dir (str (fs/path antora-module-root "partials"))
        external-api-indexes (load-external-api-indexes project-root opts)
        xref-ctx {:external-api-indexes external-api-indexes
                  :fail-on-unresolved-wikilinks? (:fail-on-unresolved-wikilinks? opts)}
        github-repo (or (:github-repo opts) (util/github-repo-from-remote project-root))
        git-branch (or (:git-branch opts) (util/current-git-branch project-root))]
    (assert github-repo "Could not detect :github-repo from git remotes. Pass it explicitly.")

    (println "Analyzing" (str/join ", " source-paths) "...")

    (let [analysis (let [result (clj-kondo/run!
                                  {:lint source-paths
                                   :config {:skip-comments true
                                            :output {:analysis
                                                     {:arglists true
                                                      :var-definitions {:meta [:no-doc :skip-wiki :arglists]}
                                                      :namespace-definitions {:meta [:no-doc :skip-wiki]}}}}})]
                     (:analysis result))
          raw-ns-defs (:namespace-definitions analysis)
          raw-var-defs (:var-definitions analysis)
          kept-ns-defs (->> raw-ns-defs
                             (remove skip-ns?)
                             merge-ns-defs)
          kept-ns-names (set (map :name kept-ns-defs))
          public-vars (->> raw-var-defs
                           (remove skip-var?)
                           (filter #(contains? kept-ns-names (:ns %)))
                           merge-var-defs)
          vars-by-ns (group-by :ns public-vars)
          api-index (build-api-index (:name antora-config)
                                     (:version antora-config)
                                     kept-ns-defs
                                     vars-by-ns)]

      ;; Clean up old generated files
      (when (fs/exists? pages-dir)
        (fs/delete-tree pages-dir))
      (fs/create-dirs pages-dir)
      (fs/create-dirs partials-dir)

      ;; Write machine-readable API index for cross-project wikilinks
      (println "  Writing" api-edn-index-file)
      (write-edn! api-edn-index-file api-index)

      ;; Write namespace pages
      (doseq [ns-def kept-ns-defs]
        (let [vars (get vars-by-ns (:name ns-def))
              slug (ns->slug (:name ns-def))
              file (str (fs/path pages-dir (str slug ".adoc")))
              content (render-ns-page ns-def vars vars-by-ns kept-ns-defs github-repo git-branch project-root xref-ctx)]
          (println "  Writing" file)
          (spit file content)))

      ;; Write API landing page
      (let [content (render-api-index-page kept-ns-defs)]
        (println "  Writing" api-page-file)
        (spit api-page-file content)
        (println "  Writing" api-dir-index-file)
        (spit api-dir-index-file content))

      ;; Write nav partial
      (let [nav-file (str (fs/path partials-dir "api-nav.adoc"))
            content (render-nav kept-ns-defs)]
        (println "  Writing" nav-file)
        (spit nav-file content))

      (println "Done. Generated" (count kept-ns-defs) "namespace pages."))))

(defn -main
  "CLI entry point. First argument is an EDN string with opts."
  [& args]
  (generate! (edn/read-string (first args))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
