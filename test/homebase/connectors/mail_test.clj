(ns homebase.connectors.mail-test
  "Runs the mail tools against GreenMail, a throwaway IMAP server."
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

(use-fixtures :each
  (fn [t]
    (let [port (with-open [s (java.net.ServerSocket. 0)] (.getLocalPort s))
          g (GreenMail. (ServerSetup. port "127.0.0.1" "imap"))]
      (try
        (.start g)
        (.setUser g user user "secret")
        (binding [*green* g]
          (with-open [s (store)] (doseq [f ["Deleted Messages" "Trash" "Junk" "Bills"]] (.create (.getFolder s ^String f) Folder/HOLDS_MESSAGES)))
          (let [c (mail/create {:host "127.0.0.1" :port (.getPort (.getImap g)) :tls false :username user :password "secret"})]
            (binding [*tools* (into {} (map (juxt :name :handler)) (:tools c))] (t))
            ((:close c))))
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
