(ns ol.bb-tasks.deps-list
  "Inspect Clojure deps.edn dependency trees from Babashka tasks."
  (:require [babashka.cli :as cli]
            [babashka.fs :as fs]
            [babashka.process :refer [shell]]
            [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.string :as str]))

(def clojure-runtime-deps
  "Clojure itself and its bundled spec dependencies, excluded by default from `count`."
  #{"org.clojure/clojure"
    "org.clojure/spec.alpha"
    "org.clojure/core.specs.alpha"})

(def ^:private cli-spec
  {:all             {:alias  :a
                     :coerce :boolean
                     :desc   "Include all aliases from deps.edn"}
   :aliases         {:alias  :A
                     :coerce :string
                     :desc   "Comma-separated aliases to include (e.g. :dev,:test)"}
   :include-clojure {:coerce :boolean
                     :desc   "Include org.clojure/clojure and bundled spec deps in `count`"}
   :help            {:alias  :h
                     :coerce :boolean
                     :desc   "Show this help message"}})

(defn dependency-lines
  "Parses `clj -X:deps tree` output into `{:depth :dependency}` entries,
  excluding omitted duplicate (`X`) lines."
  [tree]
  (->> (str/split-lines tree)
       (remove #(re-find #"^\s+X " %))
       (map (fn [line]
              {:depth      (quot (count (re-find #"^\s*" line)) 2)
               :dependency (str/replace line #"^\s*(?:\. )?" "")}))
       (remove #(str/blank? (:dependency %)))
       vec))

(defn dependency-paths
  "Returns all paths from root to entries matching `target` dependency name."
  [lines target]
  (loop [[line & more] lines
         stack          []
         matches        []]
    (if line
      (let [{:keys [depth dependency]} line
            path (conj (subvec stack 0 depth) dependency)]
        (recur more
               path
               (cond-> matches
                 (= target (first (str/split dependency #"\s+")))
                 (conj path))))
      matches)))

(defn print-path
  "Prints a single dependency chain returned by `dependency-paths`."
  [path]
  (run! (fn [[depth dependency]]
          (println
           (str (when (pos? depth)
                  (str (apply str (repeat (dec depth) "    ")) "└── "))
                dependency)))
        (map-indexed vector path)))

(defn print-tree
  "Prints parsed dependency `lines` as an indented Unicode tree."
  [lines]
  (let [lines (mapv (fn [i line]
                      (let [depth     (:depth line)
                            next-line (some #(when (<= (:depth %) depth) %)
                                            (subvec lines (inc i)))]
                        (assoc line :last-sibling? (not= depth (:depth next-line)))))
                    (range (count lines))
                    lines)]
    (loop [[line & more] lines
           ancestors     []]
      (when line
        (let [{:keys [depth dependency last-sibling?]} line]
          (println
           (if (zero? depth)
             dependency
             (str (apply str (map #(if % "    " "│   ")
                                  (subvec ancestors 1 depth)))
                  (if last-sibling? "└── " "├── ")
                  dependency)))
          (recur more
                 (conj (subvec ancestors 0 depth) last-sibling?)))))))

(defn dependency-counts
  "Returns `{:total :direct :transitive}` counts for parsed dependency `lines`.
  Deduplicates coordinates; dependencies appearing both directly and transitively
  are counted once as direct. Excludes `exclude` (defaults to `clojure-runtime-deps`)."
  ([lines] (dependency-counts lines clojure-runtime-deps))
  ([lines exclude]
   (let [exclude    (set exclude)
         coord-name (fn [line] (first (str/split (:dependency line) #"\s+")))
         kept       (remove #(contains? exclude (coord-name %)) lines)
         direct     (into #{} (comp (filter #(zero? (:depth %))) (map coord-name)) kept)
         all        (into #{} (map coord-name) kept)
         transitive (set/difference all direct)]
     {:total      (count all)
      :direct     (count direct)
      :transitive (count transitive)})))

(defn format-counts
  "Formats a `{:total :direct :transitive}` map into a concise summary line."
  [{:keys [total direct transitive]}]
  (if (zero? total)
    "0 dependencies"
    (str total
         (if (= 1 total) " dependency" " dependencies")
         " (" direct " direct, " transitive " transitive)")))

(defn- parse-aliases
  [s]
  (let [s (cond
            (keyword? s) (name s)
            (string? s)  s
            :else        nil)]
    (when (and s (not (str/blank? s)))
      (->> (str/split s #",")
           (map str/trim)
           (remove str/blank?)
           (mapv (fn [a]
                   (keyword (if (str/starts-with? a ":") (subs a 1) a))))))))

(defn all-alias-spec
  "Inspects `deps.edn` under `project-root` (default `\".\"`) and returns
  `{:aliases [...] :extra-deps {...}}` that includes every dependency-bearing
  alias without letting `:deps`/`:replace-deps` aliases drop runtime `:deps`."
  [project-root]
  (let [deps-path (fs/path (or project-root ".") "deps.edn")]
    (if-not (fs/exists? deps-path)
      {:aliases [] :extra-deps {}}
      (let [aliases-map (:aliases (edn/read-string (slurp (str deps-path))))]
        (reduce-kv
         (fn [acc k v]
           (if-not (map? v)
             acc
             (let [replaces? (or (contains? v :deps) (contains? v :replace-deps))]
               (cond
                 replaces?
                 (update acc :extra-deps merge (:deps v) (:replace-deps v) (:extra-deps v))

                 (contains? v :extra-deps)
                 (update acc :aliases conj k)

                 :else
                 acc))))
         {:aliases [] :extra-deps {}}
         (into (sorted-map) aliases-map))))))

(defn build-tree-command
  "Constructs the `clojure -X:deps tree` command vector for `opts`."
  [{:keys [aliases extra-deps all? command project-root]}]
  (or command
      (let [{:keys [aliases extra-deps]}
            (if all?
              (let [{all-aliases :aliases all-extra :extra-deps} (all-alias-spec project-root)]
                {:aliases    (vec (distinct (concat all-aliases aliases)))
                 :extra-deps (merge all-extra extra-deps)})
              {:aliases    (vec aliases)
               :extra-deps extra-deps})]
        (cond-> ["clojure" "-X:deps" "tree"]
          (seq aliases)    (into [":aliases" (pr-str aliases)])
          (seq extra-deps) (into [":extra" (pr-str {:deps extra-deps})])))))

(defn fetch-tree!
  "Runs `clojure -X:deps tree` and returns its stdout. Defaults to runtime
  dependencies only (no aliases)."
  [opts]
  (let [cmd      (build-tree-command opts)
        proc-opt (cond-> {:out :string}
                   (:project-root opts) (assoc :dir (:project-root opts)))]
    (:out (apply shell proc-opt cmd))))

(defn print-help
  "Prints CLI usage for `bb deps`."
  []
  (println "Usage: bb deps [flat | count | why DEPENDENCY] [options]")
  (println)
  (println "Inspect dependencies from deps.edn. Defaults to runtime dependencies only.")
  (println)
  (println "Commands:")
  (println "  (default)        Print the dependency tree")
  (println "  flat             Print a sorted distinct dependency list")
  (println "  count            Print runtime dependency counts (excluding Clojure)")
  (println "  why DEPENDENCY   Trace why a dependency is included")
  (println)
  (println "Options:")
  (println (cli/format-opts {:spec  cli-spec
                             :order [:all :aliases :include-clojure :help]})))

(defn inspect!
  "Runs the deps-list CLI for `args` (`[]`, `[\"flat\"]`, `[\"count\"]`, or `[\"why\" dep]`)
  with optional `--all`, `--aliases :a,:b`, and `--include-clojure` flags, and returns
  an integer exit code.

  `opts` accepts:
    :aliases      -- deps aliases passed to `clojure -X:deps tree`, default `[]` (runtime only)
    :all?         -- when true, include all dependency-bearing aliases from deps.edn
    :command      -- explicit command vector override
    :project-root -- optional working directory"
  ([args] (inspect! {} args))
  ([opts args]
   (let [parsed (try
                  (cli/parse-args args {:spec     cli-spec
                                        :restrict true})
                  (catch Exception e
                    {:error (ex-message e)}))
         usage! (fn [msg]
                  (binding [*out* *err*]
                    (when msg (println (str "Error: " msg)))
                    (println "Usage: bb deps [flat | count | why DEPENDENCY] [--all | --aliases :a,:b]"))
                  1)]
     (cond
       (:error parsed)
       (usage! (:error parsed))

       (get-in parsed [:opts :help])
       (do (print-help) 0)

       (and (get-in parsed [:opts :all]) (get-in parsed [:opts :aliases]))
       (usage! "Cannot combine --all and --aliases")

       :else
       (let [cli-opts         (:opts parsed)
             [command target & extra] (:args parsed)
             parsed-aliases   (when (contains? cli-opts :aliases)
                                (parse-aliases (:aliases cli-opts)))
             invalid-aliases? (and (contains? cli-opts :aliases) (empty? parsed-aliases))
             fetch-opts       (cond-> (merge {:aliases []} opts)
                                (:all cli-opts)  (assoc :all? true)
                                parsed-aliases   (assoc :aliases parsed-aliases))]
         (cond
           invalid-aliases?
           (usage! "--aliases requires a comma-separated list of aliases (e.g. :dev,:test)")

           (and (:include-clojure cli-opts) (not= "count" command))
           (usage! "--include-clojure is only valid with `count`")

           (nil? command)
           (do (print-tree (dependency-lines (fetch-tree! fetch-opts))) 0)

           (and (= "flat" command) (nil? target) (empty? extra))
           (do (->> (dependency-lines (fetch-tree! fetch-opts))
                    (map :dependency)
                    distinct
                    sort
                    (run! println))
               0)

           (and (= "count" command) (nil? target) (empty? extra))
           (let [exclude (if (:include-clojure cli-opts) #{} clojure-runtime-deps)]
             (println (format-counts
                       (dependency-counts
                        (dependency-lines (fetch-tree! fetch-opts))
                        exclude)))
             0)

           (and (= "why" command) target (empty? extra))
           (do (run! (fn [[i path]]
                       (when (pos? i)
                         (println))
                       (print-path path))
                     (map-indexed vector (dependency-paths (dependency-lines (fetch-tree! fetch-opts)) target)))
               0)

           :else
           (usage! nil)))))))

(defn -main
  "CLI entrypoint for `bb deps`. Accepts an optional leading options map followed
  by CLI argument strings."
  [& args]
  (let [[default-opts cli-args] (if (map? (first args))
                                  [(first args) (rest args)]
                                  [{} args])
        exit (inspect! default-opts cli-args)]
    (when-not (zero? exit)
      (System/exit exit))))
