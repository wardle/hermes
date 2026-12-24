(ns com.eldrix.hermes.ecl-test
  (:require [clojure.core.async :as a]
            [clojure.set :as set]
            [clojure.spec.alpha :as s]
            [clojure.spec.test.alpha :as stest]
            [clojure.test :refer [deftest is use-fixtures run-tests testing]]
            [clojure.zip :as zip]
            [com.eldrix.hermes.core :as hermes]
            [com.eldrix.hermes.impl.ecl :as ecl]
            [com.eldrix.hermes.impl.search :as search]
            [com.eldrix.hermes.impl.store :as store]
            [com.eldrix.hermes.rf2]
            [com.eldrix.hermes.snomed :as snomed]
            [instaparse.core :as insta]))

(stest/instrument)

(def ^:dynamic *svc* nil)

(defn live-test-fixture [f]
  (binding [*svc* (hermes/open "snomed.db")]
    (f)
    (hermes/close *svc*)))

(use-fixtures :once live-test-fixture)

(def ecl-wildcard-cases
  ;; [pattern input expected-match?]
  [;; basic wildcards
   ["cardi*opathy"       "cardiomyopathy"       true]
   ["cardi*opathy"       "cardiomyopathy extra"  false]
   ["multiple sclero*"   "multiple sclerosis"    true]
   ["multiple sclero*"   "sclerosis multiple"    false]
   ["*sclero*"           "multiple sclerosis"    true]
   ["sclero*"            "multiple sclerosis"    false]
   ["*"                  "anything"              true]
   ;; ? is literal in ECL, not a single-char wildcard
   ["hep?titis"          "hep?titis"             true]
   ["hep?titis"          "hepatitis"             false]
   ;; escape sequences
   ["test\\*"            "test*"                 true]
   ["test\\*"            "testing"               false]
   ["path\\\\name"       "path\\name"            true]
   ["quoted\\\"term"     "quoted\"term"          true]
   ;; regex special characters are literal
   ["test (finding)"     "test (finding)"        true]
   ["test [a]"           "test [a]"              true]
   ["a+b"                "a+b"                   true]
   ["a+b"                "aab"                   false]
   ;; greedy in-order matching: prefix/suffix anchoring with empty between
   ["ab*ab"              "abab"                  true]
   ["ab*ab"              "abXab"                 true]
   ["ab*ab"              "aba"                   false]
   ["a*b*c"              "axbyc"                 true]
   ["a*b*c"              "axyc"                  false]])

(deftest ^:live ecl-wildcard-pattern
  (doseq [[pattern input expected] ecl-wildcard-cases]
    (testing (str "wild:\"" pattern "\" vs \"" input "\"")
      (is (= expected (.matches (.matcher (ecl/ecl-wildcard->pattern pattern) input))))))
  (testing "matching takes time linear in the input, without backtracking"
    (let [pattern (ecl/ecl-wildcard->pattern (str (apply str (repeat 30 "*")) "x"))]
      (is (false? (deref (future (.matches (.matcher pattern (apply str (repeat 100 "a"))))) 1000 :timeout))))))

(def ecl-tests
  [{:ecl "404684003 |Clinical finding|"
    :f   (fn [concept-ids]
           (is (= concept-ids #{404684003})))}
   {:ecl "<  24700007"
    :f   (fn [concept-ids]
           (is (not (concept-ids 24700007)) "descendant of should not include concept itself")
           (is (concept-ids 426373005) "relapsing remitting MS (426373005) should be a type of MS (24700007)"))}
   {:ecl "<<  73211009 |Diabetes mellitus|"
    :f   (fn [concept-ids]
           (is (concept-ids 73211009) "descendent-or-self-of should include concept itself")
           (is (concept-ids 46635009) "type 1 diabetes mellitus (46635009) should be a type of diabetes mellitus (73211009)"))}
   {:ecl "<!  404684003 |Clinical finding|"
    :f   (fn [concept-ids]
           (is (not (concept-ids 404684003)) "'child of' should not include concept itself")
           (is (concept-ids 64572001) "'child of' clinical finding should include 'disease (64572001)")
           (is (not (concept-ids 24700007)) "'child' of' should include only proximal relationships"))}
   {:ecl "    >  40541001 |Acute pulmonary edema|"
    :f   (fn [concept-ids]
           (is (not (concept-ids 40541001)) "'ancestor of' should not include concept itself")
           (is (concept-ids 19829001) "ancestors of acute pulmonary oedema should include 'disorder of lung' (19829001)"))}
   {:ecl "    >!  40541001 |Acute pulmonary edema|"
    :f   (fn [concept-ids]
           (is (not (concept-ids 40541001)) "'parent of' should not include concept itself")
           (is (concept-ids 19242006) "pulmonary oedema should be a proximal parent of acute pulmonary oedema")
           (is (not (concept-ids 19829001)) "(proximal) parent of acute pulmonary oedema should not include 'disorder of lung' (19829001)"))}
   {:ecl "24700007 |Multiple sclerosis| AND ^  723264001 |Lateralizable body structure reference set|"
    :f   (fn [concept-ids]
           (is (empty? concept-ids) "multiple sclerosis should not be in lateralizable body structure refset"))}
   {:ecl "(24136001 |Hip joint| OR 53120007|Arm|) AND ^  723264001 |Lateralizable body structure reference set|"
    :f   (fn [concept-ids]
           (is (= concept-ids #{24136001 53120007}) "both 'hip joint' and 'arm' should be in lateralizable body structure refset"))}
   {:ecl "<  19829001 |Disorder of lung| :\n         116676008 |Associated morphology|  =  79654002 |Edema|"
    :f   (fn [concept-ids]
           (let [morphologies (->> concept-ids
                                   (map #(hermes/parent-relationships-of-type *svc* % snomed/AssociatedMorphology))
                                   (map set))]
             (is (every? true? (map #(contains? % 79654002) morphologies))) ;; all must have EXACTLY oedema as morphology
             (is (every? false? (map #(contains? % 85628007) morphologies)))))} ;; and *not* a subtype of oedema such as chronic oedema
   {:ecl "<  19829001 |Disorder of lung| :\n         116676008 |Associated morphology|  = <<  79654002 |Edema|"
    :f   (fn [concept-ids]
           (is (concept-ids 40541001)))}          ;; acute pulmonary oedema has morphology 'acute oedema' and should be included via this expression
   {:ecl "<  404684003 |Clinical finding| :\n         363698007 |Finding site|  = <<  39057004 |Pulmonary valve structure| , \n         116676008 |Associated morphology|  = <<  415582006 |Stenosis|"
    :as  :extended-concept
    :f   (fn [ec]
           (is (store/is-a? nil ec 404684003))              ;; are all a clinical finding?
           (is (store/has-property? nil ec 363698007 39057004)) ;; are all affecting the pulmonary value?
           (is (store/has-property? nil ec 116676008 415582006)))} ;; are all a stenosis?
   {:ecl " * :  246075003 |Causative agent|  =  387517004 |Paracetamol|"
    :as  :extended-concept
    :f   (fn [ec] (is (store/has-property? nil ec 246075003 387517004)))}

   ;; attribute groups
   {:ecl "<  404684003 |Clinical finding| :
           {  363698007 |Finding site|  = <<  39057004 |Pulmonary valve structure| ,
              116676008 |Associated morphology|  = <<  415582006 |Stenosis| },
           {  363698007 |Finding site|  = <<  53085002 |Right ventricular structure| ,
              116676008 |Associated morphology|  = <<  56246009 |Hypertrophy| }"
    :f   (fn [concept-ids]
           (is (concept-ids 86299006)))}          ;; this should find tetralogy of Fallot

   ;; attribute constraint operators
   {:ecl "  <<  404684003 |Clinical finding| :\n        <<  47429007 |Associated with|  = <<  267038008 |Edema|"
    :as  :extended-concept
    :f   (fn [{prels :parentRelationships :as ec}]
           (testing (get-in ec [:concept :id])
             (is (contains? (get prels snomed/IsA) 404684003))
             (let [vs (reduce (fn [_ v] (when-let [result (get prels v)] (reduced result))) nil (hermes/all-children *svc* 47429007))]
               (is (contains? vs 267038008)))))}

   {:ecl "<<  404684003 |Clinical finding| :\n        >>  246075003 |Causative agent|  = <<  267038008 |Edema|"
    :as :extended-concept
    :f (fn [{prels :parentRelationships :as ec}]
         (testing (get-in ec [:concept :id])
           (is (contains? (get prels snomed/IsA) 404684003))
           (let [vs (reduce (fn [_ v] (when-let [result (get prels v)] (reduced result))) nil (hermes/all-parents *svc* 246075003))]
             (is (contains? vs 267038008)))))}

   ;; products with one, two, three active ingredients
   {:ecl "<  373873005 |Pharmaceutical / biologic product| :\n        [1..3]  127489000 |Has active ingredient|  = <  105590001 |Substance|"}

   ;; products with exactly one active ingredient
   {:ecl "   <  373873005 |Pharmaceutical / biologic product| :\n        [1..1]  127489000 |Has active ingredient|  = <  105590001 |Substance|"}

   ;; compound expression constraints
   {:ecl " <  19829001 |Disorder of lung|  AND <  301867009 |Edema of trunk|"}
   {:ecl "<  19829001 |Disorder of lung|  OR <  301867009 |Edema of trunk|"}
   {:ecl "  <  19829001 |Disorder of lung|  AND ^  700043003 |Example problem list concepts reference set|"}

   ;; these two are equivalent expressions
   {:ecl "  <  404684003 |Clinical finding| :\n          363698007 |Finding site|  = <<  39057004 |Pulmonary valve structure| ,\n          116676008 |Associated morphology|  = <<  415582006 |Stenosis|"}
   {:ecl " <  404684003 |Clinical finding| :\n          363698007 |Finding site|  = <<  39057004 |Pulmonary valve structure|  AND\n          116676008 |Associated morphology|  = <<  415582006 |Stenosis|"}
   {:ecl "  <  404684003 |Clinical finding| :\n          116676008 |Associated morphology|  = <<  55641003 |Infarct|  OR\n          42752001 |Due to|  = <<  22298006 |Myocardial infarction|"
    :f   (fn [concept-ids]
           (is (= concept-ids
                  (into (hermes/ecl->concept-ids *svc* "< 404684003: 116676008 = << 55641003")
                        (hermes/ecl->concept-ids *svc* "< 404684003: 42752001 = << 22298006")))
               "Attribute disjunction should be the union of its operands"))}
   {:ecl "  <  404684003 |Clinical finding| :\n          363698007 |Finding site|  = <<  39057004 |Pulmonary valve structure|  AND\n          116676008 |Associated morphology|  = <<  415582006 |Stenosis|  AND\n          42752001 |Due to|  = <<  445238008 |Malignant carcinoid tumor|"}
   {:ecl "   <  404684003 |Clinical finding|  :\n         ( 363698007 |Finding site|  = <<  39057004 |Pulmonary valve structure|  AND\n           116676008 |Associated morphology|  = <<  415582006 |Stenosis| ) OR\n           42752001 |Due to|  = <<  445238008 |Malignant carcinoid tumor|"}
   {:ecl "   <  404684003 |Clinical finding| :\n         { 363698007 |Finding site|  = <<  39057004 |Pulmonary valve structure| ,\n           116676008 |Associated morphology|  = <<  415582006 |Stenosis| } OR\n         { 363698007 |Finding site|  = <<  53085002 |Right ventricular structure| ,\n           116676008 |Associated morphology|  = <<  56246009 |Hypertrophy| }"}
   {:ecl "   <<  19829001 |Disorder of lung|  MINUS <<  301867009 |Edema of trunk|"}
   {:ecl " <<  19829001 |Disorder of lung|  MINUS <<  301867009 |Edema of trunk|"}
   {:ecl "<  404684003 |Clinical finding| :  116676008 |Associated morphology|  =\n         ((<<  56208002 |Ulcer|  AND <<  50960005 |Hemorrhage| ) MINUS <<  26036001 |Obstruction| )"}
   {:ecl "< 27658006 |Amoxicillin-containing product| : << 127489000 |Has active ingredient| != << 372687004 |Amoxicillin|"
    :f   (fn [concept-ids]
           (is (seq concept-ids) "Ungrouped != should return products with non-amoxicillin ingredients"))}

   ;; grouped concrete != — no single group has amoxicillin AND strength != 875
   {:ecl "< 27658006: { << 127489000 = << 372687004, 1142135004 != #875 }"
    :f   (fn [concept-ids]
           (is (not (concept-ids 392259005))))}
   ;; grouped concrete != — group 1 has amoxicillin with strength 875 != 125
   {:ecl "< 27658006: { << 127489000 = << 372687004, 1142135004 != #125 }"
    :f   (fn [concept-ids]
           (is (concept-ids 392259005)))}
   ;; standalone grouped != — group 2 has clavulanate, not a subtype of amoxicillin
   {:ecl "< 27658006: { << 127489000 != << 372687004 |Amoxicillin| }"
    :f   (fn [concept-ids]
           (is (concept-ids 392259005)))}

   ;; child-or-self-of and parent-or-self-of operators
   {:ecl "<<! 404684003"
    :f   (fn [concept-ids]
           (is (concept-ids 404684003) "childOrSelfOf should include the concept itself")
           (is (concept-ids 64572001) "childOrSelfOf clinical finding should include 'disease'")
           (is (not (concept-ids 24700007)) "childOrSelfOf should not include grandchildren"))}
   {:ecl "<! 404684003"
    :f   (fn [concept-ids]
           (is (not (concept-ids 404684003)) "childOf should not include the concept itself"))}
   {:ecl ">>! 40541001"
    :f   (fn [concept-ids]
           (is (concept-ids 40541001) "parentOrSelfOf should include the concept itself")
           (is (concept-ids 19242006) "parentOrSelfOf acute pulmonary oedema should include pulmonary oedema")
           (is (not (concept-ids 19829001)) "parentOrSelfOf should not include non-proximal ancestors"))}
   {:ecl ">! 40541001"
    :f   (fn [concept-ids]
           (is (not (concept-ids 40541001)) "parentOf should not include the concept itself"))}

   ;; concept active filter
   {:ecl "<< 24700007 {{ C active = true }}"
    :f   (fn [concept-ids]
           (is (seq concept-ids) "Should find active descendants of multiple sclerosis")
           (is (concept-ids 24700007) "Should include multiple sclerosis itself"))}
   {:ecl "<< 24700007 {{ C active = false }}"
    :f   (fn [concept-ids]
           (is (empty? concept-ids) "All subtypes of multiple sclerosis should be active"))}

   ;; description type filter
   {:ecl "24700007 {{ type = fsn }}"
    :f   (fn [concept-ids] (is (concept-ids 24700007) "Multiple sclerosis should be found via its FSN"))}
   {:ecl "24700007 {{ type = syn }}"
    :f   (fn [concept-ids] (is (concept-ids 24700007) "Multiple sclerosis should be found via its synonyms"))}

   ;; description active filter
   {:ecl "24700007 {{ D active = true }}"
    :f   (fn [concept-ids] (is (concept-ids 24700007) "Multiple sclerosis should have active descriptions"))}
   {:ecl "24700007 {{ D active = 1 }}"
    :f   (fn [concept-ids] (is (concept-ids 24700007) "active = 1 should be equivalent to active = true"))}

   ;; ancestorOrSelfOf standalone (>> conceptId)
   {:ecl ">> 40541001 |Acute pulmonary edema|"
    :f   (fn [concept-ids]
           (is (concept-ids 40541001) "ancestorOrSelfOf should include the concept itself")
           (is (concept-ids 19829001) "ancestorOrSelfOf should include 'disorder of lung'")
           (is (concept-ids 138875005) "ancestorOrSelfOf should include root concept"))}

   ;; wildcard with a constraint operator, each narrowed to one concept:
   ;; 138875005 |SNOMED CT Concept| has no ancestors, 24700007 |Multiple sclerosis|
   ;; has ancestors and subtypes, and 426373005 has no subtypes
   {:ecl "24700007 AND *" :expected #{24700007}}
   {:ecl "24700007 AND << *" :expected #{24700007}}
   {:ecl "24700007 AND < *" :expected #{24700007}}
   {:ecl "138875005 AND < *" :expected #{}}
   {:ecl "138875005 AND << *" :expected #{138875005}}
   {:ecl "24700007 AND <! *" :expected #{24700007}}
   {:ecl "138875005 AND <! *" :expected #{}}
   {:ecl "24700007 AND >> *" :expected #{24700007}}
   {:ecl "24700007 AND > *" :expected #{24700007}}
   {:ecl "426373005 AND > *" :expected #{}}
   {:ecl "138875005 AND !!> *" :expected #{138875005}}
   {:ecl "24700007 AND !!> *" :expected #{}}
   {:ecl "426373005 AND !!< *" :expected #{426373005}}
   {:ecl "24700007 AND !!< *" :expected #{}}

   ;; member of with nested expression constraint
   {:ecl "^ (<< 723264001 |Lateralizable body structure reference set|)"
    :f   (fn [concept-ids]
           (is (concept-ids 24136001) "memberOf with expression should find hip joint")
           (is (concept-ids 53120007) "memberOf with expression should find arm"))}

   ;; ECL comments
   {:ecl "/* a comment */ < 24700007 |Multiple sclerosis|"
    :f   (fn [concept-ids]
           (is (not (concept-ids 24700007)) "comment should not affect parsing; < should exclude self")
           (is (concept-ids 426373005) "should find relapsing remitting MS despite comment"))}

   ;; reverse flag — use small hierarchy to avoid materialising all concepts
   {:ecl "<< 372687004 |Amoxicillin| : R 127489000 |Has active ingredient| = << 763158003 |Medicinal product|"
    :f   (fn [concept-ids]
           (is (concept-ids 372687004) "amoxicillin should be an active ingredient of some medicinal product"))}

   ;; nested expression constraint — use small hierarchy to avoid materialising all clinical findings
   {:ecl "< (<< 24700007 |Multiple sclerosis|)"
    :f   (fn [concept-ids]
           (is (seq concept-ids) "nested expression should return results")
           (is (not (concept-ids 24700007)) "outer < should exclude MS itself"))}

   ;; wildcard term filter — spec requires matching full description string
   {:ecl "<< 24700007 {{ D term = wild:\"multiple sclerosis\" }}"
    :f   (fn [concept-ids]
           (is (concept-ids 24700007) "wild without * should match the full description term"))}
   {:ecl "<< 24700007 {{ D term = wild:\"multiple sclero*\" }}"
    :f   (fn [concept-ids]
           (is (concept-ids 24700007) "multi-word wildcard should match 'Multiple sclerosis'"))}
   {:ecl "<< 24700007 {{ D term = wild:\"*sclero*\" }}"
    :f   (fn [concept-ids]
           (is (concept-ids 24700007) "leading * should permit substring matching across the whole term"))}
   {:ecl "<< 24700007 {{ D term = wild:\"sclero*\" }}"
    :f   (fn [concept-ids]
           (is (not (concept-ids 24700007)) "wild without a leading * should not match mid-term text"))}

   ;; wildcard term filter — same-description semantics
   {:ecl "24700007 {{ D term = wild:\"multiple sclerosis (disorder)\", type = fsn }}"
    :f   (fn [concept-ids]
           (is (concept-ids 24700007) "FSN wildcard should match when the same description is an FSN"))}
   {:ecl "24700007 {{ D term = wild:\"multiple sclerosis (disorder)\", type = syn }}"
    :f   (fn [concept-ids]
           (is (not (concept-ids 24700007)) "synonym type filter must not match via a different description"))}

   ;; wildcard attribute name `* = V` — projected via child-relationships index,
   ;; not as an OR over every attribute concept id.
   {:ecl "<< 19829001 |Disorder of lung| : * = 79654002 |Edema morphology|"
    :f   (fn [concept-ids]
           (is (seq concept-ids) "wildcard attribute should find at least one disorder-of-lung concept with edema as a value"))}
   {:ecl "< 19829001 |Disorder of lung| : * = << 79654002 |Edema morphology|"
    :f   (fn [concept-ids]
           (is (seq concept-ids) "wildcard attribute with a hierarchy value should return results"))}
   {:ecl "< 19829001 |Disorder of lung| : * = (79654002 |Edema morphology| OR 85628007 |Chronic edema|)"
    :f   (fn [concept-ids]
           (is (seq concept-ids) "wildcard attribute with a disjunction value should return results"))}
   {:ecl "< 19829001 |Disorder of lung| : * = 100000102"
    :f   (fn [concept-ids]
           (is (empty? concept-ids) "wildcard attribute with a non-existent value should return no results"))}

   ;; an attribute beneath 246061005 |Attribute| that no relationship uses is valid and matches nothing
   {:ecl "< 24700007 : 367565008 = 79654002" :expected #{}}
   {:ecl "< 24700007 : { 367565008 = 79654002 }" :expected #{}}
   {:ecl "< 404684003 : 408739003 = *" :expected #{}}

   ;; a string or boolean value does not equal a numeric value
   {:ecl "< 763158003: 1142135004 = \"250\"" :expected #{}}
   {:ecl "< 763158003: 1142135004 = wild:\"2*\"" :expected #{}}
   {:ecl "< 763158003: 1142135004 = true" :expected #{}}
   {:ecl "< 763158003: 1142135004 = (\"250\" wild:\"2*\")" :expected #{}}
   {:ecl "< 763158003: { 1142135004 = (\"250\" wild:\"2*\") }" :expected #{}}
   {:ecl "< 763158003: { 1142135004 = \"250\" }" :expected #{}}
   {:ecl "< 763158003: { 1142135004 = wild:\"2*\" }" :expected #{}}
   {:ecl "< 763158003: { 1142135004 = true }" :expected #{}}

   ;; child and parent operators on a nested expression
   {:ecl "426373005 AND <! (24700007 OR 19242006)" :expected #{426373005}}
   {:ecl "24700007 AND <! (24700007 OR 19242006)" :expected #{}}
   {:ecl "24700007 AND <<! (24700007 OR 19242006)" :expected #{24700007}}
   {:ecl "24700007 AND >! (426373005 OR 40541001)" :expected #{24700007}}
   {:ecl "19829001 AND >! (426373005 OR 40541001)" :expected #{}} ;; disorder of lung is an ancestor, not a parent
   {:ecl "19829001 AND > (426373005 OR 40541001)" :expected #{19829001}}
   {:ecl "426373005 AND >>! (426373005 OR 40541001)" :expected #{426373005}}

   ;; constraint operators before memberOf: 24136001 |Hip joint| is a member of
   ;; 723264001 |Lateralizable body structure reference set|, as are two of its
   ;; parents and some of its children; 138875005 |SNOMED CT Concept| is not a member
   {:ecl "24136001 AND < ^ 723264001" :expected #{24136001}}
   {:ecl "24136001 AND << ^ 723264001" :expected #{24136001}}
   {:ecl "24136001 AND <! ^ 723264001" :expected #{24136001}}
   {:ecl "24136001 AND <<! ^ 723264001" :expected #{24136001}}
   {:ecl "24136001 AND >! ^ 723264001" :expected #{24136001}}
   {:ecl "24136001 AND >>! ^ 723264001" :expected #{24136001}}
   {:ecl "24136001 AND >> ^ 723264001" :expected #{24136001}}
   {:ecl "24136001 AND !!> ^ 723264001" :expected #{}}
   {:ecl "24136001 AND !!< ^ 723264001" :expected #{}}
   {:ecl "138875005 AND ^ 723264001" :expected #{}}
   {:ecl "138875005 AND > ^ 723264001" :expected #{138875005}}
   {:ecl "138875005 AND >> ^ 723264001" :expected #{138875005}}
   {:ecl "138875005 AND >! ^ 723264001" :expected #{}}

   ;; refsetContainingAny
   {:ecl "^R 24136001 |Hip joint|"
    :f   (fn [concept-ids] (is (concept-ids 723264001) "hip joint is in the lateralizable body structure reference set"))}
   {:ecl "^R (24136001 |Hip joint| OR 24700007 |Multiple sclerosis|)"
    :f   (fn [concept-ids] (is (concept-ids 723264001) "^R gives the reference sets with any of the concepts"))}

   ;; member filters: 67415000 |Hay asthma| is inactive and SAME AS 233683003;
   ;; 187687003 is inactive and SAME AS 195967001 |Asthma|
   {:ecl "^ 900000000000527005 {{ M referencedComponentId = 67415000 }}" :expected #{67415000}}
   {:ecl "(187687003 OR 67415000) AND ^ 900000000000527005 {{ M targetComponentId = 195967001 }}" :expected #{187687003}}
   {:ecl "(187687003 OR 67415000) AND ^ 900000000000527005 {{ M targetComponentId = (195967001 OR 233683003) }}" :expected #{187687003 67415000}}
   {:ecl "(187687003 OR 67415000) AND ^ 900000000000527005 {{ M targetComponentId != 195967001 }}" :expected #{67415000}}
   {:ecl "^ 900000000000527005 {{ M targetComponentId != 195967001, referencedComponentId = 67415000 }}" :expected #{67415000}}
   {:ecl "24136001 AND ^ 723264001 {{ M active = true }}" :expected #{24136001}}
   {:ecl "24136001 AND ^ 723264001 {{ M active = 1 }}" :expected #{24136001}}
   {:ecl "24136001 AND ^ 723264001 {{ M active = false }}" :expected #{}}
   {:ecl "24136001 AND ^ 723264001 {{ M active = * }}" :expected #{24136001}}

   ;; history supplement with a subset: 187687003 is SAME AS, and 233684009
   ;; REPLACED BY, 195967001 |Asthma|
   {:ecl "(187687003 OR 233684009) AND (195967001 {{ + HISTORY (900000000000527005 |SAME AS|) }})" :expected #{187687003}}
   {:ecl "(187687003 OR 233684009) AND (195967001 {{ + HISTORY (900000000000526001 |REPLACED BY|) }})" :expected #{233684009}}
   {:ecl "(187687003 OR 233684009) AND (195967001 {{ + HISTORY (900000000000527005 OR 900000000000526001) }})" :expected #{187687003 233684009}}

   ;; more than one filter constraint: the active descriptions of 24700007 are
   ;; "Multiple sclerosis", "Multiple sclerosis (disorder)", "Disseminated sclerosis",
   ;; "MS - Multiple sclerosis" and "DS - Disseminated sclerosis"
   {:ecl "24700007 {{ D term = \"disseminated\" }} {{ D term = \"multiple\" }}" :expected #{24700007}} ;; a different description for each
   {:ecl "24700007 {{ D term = \"disseminated\", term = \"multiple\" }}" :expected #{}} ;; no one description has both
   {:ecl "24700007 {{ D term = \"disseminated\" }} {{ C active = true }}" :expected #{24700007}}
   {:ecl "24700007 {{ D term = \"disseminated\" }} {{ C active = false }}" :expected #{}}
   {:ecl "(24700007 OR 19242006) {{ D term = \"oedema\" }}" :expected #{19242006}}
   {:ecl "(24700007 {{ D term = \"disseminated\" }}) AND (24700007 {{ D term = \"oedema\" }})" :expected #{}}
   {:ecl "(24700007 {{ D term = \"disseminated\" }}) OR (19242006 {{ D term = \"oedema\" }})" :expected #{24700007 19242006}}
   {:ecl "(24700007 OR 19242006) MINUS (* {{ D term = \"oedema\" }})" :expected #{24700007}}

   ;; term != a set, and the definition type
   {:ecl "24700007 {{ D term = \"disseminated\", term != (\"xyz\" \"abc\") }}" :expected #{24700007}}
   {:ecl "24700007 {{ D term = \"disseminated\", term != (\"xyz\" \"disseminated\") }}" :expected #{}}
   {:ecl "24700007 {{ D type = def }}" :error :not-supported} ;; text definitions are not imported
   {:ecl "24700007 {{ D type = (syn def) }}" :error :not-supported}
   {:ecl "24700007 {{ D typeId = 900000000000550004 }}" :error :not-supported}
   {:ecl "24700007 {{ D type != def }}" :expected #{24700007}}

   ;; dialect sets: "Pulmonary oedema" is preferred in en-gb and is not in en-us
   {:ecl "19242006 {{ D term = \"oedema\", dialect = (en-us) }}" :expected #{}}
   {:ecl "19242006 {{ D term = \"oedema\", dialect = (en-us en-gb) }}" :expected #{19242006}}
   {:ecl "19242006 {{ D term = \"oedema\", dialect = (en-us en-gb) (prefer) }}" :expected #{19242006}}
   {:ecl "19242006 {{ D term = \"oedema\", dialect = (en-us en-gb) (accept) }}" :expected #{}}
   {:ecl "19242006 {{ D term = \"oedema\", dialect = (en-us (accept) en-gb (prefer)) }}" :expected #{19242006}}
   {:ecl "19242006 {{ D term = \"oedema\", dialect = (en-us (prefer) en-gb (accept)) }}" :expected #{}}
   {:ecl "19242006 {{ D term = \"oedema\", dialect = (en-us en-gb (accept)) (prefer) }}" :expected #{}} ;; an acceptability in the set overrides that of the filter
   {:ecl "19242006 {{ D term = \"oedema\", dialectId = (900000000000509007 900000000000508004) }}" :expected #{19242006}}
   {:ecl "19242006 {{ D term = \"oedema\", dialectId = (900000000000509007 (900000000000548007) 900000000000508004 (900000000000549004)) }}" :expected #{}}

   ;; moduleId: description 41398015 of 24700007 is in the core module
   {:ecl "24700007 {{ D moduleId = 900000000000207008 }}" :expected #{24700007}}
   {:ecl "24700007 {{ D moduleId = (900000000000012004 900000000000207008) }}" :expected #{24700007}}
   {:ecl "24700007 {{ D moduleId = 900000000000012004 }}" :expected #{}}
   {:ecl "24700007 {{ D id = 41398015, moduleId != 900000000000207008 }}" :expected #{}}
   {:ecl "24700007 {{ D moduleId != 900000000000012004 }}" :expected #{24700007}}
   ;; id (first is an official example)
   {:ecl "< 131148009 |Bleeding| {{ D id = 670169018 }}" :expected #{277165004}}
   {:ecl "* {{ D id = (670169018 41398015) }}" :expected #{277165004 24700007}}
   {:ecl "24700007 {{ D term = \"disseminated\", id != 1223979019 }}" :expected #{24700007}}
   {:ecl "24700007 {{ D term = \"disseminated\", id != (1223979019 1223981017) }}" :expected #{}}
   ;; id of an inactive description
   {:ecl "24700007 {{ D id = 41399011 }}" :expected #{}}
   {:ecl "24700007 {{ D id = 41399011, active = 0 }}" :expected #{24700007}}
   ;; either acceptability: "Disseminated sclerosis" is acceptable, not preferred, in en-us
   {:ecl "24700007 {{ D term = \"disseminated\", dialect = en-us (prefer) }}" :expected #{}}
   {:ecl "24700007 {{ D term = \"disseminated\", dialect = en-us (prefer accept) }}" :expected #{24700007}}
   {:ecl "24700007 {{ D term = \"disseminated\", dialect = (en-us (prefer accept)) }}" :expected #{24700007}}
   {:ecl "24700007 {{ D term = \"disseminated\", dialect = en-us (900000000000548007 900000000000549004) }}" :expected #{24700007}}
   {:ecl "24700007 {{ D term = \"disseminated\", dialect != en-us (prefer accept) }}" :expected #{}}
   ;; dialect !=
   {:ecl "24700007 {{ D id = 41398015, dialect != en-us }}" :expected #{}}
   {:ecl "24700007 {{ D term = \"disseminated\", dialect != en-us (prefer) }}" :expected #{24700007}}
   {:ecl "24700007 {{ D term = \"disseminated\", dialect != en-us (accept) }}" :expected #{}}
   {:ecl "24700007 {{ D term = \"disseminated\", dialectId != (900000000000509007 (prefer) 900000000000508004 (accept)) }}" :expected #{}}
   {:ecl "24700007 {{ D term = \"disseminated\", dialectId != 900000000000509007 (prefer) }}" :expected #{24700007}}
   {:ecl "19242006 {{ D term = \"oedema\", dialectId != 900000000000509007 }}" :expected #{19242006}}
   {:ecl "19242006 {{ D term = \"oedema\", dialectId != (900000000000509007 900000000000508004) }}" :expected #{}}
   ;; a dialect set does not take the dialects of a later filter
   {:ecl "19242006 {{ D term = \"oedema\", dialect = (en-us) }} {{ D dialect = en-gb }}" :expected #{}}

   ;; --- :invalid-code (Verhoeff failure on a concept reference) ---
   {:ecl "< 99999999" :error :invalid-code}

   ;; --- :syntax-error (instaparse failure) ---
   {:ecl "<<< 73211009" :error :syntax-error}

   ;; --- :invalid-value (cardinality range max < min) ---
   {:ecl "< 373873005 : [5..2] 127489000 = << 105590001" :error :invalid-value}

   ;; --- :not-found (unknown dialect alias — single, exercises
   ;;     parse-dialect-alias-filter validation) ---
   {:ecl "<< 24700007 {{ term = \"x\", dialect = en-zzzz }}" :error :not-found}
   ;; --- :not-found (unknown dialect alias inside a set — exercises
   ;;     parse-dialect-set validation) ---
   {:ecl "<< 24700007 {{ term = \"x\", dialect = ( en-zzzz ) }}" :error :not-found}

   ;; --- :not-supported (existing pending/unsupported features) ---
   ;; concept filter: definitionStatus (from snomed.org/ecl section 6.9)
   {:ecl "< 56265001 |Heart disease| {{ C definitionStatus = primitive }}" :error :not-supported}
   {:ecl "< 56265001 |Heart disease| {{ C definitionStatus = defined }}" :error :not-supported}
   {:ecl "< 56265001 |Heart disease| {{ C definitionStatusId = 900000000000074008 }}" :error :not-supported}
   ;; concept filter: moduleId (from snomed.org/ecl section 6.9)
   {:ecl "< 195967001 |Asthma| {{ C moduleId = 900000000000207008 |SNOMED CT core module| }}" :error :not-supported}
   ;; concept filter: effectiveTime (from snomed.org/ecl section 6.9)
   {:ecl "< 125605004 |Fracture of bone| {{ C effectiveTime >= \"20190731\" }}" :error :not-supported}
   {:ecl "< 125605004 |Fracture of bone| {{ C effectiveTime <= \"20190731\" }}" :error :not-supported}
   ;; description filter: effectiveTime (from snomed.org/ecl section 6.8)
   {:ecl "< 125605004 |Fracture of bone| {{ D effectiveTime >= \"20190731\" }}" :error :not-supported}
   ;; description filter: id must be a description identifier
   {:ecl "< 131148009 |Bleeding| {{ D id = 24700007 }}" :error :invalid-code}
   ;; language filters (official examples 8.2.1 and 8.2.2)
   {:ecl "< 64572001 |Disease| {{ term = \"hjärt\", language = sv }}" :error :not-supported}
   {:ecl "< 64572001 |Disease| {{ term = \"hjärt\", language = sv }} {{ term = \"heart\", language = en }}" :error :not-supported}
   {:ecl "< 373873005 |pharmaceutical / biologic product| : 111115 |trade name| = \"PANADOL\"" :error :invalid-code}
   ;; cardinality + reverse flag (from snomed.org/ecl section 6.3)
   {:ecl "< 105590001 |Substance| : [3..3] R 127489000 |Has active ingredient| = *" :error :not-supported}
   ;; reverse flag with a concrete value — the reverse selects a source concept, and a value is not a concept
   {:ecl "< 763158003 : R 1142135004 = #250" :error :not-supported}
   ;; reverse flag inside an attribute group — cannot be faithfully represented
   {:ecl "<< 27658006 : { R 116676008 = 79654002 }" :error :not-supported}
   ;; refset field selection (from snomed.org/ecl section 6.6)
   {:ecl " ^ [targetComponentId]  900000000000527005 |SAME AS association reference set|  {{ M referencedComponentId =  67415000 |Hay asthma|  }}" :error :not-supported}
   {:ecl "< 373873005 |Pharmaceutical / biologic product| : 859999999102 |Is in national benefit scheme| = TRUE" :error :invalid-value}
   ;; [0..0] cardinality with != (requires universal quantification, from snomed.org/ecl section 6.5)
   {:ecl "< 404684003 |Clinical finding| : [0..0] 116676008 |Associated morphology| != << 26036001 |Obstruction|" :error :not-supported}
   ;; alt identifiers (from snomed.org/ecl section 6.1)
   {:ecl "LOINC#54486-6" :error :not-supported}
   ;; member filter without memberOf — there are no members to filter
   {:ecl "( ^ 900000000000527005 |SAME AS association reference set| OR ^ 900000000000526001 |REPLACED BY association reference set| ) {{ M effectiveTime >= \"20250101\" }}" :error :invalid-value}
   ;; memberOf on a reference set whose members are descriptions (from snomed.org/ecl section 6.1)
   {:ecl "^ 900000000000509007 |US English|" :error :not-supported}
   ;; conjunction and disjunction in a refinement need brackets (from snomed.org/ecl section 6.4)
   {:ecl "< 404684003 : 363698007 = << 39057004 AND 116676008 = << 415582006 OR 42752001 = << 445238008" :error :syntax-error}
   {:ecl "< 404684003 : 363698007 = << 39057004 OR 116676008 = << 415582006 AND 42752001 = << 445238008" :error :syntax-error}

   ;; wildcard attribute name: unsupported combinations
   {:ecl "< 19829001 : * = *" :error :not-supported}                ;; matches every concept with any attribute
   {:ecl "< 27658006 : * != << 372687004" :error :not-supported}     ;; would require iterating every concept
   {:ecl "< 27658006 : { * != << 372687004 }" :error :not-supported}
   {:ecl "< 19829001 : [1..*] * = 79654002" :error :not-supported}   ;; with cardinality
   {:ecl "< 19829001 : R * = 79654002" :error :not-supported}        ;; with the reverse flag
   {:ecl "< 763158003 : * > #100" :error :not-supported}             ;; with a numeric comparison
   {:ecl "< 763158003 : * = #250" :error :not-supported}
   ;; an attribute name outside 246061005 |Attribute|
   {:ecl "< 24700007 : 404684003 = 79654002" :error :invalid-value}
   ;; a concrete comparison against 116676008 |Associated morphology|, which is not a
   ;; descendant of 762706009 |Concept model data attribute|
   {:ecl "< 763158003 : 116676008 > #100" :error :invalid-value}
   ;; an attribute name that resolves to no concept
   {:ecl "< 24700007 : 100000102 = 79654002" :error :invalid-value}
   ;; `<< 408739003` resolves to over a thousand types, exceeding Lucene's
   ;; maxClauseCount: an ECL error, not a raw Lucene TooManyClauses
   {:ecl "< 404684003 : << 408739003 = *" :error :not-supported}
   {:ecl "< 404684003 : << 408739003 = 79654002" :error :not-supported}
   {:ecl "< 404684003 : { << 408739003 = * }" :error :not-supported}
   ;; `wild:"*"` needs a focus that narrows the descriptions to scan
   {:ecl "* {{ D term = wild:\"*\" }}" :error :invalid-value}
   {:ecl "<< * {{ D term = wild:\"*\" }}" :error :invalid-value}
   {:ecl "24700007 {{ D term = wild:\"*\" }}" :expected #{24700007}}

   ;; examples from the ECL specification that are not rows above
   ;; ECL specification 6.1: simple expression constraints
   ;; 700043003 is an example reference set and has no members
   {:ecl "^ 700043003 |Example problem list concepts reference set|"}
   {:ecl "^ [referencedComponentId] 700043003 |Example problem list concepts reference set|" :error :not-supported}
   {:ecl "^ [targetComponentId] 734138000 |Anatomy structure and entire association reference set|" :error :not-supported}
   {:ecl "^ [referencedComponentId, mapTarget] 816210007 |SNOMED CT to MedDRA simple map reference set|" :error :not-supported}
   {:ecl "^[*] 447562003 |ICD-10 complex map reference set|" :error :not-supported}

   ;; as printed in the specification; the grammar puts the quotes around the whole identifier
   {:ecl "LOINC#\"54486-6\"" :error :syntax-error}

   ;; ECL specification 6.2: refinements
   {:ecl "<< 404684003 |Clinical finding| : >>42752001 |Due to| = << 267038008 |Edema|"
    :f   (fn [ids] (is (ids 21263006)) (is (not (ids 24700007))))}
   {:ecl "< 763158003 |Medicinal product (product)| : 411116001 |Has manufactured dose form (attribute)| = << 385268001 |Oral dose form (dose form)| , { << 127489000 |Has active ingredient (attribute)| = << 372687004 |Amoxicillin (substance)| , 1142135004 |Has presentation strength numerator value (attribute)| >= #250, 732945000 |Has presentation strength numerator unit (attribute)| = 258684004 |milligram (qualifier value)| }"
    :f   (fn [ids] (is (ids 323509004)) (is (ids 392259005)) (is (not (ids 27658006))))}
   {:ecl "< 763158003 |Medicinal product (product)| : 411116001 |Has manufactured dose form (attribute)| = << 385268001 |Oral dose form (dose form)| , { << 127489000 |Has active ingredient (attribute)| = << 372687004 |Amoxicillin (substance)| , 1142135004 |Has presentation strength numerator value (attribute)| >= #250, 1142135004 |Has presentation strength numerator value (attribute)| <= #800, 732945000 |Has presentation strength numerator unit (attribute)| = 258684004 |milligram (qualifier value)| }"
    :f   (fn [ids] (is (ids 323510009)) (is (not (ids 392259005))))}
   {:ecl "< 373873005 |Pharmaceutical / biologic product| : 3460481009 |Has product name| = \"PANADOL\"" :error :invalid-value}
   {:ecl "< 91723000 |Anatomical structure| : R 363698007 |Finding site| = < 125605004 |Fracture of bone|"
    :f   (fn [ids] (is (ids 71341001)) (is (not (ids 39057004))))}
   {:ecl "< 91723000 |Anatomical structure| AND (< 125605004 |Fracture of bone| . 363698007 |Finding site| )"
    :f   (fn [ids] (is (ids 71341001)) (is (not (ids 39057004))))}
   {:ecl "< 125605004 |Fracture of bone| . 363698007 |Finding site|"
    :f   (fn [ids] (is (ids 71341001)) (is (not (ids 39057004))))}
   {:ecl "< 105590001 |Substance| : R << 127489000 |Has active ingredient| = < 27658006 |Product containing amoxicillin|"
    :f   (fn [ids] (is (ids 372687004)) (is (not (ids 387517004))))}
   {:ecl "< 105590001 |Substance| AND ( < 27658006 |Product containing amoxicillin| . << 127489000 |Has active ingredient| )"
    :f   (fn [ids] (is (ids 372687004)) (is (not (ids 387517004))))}
   {:ecl "< 27658006 |Product containing amoxicillin| . << 127489000 |Has active ingredient|"
    :f   (fn [ids] (is (ids 372687004)) (is (not (ids 387517004))))}
   {:ecl "< 19829001 |Disorder of lung| . < 47429007 |Associated with| . 363698007 |Finding site|"
    :f   (fn [ids] (is (ids 955009)) (is (not (ids 39057004))))}
   {:ecl "((< 19829001 |Disorder of lung| ) . < 47429007 |Associated with| ) . 363698007 |Finding site|"
    :f   (fn [ids] (is (ids 955009)) (is (not (ids 39057004))))}
   {:ecl "< 404684003 |Clinical finding| : * = 79654002 |Edema|"
    :f   (fn [ids] (is (ids 19242006)) (is (not (ids 40541001))))}

   ;; ECL specification 6.3: cardinality. 763158003 has no active ingredient, 27658006 one,
   ;; 16787005 two and 346435001 five; 22298006 has one finding site and 86299006 four
   {:ecl "< 373873005 |Pharmaceutical / biologic product| : [0..1] 127489000 |Has active ingredient| = < 105590001 |Substance|"
    :f   (fn [ids] (is (ids 27658006)) (is (ids 763158003)) (is (not (ids 16787005))))}
   {:ecl "< 373873005 |Pharmaceutical / biologic product| : [1..*] 127489000 |Has active ingredient| = < 105590001 |Substance|"
    :f   (fn [ids] (is (ids 27658006)) (is (ids 16787005)) (is (ids 346435001)) (is (not (ids 763158003))))}
   {:ecl "< 404684003 |Clinical finding| : [1..1] 363698007 |Finding site| = < 91723000 |Anatomical structure|"
    :f   (fn [ids] (is (ids 22298006)) (is (not (ids 86299006))))}
   {:ecl "< 404684003 |Clinical finding| : [2..*] 363698007 |Finding site| = < 91723000 |Anatomical structure|"
    :f   (fn [ids] (is (ids 86299006)) (is (not (ids 22298006))))}
   {:ecl "< 404684003 |Clinical finding| : { [2..*] 363698007 |Finding site| = < 91723000 |Anatomical structure| }"
    :f   (fn [ids] (is (not (ids 86299006))))}
   {:ecl "< 373873005 |Pharmaceutical / biologic product| : [1..3] { [1..*] 127489000 |Has active ingredient| = < 105590001 |Substance| }"
    :f   (fn [ids] (is (ids 27658006)) (is (ids 16787005)) (is (not (ids 346435001))))}
   {:ecl "< 373873005 |Pharmaceutical / biologic product| : [1..3] { 127489000 |Has active ingredient| = < 105590001 |Substance| }"
    :f   (fn [ids] (is (ids 27658006)) (is (ids 16787005)) (is (not (ids 346435001))))}
   {:ecl "< 373873005 |Pharmaceutical / biologic product| : [0..1] { 127489000 |Has active ingredient| = < 105590001 |Substance| }"
    :f   (fn [ids] (is (ids 27658006)) (is (ids 763158003)) (is (not (ids 16787005))))}
   {:ecl "< 373873005 |Pharmaceutical / biologic product| : [1..*] { 127489000 |Has active ingredient| = < 105590001 |Substance| }"
    :f   (fn [ids] (is (ids 16787005)) (is (not (ids 763158003))))}
   {:ecl "< 373873005 |Pharmaceutical / biologic product| : { 127489000 |Has active ingredient| = < 105590001 |Substance| }"
    :f   (fn [ids] (is (ids 16787005)) (is (not (ids 763158003))))}
   {:ecl "< 373873005 |Pharmaceutical / biologic product| : { [1..*] 127489000 |Has active ingredient| = < 105590001 |Substance| }"
    :f   (fn [ids] (is (ids 16787005)) (is (not (ids 763158003))))}
   {:ecl "< 404684003 |Clinical finding| : [1..1] { 363698007 |Finding site| = < 91723000 |Anatomical structure| }"
    :f   (fn [ids] (is (ids 22298006)) (is (not (ids 86299006))))}
   {:ecl "< 404684003 |Clinical finding| : [0..0] { [2..*] 363698007 |Finding site| = < 91723000 |Anatomical structure| }"
    :f   (fn [ids] (is (ids 86299006)) (is (ids 22298006)))}

   ;; ECL specification 6.4: conjunction and disjunction
   {:ecl "< 19829001 |Disorder of lung| and < 301867009 |Edema of trunk|"
    :f   (fn [ids] (is (ids 40541001)) (is (not (ids 233604007))))}
   {:ecl "< 19829001 |Disorder of lung| And < 301867009 |Edema of trunk|"
    :f   (fn [ids] (is (ids 40541001)) (is (not (ids 233604007))))}
   {:ecl "< 19829001 |Disorder of lung| AND < 301867009 |Edema of trunk| AND ^ 700043003 |Example problem list concepts reference set|"}
   {:ecl "(< 19829001 |Disorder of lung| AND < 301867009 |Edema of trunk| ) AND ^ 700043003 |Example problem list concepts reference set|"}
   {:ecl "< 19829001 |Disorder of lung| AND (< 301867009 |Edema of trunk| AND ^ 700043003 |Example problem list concepts reference set| )"}
   {:ecl "< 19829001 |Disorder of lung| AND < 301867009 |Edema of trunk| OR ^ 700043003 |Example problem list concepts reference set|" :error :syntax-error}
   {:ecl "(< 19829001 |Disorder of lung| AND < 301867009 |Edema of trunk| ) OR ^ 700043003 |Example problem list concepts reference set|"
    :f   (fn [ids] (is (ids 40541001)))}
   {:ecl "< 19829001 |Disorder of lung| AND (< 301867009 |Edema of trunk| OR ^ 700043003 |Example problem list concepts reference set| )"
    :f   (fn [ids] (is (ids 40541001)) (is (not (ids 24700007))))}
   {:ecl "< 404684003 |Clinical finding| : ( 363698007 |Finding site| = << 39057004 |Pulmonary valve structure| AND 116676008 |Associated morphology| = << 415582006 |Stenosis| ) AND 42752001 |Due to| = << 445238008 |Malignant carcinoid tumor|"
    :f   (fn [ids] (is (not (ids 56786000))))}
   {:ecl "< 404684003 |Clinical finding| : 363698007 |Finding site| = << 39057004 |Pulmonary valve structure| AND ( 116676008 |Associated morphology| = << 415582006 |Stenosis| AND 42752001 |Due to| = << 445238008 |Malignant carcinoid tumor| )"
    :f   (fn [ids] (is (not (ids 56786000))))}
   {:ecl "< 404684003 |Clinical finding| : 363698007 |Finding site| = << 39057004 |Pulmonary valve structure| AND ( 116676008 |Associated morphology| = << 415582006 |Stenosis| OR 42752001 |Due to| = << 445238008 |Malignant carcinoid tumor| )"
    :f   (fn [ids] (is (ids 56786000)) (is (not (ids 22298006))))}
   {:ecl "< 404684003 |Clinical finding| : 116676008 |Associated morphology| = (<< 56208002 |Ulcer| AND << 50960005 |Hemorrhage| )"
    :f   (fn [ids] (is (ids 2066005)) (is (not (ids 22298006))))}
   {:ecl "^ 450990004 |Adverse drug reactions reference set for GP/FP health issue| : 246075003 |Causative agent| = (< 373873005 |Pharmaceutical / biologic product| OR < 105590001 |Substance| )"}

   ;; ECL specification 6.5: exclusion and not equals
   {:ecl "<< 19829001 |Disorder of lung| MINUS ^ 700043003 |Example problem list concepts reference set|"
    :f   (fn [ids] (is (ids 19829001)) (is (not (ids 24700007))))}
   {:ecl "< 404684003 |Clinical finding| : 116676008 |Associated morphology| != << 26036001 |Obstruction|"
    :f   (fn [ids] (is (ids 22298006)) (is (not (ids 81060008))))}
   {:ecl "< 404684003 |Clinical finding| : [0..0] 116676008 |Associated morphology| = << 26036001 |Obstruction|"
    :f   (fn [ids] (is (ids 22298006)) (is (not (ids 81060008))))}
   {:ecl "< 404684003 |Clinical finding| : [0..0] 116676008 |Associated morphology| != << 26036001 |Obstruction| and [1..*] 116676008 |Associated morphology| = << 26036001 |Obstruction|" :error :not-supported}
   {:ecl "<< 19829001 MINUS << 301867009 MINUS << 40541001" :error :syntax-error}
   {:ecl "<< 19829001 AND << 301867009 MINUS << 40541001" :error :syntax-error}

   ;; ECL specification 6.6: comments
   {:ecl "/* Disorders of lung with edema */ < 19829001 |Disorder of lung| : /* Descendants of disorder of lung */ 116676008 |Associated morphology| = << 79654002 |Edema| /* Where the associated morphology is edema or a subtype */"
    :f   (fn [ids] (is (ids 40541001)) (is (not (ids 24700007))))}

   ;; ECL specification 6.7: nested expression constraints
   {:ecl "<< (^ 700043003 |Example problem list concepts reference set| )"}
   {:ecl "(< 125605004 |Fracture of bone| ). 363698007 |Finding site|"
    :f   (fn [ids] (is (ids 71341001)) (is (not (ids 39057004))))}
   {:ecl "^ (< 450973005 |GP/FP health issue reference set| )"}
   {:ecl "(< 404684003 |Clinical finding| : 363698007 |Finding site| = << 39057004 |Pulmonary valve structure| ) AND ^ 700043003 |Example problem list concepts reference set|"}
   {:ecl "^ 700043003 |Example problem list concepts reference set| AND (< 404684003 |Clinical finding| : 363698007 |Finding site| = << 39057004 |Pulmonary valve structure| )"}
   {:ecl "(< 404684003 |Clinical finding| : 363698007 |Finding site| = << 39057004 |Pulmonary valve structure| ) AND (< 64572001 |Disease| : 116676008 |Associated morphology| = << 415582006 |Stenosis| )"
    :f   (fn [ids] (is (ids 56786000)) (is (not (ids 22298006))))}
   {:ecl "(<< 17636008 |Specimen collection| : 424226004 |Using device| = << 19923001 |Catheter| ) . 363701004 |Direct substance|"
    :f   (fn [ids] (is (ids 78014005)))}
   {:ecl "(<< 404684003 |Clinical finding (finding)| OR << 272379006 |Event (event)| ): 255234002 |After| = << 71388002 |Procedure|"
    :f   (fn [ids] (is (ids 1488000)) (is (not (ids 24700007))))}
   {:ecl "<< 125605004 |Fracture of bone| : [0..0] ((<< 410662002 |Concept model attribute| MINUS 363698007 |Finding site| ) MINUS 116676008 |Associated morphology| ) = *"
    :f   (fn [ids] (is (ids 71620000)) (is (not (ids 649002))))}
   {:ecl "< 404684003 |Clinical finding| : 47429007 |Associated with| = (< 404684003 |Clinical finding| : 116676008 |Associated morphology| = << 55641003 |Infarct| )"
    :f   (fn [ids] (is (not (ids 22298006))))}

   ;; ECL specification 6.8: description filters
   {:ecl "< 64572001 |Disease| {{ term = \"heart att\"}}"
    :f   (fn [ids] (is (ids 22298006)) (is (not (ids 56265001))))}
   {:ecl "< 64572001 |Disease| {{ term = \"heart\", term = \"att\"}}"
    :f   (fn [ids] (is (ids 22298006)) (is (not (ids 56265001))))}
   {:ecl "< 64572001 |Disease| {{ term = match:\"heart att\"}}"
    :f   (fn [ids] (is (ids 22298006)) (is (not (ids 56265001))))}
   {:ecl "< 64572001 |Disease| {{ term = \"att heart\"}}"
    :f   (fn [ids] (is (ids 22298006)) (is (not (ids 56265001))))}
   {:ecl "< 64572001 |Disease| {{ term = wild:\"cardi*opathy\"}}"
    :f   (fn [ids] (is (ids 85898001)) (is (ids 56265001)) (is (not (ids 22298006))))}
   {:ecl "< 64572001 |Disease| {{ term = wild:\"cardiopathy\"}}"
    :f   (fn [ids] (is (ids 56265001)) (is (not (ids 85898001))))}
   {:ecl "< 64572001 |Disease| {{ term = \"eye\"}} {{ term = wild:\"*itis\"}}"
    :f   (fn [ids] (is (ids 9826008)) (is (not (ids 140004))))}
   {:ecl "< 64572001 |Disease| {{ D term = wild:\"*pancrea*\"}}"
    :f   (fn [ids] (is (ids 75694006)) (is (not (ids 22298006))))}
   {:ecl "< 64572001 |Disease| {{ D term = wild:\"*esoph*\"}}"
    :f   (fn [ids] (is (ids 16761005)) (is (not (ids 22298006))))}
   {:ecl "< 56265001 |Heart disease| {{ term = \"hjärt\", language = SV, type = syn }}" :error :not-supported}
   {:ecl "< 56265001 |Heart disease| {{ term = \"hjärta\", language = sv, typeId = 900000000000013009 |synonym| }}" :error :not-supported}

   ;; dialects that are not installed in the International, UK or Argentine editions
   {:ecl "< 64572001 |Disease| {{ dialect = en-au }}"}
   {:ecl "< 64572001 |Disease| {{ dialectId = 32570271000036106 |Australian English language reference set| }}" :error :not-found}
   {:ecl "< 64572001 |Disease| {{ term = \"cardio\", dialect = en-nz }}"}
   {:ecl "< 64572001 |Disease| {{ term = \"card\", dialect = ( en-nhs-clinical en-nhs-pharmacy ) }}"}
   {:ecl "< 64572001 |Disease| {{ term = \"box\", type = syn, dialect = en-us (prefer) }}"
    :f   (fn [ids] (is (ids 241833002)) (is (not (ids 15139001))))}
   {:ecl "< 64572001 |Disease| {{ term = \"box\", typeId = 900000000000013009 |Synonym| , dialect = en-us ( 900000000000548007 |Preferred| ) }}"
    :f   (fn [ids] (is (ids 241833002)) (is (not (ids 15139001))))}
   {:ecl "< 64572001 |Disease| {{ term = \"box\", type = syn, dialect = en-nhs-clinical (prefer), dialect = en-gb (accept) }}"}
   {:ecl "< 64572001 |Disease| {{ term = \"box\", type = syn, dialect = ( en-gb (prefer) en-nhs-clinical (prefer) ) }}"
    :f   (fn [ids] (is (ids 241833002)) (is (not (ids 15139001))))}
   {:ecl "< 64572001 |Disease| {{ term = \"box\", type = syn, dialect = ( en-gb en-nhs-clinical ) (prefer) }}"
    :f   (fn [ids] (is (ids 241833002)) (is (not (ids 15139001))))}
   {:ecl "< 125605004 |Fracture of bone| {{ term != \"fracture\", type = syn, dialect = en-us (prefer)}}"
    :f   (fn [ids] (is (ids 26460006)) (is (not (ids 71620000))))}
   {:ecl "< 125605004 |Fracture of bone| {{ term != \"fracture\", dialect = en-us}}"
    :f   (fn [ids] (is (ids 26460006)) (is (not (ids 71620000))))}
   {:ecl "< 125605004 |Fracture of bone| MINUS < 125605004 |Fracture of bone| {{ term != \"fracture\"}}"
    :f   (fn [ids] (is (ids 71620000)) (is (not (ids 26460006))))}
   {:ecl "< 125605004 |Fracture of bone| MINUS * {{ term != \"fracture\"}}"
    :f   (fn [ids] (is (ids 71620000)) (is (not (ids 26460006))))}
   {:ecl "< 195967001 |Asthma| {{ D moduleId = 731000124108 |US National Library of Medicine maintained module| }}"}
   {:ecl "< 125605004 |Fracture of bone| {{ D effectiveTime = \"20210131\" }}" :error :not-supported}
   {:ecl "< 125605004 |Fracture of bone| {{ D effectiveTime != \"20210131\" }}" :error :not-supported}
   {:ecl "< 125605004 |Fracture of bone| {{ D effectiveTime <= \"20190731\" }}" :error :not-supported}
   {:ecl "< 125605004 |Fracture of bone| {{ D effectiveTime = (\"20190131\" \"20190731\" \"20200131\" \"20200731\") }}" :error :not-supported}
   {:ecl "< 125605004 |Fracture of bone| {{ D effectiveTime = \"\" }}" :error :not-supported}
   {:ecl "^ 816080008 |International Patient Summary| {{ D active = 1 }}"}
   {:ecl "^ 816080008 |International Patient Summary| {{ D active = true }}"}
   {:ecl "^ 816080008 |International Patient Summary| {{ D active = 0 }}"}
   {:ecl "^ 816080008 |International Patient Summary| {{ D active = false }}"}

   ;; as printed in the specification; the grammar takes an unquoted *
   {:ecl "^ 816080008 |International Patient Summary| {{ D active = \"*\" }}" :error :syntax-error}
   {:ecl "^ 816080008 |International Patient Summary| {{ D active = * }}"}
   {:ecl "*{{ D id = 3032638017 }}" :expected #{707444001}}
   {:ecl "< 195967001 |Asthma (disorder)| {{ D id = 3032638017 }}" :expected #{707444001}}
   {:ecl "< 195967001 |Asthma (disorder)| {{ D id = (1208972017 2674140012 3043971012) }}" :expected #{370221004 426656000 10675431000119106}}
   {:ecl "(< 195967001 |Asthma (disorder)| {{+HISTORY}}) {{ D id = 264553015 }}" :expected #{170644007}}

   ;; ECL specification 6.9: concept filters
   {:ecl "< 56265001 |Heart disease| {{ C definitionStatusId = 900000000000073002 |Defined| }}" :error :not-supported}
   {:ecl "< 64572001 |Disease| {{ C definitionStatus = primitive }} {{ D term = \"heart\"}}" :error :not-supported}
   {:ecl "< 195967001 |Asthma| {{ C moduleId = 731000124108 |US National Library of Medicine maintained module| }}" :error :not-supported}
   {:ecl "< 195967001 |Asthma| {{ C definitionStatus = primitive, moduleId = 900000000000207008 |SNOMED CT core module| }}" :error :not-supported}
   {:ecl "< 125605004 |Fracture of bone| {{ C effectiveTime = \"20210131\" }}" :error :not-supported}
   {:ecl "< 125605004 |Fracture of bone| {{ C effectiveTime != \"20210131\" }}" :error :not-supported}
   {:ecl "< 125605004 |Fracture of bone| {{ C effectiveTime = (\"20190131\" \"20190731\" \"20200131\" \"20200731\") }}" :error :not-supported}
   {:ecl "< 125605004 |Fracture of bone| {{ C effectiveTime = \"\" }}" :error :not-supported}
   {:ecl "^ 816080008 |International Patient Summary| {{ C active = 1 }}"}
   {:ecl "^ 816080008 |International Patient Summary| {{ C active = true }}"}
   {:ecl "^ 816080008 |International Patient Summary| {{ C active = 0 }}"}
   {:ecl "^ 816080008 |International Patient Summary| {{ C active = false }}"}

   ;; ECL specification 6.10: member filters
   {:ecl "^ 447562003 |ICD-10 complex map reference set| {{ M mapTarget = \"J45\" }}"
    :f   (fn [ids] (is (ids 195967001)) (is (ids 389145006)) (is (not (ids 24700007))))}
   {:ecl "^ 447562003 |ICD-10 complex map reference set| {{ M mapTarget = wild:\"J45*\" }}"
    :f   (fn [ids] (is (ids 195967001)) (is (ids 389145006)) (is (not (ids 24700007))))}
   {:ecl "^ 447562003 |ICD-10 complex map reference set| {{ M mapTarget = wild:\"J45.9\" }}"
    :f   (fn [ids] (is (ids 195967001)) (is (not (ids 389145006))))}
   {:ecl "^ 447562003 |ICD-10 complex map reference set| {{ M mapGroup = #2, mapPriority = #1, mapTarget = \"J45.9\" }}"
    :f   (fn [ids] (is (ids 72301000119103)) (is (not (ids 195967001))))}
   {:ecl "^ 447562003 |ICD-10 complex map reference set| {{ M mapGroup != #2, mapPriority < #2, mapTarget = wild:\"J*\" }}"
    :f   (fn [ids] (is (ids 195967001)) (is (not (ids 24700007))))}
   {:ecl "^ 900000000000534007 |Module dependency reference set| {{ M moduleId = << 32570231000036109 |Australian maintained module| }}"}
   {:ecl "^ 816080008 |International Patient Summary| {{ M effectiveTime >= \"20210731\" }}"}
   {:ecl "^ 816080008 |International Patient Summary| {{ M active = 0 }}"}
   {:ecl "^ 816080008 |International Patient Summary| {{ M active = \"*\" }}"}

   ;; ECL specification 6.11: history supplements
   {:ecl "<< 195967001 |Asthma| OR ^ 900000000000527005 |SAME AS association reference set| {{ M targetComponentId = << 195967001 |Asthma| }}"
    :f   (fn [ids] (is (ids 195967001)) (is (ids 187687003)) (is (not (ids 233684009))))}
   {:ecl "<< 195967001 |Asthma| {{ + HISTORY ( 900000000000527005 |SAME AS association reference set| ) }}"
    :f   (fn [ids] (is (ids 195967001)) (is (ids 187687003)) (is (not (ids 233684009))))}
   {:ecl "<< 195967001 |Asthma| {{ + HISTORY ( 900000000000527005 |SAME AS association reference set| OR 900000000000526001 |REPLACED BY association reference set| OR 900000000000528000 |WAS A association reference set| OR 1186924009 |PARTIALLY EQUIVALENT TO association reference set| ) }}"
    :f   (fn [ids] (is (ids 233684009)) (is (not (ids 195939005))))}
   {:ecl "<< 195967001 |Asthma| {{ + HISTORY (< 900000000000522004 |Historical association reference set| ) }}"
    :f   (fn [ids] (is (ids 187687003)) (is (ids 195939005)))}
   {:ecl "<< 306206005 |Referral to service (procedure)| {{ + HISTORY-MIN }}"
    :f   (fn [ids] (is (ids 306206005)) (is (ids 151842001)))}
   {:ecl "<< 53430007 |Pain of breast (finding)| {{ + HISTORY-MAX }}"
    :f   (fn [ids] (is (ids 53430007)) (is (ids 198117005)) (is (ids 140656002)))}

   ;; ECL specification 6.12: top and bottom
   {:ecl "!!< ( >> 427089005 |Diabetes mellitus due to cystic fibrosis| AND ^ 816080008 |International Patient Summary| )"}
   {:ecl "( >> 427089005 |Diabetes mellitus due to cystic fibrosis| AND ^ 816080008 |International Patient Summary| ) MINUS > ( >> 427089005 |Diabetes mellitus due to cystic fibrosis| AND ^ 816080008 |International Patient Summary| )"}

   ;; as 6.3 prints "[1..] { [1..]", which the grammar does not allow
   {:ecl "< 373873005 |Pharmaceutical / biologic product| : [1..*] { [1..*] 127489000 |Has active ingredient| = < 105590001 |Substance| }"
    :f   (fn [ids] (is (ids 16787005)) (is (not (ids 763158003))))}
   ;; 6.8 "* MINUS * {{ type = syn, dialect = en-nz (prefer) }}", narrowed to one concept
   {:ecl "24700007 AND (* MINUS * {{ type = syn, dialect = en-nz (prefer) }})"}
   ;; 6.1 wildcards, narrowed to one concept
   {:ecl "24700007 AND >! *" :expected #{24700007}}
   {:ecl "426373005 AND >! *" :expected #{}}
   {:ecl "24136001 AND ^ *" :expected #{24136001}}

   ;; an ancestor that is itself in the set
   {:ecl "24700007 AND > (24700007 OR 426373005)" :expected #{24700007}}
   ;; a boolean member field
   {:ecl "363698007 AND ^ 723561005 {{ M grouped = true }}" :expected #{363698007}}
   {:ecl "< 404684003 |Clinical finding| {{ D type = def, moduleId = 900000000000207008 |SNOMED CT core module| }}" :error :not-supported}
   {:ecl "<< 195967001 |Asthma| {{ + HISTORY (*) }}"
    :f   (fn [ids] (is (ids 187687003)) (is (ids 195939005)))}])

(deftest ^:live test-ecl
  (doseq [{:keys [ecl expected error as f]} ecl-tests]
    (testing ecl
      (cond
        error
        (let [d (try (hermes/expand-ecl *svc* ecl) nil
                     (catch clojure.lang.ExceptionInfo e (ex-data e)))]
          (is (s/valid? ::ecl/parse-error d))
          (is (= error (:error d))))

        expected
        (is (= expected (hermes/ecl->concept-ids *svc* ecl)))

        (= :extended-concept as)
        (run! f (map #(hermes/extended-concept *svc* %) (hermes/ecl->concept-ids *svc* ecl)))

        f
        (f (hermes/ecl->concept-ids *svc* ecl))

        :else
        (is (set? (hermes/ecl->concept-ids *svc* ecl)))))))

(deftest ^:live test-ecl-count
  (doseq [{:keys [ecl expected]} ecl-tests :when expected]
    (is (= (count (into #{} (map :conceptId) (hermes/expand-ecl *svc* ecl)))
           (hermes/ecl-count *svc* ecl))
        ecl)))

(deftest ^:live ^:slow test-ecl-count-slow
  (doseq [{:keys [ecl error expected]} ecl-tests :when (not (or error expected))]
    (is (= (count (into #{} (map :conceptId) (hermes/expand-ecl *svc* ecl)))
           (hermes/ecl-count *svc* ecl))
        ecl)))





;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;
;; Tests needing special treatment that do not fit into 'ecl-tests'.
;;
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(deftest ^:live test-equivalence
  (let [r1 (hermes/expand-ecl *svc* " < ( 125605004 |Fracture of bone| . 363698007 |Finding site| )")
        r2 (hermes/expand-ecl *svc* "<  272673000 |Bone structure|")]
    (is (= r1 r2))))


(deftest ^:live test-history
  (let [r1 (set (hermes/expand-ecl *svc* "<<  195967001 |Asthma|"))
        r2 (set (hermes/expand-ecl-historic *svc* "<<  195967001 |Asthma|"))
        r3 (set (hermes/expand-ecl *svc* "<< 195967001 {{+HISTORY}}"))]
    (is (< (count r1) (count r2)))
    (is (= r2 r3))
    (is (set/subset? r1 r2))))

(def member-filter-parser
  "A specialised instance of a parser using the ECL grammar for testing member filters."
  (insta/parser ecl/ecl-grammar :start :memberFilter :output :hiccup))

(deftest ^:live parse-member-filter
  (doseq [[s expected]
          [["mapPriority = #1"                 :memberFieldFilter]
           ["active = true"                    :activeFilter]
           ["active = 0"                       :activeFilter]
           ["moduleId = <<  32570231000036109" :moduleFilter]
           ["effectiveTime >= \"20210731\""    :effectiveTimeFilter]]]
    (let [p (member-filter-parser s)]
      (is (= expected (get-in p [1 0]))))))

(def member-filter-tests
  [{:ecl  " ^  447562003 |ICD-10 complex map reference set|  {{ M mapTarget = \"J45.9\" }}"
    :incl #{195967001 707447008 401193004}}])

(def member-filter-tests-uk
  [{:ecl  " ^  999002271000000101  {{ M mapTarget = \"J458\" }}"
    :incl #{707444001 707447008}}])

(deftest ^:live test-icd10-map-installed
  (let [installed (hermes/installed-reference-sets *svc*)]
    (is (or (contains? installed 447562003)
            (contains? installed 999002271000000101))
        "At least one ICD-10 complex map reference set must be installed (international: 447562003 or UK: 999002271000000101)")))

(deftest ^:live test-member-filter
  (when (contains? (hermes/installed-reference-sets *svc*) 447562003)
    (dorun (->> (hermes/expand-ecl *svc* " ^  447562003 |ICD-10 complex map reference set|  {{ M mapPriority = #1, mapTarget = \"J45.9\" }}")
                (map :conceptId)
                (map #(hermes/component-refset-items *svc* % 447562003))
                (map #(map :mapTarget %))
                (map #(some (fn [s] (.startsWith "J45.9" s)) %))
                (map #(is (true? %)))))
    (doseq [{:keys [ecl incl]} member-filter-tests]
      (let [concept-ids (hermes/ecl->concept-ids *svc* ecl)]
        (when incl (is (set/subset? incl concept-ids)))))))

(deftest ^:live test-member-effective-time-filter
  (testing "M effectiveTime filters evaluate without error and != is the complement of ="
    (when (contains? (hermes/installed-reference-sets *svc*) 447562003)
      (let [;; 2000-01-01 predates the first SNOMED CT release, so no member
            ;; item has this effectiveTime: != matches every member, = matches none
            all (hermes/ecl->concept-ids *svc* " ^  447562003")
            neq (hermes/ecl->concept-ids *svc* " ^  447562003 {{ M effectiveTime != \"20000101\" }}")
            eq  (hermes/ecl->concept-ids *svc* " ^  447562003 {{ M effectiveTime = \"20000101\" }}")]
        (is (= all neq) "effectiveTime != an impossibly-early date should match every member")
        (is (empty? eq) "effectiveTime = an impossibly-early date should match no member"))))
  (testing "M effectiveTime filters apply to a wildcard memberOf"
    (let [all (hermes/ecl->concept-ids *svc* "^ *")
          neq (hermes/ecl->concept-ids *svc* "^ * {{ M effectiveTime != \"20000101\" }}")
          eq  (hermes/ecl->concept-ids *svc* "^ * {{ M effectiveTime = \"20000101\" }}")]
      (is (= all neq) "effectiveTime != an impossibly-early date should match every member of any reference set")
      (is (empty? eq) "effectiveTime = an impossibly-early date should match no member of any reference set")))
  (testing "M effectiveTime filters with a set of dates, or an empty date"
    (let [same-as #(hermes/ecl->concept-ids *svc* (str "^ 900000000000527005 " %))
          a (same-as "{{ M effectiveTime = \"20020131\" }}")
          b (same-as "{{ M effectiveTime = \"20100401\" }}")]
      (is (and (seq a) (seq b)))
      (is (= (into a b) (same-as "{{ M effectiveTime = (\"20020131\" \"20100401\") }}")) "= a set matches any of its dates")
      (is (empty? (same-as "{{ M effectiveTime = \"\" }}")))
      (is (= (same-as "") (same-as "{{ M effectiveTime != \"\" }}"))))))

(deftest ^:live test-member-of-with-constraint-operator
  (testing "a constraint operator before memberOf applies to the member set (ECL §5.4)"
    (when (contains? (hermes/installed-reference-sets *svc*) 723264001)
      (let [members      (set (hermes/ecl->concept-ids *svc* " ^ 723264001"))
            descendants  (set (hermes/ecl->concept-ids *svc* " < ^ 723264001"))
            desc-or-self (set (hermes/ecl->concept-ids *svc* " << ^ 723264001"))]
        (is (seq members))
        (is (seq descendants) "members are body structures and must have descendants")
        ;; the operator must NOT be silently dropped (the bug returned the members)
        (is (not= members descendants)
            "'< ^ X' must differ from '^ X'; previously the operator was dropped")
        ;; ECL §5.4: '<< ^ X' == members unioned with their strict descendants
        (is (= desc-or-self (set/union members descendants))
            "'<< ^ X' should equal the members unioned with their strict descendants")
        ;; every strict descendant must be subsumed by at least one member
        (is (every? #(hermes/are-any? *svc* [%] members) (take 100 descendants))
            "each concept in '< ^ X' must be subsumed by some member of X")))))

(deftest ^{:live true :uk true} test-member-filter-uk
  (when (contains? (hermes/installed-reference-sets *svc*) 999002271000000101)
    (dorun (->> (hermes/expand-ecl *svc* " ^  999002271000000101  {{ M mapPriority = #1, mapTarget = \"J458\" }}")
                (map :conceptId)
                (map #(hermes/component-refset-items *svc* % 999002271000000101))
                (map #(map :mapTarget %))
                (map #(some (fn [s] (.startsWith s "J458")) %))
                (map #(is (true? %)))))
    (doseq [{:keys [ecl incl]} member-filter-tests-uk]
      (let [concept-ids (hermes/ecl->concept-ids *svc* ecl)]
        (when incl (is (set/subset? incl concept-ids)))))))

(deftest ^{:live true :uk true} test-member-filter-conjunction
  (testing "Comma-separated member filters within {{ }} are conjunctive (AND)"
    (when (contains? (hermes/installed-reference-sets *svc*) 999002271000000101)
      (let [;; single filter: mapTarget only
            ecl-target " ^ 999002271000000101 {{ M mapTarget = \"J458\" }}"
            ;; conjunctive filter: both conditions must hold on same member item
            ecl-both " ^ 999002271000000101 {{ M mapPriority = #1, mapTarget = \"J458\" }}"
            ids-target (hermes/ecl->concept-ids *svc* ecl-target)
            ids-both (hermes/ecl->concept-ids *svc* ecl-both)]
        (is (set/subset? ids-both ids-target)
            "Conjunctive filter results must be a subset of single-filter results")
        (is (< (count ids-both) (count ids-target))
            "Adding mapPriority constraint should reduce result count")
        ;; conjunctive filter must not return a massively over-broad result set
        ;; (without AND semantics, the mapPriority=1 filter alone would match
        ;; hundreds of thousands of member items from the entire reference set)
        (is (< (count ids-both) (* 2 (count ids-target)))
            "Conjunctive filter should not return vastly more results than a single filter")
        ;; verify every result actually has a member item satisfying BOTH conditions
        (doseq [cid ids-both]
          (let [items (hermes/component-refset-items *svc* cid 999002271000000101)]
            (is (some (fn [{:keys [mapPriority mapTarget]}]
                        (and (= 1 mapPriority)
                             (.startsWith ^String mapTarget "J458")))
                      items)
                (str "Concept " cid " must have a member item with mapPriority=1 AND mapTarget starting with J458"))))
        ;; verify no false positives: concepts matching mapTarget alone but NOT
        ;; the conjunction should be excluded
        (let [excluded (set/difference ids-target ids-both)]
          (doseq [cid excluded]
            (let [items (hermes/component-refset-items *svc* cid 999002271000000101)]
              (is (not (some (fn [{:keys [mapPriority mapTarget]}]
                               (and (= 1 mapPriority)
                              (.startsWith ^String mapTarget "J458")))
                             items))
                  (str "Concept " cid " should NOT have a member item with mapPriority=1 AND mapTarget starting with J458")))))))))

(deftest ^{:live true :uk true} test-member-filter-example-shapes
  (testing "Official examples 10.1.2 and 10.1.3: numeric and wildcard member fields"
    (when (contains? (hermes/installed-reference-sets *svc*) 999002271000000101)
      (let [refset-id  999002271000000101
            exact-ecl  " ^ 999002271000000101 {{ M mapGroup = #1, mapPriority = #3, mapTarget = \"J458\" }}"
            ranged-ecl " ^ 999002271000000101 {{ M mapGroup != #2, mapPriority < #3, mapTarget = wild:\"J45*\" }}"
            exact-ids  (hermes/ecl->concept-ids *svc* exact-ecl)
            ranged-ids (hermes/ecl->concept-ids *svc* ranged-ecl)]
        (is (seq exact-ids) "Expected UK map members matching the exact-shape example")
        (is (seq ranged-ids) "Expected UK map members matching the numeric/wildcard example")
        (doseq [cid exact-ids]
          (let [items (hermes/component-refset-items *svc* cid refset-id)]
            (is (some (fn [{:keys [mapGroup mapPriority mapTarget]}]
                        (and (= 1 mapGroup)
                             (= 3 mapPriority)
                             (= "J458" mapTarget)))
                      items)
                (str "Concept " cid " must have a member item with mapGroup=1, mapPriority=3 and mapTarget=J458"))))
        (doseq [cid ranged-ids]
          (let [items (hermes/component-refset-items *svc* cid refset-id)]
            (is (some (fn [{:keys [mapGroup mapPriority mapTarget]}]
                        (and (not= 2 mapGroup)
                             (< mapPriority 3)
                             (.startsWith ^String mapTarget "J45")))
                      items)
                (str "Concept " cid " must have a member item with mapGroup!=2, mapPriority<3 and mapTarget starting J45"))))))))

(deftest ^:live test-member-filter-module-id-not-equals
  (testing "moduleId != should exclude members from the specified module"
    (let [refset-id 900000000000527005
          module-id 900000000000207008]
      (when (contains? (hermes/installed-reference-sets *svc*) refset-id)
        (let [ids-eq  (hermes/ecl->concept-ids *svc*
                        (str " ^ " refset-id " {{ M moduleId = " module-id " }}"))
              ids-neq (hermes/ecl->concept-ids *svc*
                        (str " ^ " refset-id " {{ M moduleId != " module-id " }}"))]
          (is (seq ids-eq) "Expected at least one member in the specified module")
          (doseq [cid (take 200 ids-eq)]
            (let [items (hermes/component-refset-items *svc* cid refset-id)]
              (is (some #(= module-id (:moduleId %)) items)
                  (str "Concept " cid " should have a member in module " module-id))))
          ;; Intl edition has no non-core members of this refset, so `!=`
          ;; legitimately yields an empty set there.
          (when (seq ids-neq)
            (doseq [cid (take 200 ids-neq)]
              (let [items (hermes/component-refset-items *svc* cid refset-id)]
                (is (not-any? #(= module-id (:moduleId %)) items)
                    (str "Concept " cid " should not have any member in module " module-id))))
            (is (empty? (set/intersection (set (take 200 ids-eq)) (set (take 200 ids-neq))))
                "= and != moduleId filters should not overlap on sampled results")))))))

(deftest ^:live test-refinement-with-wildcard-value
  (let [ch (a/chan)]
    (a/thread (a/>!! ch (hermes/expand-ecl *svc* "<24700007: 370135005 =*")))
    (let [[v c] (a/alts!! [ch (a/timeout 200)])]
      (is (= c ch) "Timeout during expansion of ECL containing a refinement with a wildcard value")
      (let [results (->> v (map :conceptId) distinct
                         (map #(boolean (seq (hermes/parent-relationships-of-type *svc* % 370135005)))))]
        (is (seq results) "Invalid results")
        (is (every? true? results) "Invalid results")))))

(deftest ^:live test-any-value-refinement-example
  (testing "Official example 2.13: attribute = * should match concepts with at least one value"
    (let [any-value (hermes/ecl->concept-ids *svc*
                      "< 404684003 |Clinical finding| : 116676008 |Associated morphology| = *")
          cardinality (hermes/ecl->concept-ids *svc*
                        "< 404684003 |Clinical finding| : [1..*] 116676008 |Associated morphology| = *")]
      (is (seq any-value) "Any-value refinement should return clinical findings with a morphology")
      (is (= any-value cardinality)
          "attribute = * should be equivalent to requiring cardinality [1..*] for that attribute"))))

(deftest ^:live test-cardinality
  (testing "Cardinality 0..1 and 1..1"
    (let [r0-1 (hermes/expand-ecl *svc* "<<6118003: [0..1] 370135005=*") ;;370135005 = pathological process
          r1-1 (hermes/expand-ecl *svc* "<<6118003: [1..1] 370135005=*")]
      (is (seq r1-1) "Some demyelinating diseases of the CNS should have one attribute of 'pathological process'")
      (is (>= (count r0-1) (count r1-1)) "Results for cardinality 0..1 should be the same, more than 1..1")
      (is (set/subset? (set r1-1) (set r0-1)) "Results for cardinality 1..1 should a subset of 0..1")))
  (testing "Zero cardinality"
    (let [results (hermes/expand-ecl *svc* "<<24700007: [0..0] 246075003=*")] ;; 246075003 = causative agent.
      (is (seq results) "Invalid result. Multiple sclerosis and descendants should not have attributes of 'causative agent'")))
  (testing "Many cardinality"
    (let [results (hermes/expand-ecl *svc* "<24700007: [2..*]  370135005=*")] ;; two or more pathological processes))))))
      (is (->> results
               (map :conceptId)
               (map (fn [concept-id] (transduce (map #(count (get % 370135005))) + (vals (store/properties-by-group (:store *svc*) concept-id)))))
               (every? #(> % 1))))))
  (testing "Attribute cardinality counts the attributes that match the value (from snomed.org/ecl section 6.3)"
    (let [ids   #(hermes/ecl->concept-ids *svc* %)
          focus (ids "< 64572001")
          any   (ids "< 64572001: 363698007 = << 10200004")
          one   (ids "< 64572001: [1..1] 363698007 = << 10200004")
          two+  (ids "< 64572001: [2..*] 363698007 = << 10200004")]
      (is (= any (ids "< 64572001: [1..*] 363698007 = << 10200004"))
          "[1..*] is the default attribute cardinality")
      (is (= (ids "< 64572001: << 47429007 = *") (ids "< 64572001: [1..*] << 47429007 = *"))
          "[1..*] needs only one of the attributes that an attribute name matches")
      (is (= any (set/union one two+)))
      (is (empty? (set/intersection one two+)))
      (is (= (set/difference focus any) (ids "< 64572001: [0..0] 363698007 = << 10200004"))
          "[0..0] is the focus without any matching attribute")
      (is (= (set/difference focus two+) (ids "< 64572001: [0..1] 363698007 = << 10200004"))
          "[0..1] is the focus without two or more matching attributes")
      (is (one 370490006)
          "Acute cholangiohepatitis has one finding site in the liver and another in a bile duct")
      (is (two+ 235865005)
          "Hepatitis D superinfection of hepatitis B carrier has a liver finding site in each of two groups")))
  (testing "Attribute cardinality with any value counts the attributes in every group"
    (let [ids  #(hermes/ecl->concept-ids *svc* %)
          one  (ids "< 64572001: [1..1] 363698007 = *")
          two+ (ids "< 64572001: [2..*] 363698007 = *")]
      (is (two+ 235865005)
          "Hepatitis D superinfection of hepatitis B carrier has a liver finding site in each of two groups")
      (is (not (one 235865005)))
      (is (set/subset? (ids "< 64572001: [2..*] 363698007 = << 10200004") two+)
          "Every attribute that matches a value matches any value")))
  (testing "Attribute cardinality applies to a numeric value"
    (let [ids #(hermes/ecl->concept-ids *svc* %)]
      (is (= (set/difference (ids "< 763158003") (ids "< 763158003: 1142135004 = #250"))
             (ids "< 763158003: [0..0] 1142135004 = #250"))
          "[0..0] is the focus without any matching attribute")))
  (testing "Attribute cardinality composes with AND and MINUS"
    (let [ids     #(hermes/ecl->concept-ids *svc* %)
          refined "(< 64572001: [2..*] 363698007 = << 10200004)"
          x       (ids "<< 34014006")
          two+    (ids refined)]
      (is (seq (set/intersection x two+)) "precondition: some viral diseases have two liver finding sites")
      (is (= (set/intersection x two+) (ids (str "<< 34014006 AND " refined))))
      (is (= (set/difference x two+) (ids (str "<< 34014006 MINUS " refined))))
      (is (= (set/difference x two+) (ids "<< 34014006 AND (< 64572001: [0..1] 363698007 = << 10200004)")))))
  ;; 392259005: amoxicillin 875mg / clavulanate 125mg oral product
  ;; Group 1: amoxicillin ingredient. Group 2: clavulanate ingredient.
  (testing "Attribute group cardinality (from snomed.org/ecl section 6.3)"
    (let [ids      #(hermes/ecl->concept-ids *svc* %)
          focus    (ids "< 27658006")
          any      (ids "< 27658006: { << 127489000 = < 105590001 }")
          one      (ids "< 27658006: [1..1] { << 127489000 = < 105590001 }")
          two+     (ids "< 27658006: [2..*] { << 127489000 = < 105590001 }")]
      (is (= any (ids "< 27658006: [1..*] { << 127489000 = < 105590001 }"))
          "[1..*] is the default attribute group cardinality")
      (is (= focus (ids "< 27658006: [0..*] { << 127489000 = < 105590001 }"))
          "[0..*] does not constrain")
      (is (= (set/difference focus any) (ids "< 27658006: [0..0] { << 127489000 = < 105590001 }"))
          "[0..0] is the focus without any matching group")
      (is (= (set/difference focus two+) (ids "< 27658006: [0..1] { << 127489000 = < 105590001 }"))
          "[0..1] is the focus without two or more matching groups")
      (is (= any (set/union one two+)))
      (is (empty? (set/intersection one two+)))
      (is (two+ 392259005) "Two groups each have an ingredient")
      (is (not (one 392259005)))
      (is (contains? (ids "< 27658006: [2..2] { << 127489000 = < 105590001 }") 392259005))))
  (testing "Attribute cardinality within a group (from snomed.org/ecl section 6.3)"
    (let [ids #(hermes/ecl->concept-ids *svc* %)]
      (is (= (ids "< 27658006: { << 127489000 = << 372687004 }")
             (ids "< 27658006: { [1..*] << 127489000 = << 372687004 }"))
          "[1..*] is the default attribute cardinality")
      (is (contains? (ids "< 27658006: { [0..0] << 127489000 = << 372687004 }") 392259005)
          "Group 2 has no amoxicillin")
      (is (not (contains? (ids "< 27658006: [0..0] { [0..0] << 127489000 = << 372687004 }") 392259005))
          "Not every group has amoxicillin")
      (is (= (set/difference (ids "< 27658006") (ids "< 27658006: { [2..*] << 127489000 = < 105590001 }"))
             (ids "< 27658006: [0..0] { [2..*] << 127489000 = < 105590001 }"))
          "No group with two or more ingredients"))))

(deftest ^:live test-term-filter
  (doseq [s ["heart att" "sjogren" "Sjögren" "heart" "hjärt"]]
    (testing (str "term filter with string: " s)
      (let [langs (hermes/match-locale *svc*)
            r1 (hermes/ecl->concept-ids *svc* (str "<  64572001 |Disease|  {{ term = \"" s "\"}}"))
            r2 (into #{} (map :conceptId) (hermes/search *svc* {:s s :language-refset-ids langs :constraint "<  64572001 |Disease| "
                                                                 :show-fsn? true :inactive-descriptions? false}))
            r3 (hermes/ecl->concept-ids *svc* (str "<  64572001 |Disease|  {{ term = match:\"" s "\"}}"))]
        (is (= r1 r2 r3))))))

(deftest ^:live test-term-filter-set-forms
  (testing "Official examples 8.1.5 and 8.1.7: term filter sets should behave like unions"
    (let [term-set  (hermes/ecl->concept-ids *svc*
                      "< 64572001 |Disease| {{ term = (\"heart\" \"card\") }}")
          heart     (hermes/ecl->concept-ids *svc*
                      "< 64572001 |Disease| {{ term = \"heart\" }}")
          card      (hermes/ecl->concept-ids *svc*
                      "< 64572001 |Disease| {{ term = \"card\" }}")
          mixed-set (hermes/ecl->concept-ids *svc*
                      "< 64572001 |Disease| {{ term = (match:\"gas\" wild:\"*itis\") }}")
          gas       (hermes/ecl->concept-ids *svc*
                      "< 64572001 |Disease| {{ term = match:\"gas\" }}")
          itis      (hermes/ecl->concept-ids *svc*
                      "< 64572001 |Disease| {{ term = wild:\"*itis\" }}")]
      (is (seq gas) "term = match:\"gas\" must return results for the mixed-set check to be meaningful")
      (is (seq itis) "term = wild:\"*itis\" must return results for the mixed-set check to be meaningful")
      (is (= term-set (set/union heart card))
          "String term sets should match the union of their individual term filters")
      (is (= mixed-set (set/union gas itis))
          "Mixed match:/wild: term sets should match the union of their individual filters"))))

(deftest ^:live test-description-type-filter-set-forms
  (testing "Official examples 8.3.4 and 8.3.5: type/typeId set forms should be equivalent"
    (let [type-set   (hermes/ecl->concept-ids *svc*
                       "< 56265001 |Heart disease| {{ term = \"heart\", type = (syn fsn) }}")
          typeid-set (hermes/ecl->concept-ids *svc*
                       "< 56265001 |Heart disease| {{ term = \"heart\", typeId = ( 900000000000013009 |Synonym| 900000000000003001 |Fully specified name| ) }}")
          syn        (hermes/ecl->concept-ids *svc*
                       "< 56265001 |Heart disease| {{ term = \"heart\", type = syn }}")
          fsn        (hermes/ecl->concept-ids *svc*
                       "< 56265001 |Heart disease| {{ term = \"heart\", type = fsn }}")]
      (is (= type-set typeid-set)
          "type and typeId set forms should identify the same concepts")
      (is (= type-set (set/union syn fsn))
          "Type sets should match the union of their individual description-type filters"))))

(deftest ^:live test-term-filter-not-equals
  (testing "!= term filter is existential across descriptions, so overlap with = is allowed"
    (let [all-diseases (hermes/ecl->concept-ids *svc* "<  64572001 |Disease|  {{ term = \"heart\" }}")
          not-heart    (hermes/ecl->concept-ids *svc* "<  64572001 |Disease|  {{ term != \"heart\" }}")
          overlap      (clojure.set/intersection all-diseases not-heart)]
      (is (seq all-diseases) "There should be diseases matching 'heart'")
      (is (seq not-heart) "There should be diseases NOT matching 'heart'")
      (is (seq overlap)
          "Concepts may satisfy both term = and term != via different descriptions")
      (let [descriptions (hermes/descriptions *svc* (first overlap))
            active-terms (->> descriptions
                              (filter :active)
                              (map :term))]
        (is (some #(.contains (.toLowerCase ^String %) "heart") active-terms)
            "An overlapping concept should have an active description containing 'heart'")
        (is (some #(not (.contains (.toLowerCase ^String %) "heart")) active-terms)
            "An overlapping concept should also have an active description not containing 'heart'")))))

(deftest ^:live test-ecl-parses
  (is (hermes/valid-ecl? "<  64572001 |Disease|  {{ term = \"heart\" }}"))
  (is (hermes/valid-ecl? "<  64572001 |Disease|  {{ term = \"hjärt\" }}")
      "2-byte UTF-8 in terms")
  (is (hermes/valid-ecl? "<  64572001 |Disease|  {{ term = \"麻疹\" }}")
      "3-byte UTF-8 in terms")
  (testing "ECL 2.3"
    (is (hermes/valid-ecl? "^R 73211009 |Diabetes mellitus|") "refsetContainingAny")
    (is (hermes/valid-ecl? "<< 73211009 {{ C active = * }}") "active wildcard in a concept filter")
    (is (hermes/valid-ecl? "<< 73211009 {{ D active = * }}") "active wildcard in a description filter")
    (is (hermes/valid-ecl? "^ 991411000000109 {{ M active = * }}") "active wildcard in a member filter")
    (is (hermes/valid-ecl? "< 763158003: 1142135004 = \"2\\*\"") "concrete string with an escaped *")))

(deftest ^:live test-top-of-set
  (let [concept-ids (hermes/ecl->concept-ids *svc* " <  386617003 |Digestive system finding|  .  363698007 |Finding site|")
        r1 (hermes/ecl->concept-ids *svc* " !!> ( <  386617003 |Digestive system finding|  .  363698007 |Finding site|  )")
        r2 (hermes/ecl->concept-ids *svc* " ( <  386617003 |Digestive system finding|  .  363698007 |Finding site|  )
                                   MINUS < ( <  386617003 |Digestive system finding|  .  363698007 |Finding site|  )")
        r3 (store/top-leaves (.-store *svc*) concept-ids)]  ;; calculate in a different way, albeit slower, to check result
    (is (= r1 r2) "top of set !!> operator should be equivalent to removing descendants via a MINUS clause")
    (is (= r1 r3) "top of set !!> operator in ECL should return same concept ids as store/top-leaves"))
  (testing "Top of the wildcard"
    (let [results (hermes/ecl->concept-ids *svc* "!!> *")]
      (is (= results (hermes/ecl->concept-ids *svc* "!!> (*)")))
      (is (contains? results snomed/Root))
      (is (not (contains? results 24700007)) "Multiple sclerosis has ancestors")))
  (is (= #{24700007} (hermes/ecl->concept-ids *svc* "!!> 24700007")) "The top of a single concept is that concept"))

(deftest ^:live test-bottom-of-set
  (let [concept-ids (hermes/ecl->concept-ids *svc* "!!< ( >>  45133009 |Neurotoxic shellfish poisoning|  AND ^  991411000000109 |Emergency care diagnosis simple reference set|)")
        r1 (hermes/ecl->concept-ids *svc* "!!< ( >>  45133009 |Neurotoxic shellfish poisoning| AND ^991411000000109 |Emergency care diagnosis simple reference set|)")
        minus-concept-ids (hermes/ecl->concept-ids *svc* "> (>> 45133009 |Neurotoxic shellfish poisoning|  AND ^  991411000000109 |Emergency care diagnosis simple reference set|)")
        r2 (set/difference concept-ids minus-concept-ids)
        r3 (store/leaves (.-store *svc*) concept-ids)]
    (is (= r1 r2 r3) "bottom of set !!< operator in ECL should return same concept ids as store/leaves"))
  (testing "Bottom of a set that includes its own ancestors, as the wildcard does, is that set without the parents of its members"
    (is (= (hermes/ecl->concept-ids *svc* "!!< (>> (<< 24700007))")
           (hermes/ecl->concept-ids *svc* "(>> (<< 24700007)) MINUS >! (>> (<< 24700007))"))))
  (is (= #{24700007} (hermes/ecl->concept-ids *svc* "!!< 24700007")) "The bottom of a single concept is that concept"))

(defn some-concrete-value?
  "Returns whether a concept's concrete values match the value specified."
  ([concept-id value]
   (->> (store/concrete-values (:store *svc*) concept-id)
        (some #(= value (:value %)))))
  ([concept-id type-id value]
   (->> (store/concrete-values (:store *svc*) concept-id)
        (filter #(= type-id (:typeId %)))
        (some #(= value (:value %))))))

(deftest ^:live test-concrete
  (let [r1 (hermes/expand-ecl *svc* "< 763158003 |Medicinal product (product)| :
     411116001 |Has manufactured dose form (attribute)|  = <<  385268001 |Oral dose form (dose form)| ,
    {    <<  127489000 |Has active ingredient (attribute)|  = <<  372687004 |Amoxicillin (substance)| ,
          1142135004 |Has presentation strength numerator value (attribute)|  = #250,
         732945000 |Has presentation strength numerator unit (attribute)|  =  258684004 |milligram (qualifier value)|}")
        r2 (hermes/expand-ecl *svc* "*: 1142135004 = #250000")]
    (is (pos? (count r1)) "No results found for ECL expression containing concrete values")
    (is (pos? (count r2)) "No results found for ECL expression containing concrete values")
    (is (every? true? (map #(some-concrete-value? (:conceptId %) 1142135004 "#250") r1)))
    (is (every? true? (map #(some-concrete-value? (:conceptId %) 1142135004 "#250000") r2))))
  (testing "String values in an attribute refinement"
    (let [constraint (fn [s] (->> (zip/xml-zip (ecl/ecl-parser s))
                                  (iterate zip/next)
                                  (some #(when (= :eclAttribute (:tag (zip/node %)))
                                           (ecl/extract-attribute-constraint *svc* %)))))]
      (is (= [:= #{1142135004} "2*"] (constraint "< 763158003: 1142135004 = \"2\\*\""))
          "A concrete string is an exact string, with its escapes removed")
      (is (= [:any-of #{1142135004} [[:= "a"] [:= "b"]]] (constraint "< 763158003: 1142135004 = (\"a\" \"b\")"))
          "A concrete string set")
      (is (= [:wild #{1142135004} "2*"] (constraint "< 763158003: 1142135004 = wild:\"2*\""))
          "The v2.2 wildcard form still parses"))))

(deftest ^:live test-concrete-comparison-operators
  (let [s-eq  (hermes/ecl->concept-ids *svc*
                 "< 27658006: { << 127489000 = << 372687004, 1142135004 = #250 }")
        s-neq (hermes/ecl->concept-ids *svc*
                 "< 27658006: { << 127489000 = << 372687004, 1142135004 != #250 }")
        s-gt  (hermes/ecl->concept-ids *svc*
                 "< 27658006: { << 127489000 = << 372687004, 1142135004 > #250 }")
        s-lt  (hermes/ecl->concept-ids *svc*
                 "< 27658006: { << 127489000 = << 372687004, 1142135004 < #250 }")
        s-gte (hermes/ecl->concept-ids *svc*
                 "< 27658006: { << 127489000 = << 372687004, 1142135004 >= #250 }")
        s-lte (hermes/ecl->concept-ids *svc*
                 "< 27658006: { << 127489000 = << 372687004, 1142135004 <= #250 }")]
    (testing "All operators return results"
      (is (seq s-eq) "= #250 should return results")
      (is (seq s-neq) "!= #250 should return results")
      (is (seq s-gt) "> #250 should return results")
      (is (seq s-lt) "< #250 should return results")
      (is (seq s-gte) ">= #250 should return results")
      (is (seq s-lte) "<= #250 should return results"))
    (testing "Set relationships between operators"
      (is (= s-gte (set/union s-gt s-eq)) ">= should equal union of > and =")
      (is (= s-lte (set/union s-lt s-eq)) "<= should equal union of < and =")
      (is (empty? (set/intersection s-gt s-lt)) "> and < should be disjoint")
      (is (empty? (set/intersection s-gt s-eq)) "> and = should be disjoint")
      (is (empty? (set/intersection s-lt s-eq)) "< and = should be disjoint"))
    (testing "Concrete value verification for = results"
      (is (every? #(some-concrete-value? % 1142135004 "#250") s-eq)
          "All = #250 results should have concrete value #250 for type 1142135004")))
  (testing "Decimal concrete values"
    ;; 62.5mg is a clavulanate strength, which appears within co-amoxiclav
    ;; (amoxicillin-containing) products, so this narrower base still exercises
    ;; decimal parsing.
    (let [results (hermes/expand-ecl *svc* "< 27658006: 1142135004 = #62.5")]
      (is (seq results) "= #62.5 should return results for products with that strength")
      (is (every? #(some-concrete-value? (:conceptId %) 1142135004 "#62.5") results)
          "All results should have concrete value #62.5"))))

(deftest ^:live test-concept-active-filter-aliases
  (testing "Official examples 9.4.1-9.4.4: numeric active aliases should match boolean forms"
    ;; hermes only indexes IS-A relationships for active concepts, so
    ;; `<< X {{ C active = false }}` always returns empty. The aliases test
    ;; still exercises the parser and evaluator; `active-true` carries the
    ;; non-empty precondition that gives the equivalence assertion meaning.
    (let [unfiltered     (hermes/ecl->concept-ids *svc* "<< 24700007")
          active-true    (hermes/ecl->concept-ids *svc* "<< 24700007 {{ C active = true }}")
          active-one     (hermes/ecl->concept-ids *svc* "<< 24700007 {{ C active = 1 }}")
          inactive-false (hermes/ecl->concept-ids *svc* "<< 24700007 {{ C active = false }}")
          inactive-zero  (hermes/ecl->concept-ids *svc* "<< 24700007 {{ C active = 0 }}")]
      (is (seq active-true) "precondition: MS has active descendants")
      (is (= active-true active-one)
          "C active = 1 should be equivalent to C active = true")
      (is (= active-true unfiltered)
          "Active descendants filter should not narrow unfiltered descendants — hermes only indexes active IS-A")
      (is (= inactive-false inactive-zero)
          "C active = 0 should be equivalent to C active = false")
      (is (empty? inactive-false)
          "no inactive MS descendants reachable through active-only IS-A index")))
  (testing "active = * keeps active and inactive concepts"
    (let [with-history (hermes/ecl->concept-ids *svc* "<< 24700007 {{ +HISTORY }}")]
      (is (some #(not (:active (hermes/concept *svc* %))) with-history) "precondition: the history supplement adds inactive concepts")
      (is (= with-history (hermes/ecl->concept-ids *svc* "(<< 24700007 {{ +HISTORY }}) {{ C active = * }}"))))))

(deftest ^{:live true :uk true} test-dialect-filter
  ;; Use clinical findings as a base: the UK edition ships concepts that have
  ;; en-GB dialect descriptions but no en-US descriptions, so `gb-only` is
  ;; known to be non-empty. This makes the dialect filter demonstrably
  ;; narrowing rather than trivially a subset. Verify at description level,
  ;; since dialect (language) refset members are keyed by description id.
  (when (and (contains? (hermes/installed-reference-sets *svc*) 999001261000000100)
             (contains? (hermes/installed-reference-sets *svc*) 900000000000508004))
    (let [base    "< 404684003"
          all     (hermes/ecl->concept-ids *svc* base)
          gb      (hermes/ecl->concept-ids *svc* (str base " {{ D dialectId = 999001261000000100 }}"))
          us      (hermes/ecl->concept-ids *svc* (str base " {{ D dialectId = 900000000000508004 }}"))
          gb-only (set/difference gb us)
          refset-members (fn [desc-id refset-id]
                           (hermes/component-refset-items *svc* desc-id refset-id))]
      (is (seq gb) "en-GB dialect should return results")
      (is (seq us) "en-US dialect should return results")
      (is (set/subset? gb all) "dialect-filtered set is a subset of unfiltered")
      (is (set/subset? us all) "dialect-filtered set is a subset of unfiltered")
      (is (seq gb-only)
          "UK edition should contain concepts with en-GB but no en-US descriptions")
      (doseq [cid (take 3 gb-only)]
        (let [desc-ids (map :id (hermes/descriptions *svc* cid))]
          (is (some #(seq (refset-members % 999001261000000100)) desc-ids)
              (str "gb-only concept " cid " should have at least one description in en-GB"))
          (is (not-any? #(seq (refset-members % 900000000000508004)) desc-ids)
              (str "gb-only concept " cid " should have no description in en-US")))))))

(deftest ^{:live true :uk true} test-dialect-filter-alias
  (testing "Official dialect alias syntax should match the corresponding dialectId filter"
    (when (contains? (hermes/installed-reference-sets *svc*) 999001261000000100)
      (let [by-alias (hermes/ecl->concept-ids *svc* "<< 24700007 {{ D dialect = en-gb }}")
            by-id    (hermes/ecl->concept-ids *svc* "<< 24700007 {{ D dialectId = 999001261000000100 }}")]
        (is (= by-alias by-id)
            "Dialect aliases should expand to the same filter as dialectId")))))

(deftest ^:live test-attributes
  (let [ecl-1 "<  19829001 |Disorder of lung| :   116676008 |Associated morphology|  = <<  79654002 |Edema|"
        ecl-2 "<  19829001 |Disorder of lung| :   116676008 |Associated morphology|  = (<< (* {{ D term = \"zzzzzzzzzzz\"}}))" ;; should be empty result
        result-1 (seq (hermes/expand-ecl *svc* ecl-1))
        result-2 (seq (hermes/expand-ecl *svc* ecl-2))]
    (is result-1 "Expected results")
    (is (not result-2) "If attribute value matches nothing, should return empty")))

(deftest ^:live test-same-group-matching
  (testing "Attribute groups enforce same-group semantics"
    ;; 392259005: amoxicillin 875mg / clavulanate 125mg oral product
    ;; Group 1: amoxicillin ingredient + strength 875
    ;; Group 2: clavulanate ingredient + strength 125
    ;; With correct same-group matching, {ingredient=amoxicillin, strength<250}
    ;; must NOT match because no single group has both amoxicillin AND strength <250.
    (let [in-same-group (hermes/ecl->concept-ids *svc*
                          "< 27658006: { << 127489000 = << 372687004, 1142135004 > #250 }")
          cross-group   (hermes/ecl->concept-ids *svc*
                          "< 27658006: { << 127489000 = << 372687004, 1142135004 < #250 }")]
      (is (in-same-group 392259005)
          "Group 1 has amoxicillin with strength 875 (>250) — should match")
      (is (not (cross-group 392259005))
          "No single group has amoxicillin AND strength <250 — cross-group must not match")))
  (testing "Grouped != uses raw relationship targets"
    (let [results (hermes/ecl->concept-ids *svc*
                    "< 27658006: { << 127489000 = << 372687004, << 127489000 != << 105590001 }")]
      (is (not (results 392259005))
          "Amoxicillin is a subtype of Substance, so grouped != << Substance must not match")))
  (testing "Disjunction and nesting within a group"
    (let [ids #(hermes/ecl->concept-ids *svc* %)]
      (is (= (ids "< 27658006: { << 127489000 = << 372687004 OR 1142135004 = #125 }")
             (ids "< 27658006: { << 127489000 = << 372687004 } OR { 1142135004 = #125 }")))
      (is (= (ids "< 27658006: { (<< 127489000 = << 372687004, 1142135004 = #125) }")
             (ids "< 27658006: { << 127489000 = << 372687004, 1142135004 = #125 }")))
      (is (= (ids "< 27658006: { (<< 127489000 = << 372687004, 1142135004 = #125) OR 1142135004 = #875 }")
             (ids "< 27658006: { << 127489000 = << 372687004, 1142135004 = #125 } OR { 1142135004 = #875 }")))))
  (testing "A group refinement composes with AND, MINUS and OR"
    (let [ids   #(hermes/ecl->concept-ids *svc* %)
          group "(< 763158003 : { << 127489000 = << 372687004, 1142135004 > #250 })"
          x     (ids "< 27658006")
          g     (ids group)]
      (is (seq (set/intersection x g)) "precondition: some amoxicillin products match the group")
      (is (= (set/intersection x g) (ids (str "< 27658006 AND " group))))
      (is (= (set/difference x g) (ids (str "< 27658006 MINUS " group))))
      (is (= (set/union (ids "<< 24700007") (set/intersection x g))
             (ids (str "<< 24700007 OR (< 27658006 AND " group ")"))))
      (is (= (set/difference x (ids "< 27658006 : [2..*] { << 127489000 = < 105590001 }"))
             (ids "< 27658006 AND (< 763158003 : [0..1] { << 127489000 = < 105590001 })"))
          "[0..1] excludes only the concepts with two or more matching groups"))))

(deftest ^:live test-ungrouped-not-equals-existential
  (testing "Ungrouped != is existential: concept must have the attribute, with at least one value outside the target set"
    ;; 392259005 is amoxicillin 875mg / clavulanate 125mg — it has two
    ;; active ingredient values (amoxicillin and clavulanate). Ungrouped !=
    ;; should match because clavulanate is NOT a subtype of amoxicillin.
    (let [results (hermes/ecl->concept-ids *svc*
                    "< 27658006 |Amoxicillin-containing product| : << 127489000 |Has active ingredient| != << 372687004 |Amoxicillin|")]
      (is (seq results) "Ungrouped != should return products with non-amoxicillin ingredients")
      (is (results 392259005) "Amoxicillin/clavulanate product should match because clavulanate != amoxicillin")))
  (testing "Ungrouped != must not include concepts without the attribute"
    ;; 24700007 (MS) has no 'has active ingredient' attribute
    (let [results (hermes/ecl->concept-ids *svc*
                    "<< 24700007 |Multiple sclerosis| : << 127489000 |Has active ingredient| != << 372687004 |Amoxicillin|")]
      (is (empty? results)
          "MS has no ingredient attribute — must not match ungrouped !=")))
  (testing "Ungrouped != includes concepts with both matching and non-matching values"
    ;; 392259005 has both amoxicillin (in target set) and clavulanate (not in target set).
    ;; With existential semantics, it should appear in BOTH = and != result sets.
    (let [eq-results  (hermes/ecl->concept-ids *svc*
                        "< 27658006 : << 127489000 = << 372687004 |Amoxicillin|")
          neq-results (hermes/ecl->concept-ids *svc*
                        "< 27658006 : << 127489000 != << 372687004 |Amoxicillin|")
          overlap     (set/intersection eq-results neq-results)]
      (is (seq eq-results) "= should return amoxicillin products")
      (is (seq neq-results) "!= should return non-amoxicillin products")
      (is (overlap 392259005)
          "Combo product should appear in both = and != results (existential semantics)")
      ;; Also verify != is NOT the simple complement of =
      (let [all-products (hermes/ecl->concept-ids *svc* "< 27658006")]
        (is (not= neq-results (set/difference all-products eq-results))
            "!= must not be the simple complement of = (would wrongly include products without any ingredient)")))))

(deftest ^:live test-history-profiles
  (let [base  (hermes/ecl->concept-ids *svc* "<< 195967001 |Asthma|")
        h-min (hermes/ecl->concept-ids *svc* "<< 195967001 |Asthma| {{+HISTORY-MIN}}")
        h-mod (hermes/ecl->concept-ids *svc* "<< 195967001 |Asthma| {{+HISTORY-MOD}}")
        h-max (hermes/ecl->concept-ids *svc* "<< 195967001 |Asthma| {{+HISTORY-MAX}}")
        h-all (hermes/ecl->concept-ids *svc* "<< 195967001 |Asthma| {{+HISTORY}}")]
    (is (set/subset? base h-min) "HISTORY-MIN should include all active concepts")
    (is (set/subset? h-min h-mod) "HISTORY-MOD should include everything from HISTORY-MIN")
    (is (set/subset? h-mod h-max) "HISTORY-MAX should include everything from HISTORY-MOD")
    (is (set/subset? h-max h-all) "HISTORY should include everything from HISTORY-MAX")
    ;; Proper-subset assertions: without these, a no-op implementation that
    ;; returned `base` for every profile would pass the subset chain.
    (is (< (count base) (count h-min))
        "HISTORY-MIN should add inactive concepts beyond base")
    (is (< (count h-min) (count h-mod))
        "HISTORY-MOD should strictly extend HISTORY-MIN")
    (is (< (count h-mod) (count h-max))
        "HISTORY-MAX should strictly extend HISTORY-MOD")
    (is (= h-max h-all)
        "HISTORY (no profile suffix) should alias HISTORY-MAX in this implementation")))


(deftest ^:live test-chained-dot-notation
  (let [sites        (hermes/ecl->concept-ids *svc*
                       "< 19829001 |Disorder of lung| . 363698007 |Finding site|")
        site-parents (hermes/ecl->concept-ids *svc*
                       "< 19829001 |Disorder of lung| . 363698007 |Finding site| . 116680003 |Is a|")]
    (is (seq sites) "Single dot should return finding sites for lung disorders")
    (is (seq site-parents) "Chained dot should return IS-A parents of those finding sites")))

(deftest ^:live test-ungrouped-not-equals-with-conjunction
  (testing "!= AND = finds multi-ingredient products"
    (let [results (hermes/ecl->concept-ids *svc*
                    "< 27658006 : << 127489000 = << 372687004 AND << 127489000 != << 372687004")]
      (is (results 392259005))))
  (testing "!= composes with AND and MINUS"
    (let [ids     #(hermes/ecl->concept-ids *svc* %)
          refined "(< 763158003 : << 127489000 != << 372687004)"
          x       (ids "< 27658006")
          ne      (ids refined)]
      (is (seq (set/intersection x ne)) "precondition: some amoxicillin products have another ingredient")
      (is (= (set/intersection x ne) (ids (str "< 27658006 AND " refined))))
      (is (= (set/difference x ne) (ids (str "< 27658006 MINUS " refined)))))))

(deftest ^:live test-base-query-narrowing-correctness
  (let [narrow (hermes/ecl->concept-ids *svc*
                 "< 27658006 : << 127489000 != << 372687004")
        broad  (hermes/ecl->concept-ids *svc*
                 "<< 27658006 : << 127489000 != << 372687004")]
    (is (set/subset? narrow broad))
    (is (not (narrow 27658006)))))

(deftest ^:live test-wildcard-equivalences
  (testing "<< *, >> *, <<! *, >>! * should all produce match-all queries"
    (is (search/q-match-all? (ecl/parse *svc* "<< *"))
        "<< * should produce MatchAllDocsQuery")
    (is (search/q-match-all? (ecl/parse *svc* ">> *"))
        ">> * should produce MatchAllDocsQuery")
    (is (search/q-match-all? (ecl/parse *svc* "<<! *"))
        "<<! * should produce MatchAllDocsQuery (every concept is child-or-self of some concept)")
    (is (search/q-match-all? (ecl/parse *svc* ">>! *"))
        ">>! * should produce MatchAllDocsQuery (every concept is parent-or-self of some concept)"))
  (testing "< * and <! * should produce the same query"
    (is (= (ecl/parse *svc* "< *") (ecl/parse *svc* "<! *"))
        "< * and <! * should be equivalent (all concepts except root)"))
  (testing "> * and >! * are the concepts with a subtype"
    (let [non-leaf (hermes/ecl->concept-ids *svc* "> *")]
      (is (= non-leaf (hermes/ecl->concept-ids *svc* ">! *")))
      (is (contains? non-leaf 24700007) "Multiple sclerosis has subtypes")
      (is (not (contains? non-leaf 426373005)) "Relapsing remitting multiple sclerosis has none"))))

(deftest ^:live test-wildcard-attribute-subset-invariant
  (testing "`* = V` must be a superset of `A = V` for any specific attribute A"
    (let [wild (hermes/ecl->concept-ids *svc* "< 19829001 : * = 79654002")
          spec (hermes/ecl->concept-ids *svc* "< 19829001 : 116676008 = 79654002")]
      (is (seq spec) "specific-attribute query must return results for the invariant to be meaningful")
      (is (set/subset? spec wild)
          "concepts matching a specific-attribute refinement must also match the wildcard"))))

(deftest ^:live test-wildcard-attribute-excludes-isa
  (testing "`* = V` must not treat IS-A as a wildcard attribute"
    ;; IS-A is beneath 246061005 |Attribute| but is deliberately removed from
    ;; the literal wildcard type set. If it were included, every direct child
    ;; of V would appear in
    ;; `< V : * = V` via its `IS-A → V` relationship — producing a result
    ;; polluted with all direct children of V regardless of attribute semantics.
    (let [direct-children (hermes/ecl->concept-ids *svc* "<! 19829001 |Disorder of lung|")
          wild            (hermes/ecl->concept-ids *svc* "< 19829001 |Disorder of lung| : * = 19829001 |Disorder of lung|")]
      (is (seq direct-children) "precondition: 19829001 must have direct IS-A children")
      (is (not (set/subset? direct-children wild))
          "direct IS-A children of V must not uniformly appear in `< V : * = V` — IS-A is not an ECL attribute"))))

(deftest ^:live test-grouped-wildcard-attribute
  (testing "`{ * = V }` must be a superset of `{ A = V }` for any specific attribute A"
    (let [wild (hermes/ecl->concept-ids *svc* "<< 24700007 : { * = 79654002 }")
          spec (hermes/ecl->concept-ids *svc* "<< 24700007 : { 116676008 = 79654002 }")]
      (is (set/subset? spec wild)
          "specific-attribute group results must be a subset of wildcard group results"))))

(deftest ^:live test-attribute-type-resolution
  (testing "ECL permits 116680003 |Is a| as an explicit attribute name"
    ;; IS-A is not a descendant of 410662002, so the umbrella wrongly rejected it.
    (let [direct-children (hermes/ecl->concept-ids *svc* "<! 19829001 |Disorder of lung|")
          via-isa (hermes/ecl->concept-ids *svc* "< 19829001 |Disorder of lung| : 116680003 = 19829001 |Disorder of lung|")]
      (is (seq via-isa) "explicit IS-A refinement must resolve, not throw")
      (is (= direct-children via-isa)))))

(deftest ^:live test-attribute-name-exceeding-lucene-clause-limit
  (testing "refinements that each fit within the clause limit can be combined"
    ;; `<< 762705008` resolves to over a hundred types, so eight groups
    ;; together exceed maxClauseCount, though each alone does not
    (let [ecl (apply str "< 27658006 : "
                     (interpose ", " (map #(str "{ << 762705008 = << " % " }")
                                          [372687004 395938000 387517004 387458008 387207008 373254001 387362001 386849001])))]
      (is (set? (hermes/ecl->concept-ids *svc* ecl))))))

(deftest ^:live test-allowed-wildcard-attribute-types
  (let [types (ecl/allowed-wildcard-attribute-types *svc*)]
    (is (contains? types 367565008)
        "descendants of 246061005 |Attribute| outside the concept model hierarchy must be allowed")
    (is (not (contains? types snomed/IsA))
        "116680003 |Is a| must be removed from literal wildcard types")))

;; Hand-crafted properties modelling concept 392259005
;; (amoxicillin 875mg / clavulanate 125mg oral product)
;; Group 1: amoxicillin (372687004) with strength #875
;; Group 2: clavulanate (395938000) with strength #125
(def ^:private test-properties
  {0 {116680003 #{778315007}}
   1 {762949000 #{372687004}
      1142135004 #{"#875"}
      732945000 #{258684004}}
   2 {762949000 #{395938000}
      1142135004 #{"#125"}
      732945000 #{258684004}}})

(def ^:private mixed-expression-properties
  {1 {762949000 #{372687004 395938000}}})

(def ^:private mixed-concrete-properties
  {1 {1142135004 #{"#875" "#125"}}})

(def ^:private typed-concrete-properties
  {1 {762949000 #{"\"abc\""}
      1142135004 #{"true"}
      732945000 #{"false"}}})

(def ^:private group-zero-only-properties
  {0 {116680003 #{778315007}}})

(deftest ^:live test-satisfies-group-constraints
  (testing "Conjunction of expression and concrete constraints"
    (is (ecl/group-constraints-satisfied? test-properties
          [[:in #{762949000} #{372687004}]
           [:> #{1142135004} 250.0]])
        "Group 1 has amoxicillin AND strength 875 > 250")
    (is (not (ecl/group-constraints-satisfied? test-properties
               [[:in #{762949000} #{372687004}]
                [:< #{1142135004} 250.0]]))
        "No single group has amoxicillin AND strength < 250")
    (is (ecl/group-constraints-satisfied? test-properties
          [[:in #{762949000} #{395938000}]
           [:< #{1142135004} 250.0]])
        "Group 2 has clavulanate AND strength 125 < 250"))
  (testing "Numeric comparison operators"
    (is (ecl/group-constraints-satisfied? test-properties
          [[:= #{1142135004} 875.0]]))
    (is (ecl/group-constraints-satisfied? test-properties
          [[:>= #{1142135004} 875.0]]))
    (is (not (ecl/group-constraints-satisfied? test-properties
               [[:> #{1142135004} 875.0]]))
        "875 is not > 875")
    (is (ecl/group-constraints-satisfied? test-properties
          [[:< #{1142135004} 875.0]])
        "Group 2 has 125 < 875")
    (is (ecl/group-constraints-satisfied? test-properties
          [[:<= #{1142135004} 125.0]]))
    (is (not (ecl/group-constraints-satisfied? test-properties
               [[:< #{1142135004} 125.0]]))
        "125 is not < 125")
    (is (ecl/group-constraints-satisfied? test-properties
          [[:!= #{1142135004} 875.0]])
        "Group 2 has 125 which != 875")
    (is (ecl/group-constraints-satisfied? test-properties
          [[:!= #{1142135004} 999.0]])
        "Both groups have values (875, 125) that differ from 999")
    (is (not (ecl/group-constraints-satisfied? test-properties
               [[:!= #{100000102} 999.0]]))
        "!= requires a value to exist that differs")
    (is (not (ecl/group-constraints-satisfied? test-properties
               [[:= #{100000102} 999.0]]))
        "= requires a value to exist that matches"))
  (testing "Set membership operators"
    (is (ecl/group-constraints-satisfied? test-properties
          [[:in #{762949000} #{372687004 395938000}]])
        "Both groups have an ingredient in the set")
    (is (ecl/group-constraints-satisfied? test-properties
          [[:not-in #{762949000} #{372687004}]])
        "Group 2 has clavulanate which is not in #{amoxicillin}")
    (is (ecl/group-constraints-satisfied?
          mixed-expression-properties
          [[:not-in #{762949000} #{372687004}]])
        "!= is existential within a group: one non-matching value is enough even if a matching value also exists")
    (is (not (ecl/group-constraints-satisfied?
               mixed-expression-properties
               [[:not-in #{762949000} #{372687004 395938000}]]))
        "!= should fail when all values are within the exclusion set")
    (is (not (ecl/group-constraints-satisfied?
               mixed-expression-properties
               [[:not-in #{762949000} #{372687004 395938000 24700007}]]))
        "!= should fail when every actual value is excluded, even if the exclusion set has extras")
    (is (not (ecl/group-constraints-satisfied?
               {1 {999 #{1}}}
               [[:not-in #{762949000} #{372687004}]]))
        "!= must not match when the constrained attribute is absent from the group")
    (is (not (ecl/group-constraints-satisfied?
               {1 {762949000 #{372687004}}}
               [[:not-in #{762949000} #{372687004 387562000 105590001}]]))
        "!= must evaluate raw relationship targets, not ancestor-expanded values")
    (is (not (ecl/group-constraints-satisfied? test-properties
               [[:not-in #{762949000} #{372687004 395938000}]]))
        "Both groups have ingredients in the exclusion set")
    (is (not (ecl/group-constraints-satisfied? test-properties
               [[:not-in #{762949000 1142135004} #{372687004 395938000}]]))
        "A concrete value is not a concept outside the exclusion set"))
  (testing "Minus operator"
    (is (ecl/group-constraints-satisfied? test-properties
          [[:minus #{762949000} #{372687004}]])
        "Group 2 has clavulanate which is outside the amoxicillin set")
    (is (ecl/group-constraints-satisfied?
          mixed-expression-properties
          [[:minus #{762949000} #{372687004}]])
        "MINUS is existential within a group: one value outside the exclusion set is enough")
    (is (not (ecl/group-constraints-satisfied?
               {1 {762949000 #{372687004}}}
               [[:minus #{762949000} #{372687004 387562000 105590001}]]))
        "MINUS must evaluate raw relationship targets, not ancestor-expanded values")
    (is (not (ecl/group-constraints-satisfied? test-properties
               [[:minus #{762949000} #{372687004 395938000}]]))
        "All ingredient values are in the exclusion set")
    (is (not (ecl/group-constraints-satisfied?
               {1 {999 #{1}}}
               [[:minus #{762949000} #{372687004}]]))
        "MINUS must not match when the constrained attribute is absent from the group"))
  (testing "In operator"
    (is (ecl/group-constraints-satisfied?
          mixed-expression-properties
          [[:in #{762949000} #{372687004}]])
        "A mixed group should satisfy :in when any actual value is in the target set")
    (is (not (ecl/group-constraints-satisfied?
               mixed-expression-properties
               [[:in #{762949000} #{24700007}]]))
        ":in should fail when no actual values are in the target set")
    (is (not (ecl/group-constraints-satisfied?
               {1 {999 #{1}}}
               [[:in #{762949000} #{372687004}]]))
        ":in must not match when the constrained attribute is absent from the group"))
  (testing "Concrete equality and inequality with mixed values"
    (is (ecl/group-constraints-satisfied?
          mixed-concrete-properties
          [[:= #{1142135004} 875.0]])
        "Concrete equality should succeed when any value matches")
    (is (ecl/group-constraints-satisfied?
          mixed-concrete-properties
          [[:!= #{1142135004} 875.0]])
        "Concrete inequality should be existential within a group")
    (is (not (ecl/group-constraints-satisfied?
               {1 {1142135004 #{"#875"}}}
               [[:!= #{1142135004} 875.0]]))
        "Concrete inequality should fail when the only actual value equals the target")
    (is (not (ecl/group-constraints-satisfied?
               {1 {999 #{"#875"}}}
               [[:= #{1142135004} 875.0]]))
        "Concrete equality must not match when the constrained attribute is absent from the group"))
  (testing "Concrete ordering operators with mixed values"
    (is (ecl/group-constraints-satisfied?
          mixed-concrete-properties
          [[:> #{1142135004} 500.0]])
        "A mixed numeric group should satisfy > when any value matches")
    (is (ecl/group-constraints-satisfied?
          mixed-concrete-properties
          [[:< #{1142135004} 500.0]])
        "A mixed numeric group should satisfy < when any value matches")
    (is (ecl/group-constraints-satisfied?
          mixed-concrete-properties
          [[:>= #{1142135004} 875.0]])
        "A mixed numeric group should satisfy >= at the equality boundary")
    (is (ecl/group-constraints-satisfied?
          mixed-concrete-properties
          [[:<= #{1142135004} 125.0]])
        "A mixed numeric group should satisfy <= at the equality boundary")
    (is (not (ecl/group-constraints-satisfied?
               mixed-concrete-properties
               [[:> #{1142135004} 875.0]]))
        "Strict > should remain false at the equality boundary")
    (is (not (ecl/group-constraints-satisfied?
               mixed-concrete-properties
               [[:< #{1142135004} 125.0]]))
        "Strict < should remain false at the equality boundary")
    (is (not (ecl/group-constraints-satisfied?
               {1 {999 #{"#875"}}}
               [[:> #{1142135004} 500.0]]))
        "Ordering operators must not match when the constrained attribute is absent from the group"))
  (testing "String and boolean concrete values"
    (is (ecl/group-constraints-satisfied?
          typed-concrete-properties
          [[:= #{762949000} "abc"]])
        "String equality should match the unwrapped string value")
    (is (not (ecl/group-constraints-satisfied?
               typed-concrete-properties
               [[:!= #{762949000} "abc"]]))
        "String inequality should fail when the only value equals the target")
    (is (ecl/group-constraints-satisfied?
          typed-concrete-properties
          [[:!= #{762949000} "def"]])
        "String inequality should succeed when the stored value differs")
    (is (ecl/group-constraints-satisfied?
          typed-concrete-properties
          [[:= #{1142135004} true]])
        "Boolean true equality should match")
    (is (ecl/group-constraints-satisfied?
          typed-concrete-properties
          [[:= #{732945000} false]])
        "Boolean false equality should match")
    (is (ecl/group-constraints-satisfied?
          typed-concrete-properties
          [[:!= #{1142135004} false]])
        "Boolean inequality should succeed when the stored value differs")
    (is (ecl/group-constraints-satisfied?
          typed-concrete-properties
          [[:!= #{732945000} true]])
        "Boolean inequality should succeed for false != true")
    (is (ecl/group-constraints-satisfied? typed-concrete-properties [[:wild #{762949000} "a*"]]))
    (is (ecl/group-constraints-satisfied? typed-concrete-properties [[:wild #{762949000} "*b*"]]))
    (is (ecl/group-constraints-satisfied? typed-concrete-properties [[:wild #{762949000} "abc"]]))
    (is (not (ecl/group-constraints-satisfied? typed-concrete-properties [[:wild #{762949000} "b*"]]))
        "A wildcard search term must match the whole string")
    (is (ecl/group-constraints-satisfied? typed-concrete-properties [[:wild #{762949000} "A*"]])
        "A wildcard search term ignores case")
    (is (ecl/group-constraints-satisfied? {1 {762949000 #{"\"a*b\""}}} [[:wild #{762949000} "a\\*b"]])
        "An escaped asterisk in a wildcard search term is literal")
    (is (not (ecl/group-constraints-satisfied? typed-concrete-properties [[:= #{762949000} "ABC"]]))
        "String equality is case sensitive")
    (is (not (ecl/group-constraints-satisfied? typed-concrete-properties [[:not-wild #{762949000} "A*"]])))
    (is (not (ecl/group-constraints-satisfied? typed-concrete-properties [[:wild #{1142135004} "t*"]]))
        "A wildcard search term matches only string values")
    (is (ecl/group-constraints-satisfied? typed-concrete-properties [[:any-of #{762949000} [[:= "x"] [:wild "a*"]]]]))
    (is (ecl/group-constraints-satisfied? typed-concrete-properties [[:any-of #{762949000} [[:= "abc"] [:= "x"]]]]))
    (is (not (ecl/group-constraints-satisfied? typed-concrete-properties [[:any-of #{762949000} [[:= "x"] [:wild "b*"]]]])))
    (is (ecl/group-constraints-satisfied? typed-concrete-properties [[:none-of #{762949000} [[:= "x"] [:wild "b*"]]]]))
    (is (not (ecl/group-constraints-satisfied? typed-concrete-properties [[:none-of #{762949000} [[:= "x"] [:wild "a*"]]]])))
    (is (ecl/group-constraints-satisfied? typed-concrete-properties [[:not-wild #{762949000} "b*"]]))
    (is (not (ecl/group-constraints-satisfied? typed-concrete-properties [[:not-wild #{762949000} "a*"]])))
    (is (not (ecl/group-constraints-satisfied?
               {1 {999 #{"\"abc\""}}}
               [[:= #{762949000} "abc"]]))
        "Typed concrete equality must not match when the constrained attribute is absent from the group"))
  (testing "Wildcard operator"
    (is (ecl/group-constraints-satisfied? test-properties
          [[:* #{762949000} nil]])
        "Groups have ingredient values")
    (is (not (ecl/group-constraints-satisfied? test-properties
               [[:* #{100000102} nil]]))
        "No group has values for non-existent type")
    (is (not (ecl/group-constraints-satisfied? test-properties
               [[:* #{762949000 1142135004} nil {:min-value 2 :max-value 2}]]))
        "A concrete value is not a concept"))
  (testing "Group 0 never matches"
    (is (not (ecl/group-constraints-satisfied? test-properties
               [[:in #{116680003} #{778315007}]]))
        "IS-A in group 0 should not match"))
  (testing "Empty constraints match any non-zero group"
    (is (ecl/group-constraints-satisfied? test-properties [])
        "Vacuous truth: no constraints to fail")
    (is (not (ecl/group-constraints-satisfied? group-zero-only-properties []))
        "Empty constraints should still require a non-zero group to exist"))
  (testing "Conjunction requires one group to satisfy all constraints"
    (is (not (ecl/group-constraints-satisfied? test-properties
               [[:in #{762949000} #{372687004}]
                [:= #{1142135004} 125.0]]))
        "Constraints split across groups must not be combined"))
  (testing "Attribute cardinality within a group"
    (is (ecl/group-constraints-satisfied? mixed-expression-properties
          [[:in #{762949000} #{372687004 395938000} {:min-value 2 :max-value 2}]])
        "The group has exactly two matching ingredients")
    (is (not (ecl/group-constraints-satisfied? mixed-expression-properties
               [[:in #{762949000} #{372687004 395938000} {:min-value 1 :max-value 1}]]))
        "The group has two matching ingredients, not one")
    (is (ecl/group-constraints-satisfied? test-properties
          [[:in #{762949000} #{372687004} {:min-value 0 :max-value 0}]])
        "Group 2 has no amoxicillin")
    (is (not (ecl/group-constraints-satisfied? mixed-expression-properties
               [[:in #{762949000} #{372687004} {:min-value 0 :max-value 0}]]))
        "The only group has amoxicillin")
    (is (ecl/group-constraints-satisfied? test-properties
          [[:not-in #{762949000} #{372687004} {:min-value 0 :max-value 0}]])
        "Group 1 has no ingredient other than amoxicillin")
    (is (ecl/group-constraints-satisfied? mixed-concrete-properties
          [[:> #{1142135004} 100.0 {:min-value 2 :max-value 2}]])
        "The group has two strengths over 100"))
  (testing "Disjunction and nesting within a group"
    (is (ecl/group-constraints-satisfied? test-properties
          [[:or [:in #{762949000} #{100000102}] [:= #{1142135004} 125.0]]])
        "Group 2 satisfies the second operand")
    (is (not (ecl/group-constraints-satisfied? test-properties
               [[:or [:in #{762949000} #{100000102}] [:= #{1142135004} 999.0]]]))
        "No group satisfies either operand")
    (is (ecl/group-constraints-satisfied? test-properties
          [[:or [:and [:in #{762949000} #{372687004}] [:= #{1142135004} 875.0]]
                [:in #{762949000} #{100000102}]]])
        "Group 1 satisfies the nested conjunction")
    (is (not (ecl/group-constraints-satisfied? test-properties
               [[:or [:and [:in #{762949000} #{372687004}] [:= #{1142135004} 125.0]]
                     [:in #{762949000} #{100000102}]]]))
        "A nested conjunction must be satisfied within one group"))
  (testing "Count of matching groups"
    (is (= 2 (ecl/matching-group-count test-properties [[:* #{762949000} nil]])))
    (is (= 1 (ecl/matching-group-count test-properties [[:in #{762949000} #{372687004}]])))
    (is (= 0 (ecl/matching-group-count test-properties [[:in #{762949000} #{100000102}]])))
    (is (= 0 (ecl/matching-group-count group-zero-only-properties []))
        "Group 0 is never counted"))
  (testing "Numeric ordering on non-numeric concrete values throws"
    (is (thrown? ClassCastException
          (ecl/group-constraints-satisfied?
            typed-concrete-properties
            [[:> #{762949000} 1.0]]))
        "Ordering comparisons should currently throw on non-numeric concrete values"))
  (testing "Wildcard attribute is restricted to the supplied allowed attribute types"
    (let [wildcard-attribute-types #{116676008 8653101000001104}]
      (is (not (ecl/group-constraints-satisfied?
                 {1 {367565008 #{79654002}}}
                 wildcard-attribute-types
                 [[:in :wildcard #{79654002}]]))
          "A type outside the allowed set must not satisfy `* = V`")
      (is (ecl/group-constraints-satisfied?
            {1 {116676008 #{79654002}}}
            wildcard-attribute-types
            [[:in :wildcard #{79654002}]])
          "An international attribute in the allowed set should satisfy `* = V`")
      (is (ecl/group-constraints-satisfied?
            {1 {8653101000001104 #{79654002}}}
            wildcard-attribute-types
            [[:in :wildcard #{79654002}]])
          "An extension attribute in the allowed set should satisfy `* = V`")
      (is (not (ecl/group-constraints-satisfied?
                 {1 {367565008 #{79654002}
                     116676008 #{99999999}}}
                 wildcard-attribute-types
                 [[:in :wildcard #{79654002}]]))
          "Values under disallowed types must not be counted toward `* = V`"))))

(deftest ^:live test-satisfies-ungrouped-constraint
  (testing "Ungrouped cardinality counts matching attributes in every group"
    (is (ecl/ungrouped-constraint-satisfied? test-properties
          [:in #{732945000} #{258684004} {:min-value 2 :max-value 2}])
        "Groups 1 and 2 each have the unit")
    (is (not (ecl/ungrouped-constraint-satisfied? test-properties
               [:in #{732945000} #{258684004} {:min-value 1 :max-value 1}])))
    (is (ecl/ungrouped-constraint-satisfied? test-properties
          [:in #{762949000} #{372687004} {:min-value 1 :max-value 1}])
        "Only group 1 has amoxicillin")
    (is (ecl/ungrouped-constraint-satisfied? test-properties
          [:in #{762949000} #{100000102} {:min-value 0 :max-value 0}]))
    (is (not (ecl/ungrouped-constraint-satisfied? test-properties
               [:in #{762949000} #{372687004} {:min-value 0 :max-value 0}]))))
  (testing "Ungrouped :not-in merges all groups"
    (is (ecl/ungrouped-constraint-satisfied? test-properties
          [:not-in #{762949000} #{372687004}])
        "Clavulanate in group 2 is not in #{amoxicillin}")
    (is (not (ecl/ungrouped-constraint-satisfied? test-properties
               [:not-in #{762949000} #{372687004 395938000}]))
        "Both ingredients are in the exclusion set"))
  (testing "Ungrouped :in spans all groups"
    (is (ecl/ungrouped-constraint-satisfied? test-properties
          [:in #{762949000} #{372687004}])
        "Amoxicillin is in group 1")
    (is (ecl/ungrouped-constraint-satisfied? test-properties
          [:in #{116680003} #{778315007}])
        "IS-A in group 0 should be visible to ungrouped evaluation"))
  (testing "Ungrouped constraint requires attribute presence"
    (is (not (ecl/ungrouped-constraint-satisfied? test-properties
               [:not-in #{100000102} #{372687004}]))
        "!= must not match when the attribute is absent")
    (is (not (ecl/ungrouped-constraint-satisfied? test-properties
               [:in #{100000102} #{372687004}]))
        "= must not match when the attribute is absent"))
  (testing "Ungrouped :* checks attribute presence across all groups"
    (is (ecl/ungrouped-constraint-satisfied? test-properties
          [:* #{116680003} nil])
        "IS-A exists in group 0")
    (is (not (ecl/ungrouped-constraint-satisfied? test-properties
               [:* #{100000102} nil]))
        "Non-existent type should not match"))
  (testing "Concept with no properties"
    (is (not (ecl/ungrouped-constraint-satisfied? {}
               [:not-in #{762949000} #{372687004}]))
        "Empty properties should not satisfy any constraint")))

(deftest ^:live test-any-group-satisfies
  (let [store (.-store *svc*)]
    ;; Constraints use fully realised target sets, while store data is checked
    ;; against raw grouped relationship targets.
    (testing "Amoxicillin + strength > 250"
      (is (ecl/concept-satisfies-group-constraints? *svc* 392259005
            [[:in #{762949000} #{372687004}]
             [:> #{1142135004} 250.0]])))
    (testing "Amoxicillin + strength < 250 — no single group"
      (is (not (ecl/concept-satisfies-group-constraints? *svc* 392259005
                 [[:in #{762949000} #{372687004}]
                  [:< #{1142135004} 250.0]]))))
    (testing "Clavulanate + strength < 250"
      (is (ecl/concept-satisfies-group-constraints? *svc* 392259005
            [[:in #{762949000} #{395938000}]
             [:< #{1142135004} 250.0]])))
    (testing "A substance ingredient must not satisfy != << Substance"
      (is (not (ecl/concept-satisfies-group-constraints? *svc* 392259005
                 [[:in #{762949000} #{372687004}]
                  [:not-in #{762949000} (store/all-children store 105590001)]]))))))

(comment
  (def ^:dynamic *svc* (hermes/open "snomed.db"))
  (ecl/parse *svc* " ^  447562003 |ICD-10 complex map reference set|  {{ M mapTarget = \"J45.9\" }}")
  (run-tests))
