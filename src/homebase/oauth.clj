(ns homebase.oauth
  "Sign-in for a single owner: OAuth 2.1 with PKCE, public clients only.

  Tokens are random and only their hashes are stored. Each token works for one
  connector. Refresh tokens rotate, and reusing an old one ends the connection."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [homebase.log :refer [log]])
  (:import (java.nio.file Files StandardCopyOption OpenOption)
           (java.nio.file.attribute FileAttribute PosixFilePermissions)
           (java.security MessageDigest SecureRandom)
           (java.util Base64)
           (javax.crypto SecretKeyFactory)
           (javax.crypto.spec PBEKeySpec)))

(def access-ttl (* 60 60 1000))
(def refresh-ttl (* 30 24 60 60 1000))
(def code-ttl (* 60 1000))
(def pending-ttl (* 10 60 1000))
;; A reply can get lost on the way. Within this window a retry gets new tokens
;; instead of counting as theft.
(def retry-window (* 60 1000))
(def max-clients 50)
(def max-pending 200)

(defn- b64 [^bytes bs] (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bs))
(defn- sha256 [^String s] (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8")))
(defn hash-token [s] (b64 (sha256 s)))
(let [rng (SecureRandom.)]
  (defn- random-bytes [n] (let [b (byte-array n)] (.nextBytes rng b) b)))
(defn random-token [] (b64 (random-bytes 32)))
(defn- same? [^String a ^String b]
  (MessageDigest/isEqual (.getBytes a "UTF-8") (.getBytes b "UTF-8")))

;; --- passphrase

(def ^:private iterations 600000)

(defn- pbkdf2 [^String pass ^bytes salt n]
  (.getEncoded (.generateSecret (SecretKeyFactory/getInstance "PBKDF2WithHmacSHA256")
                                (PBEKeySpec. (.toCharArray pass) salt n 256))))

(defn hash-passphrase [pass]
  (let [salt (random-bytes 16)]
    (str/join ":" ["pbkdf2-sha256" iterations (b64 salt) (b64 (pbkdf2 pass salt iterations))])))

(defn passphrase-ok? [stored pass]
  (let [[kind n salt expected] (str/split (str/trim stored) #":")]
    (when-not (and (= kind "pbkdf2-sha256") expected)
      (throw (ex-info "The stored passphrase hash is not in a known format" {})))
    (same? expected (b64 (pbkdf2 pass (.decode (Base64/getUrlDecoder) ^String salt) (parse-long n))))))

;; --- state
;; :clients and :tokens are saved to disk. :pending, :codes and :failures are not.

(def ^:private empty-state {:clients {} :tokens {} :pending {} :codes {} :failures []})

(defn- save! [file state]
  (let [target (.toPath (io/file file))
        tmp (Files/createTempFile (.getParent target) "state" ".tmp"
                                  (into-array FileAttribute
                                              [(PosixFilePermissions/asFileAttribute
                                                (PosixFilePermissions/fromString "rw-------"))]))]
    (Files/writeString tmp (json/write-str (select-keys state [:clients :tokens])) (into-array OpenOption []))
    (Files/move tmp target (into-array StandardCopyOption
                                       [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))))

(defn- load-state [file]
  (if (.exists (io/file file))
    (let [raw (json/read-str (slurp file))
          entries (fn [k] (update-vals (get raw k) #(update-keys % keyword)))]
      (assoc empty-state :clients (entries "clients") :tokens (entries "tokens")))
    empty-state))

(defn create
  [{:keys [file passphrase-hash redirect-uris connector-ids now]
    :or {now #(System/currentTimeMillis)}}]
  (io/make-parents file)
  {:state (atom (load-state file)) :lock (Object.) :file file :now now
   :passphrase-hash passphrase-hash
   :redirect-uris (set redirect-uris) :connector-ids (set connector-ids)})

(defn- live [m now] (into {} (filter (fn [[_ v]] (> (:expires v) now))) m))

(defn- transact!
  "Runs (f state now), which returns [new-state result]. Saves before returning,
  so a token is never handed out and then forgotten."
  [{:keys [state lock file now]} f]
  (locking lock
    (let [t (now)
          before (-> @state (update :tokens live t) (update :codes live t) (update :pending live t))
          [after result] (f before t)]
      (when (not= (select-keys after [:clients :tokens]) (select-keys @state [:clients :tokens]))
        (save! file after))
      (reset! state after)
      result)))

(defn- end-connection [state grant]
  (update state :tokens (fn [ts] (into {} (remove (fn [[_ t]] (= grant (:grant t)))) ts))))

;; --- registering

(defn register! [{:keys [redirect-uris] :as oauth} {uris :redirect_uris client-name :client_name}]
  (if-not (and (sequential? uris) (seq uris) (every? redirect-uris uris))
    {:error "invalid_redirect_uri" :error_description "That callback address is not allowed on this server"}
    (transact!
     oauth
     (fn [state now]
       (let [id (str (random-uuid))
             client-name (let [s (str (or client-name "An AI app"))] (subs s 0 (min 80 (count s))))
             in-use (set (map :client (vals (:tokens state))))
             ;; Drop the oldest unused registrations once there are too many.
             spare (->> (:clients state) (remove (comp in-use key)) (sort-by (comp :created val)) (map key))
             excess (max 0 (- (inc (count (:clients state))) max-clients))]
         [(-> state
              (update :clients #(apply dissoc % (take excess spare)))
              (assoc-in [:clients id] {:name client-name :redirects (vec uris) :created now}))
          {:client_id id :client_name client-name :redirect_uris (vec uris)
           :client_id_issued_at (quot now 1000)
           :token_endpoint_auth_method "none"
           :grant_types ["authorization_code" "refresh_token"] :response_types ["code"]}])))))

;; --- signing in

(defn begin!
  "Checks an authorization request. Returns {:pending id ...} for the sign-in
  page, {:error ...} to send back to the app, or {:fatal ...} when the callback
  cannot be trusted and nothing may be sent there."
  [{:keys [connector-ids] :as oauth} connector-of {:keys [client_id redirect_uri response_type code_challenge
                                                          code_challenge_method state resource]}]
  (let [client (get-in @(:state oauth) [:clients client_id])
        connector (if resource (connector-of resource)
                      (when (= 1 (count connector-ids)) (first connector-ids)))
        fail (fn [code why] {:error code :error_description why :redirect redirect_uri :state state})]
    (cond
      (nil? client) {:fatal "This app is not registered here. Remove the connector in the app and add it again."}
      (not (some #{redirect_uri} (:redirects client))) {:fatal "The app asked to be called back at an address it did not register."}
      (not= "code" response_type) (fail "unsupported_response_type" "Only code is supported")
      (not (and (= "S256" code_challenge_method) (re-matches #"[A-Za-z0-9_-]{43}" (str code_challenge))))
      (fail "invalid_request" "PKCE with S256 is required")
      (not (connector-ids connector)) (fail "invalid_target" "Unknown connector")
      :else
      (transact! oauth
                 (fn [s now]
                   (if (>= (count (:pending s)) max-pending)
                     [s (fail "temporarily_unavailable" "Too many sign-ins in progress")]
                     (let [id (random-token)]
                       [(assoc-in s [:pending id] {:client client_id :redirect redirect_uri :challenge code_challenge
                                                   :state state :connector connector :expires (+ now pending-ttl)})
                        {:pending id :client-name (:name client) :connector connector :redirect redirect_uri}])))))))

(def ^:private failure-window (* 15 60 1000))

(defn- too-many? [failures ip]
  (or (>= (count (filter #(= ip (:ip %)) failures)) 5) (>= (count failures) 20)))

(defn approve!
  "Checks the passphrase. Returns {:redirect :code :state}, {:retry message ...}
  or {:fatal message}."
  [{:keys [passphrase-hash] :as oauth} pending-id passphrase ip]
  (let [reserve (transact! oauth
                           (fn [s now]
                             (let [s (update s :failures (fn [fs] (filterv #(> (:at %) (- now failure-window)) fs)))
                                   p (get-in s [:pending pending-id])]
                               (cond
                                 (nil? p) [s {:fatal "This sign-in page expired. Start again from the app."}]
                                 (too-many? (:failures s) ip) [s {:fatal "Too many wrong attempts. Try again in 15 minutes."}]
                                 ;; Count it as a failure first, so parallel guesses cannot slip past the limit.
                                 :else (let [mark {:ip ip :at now :id (random-uuid)}]
                                         [(update s :failures conj mark) {:pending p :mark mark}])))))]
    (cond
      (:fatal reserve) reserve
      (not (passphrase-ok? passphrase-hash (str passphrase)))
      (do (log :warn "sign-in refused" :ip ip)
          (assoc (:pending reserve) :retry "That passphrase is not right."))
      :else
      (transact! oauth
                 (fn [s now]
                   (let [p (get-in s [:pending pending-id]) code (random-token)
                         s (update s :failures (fn [fs] (filterv #(not= % (:mark reserve)) fs)))]
                     (if-not p
                       [s {:fatal "This sign-in page was already used."}]
                       (do (log :info "sign-in approved" :connector (:connector p) :ip ip)
                           [(-> s (update :pending dissoc pending-id)
                                (assoc-in [:codes (hash-token code)]
                                          (assoc (dissoc p :state) :expires (+ now code-ttl) :grant (str (random-uuid)))))
                            {:redirect (:redirect p) :state (:state p) :code code}]))))))))

;; --- tokens

(def ^:private bad-grant {:error "invalid_grant" :error_description "Sign in again"})

(defn- issue [state now {:keys [client connector grant]}]
  (let [access (random-token) refresh (random-token)
        base {:client client :connector connector :grant grant}]
    [(-> state
         (assoc-in [:tokens (hash-token access)] (assoc base :kind "access" :expires (+ now access-ttl)))
         (assoc-in [:tokens (hash-token refresh)] (assoc base :kind "refresh" :expires (+ now refresh-ttl))))
     {:access_token access :refresh_token refresh :token_type "Bearer" :expires_in (quot access-ttl 1000)}]))

(defn- exchange-code [state now {:keys [code client_id redirect_uri code_verifier]} connector]
  (let [k (hash-token (str code)) c (get-in state [:codes k])]
    (cond
      (nil? c) [state bad-grant]
      ;; Someone else has this code: end whatever it was used for.
      (:used c) [(end-connection state (:grant c)) bad-grant]
      (not (and (= client_id (:client c)) (= redirect_uri (:redirect c))
                (or (nil? connector) (= connector (:connector c)))
                (same? (:challenge c) (hash-token (str code_verifier)))))
      [(update state :codes dissoc k) bad-grant]
      :else (issue (assoc-in state [:codes k :used] true) now c))))

(defn- refresh [state now {:keys [refresh_token client_id]} connector]
  (let [k (hash-token (str refresh_token)) t (get-in state [:tokens k])]
    (cond
      (not (and t (= "refresh" (:kind t)) (= client_id (:client t))
                (or (nil? connector) (= connector (:connector t)))))
      [state bad-grant]
      (and (:used t) (> now (+ (:used t) retry-window)))
      (do (log :warn "old refresh token reused, connection ended" :connector (:connector t))
          [(end-connection state (:grant t)) bad-grant])
      :else (issue (update-in state [:tokens k :used] #(or % now)) now t))))

(defn token!
  "The token endpoint. connector-of turns a resource address into a connector id."
  [oauth connector-of {:keys [grant_type resource] :as params}]
  (let [connector (some-> resource connector-of)]
    (if (and resource (nil? connector))
      {:error "invalid_target" :error_description "Unknown connector"}
      (case grant_type
        "authorization_code" (transact! oauth #(exchange-code %1 %2 params connector))
        "refresh_token" (transact! oauth #(refresh %1 %2 params connector))
        {:error "unsupported_grant_type"}))))

(defn valid-access? [{:keys [state now]} token connector]
  (let [t (get-in @state [:tokens (hash-token (str token))])]
    (boolean (and t (= "access" (:kind t)) (= connector (:connector t)) (> (:expires t) (now))))))

(defn revoke! [oauth {:keys [token]}]
  (transact! oauth (fn [s _] [(if-let [t (get-in s [:tokens (hash-token (str token))])]
                                (end-connection s (:grant t)) s) nil])))
