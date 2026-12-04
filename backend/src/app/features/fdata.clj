;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.fdata
  "A `fdata/*` related feature migration helpers"
  (:require
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.types.file :as ctf]
   [app.common.types.objects-map :as omap]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.db.sql :as-alias sql]
   [app.storage :as sto]
   [app.util.blob :as blob]
   [app.util.objects-map :as omap.legacy]
   [app.util.pointer-map :as pmap])
  (:import
   java.util.Arrays
   java.util.IdentityHashMap))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; OBJECTS-MAP
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn process-objects
  "Apply a function to all objects-map on the file. Usualy used for convert
  the objects-map instances to plain maps"
  [fdata update-fn]
  (if (contains? fdata :pages-index)
    (update fdata :pages-index d/update-vals
            (fn [page]
              (update page :objects
                      (fn [objects]
                        (if (or (omap/objects-map? objects)
                                (omap.legacy/objects-map? objects))
                          (update-fn objects)
                          objects)))))
    fdata))


(defn realize-objects
  "Process a file and remove all instances of objects map realizing them
  to a plain data. Used in operation where is more efficient have the
  whole file loaded in memory or we going to persist it in an
  alterantive storage."
  [_cfg file]
  (update file :data process-objects (partial into {})))

(defn- get-fragment-write-content
  [file-id pointer]
  (let [data (pmap/get-write-content pointer)]
    (when-not (map? data)
      (ex/raise :type :internal
                :code :invalid-fragment-payload
                :hint "fragment content must be a map"
                :file-id file-id
                :fragment-id (pmap/get-id pointer)))
    data))

(defn enable-objects-map
  "Ensure every page holds an ObjectsMap. Unloaded pointers are left
  untouched: the fragment they point to was written by an `encode-file`
  that already wrapped its objects, and loading it only to wrap it again
  costs one page read per untouched page on every save. A page whose
  fragment predates the feature is wrapped when it is first loaded or
  edited; a data migration that enables the feature must rewrite the
  data itself."
  [file & _opts]
  (let [update-page
        (fn [page]
          (if (and (pmap/pointer-map? page) (not (pmap/loaded? page)))
            page
            (do
              ;; `assoc` would turn nil content into a map before the
              ;; writer could distinguish it from an actual page.
              (when (and (pmap/pointer-map? page) (pmap/modified? page))
                (get-fragment-write-content (:id file) page))
              (update page :objects omap/wrap))))

        update-data
        (fn [fdata]
          (update fdata :pages-index d/update-vals update-page))]

    (-> file
        (update :data update-data)
        (update :features conj "fdata/objects-map"))))

(defn disable-objects-map
  [file & _opts]
  (let [update-page
        (fn [page]
          (update page :objects #(into {} %)))

        update-data
        (fn [fdata]
          (update fdata :pages-index d/update-vals update-page))]

    (-> file
        (update :data update-data)
        (update :features disj "fdata/objects-map"))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; STORAGE
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defmulti resolve-file-data
  (fn [_cfg file] (get file :backend "legacy-db")))

(defmethod resolve-file-data "legacy-db"
  [_cfg {:keys [legacy-data] :as file}]
  (-> file
      (assoc :data legacy-data)
      (dissoc :legacy-data)))

(defmethod resolve-file-data "db"
  [_cfg file]
  (dissoc file :legacy-data))

(defn- raise-missing-storage-object
  [{:keys [storage-object-id] :as file} cause]
  (ex/raise :type :internal
            :code :missing-storage-object
            :hint "file data row has no readable storage object"
            :file-id (or (:file-id file) (:id file))
            :id (:id file)
            :storage-object-id storage-object-id
            :cause cause))

(defmethod resolve-file-data "storage"
  [{:keys [::trash-restore] :as cfg} {:keys [storage-object-id] :as file}]
  (let [storage (sto/resolve cfg ::db/reuse-conn true)
        sobject (or (sto/get-object storage storage-object-id)
                    (raise-missing-storage-object file nil))
        data    (if trash-restore
                  (try
                    (sto/get-object-bytes storage sobject ::sto/normalize-missing true)
                    (catch clojure.lang.ExceptionInfo cause
                      (if (= :object-not-found (:code (ex-data cause)))
                        (raise-missing-storage-object file cause)
                        (throw cause))))
                  (sto/get-object-bytes storage sobject))]
    (-> file
        (assoc :data data)
        (dissoc :legacy-data))))

(defn has-payload?
  "Check whether resolved file data has a payload, without decoding it."
  [{:keys [data]}]
  (some? data))

(defn decode-file-data
  [{:keys [::trash-restore]} {:keys [data] :as file}]
  ;; 2.20 only: supply the owner while decoding pointers written before
  ;; pointer metadata included :file-id. Snapshot ids are not file ids.
  (cond-> file
    (bytes? data)
    (assoc :data (binding [pmap/*legacy-file-id* (or (:file-id file) (:id file))]
                   (if trash-restore
                     (blob/decode-for-trash-restore data)
                     (blob/decode data))))))

(def ^:private sql:insert-file-data
  "INSERT INTO file_data (file_id, id, created_at, modified_at, deleted_at,
                          type, backend, metadata, data, storage_object_id)
   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")

(def ^:private sql:upsert-file-data
  (str sql:insert-file-data
       " ON CONFLICT (file_id, id)
         DO UPDATE SET modified_at=?,
                       deleted_at=?,
                       backend=?,
                       metadata=?,
                       data=?,
                       storage_object_id=?
         WHERE file_data.type = EXCLUDED.type
           AND file_data.storage_object_id IS NOT DISTINCT FROM ?"))

(defn- prepare-database-row
  [{:keys [created-at modified-at metadata] :as params}]
  (let [created-at (or created-at (ct/now))]
    (assoc params
           :created-at created-at
           :modified-at (or modified-at created-at)
           ;; The column is authoritative; never write the old metadata pointer.
           :metadata (some-> metadata (dissoc :storage-ref-id) (db/json)))))

(defn- upsert-in-database
  [expected-storage-object-id cfg
   {:keys [id file-id created-at modified-at deleted-at type backend data metadata storage-object-id]}]
  (let [result (db/exec-one! cfg [sql:upsert-file-data
                                  file-id id
                                  created-at
                                  modified-at
                                  deleted-at
                                  type
                                  backend
                                  metadata
                                  data
                                  storage-object-id
                                  modified-at
                                  deleted-at
                                  backend
                                  metadata
                                  data
                                  storage-object-id
                                  expected-storage-object-id])]

    ;; A different type or stale pointer is a protocol violation, not a
    ;; race to retry. In particular, a root cannot replace a fragment.
    (when-not (pos? (db/get-update-count result))
      (ex/raise :type :internal
                :code :stale-file-data-pointer
                :hint "the file data row changed since it was read"
                :file-id file-id
                :id id))

    result))

(defn- raise-fragment-collision
  [file-id id cause]
  (ex/raise :type :internal
            :code :fragment-id-collision
            :hint "fragment id already identifies different data or a persisted row"
            :file-id file-id
            :fragment-id id
            :cause cause))

(defn- insert-fragment-row
  [cfg {:keys [file-id id] :as row}]
  (try
    (db/insert! cfg :file-data row {::db/return-keys false})
    (catch java.sql.SQLException cause
      (if (db/duplicate-key-error? cause)
        (raise-fragment-collision file-id id cause)
        (throw cause)))))

(defn upload-file-data
  "Upload a touched object on the storage pool. Does not attach it."
  [cfg {:keys [id file-id data]}]
  ;; Use the storage pool so a failed row write cannot roll back
  ;; the pending upload record or the touch on a completed object.
  (:id (sto/put-object! (sto/resolve cfg)
                        {::sto/content (sto/content data)
                         ::sto/touch true
                         :bucket "file-data"
                         :content-type "application/octet-stream"
                         :file-id file-id
                         :id id})))

(def ^:private sql:lock-file-data-upload
  "SELECT id
     FROM storage_object
    WHERE id = ? AND status = 'valid' AND deleted_at IS NULL
      FOR SHARE")

(defn- lock-file-data-upload
  [cfg storage-id]
  (db/exec-one! cfg [sql:lock-file-data-upload storage-id]))

(defn- handle-persistence
  [cfg {:keys [backend file-id id] :as params} write-row]
  (let [storage-id
        (case backend
          "storage" (upload-file-data cfg params)

          "db" nil

          (throw (IllegalArgumentException.
                  (str "backend '" backend "' not supported"))))

        row
        (cond-> (assoc params :storage-object-id storage-id)
          (= backend "storage") (assoc :data nil))]
    (db/tx-run! cfg
                (fn [cfg]
                  (when (and storage-id (not (lock-file-data-upload cfg storage-id)))
                    (ex/raise :type :internal
                              :code :file-data-upload-unavailable
                              :hint "uploaded file data object is no longer available"
                              :file-id file-id
                              :id id))
                  {:result (write-row cfg (prepare-database-row row))
                   :storage-object-id storage-id}))))

(def ^:private sql:move-file-data-to-storage
  "UPDATE file_data
      SET backend = 'storage',
          data = NULL,
          storage_object_id = ?
    WHERE file_id = ? AND id = ?
      AND backend = 'db' AND deleted_at IS NULL AND storage_object_id IS NULL
      AND xmin = ?::xid AND ctid = ?::tid")

(defn attach-offload
  "Attach a live upload only to the selected version of an unmarked DB
  row. The caller holds the file lock and keeps the upload lock through
  commit. Returns true only if attached."
  [cfg {:keys [file-id id row-xid row-tid storage-object-id]}]
  (and (some? (lock-file-data-upload cfg storage-object-id))
       (pos? (db/get-update-count
              (db/exec-one! cfg [sql:move-file-data-to-storage
                                 storage-object-id file-id id row-xid row-tid])))))

(defn touch-storage-object
  "Mark a storage object as touched so the storage GC can reclaim it once
  nothing references it anymore. Used when a file data row replaces or
  deletes the object it pointed at. Expects a non-nil object id; callers
  guard with `some->`/`some->>`."
  [cfg storage-object-id]
  (-> (sto/resolve cfg ::db/reuse-conn true)
      (sto/touch-object! storage-object-id)))

(defn- default-backend
  [backend]
  (let [backend (or backend (cf/get :file-data-backend))]
    (when (= "legacy-db" backend)
      (ex/raise :type :validation
                :code :legacy-backend-read-only
                :hint "the legacy-db file data backend is read-only; set the file data backend to db or storage"
                :backend backend))
    backend))

(defn decode-metadata
  [metadata]
  (some-> metadata
          (db/decode-json-pgobject)
          (ctf/decode-file-metadata)))

(defn decode-fragment-metadata
  "Decode the fragment's row metadata, not the root metadata schema.
  Keep unrecognized values and partial identities distinguishable from
  legacy rows which lack both identity keys."
  [metadata]
  (some-> metadata
          (db/decode-json-pgobject)
          (d/update-when :kind #(case % "page" :page "components" :components %))
          (d/update-when :page-id #(or (uuid/parse* %) %))))

(def ^:private schema:update-params
  [:map {:closed true}
   [:id ::sm/uuid]
   [:type [:enum "main" "snapshot"]]
   [:file-id ::sm/uuid]
   [:backend {:optional true} [:enum "db" "storage"]]
   [:metadata {:optional true} ctf/schema:file-metadata]
   ;; The storage object the persisted row pointed at before this write; it is
   ;; the object to touch when the row replaces it. Required so a new caller
   ;; must decide it explicitly (nil for a new row) instead of leaking it.
   [:storage-object-id [:maybe ::sm/uuid]]
   [:data {:optional true} bytes?]
   [:created-at {:optional true} ::ct/inst]
   [:modified-at {:optional true} [:maybe ::ct/inst]]
   [:deleted-at {:optional true} [:maybe ::ct/inst]]])

(def ^:private check-update-params
  (sm/check-fn schema:update-params :hint "invalid params received for update"))

(defn upsert!
  "Create or update a root of the same type (main or snapshot).

  `:storage-object-id` is the storage object the persisted row pointed at
  before this write (nil for a new row or a row that had none), not the
  object the new content will live in: the write resolves that itself. The
  previous object is marked as touched before the row is replaced, so the
  storage GC can reclaim the blob once nothing references it.

  The function does not query the row: the caller must hand the pointer it
  read. Returns a map with `:written` (whether a row was written) and the
  `:storage-object-id` of the object this write created, nil for the `db`
  and `legacy-db` backends."
  [cfg params & {:as opts}]
  (let [params        (-> (check-update-params params)
                          (update :backend default-backend))
        old-object-id (:storage-object-id params)
        write-row     (fn [cfg row]
                        (some->> old-object-id (touch-storage-object cfg))
                        (upsert-in-database old-object-id cfg row))
        {:keys [result storage-object-id]} (handle-persistence cfg params write-row)]
    {:written (pos? (db/get-update-count result))
     :storage-object-id storage-object-id}))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; POINTER-MAP
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn load-pointer
  "Load the content of a fragment row.

  Internal maintenance can read marked rows until `objects-gc` purges them.
  The public `get-file-fragment` RPC only serves unmarked rows. Snapshot
  restore also requires unmarked rows before publishing their pointers."
  [cfg file-id id]
  ;; Keep the include-marked behavior explicit: `db/get*` only filters
  ;; rows by `deleted_at` when that column is selected, and a fragment a
  ;; previous pass marked must still load until `objects-gc` purges it.
  (let [fragment (db/get* cfg :file-data
                          {:id id :file-id file-id :type "fragment"}
                          {::sql/columns [:data :backend :file_id :id :storage_object_id]
                           ::db/remove-deleted false})]

    (l/trc :hint "load pointer"
           :file-id (str file-id)
           :id (str id)
           :found (some? fragment))

    (when-not fragment
      (ex/raise :type :internal
                :code :fragment-not-found
                :hint "fragment not found"
                :file-id file-id
                :fragment-id id))

    ;; 2.20 only: nested legacy pointers belong to this fragment's file.
    (binding [pmap/*legacy-file-id* file-id]
      (-> (resolve-file-data cfg fragment)
          (get :data)
          (blob/decode)))))

(defmacro with-pointers
  "Bind the fragment loader around `body`. All pointer derefs must happen
  inside the body; a pointer derefed outside of it raises because there is
  no loader bound. The loader resolves each pointer with the file id its
  metadata carries, so it is not scoped to one file."
  [cfg & body]
  `(binding [pmap/*load-fn* (partial load-pointer ~cfg)]
     ~@body))

(defmacro with-tracked
  "Bind a fresh tracked set around `body`, without a fragment loader.
  For write paths that create pointers before any file exists to load
  from (e.g. file creation): wrapping tracks new pointers, while a
  deref that needs the loader still fails loudly."
  [& body]
  `(binding [pmap/*tracked* (pmap/create-tracked)]
     ~@body))

(defmacro with-untracked
  "Run `body` with pointer tracking disabled. For validation passes
   that must not track anything for persistence: pointers created
   inside are not collected, and derefs still go through the bound
   loader when there is one."
  [& body]
  `(binding [pmap/*tracked* nil]
     ~@body))

(defmacro with-tracked-pointers
  "Bind a fresh tracked set plus the fragment loader around `body`. For
  write paths that create or modify pointers."
  [cfg & body]
  `(binding [pmap/*tracked* (pmap/create-tracked)
             pmap/*load-fn* (partial load-pointer ~cfg)]
     ~@body))

(defn process-pointers
  "Apply a function to all pointers on the file. Usuly used for
  dereference the pointer to a plain value before some processing."
  [fdata update-fn]
  (let [update-fn' (fn [val]
                     (if (pmap/pointer-map? val)
                       (update-fn val)
                       val))]
    (-> fdata
        (d/update-vals update-fn')
        (update :pages-index d/update-vals update-fn'))))

(defn realize-pointers
  "Process a file and remove all instances of pointers realizing them to
  plain data. Every pointer resolves its own fragment with the file id in
  its metadata, so no file id is needed here and a snapshot map resolves
  exactly like the live file."
  [cfg {:keys [data] :as file}]
  (assoc file :data (with-pointers cfg (process-pointers data deref))))

(defn- get-pointer-entries
  "Return [path pointer] pairs from the payload without loading pointers
  or collapsing distinct occurrences of the same fragment id."
  [data]
  (concat (keep (fn [[attr value]]
                  (when (pmap/pointer-map? value)
                    [[attr] value]))
                data)
          (keep (fn [[page-id value]]
                  (when (pmap/pointer-map? value)
                    [[:pages-index page-id] value]))
                (when-not (pmap/pointer-map? (:pages-index data))
                  (:pages-index data)))))

(def ^:private fragment-identity-keys
  [:kind :page-id])

(defn- get-fragment-identity
  [[attr page-id]]
  (case attr
    :pages-index {:kind :page :page-id page-id}
    :components {:kind :components}))

(def ^:private sql:get-publishable-fragments
  "SELECT id, metadata FROM file_data
    WHERE file_id = ? AND id = ANY(?::uuid[])
      AND type = 'fragment' AND deleted_at IS NULL
    ORDER BY id FOR SHARE")

(defn- raise-fragment-identity-mismatch
  [file-id pointer]
  (ex/raise :type :internal
            :code :fragment-identity-mismatch
            :hint "fragment identity does not match its published position"
            :file-id file-id
            :fragment-id (pmap/get-id pointer)))

(defn- validate-existing-fragments
  [cfg file-id entries]
  (when (seq entries)
    (let [by-id (group-by (comp pmap/get-id second) entries)
          conn  (db/get-connection cfg)]
      (doseq [batch (partition-all 64 (sort (keys by-id)))]
        (let [rows (into {} (map (juxt :id identity))
                         (db/exec! conn [sql:get-publishable-fragments file-id
                                         (db/create-array conn "uuid" batch)]))]
          (doseq [id batch]
            (let [row (or (get rows id)
                          (ex/raise :type :internal
                                    :code :fragment-not-found
                                    :hint "file fragment is missing or marked for deletion"
                                    :file-id file-id
                                    :fragment-id id))
                  identity (select-keys (decode-fragment-metadata (:metadata row)) fragment-identity-keys)]
              ;; An old writer can copy identity into the pointer but not
              ;; into the row. A row without identity stays legacy.
              (when (seq identity)
                (doseq [[path pointer] (get by-id id)]
                  (when-not (= identity (get-fragment-identity path)
                               (select-keys (meta pointer) fragment-identity-keys))
                    (raise-fragment-identity-mismatch file-id pointer)))))))))))

(defn- encode-root
  [data entries]
  ;; Use the serialization pass to catch pointers nested in an invalid
  ;; position without walking shapes or loading any clean fragment. Count
  ;; occurrences, since the same pointer instance can appear elsewhere too.
  (let [remaining (IdentityHashMap.)]
    (doseq [[_ pointer] entries]
      (.put remaining pointer (inc (long (.getOrDefault remaining pointer 0)))))
    (binding [pmap/*write-guard*
              (fn [pointer]
                (let [n (long (.getOrDefault remaining pointer 0))]
                  (if (pos? n)
                    (.put remaining pointer (dec n))
                    (pmap/reject-write pointer))))]
      (blob/encode data))))

(defn- encode-fragment
  ^bytes [pointer]
  (binding [pmap/*write-guard* pmap/reject-write]
    (blob/encode (pmap/get-write-content pointer))))

(defn- get-distinct-fragment-pointers
  [file-id entries]
  (reduce (fn [pointers [_ pointer]]
            (let [id (pmap/get-id pointer)]
              (if-let [existing (get pointers id)]
                (do
                  ;; Clean pointers name the same stored row. Never load one
                  ;; to compare it with a proposed write to that identity.
                  (when (or (not= (pmap/modified? existing) (pmap/modified? pointer))
                            (and (pmap/modified? pointer)
                                 (not (identical? existing pointer))
                                 (or (not= (select-keys (meta existing) fragment-identity-keys)
                                           (select-keys (meta pointer) fragment-identity-keys))
                                     (not (Arrays/equals (encode-fragment existing)
                                                         (encode-fragment pointer))))))
                    (raise-fragment-collision file-id id nil))
                  pointers)
                (assoc pointers id pointer))))
          {}
          entries))

(defn- insert-fragment
  [cfg file-id id pointer]
  (l/trc :hint "persist pointer" :file-id (str file-id) :id (str id))
  (handle-persistence cfg
                      {:id id
                       :file-id file-id
                       :type "fragment"
                       :backend (default-backend nil)
                       :metadata (select-keys (meta pointer) fragment-identity-keys)
                       :data (encode-fragment pointer)}
                      insert-fragment-row))

(defn encode-file-data
  "Validate and encode a file or snapshot root inside its write transaction.
  Only the main writer persists modified fragments. Writers that reuse
  fragments require clean pointers to live rows."
  [cfg file-id data & {:keys [write-fragments]}]
  (let [entries  (vec (get-pointer-entries data))
        new?     #(and write-fragments (pmap/modified? %))]
    (doseq [[[attr page-id] pointer] entries]
      (when-not (or (= attr :components)
                    (and (= attr :pages-index) (uuid? page-id)))
        (pmap/reject-write pointer))
      (let [owner (:file-id (meta pointer))]
        (when (not= owner file-id)
          (ex/raise :type :internal
                    :code (if (nil? owner) :pointer-without-file-id :foreign-file-fragment)
                    :hint "pointer does not belong to its file"
                    :file-id file-id
                    :fragment-id (pmap/get-id pointer))))
      (when (pmap/modified? pointer)
        (if write-fragments
          (get-fragment-write-content file-id pointer)
          (ex/raise :type :internal
                    :code :modified-fragment-reference
                    :hint "cannot reuse a fragment with modified content"
                    :file-id file-id
                    :fragment-id (pmap/get-id pointer))))
      (when (and (new? pointer)
                 (not= (get-fragment-identity [attr page-id])
                       (select-keys (meta pointer) fragment-identity-keys)))
        (raise-fragment-identity-mismatch file-id pointer)))
    (let [encoded  (encode-root data entries)
          pointers (get-distinct-fragment-pointers file-id entries)]
      ;; The file map alone does not attest that a clean pointer was read
      ;; from a locked source. Check row identity and liveness, not bytes.
      (validate-existing-fragments cfg file-id (remove (comp new? second) entries))
      (doseq [[id pointer] pointers
              :when (new? pointer)]
        (insert-fragment cfg file-id id pointer))
      encoded)))

(defn get-used-pointer-ids
  "Given a file data map, return all pointer ids used in the data.
  This is a plain readout with no liveness meaning of its own: file-gc
  unions it over the main file and every unpurged snapshot (see
  `app.tasks.file-gc/clean-fragments!` for the actual liveness rule)."
  [data]
  (into #{} (map (comp pmap/get-id second)) (get-pointer-entries data)))

(def ^:private sql:lock-fragments
  "SELECT id FROM file_data
    WHERE file_id = ? AND id = ANY(?::uuid[])
    ORDER BY id FOR SHARE")

(def ^:private sql:get-restore-fragments
  "SELECT id, file_id, backend, storage_object_id, data
     FROM file_data
    WHERE file_id = ? AND id = ANY(?::uuid[])
      AND type = 'fragment' AND deleted_at IS NULL")

(defn- validate-restore-fragment
  [cfg file-id id row]
  (when-not row
    (ex/raise :type :internal
              :code :fragment-not-found
              :hint "snapshot fragment is missing or marked for deletion"
              :file-id file-id
              :fragment-id id))
  (let [data (->> row
                  (resolve-file-data cfg)
                  (decode-file-data cfg)
                  :data)]
    (when-not (map? data)
      (ex/raise :type :internal
                :code :invalid-fragment-payload
                :hint "snapshot fragment has no readable map"
                :file-id file-id
                :fragment-id id))))

(defn validate-restore-fragments
  "Check that the snapshot pointers can be published without replacing them.
  The caller holds the file lock in the restore transaction."
  [{:keys [::db/conn] :as cfg} file-id data]
  (let [pointers (map second (get-pointer-entries data))]
    (doseq [pointer pointers
            :let [owner (:file-id (meta pointer))]]
      (when (not= file-id owner)
        (ex/raise :type :internal
                  :code (if (nil? owner) :pointer-without-file-id :foreign-snapshot-fragment)
                  :hint "snapshot pointer does not belong to its file"
                  :file-id file-id
                  :fragment-id (pmap/get-id pointer))))
    (let [ids (into (sorted-set) (map pmap/get-id) pointers)]
      (doseq [batch (partition-all 64 ids)]
        (let [batch-id-array (db/create-array conn "uuid" batch)
              locked         (into #{} (map :id)
                                   (db/exec! conn [sql:lock-fragments file-id batch-id-array]))
              rows           (into {} (map (juxt :id identity))
                                   (db/exec! conn [sql:get-restore-fragments file-id batch-id-array]))]
          (doseq [id batch]
            (validate-restore-fragment cfg file-id id (when (contains? locked id)
                                                        (get rows id)))))))))

(defn- wrap-fragment
  [data file-id identity]
  (let [pointer (pmap/wrap data)
        metadata (meta pointer)]
    ;; Do not retarget a pointer from another file (or invent a missing
    ;; owner). The encoder rejects it. For a local, unpublished pointer,
    ;; the final position overrides any metadata copied by assoc or wrap.
    (if (and (pmap/modified? pointer)
             (pmap/loaded? pointer)
             (= file-id (:file-id metadata)))
      (pmap/with-write-metadata pointer (merge (dissoc metadata :kind :page-id) identity))
      pointer)))

(defn enable-pointer-map
  "Enable the fdata/pointer-map feature on the file.

  Assign new pointers their owner and identity from the write position.
  Existing references retain their original metadata and ID."
  [{:keys [id] :as file} & _opts]
  (binding [pmap/*metadata* (assoc pmap/*metadata* :file-id id)]
    (-> file
        (update :data (fn [fdata]
                        (-> fdata
                            (d/update-when :pages-index
                                           (fn [pages]
                                             (reduce-kv (fn [result page-id page]
                                                          (assoc result page-id
                                                                 (wrap-fragment page id (get-fragment-identity [:pages-index page-id]))))
                                                        pages pages)))
                            (d/update-when :components wrap-fragment id (get-fragment-identity [:components])))))
        (update :features conj "fdata/pointer-map"))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; GENERAL PURPOSE HELPERS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn realize
  "A helper that combines realize-pointers and realize-objects"
  [cfg file]
  (->> file
       (realize-pointers cfg)
       (realize-objects cfg)))

(defn realize-entry
  "Realize a file data entry (a page or the components map) to plain
  data for value comparison: deref pointers and convert objects-maps
  with the same `into {}` production uses. Requires *load-fn* bound."
  [entry]
  (let [entry (if (pmap/pointer-map? entry) (deref entry) entry)]
    (if (and (map? entry) (contains? entry :objects))
      (let [objects (:objects entry)]
        (assoc entry :objects (if (omap/objects-map? objects)
                                (into {} objects)
                                objects)))
      entry)))

(defn original-pointers
  "Snapshot the current pointer layout of file data, mapping each
  pointer position to its PointerMap. No loading involved."
  [fdata]
  {:root  (into {} (filter (fn [[_ v]] (pmap/pointer-map? v))) fdata)
   :pages (into {} (filter (fn [[_ v]] (pmap/pointer-map? v)))
                (:pages-index fdata {}))})

(defn reattach-unchanged
  "Put back the original fragment pointers wherever the current value
  is value-equal to the stored fragment, so unchanged positions keep
  their ids and no new fragment rows are persisted for them. `current`
  may be a PointerMap (file-gc) or a plain page (the migration read
  path); `orig` always comes from `original-pointers`. Anything added,
  removed or actually changed keeps the current value. Requires
  *load-fn* bound."
  [{:keys [root pages]} file]
  (letfn [(reattach [current orig]
            (if (or (identical? current orig)
                    (= (realize-entry current) (realize-entry orig)))
              orig
              current))
          (reattach-all [m origs]
            (reduce-kv (fn [m k orig]
                         (if (contains? m k)
                           (update m k reattach orig)
                           m))
                       m origs))]
    (update file :data (fn [data]
                         (cond-> (reattach-all data root)
                           (contains? data :pages-index)
                           (update :pages-index reattach-all pages))))))
