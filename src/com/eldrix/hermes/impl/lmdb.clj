; Copyright (c) 2020-2023 Mark Wardle and Eldrix Ltd
;
; This program and the accompanying materials are made available under the
; terms of the Eclipse Public License 2.0 which is available at
; http://www.eclipse.org/legal/epl-2.0.
;
; SPDX-License-Identifier: EPL-2.0
;;;;
(ns ^:no-doc com.eldrix.hermes.impl.lmdb
  "A backing key value store implemented using LMDB.

  LMDB has very fast read access, which makes it highly suitable as hermes
  operates principally in read-only mode. We use netty's direct buffers, and a
  shared pool because of allocation overhead compared to on-heap buffers.

  We use key value stores in one of two ways. The first is to store entities.
  These are usually keyed by the identifier, except for descriptions, which are
  keyed by a tuple of concept identifier and description identifier. That
  optimises the common fetch of all descriptions for a given concept. The second
  is to store null values as part of an index, with compound keys. This means
  we can rapidly iterate across a range of keys, which are always sorted, and
  stored big-endian. The compound key structures are defined below.

  It would be possible to create a generic key-value protocol, but this instead
  contains domain-optimised code."
  (:require [clojure.core.async :as a]
            [clojure.java.io :as io]
            [clojure.spec.alpha :as s]
            [com.eldrix.hermes.impl.ser :as ser])
  (:import [org.lmdbjava Env EnvFlags DbiFlags Dbi ByteBufProxy PutFlags Txn GetOp CopyFlags Cursor SeekOp]
           (java.nio.file.attribute FileAttribute)
           (io.netty.buffer PooledByteBufAllocator ByteBuf)
           (java.nio.charset StandardCharsets)
           (java.time LocalDate)
           (com.eldrix.hermes.snomed Concept Description Relationship ConcreteValue)
           (java.util ArrayDeque UUID)
           (java.io Closeable File)
           (java.nio.file Files Path CopyOption OpenOption StandardCopyOption StandardOpenOption)))

(set! *warn-on-reflection* true)

(s/def ::store any?)

(deftype LmdbStore
  [^Path rootPath
   ;;;; core env
   ^Env coreEnv
   ;; core stores - simple or compound keys and values
   ^Dbi concepts                                            ;; conceptId = concept
   ^Dbi conceptDescriptions                                 ;; conceptId-descriptionId = description
   ^Dbi relationships                                       ;; relationshipId = relationship
   ^Dbi concreteValues                                      ;; conceptId-relationshipId = concreteValue

   ;; core indices - compound keys with empty values
   ^Dbi descriptionConcept                                  ;; descriptionId - conceptId
   ^Dbi conceptParentRelationships                          ;; sourceId - typeId - group - destinationId
   ^Dbi conceptChildRelationships                           ;; destinationId - typeId - group - sourceId
   ^Dbi componentRefsets                                    ;; referencedComponentId - refsetId - msb - lsb
   ^Dbi associations                                        ;; targetComponentId - refsetId - referencedComponentId - msb - lsb
   ;;;; refset env
   ^Env refsetsEnv
   ^Dbi refsetItems                                         ;; refset-item-id = refset-item
   ^Dbi refsetFieldNames]                                   ;; refset-id = field-names]
  Closeable
  (close [_]
    (when-not (.isReadOnly coreEnv)
      (.sync coreEnv true)                                  ;; as we're not using synchronous or asynchronous flushes, manually flush on close
      (.sync refsetsEnv true))
    (.close ^Env coreEnv)
    (.close ^Env refsetsEnv)))

(def ^:private rw-env-flags
  [EnvFlags/MDB_NOSUBDIR EnvFlags/MDB_NOTLS EnvFlags/MDB_WRITEMAP EnvFlags/MDB_NORDAHEAD EnvFlags/MDB_NOSYNC EnvFlags/MDB_NOMETASYNC])

(def ^:private ro-env-flags
  [EnvFlags/MDB_NOSUBDIR EnvFlags/MDB_NOTLS EnvFlags/MDB_NOLOCK EnvFlags/MDB_RDONLY_ENV])

(defn make-dbi-flags
  ^"[Lorg.lmdbjava.DbiFlags;" [read-only? & flags]
  (into-array DbiFlags (if read-only? flags (conj flags DbiFlags/MDB_CREATE))))

(def ^:private default-map-size (* 5 1024 1024 1024))

(defn dbi-names
  "Returns an environment's DBI names as a set."
  [^Env env]
  (set (map #(String. ^bytes % StandardCharsets/UTF_8) (.getDbiNames env))))

(defn create-sparse-file
  "Create an empty file `f` unless it exists, as a sparse file where the
  filesystem supports them."
  [^File f]
  (when-not (.exists f)
    (.close (Files/newByteChannel (.toPath f) (into-array OpenOption [StandardOpenOption/CREATE_NEW StandardOpenOption/WRITE StandardOpenOption/SPARSE])))))

(defn- open*
  "Open a store at the path specified.
  f          : path of directory, anything coercible by clojure.io/as-file
  read-only? : whether to open read-only; default true
  map-size   : size in bytes, default 5gb"
  [f & {:keys [read-only? map-size] :or {read-only? true map-size default-map-size}}]
  (let [f' ^File (io/file f)]
    (when-not (.exists f')
      (if read-only?
        (throw (ex-info "Store not found and opening in read-only mode" {:error :not-found :f f}))
        (Files/createDirectory (.toPath f') (make-array FileAttribute 0))))
    (let [root-path (.toPath f')
          core-f (.toFile (.resolve root-path "core.db"))
          refsets-f (.toFile (.resolve root-path "refsets.db"))
          _ (when-not read-only?
              (create-sparse-file core-f)
              (create-sparse-file refsets-f))
          ^Env core-env (-> (Env/create ByteBufProxy/PROXY_NETTY)
                            (.setMapSize map-size) (.setMaxDbs 9)
                            (.open core-f (into-array EnvFlags (if read-only? ro-env-flags rw-env-flags))))
          ^Env refsets-env (try
                             (-> (Env/create ByteBufProxy/PROXY_NETTY)
                                 (.setMapSize map-size) (.setMaxDbs 2)
                                 (.open refsets-f (into-array EnvFlags (if read-only? ro-env-flags rw-env-flags))))
                             (catch Throwable e
                               (.close core-env)
                               (throw e)))]
      (try
        (let [base-flags (make-dbi-flags read-only?)
              ;; core env
              concepts (.openDbi core-env "c" base-flags)
              conceptDescriptions (.openDbi core-env "d" base-flags)
              relationships (.openDbi core-env "r" base-flags)
              concreteValues (.openDbi core-env "cv" base-flags)
              descriptionConcept (.openDbi core-env "dc" base-flags)
              conceptParentRelationships (.openDbi core-env "cpr" base-flags)
              conceptChildRelationships (.openDbi core-env "ccr" base-flags)
              componentRefsets (.openDbi core-env "cr" base-flags)
              associations (.openDbi core-env "a" base-flags)
              ;; refsets env
              refsetItems (.openDbi refsets-env "rs" base-flags)
              refsetFieldNames (.openDbi refsets-env "rs-n" base-flags)]
          (->LmdbStore root-path
                       core-env
                       concepts conceptDescriptions relationships concreteValues
                       descriptionConcept conceptParentRelationships
                       conceptChildRelationships componentRefsets associations
                       refsets-env
                       refsetItems refsetFieldNames))
        (catch Throwable e
          (.close core-env)
          (.close refsets-env)
          (throw e))))))

(defn open-store
  (^Closeable []
   (open-store (.toFile (Files/createTempDirectory "hermes-lmdb-" (make-array FileAttribute 0))) {:read-only? false}))
  (^Closeable [f]
   (open-store f {}))
  (^Closeable [f opts]
   (open* f opts)))

(def ^:private append-put-flags (into-array PutFlags [PutFlags/MDB_APPEND]))

(def ^:private append-dup-put-flags (into-array PutFlags [PutFlags/MDB_APPENDDUP]))

(defn copy-dbi-in-key-order
  "Copy the entries of `src`, read through `txn`, into a new database in `dst`
  with the same name and flags. Entries are written in key order with
  MDB_APPEND, or MDB_APPENDDUP for each further value of a key in an
  MDB_DUPSORT database. Returns the number of entries copied.

  Options:

  - `:batch-size` : maximum entries per write transaction, default 100000"
  ([src txn dst]
   (copy-dbi-in-key-order src txn dst {}))
  ([^Dbi src ^Txn txn ^Env dst {:keys [batch-size] :or {batch-size 100000}}]
   (let [batch-size (long batch-size)
         ^java.util.List flags (.listFlags src txn)
         ^Dbi dbi (.openDbi dst ^bytes (.getName src) ^"[Lorg.lmdbjava.DbiFlags;" (into-array DbiFlags (conj (vec flags) DbiFlags/MDB_CREATE)))]
     (with-open [^Cursor cursor (.openCursor src txn)]
       (let [step (if (.contains flags DbiFlags/MDB_DUPSORT)
                    #(cond (.seek cursor SeekOp/MDB_NEXT_DUP) append-dup-put-flags
                           (.seek cursor SeekOp/MDB_NEXT_NODUP) append-put-flags)
                    #(when (.next cursor) append-put-flags))]
         (loop [row-flags (when (.first cursor) append-put-flags), total 0]
           (if-not row-flags
             total
             (let [[row-flags n] (with-open [^Txn wtxn (.txnWrite dst)]
                                   (loop [row-flags row-flags, n 0]
                                     (if (and row-flags (< n batch-size))
                                       (do (.put dbi wtxn (.key cursor) (.val cursor) ^"[Lorg.lmdbjava.PutFlags;" row-flags)
                                           (recur (step) (inc n)))
                                       (do (.commit wtxn) [row-flags n]))))]
               (recur row-flags (+ total (long n)))))))))))

(defn copy-env-in-key-order
  "Copy every named database in `env` into a new LMDB environment file `f`,
  filling each leaf page before starting the next. Each database is copied
  with [[copy-dbi-in-key-order]] into a staging environment beside `f`, named
  as `f` with `.tmp` appended, which LMDB then copies into `f` so that `f`
  holds only the pages in use. The staging file replaces any left by an
  earlier failed run and is deleted afterwards. Throws if `f` exists. Returns
  a map of database name to the number of entries copied."
  [^Env env ^File f]
  (when (.exists f)
    (throw (ex-info "File already exists" {:error :invalid-value :f f})))
  (let [names (.getDbiNames env)
        srcs (mapv #(.openDbi env ^bytes % (make-dbi-flags true)) names)
        staging (File. (str (.getPath f) ".tmp"))]
    (Files/deleteIfExists (.toPath staging))
    (create-sparse-file staging)
    (try
      (with-open [^Env dst (-> (Env/create ByteBufProxy/PROXY_NETTY)
                               (.setMapSize (.mapSize (.info env)))
                               (.setMaxDbs (count names))
                               (.open staging (into-array EnvFlags [EnvFlags/MDB_NOSUBDIR EnvFlags/MDB_NOLOCK EnvFlags/MDB_NOSYNC])))
                  ^Txn txn (.txnRead env)]
        (let [counts (reduce (fn [acc ^Dbi src]
                               (assoc acc (String. (.getName src) StandardCharsets/UTF_8)
                                          (copy-dbi-in-key-order src txn dst)))
                             {} srcs)]
          (.copy dst f (into-array CopyFlags [CopyFlags/MDB_CP_COMPACT]))
          counts))
      (finally
        (Files/deleteIfExists (.toPath staging))))))

(defn compact-and-close
  "Rewrite each environment of `store` in key order and close `store`. Each
  environment is copied with [[copy-env-in-key-order]] to a staging file
  beside it, `core2.db` or `refsets2.db`, deleting any left by an earlier
  failed run. The original files are replaced only once both copies are
  complete and `store` is closed."
  [^LmdbStore store]
  (let [^Path path (.-rootPath store)
        core (.resolve path "core.db")
        core' (.resolve path "core2.db")
        refsets (.resolve path "refsets.db")
        refsets' (.resolve path "refsets2.db")]
    (Files/deleteIfExists core')
    (copy-env-in-key-order (.-coreEnv store) (.toFile core'))
    (Files/deleteIfExists refsets')
    (copy-env-in-key-order (.-refsetsEnv store) (.toFile refsets'))
    (.close store)
    (Files/move core' core (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING StandardCopyOption/ATOMIC_MOVE]))
    (Files/move refsets' refsets (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING StandardCopyOption/ATOMIC_MOVE]))))

(defn close
  [^LmdbStore store]
  (.close store))

(def put-flags (make-array PutFlags 0))

(defn- should-write-object?
  "Determine whether to write an object.
  This only writes the object if the effectiveTime of the entity is newer than
  the version that already exists. LMDB writes are single-threaded.
  Optimised so avoids deserialising anything except the effective time from
  the stored component, if found."
  [^Dbi dbi ^Txn txn ^ByteBuf kb read-offset ^LocalDate effectiveTime]
  (let [existing (.get dbi txn kb)]
    (or (not existing) (.isAfter effectiveTime (ser/read-effective-time existing read-offset)))))

(defn write-concepts
  "Each concept is stored as an entity in the 'concepts' db keyed by identifier."
  [^LmdbStore store concepts]
  (with-open [txn (.txnWrite ^Env (.-coreEnv store))]
    (let [^Dbi db (.-concepts store)
          kb (.directBuffer PooledByteBufAllocator/DEFAULT 8)
          vb (.directBuffer PooledByteBufAllocator/DEFAULT 512)]
      (try (doseq [^Concept concept concepts]
             (doto kb .clear (.writeLong (.-id concept)))
             (when (should-write-object? db txn kb 8 (.-effectiveTime concept))
               (.clear vb)
               (ser/write-concept vb concept)
               (.put db txn kb vb put-flags)))
           (.commit txn)
           (finally (.release kb) (.release vb))))))

(defn write-descriptions
  "Each description is stored as an entity in the 'descriptions' db, keyed
  by a tuple of concept-id--description--id.

  Each description is referenced in the 'descriptionConcept' index,
  keyed by description-id--concept-id."
  [^LmdbStore store descriptions]
  (with-open [txn (.txnWrite ^Env (.-coreEnv store))]
    (let [^Dbi db (.-conceptDescriptions store)             ;; concept-id - description-id = description
          ^Dbi idx (.-descriptionConcept store)             ;; description-id - concept-id = nil
          kb (.directBuffer PooledByteBufAllocator/DEFAULT 16)
          vb (.directBuffer PooledByteBufAllocator/DEFAULT 512)
          idx-key (.directBuffer PooledByteBufAllocator/DEFAULT 16)
          idx-val (.directBuffer PooledByteBufAllocator/DEFAULT 0)]
      (try (doseq [^Description description descriptions]
             (doto kb
               .clear
               (.writeLong (.-conceptId description))
               (.writeLong (.-id description)))
             (doto idx-key
               .clear
               (.writeLong (.-id description))
               (.writeLong (.-conceptId description)))
             (when (should-write-object? db txn kb 8 (.-effectiveTime description))
               (.clear vb)
               (ser/write-description vb description)
               (.put db txn kb vb put-flags)
               (.put idx txn idx-key idx-val put-flags)))
           (.commit txn)
           (finally (.release kb) (.release vb) (.release idx-key) (.release idx-val))))))

(defn write-relationships
  "Each relationship is stored as an entity in the 'relationships' db, keyed
  by a relationship-id."
  [^LmdbStore store relationships]
  (with-open [txn (.txnWrite ^Env (.-coreEnv store))]
    (let [^Dbi db (.-relationships store)
          kb (.directBuffer PooledByteBufAllocator/DEFAULT 8) ;; relationship id
          vb (.directBuffer PooledByteBufAllocator/DEFAULT 64)] ;; relationship entity
      (try (doseq [^Relationship relationship relationships]
             (doto kb
               .clear
               (.writeLong (.-id relationship)))
             (when (should-write-object? db txn kb 8 (.-effectiveTime relationship)) ;; skip an 8 byte id (relationship-id) in the value
               (.clear vb)
               (ser/write-relationship vb relationship)
               (.put db txn kb vb put-flags)))
           (.commit txn)
           (finally (.release kb) (.release vb))))))

(defn write-concrete-values
  "Write concrete values to the store. Only active concrete values are stored.
  Inactive concrete values are managed carefully so that if appropriate,
  previously stored concrete values are deleted."
  [^LmdbStore store concrete-values]
  (with-open [txn (.txnWrite ^Env (.-coreEnv store))]
    (let [^Dbi db (.-concreteValues store)
          kb (.directBuffer PooledByteBufAllocator/DEFAULT 16) ;; conceptId-relationshipId  (compound key)
          vb (.directBuffer PooledByteBufAllocator/DEFAULT 4096)] ;; concrete value entity
      (try (doseq [^ConcreteValue cv concrete-values]
             (doto kb
               .clear
               (.writeLong (.-sourceId cv))
               (.writeLong (.-id cv)))
             (when (should-write-object? db txn kb 8 (.-effectiveTime cv)) ;; skip an 8 byte id (relationship-id) in the value
               (if (:active cv)
                 (do (.clear vb)
                     (ser/write-concrete-value vb cv)
                     (.put db txn kb vb put-flags))
                 (.delete db txn kb))))
           (.commit txn)
           (finally (.release kb) (.release vb))))))

(defn index-relationships
  "Iterates all active relationships and rebuilds parent and child indices.
  Each *active* relationship is referenced in the 'conceptParentRelationships'
  and 'conceptChildRelationships' indices."
  [^LmdbStore store]
  (with-open [^Txn write-txn (.txnWrite ^Env (.-coreEnv store))
              ^Txn read-txn (.txnRead ^Env (.-coreEnv store))
              cursor (.openCursor ^Dbi (.-relationships store) read-txn)]
    (let [^Dbi parent-idx (.-conceptParentRelationships store)
          ^Dbi child-idx (.-conceptChildRelationships store)
          parent-idx-key (.directBuffer PooledByteBufAllocator/DEFAULT 32) ;; sourceId -- typeId -- group -- destinationId
          child-idx-key (.directBuffer PooledByteBufAllocator/DEFAULT 32) ;; destinationId -- typeId -- group -- sourceId
          idx-val (.directBuffer PooledByteBufAllocator/DEFAULT 0)] ;; empty value
      (try
        (.drop parent-idx write-txn)                        ;; delete all parent and child indices
        (.drop child-idx write-txn)
        (loop [continue? (.first cursor)]
          (when continue?
            (let [^Relationship relationship (ser/read-relationship (.val cursor))]
              (when (.-active relationship)
                (doto parent-idx-key .clear
                                     (.writeLong (.-sourceId relationship))
                                     (.writeLong (.-typeId relationship))
                                     (.writeLong (.-relationshipGroup relationship))
                                     (.writeLong (.-destinationId relationship)))
                (doto child-idx-key .clear
                                    (.writeLong (.-destinationId relationship))
                                    (.writeLong (.-typeId relationship))
                                    (.writeLong (.-relationshipGroup relationship))
                                    (.writeLong (.-sourceId relationship)))
                (.put parent-idx write-txn parent-idx-key idx-val put-flags)
                (.put child-idx write-txn child-idx-key idx-val put-flags)))
            (.resetReaderIndex ^ByteBuf (.val cursor))      ;; reset position in value otherwise .next will throw an exception on second item
            (recur (.next cursor))))
        (.commit write-txn)
        (finally (.release parent-idx-key) (.release child-idx-key) (.release idx-val))))))

(defn- write-refset-headings
  [^LmdbStore store ^Txn txn refset-id headings]
  (when refset-id
    (let [^Dbi headings-db (.-refsetFieldNames store)
          kb (.directBuffer PooledByteBufAllocator/DEFAULT 8)
          vb (.directBuffer PooledByteBufAllocator/DEFAULT 512)]
      (try (.writeLong kb refset-id)
           (ser/write-field-names vb (or headings []))
           (.put headings-db txn kb vb put-flags)
           (finally (.release kb)
                    (.release vb))))))

(defn write-refset-items
  "Each reference set item is stored as an entity in the 'refsetItems' db, keyed
  by the UUID, a tuple of msb and lsb.

  During import, a record of refset field names is created:
  - refsetFieldNames  : refset-id -- field-names (an array of strings)"
  [^LmdbStore store headings items]
  (with-open [refsets-txn (.txnWrite ^Env (.-refsetsEnv store))]
    (let [^Dbi items-db (.-refsetItems store)
          item-kb (.directBuffer PooledByteBufAllocator/DEFAULT 16) ;; a UUID - 16 bytes
          vb (.directBuffer PooledByteBufAllocator/DEFAULT 512)]
      (try
        (loop [items' items, refset-ids #{}]
          (when-let [item (first items')]
            (when-not (contains? refset-ids (:refsetId item))
              (write-refset-headings store refsets-txn (:refsetId item) headings))
            (let [msb (.getMostSignificantBits ^UUID (:id item))
                  lsb (.getLeastSignificantBits ^UUID (:id item))]
              (doto item-kb
                .clear
                (.writeLong msb)
                (.writeLong lsb))
              (when (should-write-object? items-db refsets-txn item-kb 17 (:effectiveTime item)) ;; skip a 17 byte key (type-msb-lsb; type = 1 byte, msb = 8 bytes, lsb = 8 bytes)
                (.clear vb)
                (ser/write-refset-item vb item)
                (.put items-db refsets-txn item-kb vb put-flags)))
            (recur (next items') (conj refset-ids (:refsetId item)))))
        (.commit refsets-txn)
        (finally (.release item-kb) (.release vb))))))

(defn index-refsets
  "Iterates all active reference set items and rebuilds indices.
  Each *active* item is indexed:
  - componentRefsets  : referencedComponentId -- refsetId -- msb -- lsb
  - associations      : targetComponentId -- refsetId -- referencedComponentId - msb - lsb
  We delete all indexes "
  [^LmdbStore store]
  (with-open [^Txn write-txn (.txnWrite ^Env (.-coreEnv store))
              ^Txn read-txn (.txnRead ^Env (.-refsetsEnv store))
              cursor (.openCursor ^Dbi (.-refsetItems store) read-txn)]
    (let [^Dbi components-db (.-componentRefsets store)
          ^Dbi assocs-db (.-associations store)
          component-kb (.directBuffer PooledByteBufAllocator/DEFAULT 32) ;; referencedComponentId -- refsetId -- msb -- lsb
          assoc-kb (.directBuffer PooledByteBufAllocator/DEFAULT 40) ;; targetComponentId -- refsetId -- referencedComponentId - msb - lsb
          idx-val (.directBuffer PooledByteBufAllocator/DEFAULT 0)]
      (try
        (.drop components-db write-txn)                     ;; delete all existing indices prior to re-indexing
        (.drop assocs-db write-txn)
        (loop [continue? (.first cursor)]
          (when continue?
            (let [item (ser/read-refset-item (.val cursor))
                  msb (.getMostSignificantBits ^UUID (:id item))
                  lsb (.getLeastSignificantBits ^UUID (:id item))
                  target-id (:targetComponentId item)]
              (when (:active item)
                (doto component-kb
                  .clear
                  (.writeLong (:referencedComponentId item))
                  (.writeLong (:refsetId item))
                  (.writeLong msb)
                  (.writeLong lsb))
                (.put components-db write-txn component-kb idx-val put-flags)
                (when target-id
                  (doto assoc-kb
                    .clear
                    (.writeLong target-id)
                    (.writeLong (:refsetId item))
                    (.writeLong (:referencedComponentId item))
                    (.writeLong msb)
                    (.writeLong lsb))
                  (.put assocs-db write-txn assoc-kb idx-val put-flags))))
            (.resetReaderIndex ^ByteBuf (.val cursor))
            (recur (.next cursor))))
        (.commit write-txn)
        (finally (.release component-kb) (.release assoc-kb) (.release idx-val))))))

(defn stream-all
  "Blocking; stream all values from the specified dbi to the channel specified.
  It would usually be appropriate to run in a background thread."
  ([^Env env ^Dbi dbi ch read-fn]
   (stream-all env dbi ch read-fn true))
  ([^Env env ^Dbi dbi ch read-fn close?]
   (with-open [^Txn txn (.txnRead ^Env env)
               cursor (.openCursor ^Dbi dbi txn)]
     (loop [continue? (.first cursor)]
       (if continue?
         (when (a/>!! ch (read-fn (.val cursor)))           ;; >!! will return true unless channel closed
           (.resetReaderIndex ^ByteBuf (.val cursor))       ;; reset position in value otherwise .next will throw an exception on second item
           (recur (.next cursor)))
         (when close? (a/close! ch)))))))

(defmacro with-txn
  "Execute body with a read transaction bound to sym for the given environment.
  env is :core or :refsets."
  [[sym store env] & body]
  `(with-open [~sym (Env/.txnRead ~(case env :core `(.-coreEnv ~store) :refsets `(.-refsetsEnv ~store)))]
     ~@body))

(defmacro ^:private with-cursor
  "Execute body with a cursor bound to sym, opened on dbi with txn."
  [[sym dbi txn] & body]
  `(with-open [~sym (Dbi/.openCursor ~dbi ~txn)]
     ~@body))

(defn- get-object*
  "Fetch a single object by long id using an existing transaction."
  [^Dbi dbi ^Txn txn ^long id read-fn]
  (let [kb (.directBuffer PooledByteBufAllocator/DEFAULT 8)]
    (try
      (.writeLong kb id)
      (when-let [rb (.get dbi txn kb)]
        (read-fn rb))
      (finally (.release kb)))))

(defn concept*
  "Fetch a concept by id using an existing core read transaction."
  [^LmdbStore store ^Txn txn ^long concept-id]
  (get-object* (.-concepts store) txn concept-id ser/read-concept))

(defn concept
  "Fetch a concept by id."
  [^LmdbStore store ^long concept-id]
  (with-txn [txn store :core]
    (get-object* (.-concepts store) txn concept-id ser/read-concept)))

(defn- description*
  "Fetch a description by concept-id and description-id using an existing
  core read transaction."
  [^LmdbStore store ^Txn txn ^long concept-id ^long description-id]
  (let [kb (.directBuffer PooledByteBufAllocator/DEFAULT 16)]
    (try
      (.writeLong kb concept-id)
      (.writeLong kb description-id)
      (when-let [rb (.get ^Dbi (.-conceptDescriptions store) txn kb)]
        (ser/read-description rb))
      (finally (.release kb)))))

(defn description
  "Return the description with the given `concept-id` and `description-id`.

  If no concept-id is given, this uses the descriptionId-conceptId index to
  first determine the concept-id, as all descriptions are actually stored by
  conceptId-descriptionId-concept because that's a more common operation than
  finding a description by identifier alone."
  ([^LmdbStore store ^long description-id]
   (let [kb (.directBuffer PooledByteBufAllocator/DEFAULT 16)]
     (try
       (doto kb (.writeLong description-id) (.writeLong 0))
       (with-txn [txn store :core]
         (with-cursor [cursor (.-descriptionConcept store) txn]
           (when (.get cursor kb GetOp/MDB_SET_RANGE)
             (let [^ByteBuf kb' (.key cursor)
                   did (.readLong kb')
                   concept-id (.readLong kb')]
               (when (= description-id did)
                 (description* store txn concept-id description-id))))))
       (finally (.release kb)))))
  ([^LmdbStore store ^long concept-id ^long description-id]
   (with-txn [txn store :core]
     (description* store txn concept-id description-id))))

(defn- map-keys-in-range*
  "Returns a vector consisting of the result of applying f to the keys in the
  inclusive range between start-key and end-key. 'f' is called with a ByteBuf
  representing a key within the range. Requires an open read transaction."
  [^Dbi dbi ^Txn txn ^ByteBuf start-kb ^ByteBuf end-kb f]
  (with-open [cursor (.openCursor dbi txn)]
    (when (.get cursor start-kb GetOp/MDB_SET_RANGE)
      (loop [results (transient []), continue? true]
        (let [^ByteBuf kb (.key cursor)]
          (if (and continue? (>= (.compareTo kb start-kb) 0) (>= (.compareTo end-kb kb) 0))
            (recur (conj! results (f kb)) (.next cursor))
            (persistent! results)))))))

(defn- any-key-in-range?
  "Returns true if there is any key in the inclusive range between start-key and
  end-key. Uses a single cursor seek without materializing results.
  Can accept either a [dbi txn] pair (opens and closes a cursor) or an existing
  cursor for reuse across multiple checks."
  ([^Dbi dbi ^Txn txn ^ByteBuf start-kb ^ByteBuf end-kb]
   (with-open [cursor (.openCursor dbi txn)]
     (any-key-in-range? cursor start-kb end-kb)))
  ([^Cursor cursor ^ByteBuf start-kb ^ByteBuf end-kb]
   (when (.get cursor start-kb GetOp/MDB_SET_RANGE)
     (let [^ByteBuf kb (.key cursor)]
       (and (>= (.compareTo kb start-kb) 0)
            (>= (.compareTo end-kb kb) 0))))))

(defmacro write-longs
  [buf xs]
  (cons 'do (for [x xs] `(.writeLong ~buf ~x))))

(defmacro ^:private map-keys-in-range
  "Returns a vector consisting of the result of applying f to the keys in the
  inclusive range between start-key and end-key. 'f' is called with a ByteBuf
  representing a key within the range. Requires an open read transaction.
  While each key should be a vector of longs, comparison is character-wise. As
  such, minimum long is 0 and maximum long is -1 (FFFF...) and not Long/MIN_VALUE
  and Long/MAX_VALUE as might be expected."
  [^Dbi dbi ^Txn txn start-key end-key f]
  (assert (vector? start-key) "start-key must be a vector")
  (assert (vector? end-key) "end-key must be a vector")
  (assert (= (count start-key) (count end-key)) "start-key and end-key must be same length")
  (let [n (* 8 (count start-key))]
    `(let [start-kb# (.directBuffer PooledByteBufAllocator/DEFAULT ~n)
           end-kb# (.directBuffer PooledByteBufAllocator/DEFAULT ~n)]
       (try
         (write-longs start-kb# ~start-key)
         (write-longs end-kb# ~end-key)
         (map-keys-in-range* ~dbi ~txn start-kb# end-kb# ~f)
         (finally (.release start-kb#) (.release end-kb#))))))


(defn concept-descriptions*
  "Returns a vector of descriptions for the given concept using an existing
  core read transaction."
  [^LmdbStore store ^Txn txn ^long concept-id]
  (let [start-kb (.directBuffer PooledByteBufAllocator/DEFAULT 16)]
    (try
      (doto start-kb (.writeLong concept-id) (.writeLong 0))
      (with-cursor [cursor (.-conceptDescriptions store) txn]
        (when (.get cursor start-kb GetOp/MDB_SET_RANGE)
          (loop [results (transient []) continue? true]
            (if-not (and continue? (= concept-id (.getLong ^ByteBuf (.key cursor) 0)))
              (persistent! results)
              (let [d (ser/read-description (.val cursor))]
                (.resetReaderIndex ^ByteBuf (.val cursor))
                (recur (conj! results d) (.next cursor)))))))
      (finally (.release start-kb)))))

(defn relationship
  [^LmdbStore store ^long relationship-id]
  (with-txn [txn store :core]
    (get-object* (.-relationships store) txn relationship-id ser/read-relationship)))

(defn concrete-values*
  "Return concrete values for the specified concept using an existing
  core read transaction."
  [^LmdbStore store ^Txn txn ^long concept-id]
  (let [start-kb (.directBuffer PooledByteBufAllocator/DEFAULT 16)]
    (try
      (doto start-kb (.writeLong concept-id) (.writeLong 0))
      (with-cursor [cursor (.-concreteValues store) txn]
        (when (.get cursor start-kb GetOp/MDB_SET_RANGE)    ;; get cursor to first key greater than or equal to specified key.
          (loop [results (transient []) continue? true]
            (if-not (and continue? (= concept-id (.getLong ^ByteBuf (.key cursor) 0)))
              (persistent! results)
              (let [d (ser/read-concrete-value (.val cursor))]
                (.resetReaderIndex ^ByteBuf (.val cursor))  ;; reset position in value otherwise .next will throw an exception on second item
                (recur (conj! results d) (.next cursor)))))))
      (finally (.release start-kb)))))

(defn- refset-item*
  "Fetch a refset item using an existing refsets transaction."
  [^LmdbStore store ^Txn txn ^long msb ^long lsb]
  (let [kb (.directBuffer PooledByteBufAllocator/DEFAULT 16)]
    (try
      (doto kb (.writeLong msb) (.writeLong lsb))
      (when-let [vb (.get ^Dbi (.-refsetItems store) txn kb)]
        (ser/read-refset-item vb))
      (finally (.release kb)))))

(defn refset-item
  "Get the specified refset item.
  Parameters:
  - store
  - UUID  : the UUID of the refset item to fetch
  - msb/lsb : the most and least significant 64-bit longs representing the UUID."
  ([^LmdbStore store ^UUID uuid]
   (refset-item store (.getMostSignificantBits uuid) (.getLeastSignificantBits uuid)))
  ([^LmdbStore store ^long msb ^long lsb]
   (with-txn [txn store :refsets]
     (refset-item* store txn msb lsb))))

(defn raw-parent-relationships*
  "Return parent relationships using an existing core read transaction."
  ([^LmdbStore store ^Txn txn ^long concept-id]
   (map-keys-in-range (.-conceptParentRelationships store) txn
                      [concept-id 0 0 0]
                      [concept-id -1 -1 -1]
                      (fn [^ByteBuf b] (vector (.readLong b) (.readLong b) (.readLong b) (.readLong b)))))
  ([^LmdbStore store ^Txn txn ^long concept-id ^long type-id]
   (map-keys-in-range (.-conceptParentRelationships store) txn
                      [concept-id type-id 0 0]
                      [concept-id type-id -1 -1]
                      (fn [^ByteBuf b] (vector (.readLong b) (.readLong b) (.readLong b) (.readLong b))))))

(defn raw-child-relationships*
  "Return child relationships using an existing core read transaction."
  ([^LmdbStore store ^Txn txn ^long concept-id]
   (map-keys-in-range (.-conceptChildRelationships store) txn
                      [concept-id 0 0 0]
                      [concept-id -1 -1 -1]
                      (fn [^ByteBuf b] (vector (.readLong b) (.readLong b) (.readLong b) (.readLong b)))))
  ([^LmdbStore store ^Txn txn ^long concept-id ^long type-id]
   (map-keys-in-range (.-conceptChildRelationships store) txn
                      [concept-id type-id 0 0]
                      [concept-id type-id -1 -1]
                      (fn [^ByteBuf b] (vector (.readLong b) (.readLong b) (.readLong b) (.readLong b))))))

(defn transitive-closure*
  "Returns a set of `id-or-ids` and every identifier reachable from them
  through relationships of type `type-id` in `dbi`, a relationship index with
  keys of four identifiers: from, type, group and to. `id-or-ids` is an
  identifier or a collection of identifiers. Requires an open read
  transaction."
  [^Dbi dbi ^Txn txn id-or-ids ^long type-id]
  (let [kb (.directBuffer PooledByteBufAllocator/DEFAULT 32)
        work (ArrayDeque.)]                                 ;; identifiers still to scan, as the cursor can scan only one at a time
    (try
      (if (number? id-or-ids) (.push work id-or-ids) (run! #(.push work %) id-or-ids))
      (with-cursor [cursor dbi txn]
        (loop [result (transient #{})]
          (if-let [id (.poll work)]
            (if (contains? result id)
              (recur result)
              (let [id' (long id)]
                (doto kb .clear (.writeLong id') (.writeLong type-id) (.writeLong 0) (.writeLong 0))
                (loop [continue? (.get cursor kb GetOp/MDB_SET_RANGE)]
                  (when continue?
                    (let [^ByteBuf k (.key cursor)]
                      (when (and (= id' (.getLong k 0)) (= type-id (.getLong k 8)))
                        (.push work (.getLong k 24))
                        (recur (.next cursor))))))
                (recur (conj! result id))))
            (persistent! result))))
      (finally (.release kb)))))

(defn all-parents*
  "Returns a set of `concept-id-or-ids` and all of their ancestors through
  relationships of type `type-id`, using an existing core read transaction.
  `concept-id-or-ids` is a concept identifier or a collection of them."
  [^LmdbStore store ^Txn txn concept-id-or-ids ^long type-id]
  (transitive-closure* (.-conceptParentRelationships store) txn concept-id-or-ids type-id))

(defn all-children*
  "Returns a set of `concept-id` and all of its descendants through
  relationships of type `type-id`, using an existing core read transaction."
  [^LmdbStore store ^Txn txn concept-id ^long type-id]
  (transitive-closure* (.-conceptChildRelationships store) txn concept-id type-id))

(defn has-parent?*
  "Is `parent-id` either `concept-id` itself or one of its ancestors through
  relationships of type `type-id`? Uses an existing core read transaction."
  [^LmdbStore store ^Txn txn concept-id parent-id type-id]
  (let [parent-id (long parent-id)
        type-id (long type-id)]
    (or (= parent-id (long concept-id))
        (let [kb (.directBuffer PooledByteBufAllocator/DEFAULT 32)
              work (ArrayDeque.)]                           ;; identifiers still to scan, as the cursor can scan only one at a time
          (try
            (.push work concept-id)
            (with-cursor [cursor (.-conceptParentRelationships store) txn]
              (loop [seen (transient #{})]
                (if-let [id (.poll work)]
                  (if (contains? seen id)
                    (recur seen)
                    (let [id' (long id)]
                      (doto kb .clear (.writeLong id') (.writeLong type-id) (.writeLong 0) (.writeLong 0))
                      (or (loop [continue? (.get cursor kb GetOp/MDB_SET_RANGE)]
                            (when continue?
                              (let [^ByteBuf k (.key cursor)]
                                (when (and (= id' (.getLong k 0)) (= type-id (.getLong k 8)))
                                  (let [destination-id (.getLong k 24)]
                                    (or (= destination-id parent-id)
                                        (do (.push work destination-id)
                                            (recur (.next cursor)))))))))
                          (recur (conj! seen id)))))
                  false)))
            (finally (.release kb)))))))

(defn scan-paths-to-root
  "Returns a vector of paths from `concept-id` through relationships of type
  `type-id`, each a list of identifiers starting with `concept-id` and ending
  with an identifier that has no such relationship. Seeks `cursor`, a cursor
  on the parent relationships index, with the key buffer `kb`."
  [^Cursor cursor ^ByteBuf kb ^long concept-id ^long type-id]
  (doto kb .clear (.writeLong concept-id) (.writeLong type-id) (.writeLong 0) (.writeLong 0))
  (let [parent-ids (loop [parent-ids (transient [])        ;; read every parent before following any, as each recursive call moves the cursor
                          continue? (.get cursor kb GetOp/MDB_SET_RANGE)]
                     (if-not continue?
                       (persistent! parent-ids)
                       (let [^ByteBuf k (.key cursor)]
                         (if (and (= concept-id (.getLong k 0)) (= type-id (.getLong k 8)))
                           (recur (conj! parent-ids (.getLong k 24)) (.next cursor))
                           (persistent! parent-ids)))))]
    (if (empty? parent-ids)
      [(list concept-id)]
      (into []
            (comp (mapcat #(scan-paths-to-root cursor kb % type-id))
                  (map #(conj % concept-id)))
            parent-ids))))

(defn paths-to-root*
  "Returns a vector of paths from `concept-id` through relationships of type
  `type-id`, each a list of identifiers starting with `concept-id` and ending
  with an identifier that has no such relationship. Uses an existing core
  read transaction."
  [^LmdbStore store ^Txn txn concept-id ^long type-id]
  (let [kb (.directBuffer PooledByteBufAllocator/DEFAULT 32)]
    (try
      (with-cursor [cursor (.-conceptParentRelationships store) txn]
        (scan-paths-to-root cursor kb concept-id type-id))
      (finally (.release kb)))))

(defn component-refset-items*
  "Get refset items for a component using existing transactions."
  ([^LmdbStore store ^Txn core-txn ^Txn refsets-txn ^long component-id]
   (let [ks (map-keys-in-range (.-componentRefsets store) core-txn
                               [component-id 0 0 0]
                               [component-id -1 -1 -1]
                               (fn [^ByteBuf b] (vector (.getLong b 16) (.getLong b 24))))]
     (mapv (fn [[msb lsb]] (refset-item* store refsets-txn msb lsb)) ks)))
  ([^LmdbStore store ^Txn core-txn ^Txn refsets-txn component-id refset-id]
   (let [component-id (long component-id)
         refset-id (long refset-id)
         ks (map-keys-in-range (.-componentRefsets store) core-txn
                               [component-id refset-id 0 0]
                               [component-id refset-id -1 -1]
                               (fn [^ByteBuf b] (vector (.getLong b 16) (.getLong b 24))))]
     (mapv (fn [[msb lsb]] (refset-item* store refsets-txn msb lsb)) ks))))

(defn component-refset-ids*
  "Return a set of refset-ids to which this component belongs,
  using an existing core read transaction."
  [^LmdbStore store ^Txn txn ^long component-id]
  (set (map-keys-in-range (.-componentRefsets store) txn
                          [component-id 0 0 0]
                          [component-id -1 -1 -1]
                          (fn [^ByteBuf b] (.getLong b 8)))))

(defn component-in-refset?
  "Is the component in the reference set specified?"
  [^LmdbStore store ^long component-id ^long refset-id]
  (with-txn [txn store :core]
    (with-cursor [cursor (.-componentRefsets store) txn]
      (let [start-kb (.directBuffer PooledByteBufAllocator/DEFAULT 32)
            end-kb (.directBuffer PooledByteBufAllocator/DEFAULT 32)]
        (try
          (doto start-kb (.writeLong component-id) (.writeLong refset-id) (.writeLong 0) (.writeLong 0))
          (doto end-kb (.writeLong component-id) (.writeLong refset-id) (.writeLong -1) (.writeLong -1))
          (boolean (any-key-in-range? cursor start-kb end-kb))
          (finally (.release start-kb) (.release end-kb)))))))

(defn component-in-refsets?*
  "Is the component a member of the reference sets specified?
  Uses an existing core read transaction."
  [^LmdbStore store ^Txn txn ^long component-id refset-ids]
  (with-cursor [cursor (.-componentRefsets store) txn]
    (let [start-kb (.directBuffer PooledByteBufAllocator/DEFAULT 32)
          end-kb (.directBuffer PooledByteBufAllocator/DEFAULT 32)]
      (try
        (boolean
          (some (fn [^long refset-id]
                  (doto start-kb .clear (.writeLong component-id) (.writeLong refset-id) (.writeLong 0) (.writeLong 0))
                  (doto end-kb .clear (.writeLong component-id) (.writeLong refset-id) (.writeLong -1) (.writeLong -1))
                  (any-key-in-range? cursor start-kb end-kb))
                refset-ids))
        (finally (.release start-kb) (.release end-kb))))))


(defn stream-all-concepts
  "Streams all concepts to the channel specified, and, by default, closes the
  channel when done, unless specified."
  ([^LmdbStore store ch]
   (stream-all-concepts store ch true))
  ([^LmdbStore store ch close?]
   (stream-all (.-coreEnv store) (.-concepts store) ch ser/read-concept close?)))

(defn stream-all-refset-items
  ([^LmdbStore store ch]
   (stream-all-refset-items store ch true))
  ([^LmdbStore store ch close?]
   (stream-all (.-refsetsEnv store) (.-refsetItems store) ch ser/read-refset-item close?)))

(defn refset-field-names
  "Returns the field names for the given reference set.

  The reference set descriptors provide a human-readable description and a type
  for each column in a reference set, but do not include the camel-cased column
  identifier in the original source file. On import, we store those column names
  and provide the lookup here."
  [^LmdbStore store ^long refset-id]
  (with-txn [txn store :refsets]
    (get-object* (.-refsetFieldNames store) txn refset-id ser/read-field-names)))

(defn installed-reference-sets
  "Returns a set of identifiers representing installed reference sets.

  While it is possible to use the SNOMED ontology to find all reference sets:
    ```
    (get-leaves store (all-children store 900000000000455006))
    ```
  That might return reference sets with no actual members in the installed
  edition. Instead, we keep track of installed reference sets as we import
  reference set items, thus ensuring we have a list that contains only
  reference sets with members."
  [^LmdbStore store]
  (with-txn [txn store :refsets]
    (with-cursor [cursor (.-refsetFieldNames store) txn]
      (loop [results (transient #{})
             continue? (.first cursor)]
        (if continue?
          (recur (conj! results (.readLong ^ByteBuf (.key cursor))) (.next cursor))
          (persistent! results))))))

(defn source-association-referenced-components*
  "Returns a set of component identifiers that reference the specified
  component in the specified association reference set, using an existing
  core read transaction."
  [^LmdbStore store ^Txn txn ^long component-id ^long refset-id]
  (set (map-keys-in-range (.-associations store) txn
                          [component-id refset-id 0 0 0]
                          [component-id refset-id -1 -1 -1]
                          (fn [^ByteBuf b] (.getLong b 16)))))

(defn status
  [^LmdbStore store]
  (with-txn [core-txn store :core]
    (with-txn [refsets-txn store :refsets]
      {:concepts        (.entries (.stat ^Dbi (.-concepts store) core-txn))
       :descriptions    (.entries (.stat ^Dbi (.-conceptDescriptions store) core-txn))
       :relationships   (.entries (.stat ^Dbi (.-relationships store) core-txn))
       :concrete-values (.entries (.stat ^Dbi (.-concreteValues store) core-txn))
       :refsets         (.entries (.stat ^Dbi (.-refsetFieldNames store) refsets-txn))
       :refset-items    (.entries (.stat ^Dbi (.-refsetItems store) refsets-txn))
       :indices         {:descriptions-concept         (.entries (.stat ^Dbi (.-descriptionConcept store) core-txn))
                         :concept-parent-relationships (.entries (.stat ^Dbi (.-conceptParentRelationships store) core-txn))
                         :concept-child-relationships  (.entries (.stat ^Dbi (.-conceptChildRelationships store) core-txn))
                         :component-refsets            (.entries (.stat ^Dbi (.-componentRefsets store) core-txn))
                         :associations                 (.entries (.stat ^Dbi (.-associations store) core-txn))}})))

(defn- dbi-stat
  "Return internal statistics regarding a DBI. Total size is calculated from the
   total number of pages and page size, with a mean size per entry."
  [^Dbi dbi ^Txn txn]
  (let [stat (.stat dbi txn)                                ;; stat is an immutable object
        size (* (.pageSize stat) (+ (.branchPages stat) (.leafPages stat) (.overflowPages stat)))]
    {:db            (String. (.getName dbi) StandardCharsets/UTF_8)
     :entries       (.entries stat)
     :depth         (.depth stat)
     :pageSize      (.pageSize stat)
     :branchPages   (.branchPages stat)
     :leafPages     (.leafPages stat)
     :overflowPages (.-overflowPages stat)
     :size          size
     :mean          (when (pos? (.entries stat)) (int (/ size (.entries stat))))}))

(defn statistics
  "Internal statistics for the store. Returns a sequence with an item per
  environment"
  [^LmdbStore store]
  (with-txn [core-txn store :core]
    (with-txn [refsets-txn store :refsets]
      (->> [{:env      :core
             :map-size (.mapSize (.info ^Env (.coreEnv store)))
             :dbs      [(dbi-stat (.-concepts store) core-txn)
                        (dbi-stat (.-conceptDescriptions store) core-txn)
                        (dbi-stat (.-relationships store) core-txn)
                        (dbi-stat (.-concreteValues store) core-txn)
                        (dbi-stat (.-descriptionConcept store) core-txn)
                        (dbi-stat (.-conceptParentRelationships store) core-txn)
                        (dbi-stat (.-conceptChildRelationships store) core-txn)
                        (dbi-stat (.-componentRefsets store) core-txn)
                        (dbi-stat (.-associations store) core-txn)]}
            {:env      :refsets
             :map-size (.mapSize (.info ^Env (.-refsetsEnv store)))
             :dbs      [(dbi-stat (.-refsetFieldNames store) refsets-txn)
                        (dbi-stat (.-refsetItems store) refsets-txn)]}]
           (mapv #(assoc % :total-size (->> % :dbs (map :size) (reduce +))))
           (mapv #(assoc % :map-used (float (/ (:total-size %) (:map-size %)))))))))

