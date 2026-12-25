(ns homebase.log
  "One JSON object per line on stdout. Never pass message content or secrets."
  (:require [clojure.data.json :as json]))

(defn log [level msg & {:as fields}]
  (let [line (json/write-str (merge {:level (name level) :msg msg} fields))]
    (locking *out* (println line) (flush))))
