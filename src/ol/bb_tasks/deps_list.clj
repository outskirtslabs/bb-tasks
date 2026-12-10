(ns ol.bb-tasks.deps-list
  "Inspect Clojure deps.edn dependency trees from Babashka tasks."
  (:require [babashka.process :refer [shell]]
            [clojure.string :as str]))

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

(defn fetch-tree!
  "Runs `clojure -X:deps tree` and returns its stdout."
  [{:keys [aliases command project-root]
    :or   {aliases [:dev]}}]
  (let [cmd      (or command
                     ["clojure" "-X:deps" "tree" ":aliases" (pr-str (vec aliases))])
        proc-opt (cond-> {:out :string}
                   project-root (assoc :dir project-root))]
    (:out (apply shell proc-opt cmd))))

(defn inspect!
  "Runs the deps-list CLI for `args` (`[]`, `[\"flat\"]`, or `[\"why\" dep]`)
  and returns an integer exit code.

  `opts` accepts:
    :aliases      -- deps aliases passed to `clojure -X:deps tree`, default `[:dev]`
    :command      -- explicit command vector override
    :project-root -- optional working directory"
  ([args] (inspect! {} args))
  ([opts args]
   (let [[command target & extra] args]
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

       (and (= "why" command) target (empty? extra))
       (do (run! (fn [[i path]]
                   (when (pos? i)
                     (println))
                   (print-path path))
                 (map-indexed vector (dependency-paths (dependency-lines (fetch-tree! opts)) target)))
           0)

       :else
       (do
         (binding [*out* *err*]
           (println "Usage: bb deps [flat | why DEPENDENCY]"))
         1)))))

(defn -main
  "CLI entrypoint for `bb deps`."
  [& args]
  (let [exit (inspect! args)]
    (when-not (zero? exit)
      (System/exit exit))))
