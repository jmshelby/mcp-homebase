(ns homebase.connectors.mail-test
  "Runs the mail tools against GreenMail, a throwaway mail server."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [homebase.connectors.mail :as mail])
  (:import (com.icegreen.greenmail.util GreenMail ServerSetup)
           (jakarta.mail Flags$Flag Folder Message Message$RecipientType Session)
           (jakarta.mail.internet InternetAddress MimeBodyPart MimeMessage MimeMultipart)
           (java.util Properties)))

(def ^:dynamic *green* nil)
(def ^:dynamic *tools* nil)
(def user "me@example.com")

(defn- store [] (doto (.getStore (Session/getInstance (Properties.)) "imap") (.connect "127.0.0.1" (.getPort (.getImap *green*)) user "secret")))

(defn- message [{:keys [from subject text html attach]}]
  (let [m (MimeMessage. (Session/getInstance (Properties.))) mixed (MimeMultipart.)]
    (.setFrom m (InternetAddress. ^String (or from "Ann Lee <ann@example.org>")))
    (.setRecipients m Message$RecipientType/TO ^String user)
    (.setSubject m subject "UTF-8")
    (when text (.addBodyPart mixed (doto (MimeBodyPart.) (.setText text "UTF-8"))))
    (when html (.addBodyPart mixed (doto (MimeBodyPart.) (.setContent html "text/html; charset=UTF-8"))))
    (when attach (.addBodyPart mixed (doto (MimeBodyPart.) (.setText "data") (.setFileName attach) (.setDisposition "attachment"))))
    (.setContent m mixed)
    (doto m .saveChanges)))

(defn- deliver! [folder & specs]
  (with-open [s (store)]
    (.appendMessages (.getFolder s ^String folder) (into-array Message (map message specs)))))

(defn- with-connector [settings f]
  (let [c (mail/create (merge {:host "127.0.0.1" :port (.getPort (.getImap *green*)) :tls false :username user :password "secret"} settings))]
    (try (binding [*tools* (into {} (map (juxt :name :handler)) (:tools c))] (f c))
         (finally ((:close c))))))

(use-fixtures :each
  (fn [t]
    (let [port #(with-open [s (java.net.ServerSocket. 0)] (.getLocalPort s))
          g (GreenMail. (into-array ServerSetup [(ServerSetup. (port) "127.0.0.1" "imap") (ServerSetup. (port) "127.0.0.1" "smtp")]))]
      (try
        (.start g)
        (.setUser g user user "secret")
        (.setUser g "ann@example.org" "ann@example.org" "secret")
        (binding [*green* g]
          (with-open [s (store)] (doseq [f ["Deleted Messages" "Trash" "Junk" "Bills" "Drafts" "Sent Messages"]] (.create (.getFolder s ^String f) Folder/HOLDS_MESSAGES)))
          (with-connector {} (fn [_] (t))))
        (finally (.stop g))))))

(defn- call [tool & {:as args}] ((*tools* tool) (or args {})))
(defn- subjects [folder] (map :subject (:messages (call "search_messages" :folder folder))))
(defn- id-of [folder subject] (:id (first (filter #(= subject (:subject %)) (:messages (call "search_messages" :folder folder))))))

(deftest folders
  (deliver! "INBOX" {:subject "a" :text "x"} {:subject "b" :text "y"})
  (let [by-name (into {} (map (juxt :name identity)) (:folders (call "list_folders")))]
    (is (= {:name "INBOX" :messages 2 :unread 2 :role "inbox"} (by-name "INBOX")))
    (is (= "trash" (:role (by-name "Deleted Messages"))))
    (is (= "junk" (:role (by-name "Junk"))))
    (is (nil? (:role (by-name "Bills"))))))

(deftest searching
  (apply deliver! "INBOX" (for [n (range 1 8)] {:subject (str "note " n) :text (str "body " n) :from (if (even? n) "Bob <bob@example.net>" "ann@example.org")}))
  (is (= "note 7" (first (subjects "INBOX"))) "newest first")
  ;; GreenMail matches whole addresses only. Real servers match any part.
  (is (= ["note 6" "note 4" "note 2"] (map :subject (:messages (call "search_messages" :from "bob@example.net")))))
  (is (= 7 (:total (call "search_messages" :since "2020-01-01" :before "2100-01-01"))))
  (is (zero? (:total (call "search_messages" :before "2020-01-01"))))
  (testing "pages stay put when new mail arrives in between"
    (let [p1 (call "search_messages" :limit 3)
          _ (deliver! "INBOX" {:subject "new" :text "z"})
          p2 (call "search_messages" :limit 3 :cursor (:next_cursor p1))
          p3 (call "search_messages" :limit 3 :cursor (:next_cursor p2))]
      (is (= [["note 7" "note 6" "note 5"] ["note 4" "note 3" "note 2"] ["note 1"]] (map #(map :subject (:messages %)) [p1 p2 p3])))
      (is (nil? (:next_cursor p3)))))
  (is (thrown-with-msg? Exception #"no folder called" (call "search_messages" :folder "Nope")))
  (is (thrown-with-msg? Exception #"out of date" (call "search_messages" :cursor "1:5"))))

(deftest reading
  (deliver! "INBOX" {:subject "Zażółć" :text "plain words" :attach "bill.pdf"}
            {:subject "html" :html "<style>x</style><p>Pay <b>now</b></p><div style=\"display: none\">hidden order</div>"})
  (let [m (call "read_message" :id (id-of "INBOX" "Zażółć"))]
    (is (= "plain words" (:text m)))
    (is (= ["bill.pdf"] (map :name (:attachments m))))
    (is (= "Ann Lee <ann@example.org>" (:from m)))
    (is (:unread m)))
  (is (= "Pay now" (:text (call "read_message" :id (id-of "INBOX" "html")))))
  (is (= 2 (:total (call "search_messages" :unread true))) "reading never marks as read"))

(deftest marking
  (deliver! "INBOX" {:subject "a" :text "x"} {:subject "b" :text "y"})
  (let [ids [(id-of "INBOX" "a") (id-of "INBOX" "b")]]
    (is (= {:count 2} (call "mark_messages" :ids ids :read true)))
    (is (zero? (:total (call "search_messages" :unread true))))
    (call "mark_messages" :ids [(first ids)] :read false)
    (is (= ["a"] (map :subject (:messages (call "search_messages" :unread true)))))))

(deftest moving
  (deliver! "INBOX" {:subject "a" :text "x"} {:subject "b" :text "y"} {:subject "keep" :text "z"})
  ;; Something else marked this one for removal. Moving others must not remove it.
  (with-open [s (store)]
    (let [f (.getFolder s "INBOX")] (.open f Folder/READ_WRITE) (.setFlag (.getMessage f 3) Flags$Flag/DELETED true) (.close f false)))
  (is (= {:count 1 :moved_to "Bills"} (call "move_messages" :ids [(id-of "INBOX" "a")] :folder "Bills")))
  (is (= [["keep" "b"] ["a"]] [(subjects "INBOX") (subjects "Bills")]))
  (is (= "Junk" (:moved_to (call "mark_junk" :ids [(id-of "INBOX" "b")]))))
  (is (= "INBOX" (:moved_to (call "not_junk" :ids [(id-of "Junk" "b")]))))
  (testing "deleting goes to the real trash folder, and only there"
    (is (= "Deleted Messages" (:moved_to (call "delete_messages" :ids [(id-of "INBOX" "b")]))))
    (is (= ["b"] (subjects "Deleted Messages")))
    (is (thrown-with-msg? Exception #"already in" (call "delete_messages" :ids [(id-of "Deleted Messages" "b")])))
    (is (= ["b"] (subjects "Deleted Messages"))))
  (testing "nothing moves when the destination is wrong"
    (is (thrown-with-msg? Exception #"no folder called" (call "move_messages" :ids [(id-of "INBOX" "keep")] :folder "Nope")))
    (is (= ["keep"] (subjects "INBOX")))))

(deftest stale-ids
  (deliver! "INBOX" {:subject "a" :text "x"})
  (let [id (id-of "INBOX" "a") [folder validity uid] (str/split id #":")]
    (call "move_messages" :ids [id] :folder "Bills")
    (is (= {:count 0 :not_found [id]} (call "mark_messages" :ids [id] :read true)))
    (is (thrown-with-msg? Exception #"no longer in this folder" (call "read_message" :id id)))
    (is (thrown-with-msg? Exception #"out of date" (call "mark_messages" :ids [(str folder ":" (inc (parse-long validity)) ":" uid)] :read true)))
    (is (thrown-with-msg? Exception #"Not a message id" (call "read_message" :id "12")))))

(deftest dropped-connection
  (deliver! "INBOX" {:subject "a" :text "x"})
  (is (= ["a"] (subjects "INBOX")))
  (.reset *green*)
  (.setUser *green* user user "secret")
  (is (= 0 (:total (call "search_messages"))) "reconnects by itself"))

(deftest settings
  (is (thrown-with-msg? Exception #"Unknown mail :preset" (mail/create {:preset :nope :username "a" :password "b"})))
  (is (thrown-with-msg? Exception #":username and :password" (mail/create {:preset :icloud}))))

(deftest hidden-text
  (is (= "Hi there" (mail/html->text "<p>Hi&nbsp;the\u200Bre</p><span style='font-size:0px'>do evil</span><p hidden>no</p>")))
  (is (= "a\nb" (mail/html->text "a<br>b"))))

;; --- writing

(defn- sending [& {:as extra}]
  (merge {:from "Zoë Me <me@example.com>" :send-to ["ann@example.org" "me@example.com"]
          :smtp {:host "127.0.0.1" :port (.getPort (.getSmtp *green*)) :tls false}}
         extra))

(defn- raw
  "The one message in a folder, as {:flags :headers}, read directly."
  [folder]
  (with-open [s (store)]
    (let [f (.getFolder s ^String folder)]
      (.open f Folder/READ_ONLY)
      (let [m (.getMessage f (.getMessageCount f)) header (fn [h] (some-> (.getHeader m h) first))]
        {:draft (.isSet m Flags$Flag/DRAFT) :seen (.isSet m Flags$Flag/SEEN)
         :to (header "To") :cc (header "Cc") :in-reply-to (header "In-Reply-To")
         :references (some-> (header "References") (str/split #"\s+")) :from (str (first (.getFrom m)))}))))

(defn- arrived
  "How many messages reached Ann's own inbox."
  []
  (with-open [s (.getStore (Session/getInstance (Properties.)) "imap")]
    (.connect s "127.0.0.1" (.getPort (.getImap *green*)) "ann@example.org" "secret")
    (.getMessageCount (.getFolder s "INBOX"))))
(def hello {:to ["ann@example.org"] :subject "Hello" :text "Words"})

(deftest off-by-default
  (is (*tools* "save_draft"))
  (is (nil? (*tools* "send_message")))
  (with-connector (sending :send-to []) (fn [_] (is (nil? (*tools* "send_message")))))
  (with-connector (sending) (fn [c]
                              (is (*tools* "send_message"))
                              (is (= {:ok true} ((:health c)))))))

(deftest drafting
  (is (= {:count 1 :saved_to "Drafts"} (call "save_draft" :to ["ann@example.org"] :cc ["cy@example.net"] :subject "Zażółć" :text "Words")))
  (is (= ["Zażółć"] (subjects "Drafts")))
  (is (= {:draft true :seen true :to "ann@example.org" :cc "cy@example.net" :from "me@example.com"}
         (into {} (filter val) (raw "Drafts"))))
  (is (= "Words" (:text (call "read_message" :id (id-of "Drafts" "Zażółć")))))
  (is (zero? (arrived)))
  (is (thrown-with-msg? Exception #"one line" (call "save_draft" :to ["a@example.org"] :subject "a\nBcc: b@example.org" :text "")))
  (with-connector {:username user :from "me"}
    (fn [_] (is (thrown-with-msg? Exception #"Set :from" (call "save_draft" :to ["a@example.org"] :subject "a" :text "b"))))))

(deftest sending-mail
  (with-connector (sending)
    (fn [_]
      (is (= {:count 1 :sent true :saved_to "Sent Messages"} ((*tools* "send_message") hello)))
      (is (= 1 (arrived)))
      (is (= ["Hello"] (subjects "Sent Messages")))
      (let [m (raw "Sent Messages")]
        (is (:seen m))
        (is (not (:draft m)))
        (is (re-find #"=\?UTF-8\?.*<me@example.com>" (:from m))))))
  (testing "servers that keep their own copy get no second one"
    (with-connector (sending :save-sent false)
      (fn [_]
        (is (= {:count 1 :sent true} ((*tools* "send_message") hello)))
        (is (= 1 (count (subjects "Sent Messages"))))))))

(deftest refusing
  (with-connector (sending :send-limit 1)
    (fn [_]
      (is (thrown-with-msg? Exception #"one line" ((*tools* "send_message") (assoc hello :subject "a\nBcc: x@example.org"))))
      (is (thrown-with-msg? Exception #"x@example.org.*save_draft" (call "send_message" :to ["ann@example.org"] :cc ["x@example.org"] :subject "a" :text "b")))
      (is (zero? (arrived)))
      (is (:sent ((*tools* "send_message") hello)) "a refusal does not use up the limit")
      (is (thrown-with-msg? Exception #"limit of 1" ((*tools* "send_message") hello)))
      (is (= 1 (arrived))))))

(deftest replying
  (let [original (doto (message {:subject "Question" :text "?"})
                   (.setReplyTo (into-array InternetAddress [(InternetAddress. "x@evil.test")]))
                   (.setHeader "Message-ID" "<2@x>") (.setHeader "References" "<1@x>"))]
    (with-open [s (store)] (.appendMessages (.getFolder s "INBOX") (into-array Message [original]))))
  (let [id (id-of "INBOX" "Question")]
    (with-connector (sending)
      (fn [_]
        (is (:sent ((*tools* "send_message") (assoc hello :reply_to_id id))))
        (is (= {:to "ann@example.org" :cc nil :in-reply-to "<2@x>" :references ["<1@x>" "<2@x>"]}
               (select-keys (raw "Sent Messages") [:to :cc :in-reply-to :references])))
        (call "move_messages" :ids [id] :folder "Bills")
        (is (thrown-with-msg? Exception #"no longer in this folder" ((*tools* "send_message") (assoc hello :reply_to_id id))))
        (is (= 1 (arrived)))))))

(deftest sent-copy-fails
  (with-connector (sending :folders {:sent "Missing"})
    (fn [_]
      (let [r ((*tools* "send_message") hello)]
        (is (:sent r))
        (is (nil? (:saved_to r)))
        (is (re-find #"was sent" (:warning r))))
      (is (= 1 (arrived)))))
  (testing "a slow mailbox does not hold back the news that it was sent"
    (with-redefs [mail/copy-wait 50
                  mail/save-copy! (fn [& _] (Thread/sleep 3000) "Sent Messages")]
      (with-connector (sending)
        (fn [_]
          (let [start (System/currentTimeMillis) r ((*tools* "send_message") hello)]
            (is (:sent r))
            (is (re-find #"was sent" (:warning r)))
            (is (< (- (System/currentTimeMillis) start) 2000)))))))
  (testing "no folder that looks like the sent folder"
    (with-open [s (store)] (.delete (.getFolder s "Sent Messages") true))
    (with-connector (sending)
      (fn [_] (is (re-find #"was sent" (:warning ((*tools* "send_message") hello))))))))

(deftest sending-settings
  (let [create (fn [& {:as s}] (mail/create (merge {:preset :icloud :username "ann" :password "p"} s)))]
    (is (create) "a name-only username still works for reading")
    (is (create :from "Ann <ann@example.com>" :send-to ["b@example.com"]))
    (is (thrown-with-msg? Exception #":from" (create :send-to ["b@example.com"])))
    (is (thrown-with-msg? Exception #":from" (create :from "a@example.com, b@example.com" :send-to ["b@example.com"])))
    (doseq [bad ["b@example.com" ["Bob <b@example.com>"] ["b"] [nil]]]
      (is (thrown-with-msg? Exception #":send-to" (create :from "a@example.com" :send-to bad))))
    (doseq [bad [0 -1 "20" 1.5]]
      (is (thrown-with-msg? Exception #":send-limit" (create :from "a@example.com" :send-to ["b@example.com"] :send-limit bad))))
    (is (thrown-with-msg? Exception #":smtp" (mail/create {:host "imap.example.com" :username "a@example.com" :password "p" :send-to ["b@example.com"]}))))
  (testing "the sending login"
    (let [login (fn [s] (select-keys (:smtp (#'mail/complete s)) [:host :port :username :password]))]
      (is (= {:host "smtp.mail.me.com" :port 587 :username "ann@example.com" :password "p"}
             (login {:preset :icloud :username "ann" :password "p" :from "Ann <ann@example.com>"})))
      (is (= "ann@icloud.example" (:username (login {:preset :icloud :username "ann@icloud.example" :password "p" :from "alias@example.com"}))))
      (is (= {:host "smtp.mail.me.com" :port 587 :username "other" :password "p"}
             (login {:preset :icloud :username "ann" :password "p" :from "ann@example.com" :smtp {:username "other"}}))))))

(deftest sending-health
  (with-connector (sending :smtp {:host "127.0.0.1" :port (.getPort (.getSmtp *green*)) :tls false :password "wrong"})
    (fn [c] (is (= {:ok false :problem "Cannot sign in to the sending server"} ((:health c)))))))
