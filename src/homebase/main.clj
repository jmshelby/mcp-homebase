(ns homebase.main
  (:gen-class)
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [homebase.connector :as connector]
            [homebase.http :as http]
            [homebase.log :refer [log]]
            [homebase.mcp :as mcp]
            [homebase.oauth :as oauth]
            [ring.adapter.jetty :as jetty]))

(defn- read-secret
  "Secrets are files, one per name. systemd puts them in CREDENTIALS_DIRECTORY."
  [dir secret-name]
  (let [secret-name (str secret-name)
        f (io/file dir secret-name)]
    (when-not (re-matches #"[A-Za-z0-9_-]+" secret-name)
      (throw (ex-info (str "Secret names use letters, digits, - and _: " secret-name) {})))
    (when-not (.isFile f)
      (throw (ex-info (str "Secret \"" secret-name "\" is not set") {})))
    (str/trim (slurp f))))

(defn load-config [file]
  (let [dir (or (System/getenv "CREDENTIALS_DIRECTORY") (System/getenv "HOMEBASE_SECRETS") "secrets")
        config (edn/read-string {:readers {'secret #(read-secret dir %)}} (slurp file))
        {:keys [public-url passphrase-hash connectors]} config]
    (when-not (re-matches #"https://[^/?#]+/?|http://(localhost|127\.0\.0\.1)(:\d+)?/?" (str public-url))
      (throw (ex-info ":public-url must look like https://mcp.example.com, with no path" {})))
    (when-not (str/starts-with? (str passphrase-hash) "pbkdf2-sha256:")
      (throw (ex-info ":passphrase-hash is missing. Create one with the hash-passphrase command" {})))
    (when-not (seq connectors) (throw (ex-info "Set up at least one connector under :connectors" {})))
    (merge {:host "127.0.0.1" :port 8420 :data-dir "data"
            :redirect-uris ["https://claude.ai/api/mcp/auth_callback"]}
           config)))

(defn start! [{:keys [host port data-dir public-url passphrase-hash redirect-uris] :as config}]
  (let [connectors (connector/load-connectors (:connectors config))
        oauth (oauth/create {:file (io/file data-dir "sign-ins.json") :passphrase-hash passphrase-hash
                             :redirect-uris redirect-uris :connector-ids (keys connectors)})
        server (jetty/run-jetty (http/handler {:public-url public-url :connectors connectors :oauth oauth})
                                {:host host :port port :join? false :min-threads 4 :max-threads 24
                                 :send-server-version? false :max-idle-time 60000})]
    (log :info "started" :version @mcp/server-version :host host :port port :connectors (keys connectors))
    {:server server
     :stop (fn [] (.stop server) (doseq [{:keys [close]} (vals connectors) :when close] (close)))}))

(defn- hash-passphrase
  "Reads the passphrase from stdin, so it never shows up in a process list."
  []
  (let [p (or (read-line) "")]
    (when (< (count p) 16)
      (throw (ex-info "Use at least 16 characters, such as five random words" {})))
    (println (oauth/hash-passphrase p))))

(defn -main [& [command & args]]
  (try
    (case command
      "hash-passphrase" (hash-passphrase)
      "check-config" (do (connector/load-connectors (:connectors (load-config (or (first args) "config.edn"))))
                         (println "Config is fine."))
      "version" (println @mcp/server-version)
      (let [{:keys [stop]} (start! (load-config (or command "config.edn")))]
        (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable stop))))
    (catch Exception e
      (binding [*out* *err*] (println "Error:" (or (ex-message e) (str (class e)))))
      (System/exit 1)))
  (when (#{"hash-passphrase" "check-config" "version"} command) (shutdown-agents) (System/exit 0)))
