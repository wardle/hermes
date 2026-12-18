(ns com.eldrix.hermes.search-bench
  "Regression-oriented search benchmarks. Each search runs twice: with
  Lucene's query cache switched off, which times the query itself, and with
  the default cache, as hermes runs in production. Either can regress on its
  own: Lucene 10 slowed `diabetes type 2` with the cache on, but not with it
  off."
  (:require [clojure.test :refer [deftest]]
            [com.eldrix.hermes.core :as hermes]
            [criterium.core :as crit])
  (:import (org.apache.lucene.search IndexSearcher)))

(def ^:private searches
  [{:title  "words: heart attack"
    :params {:s "heart attack" :max-hits 10}}
   {:title  "number token: diabetes type 2"
    :params {:s "diabetes type 2" :max-hits 10}}
   {:title  "two prefixes: mult scl"
    :params {:s "mult scl" :max-hits 10}}
   {:title  "one letter: a"
    :params {:s "a" :max-hits 10}}
   {:title  "constrained: asthma in << 404684003"
    :params {:s "asthma" :constraint "<< 404684003" :max-hits 10}}
   {:title  "misspelt, fuzzy fallback: diabtes"
    :params {:s "diabtes" :fallback-fuzzy 2 :max-hits 10}}])

(defn- bench-searches
  "Open the service at `snomed.db` and benchmark each search, printing
  `heading` first."
  [heading]
  (println (str "\n=== " heading))
  (with-open [svc (hermes/open "snomed.db")]
    (doseq [{:keys [title params]} searches]
      (println (str "\n*** " title))
      (crit/quick-bench (doall (hermes/search svc params))))))

(deftest ^:benchmark bench-search-uncached
  (let [cache (IndexSearcher/getDefaultQueryCache)]
    (IndexSearcher/setDefaultQueryCache nil)
    (try (bench-searches "search, query cache off")
         (finally (IndexSearcher/setDefaultQueryCache cache)))))

(deftest ^:benchmark bench-search-cached
  (bench-searches "search, default query cache"))

(comment
  (clojure.test/run-tests))
