(ns homebase.http
  "Routes. Every connector is served at /<id>/mcp; sign-in is shared."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [homebase.log :refer [log]]
            [homebase.mcp :as mcp]
            [homebase.oauth :as oauth])
  (:import (java.net InetAddress URI URLDecoder URLEncoder)))

(def max-body (* 1024 1024))

(defn- read-body [{:keys [body]}]
  (if-not body
    ""
    (let [bs (.readNBytes ^java.io.InputStream body (inc max-body))]
      (when (<= (alength bs) max-body) (String. bs "UTF-8")))))

(defn- decode [s] (URLDecoder/decode ^String s "UTF-8"))
(defn- encode [s] (URLEncoder/encode (str s) "UTF-8"))

(defn- parse-params [s]
  (try
    (into {} (for [pair (str/split (or s "") #"&") :when (seq pair)
                   :let [[k v] (str/split pair #"=" 2)]]
               [(keyword (decode k)) (decode (or v ""))]))
    (catch IllegalArgumentException _ {})))

(defn- parse-json [s]
  (try (json/read-str s :key-fn keyword) (catch Exception _ ::bad)))

(defn- json-reply [status body & [headers]]
  {:status status
   :headers (merge {"Content-Type" "application/json" "Cache-Control" "no-store"} headers)
   :body (json/write-str body :escape-slash false)})

(defn- escape [s] (str/escape (str s) {\& "&amp;" \< "&lt;" \> "&gt;" \" "&quot;" \' "&#39;"}))

(def ^:private style
  ":root{color-scheme:light dark}body{font:1rem/1.5 system-ui,sans-serif;max-width:26rem;margin:15vh auto;padding:0 1.5rem}
input,button{font:inherit;width:100%;box-sizing:border-box;padding:.6rem;margin:.4rem 0 1rem}.bad{color:#c22}code{word-break:break-all}")

(defn- page [status title body & [form-target]]
  {:status status
   :headers {"Content-Type" "text/html; charset=utf-8" "Cache-Control" "no-store"
             "X-Frame-Options" "DENY" "Referrer-Policy" "no-referrer" "X-Content-Type-Options" "nosniff"
             ;; Browsers apply form-action to the redirect that follows too.
             "Content-Security-Policy" (str "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; form-action 'self'"
                                            (when form-target (str " " form-target)))}
   :body (str "<!doctype html><html lang=en><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'><title>"
              (escape title) "</title><style>" style "</style><h1>" (escape title) "</h1>" body)})

(defn- origin [address] (let [u (URI. address)] (str (.getScheme u) "://" (.getAuthority u))))

(defn- sign-in-page [connectors {:keys [pending client-name connector redirect message]}]
  (page (if message 403 200) "Allow access?"
        (str "<p><strong>" (escape client-name) "</strong> wants to use <strong>"
             (escape (get-in connectors [connector :name])) "</strong>.</p><p>You will be sent back to <code>"
             (escape (origin redirect)) "</code>.</p>"
             (when message (str "<p class=bad>" (escape message) "</p>"))
             "<form method=post action=/authorize><input type=hidden name=pending value=\"" (escape pending)
             "\"><label>Passphrase<input type=password name=passphrase autocomplete=current-password autofocus required></label>"
             "<button>Allow</button></form><p>Not expecting this? Close the page.</p>")
        (origin redirect)))

(defn- redirect-back [base address params]
  {:status 303
   :headers {"Cache-Control" "no-store" "Referrer-Policy" "no-referrer"
             "Location" (str address (if (str/includes? address "?") "&" "?")
                             (str/join "&" (for [[k v] (assoc params :iss base) :when v] (str (name k) "=" (encode v)))))}
   :body ""})

(defn- loopback? [addr] (try (.isLoopbackAddress (InetAddress/getByName addr)) (catch Exception _ false)))

(defn client-ip
  "The visitor's address. The forwarded header counts only when it was added by
  a proxy on this machine."
  [{:keys [remote-addr headers]}]
  (let [forwarded (get headers "x-forwarded-for")]
    (if (and forwarded (loopback? remote-addr))
      (str/trim (last (str/split forwarded #",")))
      remote-addr)))

(defn handler
  [{:keys [public-url connectors oauth]}]
  (let [base (str/replace public-url #"/+$" "")
        resource (fn [id] (str base "/" id "/mcp"))
        connector-of (into {} (for [id (keys connectors)] [(resource id) id]))
        metadata-url (fn [id] (str base "/.well-known/oauth-protected-resource/" id "/mcp"))
        server-metadata {:issuer base
                         :authorization_endpoint (str base "/authorize")
                         :token_endpoint (str base "/token")
                         :registration_endpoint (str base "/register")
                         :revocation_endpoint (str base "/revoke")
                         :response_types_supported ["code"]
                         :grant_types_supported ["authorization_code" "refresh_token"]
                         :code_challenge_methods_supported ["S256"]
                         :token_endpoint_auth_methods_supported ["none"]
                         :authorization_response_iss_parameter_supported true}
        method-not-allowed (fn [allow] (json-reply 405 {:error "method_not_allowed"} {"Allow" allow}))
        not-found (json-reply 404 {:error "not_found"})

        authorize-get
        (fn [{:keys [query-string]}]
          (let [r (oauth/begin! oauth connector-of (parse-params query-string))]
            (cond (:fatal r) (page 400 "Cannot sign in" (str "<p>" (escape (:fatal r)) "</p>"))
                  (:error r) (redirect-back base (:redirect r) (select-keys r [:error :error_description :state]))
                  :else (sign-in-page connectors r))))

        authorize-post
        (fn [req]
          (let [{:keys [pending passphrase]} (parse-params (read-body req))
                r (oauth/approve! oauth pending passphrase (client-ip req))]
            (cond (:fatal r) (page 403 "Cannot sign in" (str "<p>" (escape (:fatal r)) "</p>"))
                  (:retry r) (sign-in-page connectors (assoc r :pending pending :message (:retry r)
                                                             :client-name (get-in @(:state oauth) [:clients (:client r) :name])))
                  :else (redirect-back base (:redirect r) (select-keys r [:code :state])))))

        mcp-post
        (fn [id {:keys [headers] :as req}]
          (let [[_ token] (re-matches #"(?i)bearer +(\S+)" (get headers "authorization" ""))]
            (if-not (and token (oauth/valid-access? oauth token id))
              (json-reply 401 {:error "invalid_token"}
                          {"WWW-Authenticate" (str "Bearer " (when token "error=\"invalid_token\", ")
                                                   "resource_metadata=\"" (metadata-url id) "\"")})
              (let [body (read-body req) msg (if body (parse-json body) ::too-big)]
                (case msg
                  ::too-big (json-reply 413 {:error "too_large"})
                  ::bad (json-reply 400 {:jsonrpc "2.0" :id nil :error {:code -32700 :message "Not valid JSON"}})
                  (if-let [reply (mcp/handle (connectors id) msg)]
                    (json-reply 200 reply)
                    {:status 202 :headers {} :body ""}))))))

        health
        (fn [{:keys [query-string headers remote-addr]}]
          ;; Details only for someone on this machine, not through the proxy.
          (if (and (= query-string "full") (loopback? remote-addr) (not (get headers "x-forwarded-for")))
            (let [checks (update-vals connectors (fn [{:keys [health]}]
                                                   (try (if health (health) {:ok true})
                                                        (catch Exception e {:ok false :problem (or (ex-message e) "failed")}))))]
              (json-reply 200 {:ok (every? :ok (vals checks)) :version @mcp/server-version :connectors checks
                               :connections (count (distinct (map :grant (vals (:tokens @(:state oauth))))))}))
            (json-reply 200 {:ok true})))

        route
        (fn [{:keys [uri request-method] :as req}]
          (let [[a b c d & more] (rest (str/split uri #"/" -1))
                get? (#{:get :head} request-method) post? (= :post request-method)]
            (cond
              more not-found
              (and (= a ".well-known") (= b "oauth-protected-resource") (= d "mcp") (connectors c))
              (if get? (json-reply 200 {:resource (resource c) :resource_name (:name (connectors c))
                                        :authorization_servers [base] :bearer_methods_supported ["header"]})
                  (method-not-allowed "GET"))
              (and (= a ".well-known") (= b "oauth-authorization-server") (nil? c))
              (if get? (json-reply 200 server-metadata) (method-not-allowed "GET"))
              (and (= b "mcp") (nil? c) (connectors a))
              (if post? (mcp-post a req) (method-not-allowed "POST"))
              b not-found
              :else
              (case a
                "authorize" (cond get? (authorize-get req) post? (authorize-post req) :else (method-not-allowed "GET, POST"))
                "register" (if-not post? (method-not-allowed "POST")
                                   (let [body (parse-json (or (read-body req) ""))
                                         r (oauth/register! oauth (if (map? body) body {}))]
                                     (json-reply (if (:error r) 400 201) r)))
                "token" (if-not post? (method-not-allowed "POST")
                                (let [r (oauth/token! oauth connector-of (parse-params (read-body req)))]
                                  (json-reply (if (:error r) 400 200) r)))
                "revoke" (if-not post? (method-not-allowed "POST")
                                 (do (oauth/revoke! oauth (parse-params (read-body req))) (json-reply 200 {})))
                "healthz" (health req)
                not-found))))]
    (fn [req]
      (try (route req)
           (catch Exception e
             (log :error "request failed" :path (:uri req) :error (.getName (class e)))
             (json-reply 500 {:error "server_error"}))))))
