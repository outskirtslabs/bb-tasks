(ns ol.bb-tasks.datomic
  "Run named local Datomic Pro transactors, each stored under <data-dir>/<name>.

  Adapted from Filipe Silva's Datomic Pro Manager
  (https://github.com/filipesilva/datomic-pro-manager). Assumes `datomic-transactor`,
  `datomic-run`, `datomic-console`, and `sqlite3` are on PATH. Each named
  transactor gets its own SQLite storage at <data-dir>/<name>/sqlite.db.
  Transactors created before SQLite support use dev protocol (H2) and keep
  working."
  (:refer-clojure :exclude [test])
  (:require [babashka.cli :as cli]
            [babashka.fs :as fs]
            [babashka.process :as process]
            [bling.core :as bling]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net Socket SocketException]
           [java.util Properties]))

(def default-data-dir "data")
(def default-name "dev")
(def default-port 4334)
(def default-console-port 8080)

(def ^:dynamic *data-dir*
  "Root directory under which named Datomic transactor directories live."
  default-data-dir)

(defn wait-for
  "Like babashka.wait/wait-for-port, but waits on a boolean fn to return true."
  [fn & {:keys [:default :timeout :pause] :as opts}]
  (let [t0 (System/currentTimeMillis)]
    (loop []
      (let [v (when (not (fn))
                (let [took (- (System/currentTimeMillis) t0)]
                  (if (and timeout (>= took timeout))
                    :wait/timed-out
                    :wait/try-again)))]
        (cond (identical? :wait/try-again v)
              (let [^long pause (or pause 100)]
                (Thread/sleep pause)
                (recur))
              (identical? :wait/timed-out v)
              default
              :else
              (assoc opts :took (- (System/currentTimeMillis) t0)))))))

;; logging

(defn log [style prefix & args]
  (apply println (bling/bling [style prefix]) args))

(def info  (partial log :bold.info  "info ")) ;; blue
(def error (partial log :bold.error "error")) ;; red

(defn run
  "Prints and runs a command. Takes an optional babashka.process opts map first."
  [& args]
  (let [[opts args] (if (map? (first args)) [(first args) (rest args)] [{} args])
        env         (str/join " " (map (fn [[k v]] (format "%s=\"%s\"" k v)) (:extra-env opts)))
        cmd         (str/join " " args)]
    (log :purple "run  " (str/join " " (remove str/blank? [(when (:dir opts) (str "cd " (:dir opts) " &&")) env cmd])))
    (try
      (apply process/shell opts args)
      (catch Exception _
        (error "run failed")
        (System/exit 1)))))

;; config

(def logback-xml
  "<configuration>
  <appender name=\"STDOUT\" class=\"ch.qos.logback.core.ConsoleAppender\">
    <encoder><pattern>%d{HH:mm:ss.SSS} %-5level %logger{36} - %msg%n</pattern></encoder>
  </appender>
  <logger name=\"datomic\" level=\"INFO\"/>
  <logger name=\"org.apache.activemq\" level=\"ERROR\"/>
  <root level=\"WARN\"><appender-ref ref=\"STDOUT\"/></root>
</configuration>
")

(def sqlite-init-sql
  ;; from datomic-pro-manager's sqlite/init.sql
  "PRAGMA foreign_keys = ON;
PRAGMA journal_mode = WAL;
PRAGMA synchronous = NORMAL;
PRAGMA mmap_size = 134217728;
PRAGMA journal_size_limit = 67108864;
PRAGMA cache_size = 2000;
CREATE TABLE IF NOT EXISTS datomic_kvs (
    id TEXT NOT NULL,
    rev INTEGER,
    map TEXT,
    val BYTEA,
    CONSTRAINT pk_id PRIMARY KEY (id)
);")

(defn- display-path [p]
  (let [s (str p)]
    (if (or (fs/absolute? p) (str/starts-with? s "./"))
      s
      (str "./" s))))

(defn- jdbc-path [p]
  (let [s (str p)]
    (if (fs/absolute? p)
      s
      (display-path p))))

(defn dir
  ([name] (dir *data-dir* name))
  ([data-dir name] (str (fs/path data-dir name))))

(defn sqlite-path
  ([name] (sqlite-path *data-dir* name))
  ([data-dir name] (str (fs/path (dir data-dir name) "sqlite.db"))))

(defn transactor-properties
  "Paths are relative to the project root (or absolute if `data-dir` is),
  where `up` starts the transactor."
  ([name port] (transactor-properties *data-dir* name port))
  ([data-dir name port]
   (str/join "\n"
             ["protocol=sql"
              "host=127.0.0.1"
              "alt-host=127.0.0.1"
              (str "port=" port)
              "sql-driver-class=org.sqlite.JDBC"
              (str "sql-url=jdbc:sqlite:" (jdbc-path (sqlite-path data-dir name)))
              (str "data-dir=" (jdbc-path (fs/path (dir data-dir name) "data")))
              "# See https://docs.datomic.com/on-prem/capacity.html"
              "memory-index-threshold=32m"
              "memory-index-max=256m"
              "object-cache-max=128m"
              ""])))

(defn properties-path
  ([name] (properties-path *data-dir* name))
  ([data-dir name] (str (fs/path (dir data-dir name) "transactor.properties"))))

(defn logback-path
  ([name] (logback-path *data-dir* name))
  ([data-dir name] (str (fs/path (dir data-dir name) "logback.xml"))))

(defn backup-dir
  ([name db-name] (backup-dir *data-dir* name db-name))
  ([data-dir name db-name] (fs/absolutize (fs/path (dir data-dir name) "backups" db-name))))

(defn exists?
  ([name] (exists? *data-dir* name))
  ([data-dir name] (fs/exists? (properties-path data-dir name))))

(defn exists-req [data-dir name]
  (when-not (exists? data-dir name)
    (error (format "No transactor called '%s'. Run: bb datomic up %s" name name))
    (System/exit 1)))

(defn properties
  ([name] (properties *data-dir* name))
  ([data-dir name]
   (with-open [r (io/reader (properties-path data-dir name))]
     (doto (Properties.) (.load r)))))

(defn port
  ([name] (port *data-dir* name))
  ([data-dir name]
   (parse-long (.getProperty (properties data-dir name) "port" (str default-port)))))

(defn sql?
  ([name] (sql? *data-dir* name))
  ([data-dir name]
   (= "sql" (.getProperty (properties data-dir name) "protocol"))))

(defn db-uri
  "URI for peers started from the project root."
  ([name db-name] (db-uri *data-dir* name db-name))
  ([data-dir name db-name]
   (let [props (properties data-dir name)]
     (if (sql? data-dir name)
       (format "datomic:sql://%s?jdbc:sqlite:%s" db-name (jdbc-path (sqlite-path data-dir name)))
       (format "datomic:dev://%s:%s/%s?password=%s"
               (.getProperty props "host")
               (.getProperty props "port")
               db-name
               (.getProperty props "storage-datomic-password"))))))

(defn tool-db-uri
  "URI for the datomic-* binaries, which chdir into the Datomic package."
  ([name db-name] (tool-db-uri *data-dir* name db-name))
  ([data-dir name db-name]
   (if (sql? data-dir name)
     (format "datomic:sql://%s?jdbc:sqlite:%s" db-name (fs/absolutize (sqlite-path data-dir name)))
     (db-uri data-dir name db-name))))

(defn port-taken?
  "Returns true if host:port is taken, host defaults to localhost."
  ([port]
   (port-taken? "localhost" port))
  ([host port]
   (try
     (.close (Socket. ^String host ^long port))
     true
     (catch SocketException _
       false))))

(defn running?
  ([name] (running? *data-dir* name))
  ([data-dir name]
   (port-taken? (port data-dir name))))

(defn datomic-env
  "Env for datomic-* binaries so they log through <data-dir>/<name>/logback.xml."
  ([name] (datomic-env *data-dir* name))
  ([data-dir name]
   {"DATOMIC_JAVA_OPTS"
    (str/trim (str (System/getenv "DATOMIC_JAVA_OPTS")
                   " -Dlogback.configurationFile="
                   (fs/absolutize (logback-path data-dir name))))}))

;; commands

(defn- resolve-data-dir [opts]
  (or (:data-dir opts) *data-dir* default-data-dir))

(defn create [{{:keys [name port] :as opts} :opts}]
  (let [data-dir (resolve-data-dir opts)]
    (if (exists? data-dir name)
      (info (format "Transactor '%s' already exists at %s" name (display-path (dir data-dir name))))
      (do
        (info (format "Creating transactor '%s' at %s on port %s" name (display-path (dir data-dir name)) port))
        (fs/create-dirs (dir data-dir name))
        (spit (properties-path data-dir name) (transactor-properties data-dir name port))
        (spit (logback-path data-dir name) logback-xml)
        (info "Wrote" (properties-path data-dir name) "and" (logback-path data-dir name))
        (info "Creating SQLite db at" (sqlite-path data-dir name))
        (run {:out :string} "sqlite3" (sqlite-path data-dir name) sqlite-init-sql)))))

(defn up [{{:keys [name] :as opts} :opts :as m}]
  (let [data-dir (resolve-data-dir opts)]
    (create m)
    (if (running? data-dir name)
      (info (format "Datomic '%s' is already running on port %s" name (port data-dir name)))
      (do
        (info (format "Starting Datomic '%s'" name))
        (if (sql? data-dir name)
          (run {:extra-env (datomic-env data-dir name)} "datomic-transactor" (properties-path data-dir name))
          (run {:dir (dir data-dir name) :extra-env (datomic-env data-dir name)} "datomic-transactor" "transactor.properties"))))))

(defn wait-for-up [{{:keys [name timeout] :as opts} :opts}]
  (let [data-dir (resolve-data-dir opts)]
    ;; don't require <data-dir>/<name> yet, `up` may still be creating it
    (info (format "Waiting for Datomic '%s' to be up..." name))
    (if (= ::timed-out (wait-for #(and (exists? data-dir name) (running? data-dir name))
                                 {:timeout timeout :default ::timed-out}))
      (do
        (error "Timed out waiting for Datomic")
        (System/exit 1))
      (info "Datomic is up!"))))

(defn test [{{:keys [name] :as opts} :opts}]
  (let [data-dir (resolve-data-dir opts)]
    (exists-req data-dir name)
    (let [uri* (tool-db-uri data-dir name "*")]
      (info (format "Testing connection to %s..." uri*))
      (if (-> (process/shell {:continue     true
                              :extra-env    (datomic-env data-dir name)
                              :pre-start-fn (fn [args] (apply log :purple "run  " (:cmd args)))}
                             "datomic-run" "-e"
                             (format "(require '[datomic.api :as d]) (prn (d/get-database-names \"%s\")) (System/exit 0)"
                                     uri*))
              :exit
              (= 0))
        (info "Connection test successful")
        (do
          (error "Connection test failed")
          (System/exit 1))))))

(defn console [{{:keys [name console-port] :as opts} :opts}]
  ;; https://docs.datomic.com/resources/console.html
  ;; note that the transactor-url does not include db
  (let [data-dir (resolve-data-dir opts)]
    (exists-req data-dir name)
    (info (format "Starting Datomic Console on http://localhost:%s/browse" console-port))
    (run {:extra-env (datomic-env data-dir name)} "datomic-console" "-p" (str console-port) name (tool-db-uri data-dir name ""))))

(defn db-name-req [db-name]
  (when-not db-name
    (error "db-name is required")
    (System/exit 1)))

(defn name-req [name]
  (when-not name
    (error "name is required")
    (System/exit 1)))

(defn backup [{{:keys [name db-name] :as opts} :opts}]
  (let [data-dir (resolve-data-dir opts)]
    (name-req name)
    (exists-req data-dir name)
    (db-name-req db-name)
    (let [target (backup-dir data-dir name db-name)]
      (info "Backing up" db-name "to" (str target))
      (run {:extra-env (datomic-env data-dir name)} "datomic-run" "--main" "datomic" "backup-db" (tool-db-uri data-dir name db-name) (str "file:" target)))))

(defn restore [{{:keys [name db-name] :as opts} :opts}]
  (let [data-dir (resolve-data-dir opts)]
    (name-req name)
    (exists-req data-dir name)
    (db-name-req db-name)
    ;; SQL storage is written directly, so the transactor must be stopped.
    ;; dev storage is served by the transactor, so it must be running.
    (cond
      (and (sql? data-dir name) (running? data-dir name))
      (do (info (format "Stop transactor '%s' before running restore" name))
          (System/exit 1))

      (and (not (sql? data-dir name)) (not (running? data-dir name)))
      (do (info (format "Start the transactor before running restore: bb datomic up %s" name))
          (System/exit 1)))
    (let [source (backup-dir data-dir name db-name)]
      (info "Restoring" db-name "from" (str source))
      (run {:extra-env (datomic-env data-dir name)} "datomic-run" "--main" "datomic" "restore-db" (str "file:" source) (tool-db-uri data-dir name db-name)))))

(defn delete [{{:keys [name yes] :as opts} :opts}]
  (let [data-dir (resolve-data-dir opts)
        target   (dir data-dir name)]
    (cond
      (nil? name)
      (name-req name)

      (not (fs/exists? target))
      (info (format "Nothing at %s" (display-path target)))

      (and (exists? data-dir name) (running? data-dir name))
      (info (format "Stop transactor '%s' before deleting it" name))

      yes
      (do
        (info (format "Deleting %s" (display-path target)))
        (run "rm" "-rf" target))

      :else
      (do
        (info (format "This command will delete %s, including all its databases and backups!" (display-path target)))
        (info "Run this command again with --yes to confirm")))))

(defn list-transactors
  ([] (list-transactors {:opts {}}))
  ([{:keys [opts]}]
   (let [data-dir (resolve-data-dir opts)]
     (when (fs/exists? data-dir)
       (doseq [name (->> (fs/list-dir data-dir)
                         (filter #(fs/exists? (fs/path % "transactor.properties")))
                         (map (comp str fs/file-name))
                         sort)]
         (println (format "%-12s %-6s port %-5s %-8s %s"
                          name
                          (if (sql? data-dir name) "sqlite" "h2")
                          (port data-dir name)
                          (if (running? data-dir name) "running" "stopped")
                          (db-uri data-dir name "<db>"))))))))

;; CLI

(def help-info (partial log :blue))
(def help-command (partial log :olive))

(defn help
  ([] (help {:opts {}}))
  ([{:keys [opts]}]
   (let [data-dir (resolve-data-dir opts)
         root     (display-path data-dir)
         dev-db   (jdbc-path (sqlite-path data-dir default-name))]
     (println (bling/bling [:bold.green "Datomic dev transactors"]))
     (help-info "Datomic docs:" "https://docs.datomic.com")
     (help-info "Datomic Peer API docs:" "https://docs.datomic.com/clojure/index.html")
     (help-info "Storage:" (str root "/<name>/sqlite.db (expects datomic-transactor on PATH)"))
     (help-info "DB URI:" (str "datomic:sql://{db-name}?jdbc:sqlite:" (jdbc-path (fs/path data-dir "<name>" "sqlite.db"))))
     (help-info "Peer deps:" "com.datomic/peer and org.xerial/sqlite-jdbc")
     (help-info "Create a DB called 'app' and connect to it:")
     (println (format "  (require '[datomic.api :as d])
  (def db-uri \"datomic:sql://app?jdbc:sqlite:%s\")
  (d/create-database db-uri)
  (def conn (d/connect db-uri))
  (d/db-stats (d/db conn))
  ;; {:datoms 268 ,,,}" dev-db))
     (help-info "Available commands (<name> defaults to dev):")
     (help-command "  up [name] [--port 4334] [--data-dir dir] " (str "create " root "/<name> if needed and run its transactor"))
     (help-command "  create [name] [--port 4334]              " (str "create " root "/<name> without running it"))
     (help-command "  list [--data-dir dir]                    " (str "list transactors under " root))
     (help-command "  test [name]                              " "test connectivity")
     (help-command "  wait-for-up [name] [--timeout ms]        " "wait for the transactor to be up")
     (help-command "  console [name] [--console-port 8080]     " "start datomic console")
     (help-command "  backup <name> <db>                       " (str "back up db to " root "/<name>/backups/<db>"))
     (help-command "  restore <name> <db>                      " (str "restore db from " root "/<name>/backups/<db> (stop the transactor first)"))
     (help-command "  delete <name> [--yes]                    " (str "delete " root "/<name>"))
     (info "Give each transactor its own port: bb datomic up other --port 4336"))))

(def spec
  {:data-dir     {:coerce :string}
   :port         {:coerce :long :default default-port}
   :console-port {:coerce :long :default default-console-port}
   :timeout      {:coerce :long}
   :yes          {:coerce :boolean}})

(def commands
  [{:cmds [] :fn help}
   {:cmds ["help"] :fn help}
   {:cmds ["up"] :fn up :args->opts [:name] :exec-args {:name default-name}}
   {:cmds ["create"] :fn create :args->opts [:name] :exec-args {:name default-name}}
   {:cmds ["list"] :fn list-transactors}
   {:cmds ["wait-for-up"] :fn wait-for-up :args->opts [:name] :exec-args {:name default-name}}
   {:cmds ["test"] :fn test :args->opts [:name] :exec-args {:name default-name}}
   {:cmds ["console"] :fn console :args->opts [:name] :exec-args {:name default-name}}
   {:cmds ["backup"] :fn backup :args->opts [:name :db-name]}
   {:cmds ["restore"] :fn restore :args->opts [:name :db-name]}
   {:cmds ["delete"] :fn delete :args->opts [:name]}])

(defn dispatch!
  "Dispatches datomic CLI `args`. Accepts optional `opts` map with `:data-dir`
  (defaults to \"data\")."
  ([args] (dispatch! {} args))
  ([{:keys [data-dir]} args]
   (binding [*data-dir* (or data-dir *data-dir* default-data-dir)]
     (cli/dispatch commands args {:spec spec}))))

(defn -main
  "CLI entrypoint for `bb datomic`. Pass an optional leading options map (e.g.
  `{:data-dir \".datomic\"}`) before CLI args to override the default data dir."
  [& args]
  (if (map? (first args))
    (dispatch! (first args) (rest args))
    (dispatch! {} args)))
