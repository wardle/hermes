; Copyright (c) 2020-2026 Mark Wardle and Eldrix Ltd
;
; This program and the accompanying materials are made available under the
; terms of the Eclipse Public License 2.0 which is available at
; http://www.eclipse.org/legal/epl-2.0.
;
; SPDX-License-Identifier: EPL-2.0
;;;;
(ns ^:no-doc com.eldrix.hermes.impl.owl
  "OWL reasoning support for SNOMED CT.
  Converts classifiable form (CF) expressions to OWL API objects and provides
  ELK reasoner integration for classification and subsumption testing."
  (:require [clojure.core.async :as a]
            [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            [com.eldrix.hermes.impl.scg :as scg]
            [com.eldrix.hermes.impl.store :as store]
            [com.eldrix.hermes.snomed :as snomed])
  (:import (com.eldrix.hermes.snomed MRCMAttributeDomainRefsetItem)
           (java.io Closeable)
           (java.lang.reflect Field)
           (java.util Map Set)
           (java.util.concurrent.locks ReentrantLock)
           (org.semanticweb.owlapi.apibinding OWLManager)
           (org.semanticweb.owlapi.functional.parser OWLFunctionalSyntaxOWLParser)
           (org.semanticweb.owlapi.io StringDocumentSource)
           (org.semanticweb.owlapi.model AxiomType OWLAxiom OWLClass OWLClassExpression
                                         OWLDataFactory OWLLiteral OWLOntology
                                         OWLOntologyLoaderConfiguration
                                         OWLSubPropertyChainOfAxiom
                                         OWLTransitiveObjectPropertyAxiom)
           (org.semanticweb.owlapi.reasoner OWLReasoner InferenceType)
           (org.semanticweb.owlapi.util DefaultPrefixManager)
           (org.semanticweb.owlapi.vocab OWL2Datatype)
           (org.semanticweb.elk.owlapi ElkReasoner ElkReasonerFactory)
           (org.semanticweb.elk.reasoner.stages InstanceTaxonomyState)))

(set! *warn-on-reflection* true)

(def ^:private snomed-iri "http://snomed.info/id/")

;;;; ── Specs ──

(s/def ::equivalent-concepts (s/coll-of :info.snomed.Concept/id :kind set?))
(s/def ::direct-super-concepts (s/coll-of :info.snomed.Concept/id :kind set?))
(s/def ::proximal-primitive-supertypes (s/coll-of :info.snomed.Concept/id :kind set?))
(s/def ::classification-result
  (s/keys :req-un [::equivalent-concepts ::direct-super-concepts ::proximal-primitive-supertypes]))

;;;; ── CF → OWL API ──

(declare cf-value->owl-class-expression)

(defn- number->owl-literal
  "Convert a number to an OWL literal. ELK compares the text of numeric
  literals, so 2.0 must be written as \"2\" to match a definition. It treats an
  integer and a decimal with the same text as equal."
  [^OWLDataFactory factory n]
  (let [s (str/replace (scg/number->str n) #"\.0$" "")]
    (.getOWLLiteral factory ^String s (if (str/includes? s ".") OWL2Datatype/XSD_DECIMAL OWL2Datatype/XSD_INTEGER))))

(defn- cf-attribute->owl-expression
  "Convert a CF attribute [type-id [tag value]] to an OWL expression.
  Concept values become ObjectSomeValuesFrom, concrete values become DataHasValue."
  [^OWLDataFactory factory ^DefaultPrefixManager pm [type-id [tag value]]]
  (let [obj-prop #(.getOWLObjectProperty factory (str ":" type-id) pm)
        data-prop #(.getOWLDataProperty factory (str ":" type-id) pm)]
    (case tag
      :concept
      (.getOWLObjectSomeValuesFrom factory (obj-prop)
        (.getOWLClass factory (str ":" value) pm))

      :expression
      (.getOWLObjectSomeValuesFrom factory (obj-prop)
        (cf-value->owl-class-expression factory pm value))

      :numeric
      (.getOWLDataHasValue factory (data-prop)
        ^OWLLiteral (number->owl-literal factory value))

      :string
      (.getOWLDataHasValue factory (data-prop)
        (.getOWLLiteral factory ^String value))

      :boolean
      (.getOWLDataHasValue factory (data-prop)
        (.getOWLLiteral factory (boolean value))))))

(defn- make-intersection-or-single
  "If the collection has one element, return it. Otherwise wrap in ObjectIntersectionOf."
  [^OWLDataFactory factory exprs]
  (if (= 1 (count exprs))
    (first exprs)
    (.getOWLObjectIntersectionOf factory ^Set (set exprs))))

(defn- cf-group->role-group
  "Convert a CF group (set of attributes) to a role-group-wrapped expression.
  ObjectSomeValuesFrom(:609096000 ObjectIntersectionOf(...))"
  [^OWLDataFactory factory ^DefaultPrefixManager pm group]
  (let [group-exprs (mapv #(cf-attribute->owl-expression factory pm %) group)]
    (.getOWLObjectSomeValuesFrom factory
      (.getOWLObjectProperty factory (str ":" snomed/RoleGroup) pm)
      ^OWLClassExpression (make-intersection-or-single factory group-exprs))))

(defn- cf-value->owl-class-expression
  "Build the OWL class expression for the right-hand side of a CF expression."
  ^OWLClassExpression [^OWLDataFactory factory ^DefaultPrefixManager pm cf-expression]
  (let [{:cf/keys [focus-concepts ungrouped groups]} cf-expression
        top-level (concat
                    (map #(.getOWLClass factory (str ":" %) pm) focus-concepts)
                    (when ungrouped (map #(cf-attribute->owl-expression factory pm %) ungrouped))
                    (when groups (map #(cf-group->role-group factory pm %) groups)))]
    (make-intersection-or-single factory top-level)))

(defn cf->axiom
  "Convert a classifiable form expression to an OWLAxiom.

  The concept-id becomes the left-hand side. The CF expression provides the
  right-hand side: focus concepts become OWLClass references, ungrouped
  attributes become ObjectSomeValuesFrom, and groups are wrapped in
  ObjectSomeValuesFrom with the role group concept (609096000).

  Returns an OWLSubClassOfAxiom or OWLEquivalentClassesAxiom."
  [^OWLDataFactory factory ^DefaultPrefixManager pm concept-id cf-expression]
  (let [lhs (.getOWLClass factory (str ":" concept-id) pm)
        rhs (cf-value->owl-class-expression factory pm cf-expression)]
    (if (= :subtype-of (:cf/definition-status cf-expression))
      (.getOWLSubClassOfAxiom factory lhs rhs)
      (.getOWLEquivalentClassesAxiom factory ^OWLClassExpression lhs ^OWLClassExpression rhs))))

;;;; ── Role grouping ──

(defn- never-grouped?
  "True if the MRCM says that an attribute is not used in a role group."
  [store attribute-id]
  (boolean (some #(and (instance? MRCMAttributeDomainRefsetItem %) (:active %) (not (:grouped %)))
                 (store/component-refset-items store attribute-id))))

(defn group-attributes
  "Put each ungrouped attribute of a CF expression in a role group of its own,
  unless it is one that is never grouped, and take those that are never grouped
  out of any group. SNOMED CT definitions follow this rule, so expressions must
  follow it too, or the reasoner cannot match them. Applies also to nested
  expressions.

  See: SNOMED OWL Toolkit OntologyService"
  [store {:cf/keys [ungrouped groups] :as cf-expression}]
  (let [nested    (fn [[type-id [tag value] :as attr]]
                    (if (= :expression tag) [type-id [tag (group-attributes store value)]] attr))
        never?    (fn [[type-id _]] (never-grouped? store type-id))
        ungrouped (map nested ungrouped)
        groups    (map #(map nested %) groups)
        ungrouped* (into #{} (filter never?) (concat ungrouped (mapcat identity groups)))
        groups*    (into #{} (comp (map #(into #{} (remove never?) %)) (filter seq))
                         (concat (map vector ungrouped) groups))]
    (cond-> (dissoc cf-expression :cf/ungrouped :cf/groups)
      (seq ungrouped*) (assoc :cf/ungrouped ungrouped*)
      (seq groups*)    (assoc :cf/groups groups*))))

;;;; ── OWL String Parsing / Rendering ──

(def ^:private ontology-doc-start "Prefix(:=<http://snomed.info/id/>) Ontology(")
(def ^:private ontology-doc-end ")")

(defn create-axiom-deserializer
  "Create a single-threaded OWL axiom deserializer. Returns a function that
  takes an OWL functional syntax string and returns the parsed OWLAxiom."
  []
  (let [manager  (OWLManager/createOWLOntologyManager)
        ontology (.loadOntologyFromOntologyDocument
                   manager (StringDocumentSource. (str ontology-doc-start ontology-doc-end)))
        config   (OWLOntologyLoaderConfiguration.)
        parser   (OWLFunctionalSyntaxOWLParser.)]
    (fn deserialize [^String owl-expression]
      (when (str/blank? owl-expression)
        (throw (ex-info "OWL expression is blank" {:error :invalid-value :owl-expression owl-expression})))
      (let [expr (.replaceAll owl-expression "\\broleGroup\\b" "609096000")
            doc  (str ontology-doc-start expr ontology-doc-end)]
        (.parse parser (StringDocumentSource. doc) ontology config)
        (let [axioms (.getAxioms ontology)]
          (when (empty? axioms)
            (throw (ex-info "OWL expression produced no axiom"
                            {:error :invalid-value :owl-expression owl-expression})))
          (let [axiom (first axioms)]
            (.removeAxioms ontology axioms)
            axiom))))))

(defn axiom->owl-string
  "Render an OWLAxiom to SNOMED OWL functional syntax with short-form IRIs.
  Matches the approach used by the SNOMED OWL Toolkit's `axiomToString`:
  https://github.com/IHTSDO/snomed-owl-toolkit/blob/master/src/main/java/org/snomed/otf/owltoolkit/conversion/AxiomRelationshipConversionService.java#L297"
  [^OWLAxiom axiom]
  (-> (.toString axiom)
      (.replaceAll "<http://snomed.info/id/([0-9]+)>" ":$1")
      (.replaceAll "\\)\\s+\\)" "))")))

;;;; ── Property Chains ──

(defn- parse-property-id
  "Extract a SNOMED concept ID from an OWL object property IRI, or nil."
  [^org.semanticweb.owlapi.model.OWLObjectPropertyExpression prop]
  (let [iri (str (.getIRI (.asOWLObjectProperty (.getNamedProperty prop))))
        id-str (.replace ^String iri ^String snomed-iri "")]
    (when (re-matches #"\d+" id-str)
      (Long/parseLong id-str))))

(defn extract-property-chains
  "Extract property chains and transitive properties from an OWL ontology.
  Returns a map of {inferred-type-id #{[source-type-id dest-type-id] ...}}.

  Sources:
  - SubPropertyChainOf(ObjectPropertyChain(A B) C) => {C #{[A B]}}
  - TransitiveObjectProperty(P) => {P #{[P P]}}"
  [^OWLOntology ontology]
  (let [chains (atom {})]
    (doseq [^OWLSubPropertyChainOfAxiom ax (.getAxioms ontology AxiomType/SUB_PROPERTY_CHAIN_OF)]
      (let [chain (.getPropertyChain ax)
            super-id (parse-property-id (.getSuperProperty ax))
            chain-ids (mapv parse-property-id chain)]
        (when (and super-id (every? some? chain-ids) (= 2 (count chain-ids)))
          (swap! chains update super-id (fnil conj #{}) (vec chain-ids)))))
    (doseq [^OWLTransitiveObjectPropertyAxiom ax (.getAxioms ontology AxiomType/TRANSITIVE_OBJECT_PROPERTY)]
      (when-let [prop-id (parse-property-id (.getProperty ax))]
        (swap! chains update prop-id (fnil conj #{}) [prop-id prop-id])))
    @chains))

;;;; ── NNF (pure functions) ──

(defn- value-concept-ids
  "Return the concepts of which an attribute value is a subtype: a concept
  itself, or the focus concepts of a nested expression."
  [[tag value]]
  (case tag
    :concept #{value}
    :expression (:cf/focus-concepts value)
    #{}))

(declare attribute-implies?)

(defn- expression-implies?
  "Does nested expression `b` imply nested expression `a`?"
  [{:keys [is-a? attributes] :as ops} b a]
  (let [inherited (map attributes (:cf/focus-concepts b))
        ungrouped (into (set (:cf/ungrouped b)) (mapcat :ungrouped) inherited)
        groups    (into (set (:cf/groups b)) (mapcat :groups) inherited)]
    (and (every? (fn [parent] (some #(is-a? % parent) (:cf/focus-concepts b))) (:cf/focus-concepts a))
         (every? (fn [attr] (some #(attribute-implies? ops % attr) ungrouped)) (:cf/ungrouped a))
         (every? (fn [group] (some (fn [g] (every? (fn [attr] (some #(attribute-implies? ops % attr) g)) group)) groups))
                 (:cf/groups a)))))

(defn- value-implies?
  "Is attribute value `b` the same as, or a subtype of, value `a`?"
  [{:keys [is-a?] :as ops} [tag-b v-b :as b] [tag-a v-a]]
  (case tag-a
    :concept    (some #(is-a? % v-a) (value-concept-ids b))
    :expression (case tag-b
                  :concept    (expression-implies? ops {:cf/focus-concepts #{v-b}} v-a)
                  :expression (expression-implies? ops v-b v-a)
                  false)
    :numeric    (and (= :numeric tag-b) (== v-a v-b))
    (= [tag-a v-a] b)))

(defn- chain-implies?
  "Does attribute `b` imply attribute `a` through a property chain? Given a
  chain of `source` and `dest` that implies the type of `a`, it does if the type
  of `b` is `source` or a subtype, and the value of `b` has a relationship of
  type `dest` to the value of `a` or a subtype."
  [{:keys [is-a? chains rel-targets]} [type-b value-b] [type-a [tag-a v-a]]]
  (when (= :concept tag-a)
    (some (fn [[source dest]]
            (and (is-a? type-b source)
                 (some (fn [concept-id] (some #(is-a? % v-a) (rel-targets concept-id dest)))
                       (value-concept-ids value-b))))
          (get chains type-a))))

(defn- attribute-implies?
  "Does attribute `b` make attribute `a` redundant? These are the two rules at
  https://docs.snomed.org/snomed-ct-specifications/snomed-ct-owl-reference-set-specification/design-considerations/2.5-generating-necessary-normal-form-relationships-from-the-owl-refsets"
  [{:keys [is-a?] :as ops} [type-b value-b :as b] [type-a value-a :as a]]
  (boolean
    (or (and (is-a? type-b type-a) (value-implies? ops value-b value-a))
        (chain-implies? ops b a))))

(defn- remove-implied
  "Remove from `coll` each item implied by another. Of items that imply each
  other, the first is kept. `implies?` is a function of two items, whether the
  first implies the second."
  [implies? coll]
  (reduce (fn [acc x]
            (if (some #(implies? % x) acc)
              acc
              (conj (into [] (remove #(implies? x %)) acc) x)))
          [] coll))

(defn compute-nnf
  "Compute a necessary normal form from classification data.

  Parameters:
  - ops           : operations on concepts, a map of
    :is-a?        — (fn [child-id parent-id] => boolean), true if the same
    :chains       — {type-id #{[source dest] ...}} property chains
    :rel-targets  — (fn [concept-id type-id] => #{target-ids})
    :attributes   — (fn [concept-id] => {:ungrouped #{...} :groups #{...}})
  - parent-ids    : set of proximal supertypes
  - inherited     : inherited attributes, {:ungrouped #{...} :groups #{...}}
  - cf-expression : the classified expression, with its own attributes

  Redundancy is removed within each group, and then between groups. As in the
  SNOMED OWL Toolkit, an ungrouped attribute is compared as a group of one.

  Returns a CF expression with :cf/definition-status :subtype-of."
  [ops parent-ids inherited cf-expression]
  (let [implies?       (partial attribute-implies? ops)
        group-implies? (fn [b a] (every? (fn [attr] (some #(implies? % attr) (:attrs b))) (:attrs a)))
        groups         (->> (concat (map (fn [attr] {:ungrouped? true :attrs [attr]})
                                         (concat (:ungrouped inherited) (:cf/ungrouped cf-expression)))
                                    (map (fn [group] {:attrs (remove-implied implies? group)})
                                         (concat (:groups inherited) (:cf/groups cf-expression))))
                            (remove-implied group-implies?))
        ungrouped      (into #{} (comp (filter :ungrouped?) (mapcat :attrs)) groups)
        grouped        (into #{} (comp (remove :ungrouped?) (map (comp set :attrs))) groups)]
    (cond-> {:cf/definition-status :subtype-of
             :cf/focus-concepts    parent-ids}
      (seq ungrouped) (assoc :cf/ungrouped ungrouped)
      (seq grouped)   (assoc :cf/groups grouped))))

(defn- concrete-value->cf-value
  "Convert the value of a concrete relationship, such as #250, to a CF value."
  [^String s]
  (cond
    (.startsWith s "#")             (let [n (subs s 1)] [:numeric (or (parse-long n) (bigdec n))])
    (#{"true" "false"} (str/lower-case s)) [:boolean (parse-boolean (str/lower-case s))]
    :else                           [:string (str/replace s #"^\"|\"$" "")]))

(defn concept-attributes
  "Return the attributes of a concept from its relationships, including those
  with concrete values, as {:ungrouped #{...} :groups #{...}}. The released
  relationships of a concept are its necessary normal form, so these include
  everything it inherits."
  [store concept-id]
  (let [by-group (reduce-kv (fn [acc group-id props]
                              (assoc acc group-id
                                     (into #{} (for [[type-id targets] (dissoc props snomed/IsA), target targets]
                                                 [type-id [:concept target]]))))
                            {} (store/properties-by-group store concept-id))
        by-group (reduce (fn [acc {:keys [relationshipGroup typeId value]}]
                           (update acc relationshipGroup (fnil conj #{}) [typeId (concrete-value->cf-value value)]))
                         by-group (store/concrete-values store concept-id))]
    {:ungrouped (get by-group 0 #{})
     :groups    (into #{} (filter seq) (vals (dissoc by-group 0)))}))

(defn- nnf-ops
  "Operations for [[compute-nnf]] that use `store`."
  [store property-chains]
  {:is-a?       (fn [child-id parent-id] (or (= child-id parent-id) (store/is-a? store child-id parent-id)))
   :chains      property-chains
   :rel-targets (fn [concept-id type-id]
                  (if (contains? (get property-chains type-id) [type-id type-id]) ;; transitive
                    (disj (store/all-parents store concept-id type-id) concept-id)
                    (store/parent-relationships-of-type store concept-id type-id)))
   :attributes  #(concept-attributes store %)})

;;;; ── Service Layer ──

(defn build-ontology-from-store
  "Build an OWLOntology by streaming all refset items from the store, filtering
  for active OWL expression items, and parsing them in parallel.

  Spawns n-parsers worker threads, each with its own deserializer, all draining
  a shared expression channel. Parsed axioms are sent to an output channel and
  added to the ontology on the calling thread.

  Parameters:
  - store : an open hermes store
  - opts  : optional map
    :n-parsers   — parallel parser threads (default 8)
    :item-filter — predicate on OWLExpressionRefsetItem (default: identity)"
  (^OWLOntology [store] (build-ontology-from-store store {}))
  (^OWLOntology [store {:keys [n-parsers item-filter]
                        :or   {n-parsers 8 item-filter identity}}]
   (let [expr-ch  (a/chan 8192 (comp (filter #(instance? com.eldrix.hermes.snomed.OWLExpressionRefsetItem %))
                                     (filter :active)
                                     (remove #(= snomed/OWLOntologyReferenceSet (:refsetId %)))
                                     (filter item-filter)
                                     (map :owlExpression)))
         axiom-ch (a/chan 64 (partition-all 512))
         errors   (atom [])
         manager  (OWLManager/createOWLOntologyManager)
         ontology (.createOntology manager)
         ;; spawn n workers, each with own deserializer, draining the shared expr-ch
         done-chs (into [] (repeatedly n-parsers
                            #(a/thread
                               (let [parse (create-axiom-deserializer)]
                                 (loop []
                                   (when-let [owl-expr (a/<!! expr-ch)]
                                     (try
                                       (a/>!! axiom-ch (parse owl-expr))
                                       (catch Exception ex
                                         (log/error ex "failed to parse OWL expression")
                                         (swap! errors conj ex)))
                                     (recur)))))))]
     (log/info "loading OWL axioms from store...")
     (a/thread
       (try
         (store/stream-all-refset-items store expr-ch)
         (catch Exception e
           (log/error e "failed to stream refset items")
           (a/close! expr-ch))))
     ;; close axiom-ch once all workers complete
     (a/go
       (doseq [ch done-chs] (a/<! ch))
       (a/close! axiom-ch))
     (loop [n 0]
       (if-let [batch (a/<!! axiom-ch)]
         (do (.addAxioms ontology ^java.util.Collection batch)
             (recur (+ n (count batch))))
         (let [errs @errors]
           (when (seq errs)
             (log/warn (count errs) "OWL axiom(s) failed to parse"))
           (log/info "loaded" n "OWL axioms into ontology")
           (when (and (zero? n) (seq errs))
             (throw (ex-info "All OWL axioms failed to parse"
                             {:error-count (count errs)
                              :first-error (first errs)})))
           ontology))))))

(defn create-reasoner
  "Create an ELK reasoner and run initial classification.
  This is the expensive step (~30s-5min depending on SNOMED edition size).
  Returns the OWLReasoner instance."
  ^OWLReasoner [^OWLOntology ontology]
  (log/info "classifying ontology...")
  (let [reasoner-factory (ElkReasonerFactory.)
        reasoner         (.createReasoner reasoner-factory ontology)]
    (.precomputeInferences reasoner
      (into-array InferenceType [InferenceType/CLASS_HIERARCHY]))
    reasoner))

(defprotocol Reasoner
  "Protocol for OWL reasoning over SNOMED CT expressions."
  (-classify [this cf-expression]
    "Classify a CF expression. Returns a classification result map with
    :equivalent-concepts, :direct-super-concepts, and :proximal-primitive-supertypes.")
  (-subsumes? [this cf-a cf-b]
    "Test subsumption between two CF expressions. Returns one of:
    :equivalent, :subsumes, :subsumed-by, :not-subsumed.
    Aligns with the FHIR CodeSystem $subsumes operation.")
  (-necessary-normal-form [this cf-expression]
    "Return the Necessary Normal Form of a CF expression after classification.
    Returns a CF expression with :cf/definition-status :subtype-of and
    :cf/focus-concepts set to the proximal supertypes.")
  (-close [this]
    "Release resources held by the reasoner."))

(s/def ::reasoner #(satisfies? Reasoner %))

(defn- parse-iri->concept-id
  "Extract a SNOMED concept ID from an OWL class IRI, or nil."
  [^OWLClass cls]
  (let [iri (str (.getIRI cls))
        id-str (.replace ^String iri ^String snomed-iri "")]
    (when (re-matches #"\d+" id-str)
      (Long/parseLong id-str))))

(defn- primitive-class?
  "A concept is primitive if it has no EquivalentClasses axiom in the ontology."
  [^OWLOntology ontology ^OWLClass cls]
  (empty? (.getEquivalentClassesAxioms ontology cls)))

(defn- proximal-primitive-supertypes
  "Walk the inferred hierarchy upward from `super-classes`, skipping defined
  concepts and collecting only the most specific (proximal) primitive ancestors.
  A concept is primitive when it has no EquivalentClasses axiom in the ontology.
  After collecting all reachable primitive ancestors, non-proximal ones (those
  subsumed by another in the set) are removed."
  [^OWLOntology ontology ^OWLReasoner reasoner super-classes]
  (let [all-primitives
        (loop [queue (into clojure.lang.PersistentQueue/EMPTY super-classes)
               result #{}]
          (if-let [^OWLClass super (peek queue)]
            (cond
              (.isOWLThing super)
              (recur (pop queue) result)

              (primitive-class? ontology super)
              (recur (pop queue) (conj result super))

              :else ;; defined — skip through to its supers
              (recur (into (pop queue) (.getFlattened (.getSuperClasses reasoner super true)))
                     result))
            result))]
    ;; Remove non-proximal: if A is a superclass of B, keep B (more specific)
    (into #{} (remove (fn [^OWLClass candidate]
                        (some (fn [^OWLClass other]
                                (and (not= candidate other)
                                     (.containsEntity
                                       (.getSuperClasses reasoner other false)
                                       candidate)))
                              all-primitives))
                      all-primitives))))

(defn- query-classification
  "Query the reasoner for the equivalent classes, direct super classes and
  proximal primitive supertypes of a CF expression. Classes equivalent to the
  right-hand side of a :subtype-of expression are its direct super classes."
  [^OWLOntology ontology ^OWLDataFactory factory ^DefaultPrefixManager pm ^OWLReasoner reasoner cf-expression]
  (let [cls           (cf-value->owl-class-expression factory pm cf-expression)
        equivalents   (remove (fn [^OWLClass c] (.isOWLNothing c)) (.getEntities (.getEquivalentClasses reasoner cls)))
        subtype?      (= :subtype-of (:cf/definition-status cf-expression))
        super-classes (if (and subtype? (seq equivalents))
                        equivalents
                        (.getFlattened (.getSuperClasses reasoner cls true)))]
    {:equivalent-concepts           (if subtype? #{} (into #{} (keep parse-iri->concept-id) equivalents))
     :direct-super-concepts         (into #{} (keep parse-iri->concept-id) super-classes)
     :proximal-primitive-supertypes (into #{} (keep parse-iri->concept-id)
                                          (proximal-primitive-supertypes ontology reasoner super-classes))}))

(defn- entails-subsumption?
  "Whether CF expression `a` subsumes `b`. A :subtype-of expression subsumes
  nothing, because it gives necessary conditions but not sufficient ones."
  [^OWLDataFactory factory ^DefaultPrefixManager pm ^OWLReasoner reasoner a b]
  (and (not= :subtype-of (:cf/definition-status a))
       (.isEntailed reasoner ^OWLAxiom (.getOWLSubClassOfAxiom factory
                                         (cf-value->owl-class-expression factory pm b)
                                         (cf-value->owl-class-expression factory pm a)))))

(defn- check-focus-concepts
  "Throw if a focus concept is not in the ontology. The reasoner can infer
  nothing about a concept without an OWL axiom, such as one from an extension
  released without them."
  [^OWLOntology ontology ^OWLDataFactory factory ^DefaultPrefixManager pm cf-expression]
  (when-let [missing (seq (remove #(.containsClassInSignature ontology (.getIRI (.getOWLClass factory (str ":" %) pm)))
                                  (:cf/focus-concepts cf-expression)))]
    (throw (ex-info (str "no OWL axiom for concept: " (str/join ", " missing))
                    {:error :not-supported :concept-ids missing}))))

(defn- private-field
  "The value of a private field of an object."
  [o field-name]
  (let [^Field f (->> (iterate #(.getSuperclass ^Class %) (class o))
                      (take-while some?)
                      (mapcat #(.getDeclaredFields ^Class %))
                      (some #(when (= field-name (.getName ^Field %)) %)))]
    (.setAccessible f true)
    (.get f o)))

(defn individual-type-nodes
  "The map in which ELK 0.6.0 records the classes of individuals. ELK adds to it
  whenever it reclassifies a concept, as it may for a query, and never removes
  what it replaces. SNOMED CT has no individuals, so it can be cleared."
  ^Map [^ElkReasoner reasoner]
  (let [^InstanceTaxonomyState state (private-field (.getInternalReasoner reasoner) "instanceTaxonomyState")]
    (private-field (.getTaxonomy state) "wrapperMap_")))

;; Expressions are given to the reasoner as queries, and never added to the
;; ontology, as ELK would then reclassify every concept that they subsume.
(defrecord SimpleReasoner
  [^OWLOntology ontology
   ^OWLDataFactory factory
   ^DefaultPrefixManager prefix-manager
   ^OWLReasoner reasoner
   ^ReentrantLock lock
   store
   property-chains]
  Reasoner
  (-classify [_ cf-expression]
    (let [cf-expression (group-attributes store cf-expression)]
      (.lock lock)
      (try
        (let [result (query-classification ontology factory prefix-manager reasoner cf-expression)]
          (.clear (individual-type-nodes reasoner))
          result)
        (finally
          (.unlock lock)))))
  (-subsumes? [_ cf-a cf-b]
    (let [a (group-attributes store cf-a)
          b (group-attributes store cf-b)]
      (.lock lock)
      (try
        (let [a-subs-b (entails-subsumption? factory prefix-manager reasoner a b)
              b-subs-a (entails-subsumption? factory prefix-manager reasoner b a)]
          (.clear (individual-type-nodes reasoner))
          (cond
            (and a-subs-b b-subs-a) :equivalent
            a-subs-b                :subsumes
            b-subs-a                :subsumed-by
            :else                   :not-subsumed))
        (finally
          (.unlock lock)))))
  (-necessary-normal-form [this cf-expression]
    (check-focus-concepts ontology factory prefix-manager cf-expression)
    (let [{:keys [equivalent-concepts direct-super-concepts]} (-classify this cf-expression)
          inherited (map #(concept-attributes store %) (into equivalent-concepts direct-super-concepts))]
      (compute-nnf (nnf-ops store property-chains)
                   (or (not-empty direct-super-concepts) equivalent-concepts) ;; the root has no supertypes
                   {:ungrouped (into #{} (mapcat :ungrouped) inherited)
                    :groups    (into #{} (mapcat :groups) inherited)}
                   (group-attributes store cf-expression))))
  (-close [_] (.dispose reasoner))
  Closeable
  (close [this] (-close this)))

;;;; ── Public API ──

(s/fdef classify
  :args (s/cat :reasoner ::reasoner :cf-expression :cf/expression)
  :ret ::classification-result)

(defn classify
  "Classify a CF expression against the loaded ontology.
  Returns a classification result map with :equivalent-concepts,
  :direct-super-concepts, and :proximal-primitive-supertypes."
  [reasoner cf-expression]
  (-classify reasoner cf-expression))

(s/fdef subsumes?
  :args (s/cat :reasoner ::reasoner :cf-a :cf/expression :cf-b :cf/expression)
  :ret #{:equivalent :subsumes :subsumed-by :not-subsumed})

(defn subsumes?
  "Test subsumption between two CF expressions. Returns one of:
  :equivalent, :subsumes, :subsumed-by, :not-subsumed.
  Aligns with the FHIR CodeSystem $subsumes operation."
  [reasoner cf-a cf-b]
  (-subsumes? reasoner cf-a cf-b))

(s/fdef necessary-normal-form
  :args (s/cat :reasoner ::reasoner :cf-expression :cf/expression)
  :ret :cf/expression)

(defn necessary-normal-form
  "Return the Necessary Normal Form (NNF) of a CF expression after classification.

  This is the form in which SNOMED CT releases the inferred relationships of a
  concept:
  1. Proximal supertypes, whether primitive or defined, as focus concepts
  2. All necessary attributes, both stated and inherited from the supertypes,
     without those that another attribute makes redundant

  General concept inclusion axioms contribute only through the supertypes that
  they infer. A normal form is not suitable for testing subsumption: see
  [[subsumes?]].

  Returns a CF expression with :cf/definition-status :subtype-of. Throws if a
  focus concept has no OWL axiom.

  See: SNOMED OWL Toolkit RelationshipNormalFormGenerator"
  [reasoner cf-expression]
  (-necessary-normal-form reasoner cf-expression))

(defn owl-available?
  "True if the store contains OWL axiom data."
  [store]
  (contains? (store/installed-reference-sets store) snomed/OWLAxiomReferenceSet))

(s/fdef start-reasoner
  :args (s/cat :store any? :opts (s/? map?))
  :ret (s/nilable ::reasoner))

(defn start-reasoner
  "Load OWL axioms from a hermes store and start the ELK reasoner.
  Returns a Reasoner (satisfying Closeable), or nil if no OWL axioms found.

  Parameters:
  - store       : an open hermes store
  - opts map (optional):
    :n-parsers   — parallel parser threads (default 8)
    :item-filter — predicate on OWLExpressionRefsetItem (default: identity)"
  ([store] (start-reasoner store {}))
  ([store opts]
   (when (owl-available? store)
     (let [ontology (build-ontology-from-store store opts)]
       (when (pos? (.getAxiomCount ontology))
         (let [reasoner (create-reasoner ontology)
               factory  (.getOWLDataFactory (.getOWLOntologyManager ontology))
               pm       (doto (DefaultPrefixManager.) (.setDefaultPrefix snomed-iri))
               chains   (extract-property-chains ontology)]
           (log/info "extracted" (count chains) "property chain rule(s) from ontology")
           (->SimpleReasoner ontology factory pm reasoner (ReentrantLock.) store chains)))))))

(defn stop-reasoner
  "Dispose of the reasoner and release resources."
  [reasoner]
  (when reasoner
    (-close reasoner)))

;;;; ── ECL generation ──

(declare cf->ecl*)

(defn- cf-value->ecl
  "Render a CF tagged attribute value as an ECL expression constraint.
  Concept values use descendant-or-self (<<) for subsumption-aware matching."
  [[tag value]]
  (case tag
    :concept    (str "<< " value)
    :expression (str "(" (cf->ecl* value) ")")
    :numeric    (str "#" (scg/number->str value))
    :string     (str "\"" (-> value
                               (str/replace "\\" "\\\\")
                               (str/replace "\"" "\\\"")) "\"")
    :boolean    (if value "TRUE" "FALSE")))

(defn- cf-attr->ecl
  "Render a CF attribute [type-id [tag value]] as an ECL attribute constraint.
  The attribute name uses descendant-or-self (<<), as a more specific attribute
  satisfies a less specific one."
  [[type-id value]]
  (str "<< " type-id " = " (cf-value->ecl value)))

(defn cf->ecl*
  "Render a classifiable form expression as an ECL expression constraint string.
  Focus concepts, attribute names and concept attribute values use
  descendant-or-self (<<). Concrete values use exact match.

  This is a pure rendering function — it does not invoke the reasoner. Use
  [[cf->ecl]] for reasoner-informed ECL generation."
  [{:cf/keys [focus-concepts ungrouped groups]}]
  (let [foci       (sort focus-concepts)
        focus-ecl  (if (= 1 (count foci))
                     (str "<< " (first foci))
                     (str "(" (str/join " AND " (map #(str "<< " %) foci)) ")"))
        ungrouped-strs (when (seq ungrouped)
                         (->> (sort-by first ungrouped)
                              (map cf-attr->ecl)))
        group-strs     (when (seq groups)
                         (->> (sort-by #(apply min (map first %)) groups)
                              (map (fn [g]
                                     (str "{ "
                                          (->> (sort-by first g)
                                               (map cf-attr->ecl)
                                               (str/join ", "))
                                          " }")))))
        all-refinements (concat ungrouped-strs group-strs)]
    (if (seq all-refinements)
      (str focus-ecl " : " (str/join ", " all-refinements))
      focus-ecl)))

(defn cf->ecl
  "Generate an ECL expression constraint from a classifiable form expression
  using OWL reasoning.

  If the reasoner finds a pre-coordinated equivalent, returns `<< concept-id`.
  Otherwise computes the Necessary Normal Form — proximal supertypes plus all
  necessary relationships — and renders it as an ECL refinement
  constraint with descendant-or-self (<<) operators on concept values.

  The resulting ECL, when evaluated against a SNOMED index, approximates
  'all pre-coordinated concepts subsumed by this expression', informed by
  the reasoner's classification rather than naive structural matching."
  [reasoner cf-expression]
  (let [result      (classify reasoner cf-expression)
        equivalents (:equivalent-concepts result)]
    (if (seq equivalents)
      (str "<< " (first (sort equivalents)))
      (cf->ecl* (necessary-normal-form reasoner cf-expression)))))


(comment
  (require '[com.eldrix.hermes.core :as hermes])
  (def svc (hermes/open "snomed-owl.db"))
  (def st (.-store svc))
  (def reasoner (start-reasoner st))

  ;; Equivalence discovery: express the definition of a fully-defined concept
  ;; as a post-coordinated expression. The reasoner should find it equivalent
  ;; to the pre-coordinated concept — something structural subsumption cannot do.
  ;; Here we express appendectomy (80146002) via its defining relationships:
  (classify reasoner (scg/ctu->cf (scg/str->ctu "80146002")))
  ;; => :equivalent-concepts should contain 80146002

  ;; GCI-derived classification: clinical finding GCI axioms can infer parents
  ;; beyond the focus concept. A disorder defined by finding site + morphology
  ;; may be classified under a parent that isn't structurally obvious.
  ;; e.g. "disorder of lung" with a specific morphology may be recognised as
  ;; a specific named lung disease via GCI axioms:
  (classify reasoner (scg/ctu->cf (scg/str->ctu
    "64572001 |disease| : { 363698007 |finding site| = 39607008 |lung structure|, 116676008 |associated morphology| = 79654002 |edema| }")))

  ;; "disease with finding site=femur and morphology=fracture" — the reasoner
  ;; should infer this is a subtype of fracture of femur (71620000) via GCI
  ;; axioms, not just a subtype of disease:
  (classify reasoner (scg/ctu->cf (scg/str->ctu
    "64572001 |disease| : { 363698007 |finding site| = 71341001 |bone structure of femur|, 116676008 |associated morphology| = 72704001 |fracture| }")))

  ;; Necessary Normal Form: the parents and attributes in the released
  ;; relationships. The NNF is always primitive.
  (necessary-normal-form reasoner (scg/ctu->cf (scg/str->ctu "80146002")))

  ;; NNF of a post-coordinated expression merges user refinements with inherited:
  (necessary-normal-form reasoner (scg/ctu->cf (scg/str->ctu
    "80146002 : 272741003 = 7771000")))
  ;; The NNF includes laterality=left (user) + method/site groups (inherited)

  ;; Subsumption testing (FHIR CodeSystem $subsumes):
  (subsumes? reasoner
    (scg/ctu->cf (scg/str->ctu "80146002"))
    (scg/ctu->cf (scg/str->ctu "80146002 : 272741003 = 7771000")))
  ;; => :subsumes

  ;; ECL generation from SCG expressions:
  ;; A fully-defined concept has a pre-coordinated equivalent:
  (cf->ecl reasoner (scg/ctu->cf (scg/str->ctu "80146002")))
  ;; => "<< 80146002"

  ;; A post-coordinated expression has no equivalent — uses NNF:
  (cf->ecl reasoner (scg/ctu->cf (scg/str->ctu "80146002 : 272741003 = 7771000")))
  ;; => "<< 80146002 : << 272741003 = << 7771000, { ... }"

  ;; Pure rendering without reasoner:
  (cf->ecl* (scg/ctu->cf (scg/str->ctu "80146002 : 272741003 = 7771000")))
  ;; => "<< 80146002 : << 272741003 = << 7771000"

  (stop-reasoner reasoner)
  (hermes/close svc))
