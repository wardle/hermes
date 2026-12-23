(ns com.eldrix.hermes.server-test
  (:require [charred.api :as charred]
            [clojure.spec.test.alpha :as stest]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [com.eldrix.hermes.cmd.server :as server]
            [com.eldrix.hermes.core :as hermes]
            [io.pedestal.connector.test :refer [response-for]]
            [io.pedestal.http.route :as route])
  (:import (java.net ServerSocket URI URLEncoder)
           (java.net.http HttpClient HttpClient$Version HttpRequest HttpResponse$BodyHandlers)))

(stest/instrument)

(def ^:dynamic *svc* nil)
(def ^:dynamic *connector* nil)
(def ^:dynamic *url-for* nil)

(defn live-test-fixture [f]
  (let [svc (hermes/open "snomed.db")]
    (binding [*svc* svc
              *connector* (server/create-connector svc {})
              *url-for* (route/url-for-routes (route/expand-routes (server/routes svc)))]
      (f)
      (hermes/close *svc*))))

(use-fixtures :once live-test-fixture)

(deftest ^:live get-concept
  (is (= 200 (:status (response-for *connector* :get (*url-for* ::server/get-concept :path-params {:concept-id "24700007"})))))
  (is (= 200 (:status (response-for *connector*
                                    :get (*url-for* ::server/get-concept :path-params {:concept-id "80146002"})
                                    :headers {"accept" "application/edn"}))))
  (is (= 404 (:status (response-for *connector* :get (*url-for* ::server/get-concept :path-params {:concept-id "123"})))))
  (is (= 404 (:status (response-for *connector* :get (*url-for* ::server/get-concept :path-params {:concept-id "abc"})))))
  (let [resp (response-for *connector* :get (*url-for* ::server/get-concept :path-params {:concept-id "99999999999999999999"}))
        body (charred/read-json (:body resp))]
    (is (= 400 (:status resp)))
    (is (= "invalid-value" (get body "error")))
    (is (contains? body "message"))))

(deftest ^:live get-concept-descriptions
  (is (= 200 (:status (response-for *connector* :get (*url-for* ::server/get-concept-descriptions :path-params {:concept-id "24700007"})))))
  (is (= 404 (:status (response-for *connector* :get (*url-for* ::server/get-concept-descriptions :path-params {:concept-id "123"}))))))

(deftest ^:live get-preferred
  (let [en-GB (response-for *connector*
                            :get (*url-for* ::server/get-concept-preferred-description :path-params {:concept-id "80146002"})
                            :headers {"accept-language" "en-GB"})
        en-US (response-for *connector*
                            :get (*url-for* ::server/get-concept-preferred-description :path-params {:concept-id "80146002"})
                            :headers {"accept-language" "en-US"})]
    (is (= 200 (:status en-GB)))
    (is (= 200 (:status en-US)))
    (is (= "Appendicectomy" (get (charred/read-json (:body en-GB)) "term")))
    (is (= "Appendectomy" (get (charred/read-json (:body en-US)) "term")))))

(deftest ^:live get-extended-concept
  (is (= 200 (:status (response-for *connector* :get (*url-for* ::server/get-extended-concept :path-params {:concept-id "24700007"})))))
  (is (= 404 (:status (response-for *connector* :get (*url-for* ::server/get-extended-concept :path-params {:concept-id "123"}))))))

(deftest ^:live get-properties
  (is (= 200 (:status (response-for *connector* :get (*url-for* ::server/get-concept-properties :path-params {:concept-id "24700007"})))))
  (is (= 404 (:status (response-for *connector* :get (*url-for* ::server/get-concept-properties :path-params {:concept-id "123"})))))
  (testing "terms are in the language requested"
    (is (= ["Appendectomy"]
           (get-in (charred/read-json (:body (response-for *connector* :get "/v1/snomed/concepts/1299000/properties?format=syn"
                                                           :headers {"accept-language" "en-US"})))
                   ["0" "Is a"])))))

(deftest ^:live get-map-from
  (testing "a URL-encoded code is decoded"
    (with-redefs [hermes/reverse-map (fn [_ _ code] [{:mapTarget code}])]
      (let [resp (response-for *connector* :get "/v1/snomed/crossmap/999002271000000101/%23NC")]
        (is (= [{"mapTarget" "#NC"}] (charred/read-json (:body resp))))))))

(deftest ^:live get-crossmap
  (let [url "/v1/snomed/crossmap/999002271000000101"]
    (testing "a code that contains a slash"
      (with-redefs [hermes/reverse-map (fn [_ _ code] [{:mapTarget code}])]
        (doseq [code ["8033/3" "8033%2F3"]]
          (let [resp (response-for *connector* :get (str url "?code=" code))]
            (is (= 200 (:status resp)) code)
            (is (= [{"mapTarget" "8033/3"}] (charred/read-json (:body resp))) code)))))
    (testing "a code without a mapping returns an empty array"
      (let [resp (response-for *connector* :get (str url "?code=nonsense"))]
        (is (= 200 (:status resp)))
        (is (= [] (charred/read-json (:body resp))))))
    (testing "missing, blank or repeated code parameter"
      (doseq [query ["" "?code=" "?code=G35X&code=E109"]]
        (is (= 400 (:status (response-for *connector* :get (str url query)))) query)))))

(deftest ^:live necessary-normal-form
  (with-redefs [hermes/necessary-normal-form
                (constantly {:cf/definition-status :subtype-of
                             :cf/focus-concepts    #{27010001 8613002}
                             :cf/groups            #{#{[405813007 [:concept 66754008]]
                                                       [260686004 [:concept 129304002]]}}})]
    (is (= {:expression "<<< 8613002+27010001:{260686004=129304002,405813007=66754008}"}
           (:result ((:enter server/get-necessary-normal-form)
                     {::server/svc *svc* :request {:params {:expression "80146002"}}}))))))

(deftest ^:live expression-subsumes
  (let [subsumes-url (*url-for* ::server/expression-subsumes)]
    (testing "valid subsumption — parent subsumes child"
      (let [resp (response-for *connector* :get (str subsumes-url "?a=6118003&b=24700007"))]
        (is (= 200 (:status resp)))
        (is (= "subsumes" (get (charred/read-json (:body resp)) "outcome")))))
    (testing "valid subsumption — concept subsumes itself"
      (let [resp (response-for *connector* :get (str subsumes-url "?a=24700007&b=24700007"))]
        (is (= 200 (:status resp)))
        (is (= "equivalent" (get (charred/read-json (:body resp)) "outcome")))))
    (testing "missing parameter a"
      (let [resp (response-for *connector* :get (str subsumes-url "?b=24700007"))
            body (charred/read-json (:body resp))]
        (is (= 400 (:status resp)))
        (is (= "invalid-value" (get body "error")))
        (is (contains? body "message"))))
    (testing "missing parameter b"
      (is (= 400 (:status (response-for *connector* :get (str subsumes-url "?a=24700007"))))))
    (testing "mode"
      (is (= 200 (:status (response-for *connector* :get (str subsumes-url "?a=24700007&b=24700007&mode=structural")))))
      (is (= 400 (:status (response-for *connector* :get (str subsumes-url "?a=24700007&b=24700007&mode=nonsense"))))))
    (testing "non-existent concept returns 400"
      (let [resp (response-for *connector* :get (str subsumes-url "?a=24700007&b=100000102"))
            body (charred/read-json (:body resp))]
        (is (= 400 (:status resp)))
        (is (= "invalid-expression" (get body "error")))
        (is (contains? body "message"))))
    (testing "syntax error returns 400"
      (let [resp (response-for *connector* :get (str subsumes-url "?a=24700007%20%3A&b=24700007"))
            body (charred/read-json (:body resp))]
        (is (= 400 (:status resp)))
        (is (= #{"error" "message" "line" "column" "text"} (set (keys body))))
        (is (= "syntax-error" (get body "error")))))
    (testing "invalid concept ID (bad check digit) returns 400"
      (is (= 400 (:status (response-for *connector* :get (str subsumes-url "?a=24700007&b=24700001"))))))))

(deftest ^:live get-search-constraint
  (let [url (str (*url-for* ::server/get-search) "?s=append&maxHits=2")]
    (testing "constraint and ecl are synonyms"
      (is (= (:body (response-for *connector* :get (str url "&constraint=%3C71388002")))
             (:body (response-for *connector* :get (str url "&ecl=%3C71388002"))))))
    (testing "both constraint and ecl"
      (is (= 400 (:status (response-for *connector* :get (str url "&constraint=%3C71388002&ecl=%3C71388002"))))))))

(deftest ^:live get-expand-dialect
  (let [url (str (*url-for* ::server/get-expand) "?ecl=80146002&preferred=true")
        terms (fn [query] (map #(get % "term") (charred/read-json (:body (response-for *connector* :get (str url query))))))]
    (testing "one dialect"
      (is (= ["Appendicectomy"] (terms "&dialectId=900000000000508004")))
      (is (= ["Appendectomy"] (terms "&dialectId=900000000000509007"))))
    (testing "several dialects, in order of preference"
      (is (= ["Appendicectomy"] (terms "&dialectId=900000000000508004&dialectId=900000000000509007")))
      (is (= ["Appendectomy"] (terms "&dialectId=900000000000509007&dialectId=900000000000508004"))))
    (testing "invalid dialect"
      (is (= 400 (:status (response-for *connector* :get (str url "&dialectId=abc"))))))))

(deftest ^:live get-intersect
  (let [intersect-url (*url-for* ::server/get-intersect)]
    (testing "concept in ECL result set"
      (let [resp (response-for *connector* :get (str intersect-url "?ecl=<<24700007&conceptId=24700007"))]
        (is (= 200 (:status resp)))
        (is (contains? (set (charred/read-json (:body resp))) 24700007))))
    (testing "concept not in ECL result set"
      (let [resp (response-for *connector* :get (str intersect-url "?ecl=<24700007&conceptId=24700007"))]
        (is (= 200 (:status resp)))
        (is (empty? (charred/read-json (:body resp))))))
    (testing "multiple concept IDs"
      (let [resp (response-for *connector* :get (str intersect-url "?ecl=<<24700007&conceptId=24700007&conceptId=6118003"))]
        (is (= 200 (:status resp)))
        (is (contains? (set (charred/read-json (:body resp))) 24700007))))
    (testing "missing ecl parameter"
      (is (= 400 (:status (response-for *connector* :get (str intersect-url "?conceptId=24700007"))))))
    (testing "repeated ecl parameter"
      (let [resp (response-for *connector* :get (str intersect-url "?ecl=<<24700007&ecl=<<24700007&conceptId=24700007"))]
        (is (= 400 (:status resp)))
        (is (= "invalid-value" (get (charred/read-json (:body resp)) "error")))))
    (testing "missing conceptId parameter"
      (is (= 400 (:status (response-for *connector* :get (str intersect-url "?ecl=<<24700007"))))))
    (testing "invalid conceptId returns 400"
      (is (= 400 (:status (response-for *connector* :get (str intersect-url "?ecl=<<24700007&conceptId=abc"))))))
    (testing "invalid ECL returns 400 with the kind of error"
      (doseq [[ecl kind] [["<<" "syntax-error"]
                          ["<< 24700001" "invalid-code"]
                          ["LOINC#54486-6" "not-supported"]
                          ["< 404684003 : 100000102 = *" "invalid-value"]]]
        (let [resp (response-for *connector* :get (str intersect-url "?conceptId=24700007&ecl=" (URLEncoder/encode ecl "UTF-8")))
              body (charred/read-json (:body resp))]
          (is (= 400 (:status resp)) ecl)
          (is (= kind (get body "error")) ecl)
          (is (contains? body "message") ecl)
          (is (empty? (remove #{"error" "message" "s" "line" "column" "text"} (keys body))) ecl))))))

(deftest ^:live cleartext-http2-disabled
  (let [port (with-open [socket (ServerSocket. 0)] (.getLocalPort socket))
        connector (server/start! *svc* {:port port :join? false})]
    (try
      (let [client (-> (HttpClient/newBuilder) (.version HttpClient$Version/HTTP_2) (.build))
            request (.build (HttpRequest/newBuilder (URI. (str "http://localhost:" port "/v1/snomed/status"))))
            response (.send client request (HttpResponse$BodyHandlers/discarding))]
        (is (= HttpClient$Version/HTTP_1_1 (.version response))))
      (finally
        (server/stop! connector)))))

(comment
  (def *svc* (hermes/open "snomed.db"))
  (def *connector* (server/create-connector *svc* {}))
  (response-for *connector* :get (*url-for* ::server/get-concept :path-params {:concept-id "24700007"}))
  (:status (response-for *connector* :get (*url-for* ::server/get-concept :path-params {:concept-id 24700007}))))
