(ns ol.bb-tasks.sbom
  "Generate a CycloneDX SBOM via clj-cdxgen without adding an alias to deps.edn."
  (:require [babashka.cli :as cli]
            [babashka.fs :as fs]
            [babashka.process :as process]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.security MessageDigest]))

(def default-cdxgen-version "0.1.13")

(def default-cdxgen-dep
  "Pinned clj-cdxgen coordinate injected via `clojure -Sdeps`."
  {'com.github.sikt-no/clj-cdxgen {:mvn/version default-cdxgen-version}})

(def ^:private cli-spec
  {:out             {:alias  :o
                     :coerce :string
                     :desc   "Output file path, or '-' for stdout (default: target/<name>-<version>.cdx.json)"}
   :all             {:alias  :a
                     :coerce :boolean
                     :desc   "Include all aliases (same as --aliases all)"}
   :aliases         {:alias  :A
                     :coerce :string
                     :desc   "Comma-separated deps aliases to include, or 'all' (default: runtime only)"}
   :exclude-aliases {:coerce :string
                     :desc   "Comma-separated aliases to exclude (with --aliases all)"}
   :deps-file       {:coerce :string
                     :desc   "Path to deps.edn (default: deps.edn)"}
   :group           {:coerce :string
                     :desc   "Override component group"}
   :name            {:coerce :string
                     :desc   "Override component name"}
   :version         {:coerce :string
                     :desc   "Override component version"}
   :type            {:coerce :string
                     :desc   "Override component type (library or application)"}
   :purl            {:coerce :string
                     :desc   "Override component purl"}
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

(defn sha256-file
  "Returns the lowercase hex SHA-256 digest of the file at `path`."
  [path]
  (let [md  (MessageDigest/getInstance "SHA-256")
        buf (byte-array 8192)]
    (with-open [in (io/input-stream (fs/file path))]
      (loop []
        (let [n (.read in buf)]
          (when (pos? n)
            (.update md buf 0 n)
            (recur)))))
    (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest md)))))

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
        license-id  (let [id (get-in neil [:license :id])]
                      (when (and (string? id) (not (placeholder? id)))
                        id))
        library?    (boolean (and neil-group neil-name))
        group       (or neil-group dir-name)
        artifact    (or neil-name dir-name)
        version     (or neil-ver (git-head-sha (str root-path)) "0.0.0")
        purl        (if (and library? neil-ver)
                      (str "pkg:maven/" group "/" artifact "@" version
                           "?type=jar&repository_url=https://repo.clojars.org/")
                      (str "pkg:generic/" group "/" artifact "@" version))]
    (cond-> {:group   group
             :name    artifact
             :version version
             :type    (if library? "library" "application")
             :purl    purl}
      license-id (assoc :license license-id))))

(defn default-out-file
  "Returns `target/<name>-<version>.cdx.json` for resolved project `metadata`."
  [{:keys [name version]}]
  (str "target/" name "-" version ".cdx.json"))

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

(defn- cdxgen-version
  [cdxgen-dep]
  (or (get-in cdxgen-dep ['com.github.sikt-no/clj-cdxgen :mvn/version])
      (get-in cdxgen-dep ['com.github.sikt-no/clj-cdxgen :git/sha])
      default-cdxgen-version))

(defn- resolve-options
  [{:keys [cdxgen-dep deps-file out-file aliases exclude-aliases
           group name version type purl pretty? project-root]
    :or   {cdxgen-dep default-cdxgen-dep
           deps-file  "deps.edn"
           aliases    []
           pretty?    true}}]
  (let [defaults (project-metadata project-root deps-file)
        resolved {:group   (or group (:group defaults))
                  :name    (or name (:name defaults))
                  :version (or version (:version defaults))
                  :type    (or type (:type defaults))
                  :purl    (or purl (:purl defaults))
                  :license (:license defaults)}]
    {:cdxgen-dep      cdxgen-dep
     :cdxgen-version  (cdxgen-version cdxgen-dep)
     :deps-file       deps-file
     :out-file        (or out-file (default-out-file resolved))
     :aliases         aliases
     :exclude-aliases exclude-aliases
     :pretty?         (boolean pretty?)
     :project-root    project-root
     :metadata        resolved}))

(defn build-command
  "Constructs the `clojure -Srepro -Sdeps ... -T:cdxgen ...` command vector for `opts`.
  Always writes clj-cdxgen's raw output to stdout so `generate!` can normalize it
  before writing the final file."
  [opts]
  (let [{:keys [cdxgen-dep deps-file aliases exclude-aliases metadata]} (resolve-options opts)
        cdx-args (cond-> {:deps-edn-file deps-file
                          :out-file      "-"
                          :pretty?       false
                          :group         (:group metadata)
                          :name          (:name metadata)
                          :version       (:version metadata)
                          :type          (:type metadata)
                          :purl          (:purl metadata)}
                   (not= :all aliases)   (assoc :aliases (vec aliases))
                   (seq exclude-aliases) (assoc :exclude-aliases (vec exclude-aliases)))
        sdeps    {:aliases {:cdxgen {:replace-deps  cdxgen-dep
                                     :replace-paths []
                                     :exec-fn       'cdxgen.core/write-sbom!}}}
        kv-args  (mapcat (fn [[k v]] [(pr-str k) (pr-str v)]) cdx-args)]
    (into ["clojure" "-Srepro"
           "-J-Dcdxgen.progress.silent=true"
           "-Sdeps" (pr-str sdeps)
           "-T:cdxgen"]
          kv-args)))

(defn- valid-sha256?
  [s]
  (and (string? s) (boolean (re-matches #"[0-9a-fA-F]{64}" s))))

(defn- fix-component-hashes
  [component artifact-sha256]
  (if artifact-sha256
    (assoc component :hashes [{:alg "SHA-256" :content artifact-sha256}])
    (let [valid-hashes (filterv (fn [{:keys [alg content]}]
                                  (if (= "SHA-256" alg)
                                    (valid-sha256? content)
                                    (and (string? content) (not (str/blank? content)))))
                                (:hashes component))]
      (if (seq valid-hashes)
        (assoc component :hashes valid-hashes)
        (dissoc component :hashes)))))

(defn- attach-license
  [component license-id]
  (if (and license-id (empty? (:licenses component)))
    (assoc component :licenses [{:license {:id license-id}}])
    component))

(defn normalize-bom
  "Fixes clj-cdxgen CycloneDX 1.6 output defects:
  - replaces hardcoded `serialNumber` with a fresh UUID
  - sets `clj-cdxgen` tool version when reported as \"unknown\"
  - attaches SPDX `:licenses` from `:neil` metadata when present
  - replaces invalid self-component SHA-256 hashes with the built JAR's digest
    when `artifact-sha256` is given, or removes invalid hashes."
  [bom {:keys [serial-number tool-version license artifact-sha256]}]
  (let [self-ref  (get-in bom [:metadata :component :bom-ref])
        serial    (or serial-number (str "urn:uuid:" (random-uuid)))
        fix-tools (fn [components]
                    (mapv (fn [c]
                            (if (and (= "clj-cdxgen" (:name c))
                                     (= "unknown" (:version c))
                                     tool-version)
                              (assoc c :version tool-version)
                              c))
                          components))
        fix-comp  (fn [c]
                    (if (= self-ref (:bom-ref c))
                      (-> c
                          (fix-component-hashes artifact-sha256)
                          (attach-license license))
                      c))]
    (-> bom
        (assoc :serialNumber serial)
        (update-in [:metadata :tools :components] fix-tools)
        (update-in [:metadata :component] attach-license license)
        (update :components #(mapv fix-comp %)))))

(defn- detect-jar-sha256
  [project-root {:keys [name version]}]
  (let [jar-path (fs/path (or project-root ".") "target" (str name "-" version ".jar"))]
    (when (fs/exists? jar-path)
      (sha256-file jar-path))))

(defn print-help
  "Prints CLI usage for `bb sbom`."
  []
  (println "Usage: bb sbom [options]")
  (println)
  (println "Generate a CycloneDX 1.6 SBOM from deps.edn using clj-cdxgen.")
  (println "Defaults to runtime dependencies only and writes target/<name>-<version>.cdx.json.")
  (println)
  (println "Options:")
  (println (cli/format-opts {:spec  cli-spec
                             :order [:out :all :aliases :exclude-aliases :deps-file
                                     :group :name :version :type :purl :pretty :help]})))

(defn generate!
  "Generates a normalized CycloneDX 1.6 SBOM and returns the process exit code."
  ([] (generate! {}))
  ([opts]
   (let [{:keys [out-file pretty? project-root metadata cdxgen-version]} (resolve-options opts)
         cmd      (build-command opts)
         proc-opt (cond-> {:out :string :err :inherit :continue true}
                    project-root (assoc :dir project-root))
         {:keys [exit out]} (apply process/shell proc-opt cmd)]
     (if-not (zero? exit)
       exit
       (let [raw-bom   (json/parse-string out true)
             jar-sha   (detect-jar-sha256 project-root metadata)
             fixed-bom (normalize-bom raw-bom {:tool-version    cdxgen-version
                                               :license         (:license metadata)
                                               :artifact-sha256 jar-sha})
             rendered  (json/generate-string fixed-bom {:pretty pretty?})]
         (if (= "-" out-file)
           (println rendered)
           (let [dest (if (and project-root (not (fs/absolute? out-file)))
                        (fs/path project-root out-file)
                        (fs/path out-file))]
             (when-let [parent (fs/parent dest)]
               (fs/create-dirs parent))
             (spit (str dest) (str rendered "\n"))
             (println "Wrote" out-file)))
         0)))))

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
       (let [opts (cond-> (merge {:aliases []
                                  :pretty? true}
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
