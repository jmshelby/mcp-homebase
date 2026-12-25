(ns homebase.connector
  "What a connector must provide. See docs/writing-a-connector.md."
  (:require [clojure.string :as str]))

(defn user-error
  "An error whose message is safe and useful to show to the AI."
  [msg]
  (ex-info msg {:homebase/user-error true}))

(defn user-error? [e] (boolean (:homebase/user-error (ex-data e))))

(defn- type-ok? [type v]
  (case type
    "string" (string? v)
    "integer" (integer? v)
    "number" (number? v)
    "boolean" (boolean? v)
    "array" (sequential? v)
    "object" (map? v)
    true))

(defn- check [path {:keys [type enum items minimum maximum minItems maxItems maxLength
                           pattern properties required additionalProperties]} v]
  (cond
    (not (type-ok? type v)) (str path " must be " (if (#{"integer" "array" "object"} type) "an " "a ") type)
    (and enum (not (some #{v} enum))) (str path " must be one of: " (str/join ", " enum))
    (and minimum (< v minimum)) (str path " must be at least " minimum)
    (and maximum (> v maximum)) (str path " must be at most " maximum)
    (and maxLength (> (count v) maxLength)) (str path " is too long")
    (and pattern (not (re-find (re-pattern pattern) v))) (str path " has the wrong format")
    (and minItems (< (count v) minItems)) (str path " needs at least " minItems " item(s)")
    (and maxItems (> (count v) maxItems)) (str path " allows at most " maxItems " items")
    (= type "array") (first (keep-indexed #(check (str path "[" %1 "]") items %2) v))
    (= type "object")
    (or (some #(when-not (contains? v (keyword %)) (str "missing " %)) required)
        (some (fn [[k x]]
                (if-let [s (get properties k)]
                  (check (name k) s x)
                  (when (false? additionalProperties) (str "unknown argument " (name k)))))
              v))))

(defn invalid-args
  "A sentence describing what is wrong with args, or nil. Covers the parts of
  JSON Schema that tool inputs need."
  [schema args]
  (check "arguments" (assoc schema :type "object") args))

(defn- validate! [{:keys [id name tools] :as connector}]
  (when-not (and (string? id) (re-matches #"[a-z0-9][a-z0-9-]*" id))
    (throw (ex-info (str "Connector id must be lowercase letters, digits and dashes: " (pr-str id)) {})))
  (when-not (and (string? name) (seq tools)
                 (every? #(and (:name %) (:description %) (ifn? (:handler %))) tools))
    (throw (ex-info (str "Connector " id " needs a name, and tools with a name, description and handler") {})))
  connector)

(defn load-connectors
  "Builds {id connector} from the :connectors config."
  [config]
  (into {}
        (for [[id {:keys [create] :as settings}] config]
          (let [f (or (and (qualified-symbol? create) (requiring-resolve create))
                      (throw (ex-info (str "Connector " id " needs :create, such as homebase.connectors.mail/create") {})))]
            [id (validate! (assoc (f (dissoc settings :create)) :id id))]))))
