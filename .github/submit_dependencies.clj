#!/usr/bin/env bb

(ns submit-dependencies
  "Submits the Clojure dependencies of hermes to GitHub's dependency graph, so
  that Dependabot raises alerts for them. GitHub does not read deps.edn.

    bb .github/submit_dependencies.clj            print a summary; send nothing
    bb .github/submit_dependencies.clj --json     print the snapshot; send nothing
    bb .github/submit_dependencies.clj --submit   send the snapshot

  Dependencies are resolved from origin/main, not from the working copy, because
  a snapshot names the commit it describes."
  (:require [babashka.cli :as cli]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import (java.time Instant)
           (java.time.temporal ChronoUnit)))

(def commit "origin/main")

(defn output [opts & args]
  (str/trim (:out (apply p/shell (assoc opts :out :string) args))))

(defn resolved-libs
  "Map of library to its resolved coordinate, for deps.edn at the commit given.
  Includes the :run alias, as the released uberjar does. Throws if resolution
  fails. -Srepro leaves out the user's own ~/.clojure/deps.edn."
  [sha]
  (fs/with-temp-dir [dir {}]
    (spit (str (fs/path dir "deps.edn")) (output {} "git" "show" (str sha ":deps.edn")))
    (edn/read-string (output {:dir (str dir)} "clojure" "-Srepro" "-X:deps" "list" ":aliases" "[:run]" ":format" ":edn"))))

(defn package-url
  "A library symbol may carry a Maven classifier: group/artifact$classifier."
  [lib {:mvn/keys [version]}]
  (let [[artifact classifier] (str/split (name lib) #"\$")]
    (cond-> (str "pkg:maven/" (namespace lib) "/" artifact "@" version)
      classifier (str "?classifier=" classifier))))

(defn manifest
  "Only Maven libraries are included: advisories do not cover git dependencies.
  A library that deps.edn names has the empty path among its :parents."
  [path libs]
  (let [maven    (into {} (filter (comp :mvn/version val)) libs)
        children (reduce-kv (fn [m lib {:keys [dependents]}]
                              (reduce #(update %1 %2 (fnil conj []) lib) m dependents))
                            {} maven)
        url      #(package-url % (maven %))]
    {:name     path
     :file     {:source_location path}
     :resolved (into (sorted-map)
                     (map (fn [[lib {:keys [parents]}]]
                            [(str lib)
                             {:package_url  (url lib)
                              :relationship (if (contains? parents []) "direct" "indirect")
                              :scope        "runtime"
                              :dependencies (sort (map url (children lib)))}]))
                     maven)}))

(defn snapshot
  "GitHub replaces the previous snapshot that has the same correlator and
  detector, so anything left out has its alerts closed."
  [sha]
  (let [scanned (str (.truncatedTo (Instant/now) ChronoUnit/SECONDS))]
    {:version   0
     :sha       sha
     :ref       "refs/heads/main"
     :job       {:correlator "hermes-clojure-dependencies" :id scanned}
     :detector  {:name    "hermes-submit-dependencies"
                 :version "1.0.0"
                 :url     "https://github.com/wardle/hermes"}
     :scanned   scanned
     :manifests {"deps.edn" (manifest "deps.edn" (resolved-libs sha))}}))

(defn print-summary [{:keys [sha manifests]}]
  (println "Commit" sha)
  (doseq [[path {:keys [resolved]}] manifests
          :let [{:strs [direct indirect]} (frequencies (map :relationship (vals resolved)))]]
    (println (format "%s: %d libraries (%d direct, %d indirect)"
                     path (count resolved) (or direct 0) (or indirect 0)))))

(defn submit [snapshot]
  (println (output {:in (json/generate-string snapshot)}
                   "gh" "api" "--method" "POST" "repos/wardle/hermes/dependency-graph/snapshots" "--input" "-")))

(let [opts     (cli/parse-opts *command-line-args* {:coerce {:json :boolean :submit :boolean} :restrict [:json :submit]})
      snapshot (snapshot (output {} "git" "rev-parse" commit))]
  (if (:json opts)
    (println (json/generate-string snapshot {:pretty true}))
    (print-summary snapshot))
  (when (:submit opts)
    (submit snapshot)))
