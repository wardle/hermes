(ns com.eldrix.hermes.owl-test
  (:require [clojure.spec.alpha :as s]
            [clojure.spec.gen.alpha :as gen]
            [clojure.spec.test.alpha :as stest]
            [clojure.test :refer [deftest is testing]]
            [com.eldrix.hermes.impl.owl :as owl])
  (:import (org.semanticweb.owlapi.apibinding OWLManager)
           (org.semanticweb.owlapi.model OWLEquivalentClassesAxiom OWLSubClassOfAxiom)
           (org.semanticweb.owlapi.util DefaultPrefixManager)))

(stest/instrument)

(def ^:private test-cases
  [{:description "Simple IS-A (primitive, single focus concept)"
    :concept-id  118956008
    :cf          {:cf/definition-status :subtype-of
                  :cf/focus-concepts    #{123037004}}
    :expected    "SubClassOf(:118956008 :123037004)"}

   {:description "Equivalent with two grouped relationships"
    :concept-id  10002003
    :cf          {:cf/definition-status :equivalent-to
                  :cf/focus-concepts    #{116175006}
                  :cf/groups            #{#{[260686004 [:concept 129304002]]
                                            [405813007 [:concept 414003]]}}}
    :expected    "EquivalentClasses(:10002003 ObjectIntersectionOf(:116175006 ObjectSomeValuesFrom(:609096000 ObjectIntersectionOf(ObjectSomeValuesFrom(:260686004 :129304002) ObjectSomeValuesFrom(:405813007 :414003)))))"}

   {:description "Primitive with single-attribute group"
    :concept-id  8801005
    :cf          {:cf/definition-status :subtype-of
                  :cf/focus-concepts    #{73211009}
                  :cf/groups            #{#{[100105001 [:concept 100101001]]}}}
    :expected    "SubClassOf(:8801005 ObjectIntersectionOf(:73211009 ObjectSomeValuesFrom(:609096000 ObjectSomeValuesFrom(:100105001 :100101001))))"}

   {:description "Equivalent with multiple focus concepts and ungrouped attribute"
    :concept-id  9846003
    :cf          {:cf/definition-status :equivalent-to
                  :cf/focus-concepts    #{39132006 64033007}
                  :cf/ungrouped         #{[272741003 [:concept 24028007]]}}
    :expected    "EquivalentClasses(:9846003 ObjectIntersectionOf(:39132006 :64033007 ObjectSomeValuesFrom(:272741003 :24028007)))"}

   {:description "Simple IS-A with no attributes"
    :concept-id  404684003
    :cf          {:cf/definition-status :subtype-of
                  :cf/focus-concepts    #{138875005}}
    :expected    "SubClassOf(:404684003 :138875005)"}

   {:description "Equivalent with concrete numeric value (DataHasValue)"
    :concept-id  322236009
    :cf          {:cf/definition-status :equivalent-to
                  :cf/focus-concepts    #{763158003}
                  :cf/ungrouped         #{[411116001 [:concept 421026006]]
                                          [763032000 [:concept 732936001]]
                                          [3264479001 [:numeric 1]]}}
    :expected    ["DataHasValue(:3264479001" ":322236009"]}

   {:description "Equivalent with multiple groups"
    :concept-id  71388002
    :cf          {:cf/definition-status :equivalent-to
                  :cf/focus-concepts    #{128927009}
                  :cf/groups            #{#{[260686004 [:concept 129304002]]
                                            [405813007 [:concept 15497006]]}
                                         #{[260686004 [:concept 129304002]]
                                            [405813007 [:concept 31435000]]}}}
    :expected    [":71388002" ":128927009" ":15497006" ":31435000"]}

   {:description "Single focus concept, no attributes"
    :concept-id  999999
    :cf          {:cf/definition-status :subtype-of
                  :cf/focus-concepts    #{404684003}}
    :expected    "SubClassOf(:999999 :404684003)"}

   {:description "Multiple focus concepts, no groups or ungrouped"
    :concept-id  999999
    :cf          {:cf/definition-status :equivalent-to
                  :cf/focus-concepts    #{404684003 138875005}}
    :expected    ["EquivalentClasses(" ":404684003" ":138875005"]}])

(deftest run-test-cases
  (let [manager (OWLManager/createOWLOntologyManager)
        factory (.getOWLDataFactory manager)
        pm      (doto (DefaultPrefixManager.) (.setDefaultPrefix "http://snomed.info/id/"))
        parse   (owl/create-axiom-deserializer)]
    (doseq [{:keys [description concept-id cf expected]} test-cases]
      (testing description
        (let [axiom   (owl/cf->axiom factory pm concept-id cf)
              owl-str (owl/axiom->owl-string axiom)]
          (if (= :subtype-of (:cf/definition-status cf))
            (is (instance? OWLSubClassOfAxiom axiom))
            (is (instance? OWLEquivalentClassesAxiom axiom)))
          (cond
            (string? expected)
            (is (= (parse expected) axiom)
                (str "Expected: " expected "\nGot: " owl-str))
            (vector? expected)
            (doseq [fragment expected]
              (is (.contains owl-str fragment)
                  (str "Expected " fragment " in: " owl-str)))))))))

(deftest generative-properties
  (let [manager (OWLManager/createOWLOntologyManager)
        factory (.getOWLDataFactory manager)
        pm      (doto (DefaultPrefixManager.) (.setDefaultPrefix "http://snomed.info/id/"))
        parse   (owl/create-axiom-deserializer)]
    (doseq [[cf-expr concept-id] (map vector
                                      (gen/sample (s/gen :cf/expression) 100)
                                      (gen/sample (s/gen :info.snomed.Concept/id) 100))]
      (let [axiom (owl/cf->axiom factory pm concept-id cf-expr)
            owl-s (owl/axiom->owl-string axiom)]
        (if (= :subtype-of (:cf/definition-status cf-expr))
          (is (instance? OWLSubClassOfAxiom axiom))
          (is (instance? OWLEquivalentClassesAxiom axiom)))
        (is (or (.startsWith owl-s "SubClassOf(")
                (.startsWith owl-s "EquivalentClasses(")))
        (is (.contains owl-s (str ":" concept-id)))
        (is (zero? (reduce (fn [depth c]
                             (case c \( (inc depth) \) (dec depth) depth))
                           0 owl-s)))
        (is (= axiom (parse owl-s))
            (str "Round-trip failed for: " owl-s))))))

;;;; ── Error cases ──

(deftest deserialize-axiom-errors
  (let [parse (owl/create-axiom-deserializer)]
    (testing "garbage input throws"
      (is (thrown? Exception (parse "this is not OWL"))))
    (testing "empty string throws"
      (is (thrown? Exception (parse ""))))
    (testing "annotation axiom is parsed correctly"
      (is (some? (parse "SubAnnotationPropertyOf(:1295449009 :1295447006)"))))))

;;;; ── ECL generation ──

;; The reasoner compares the text of numeric literals, and a release has neither
;; trailing zeros nor exponents.
(deftest numeric-literals
  (let [factory (OWLManager/getOWLDataFactory)
        pm      (doto (DefaultPrefixManager.) (.setDefaultPrefix "http://snomed.info/id/"))]
    (doseq [[n expected] [[2 "\"2\"^^xsd:integer"]
                          [2.0 "\"2\"^^xsd:integer"]
                          [0.5 "\"0.5\"^^xsd:decimal"]
                          [0.50M "\"0.5\"^^xsd:decimal"]
                          [0.0001 "\"0.0001\"^^xsd:decimal"]]]
      (is (= (str "EquivalentClasses(:8801005 ObjectIntersectionOf(:73211009 DataHasValue(:3264479001 " expected ")))")
             (owl/axiom->owl-string
               (owl/cf->axiom factory pm 8801005
                              {:cf/definition-status :equivalent-to
                               :cf/focus-concepts    #{73211009}
                               :cf/ungrouped         #{[3264479001 [:numeric n]]}})))))))

(deftest cf->ecl*-simple-concept
  (testing "single focus concept, no attributes"
    (is (= "<< 404684003"
           (owl/cf->ecl* {:cf/definition-status :subtype-of
                           :cf/focus-concepts    #{404684003}}))))
  (testing "multiple focus concepts"
    (is (= "(<< 138875005 AND << 404684003)"
           (owl/cf->ecl* {:cf/definition-status :equivalent-to
                           :cf/focus-concepts    #{404684003 138875005}})))))

(deftest cf->ecl*-with-refinements
  (testing "ungrouped attribute"
    (is (= "<< 80146002 : << 272741003 = << 7771000"
           (owl/cf->ecl* {:cf/definition-status :equivalent-to
                           :cf/focus-concepts    #{80146002}
                           :cf/ungrouped         #{[272741003 [:concept 7771000]]}}))))
  (testing "grouped attributes"
    (let [ecl (owl/cf->ecl* {:cf/definition-status :equivalent-to
                              :cf/focus-concepts    #{128927009}
                              :cf/groups            #{#{[260686004 [:concept 129304002]]
                                                        [405813007 [:concept 15497006]]}}})]
      (is (.startsWith ecl "<< 128927009 : { "))
      (is (.contains ecl "<< 260686004 = << 129304002"))
      (is (.contains ecl "<< 405813007 = << 15497006"))))
  (testing "concrete numeric value"
    (is (= "<< 763158003 : << 3264479001 = #1"
           (owl/cf->ecl* {:cf/definition-status :equivalent-to
                           :cf/focus-concepts    #{763158003}
                           :cf/ungrouped         #{[3264479001 [:numeric 1]]}}))))
  (testing "small concrete numeric value"
    (is (= "<< 763158003 : << 3264479001 = #0.0001"
           (owl/cf->ecl* {:cf/definition-status :equivalent-to
                          :cf/focus-concepts    #{763158003}
                          :cf/ungrouped         #{[3264479001 [:numeric 0.0001]]}})))))

;;;; ── compute-nnf (pure — no store or reasoner needed) ──

(def ^:private nnf-ops
  "Operations for the synthetic hierarchy used by the cases below: 61 is-a 60,
  and attribute 101 is-a 100. Concept 50 has relationship 300 = 61. A property
  chain of 200 and 300 implies 100."
  {:is-a?       (fn [child parent] (or (= child parent) (contains? #{[61 60] [101 100]} [child parent])))
   :chains      {100 #{[200 300]}}
   :rel-targets (fn [concept-id type-id] (if (= [50 300] [concept-id type-id]) #{61} #{}))
   :attributes  (constantly {:ungrouped #{} :groups #{}})})

(def ^:private nested-61 [:expression {:cf/definition-status :equivalent-to :cf/focus-concepts #{61}}])

(def ^:private compute-nnf-cases
  [{:description "merges inherited and stated attributes"
    :stated      {:cf/ungrouped #{[500 [:concept 1]]}}
    :inherited   {:ungrouped #{} :groups #{#{[600 [:concept 2]]}}}
    :expected    {:cf/ungrouped #{[500 [:concept 1]]}
                  :cf/groups    #{#{[600 [:concept 2]]}}}}
   {:description "no attributes"
    :expected    {}}
   {:description "less specific value within a group"
    :stated      {:cf/groups #{#{[100 [:concept 60]] [100 [:concept 61]]}}}
    :expected    {:cf/groups #{#{[100 [:concept 61]]}}}}
   {:description "less specific attribute within a group"
    :stated      {:cf/groups #{#{[100 [:concept 60]] [101 [:concept 60]]}}}
    :expected    {:cf/groups #{#{[101 [:concept 60]]}}}}
   {:description "less specific attribute with a more specific value is kept"
    :stated      {:cf/groups #{#{[100 [:concept 61]] [101 [:concept 60]]}}}
    :expected    {:cf/groups #{#{[100 [:concept 61]] [101 [:concept 60]]}}}}
   {:description "less specific inherited group"
    :stated      {:cf/groups #{#{[100 [:concept 61]] [600 [:concept 2]]}}}
    :inherited   {:ungrouped #{} :groups #{#{[100 [:concept 60]]}}}
    :expected    {:cf/groups #{#{[100 [:concept 61]] [600 [:concept 2]]}}}}
   {:description "ungrouped attribute implied by a group"
    :stated      {:cf/groups #{#{[100 [:concept 61]] [600 [:concept 2]]}}}
    :inherited   {:ungrouped #{[100 [:concept 60]]} :groups #{}}
    :expected    {:cf/groups #{#{[100 [:concept 61]] [600 [:concept 2]]}}}}
   {:description "property chain within a group"
    :stated      {:cf/groups #{#{[200 [:concept 50]] [100 [:concept 60]]}}}
    :expected    {:cf/groups #{#{[200 [:concept 50]]}}}}
   {:description "property chain across groups"
    :stated      {:cf/groups #{#{[200 [:concept 50]]}}}
    :inherited   {:ungrouped #{} :groups #{#{[100 [:concept 61]]}}}
    :expected    {:cf/groups #{#{[200 [:concept 50]]}}}}
   {:description "value more specific than the target of a property chain is kept"
    :ops         {:rel-targets (constantly #{60})}
    :stated      {:cf/groups #{#{[200 [:concept 50]] [100 [:concept 61]]}}}
    :expected    {:cf/groups #{#{[200 [:concept 50]] [100 [:concept 61]]}}}}
   {:description "concept implied by a nested expression"
    :stated      {:cf/groups #{#{[100 nested-61]}}}
    :inherited   {:ungrouped #{} :groups #{#{[100 [:concept 60]]}}}
    :expected    {:cf/groups #{#{[100 nested-61]}}}}
   {:description "equal numbers of different types"
    :stated      {:cf/groups #{#{[700 [:numeric 1.0]]}}}
    :inherited   {:ungrouped #{} :groups #{#{[700 [:numeric 1]]}}}
    :expected    {:cf/groups #{#{[700 [:numeric 1]]}}}}])

(deftest compute-nnf
  (doseq [{:keys [description ops stated inherited expected]} compute-nnf-cases]
    (testing description
      (is (= (merge {:cf/definition-status :subtype-of :cf/focus-concepts #{1}} expected)
             (owl/compute-nnf (merge nnf-ops ops)
                              #{1}
                              (or inherited {:ungrouped #{} :groups #{}})
                              (merge {:cf/definition-status :equivalent-to :cf/focus-concepts #{9}} stated)))))))
