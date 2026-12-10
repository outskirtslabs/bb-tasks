(ns ol.bb-tasks.sbom
  "Generate a CycloneDX SBOM via clj-cdxgen without adding an alias to deps.edn."
  (:require [babashka.cli :as cli]
            [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def default-cdxgen-dep
  "Pinned clj-cdxgen coordinate injected via `clojure -Sdeps`."
  '{com.github.sikt-no/clj-cdxgen {:mvn/version "0.1.13"}})

(def ^:private cli-spec
  {:out             {:alias :o
                     :desc  "Output file path, or '-' for stdout (default: sbom.json)"}
   :all             {:alias  :a
                     :coerce :boolean
                     :desc   "Include all aliases (same as --aliases all)"}
   :aliases         {:alias  :A
                     :coerce :string
                     :desc   "Comma-separated deps aliases to include, or 'all' (default: runtime only)"}
   :exclude-aliases {:coerce :string
                     :desc   "Comma-separated aliases to exclude (with --aliases all)"}
   :deps-file       {:desc "Path to deps.edn (default: deps.edn)"}
   :group           {:desc "Override component group"}
   :name            {:desc "Override component name"}
   :version         {:desc "Override component version"}
   :type            {:desc "Override component type (library or application)"}
   :purl            {:desc "Override component purl"}
   :pretty          {:coerce :boolean
                     :desc   "Pretty-print JSON output (default: true; pass --no-pretty to disable)"}
   :help            {:alias  :h
                     :coerce :boolean
                     :desc   "Show this help message"}})

(defn- placeholder?
  [s]
  (or (nil? s)
      (str/blank? s)
      (str/includes? (str/upper-case s) "TODO")))

(defn- split-coord
  [coord]
  (let [s (cond
            (symbol? coord) (str coord)
            (string? coord) coord
            :else nil)]
    (when-not (placeholder? s)
      (if-let [idx (str/index-of s "/")]
        [(subs s 0 idx) (subs s (inc idx))]
        [nil s]))))

(defn- git-head-sha
  [dir]
  (try
    (let [{:keys [exit out]} (process/shell {:dir dir :out :string :err :string :continue true}
                                            "git" "rev-parse" "HEAD")
          sha (str/trim (or out ""))]
      (when (and (zero? exit) (not (str/blank? sha)))
        sha))
    (catch Exception _
      nil)))

(defn project-metadata
  "Derives default component metadata from `<project-root>/<deps-file>` `:neil`
  project settings, falling back to directory name and git HEAD SHA."
  [project-root deps-file]
  (let [root-path   (fs/absolutize (or project-root "."))
        dir-name    (str (fs/file-name root-path))
        deps-path   (if (fs/absolute? deps-file)
                      (fs/path deps-file)
                      (fs/path root-path deps-file))
        neil        (when (fs/exists? deps-path)
                      (get-in (edn/read-string (slurp (str deps-path)))
                              [:aliases :neil :project]))
        [neil-group neil-name] (split-coord (:name neil))
        neil-ver    (let [v (:version neil)]
                      (when (and (string? v) (not (placeholder? v)))
                        v))
        library?    (boolean (and neil-group neil-name))
        group       (or neil-group dir-name)
        artifact    (or neil-name dir-name)
        version     (or neil-ver (git-head-sha (str root-path)) "0.0.0")
        purl        (if (and library? neil-ver)
                      (str "pkg:maven/" group "/" artifact "@" version
                           "?type=jar&repository_url=https://repo.clojars.org/")
                      (str "pkg:generic/" group "/" artifact "@" version))]
    {:group   group
     :name    artifact
     :version version
     :type    (if library? "library" "application")
     :purl    purl}))

(defn- parse-alias-list
  [s]
  (cond
    (nil? s) nil
    (keyword? s) [s]
    (sequential? s) (mapv #(if (keyword? %) % (keyword (str/replace-first (str %) #"^:" ""))) s)
    (string? s) (let [trimmed (str/trim s)]
                  (cond
                    (str/blank? trimmed) []
                    (= "all" (str/lower-case trimmed)) :all
                    :else (->> (str/split trimmed #",")
                               (map str/trim)
                               (remove str/blank?)
                               (mapv #(keyword (str/replace-first % #"^:" ""))))))
    :else (throw (ex-info "Invalid aliases specification" {:aliases s}))))

(defn build-command
  "Constructs the `clojure -Srepro -Sdeps ... -T:cdxgen ...` command vector for `opts`."
  [{:keys [cdxgen-dep deps-file out-file aliases exclude-aliases
           group name version type purl pretty? project-root]
    :or   {cdxgen-dep default-cdxgen-dep
           deps-file  "deps.edn"
           out-file   "sbom.json"
           aliases    []
           pretty?    true}}]
  (let [defaults (project-metadata project-root deps-file)
        resolved {:deps-edn-file deps-file
                  :out-file      out-file
                  :pretty?       (boolean pretty?)
                  :group         (or group (:group defaults))
                  :name          (or name (:name defaults))
                  :version       (or version (:version defaults))
                  :type          (or type (:type defaults))
                  :purl          (or purl (:purl defaults))}
        resolved (cond-> resolved
                   (not= :all aliases) (assoc :aliases (vec aliases))
                   (seq exclude-aliases) (assoc :exclude-aliases (vec exclude-aliases)))
        sdeps    {:aliases {:cdxgen {:replace-deps  cdxgen-dep
                                     :replace-paths []
                                     :exec-fn       'cdxgen.core/write-sbom!}}}
        kv-args  (mapcat (fn [[k v]] [(pr-str k) (pr-str v)]) resolved)]
    (into (cond-> ["clojure" "-Srepro"]
            (= "-" out-file) (conj "-J-Dcdxgen.progress.silent=true")
            true (into ["-Sdeps" (pr-str sdeps) "-T:cdxgen"]))
          kv-args)))

(defn print-help
  "Prints CLI usage for `bb sbom`."
  []
  (println "Usage: bb sbom [options]")
  (println)
  (println "Generate a CycloneDX SBOM (sbom.json) from deps.edn using clj-cdxgen.")
  (println "Defaults to runtime dependencies only (no aliases).")
  (println)
  (println "Options:")
  (println (cli/format-opts {:spec  cli-spec
                             :order [:out :all :aliases :exclude-aliases :deps-file
                                     :group :name :version :type :purl :pretty :help]})))

(defn generate!
  "Generates a CycloneDX SBOM for the project and returns the process exit code."
  ([] (generate! {}))
  ([opts]
   (let [cmd      (build-command opts)
         proc-opt (cond-> {:continue true}
                    (:project-root opts) (assoc :dir (:project-root opts)))
         {:keys [exit]} (apply process/shell proc-opt cmd)]
     exit)))

(defn dispatch!
  "Parses CLI `args`, merges optional `default-opts`, runs SBOM generation, and
  returns an integer exit code."
  ([args] (dispatch! {} args))
  ([default-opts args]
   (let [parsed (try
                  (cli/parse-opts args {:spec     cli-spec
                                        :restrict true})
                  (catch Exception e
                    {:error (ex-message e)}))]
     (cond
       (:error parsed)
       (do
         (binding [*out* *err*]
           (println (str "Error: " (:error parsed)))
           (println "Run `bb sbom --help` for usage."))
         1)

       (:help parsed)
       (do (print-help) 0)

       (and (:all parsed) (contains? parsed :aliases))
       (do
         (binding [*out* *err*]
           (println "Error: Cannot combine --all and --aliases")
           (println "Run `bb sbom --help` for usage."))
         1)

       :else
       (let [opts (cond-> (merge {:out-file "sbom.json"
                                  :aliases  []
                                  :pretty?  true}
                                 default-opts)
                    (contains? parsed :out)             (assoc :out-file (:out parsed))
                    (contains? parsed :deps-file)       (assoc :deps-file (:deps-file parsed))
                    (:all parsed)                       (assoc :aliases :all)
                    (contains? parsed :aliases)         (assoc :aliases (parse-alias-list (:aliases parsed)))
                    (contains? parsed :exclude-aliases) (assoc :exclude-aliases (parse-alias-list (:exclude-aliases parsed)))
                    (contains? parsed :group)           (assoc :group (:group parsed))
                    (contains? parsed :name)            (assoc :name (:name parsed))
                    (contains? parsed :version)         (assoc :version (:version parsed))
                    (contains? parsed :type)            (assoc :type (:type parsed))
                    (contains? parsed :purl)            (assoc :purl (:purl parsed))
                    (contains? parsed :pretty)          (assoc :pretty? (:pretty parsed)))]
         (generate! opts))))))

(defn -main
  "CLI entrypoint for `bb sbom`. Accepts an optional leading options map followed
  by CLI argument strings."
  [& args]
  (let [[default-opts cli-args] (if (map? (first args))
                                  [(first args) (rest args)]
                                  [{} args])
        exit (dispatch! default-opts cli-args)]
    (when-not (zero? exit)
      (System/exit exit))))
