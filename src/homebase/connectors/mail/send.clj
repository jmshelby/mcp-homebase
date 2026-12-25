(ns homebase.connectors.mail.send
  "Checks, builds and sends messages over SMTP. Knows nothing about the mailbox."
  (:require [clojure.string :as str]
            [homebase.connector :refer [user-error]])
  (:import (jakarta.mail AuthenticationFailedException Message$RecipientType MessagingException
                         SendFailedException Session Transport)
           (jakarta.mail.internet InternetAddress MimeMessage)
           (java.util Date Properties)
           (org.eclipse.angus.mail.smtp SMTPSendFailedException)))

;; --- checking

(defn plain-address?
  "True for name@example.com and nothing around it: no display name, no second
  address, no line break. ASCII only, so no look-alike letters."
  [s]
  (boolean (and (string? s)
                (re-matches #"[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+" s))))

(defn check-message!
  "Returns args when a message can safely be built from them."
  [{:keys [to cc subject] :as args}]
  (when-let [bad (first (remove plain-address? (concat to cc)))]
    (throw (user-error (str "Not a plain address: " (pr-str bad) ". Use one like ann@example.com, without a name."))))
  ;; A line break here could add headers, such as another recipient.
  (when (re-find #"[\p{Cc}\p{Zl}\p{Zp}]" subject)
    (throw (user-error "The subject must be one line of text.")))
  args)

(defn check-allowed!
  "Refuses the whole message unless every recipient is on the owner's list."
  [send-to {:keys [to cc]}]
  (let [allowed (set (map str/lower-case send-to))
        strangers (distinct (remove (comp allowed str/lower-case) (concat to cc)))]
    (when (seq strangers)
      (throw (user-error (str "Nothing was sent. The owner's settings do not allow sending to " (str/join ", " strangers)
                              ". Use save_draft instead, so the owner can send it."))))))

;; --- building

(defn- message-ids
  "Only well-formed ids of printable ASCII: these headers come from other
  people's mail, and a strict server would refuse anything odd."
  [s]
  (re-seq #"<[!-;=?-~]{1,250}>" (str s)))

(defn build
  "A plain-text message. reply-headers are the :message-id and :references of the
  message being answered, or nil."
  ^MimeMessage [^InternetAddress from {:keys [to cc subject text]} {:keys [message-id references]}]
  (let [addresses (fn [as] (into-array InternetAddress (map #(InternetAddress. ^String % true) as)))
        ;; Without mail.from, the message id would contain this machine's name.
        session (Session/getInstance (doto (Properties.) (.put "mail.from" (.getAddress from))))
        answered (first (message-ids message-id))
        m (doto (MimeMessage. session)
            (.setFrom from)
            (.setRecipients Message$RecipientType/TO ^"[Ljakarta.mail.Address;" (addresses to))
            (.setSubject subject "UTF-8")
            (.setText text "UTF-8")
            (.setSentDate (Date.)))]
    (when (seq cc) (.setRecipients m Message$RecipientType/CC ^"[Ljakarta.mail.Address;" (addresses cc)))
    (when answered
      (.setHeader m "In-Reply-To" answered)
      (.setHeader m "References" (str/join "\r\n " (distinct (concat (take-last 20 (message-ids references)) [answered])))))
    (doto m .saveChanges)))

;; --- sending

(def ^:private day (* 24 60 60 1000))

(defn reserve!
  "Counts one attempt against the daily limit, or refuses. sent holds the times
  of recent attempts, so a restart starts the count again."
  [sent limit now]
  (swap! sent (fn [times]
                (let [recent (filterv #(> % (- now day)) times)]
                  (when (>= (count recent) limit)
                    (throw (user-error (str "Nothing was sent. The limit of " limit " messages in 24 hours is used up. Use save_draft instead."))))
                  (conj recent now))))
  nil)

(defn- connect ^Transport [{:keys [host port username password tls]}]
  (let [secure (not (false? tls))
        props (doto (Properties.)
                (.putAll (update-keys {"auth" "true"
                                       ;; Port 465 is encrypted from the start. Others must switch before the login.
                                       "ssl.enable" (str (and secure (= 465 port)))
                                       "starttls.enable" (str secure) "starttls.required" (str (and secure (not= 465 port)))
                                       "ssl.checkserveridentity" "true"
                                       ;; Otherwise this machine's name ends up in the headers.
                                       "localhost" "localhost"
                                       "connectiontimeout" "15000" "timeout" "45000" "writetimeout" "15000"}
                                      #(str "mail.smtp." %))))
        transport (.getTransport (Session/getInstance props) "smtp")]
    (try (.connect transport host (int port) username password)
         transport
         (catch AuthenticationFailedException _
           (throw (user-error "The sending server refused the login. Nothing was sent.")))
         (catch MessagingException _
           (throw (user-error "Cannot reach the sending server safely. Nothing was sent."))))))

(defn- close! [^Transport t] (try (.close t) (catch MessagingException _)))

(defn check-login! [smtp] (close! (connect smtp)))

(defn- refused?
  "True when the server said no. A lost connection also arrives as a
  SMTPSendFailedException, but with -1 instead of a reply code."
  [e]
  (if (instance? SMTPSendFailedException e)
    (<= 400 (.getReturnCode ^SMTPSendFailedException e) 599)
    (instance? SendFailedException e)))

(defn deliver!
  "Sends once and never retries. An error says whether the message may have gone."
  [smtp ^MimeMessage m]
  (let [transport (connect smtp)]
    (try (.sendMessage transport m (.getAllRecipients m))
         nil
         (catch MessagingException e
           (throw (if (refused? e)
                    (user-error "The sending server refused this message. Nothing was sent.")
                    (ex-info "The connection dropped while sending, so the message may have gone out. Finding no copy in the sent folder does not mean it failed. Ask the user before trying again."
                             {:homebase/user-error true ::unknown true}))))
         (finally (close! transport)))))

(defn unknown-outcome? [e] (boolean (::unknown (ex-data e))))
