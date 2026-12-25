(ns build
  "clojure -T:build uber :version '\"1.2.3\"'"
  (:require [clojure.tools.build.api :as b]))

(def classes "target/classes")

(defn uber [{:keys [version] :or {version "dev"}}]
  (let [basis (b/create-basis {:project "deps.edn"})]
    (b/delete {:path "target"})
    (b/copy-dir {:src-dirs ["src" "resources"] :target-dir classes})
    (b/write-file {:path (str classes "/homebase/version.txt") :string (str version)})
    (b/compile-clj {:basis basis :class-dir classes
                    :ns-compile '[homebase.main homebase.connectors.mail]})
    (b/uber {:class-dir classes :uber-file "target/homebase.jar" :basis basis
             :main 'homebase.main})
    (println "Built target/homebase.jar" (str version))))
