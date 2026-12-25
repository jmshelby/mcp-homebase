(ns homebase.connectors.mail.send-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [homebase.connector :refer [user-error?]]
            [homebase.connectors.mail.send :as send])
  (:import (com.icegreen.greenmail.util GreenMail ServerSetup)
           (jakarta.mail Message$RecipientType Session)
           (jakarta.mail.internet InternetAddress MimeMessage)
           (java.io BufferedReader ByteArrayInputStream ByteArrayOutputStream InputStreamReader)
           (java.net ServerSocket)
           (java.util Properties)))

(def from (InternetAddress. "me@example.com" "Zoë Me" "UTF-8"))
(def mail {:to ["ann@example.org"] :subject "Hi" :text "Hello"})

(defn- problem
  "The message of the user-error f throws, or nil when it throws none."
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (when (user-error? e) (ex-message e)))))

(defn- round-trip
  "What a receiver would parse from the bytes that are sent."
  [^MimeMessage m]
  (let [out (ByteArrayOutputStream.)]
    (.writeTo m out)
    (MimeMessage. (Session/getInstance (Properties.)) (ByteArrayInputStream. (.toByteArray out)))))

(deftest addresses
  (is (= mail (send/check-message! mail)))
  (is (nil? (problem #(send/check-message! (assoc mail :to ["a.b+c@example.com"])))))
  (doseq [bad ["Ann <a@example.com>" "a@example.com,b@example.com" "a@example.com\nBcc: x@evil.test"
               "a@example.com\n" "a@localhost" "" "a b@example.com"]
          field [:to :cc]]
    (is (re-find #"plain address" (str (problem #(send/check-message! (assoc mail field [bad]))))) (pr-str field bad))))

(deftest header-injection
  (doseq [bad ["Hi\r\nBcc: x@evil.test" "Hi\nthere" "Hi\r" "Hi\n" "Hi\u0000" "Hi\u2028there"]]
    (is (re-find #"one line" (str (problem #(send/check-message! (assoc mail :subject bad))))) (pr-str bad))))

(deftest allowlist
  (let [check (fn [args] (problem #(send/check-allowed! ["me@example.com" "Ann@Example.org"] args)))]
    (is (nil? (check {:to ["ME@Example.com"] :cc ["ann@example.org"]})))
    (is (re-find #"me@example.com.evil.test.*save_draft" (check {:to ["me@example.com.evil.test"]})))
    (is (check {:to ["notme@example.com"]}))
    (testing "one stranger in cc refuses everything"
      (is (re-find #"x@evil.test" (check {:to ["me@example.com"] :cc ["x@evil.test"]}))))
    (is (problem #(send/check-allowed! [] {:to ["me@example.com"]})))))

(deftest building
  (let [m (round-trip (send/build from {:to ["ann@example.org" "bob@example.net"] :cc ["cy@example.net"]
                                        :subject "Zażółć" :text "Zażółć\ngęślą"} nil))
        to (fn [t] (mapv str (.getRecipients m t)))]
    (is (= "Zażółć" (.getSubject m)))
    (is (= "Zażółć\ngęślą" (str/replace (.getContent m) "\r\n" "\n")))
    (is (.isMimeType m "text/plain"))
    (is (= ["me@example.com" "Zoë Me"] ((juxt #(.getAddress %) #(.getPersonal %)) (first (.getFrom m)))))
    (is (= ["ann@example.org" "bob@example.net"] (to Message$RecipientType/TO)))
    (is (= ["cy@example.net"] (to Message$RecipientType/CC)))
    (is (some? (.getSentDate m)))
    (is (nil? (.getHeader m "In-Reply-To")))))

(deftest no-hostname-leak
  (is (str/ends-with? (.getMessageID (send/build from mail nil)) "@example.com>")))

(deftest threading
  (let [headers (fn [reply] (let [m (round-trip (send/build from mail reply))]
                              [(.getHeader m "In-Reply-To" nil)
                               (some-> (.getHeader m "References" nil) (str/split #"\s+"))]))]
    (is (= ["<3@x>" ["<1@x>" "<2@x>" "<3@x>"]] (headers {:message-id "<3@x>" :references "<1@x>\r\n <2@x>"})))
    (is (= ["<3@x>" ["<3@x>"]] (headers {:message-id "<3@x>"})))
    (testing "a stranger wrote these headers, so only message ids survive"
      (is (= ["<3@x>" ["<1@x>" "<3@x>"]]
             (headers {:message-id "<3@x>\r\nBcc: x@evil.test" :references "<1@x>\r\nBcc: <a b>"}))))
    (testing "nor anything a strict server would reject"
      (is (= [nil nil] (headers {:message-id "<x\u0000\u001b@z>"})))
      (is (= [nil nil] (headers {:message-id "<é@z>"})))
      (is (= [nil nil] (headers {:message-id (str "<" (apply str (repeat 3000 "a")) "@z>")})))
      (is (= (conj (mapv #(str "<" % "@x>") (range 80 100)) "<new@x>")
             (second (headers {:message-id "<new@x>" :references (str/join " " (map #(str "<" % "@x>") (range 100)))})))))
    (is (= [nil nil] (headers {:message-id nil :references "<1@x>"})))
    (is (= [nil nil] (headers {:message-id "junk"})))))

;; --- sending

(defn- free-port [] (with-open [s (ServerSocket. 0)] (.getLocalPort s)))

(defn- with-greenmail [f]
  (let [port (free-port) g (GreenMail. (ServerSetup. port "127.0.0.1" "smtp"))]
    (try (.start g)
         (.setUser g "me@example.com" "me@example.com" "secret")
         (f g {:host "127.0.0.1" :port port :tls false :username "me@example.com" :password "secret"})
         (finally (.stop g)))))

(defn- with-script
  "A tiny SMTP server for failures GreenMail cannot act out. end-of-body is the
  reply once the message has arrived, or nil to hang up instead. Calls
  (f settings seen), where seen holds every line the client sent."
  [{:keys [end-of-body rcpt] :or {rcpt "250 ok"}} f]
  (let [seen (atom [])
        server (ServerSocket. 0)
        serve (fn [socket]
                (with-open [socket socket]
                  (let [in (BufferedReader. (InputStreamReader. (.getInputStream socket)))
                        out (.getOutputStream socket)
                        say (fn [s] (.write out (.getBytes (str s "\r\n"))) (.flush out))]
                    (say "220 hi")
                    (loop [body? false]
                      (when-let [line (.readLine in)]
                        (swap! seen conj line)
                        (cond
                          (and body? (= "." line)) (when end-of-body (say end-of-body) (recur false))
                          body? (recur true)
                          (str/starts-with? line "EHLO") (do (say "250-hi") (say "250 AUTH PLAIN") (recur false))
                          (str/starts-with? line "AUTH") (do (say "235 ok") (recur false))
                          (str/starts-with? line "RCPT") (do (say rcpt) (recur false))
                          (= "DATA" line) (do (say "354 go") (recur true))
                          (= "QUIT" line) (say "221 bye")
                          :else (do (say "250 ok") (recur false))))))))
        worker (future (try (while true (serve (.accept server))) (catch java.io.IOException _)))]
    (try (f {:host "127.0.0.1" :port (.getLocalPort server) :tls false :username "u" :password "p"} seen)
         (finally (.close server) (deref worker 2000 nil)))))

(defn- message [] (send/build from {:to ["ann@example.org"] :cc ["cy@example.net"] :subject "Hi" :text "Hello"} nil))

(deftest delivers
  (with-greenmail
    (fn [g smtp]
      (is (nil? (send/deliver! smtp (message))))
      (let [ms (.getReceivedMessages g)]
        (is (= 2 (count ms)) "one copy for each recipient")
        (is (= ["Hi" "Hi"] (map #(.getSubject %) ms)))
        (is (= "Hello" (str/trim (.getContent (first ms))))))
      (is (nil? (send/check-login! smtp)))
      (is (= 2 (count (.getReceivedMessages g))) "checking the login sends nothing"))))

(deftest wrong-password
  (with-greenmail
    (fn [g smtp]
      (let [smtp (assoc smtp :password "wrong")]
        (is (re-find #"refused the login.*Nothing was sent" (str (problem #(send/deliver! smtp (message))))))
        (is (problem #(send/check-login! smtp)))
        (is (empty? (.getReceivedMessages g)))))))

(deftest unreachable
  (is (re-find #"Cannot reach.*Nothing was sent"
               (str (problem #(send/deliver! {:host "127.0.0.1" :port (free-port) :tls false :username "u" :password "p"} (message)))))))

(deftest refused
  (testing "after the whole message arrived"
    (with-script {:end-of-body "550 no thanks"}
      (fn [smtp _] (is (re-find #"refused this message.*Nothing was sent" (str (problem #(send/deliver! smtp (message)))))))))
  (testing "because of a recipient"
    (with-script {:rcpt "550 who?"}
      (fn [smtp seen]
        (is (re-find #"refused this message.*Nothing was sent" (str (problem #(send/deliver! smtp (message))))))
        (is (not-any? #{"DATA"} @seen))))))

(deftest lost-connection
  (with-script {:end-of-body nil}
    (fn [smtp seen]
      (is (re-find #"may have gone out.*no copy in the sent folder does not mean it failed.*Ask the user"
                   (str (problem #(send/deliver! smtp (message))))))
      (is (= 1 (count (filter #{"DATA"} @seen))) "never tried twice"))))

(deftest requires-tls
  (with-script {:end-of-body "250 ok"}
    (fn [smtp seen]
      (is (re-find #"Nothing was sent" (str (problem #(send/deliver! (dissoc smtp :tls) (message))))))
      (is (not-any? #(re-find #"AUTH|MAIL|DATA" %) @seen)))))

(deftest private-greeting
  (with-script {:end-of-body "250 ok"}
    (fn [smtp seen]
      (send/deliver! smtp (message))
      (is (= "EHLO localhost" (first @seen)) "this machine's name stays private"))))

(deftest cap
  (let [sent (atom []) day (* 24 60 60 1000)]
    (dotimes [i 20] (is (nil? (send/reserve! sent 20 i))))
    (is (re-find #"limit of 20" (str (problem #(send/reserve! sent 20 100)))))
    (is (problem #(send/reserve! sent 20 (dec day))))
    (is (nil? (send/reserve! sent 20 day)) "the first one is a day old")
    (is (problem #(send/reserve! sent 20 day))))
  (testing "calls at the same moment cannot slip past"
    (let [sent (atom [])]
      (is (= 20 (count (remove some? (map deref (doall (repeatedly 50 #(future (problem (fn [] (send/reserve! sent 20 0))))))))))))))
