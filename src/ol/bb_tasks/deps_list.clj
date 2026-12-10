(ns ol.bb-tasks.deps-list
  "Inspect Clojure deps.edn dependency trees from Babashka tasks."
  (:require [babashka.process :refer [shell]]
            [clojure.set :as set]
            [clojure.string :as str]))

(def clojure-runtime-deps
  "Clojure itself and its bundled spec dependencies, excluded by default from `count`."
  #{"org.clojure/clojure"
    "org.clojure/spec.alpha"
    "org.clojure/core.specs.alpha"})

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
  (when (and s (not (str/blank? s)))
    (->> (str/split s #",")
         (map str/trim)
         (remove str/blank?)
         (mapv (fn [a]
                 (keyword (if (str/starts-with? a ":") (subs a 1) a)))))))

(defn- parse-count-args
  [args]
  (loop [[arg & more] args
         parsed       {:include-clojure? false}]
    (cond
      (nil? arg)
      parsed

      (= "--include-clojure" arg)
      (recur more (assoc parsed :include-clojure? true))

      (= "--aliases" arg)
      (if-let [aliases (parse-aliases (first more))]
        (recur (rest more) (assoc parsed :aliases aliases))
        {:error true})

      :else
      {:error true})))

(defn fetch-tree!
  "Runs `clojure -X:deps tree` and returns its stdout."
  [{:keys [aliases command project-root]
    :or   {aliases [:dev]}}]
  (let [cmd      (or command
                     (cond-> ["clojure" "-X:deps" "tree"]
                       (seq aliases) (into [":aliases" (pr-str (vec aliases))])))
        proc-opt (cond-> {:out :string}
                   project-root (assoc :dir project-root))]
    (:out (apply shell proc-opt cmd))))

(defn inspect!
  "Runs the deps-list CLI for `args` (`[]`, `[\"flat\"]`, `[\"count\" ...]`, or `[\"why\" dep]`)
  and returns an integer exit code.

  `opts` accepts:
    :aliases      -- deps aliases passed to `clojure -X:deps tree`, default `[:dev]`
                     (or `[]`, runtime only, for `count`)
    :command      -- explicit command vector override
    :project-root -- optional working directory"
  ([args] (inspect! {} args))
  ([opts args]
   (let [[command & rest-args] args
         [target & extra]      rest-args
         usage!                (fn []
                                 (binding [*out* *err*]
                                   (println "Usage: bb deps [flat | count [--aliases :a,:b] [--include-clojure] | why DEPENDENCY]"))
                                 1)]
     (cond
       (nil? command)
       (do (print-tree (dependency-lines (fetch-tree! opts))) 0)

       (and (= "flat" command) (nil? target) (empty? extra))
       (do (->> (dependency-lines (fetch-tree! opts))
                (map :dependency)
                distinct
                sort
                (run! println))
           0)

       (= "count" command)
       (let [{:keys [error aliases include-clojure?]} (parse-count-args rest-args)]
         (if error
           (usage!)
           (let [fetch-opts (cond-> (merge {:aliases []} opts)
                              aliases (assoc :aliases aliases))
                 exclude    (if include-clojure? #{} clojure-runtime-deps)]
             (println (format-counts
                       (dependency-counts
                        (dependency-lines (fetch-tree! fetch-opts))
                        exclude)))
             0)))

       (and (= "why" command) target (empty? extra))
       (do (run! (fn [[i path]]
                   (when (pos? i)
                     (println))
                   (print-path path))
                 (map-indexed vector (dependency-paths (dependency-lines (fetch-tree! opts)) target)))
           0)

       :else
       (usage!)))))

(defn -main
  "CLI entrypoint for `bb deps`."
  [& args]
  (let [exit (inspect! args)]
    (when-not (zero? exit)
      (System/exit exit))))
