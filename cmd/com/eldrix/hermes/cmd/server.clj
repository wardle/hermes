; Copyright (c) 2020-2024 Mark Wardle and Eldrix Ltd
;
; This program and the accompanying materials are made available under the
; terms of the Eclipse Public License 2.0 which is available at
; http://www.eclipse.org/legal/epl-2.0.
;
; SPDX-License-Identifier: EPL-2.0
(ns com.eldrix.hermes.cmd.server
  (:require [charred.api :as charred]
            [clojure.core.match :as match]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.logging.readable :as log]
            [com.eldrix.hermes.core :as hermes]
            [com.eldrix.hermes.impl.scg :as scg]
            [com.eldrix.hermes.snomed :as snomed]
            [io.pedestal.connector :as conn]
            [io.pedestal.http.content-negotiation :as conneg]
            [io.pedestal.http.cors :as cors]
            [io.pedestal.http.jetty :as jetty]
            [io.pedestal.http.route :as route]
            [io.pedestal.http.secure-headers :as sec-headers]
            [io.pedestal.interceptor :as intc]
            [io.pedestal.service.interceptors :as interceptors])
  (:import (charred JSONWriter)))

(set! *warn-on-reflection* true)

(def supported-types ["application/json" "application/edn"])
(def content-neg-intc (conneg/negotiate-content supported-types))

(defn response [status body & {:as headers}]
  {:status  status
   :body    body
   :headers headers})

(def ok (partial response 200))

(defn accepted-type
  [ctx]
  (get-in ctx [:request :accept :field] "application/json"))

(def ^JSONWriter json-writer
  "Return a JSON writer for an output stream."
  (charred/json-writer-fn {}))

(defn transform-content
  "Return `body` as a response body of `content-type`. EDN and JSON are
  returned as functions that write to an output stream, so the serialised
  form is never built in memory."
  [body content-type]
  (case content-type
    "text/html" body
    "text/plain" body
    "application/edn" (fn [os]
                        (let [w (io/writer os)]
                          (binding [*out* w] (pr body))
                          (.flush w)))
    "application/json" (fn [os]
                         (let [w (json-writer os)]
                           (.writeObject w body)
                           (.flush w)))))

(defn coerce-to
  [resp content-type]
  (-> resp
      (update :body transform-content content-type)
      (assoc-in [:headers "Content-Type"] content-type)))

(def coerce-body
  (intc/interceptor
    {:name ::coerce-body
     :leave
     (fn [ctx]
       (if (get-in ctx [:response :headers "Content-Type"])
         ctx
         (update ctx :response coerce-to (accepted-type ctx))))}))

(defn inject-svc
  "A simple interceptor to inject terminology service 'svc' into the context."
  [svc]
  (intc/interceptor
    {:name ::inject-svc
     :enter
     (fn [ctx] (assoc ctx ::svc svc))}))

(def log-request                                            ;; TODO: also update metrics similar to default log interception; see https://github.com/pedestal/pedestal/blob/0.7.0-beta-2/service/src/io/pedestal/http.clj#L87
  (intc/interceptor
    {:name ::log-request
     :enter
     (fn [{req :request :as ctx}]
       (log/trace :request (select-keys req [:request-method :uri :query-string :remote-addr]))
       ctx)}))

(def entity-render
  "Interceptor to render an entity '(:result ctx)' into the response."
  (intc/interceptor
    {:name ::entity-render
     :leave
     (fn [ctx]
       (if-let [item (:result ctx)]
         (assoc ctx :response (ok item))
         ctx))}))

(defn invalid-request
  "Return `ctx` with a 400 response that reports `message`."
  [ctx message]
  (assoc ctx :response {:status 400 :body {:error :invalid-value :message message}}))

(def service-error-handler
  "Report an exception thrown while handling a request. Pedestal wraps the
  exception in an ex-info whose data has these keys:
  - :exception-type - keywordized form of the exception's Java class name
  - :exception      - the exception itself
  - :interceptor    - the :name of the interceptor
  - :stage          - :enter or :leave
  Anything not matched here is left for Pedestal to report as a 500.
  See https://pedestal.io/pedestal/0.8/reference/error-handling.html"
  (intc/interceptor
    {:name ::error
     :error
     (fn [ctx err]
       (match/match [(ex-data err)]
         [{:exception-type :java.lang.NumberFormatException :exception ex}]
         (invalid-request ctx (str "invalid number: " (ex-message ex)))

         ;; an ex-info that names its kind of error
         [{:exception (ex :guard (comp :error ex-data))}]
         (assoc ctx :response {:status 400
                               :body   (assoc (select-keys (ex-data ex) [:error :s :line :column :text])
                                         :message (ex-message ex))})

         :else
         (assoc ctx :io.pedestal.interceptor.chain/error err)))}))

(defn parse-flag [s] (case s ("1" "true") true false))

(defn get-param
  "Return the value of parameter `k` in `params`. Throws if it has more than
  one value."
  [params k]
  (let [v (get params k)]
    (if (coll? v)
      (throw (ex-info (str "parameter given more than once: " (name k)) {:error :invalid-value}))
      v)))

(defn get-params
  "Return the values of parameter `k` in `params` as a collection."
  [params k]
  (let [v (get params k)]
    (cond (nil? v) [] (coll? v) v :else [v])))

(def get-concept
  (intc/interceptor
    {:name ::get-concept
     :enter
     (fn [{::keys [svc] :as ctx}]
       (let [concept-id (Long/parseLong (get-in ctx [:request :path-params :concept-id]))]
         (assoc ctx :result (hermes/concept svc concept-id))))}))

(def get-extended-concept
  (intc/interceptor
    {:name ::get-extended-concept
     :enter
     (fn [{::keys [svc] :as ctx}]
       (let [concept-id (Long/parseLong (get-in ctx [:request :path-params :concept-id]))
             concept (hermes/extended-concept svc concept-id)
             langs (get-in ctx [:request :headers "accept-language"])
             preferred (hermes/preferred-synonym svc concept-id langs true)]
         (assoc ctx :result (when concept (assoc concept :preferredDescription preferred)))))}))

(def get-historical
  (intc/interceptor
    {:name ::get-historical
     :enter
     (fn [{::keys [svc] :as ctx}]
       (let [concept-id (Long/parseLong (get-in ctx [:request :path-params :concept-id]))
             result (hermes/historical-associations svc concept-id)]
         (assoc ctx :result (or (seq result) (when (hermes/concept svc concept-id) result)))))}))

(def get-concept-reference-sets
  (intc/interceptor
    {:name ::get-concept-reference-sets
     :enter
     (fn [{::keys [svc] :as ctx}]
       (let [concept-id (Long/parseLong (get-in ctx [:request :path-params :concept-id]))]
         (assoc ctx :result (hermes/component-refset-items-extended svc concept-id))))}))

(def get-concept-descriptions
  (intc/interceptor
    {:name ::get-concept-descriptions
     :enter
     (fn [{::keys [svc] :as ctx}]
       (let [concept-id (Long/parseLong (get-in ctx [:request :path-params :concept-id]))
             result (hermes/descriptions svc concept-id)]
         (assoc ctx :result (or (seq result) (when (hermes/concept svc concept-id) result)))))}))

(def ^:private property-formats
  {"id"       :id
   "syn"      :syn
   "[id:syn]" :vec-id-syn
   "{id:syn}" :map-id-syn
   "id:syn"   :str-id-syn})

(def get-concept-properties
  (intc/interceptor
    {:name ::get-concept-properties
     :enter
     (fn [{::keys [svc] :as ctx}]
       (let [concept-id (Long/parseLong (get-in ctx [:request :path-params :concept-id]))
             params (get-in ctx [:request :params])
             expand? (parse-flag (get-param params :expand))
             fmt (property-formats (get-param params :format))
             key-fmt (or (property-formats (get-param params :key-format)) fmt)
             value-fmt (or (property-formats (get-param params :value-format)) fmt)
             pretty (or key-fmt value-fmt)
             language-range (get-in ctx [:request :headers "accept-language"])
             result (hermes/properties svc concept-id {:expand expand?})]
         (assoc ctx :result                                 ;; take care that if no result, is it because no props, or concept doesn't exist?
                    (if (seq result)                        ;; so if there's an empty result
                      (if pretty (hermes/pprint-properties svc result {:key-fmt key-fmt :value-fmt value-fmt :language-range language-range}) result)
                      (when (hermes/concept svc concept-id) result)))))})) ;; return 404 if concept doesn't exist

(def get-concept-preferred-description
  (intc/interceptor
    {:name ::get-concept-preferred-description
     :enter
     (fn [{::keys [svc] :as ctx}]
       (let [concept-id (Long/parseLong (get-in ctx [:request :path-params :concept-id]))
             langs (get-in ctx [:request :headers "accept-language"])
             ds (hermes/preferred-synonym svc concept-id langs true)]
         (assoc ctx :result ds)))}))

(def get-map-to
  (intc/interceptor
    {:name ::get-map-to
     :enter
     (fn [{::keys [svc] :as ctx}]
       (let [concept-id (Long/parseLong (get-in ctx [:request :path-params :concept-id]))
             refset-id (Long/parseLong (get-in ctx [:request :path-params :refset-id]))]
         (if-let [rfs (seq (hermes/component-refset-items svc concept-id refset-id))]
           (assoc ctx :result rfs)                          ;; return the results as concept found in refset
           ;; if concept not found, map into the refset and get the refset items for all mapped results
           (let [mapped-concept-ids (hermes/map-concept-into svc concept-id refset-id)]
             (assoc ctx :result (mapcat #(hermes/component-refset-items svc % refset-id) mapped-concept-ids))))))}))

(def get-map-from
  (intc/interceptor
    {:name ::get-map-from
     :enter
     (fn [{::keys [svc] :as ctx}]
       (let [refset-id (Long/parseLong (get-in ctx [:request :path-params :refset-id]))
             code (get-in ctx [:request :path-params :code])]
         (assoc ctx :result (seq (hermes/reverse-map svc refset-id code)))))}))

(def get-crossmap
  (intc/interceptor
    {:name ::get-crossmap
     :enter
     (fn [{::keys [svc] :as ctx}]
       (let [refset-id (Long/parseLong (get-in ctx [:request :path-params :refset-id]))
             code (get-param (get-in ctx [:request :params]) :code)]
         (if (str/blank? code)
           (invalid-request ctx "missing parameter: code")
           (assoc ctx :result (hermes/reverse-map svc refset-id code)))))}))

(def subsumed-by?
  (intc/interceptor
    {:name ::subsumed-by
     :enter
     (fn [{::keys [svc] :as ctx}]
       (let [concept-id (Long/parseLong (get-in ctx [:request :path-params :concept-id]))
             subsumer-id (Long/parseLong (get-in ctx [:request :path-params :subsumer-id]))]
         (assoc ctx :result {:subsumedBy (hermes/subsumed-by? svc concept-id subsumer-id)})))}))

(defn parse-search-params
  [params]
  (let [s (get-param params :s)
        maxHits (get-param params :maxHits)
        isA (get-params params :isA)
        refset (get-params params :refset)
        constraint (get-param params :constraint)
        ecl (get-param params :ecl)
        fuzzy (get-param params :fuzzy)
        fallbackFuzzy (get-param params :fallbackFuzzy)
        inactiveConcepts (get-param params :inactiveConcepts)
        inactiveDescriptions (get-param params :inactiveDescriptions)
        removeDuplicates (get-param params :removeDuplicates)
        fsn (get-param params :fsn)]
    (when (and constraint ecl)
      (throw (ex-info "'constraint' and 'ecl' are the same parameter: give only one" {:error :invalid-value})))
    (cond-> {}
      s (assoc :s s)
      constraint (assoc :constraint constraint)
      ecl (assoc :constraint ecl)
      maxHits (assoc :max-hits (Long/parseLong maxHits))
      (seq isA) (assoc :properties {snomed/IsA (mapv #(Long/parseLong %) isA)})
      (seq refset) (assoc :concept-refsets (mapv #(Long/parseLong %) refset))
      fuzzy (assoc :fuzzy (if (parse-flag fuzzy) 2 0))
      fallbackFuzzy (assoc :fallback-fuzzy (if (parse-flag fallbackFuzzy) 2 0))
      inactiveConcepts (assoc :inactive-concepts? (parse-flag inactiveConcepts))
      inactiveDescriptions (assoc :inactive-descriptions? (parse-flag inactiveDescriptions))
      removeDuplicates (assoc :remove-duplicates? (parse-flag removeDuplicates))
      fsn (assoc :show-fsn? (parse-flag fsn)))))

(def get-search
  (intc/interceptor
    {:name ::get-search
     :enter
     (fn [{::keys [svc] :as ctx}]
       (let [params (parse-search-params (get-in ctx [:request :params]))
             max-hits (or (:max-hits params) 500)
             langs (get-in ctx [:request :headers "accept-language"])
             params' (if langs (assoc params :accept-language langs) params)]
         (if (< 0 max-hits 10000)
           (assoc ctx :result (or (hermes/search svc (assoc params' :max-hits max-hits)) []))
           (invalid-request ctx "invalid parameter: maxHits"))))}))

(def get-expand
  (intc/interceptor
    {:name ::get-expand
     :enter
     (fn [{::keys [svc] :as ctx}]
       (let [params (get-in ctx [:request :params])
             ecl (get-param params :ecl)
             preferred? (parse-flag (get-param params :preferred))
             dialect-ids (mapv Long/parseLong (get-params params :dialectId))
             include-historic? (or (parse-flag (get-param params :includeHistoric))
                                   (parse-flag (get-param params :include-historic)))] ; avoid breaking change - support legacy parameter
         (cond
           (str/blank? ecl)
           (invalid-request ctx "missing parameter: ecl")
           (and include-historic? preferred?)               ;; while possible to implement, this combination would not make sense
           (invalid-request ctx "invalid parameters: nonsensical use of both 'includeHistoric' and 'preferred'")
           include-historic?
           (assoc ctx :result (hermes/expand-ecl-historic svc ecl))
           preferred?
           (let [refset-ids (or (seq dialect-ids) (hermes/match-locale svc (get-in ctx [:request :headers "accept-language"]) true))]
             (assoc ctx :result (hermes/expand-ecl* svc ecl refset-ids)))
           :else
           (assoc ctx :result (hermes/expand-ecl svc ecl)))))}))

(def get-intersect
  (intc/interceptor
    {:name ::get-intersect
     :enter
     (fn [{::keys [svc] :as ctx}]
       (let [params (get-in ctx [:request :params])
             ecl (get-param params :ecl)
             concept-ids (map Long/parseLong (get-params params :conceptId))
             include-historic? (parse-flag (get-param params :includeHistoric))]
         (cond
           (str/blank? ecl)
           (invalid-request ctx "missing parameter: ecl")
           (empty? concept-ids)
           (invalid-request ctx "missing parameter: conceptId")
           :else
           (let [concept-ids' (if include-historic? (hermes/with-historical svc concept-ids) concept-ids)]
             (assoc ctx :result (hermes/intersect-ecl svc concept-ids' ecl))))))}))

(def get-mrcm-domains
  (intc/interceptor
    {:name ::get-mrcm-domains
     :enter
     (fn [{svc ::svc :as ctx}]
       (assoc ctx :result (hermes/mrcm-domains svc)))}))

(def get-status
  (intc/interceptor
    {:name ::get-status
     :enter
     (fn [{::keys [svc] :as ctx}]
       (assoc ctx :result (hermes/status* svc {:modules? true})))}))

(def expression-subsumes
  "Expression-level subsumption testing, aligned with FHIR CodeSystem/$subsumes.
  Parameters: a, b (SCG expressions), mode ('owl' or 'structural', default structural).
  Returns 422 if mode=owl and reasoning is unavailable."
  (intc/interceptor
    {:name ::expression-subsumes
     :enter
     (fn [{::keys [svc] :as ctx}]
       (let [params (get-in ctx [:request :params])
             a (get-param params :a)
             b (get-param params :b)
             mode (get-param params :mode)]
         (cond
           (str/blank? a)
           (invalid-request ctx "missing parameter: a")
           (str/blank? b)
           (invalid-request ctx "missing parameter: b")
           (and (= "owl" mode) (not= :active (hermes/reasoning-status svc)))
           (assoc ctx :response {:status 422 :body {:error :not-supported :message "OWL reasoning unavailable"}})
           (= "owl" mode)
           (assoc ctx :result {:outcome (name (hermes/subsumes svc a b :mode :owl))})
           (or (str/blank? mode) (= "structural" mode))
           (assoc ctx :result {:outcome (name (hermes/subsumes svc a b :mode :structural))})
           :else
           (invalid-request ctx (str "unsupported mode: " mode)))))}))

(def classify-expression
  "OWL classification of a post-coordinated expression.
  Parameters: expression (SCG string)."
  (intc/interceptor
    {:name ::classify-expression
     :enter
     (fn [{::keys [svc] :as ctx}]
       (let [expression (get-param (get-in ctx [:request :params]) :expression)]
         (if (str/blank? expression)
           (invalid-request ctx "missing parameter: expression")
           (assoc ctx :result (hermes/classify-expression svc expression)))))}))

(def get-necessary-normal-form
  "Compute the Necessary Normal Form (NNF) of a post-coordinated expression.
  Parameters: expression (SCG string).
  The result has the normal form as an SCG string, without terms."
  (intc/interceptor
    {:name ::get-necessary-normal-form
     :enter
     (fn [{::keys [svc] :as ctx}]
       (let [expression (get-param (get-in ctx [:request :params]) :expression)]
         (if (str/blank? expression)
           (invalid-request ctx "missing parameter: expression")
           (assoc ctx :result {:expression (-> (hermes/necessary-normal-form svc expression)
                                               scg/cf->ctu
                                               scg/canonicalize
                                               scg/ctu->str)}))))}))

(def ^:private base-routes
  #{["/v1/snomed/concepts/:concept-id" :get get-concept :constraints {:concept-id #"[0-9]+"}]
    ["/v1/snomed/concepts/:concept-id/descriptions" :get get-concept-descriptions :constraints {:concept-id #"[0-9]+"}]
    ["/v1/snomed/concepts/:concept-id/properties" :get get-concept-properties :constraints {:concept-id #"[0-9]+"}]
    ["/v1/snomed/concepts/:concept-id/preferred" :get get-concept-preferred-description :constraints {:concept-id #"[0-9]+"}]
    ["/v1/snomed/concepts/:concept-id/extended" :get get-extended-concept :constraints {:concept-id #"[0-9]+"}]
    ["/v1/snomed/concepts/:concept-id/historical" :get get-historical :constraints {:concept-id #"[0-9]+"}]
    ["/v1/snomed/concepts/:concept-id/refsets" :get get-concept-reference-sets :constraints {:concept-id #"[0-9]+"}]
    ["/v1/snomed/concepts/:concept-id/map/:refset-id" :get get-map-to :constraints {:concept-id #"[0-9]+" :refset-id #"[0-9]+"}]
    ["/v1/snomed/concepts/:concept-id/subsumed-by/:subsumer-id" :get subsumed-by? :constraints {:concept-id #"[0-9]+" :subsumer-id #"[0-9]+"}]
    ["/v1/snomed/crossmap/:refset-id" :get get-crossmap :constraints {:refset-id #"[0-9]+"}]
    ["/v1/snomed/crossmap/:refset-id/:code" :get get-map-from :constraints {:refset-id #"[0-9]+"}]
    ["/v1/snomed/search" :get get-search]
    ["/v1/snomed/expand" :get get-expand]
    ["/v1/snomed/intersect" :get get-intersect]
    ["/v1/snomed/mrcm-domains" :get get-mrcm-domains]
    ["/v1/snomed/status" :get get-status]
    ["/v1/snomed/subsumes" :get expression-subsumes]})

(def ^:private owl-routes
  #{["/v1/snomed/classify" :get classify-expression]
    ["/v1/snomed/necessary-normal-form" :get get-necessary-normal-form]})

(defn routes
  "Return the set of routes, conditionally including OWL reasoning endpoints."
  [svc]
  (cond-> base-routes
    (= :active (hermes/reasoning-status svc))
    (into owl-routes)))


(defn create-connector
  "Create a HTTP SNOMED server.
  Parameters:
  - svc             : Hermes service
  - port            : (optional) port to use, default 8080
  - bind-address    : (optional) bind address
  - allowed-origins : (optional) a sequence of strings of hostnames or function
  - join?           : whether to join server thread or return"
  [svc {:keys [port bind-address allowed-origins join?]
        :or   {port 8080, join? true, bind-address "localhost"}}]
  (-> (conn/default-connector-map bind-address port)
      (conn/optionally-with-dev-mode-interceptors)
      (conn/with-interceptors
        [log-request
         (cors/allow-origin allowed-origins)
         interceptors/not-found
         (inject-svc svc)
         route/query-params
         (sec-headers/secure-headers {})
         coerce-body
         service-error-handler
         content-neg-intc
         entity-render])
      (conn/with-routes (routes svc))
      (jetty/create-connector {:join? join? :container-options {:h2c? false}})))

(defn start! [svc config]
  (conn/start! (create-connector svc config)))

(defn stop! [conn]
  (conn/stop! conn))

;; For interactive development
(defonce server (atom nil))

(defn start-dev [svc port]
  (reset! server (start! svc {:port port :join? false})))

(defn stop-dev []
  (stop! @server))

(comment
  (def svc (hermes/open "snomed.db"))
  (start-dev svc 8080)
  (stop-dev))
