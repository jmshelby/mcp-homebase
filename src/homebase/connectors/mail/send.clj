(ns homebase.connectors.mail.send
  "Checks, builds and sends messages over SMTP. Knows nothing about the mailbox."
  (:require [clojure.string :as str]
            [homebase.connector :refer [user-error]])
  (:import (jakarta.mail Message$RecipientType Session)
           (jakarta.mail.internet InternetAddress MimeMessage)
           (java.util Date Properties)))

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
  "Only well-formed ids: these headers come from other people's mail."
  [s]
  (re-seq #"<[^<>\s]+>" (str s)))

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
      (.setHeader m "References" (str/join "\r\n " (distinct (concat (message-ids references) [answered])))))
    (doto m .saveChanges)))
