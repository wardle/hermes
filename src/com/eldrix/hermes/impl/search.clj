; Copyright (c) 2020-2023 Mark Wardle and Eldrix Ltd
;
; This program and the accompanying materials are made available under the
; terms of the Eclipse Public License 2.0 which is available at
; http://www.eclipse.org/legal/epl-2.0.
;
; SPDX-License-Identifier: EPL-2.0
;;;;
(ns ^:no-doc com.eldrix.hermes.impl.search
  "Search creates a Lucene search index for descriptions."
  (:require [clojure.core.async :as a]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.spec.alpha :as s]
            [clojure.spec.gen.alpha :as gen]
            [clojure.string :as str]
            [clojure.tools.logging.readable :as log]
            [com.eldrix.hermes.impl.language :as lang]
            [com.eldrix.hermes.impl.lucene :as lucene]
            [com.eldrix.hermes.impl.store :as store]
            [com.eldrix.hermes.rf2]
            [com.eldrix.hermes.snomed :as snomed])

  (:import (org.apache.lucene.analysis.standard StandardAnalyzer)
           (org.apache.lucene.analysis.tokenattributes CharTermAttribute)
           (org.apache.lucene.analysis Analyzer)
           (org.apache.lucene.document Document DoubleField TextField Field$Store StoredField LongPoint StringField DoubleDocValuesField NumericDocValuesField IntPoint)
           (org.apache.lucene.index Term IndexWriter IndexWriterConfig DirectoryReader IndexWriterConfig$OpenMode IndexReader
                                    LeafReader LeafReaderContext NumericDocValues StoredFields
                                    PointValues PointValues$IntersectVisitor PointValues$Relation)
           (org.apache.lucene.search IndexSearcher MatchNoDocsQuery TermQuery FuzzyQuery BooleanClause$Occur PrefixQuery
                                     BooleanQuery$Builder ConstantScoreQuery DoubleValues DoubleValuesSource Query ScoreDoc TermRangeQuery WildcardQuery
                                     MatchAllDocsQuery BooleanQuery BooleanClause)
           (org.apache.lucene.store FSDirectory)
           (org.apache.lucene.queries.function FunctionMatchQuery FunctionScoreQuery)
           (java.util Collection HashMap Set)
           (java.util.function DoublePredicate)))

(set! *warn-on-reflection* true)

(def ^:private ^Analyzer analyzer
  "A shared StandardAnalyzer instance for tokenizing search queries.
  StandardAnalyzer is thread-safe; it uses per-thread TokenStreamComponents
  reuse via CloseableThreadLocal internally."
  (StandardAnalyzer.))

(s/def ::store any?)
(s/def ::searcher #(instance? IndexSearcher %))
(s/def ::writer #(instance? IndexWriter %))

;; Specification for search parameters
(s/def ::s string?)
(s/def ::max-hits pos-int?)
(s/def ::fuzzy (s/int-in 0 3))
(s/def ::fallback-fuzzy (s/int-in 0 3))
(s/def ::query #(instance? Query %))
(s/def ::show-fsn? boolean?)
(s/def ::inactive-concepts? boolean?)
(s/def ::inactive-descriptions? boolean?)
(s/def ::remove-duplicates? boolean?)
(s/def ::properties (s/map-of int? (s/or :id int? :ids (s/coll-of int?))))
(s/def ::concept-refsets (s/coll-of :info.snomed.Concept/id))
(s/def ::search-params (s/keys :req-un [(or ::s ::query)]
                               :opt-un [::max-hits ::fuzzy ::fallback-fuzzy
                                        ::show-fsn? ::inactive-concepts? ::inactive-descriptions?
                                        ::properties ::remove-duplicates? ::concept-refsets]))
;; Specification for search results
(s/def ::id :info.snomed.Description/id)
(s/def ::conceptId :info.snomed.Concept/id)
(s/def ::term string?)
(s/def ::preferredTerm string?)
(s/def ::result (s/keys :req-un [::id ::conceptId ::term ::preferredTerm]))
(defn gen-result
  ([] (gen/fmap snomed/map->Result (s/gen ::result)))
  ([result] (gen/fmap #(merge % result) (gen-result))))

(defn distinct-by
  "Returns a stateful transducer that removes duplicates as determined by `kf`."
  [kf]
  (fn [rf]
    (let [seen (volatile! (transient #{}))]
      (fn
        ([] (rf))
        ([result] (rf result))
        ([result input]
         (let [k (kf input)]
           (if (contains? @seen k)
             result
             (do (vswap! seen conj! k)
                 (rf result input)))))))))

(defn remove-duplicates
  "Returns a lazy sequence removing consecutive duplicates in coll with
  duplicates determined by equality function `equality-fn`.
  Returns a transducer when no collection is provided.
  Also see [[clojure.core/dedupe]]."
  ([equality-fn]
   (fn [rf]
     (let [pv (volatile! ::none)]
       (fn
         ([] (rf))
         ([result] (rf result))
         ([result input]
          (let [prior @pv]
            (vreset! pv input)
            (if (equality-fn prior input)
              result
              (rf result input))))))))
  ([equality-fn coll]
   (sequence (remove-duplicates equality-fn) coll)))

(defn duplicate-result?
  "Are the given results, in effect, duplicates?
  This matches a result if they have the same conceptId and same term."
  [{a-concept-id :conceptId a-term :term} {b-concept-id :conceptId b-term :term}]
  (and (= a-concept-id b-concept-id) (= a-term b-term)))

(defn preferred-synonyms-by-refset-id
  "Given a sequence of descriptions, returns a map of language reference set ids
  to the corresponding preferred synonym for that language reference set.
  Parameters:
  - descriptions - a sequence of Descriptions, each annotated with :preferredIn
  listing the reference set ids to which that description is preferred."
  [descriptions]
  (reduce (fn [acc v]
            (apply merge acc (map #(hash-map % (:term v)) (:preferredIn v))))
          {}
          (filter snomed/synonym? descriptions)))

(defn relationship-counts
  "Return a map of relationship type id to the number of parent relationships
  of `concept-id` with that type, a destination counted once in each
  relationship group in which it appears."
  [store concept-id]
  (reduce (fn [acc group] (merge-with + acc (update-vals group count)))
          {}
          (vals (store/properties-by-group store concept-id))))

(defn make-extended-descriptions
  [store concept]
  (let [ec (store/make-extended-concept store concept)
        preferred (preferred-synonyms-by-refset-id (:descriptions ec))
        ec' (-> (dissoc ec :descriptions)
                (assoc :directParentRelationshipCounts (relationship-counts store (:id concept))))]
    ;; turn concept inside out to focus on description instead
    (map #(assoc % :concept (merge (dissoc ec' :concept) (:concept ec'))
                 :preferredSynonyms preferred)
         (:descriptions ec))))

(defn extended-description->document
  "Turn an extended description into a Lucene document."
  [ed]
  (let [doc (doto (Document.)
              (.add (StoredField. "term" ^String (:term ed)))
              (.add (TextField. "nterm" (lang/fold (:languageCode ed) (:term ed)) Field$Store/NO))
              (.add (DoubleDocValuesField. "length-boost" (/ 1.0 (Math/sqrt (count (:term ed)))))) ;; add a penalty for longer terms
              (.add (LongPoint. "module-id" (long-array [(:moduleId ed)])))
              (.add (StringField. "concept-active" (str (get-in ed [:concept :active])) Field$Store/NO))
              (.add (StringField. "description-active" (str (:active ed)) Field$Store/NO))
              (.add (LongPoint. "type-id" (long-array [(:typeId ed)])))
              (.add (LongPoint. "description-id" (long-array [(:id ed)]))) ;; for indexing and search
              (.add (StoredField. "id" ^long (:id ed)))     ;; stored field of same
              (.add (StoredField. "concept-id" ^long (get-in ed [:concept :id])))
              (.add (NumericDocValuesField. "concept-id" ^long (get-in ed [:concept :id])))
              (.add (LongPoint. "concept-id" (long-array [(get-in ed [:concept :id])]))))]
    ;; store preferred synonyms for every description in a field keyed by reference set identifier
    (doseq [[refset-id term] (:preferredSynonyms ed)]
      (.add doc (StoredField. (str refset-id) ^String term)))
    ;; index transitive parent relationships
    (doseq [[rel concept-ids] (get-in ed [:concept :parentRelationships])]
      (let [relationship (str rel)]                         ;; encode parent relationships as relationship type concept id
        (doseq [concept-id concept-ids]                     ;; and use a transitive closure table for the defining relationship
          (.add doc (LongPoint. relationship (long-array [concept-id]))))))
    ;; index proximal parent relationships
    (doseq [[rel concept-ids] (get-in ed [:concept :directParentRelationships])]
      (.add doc (IntPoint. (str "c" rel) (int-array [(count concept-ids)]))) ;; encode count of direct parent relationships by type as ("c" + relationship type = count)
      (let [relationship (str "d" rel)]                     ;; encode direct parent relationships as ("d" + relationship type = concept id)
        (doseq [concept-id concept-ids]
          (.add doc (LongPoint. relationship (long-array [concept-id]))))))
    ;; encode count of direct parent relationships by type, a destination counted once in each group, as ("g" + relationship type = count)
    (doseq [[rel n] (get-in ed [:concept :directParentRelationshipCounts])]
      (.add doc (IntPoint. (str "g" rel) (int-array [n]))))
    ;; index and store concrete values
    (doseq [{typeId :typeId, ^String v :value} (get-in ed [:concept :concreteValues])]
      (let [k (str "v" typeId)]
        (case (.charAt v 0)
          \# (.add doc (DoubleField. k ^double (Double/parseDouble (subs v 1)) Field$Store/NO)) ;; parse numbers into double
          \" (.add doc (StringField. k ^String (subs v 1 (unchecked-dec (.length v))) Field$Store/NO)) ;; unwrap string from quotes for search index
          (.add doc (StringField. k v Field$Store/NO)))))   ;; index booleans as strings
    ;; index reference sets in which this description is preferred
    (doseq [preferred-in (:preferredIn ed)]
      (.add doc (LongPoint. "preferred-in" (long-array [preferred-in]))))
    ;; index reference sets in which this description is acceptable
    (doseq [acceptable-in (:acceptableIn ed)]
      (.add doc (LongPoint. "acceptable-in" (long-array [acceptable-in]))))
    (doseq [refset (get-in ed [:concept :refsets])]
      (.add doc (LongPoint. "concept-refsets" (long-array [refset]))))
    (doseq [refset (get ed :refsets)]
      (.add doc (LongPoint. "description-refsets" (long-array [refset]))))
    doc))

(defn concept->documents
  [store concept]
  (->> (make-extended-descriptions store concept)
       (map extended-description->document)))

(defn open-index-writer
  ^IndexWriter [f]
  (let [analyzer (StandardAnalyzer.)
        directory (FSDirectory/open (.toPath (io/file f)))
        writer-config (doto (IndexWriterConfig. analyzer)
                        (.setOpenMode IndexWriterConfig$OpenMode/CREATE))]
    (IndexWriter. directory writer-config)))

(defn open-index-reader
  ^IndexReader [f]
  (let [directory (FSDirectory/open (.toPath (io/file f)))]
    (DirectoryReader/open directory)))

(defn build-search-index
  "Build a search index using the SNOMED CT store at `store-filename`."
  [store-filename search-filename]
  (let [nthreads (.availableProcessors (Runtime/getRuntime))
        ch (a/chan 50)]
    (with-open [store (store/open-store store-filename)
                writer (open-index-writer search-filename)]
      (a/thread (store/stream-all-concepts store ch))       ;; start streaming all concepts
      (a/<!! (a/pipeline
              nthreads                                     ;; Parallelism factor
              (doto (a/chan) (a/close!))
              (comp (map #(concept->documents store %))
                    (map #(.addDocuments writer %)))
              ch true (fn ex-handler [ex] (log/error ex) (a/close! ch) nil)))
      (.forceMerge writer 1))))

(defn- make-token-query
  [^String field-name ^String token fuzzy]
  (let [term (Term. field-name token)
        tq (TermQuery. term)
        builder (BooleanQuery$Builder.)]
    (.add builder (PrefixQuery. term) BooleanClause$Occur/SHOULD)
    (if (and fuzzy (pos? fuzzy)) (.add builder (FuzzyQuery. term (min 2 fuzzy)) BooleanClause$Occur/SHOULD)
        (.add builder tq BooleanClause$Occur/SHOULD))
    (.setMinimumNumberShouldMatch builder 1)
    (.build builder)))

(defn tokenize
  "Tokenize the string 's' according the 'analyzer' and field specified."
  [^Analyzer analyzer ^String field-name ^String s]
  (with-open [tokenStream (.tokenStream analyzer field-name s)]
    (let [termAtt (.addAttribute tokenStream CharTermAttribute)]
      (.reset tokenStream)
      (loop [has-more (.incrementToken tokenStream)
             result []]
        (if-not has-more
          result
          (let [term (.toString termAtt)]
            (recur (.incrementToken tokenStream) (conj result term))))))))

(defn make-autocomplete-tokens-query
  "Create a query that matches ALL tokens within `s` for field `field-name`.
  This is most appropriate for autocompletion, in which a user would expect
  to type and have all tokens considered in search. If `s` is nil, or has
  no valid tokens (e.g. an empty string or only stop characters), then this
  returns nil. This permits use as a filter in autocompletion such that an
  unfiltered list could be returned. This behaviour is different to
  [[make-ranked-search-tokens-query]]."
  (^BooleanQuery [field-name s] (make-autocomplete-tokens-query field-name s 0))
  (^BooleanQuery [field-name s fuzzy]
   (when-not (str/blank? s)
     (let [qs (map #(make-token-query field-name % fuzzy) (tokenize analyzer field-name s))]
       (if (> (count qs) 1)
         (let [builder (BooleanQuery$Builder.)]
           (doseq [q qs]
             (.add builder q BooleanClause$Occur/MUST))
           (.build builder))
         (first qs))))))

(defn make-ranked-search-tokens-query
  "Create a query that searches using the tokens in `s`. This should be used
  for 'ranked' search, in which one is looking for a best match. This means
  some tokens may be ignored, but results will be ranked higher if more 
  tokens match. Unlike [[make-autocomplete-tokens-query]] this will always
  return a query, and will return a MatchNoDocsQuery if the `s` is nil, or
  has no valid tokens."
  (^BooleanQuery [field-name s]
   (make-ranked-search-tokens-query field-name s 0))
  (^BooleanQuery [field-name s fuzzy]
   (or
    (when s
      (let [qs (map #(make-token-query field-name % fuzzy) (tokenize analyzer field-name s))]
        (if (pos-int? (count qs))
          (let [builder (BooleanQuery$Builder.)]
            (doseq [q qs]
              (.add builder q BooleanClause$Occur/SHOULD))
            (.build builder))
          (first qs))))
    (MatchNoDocsQuery.))))     ;; fallback to always returning a query that will match no results

(defn q-or [queries]
  (lucene/q-or queries))

(defn q-and [queries]
  (lucene/q-and queries))

(defn q-not
  "Returns the logical query of q1 NOT q2"
  [^Query q1 ^Query q2]
  (lucene/q-not q1 q2))

(defn q-fsn
  []
  (LongPoint/newExactQuery "type-id" snomed/FullySpecifiedName))

(defn q-synonym
  []
  (LongPoint/newExactQuery "type-id" snomed/Synonym))

(defn q-concept-active
  [active?]
  (TermQuery. (Term. "concept-active" (str active?))))

(defn q-description-active
  [active?]
  (TermQuery. (Term. "description-active" (str active?))))

(defn boost-length-query
  "Returns a new query with scores boosted by the inverse of the length"
  [^Query q]
  (FunctionScoreQuery. q (DoubleValuesSource/fromDoubleField "length-boost")))

(defn- make-search-query
  ^Query
  [{:keys [s query fuzzy show-fsn? inactive-concepts? inactive-descriptions? boost-length? concept-refsets properties]
    :or   {show-fsn? false, inactive-concepts? false, inactive-descriptions? true, boost-length? true}}]
  (let [s-query (make-autocomplete-tokens-query "nterm" s fuzzy)  ;; doesn't matter if s is nil or blank
        qb (cond-> (BooleanQuery$Builder.)

             s-query ;; if we have a search string AND it was turned into a non-nil query, use it
             (.add s-query BooleanClause$Occur/MUST)

             query   ;; also bring in any other query
             (.add query BooleanClause$Occur/MUST)

             (not inactive-concepts?)
             (.add (q-concept-active true) BooleanClause$Occur/FILTER)

             (not inactive-descriptions?)
             (.add (q-description-active true) BooleanClause$Occur/FILTER)

             (not show-fsn?)
             (.add (q-fsn) BooleanClause$Occur/MUST_NOT)

             (seq concept-refsets)
             (.add (LongPoint/newSetQuery "concept-refsets" ^Collection concept-refsets) BooleanClause$Occur/FILTER))]
    (doseq [[k v] properties]
      (let [^Collection vv (if (instance? Collection v) v [v])]
        (.add qb
              (LongPoint/newSetQuery (str k) vv)
              BooleanClause$Occur/FILTER)))
    (let [q (.build qb)]
      (if boost-length? (boost-length-query q) q))))

(defn doc->preferred-term
  "Given a Lucene document and a sequence of language reference set identifiers,
  return the first matching preferred term."
  [^Document doc language-refset-ids]
  (when-let [refset-id (first language-refset-ids)]
    (if-let [term (.get doc (str refset-id))]
      term
      (recur doc (rest language-refset-ids)))))

(defn doc->result
  "Returns a search result from a Lucene document."
  [^Document doc language-refset-ids]
  (snomed/->Result (.numericValue (.getField doc "id"))
                   (.numericValue (.getField doc "concept-id"))
                   (.get doc "term")
                   (doc->preferred-term doc language-refset-ids)))

(defn xf-doc-id->result
  "Returns a transducer that maps a Lucene document id into a search result."
  [^IndexSearcher searcher language-refset-ids]
  (let [stored-fields (.storedFields searcher)]
    (map (fn [^long doc-id] (doc->result (.document stored-fields doc-id) language-refset-ids)))))

(defn xf-scoredoc->concept-id
  "Returns a transducer that maps a Lucene ScoreDoc to a concept identifier"
  [^IndexSearcher searcher]
  (let [stored-fields (.storedFields searcher)]
    (map (fn [^ScoreDoc score-doc] (.numericValue (.getField (.document stored-fields (.-doc score-doc) #{"concept-id"}) "concept-id"))))))

(defn do-query-for-results
  "Perform a search using query 'q' returning results as a sequence of Result
items."
  ([^IndexSearcher searcher ^Query q language-refset-ids]
   (let [stored-fields (.storedFields searcher)]
     (->> (lucene/search-all searcher q)
          (map #(doc->result (.document stored-fields %) language-refset-ids)))))
  ([^IndexSearcher searcher ^Query q language-refset-ids max-hits]
   (let [stored-fields (.storedFields searcher)]
     (->> (seq (.-scoreDocs (.search searcher q (int max-hits))))
          (map #(doc->result (.document stored-fields (.-doc ^ScoreDoc %)) language-refset-ids))))))

(defn do-query-for-concept-ids
  "Perform the query, returning results as a set of concept identifiers.
  Uses a Lucene CollectorManager that reads `concept-id` from per-segment
  NumericDocValues when present, falling back to StoredFields when the
  field wasn't written (older indexes)."
  ([^IndexSearcher searcher ^Query query]
   (lucene/do-query-for-long-set searcher query "concept-id"))
  ([^IndexSearcher searcher ^Query query max-hits]
   (into #{}
         (xf-scoredoc->concept-id searcher)
         (seq (.-scoreDocs (.search searcher query ^int max-hits))))))

(defn concept-count
  "Return the number of distinct concepts matching `q`."
  [searcher q]
  (lucene/count-unique-long-field searcher q "concept-id"))

(s/fdef do-search
  :args (s/cat :searcher ::searcher :params ::search-params))
(defn do-search
  "Perform an 'autocompletion' search against the index.
  Parameters:
  - searcher : the IndexSearcher to use
  - params   : a map of search parameters, which are:

  | keyword                 | description (default)                             |
  |---------------------    |---------------------------------------------------|
  | :s                      | search string; should be normalized               |
  | :max-hits               | maximum hits (if omitted returns unlimited but    |
  |                         | *unsorted* results)                               |
  | :language-refset-ids    | ordered priority list of reference set ids        |
  | :fuzzy                  | fuzziness (0-2, default 0)                        |
  | :fallback-fuzzy         | if no results, try fuzzy search (0-2, default 0). |
  | :query                  | additional ^Query to apply                        |
  | :show-fsn?              | show FSNs in results? (default, false)            |
  | :inactive-concepts?     | search descriptions of inactive concepts? (false) |
  | :inactive-descriptions? | search inactive descriptions? (default, true)     |
  | :remove-duplicates?     | remove duplicate results (default, false)         |
  | :properties             | a map of properties and their possible values.    |
  | :concept-refsets        | a collection of refset ids to limit search        |

  The properties map contains keys for a property and then either a single
  identifier or vector of identifiers to limit search.

  Example: to search for neurologist as an occupation ('IS-A' '14679004')
  ```
  (do-search searcher {:s \"neurologist\"  :properties {snomed/IsA [14679004]}})
  ```
  A FSN is a fully-specified name and should generally be left out of search. "
  [^IndexSearcher searcher {:keys [max-hits language-refset-ids fuzzy fallback-fuzzy remove-duplicates?] :as params}]
  (let [q (make-search-query params)
        results (if max-hits
                  (do-query-for-results searcher q language-refset-ids (int max-hits))
                  (do-query-for-results searcher q language-refset-ids))]
    (if (seq results)
      (if remove-duplicates?
        (remove-duplicates duplicate-result? results)
        results)
      (let [fuzzy (or fuzzy 0), fallback (or fallback-fuzzy 0)]
        (when (and (zero? fuzzy) (pos? fallback))           ; only fallback to fuzzy search if no fuzziness requested first time
          (do-search searcher (assoc params :fuzzy fallback)))))))

(s/fdef do-ranked-search
  :args (s/cat :searcher ::searcher :params ::search-params))
(defn do-ranked-search
  "A modified [[do-search]] that returns results in ranked order. `max-hits`
  must be specified.
  Example:
  ```
  (do-ranked-search searcher {:s \"consultant neurologist\" :max-hits 1})
  ```
  will return the 'best' match for the search tokens. Unlike [[do-search]], 
  which is useful for autocompletion, this will not return zero results if 
  one or more token is not found. Instead, results will be ranked from 'best'
  to 'worst'. An important design consideration here was to not alter the
  functioning of [[do-search]] with conditionals. Note: no results will be
  returned if 's' is nil, or empty, or contains no valid word tokens."
  [searcher {:keys [s fuzzy query] :as params}]
  (let [q1 (make-ranked-search-tokens-query "nterm" s fuzzy)
        q2 (if (and q1 query) (q-and [q1 query]) q1)]
    (when q2
      (do-search searcher (-> params  ;; alter original parameters to use internal API to do ranked search, not autocompletion
                              (dissoc :s)
                              (assoc :boost-length? false
                                     :query q2))))))

(defn q-self
  "Returns a query that will only return documents for the concept specified."
  [concept-id]
  (LongPoint/newExactQuery "concept-id" concept-id))

(defn q-match-none []
  (MatchNoDocsQuery.))

(defn q-match-all []
  (MatchAllDocsQuery.))

(defn q-match-all?
  "Does the query match all documents?"
  [q]
  (instance? MatchAllDocsQuery q))

(defn q-concept-id
  [concept-id]
  (LongPoint/newExactQuery "concept-id" concept-id))

(defn q-concept-ids
  "Returns a query that will return documents for the concepts specified."
  [^Collection concept-ids]
  (LongPoint/newSetQuery "concept-id" concept-ids))

(defn concept-id-reader
  "Return a function of a document id in `reader` that returns the concept
  identifier of that document. Reads the `concept-id` NumericDocValues when
  the index has them, otherwise StoredFields. Document ids must be passed in
  increasing order."
  [^LeafReader reader]
  (if-let [^NumericDocValues ndv (.getNumericDocValues reader "concept-id")]
    (fn [doc]
      (let [doc (int doc)
            current (.docID ndv)]
        (when (= doc (if (< current doc) (.advance ndv doc) current))
          (.longValue ndv))))
    (let [^StoredFields sf (.storedFields reader)
          ^Set fields #{"concept-id"}]
      (fn [doc]
        (.numericValue (.getField (.document sf (int doc) fields) "concept-id"))))))

(defn q-concept-predicate
  "A constant-score query for documents matching `prefilter` whose concept
  satisfies `pred`, a function of a concept identifier. `pred` runs as a
  Lucene two-phase check with a high match cost: only for documents that
  match every cheaper clause of the query, and at most once per concept in
  each index segment."
  ^Query [^Query prefilter pred]
  (let [source (proxy [DoubleValuesSource] []
                 (getValues [^LeafReaderContext leaf _scores]
                   (let [concept-id-at (concept-id-reader (.reader leaf))
                         memo (HashMap.)
                         ^doubles value (double-array 1)]
                     (proxy [DoubleValues] []
                       (advanceExact [doc]
                         (if-let [concept-id (concept-id-at doc)]
                           (let [satisfied (if (.containsKey memo concept-id)
                                             (.get memo concept-id)
                                             (let [r (boolean (pred concept-id))]
                                               (.put memo concept-id r)
                                               r))]
                             (aset value 0 (if satisfied 1.0 0.0))
                             true)
                           false))
                       (doubleValue [] (aget value 0)))))
                 (needsScores [] false)
                 (rewrite [_] this)
                 (isCacheable [_] false)
                 (equals [o] (identical? this o))
                 (hashCode [] (System/identityHashCode this))
                 (toString [] "concept-predicate"))
        satisfied? (reify DoublePredicate (test [_ x] (== 1.0 x)))]
    (ConstantScoreQuery. (q-and [prefilter (FunctionMatchQuery. source satisfied? (float 1000))]))))

(defn q-description-id
  "Returns a query to return the document with the given `description-id`."
  [description-id]
  (LongPoint/newExactQuery "description-id" description-id))

(defn q-description-ids
  "Returns a query that will return documents for the descriptions specified."
  [^Collection description-ids]
  (LongPoint/newSetQuery "description-id" description-ids))

(defn q-description-moduleAny
  "Returns a query for descriptions in any of the given modules."
  [^Collection module-ids]
  (LongPoint/newSetQuery "module-id" module-ids))

(defn q-descendantOf
  "Returns a query that matches descendants of the specified concept."
  [concept-id]
  (LongPoint/newExactQuery (str snomed/IsA) concept-id))

(defn q-descendantOfAny
  "A query for descendants of the given concepts."
  [^Collection concept-ids]
  (LongPoint/newSetQuery (str snomed/IsA) concept-ids))

(defn q-descendantOrSelfOf
  "Returns a query that matches descendants of the specified concept plus the specified concept itself."
  [concept-id]
  (-> (BooleanQuery$Builder.)
      (.add (q-self concept-id) BooleanClause$Occur/SHOULD)
      (.add (q-descendantOf concept-id) BooleanClause$Occur/SHOULD)
      (.build)))

(defn q-descendantOrSelfOfAny
  "A query matching descendants of the specified concepts plus the concepts
  themselves."
  [concept-ids]
  (-> (BooleanQuery$Builder.)
      (.add (q-concept-ids concept-ids) BooleanClause$Occur/SHOULD)
      (.add (q-descendantOfAny concept-ids) BooleanClause$Occur/SHOULD)
      (.build)))

(defn q-childOf
  "A query for direct (proximal) children of the specified concept."
  [concept-id]
  (LongPoint/newExactQuery (str "d" snomed/IsA) concept-id))

(defn q-childOfAny
  "A query for direct (proximal) children of the specified concepts."
  [^Collection concept-ids]
  (LongPoint/newSetQuery (str "d" snomed/IsA) concept-ids))

(defn q-childOrSelfOf
  "A query for direct (proximal) children of the specified concept plus the concept itself."
  [concept-id]
  (-> (BooleanQuery$Builder.)
      (.add (q-self concept-id) BooleanClause$Occur/SHOULD)
      (.add (q-childOf concept-id) BooleanClause$Occur/SHOULD)
      (.build)))

(defn q-childOrSelfOfAny
  "A query for direct (proximal) children of the specified concepts, 
  including the concepts themselves."
  [^Collection concept-ids]
  (-> (BooleanQuery$Builder.)
      (.add (q-concept-ids concept-ids) BooleanClause$Occur/SHOULD)
      (.add (q-childOfAny concept-ids) BooleanClause$Occur/SHOULD)
      (.build)))

(defn q-ancestorOf
  "A query for concepts that are ancestors of the specified concept."
  [store concept-id]
  (let [^Collection parent-ids (disj (store/all-parents store concept-id) concept-id)]
    (LongPoint/newSetQuery "concept-id" parent-ids)))

(defn q-ancestorOfAny
  "A query for concepts that are ancestors the specified concepts."
  [store ^Collection concept-ids]
  (let [^Collection parent-ids (set/difference (store/all-parents store concept-ids) (set concept-ids))]
    (LongPoint/newSetQuery "concept-id" parent-ids)))

(defn q-ancestorOrSelfOf
  "A query for concepts that are ancestors of the specified concept plus the concept itself."
  [store concept-id]
  (let [^Collection parent-ids (store/all-parents store concept-id)]
    (LongPoint/newSetQuery "concept-id" parent-ids)))

(defn q-ancestorOrSelfOfAny
  "A query for concepts that are ancestors of the specified concepts, plus 
  the concepts themselves."
  [store ^Collection concept-ids]
  (LongPoint/newSetQuery "concept-id" ^Collection (store/all-parents store concept-ids)))

(defn q-parentOf
  "A query for parents (immediate supertypes) of the specified concept excluding
  the concept itself."
  [store concept-id]
  (let [^Collection parent-ids (store/proximal-parent-ids store concept-id)]
    (LongPoint/newSetQuery "concept-id" parent-ids)))

(defn parent-concept-ids
  "Return the identifiers of the concepts that are the direct IS-A parent of at
  least one indexed concept."
  [^IndexSearcher searcher]
  (let [ids (java.util.HashSet.)
        visitor (reify PointValues$IntersectVisitor
                  (^void visit [_ ^int _doc])
                  (^void visit [_ ^int _doc ^bytes v] (.add ids (LongPoint/decodeDimension v 0)))
                  (compare [_ _min _max] PointValues$Relation/CELL_CROSSES_QUERY))]
    (doseq [^LeafReaderContext ctx (.leaves (.getIndexReader searcher))]
      (when-let [^PointValues pv (.getPointValues (.reader ctx) (str "d" snomed/IsA))]
        (.intersect pv visitor)))
    (set ids)))

(defn q-parentOfAny
  "A query for parents (immediate supertypes) of the specified concepts."
  [store ^Collection concept-ids]
  (let [^Collection all-parents (into #{} (mapcat #(store/proximal-parent-ids store %)) concept-ids)]
    (LongPoint/newSetQuery "concept-id" all-parents)))

(defn q-parentOrSelfOf
  "A query for parents (immediate supertypes) of the specified concept including
  the concept itself."
  [store concept-id]
  (let [^Collection parent-ids (conj (store/proximal-parent-ids store concept-id) concept-id)]
    (LongPoint/newSetQuery "concept-id" parent-ids)))

(defn q-parentOrSelfOfAny
  "A query for parents (immediate supertypes) of the specified concepts
  including the concepts themselves."
  [store ^Collection concept-ids]
  (let [^Collection parent-ids (into (set concept-ids) (mapcat #(store/proximal-parent-ids store %)) concept-ids)]
    (LongPoint/newSetQuery "concept-id" parent-ids)))

(defn q-bottomOfSet
  "A query for the subset of concepts that are the lowest, or most specific, 
  within the set such that no concept within that subset subsumes another."
  [store concept-ids]
  (LongPoint/newSetQuery "concept-id" ^Collection (store/leaves store concept-ids)))

(defn q-topOfSet
  "A query for the subset of concepts that are the highest, or more general,
  within the set such that no concept within the subset subsumes another.
  This could have been implemented as 
  ```
  (LongPoint/newSetQuery \"concept-id\" ^Collection (store/top-leaves store concept-ids))
  ```
  but that would be slower than this implementation."
  [^Collection concept-ids]
  (let [q1 (LongPoint/newSetQuery "concept-id" concept-ids)
        q2 (q-descendantOfAny concept-ids)]
    (q-not q1 q2)))

(defn q-memberOf
  "A query for concepts that are referenced by the given reference set."
  [refset-id]
  (LongPoint/newExactQuery "concept-refsets" refset-id))

(defn q-memberOfAny
  "A query for concepts that are referenced by the given reference sets."
  [^Collection refset-ids]
  (LongPoint/newSetQuery "concept-refsets" refset-ids))

(defn q-description-memberOf
  "A query for descriptions that are members of the given reference set."
  [refset-id]
  (LongPoint/newExactQuery "description-refsets" refset-id))

(defn q-description-memberOfAny
  "A query for descriptions that are members of the given reference sets."
  [^Collection refset-ids]
  (LongPoint/newSetQuery "description-refsets" refset-ids))

(defn q-memberOfInstalledReferenceSet
  "A query for concepts that are a member of any reference set."
  [store]
  (LongPoint/newSetQuery "concept-refsets" ^Collection (store/installed-reference-sets store)))

(defn q-any
  "Returns a query that returns 'any' concept."
  []
  (q-descendantOrSelfOf snomed/Root))

(defn q-attribute-descendantOrSelfOf
  "Returns a query constraining to documents with the specified property and value.
  It uses the 'descendantOrSelfOf' constraint."
  [property value]
  (LongPoint/newExactQuery (str property) value))

(defn q-attribute-exactly-equal
  "A query for documents with the property exactly equal to the value.
  Usually, it would be more appropriate to use `q-attribute-descendantOrSelfOf`."
  [property value]
  (LongPoint/newExactQuery (str "d" property) value))

(defn q-attribute-in-set
  [property coll]
  (when-not (zero? (count coll))
    (LongPoint/newSetQuery (str "d" property) ^Collection coll)))

(defn q-count
  "A query for documents with a value of the integer count `field` between
  `minimum` and `maximum`. A document without the field has a count of zero."
  [^String field minimum maximum]
  (cond
    (< maximum minimum)
    (throw (ex-info "Invalid range." {:error :invalid-value :field field :minimum minimum :maximum maximum}))

    (and (pos? minimum) (= minimum maximum))
    (IntPoint/newExactQuery field (int minimum))

    (pos? minimum)
    (IntPoint/newRangeQuery field (int minimum) (int maximum))

    (and (zero? minimum) (zero? maximum))
    (q-not (MatchAllDocsQuery.) (IntPoint/newRangeQuery field 1 Integer/MAX_VALUE))

    (and (zero? minimum) (= Integer/MAX_VALUE maximum))     ;;A cardinality of [0..*] should therefore never be used as this indicates that the given attribute is not being constrained in any way, and is therefore a redundant part of the expression constraint.
    (MatchAllDocsQuery.)

    (and (zero? minimum) (pos? maximum))
    (q-not (MatchAllDocsQuery.) (IntPoint/newRangeQuery field (int (inc maximum)) Integer/MAX_VALUE))))

(defn q-attribute-count
  "A query for documents for a count direct properties (parent relationships) of
  the type specified.
  Parameters
  - property    : concept-id of the attribute
  - minimum     : minimum count
  - maximum     : maximum count (use Integer/MAX_VALUE for half-open range)

  For example, get concepts with 4 or more active ingredients:
  ```
  (q-attribute-count 127489000 4 Integer/MAX_VALUE)
  ```"
  [property minimum maximum]
  (q-count (str "c" property) minimum maximum))

(defn q-relationship-count
  "A query for documents whose concept has between `minimum` and `maximum`
  direct parent relationships of type `property`, a destination counted once
  in each relationship group. Use `Integer/MAX_VALUE` for a half-open range.
  Requires an index with relationship counts; see [[has-relationship-counts?]]."
  [property minimum maximum]
  (q-count (str "g" property) minimum maximum))

(defn has-relationship-counts?
  "Does the index of `searcher` have relationship counts for type `property`?"
  [^IndexSearcher searcher property]
  (let [field (str "g" property)]
    (boolean (some (fn [^LeafReaderContext leaf] (.fieldInfo (.getFieldInfos (.reader leaf)) field))
                   (.leaves (.getIndexReader searcher))))))

(defn q-term [s]
  (make-autocomplete-tokens-query "nterm" s))

(defn q-wildcard [s]
  (WildcardQuery. (Term. "nterm" ^String s)))

(defn q-type [type-id]
  (LongPoint/newExactQuery "type-id" type-id))

(defn q-typeAny
  [^Collection types]
  (LongPoint/newSetQuery "type-id" types))

(defn q-acceptability
  [accept refset-id]
  (case accept
    :preferred-in (LongPoint/newExactQuery "preferred-in" refset-id)
    :acceptable-in (LongPoint/newExactQuery "acceptable-in" refset-id)
    (throw (ex-info (str "unknown acceptability '" accept "'") {:error :invalid-value :accept accept}))))

(defn q-acceptabilityAny
  [accept ^Collection refset-ids]
  (case accept
    :preferred-in (LongPoint/newSetQuery "preferred-in" refset-ids)
    :acceptable-in (LongPoint/newSetQuery "acceptable-in" refset-ids)
    (throw (ex-info (str "unknown acceptability '" accept "'") {:error :invalid-value :accept accept}))))

(defn q-concrete=
  [type-id n]
  (DoubleField/newExactQuery (str "v" type-id) n))

(defn q-concrete>
  [type-id n]
  (DoubleField/newRangeQuery (str "v" type-id) (Math/nextUp (double n)) Double/POSITIVE_INFINITY))

(defn q-concrete>=
  [type-id n]
  (DoubleField/newRangeQuery (str "v" type-id) n Double/POSITIVE_INFINITY))

(defn q-concrete<
  [type-id n]
  (DoubleField/newRangeQuery (str "v" type-id) Double/NEGATIVE_INFINITY (Math/nextDown (double n))))

(defn q-concrete<=
  [type-id n]
  (DoubleField/newRangeQuery (str "v" type-id) Double/NEGATIVE_INFINITY n))

(defn q-concrete!=
  [type-id n]
  (q-or [(q-concrete< type-id n) (q-concrete> type-id n)]))

(defn q-concrete-string=
  "A query for concepts with the string `s` as a concrete value of the
  attribute. A boolean value is indexed as the string \"true\" or \"false\"."
  [type-id s]
  (TermQuery. (Term. (str "v" type-id) ^String s)))

(defn q-concrete-exists
  "A query for concepts with any concrete value of the attribute."
  [type-id]
  (q-or [(TermRangeQuery. (str "v" type-id) nil nil true true)
         (DoubleField/newRangeQuery (str "v" type-id) Double/NEGATIVE_INFINITY Double/POSITIVE_INFINITY)]))

(defn rewrite-query
  "Rewrites a query separating out any top-level 'inclusions' from 'exclusions'.
  Returns a vector of two queries inclusions and the exclusions.
  Exclusions will be rewritten from MUST_NOT to MUST.
  Useful in a situation where exclusions need to be applied independently
  to a substrate and the NOT will be specified in a parent clause."
  [^Query query]
  (if-not (instance? BooleanQuery query)
    (vector query nil)
    (let [clauses (.clauses ^BooleanQuery query)
          incl (seq (filter #(not= (lucene/occur-for-boolean-clause %) BooleanClause$Occur/MUST_NOT) clauses))
          excl (seq (filter #(= (lucene/occur-for-boolean-clause %) BooleanClause$Occur/MUST_NOT) clauses))]
      (vector
        ;; build the inclusive clauses directly into a new query
       (when incl
         (let [builder (BooleanQuery$Builder.)]
           (doseq [^BooleanClause clause incl]
             (.add builder clause))
           (.build builder)))
        ;; extract the exclusive queries from each clause but rewrite
       (when excl
         (let [builder (BooleanQuery$Builder.)]
           (doseq [^BooleanClause clause excl]
             (.add builder (lucene/query-for-boolean-clause clause) BooleanClause$Occur/MUST))
           (.build builder)))))))

(defn test-query [store ^IndexSearcher searcher ^Query q ^long max-hits]
  (when q
    (->> (do-query-for-concept-ids searcher q max-hits)
         (map (partial store/fully-specified-name store))
         (map #(select-keys % [:conceptId :term])))))

(comment
  (build-search-index "snomed.db/store.db" "snomed.db/search.db")
  (def en-GB [999001261000000100])
  (def reader (open-index-reader "snomed.db/search.db"))
  (def searcher (IndexSearcher. reader))
  (do-search searcher {:s "abdom p" :properties {snomed/IsA 404684003}})
  (count (do-search searcher {:properties {snomed/IsA 24700007} :inactive-concepts? true}))
  (do-query-for-results searcher (make-search-query {:properties {snomed/IsA 24700007} :inactive-concepts? true}) en-GB)
  (q-or [(make-search-query {:inactive-concepts? true})])
  (do-query-for-concept-ids searcher (q-or [(make-search-query {:inactive-concepts? true})]))
  (.clauses (make-search-query {:inactive-concepts? true}))
  (do-search searcher {:s "bendroflumethiatide" :fuzzy 3})
  (do-query-for-results searcher (q-attribute-count snomed/HasActiveIngredient 0 0) en-GB))
