;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.delete-object
  "A generic task for object deletion cascade handling"
  (:require
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.db :as db]
   [app.db.sql :as-alias sql]
   [app.features.deletion-order :as orders]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.rpc.commands.files :as files]
   [app.rpc.commands.profile :as profile]
   [app.storage :as sto]
   [integrant.core :as ig]))

(def ^:dynamic *team-deletion* false)

(def ^:dynamic *order* nil)

(def ^:dynamic *deleting-file-ids*
  "Ids of the files the running cascade is going to delete. Bound by
  the `:project` method with its own files so `:file` only absorbs the
  dependents that survive: absorbing into files that die in the same
  run is wasted work. Legacy team deletions skip absorption entirely;
  generation-backed cascades must still consider independent survivors."
  nil)

(def ^:dynamic *cascade*
  "Accumulates the ids marked deleted by the current cascade execution,
  grouped by entity. Bound by the task entry point; nil on direct calls
  (e.g. objects-gc, whose purges are announced by their own procs)."
  nil)

(defn- record
  [kind id]
  (when (some? *cascade*)
    (swap! *cascade* update kind conj id)))

(defn- top-exists?
  "Skip missing team and profile rows before the cascade reports them.
  File and project handlers check existence when they lock the row."
  [{:keys [::db/conn]} {:keys [object id]}]
  (if (contains? #{:team :profile} object)
    (some? (db/get* conn object {:id id}
                    {::db/remove-deleted false
                     ::sql/columns [:id]}))
    true))

(defn- earliest-deadline
  [deadline inherited]
  (if (and (some? inherited) (ct/is-before? inherited deadline))
    inherited
    deadline))

(defmulti delete-object
  (fn [_ props] (:object props)))

(defn- eligible-child?
  [conn object {:keys [id deleted-at]}]
  (or (nil? *order*)
      (nil? deleted-at)
      (= (select-keys *order* [:root-type :root-id])
         (select-keys (orders/get-deletion-order conn object id) [:root-type :root-id]))))

(defn- cascade-child
  [{:keys [::db/conn] :as cfg} object id deleted-at membership]
  (let [params {:object object :id id :deleted-at deleted-at}]
    (if (nil? *order*)
      (delete-object cfg params)
      (let [profile-id (:owner-profile-id membership)
            where      (-> membership
                           (dissoc :owner-profile-id)
                           (assoc :id id))]
        ;; Match the current parent under the child lock. An explicit new
        ;; order can bring forward a verified descendant of the same root,
        ;; but cannot take over independent or unverified deletion marks.
        (when-let [child (db/get* conn object where {::db/for-update true
                                                     ::db/remove-deleted false
                                                     ::sql/columns [:id :deleted-at]})]
          (when (and (eligible-child? conn object child)
                     (or (nil? profile-id)
                         (db/get* conn :team-profile-rel
                                  {:profile-id profile-id :team-id id :is-owner true}
                                  {::db/for-update true ::sql/columns [:profile-id]})))
            (orders/record-order conn object id *order*)
            (delete-object cfg params)
            (orders/record-propagation conn object id (:generation *order*))))))))

(defmethod delete-object :snapshot
  [{:keys [::db/conn] :as cfg} {:keys [id file-id deleted-at]}]
  (l/trc :obj "snapshot" :id (str id) :file-id (str file-id)
         :deleted-at (ct/format-inst deleted-at))

  (db/update! conn :file-change
              {:deleted-at deleted-at
               :updated-at (ct/now)}
              {:id id :file-id file-id}
              {::db/return-keys false})

  (db/update! conn :file-data
              {:deleted-at deleted-at}
              {:id id :file-id file-id :type "snapshot"}
              {::db/return-keys false}))

(defn- delete-file
  [{:keys [::db/conn] :as cfg} file deleted-at {:keys [file-ids]}]
  (let [{:keys [id is-shared]} file
        deleted-at (earliest-deadline deleted-at (:deleted-at file))]

    (l/trc :obj "file" :id (str id)
           :deleted-at (ct/format-inst deleted-at))

    (db/update! conn :file
                {:deleted-at deleted-at
                 :is-shared false}
                {:id id}
                {::db/return-keys false})

    (when (and is-shared
               ;; Legacy team deletions skip absorption: their files die
               ;; together. Independent orders can survive a guarded cascade.
               (not *team-deletion*))
      ;; NOTE: we don't prevent file deletion on absorb operation failure.
      ;; Only live dependents outside this cascade matter: if the whole
      ;; closure dies together there is nothing to absorb and the
      ;; relations die with their files (both FKs are ON DELETE CASCADE).
      ;; DEPRECATED `:file-ids`: jobs queued by the previous release
      ;; already deleted the relations in the RPC, so the live lookup
      ;; finds nothing. Trust their snapshot for one release; new jobs
      ;; never carry the key.
      (let [doomed     (or *deleting-file-ids* #{})
            dependents (if (seq file-ids)
                         (into [] (remove doomed) file-ids)
                         (into [] (remove doomed)
                               (files/get-referenced-files conn id)))]
        (when (seq dependents)
          ;; The relations are dropped unconditionally, before the absorb
          ;; runs: they are dead weight once the library is being
          ;; deleted, regardless of whether the absorb succeeds. A
          ;; failure here fails the job instead of being swallowed,
          ;; like every other write in the cascade.
          (db/delete! conn :file-library-rel {:library-file-id id})
          ;; Runs in the caller transaction: a nested transaction here
          ;; would join it anyway, so the call goes directly. The
          ;; savepoint contains an absorb failure: it rolls back the
          ;; whole absorb and the cascade goes on.
          ;; Nothing retries the absorb itself: the job succeeds and the
          ;; dependents keep the data they had before the absorb ran.
          (let [sp (db/savepoint conn "absorb-library")]
            (try
              (files/absorb-library cfg id :file-ids dependents)
              (catch Throwable cause
                (db/rollback! conn sp)
                (l/warn :hint "error on absorbing library"
                        :file-id id
                        :cause cause))
              (finally
                (db/release! conn sp)))))))

    ;; Mark file media objects to be deleted
    (db/update! conn :file-media-object
                {:deleted-at deleted-at}
                {:file-id id}
                {::db/return-keys false})

    ;; Mark thumbnails to be deleted
    (db/update! conn :file-thumbnail
                {:deleted-at deleted-at}
                {:file-id id}
                {::db/return-keys false})

    (db/update! conn :file-tagged-object-thumbnail
                {:deleted-at deleted-at}
                {:file-id id}
                {::db/return-keys false})

    (record :files id)))

(def ^:private sql:lock-file-for-deletion
  ;; Older purge jobs carry the original request time. Compare it at
  ;; PostgreSQL's timestamp precision, not the application's precision.
  "SELECT f.id, f.deleted_at, f.is_shared, p.deleted_at AS project_deleted_at,
          f.deleted_at = ?::timestamptz AS current_deletion
     FROM file AS f
     JOIN project AS p ON (p.id = f.project_id)
    WHERE f.id = ?
      FOR UPDATE OF f")

(defmethod delete-object :file
  [{:keys [::db/conn] :as cfg} {:keys [id deleted-at ::queued] :as params}]
  (when-let [file (db/exec-one! conn [sql:lock-file-for-deletion deleted-at id])]
    (when (or (not queued) (:current-deletion file))
      (delete-file cfg file (earliest-deadline deleted-at (:project-deleted-at file)) params))))

(def ^:private sql:lock-project-files
  "SELECT id, deleted_at, is_shared
     FROM file
    WHERE project_id = ?
    ORDER BY id
      FOR UPDATE")

(def ^:private sql:lock-project-for-deletion
  "SELECT deleted_at, deleted_at = ?::timestamptz AS current_deletion
     FROM project
    WHERE id = ?
      FOR UPDATE")

(defmethod delete-object :project
  [{:keys [::db/conn] :as cfg} {:keys [id deleted-at ::queued]}]
  (when-let [project (db/exec-one! conn [sql:lock-project-for-deletion deleted-at id])]
    (when (or (not queued) (:current-deletion project))
      (let [deleted-at (earliest-deadline deleted-at (:deleted-at project))]
        (l/trc :obj "project" :id (str id)
               :deleted-at (ct/format-inst deleted-at))

        (db/update! conn :project
                    {:deleted-at deleted-at}
                    {:id id}
                    {::db/return-keys false})

        (let [files (db/exec! conn [sql:lock-project-files id])]
          ;; Independent orders survive this cascade and may need absorption.
          (binding [*deleting-file-ids* (into #{} (comp (filter #(eligible-child? conn :file %))
                                                        d/xf:map-id)
                                              files)]
            (doseq [file files]
              (cascade-child cfg :file (:id file) deleted-at {:project-id id}))))

        (record :projects id)))))

(defmethod delete-object :team
  [{:keys [::db/conn] :as cfg} {:keys [id deleted-at]}]
  (l/trc :obj "team" :id (str id)
         :deleted-at (ct/format-inst deleted-at))
  (db/update! conn :team
              {:deleted-at deleted-at}
              {:id id}
              {::db/return-keys false})

  (db/update! conn :team-font-variant
              {:deleted-at deleted-at}
              {:team-id id}
              {::db/return-keys false})

  (binding [*team-deletion* (nil? *order*)]
    (doseq [project (db/query conn :project
                              {:team-id id}
                              {::sql/columns [:id]
                               ::sql/order-by [:id]})]
      (cascade-child cfg :project (:id project) deleted-at {:team-id id})))

  (record :teams id))

(defmethod delete-object :profile
  [{:keys [::db/conn] :as cfg} {:keys [id deleted-at]}]
  (l/trc :obj "profile" :id (str id)
         :deleted-at (ct/format-inst deleted-at))

  (db/update! conn :profile
              {:deleted-at deleted-at}
              {:id id}
              {::db/return-keys false})

  (doseq [team (profile/get-owned-teams conn id)]
    (jobs/heartbeat cfg)
    (cascade-child cfg :team (:id team) deleted-at {:owner-profile-id id})))

(defmethod delete-object :default
  [_cfg props]
  (l/wrn :obj (:object props) :hint "not implementation found"))

(def ^:private schema:legacy-delete-object-params
  [:map
   [:object [:enum :snapshot :team :project :profile :file]]
   [:deleted-at ::ct/inst]
   [:id ::sm/uuid]
   ;; DEPRECATED: no code reads it. Jobs queued by earlier releases may still
   ;; carry it, and the open map decodes it without this entry; it stays
   ;; documented so nobody reuses the name with a new meaning.
   [:purge {:optional true} :boolean]
   [:file-id {:optional true} ::sm/uuid]
   ;; DEPRECATED: only jobs queued before the cascade owned the
   ;; relations carry it (their RPC already deleted them). Remove once
   ;; no such rows can be left.
   [:file-ids {:optional true} [:vector ::sm/uuid]]])

(def ^:private schema:generated-delete-object-params
  [:map {:closed true}
   [:object [:enum :team :project :profile :file]]
   [:id ::sm/uuid]
   [:generation ::sm/uuid]])

(defn- generated-order?
  [params]
  (and (map? params) (contains? params :generation)))

(def schema:delete-object-params
  [:multi {:dispatch #(if (generated-order? %) :generated :legacy)}
   [:legacy schema:legacy-delete-object-params]
   [:generated schema:generated-delete-object-params]])

(defn- get-current-params
  [cfg {:keys [object id generation] :as params}]
  (cond
    (generated-order? params)
    (if-not (orders/enabled?)
      (ex/raise :type :restriction
                :code :deletion-generation-not-enabled
                :hint "deletion generations are not enabled")
      (when (and (uuid? generation) (contains? #{:team :project :profile :file} object))
        (when-let [target (db/get* cfg object {:id id}
                                   {::db/for-update true ::db/remove-deleted false
                                    ::sql/columns [:id :deleted-at]})]
          (let [order (orders/get-deletion-order cfg object id)]
            (when (and (some? (:deleted-at target))
                       (= generation (:generation order))
                       (= object (:root-type order))
                       (= id (:root-id order))
                       (nil? (:propagated-at order)))
              (assoc params :deleted-at (:deleted-at target) ::order order))))))

    (and (orders/enabled?) (not= object :snapshot))
    ;; The old payload has no durable proof of its generation. A matching
    ;; deletion deadline alone must not authorize it.
    (do
      (l/wrn :hint "skipping deletion cascade without a verified generation"
             :obj object :id id)
      nil)

    (top-exists? cfg params)
    params))

(defn execute-delete-object
  "Plain job handler: run the delete-object multimethod on the provided
  params, tracking the cascade and reporting it as an audit event when
  anything was marked. Runs inside the caller transaction (the job-def
  handler opens it with `tx-run!`)."
  [cfg params]
  (when-let [params (get-current-params cfg params)]
    (binding [*cascade* (atom {:teams [] :projects [] :files []})
              *order* (::order params)]
      (delete-object cfg params)
      (let [{:keys [teams projects files]} @*cascade*]
        (when (or (seq teams) (seq projects) (seq files))
          ;; Flat team ids, so a consumer can key on them without
          ;; joining production tables.
          (let [team-ids (audit/get-team-ids cfg
                                             {:team-ids teams
                                              :project-ids projects
                                              :file-ids files})]
            (audit/submit cfg {:name "delete-object-with-cascade"
                               :type "action"
                               :props {:object (:object params)
                                       :id (:id params)
                                       :deleted-at (:deleted-at params)
                                       :team-ids (vec team-ids)
                                       :objects {:team-ids teams
                                                 :project-ids projects
                                                 :file-ids files}}
                               :context {:triggered-by "delete-object"}}))))
      (when *order*
        (orders/record-propagation cfg (:object params) (:id params) (:generation params)))
      nil)))

(defmethod ig/assert-key ::job-def
  [_ params]
  (assert (db/pool? (::db/pool params)) "expected a valid database pool")
  (assert (sto/valid-storage? (::sto/storage params)) "expected valid storage to be provided"))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name      :delete-object
   ::jobs/schema    schema:delete-object-params
   ::jobs/handler
   (fn [context params]
     ;; A queued file or project job must match the current mark. Direct
     ;; SREPL calls and real ancestor cascades can start from live rows.
     (db/tx-run! cfg execute-delete-object (assoc params ::queued (some? context))))
   ::jobs/decoder   (sm/decoder schema:delete-object-params sm/json-transformer)
   ::jobs/validator (sm/validator schema:delete-object-params)})
