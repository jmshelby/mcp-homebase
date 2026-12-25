(ns homebase.connectors.mail.send-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [homebase.connector :refer [user-error?]]
            [homebase.connectors.mail.send :as send])
  (:import (jakarta.mail Message$RecipientType Session)
           (jakarta.mail.internet InternetAddress MimeMessage)
           (java.io ByteArrayInputStream ByteArrayOutputStream)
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
    (is (= [nil nil] (headers {:message-id nil :references "<1@x>"})))
    (is (= [nil nil] (headers {:message-id "junk"})))))
