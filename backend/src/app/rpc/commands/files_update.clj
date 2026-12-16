;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.files-update
  (:require
   [app.binfile.common :as bfc]
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.features :as cfeat]
   [app.common.files.branch-merge :as bm]
   [app.common.files.changes :as cpc]
   [app.common.files.migrations :as fmg]
   [app.common.files.repair :as cfr]
   [app.common.files.review-activity :as ra]
   [app.common.files.validate :as val]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.features.file-snapshots :as fsnap]
   [app.features.logical-deletion :as ldel]
   [app.http.errors :as errors]
   [app.loggers.audit :as audit]
   [app.loggers.webhooks :as webhooks]
   [app.metrics :as mtx]
   [app.msgbus :as mbus]
   [app.redis :as rds]
   [app.rpc :as-alias rpc]
   [app.rpc.climit :as climit]
   [app.rpc.commands.files :as files]
   [app.rpc.commands.teams :as teams]
   [app.rpc.doc :as-alias doc]
   [app.rpc.helpers :as rph]
   [app.util.blob :as blob]
   [app.util.pointer-map :as pmap]
   [app.util.services :as sv]
   [clojure.set :as set]
   [cuerdas.core :as str]))

(declare ^:private get-lagged-changes)
(declare ^:private send-notifications!)
(declare ^:private send-repair-notifications)
(declare ^:private update-file)
(declare ^:private update-file*)
(declare ^:private process-changes-and-validate)
(declare ^:private take-snapshot?)

;; PUBLIC API; intended to be used outside of this module
(declare update-file!)
(declare update-file-data!)
(declare persist-file!)
(declare invalidate-caches!)
(declare ^:private persist-branch-file!)
(declare get-file)

;; --- SCHEMA

(def ^:private
  schema:update-file
  [:map {:title "update-file"}
   [:id ::sm/uuid]
   [:session-id ::sm/uuid]
   [:revn {:min 0} ::sm/int]
   [:vern {:min 0} ::sm/int]
   [:features {:optional true} ::cfeat/features]
   [:changes {:optional true} [:vector cpc/schema:change]]
   [:changes-with-metadata {:optional true}
    [:vector [:map
              [:changes [:vector cpc/schema:change]]
              [:commit-id {:optional true} ::sm/uuid]
              [:hint-origin {:optional true} :keyword]
              [:hint-events {:optional true} [:vector [:string {:max 250}]]]]]]
   [:skip-validate {:optional true} ::sm/boolean]])

(def ^:private
  schema:update-file-result
  [:map {:title "update-file-result"}
   ;; The revision the file had before this update
   [:revn {:min 0} ::sm/int]
   ;; Every change stored after the incoming revision, this one included
   [:lagged
    [:vector
     [:map
      [:changes [:vector cpc/schema:change]]
      [:file-id ::sm/uuid]
      [:id ::sm/uuid]
      [:revn {:min 0} ::sm/int]
      [:session-id ::sm/uuid]]]]
   ;; Commits not saved: the first one that failed and every later one
   [:rejected {:optional true}
    [:map
     [:commit-ids [:vector ::sm/uuid]]
     [:failed-commit-id ::sm/uuid]
     ;; The data the failed commit touches was invalid before it
     [:preexisting-damage {:optional true} :boolean]
     [:error
      [:map
       [:type :keyword]
       [:code {:optional true} [:maybe :keyword]]
       [:hint {:optional true} [:maybe :string]]
       [:details {:optional true} [:vector :any]]]]]]])

;; --- HELPERS

(def ^:private sql:media-rows-by-id
  "SELECT id, file_id FROM file_media_object WHERE id = ANY(?)")

(defn- media-id-map-from-index
  "The media id map a branch's op log row stamps, from the remap a
  save's media fix-up applied: `{old-id -> new-id}` restricted to the
  copies whose source row the branch's source file owns, transit-encoded
  for the jsonb column. A copy of media from another file is branch-own
  media with no pairing to record, and only the source's pairing is
  what a comparison rebuilds from the stamps
  (`files_branch.clj::branch-media-pairs`)."
  [conn source-file-id media-index]
  (when-not (empty? media-index)
    (let [owners (->> (db/exec! conn [sql:media-rows-by-id
                                      (db/create-array conn "uuid"
                                                       (keys media-index))])
                      (into #{} (comp (filter #(= source-file-id (:file-id %)))
                                      (map :id))))
          owned   (fn [id] (contains? owners id))]
      (some-> (not-empty (into {} (filter (comp owned key)) media-index))
              db/tjson))))

;; File changes that affect to the library, and must be notified
;; to all clients using it.

(def ^:private library-change-types
  #{:add-color
    :mod-color
    :del-color
    :add-media
    :mod-media
    :del-media
    :add-component
    :mod-component
    :del-component
    :restore-component
    :add-typography
    :mod-typography
    :del-typography})

(def ^:private token-change-types
  #{:set-tokens-lib
    :set-token
    :set-token-set
    :set-token-theme
    :rename-token-set-group
    :move-token-set
    :move-token-set-group
    :set-base-font-size})

(def ^:private file-change-types
  #{:add-obj
    :mod-obj
    :del-obj
    :reg-objects
    :mov-objects})

(defn- library-change?
  [{:keys [type] :as change}]
  (or (contains? library-change-types type)
      (contains? token-change-types type)
      (contains? file-change-types type)))

;; Not a real editor session: file-change messages with this id are
;; delivered to every connected session, including the saver.
(def repair-session-id
  #uuid "a11c0de5-0000-4000-8000-000000000001")

(defn- referential-integrity-error?
  [cause]
  (= :referential-integrity (:code (ex-data cause))))

(defn- record-repair-outcome
  [cfg outcome]
  (when-let [metrics (::mtx/metrics cfg)]
    (when (mtx/metrics? metrics)
      (mtx/run! metrics {:id :update-file-repair
                         :labels [(name outcome)]
                         :inc 1}))))

(defn- error-codes
  [errors]
  (into [] (keep :code) errors))

;; If features are specified from params and the final feature
;; set is different than the persisted one, update it on the
;; database.

(sv/defmethod ::update-file
  {::rpc/id-type :file
   ::climit/id [[:update-file/by-profile ::rpc/profile-id]
                [:update-file/global]]

   ::webhooks/event? true
   ::webhooks/batch-timeout (ct/duration "2m")
   ::webhooks/batch-key (webhooks/key-fn ::rpc/profile-id :id)

   ::sm/params schema:update-file
   ::sm/result schema:update-file-result
   ::doc/module :files
   ::doc/added "1.17"
   ::db/transaction true}
  [{:keys [::mtx/metrics ::db/conn] :as cfg}
   {:keys [::rpc/profile-id id changes changes-with-metadata] :as params}]

  (files/check-edition-permissions! conn profile-id id)
  (db/xact-lock! conn id)

  ;; The timer starts BEFORE `get-file`. A branch file stores no payload,
  ;; so that read folds the merge-base snapshot and the op log into the
  ;; derived document, and every other branch command (compare, merge,
  ;; update-from-source, materialize) creates its timer ahead of its own
  ;; file reads. Starting here puts a branch save's `branch-duration-ms`
  ;; on the same footing as theirs: the number covers the read, and for a
  ;; branch the derive inside it, as well as the rest of the save. The
  ;; trace below covers the read for an ordinary save as well, which is
  ;; what the request actually cost.
  (let [tpoint   (ct/tpoint)
        file     (get-file cfg id)
        team     (teams/get-team conn
                                 :profile-id profile-id
                                 :team-id (:team-id file))

        features (-> (cfeat/get-team-enabled-features cf/flags team)
                     (cfeat/check-client-features! (:features params))
                     (cfeat/check-file-features! (:features file)))

        changes  (if changes-with-metadata
                   (->> changes-with-metadata (mapcat :changes) vec)
                   (vec changes))

        ;; Saved commit by commit only when every group names its commit
        commits  (when (and (seq changes-with-metadata)
                            (every? :commit-id changes-with-metadata))
                   changes-with-metadata)

        params   (-> params
                     (assoc :profile-id profile-id)
                     (assoc :features (set/difference features cfeat/frontend-only-features))
                     (assoc :team team)
                     (assoc :file file)
                     (assoc :changes changes)
                     (assoc :commits commits))

        cfg      (assoc cfg ::timestamp (ct/now)
                        ::validation-timings (atom {}))]

    (when (not= (:vern params)
                (:vern file))
      (ex/raise :type :validation
                :code :vern-conflict
                :hint "A different version has been restored for the file."
                :context {:incoming-revn (:revn params)
                          :stored-revn (:revn file)}))

    (when (> (:revn params)
             (:revn file))
      (ex/raise :type :validation
                :code :revn-conflict
                :hint "The incoming revision number is greater that stored version."
                :context {:incoming-revn (:revn params)
                          :stored-revn (:revn file)}))

    ;; When newly computed features does not match exactly with the
    ;; features defined on team row, we update it
    (when-let [features (-> features
                            (set/difference (:features team))
                            (set/difference cfeat/no-team-inheritable-features)
                            (not-empty))]
      (let [features (-> features
                         (set/union (:features team))
                         (set/difference cfeat/no-team-inheritable-features)
                         (into-array))]
        (db/update! conn :team
                    {:features features}
                    {:id (:id team)}
                    {::db/return-keys false})))


    (mtx/run! metrics {:id :update-file-changes :inc (count changes)})

    (binding [l/*context* (some-> (meta params)
                                  (get :app.http/request)
                                  (errors/request->context))]
      (try
        (-> (update-file* cfg params tpoint)
            (rph/with-defer #(let [elapsed (tpoint)
                                   timings @(::validation-timings cfg)]
                               (l/dbg :hint "update-file"
                                      :file-id (str (:id file))
                                      :project-id (str (:project-id file))
                                      :team-id (str (:team-id file))
                                      :status "success"
                                      :time (ct/format-duration elapsed)
                                      :resolve-libs-ms (get timings :resolve-libs-ms)
                                      :process-changes-ms (get timings :process-changes-ms)
                                      :soft-validate-affected-ms (get timings :soft-validate-affected-ms)
                                      :soft-validate-schema-ms (get timings :soft-validate-schema-ms)
                                      :validate-affected-ms (get timings :validate-affected-ms)
                                      :validate-schema-ms (get timings :validate-schema-ms)
                                      :repair-ms (get timings :repair-ms)
                                      :reprocess-changes-ms (get timings :reprocess-changes-ms)))))
        (catch Throwable cause
          ;; NOTE: `with-defer` hooks only run on the success path
          ;; (`handle-response`), so timings collected before a hard
          ;; validation failure would be lost without this inline log.
          (let [timings @(::validation-timings cfg)]
            (l/dbg :hint "update-file"
                   :file-id (str (:id file))
                   :project-id (str (:project-id file))
                   :team-id (str (:team-id file))
                   :status "error"
                   :resolve-libs-ms (get timings :resolve-libs-ms)
                   :process-changes-ms (get timings :process-changes-ms)
                   :soft-validate-affected-ms (get timings :soft-validate-affected-ms)
                   :soft-validate-schema-ms (get timings :soft-validate-schema-ms)
                   :validate-affected-ms (get timings :validate-affected-ms)
                   :validate-schema-ms (get timings :validate-schema-ms)
                   :repair-ms (get timings :repair-ms)
                   :reprocess-changes-ms (get timings :reprocess-changes-ms)))
          (throw cause))))))

;; --- Branch review activity

(def ^:private sql:get-open-review-of-branch-file
  "SELECT r.id
     FROM file_branch_review AS r
     JOIN file_branch AS b ON (b.id = r.file_branch_id)
    WHERE b.branch_file_id = ?
      AND r.status = 'open'
      AND r.deleted_at IS NULL")

(defn- get-open-review-id
  "The open branch review of a branch file, if it has one. Resolved
  through the branch edge: the review no longer stores its two sides."
  [conn file-id]
  (:id (db/exec-one! conn [sql:get-open-review-of-branch-file file-id])))

(defn- track-review-activity
  "Wrap the changes application of a save so it also works out what the
  save did to each layer it touched, into the volatile `activity`: the
  touched layers are read before the changes apply and again after (see
  `app.common.files.review-activity`). Only the changes the save
  accepted (`::changes`) count: a rejected commit touched nothing."
  [update-fn activity]
  (fn [cfg file changes commits skip-validate]
    (let [before (ra/collect-before (:data file) (ra/touched changes))
          result (update-fn cfg file changes commits skip-validate)]
      (vreset! activity (ra/entries before (:data result) (ra/touched (::changes result))))
      result)))

(defn- record-review-activity
  "Record the activity of a save of a branch under review: who saved, the
  revn the save produced and what it did to each layer. A save that
  changed no layer records nothing."
  [conn review-id profile-id {:keys [revn]} entries timestamp]
  (when (seq entries)
    (db/insert! conn :file-branch-review-activity
                {:id (uuid/next)
                 :review-id review-id
                 :profile-id profile-id
                 :revn revn
                 :entries (blob/encode entries)
                 :created-at timestamp}
                {::db/return-keys false})))

(defn- update-file*
  "Internal function, part of the update-file process, that encapsulates
  the changes application offload to a separated thread and emit all
  corresponding notifications.

  Follow the inner implementation to `update-file-data!` function.

  `tpoint` is the request's own timer, threaded in so that a save routed
  to a branch's op log can report its duration on the audit event the way
  the other branch commands do. The timer is started by `update-file`
  before it reads the file, so a branch save's number includes the derive
  that every other branch command includes too.

  Only intended for internal use on this module."
  [{:keys [::db/conn ::timestamp] :as cfg}
   {:keys [profile-id file team features changes commits session-id skip-validate] :as params}
   tpoint]

  (fdata/with-tracked-pointers cfg

    (let [file (assoc file :features
                      (-> features
                          (set/difference cfeat/frontend-only-features)
                          (set/union (:features file))))

          ;; We need to preserve the original revn for the response
          revn
          (get file :revn)

          ;; A save of a branch under review records what it did to each
          ;; layer, for the activity of the review.
          review-id
          (when (:is-branch file)
            (get-open-review-id conn (:id file)))

          activity
          (volatile! nil)

          file
          (binding [cfeat/*current*  features
                    cfeat/*previous* (:features file)]
            (update-file-data! cfg file
                               (if review-id
                                 (track-review-activity process-changes-and-validate activity)
                                 process-changes-and-validate)
                               changes commits skip-validate))

          ;; Only the accepted changes are stored and broadcast. The xlog
          ;; row below keeps the client's changes, exactly as on an
          ;; ordinary save. `media-index` is the id remapping the media
          ;; fix-up applied ({foreign-id -> copy-id}); a branch stamps it
          ;; on the op log row so the comparison pairs from the branch's
          ;; own record.
          changes     (::changes file)
          rejected    (::rejected file)
          media-index (::media-index file)
          params      (assoc params :changes changes)
          file        (dissoc file ::changes ::rejected ::media-index)

          ;; A request whose first commit is rejected leaves the file as is
          saved?   (or (nil? rejected) (seq changes))
          snapshot (when saved? (::snapshot file))

          deleted-at
          (ct/plus timestamp (ct/duration {:hours 1}))

          ;; The id of the change row (xlog) goes to the audit event
          ;; too: a consumer that reads the event needs to know what the
          ;; save changed, and that row is the only place with it.
          file-change-id
          (uuid/next)

          repair
          (::repair file)

          snapshot-deleted-at
          (ct/plus timestamp (ldel/get-deletion-delay team))

          change-created-at
          (cond-> timestamp
            repair
            (ct/plus (ct/duration {:millis 1})))]

      (if repair
        (let [snapshot-file (or snapshot
                                (fdata/realize cfg (:original repair)))]
          (fsnap/create! cfg snapshot-file
                         {:label (str "internal/repair/" revn)
                          :created-by "system"
                          :deleted-at snapshot-deleted-at
                          :profile-id profile-id
                          :session-id repair-session-id}))
        (when snapshot
          (fsnap/create! cfg snapshot
                         {:label (str "internal/snapshot/" revn)
                          :created-by "system"
                          :deleted-at snapshot-deleted-at
                          :profile-id profile-id
                          :session-id session-id})))

      (when saved?
        (when repair
          (db/insert! conn :file-change
                      {:id (uuid/next)
                       :kind fchanges/revision-kind
                       :session-id repair-session-id
                       :profile-id profile-id
                       :created-at timestamp
                       :updated-at timestamp
                       :deleted-at deleted-at
                       :file-id (:id file)
                       :revn (:revn repair)
                       :version (:version file)
                       :changes (blob/encode (:changes repair))}
                      {::db/return-keys false})
          (l/wrn :hint "file auto-repaired"
                 :file-id (str (:id file))
                 :error-codes (error-codes (:errors repair))
                 :error-count (count (:errors repair))
                 :change-count (count (:changes repair)))
          (record-repair-outcome cfg :repaired))

        ;; Insert change (xlog) with deleted_at in a future data for
        ;; make them automatically eleggible for GC once they expires
        ;;
        ;; The revision carries only the delta of the save: the features of the
        ;; file are not repeated here (nobody reads them from a revision, and
        ;; they are duplicated on every save).
        (db/insert! conn :file-change
                    {:id file-change-id
                     :kind fchanges/revision-kind
                     :session-id session-id
                     :profile-id profile-id
                     :created-at change-created-at
                     :updated-at change-created-at
                     :deleted-at deleted-at
                     :file-id (:id file)
                     :revn (:revn file)
                     :version (:version file)
                     :changes (blob/encode changes)}
                    {::db/return-keys false})

        (let [file (dissoc file ::repair)]
          (if (:is-branch file)
            ;; A branch derives its data from its op log, so the log
            ;; records the repair changes ahead of the client's ones,
            ;; and the client's ones as the media fix-up rewrote them
            ;; (`bm/remap-changes`): that is the state its derive
            ;; reproduces.
            (persist-branch-file! cfg file
                                  (cond->> (cond-> changes
                                             media-index
                                             (bm/remap-changes media-index))
                                    repair
                                    (into (vec (:changes repair))))
                                  media-index)
            (persist-file! cfg file)))

        (when (contains? cf/flags :redis-cache)
          (invalidate-caches! cfg file))

        (when review-id
          (record-review-activity conn review-id profile-id file @activity
                                  (or timestamp (ct/now))))

        ;; Send asynchronous notifications
        (when repair
          (send-repair-notifications cfg params file repair))
        (send-notifications! cfg params file))

      (let [branch?  (:is-branch file)
            duration (inst-ms (tpoint))
            ;; A request whose first commit is rejected appends nothing
            ;; to a branch's op log
            outcome  (if saved? "saved" "rejected")]

        ;; A save routed to a branch's op log is the preview's most
        ;; frequent operation, so it reports its duration and outcome in
        ;; the log exactly like the other branch commands print theirs.
        ;; Without this line the backend log shows five operation kinds
        ;; where the audit table records six. An ordinary save prints
        ;; nothing at all.
        (when branch?
          (l/inf :hint "branch operation" :operation "save-branch"
                 :outcome outcome :duration duration))

        (with-meta (cond-> {:revn revn :lagged (get-lagged-changes conn params)}
                     (some? rejected)
                     (assoc :rejected rejected))
          {::audit/replace-props
           (cond-> {:id          (:id file)
                    :name        (:name file)
                    :features    (:features file)
                    :project-id  (:project-id file)
                    :team-id     (:team-id file)
                    ;; NOTE: `file` carries the post-update revn here (`revn`
                    ;; above is the pre-update one kept for the response).
                    :revn        (if saved? (:revn file) revn)
                    ;; How the save ended: every change written, the accepted
                    ;; prefix written and the rest rejected, or nothing
                    ;; written. A consumer must not read `update-file` as a
                    ;; state change without looking at this.
                    :outcome     (cond
                                   (not saved?)     "rejected"
                                   (some? rejected) "partial"
                                   :else            "saved")
                    ;; A rejected save does not call `persist-file!`, so the
                    ;; row keeps its previous instant: mirror the persisted
                    ;; value instead of claiming a modification.
                    :modified-at (if saved?
                                   (or timestamp (ct/now))
                                   (:modified-at file))}

             ;; The id of the change row inserted above: what the save
             ;; changed lives in that row, not in the event. A fully rejected
             ;; save writes no row, and an id that resolves to nothing cannot
             ;; be told apart from one the GC already purged.
             saved?
             (assoc :file-change-id file-change-id)

             ;; The ordinary save path is untouched: the props above are
             ;; the ones it has always carried.
             branch?
             (assoc :branch-operation "save-branch"
                    :branch-outcome outcome
                    :branch-duration-ms duration))})))))

(defn get-file
  "Get not-decoded file, only decodes the features set.

  The read takes the `file` row with FOR UPDATE: the save persists the
  map it read, so it must hold the row from the read to the write. The
  lock is exclusive, not shared, because the migration-on-read path may
  re-read the same row with FOR UPDATE, and a shared lock that upgrades
  deadlocks two concurrent readers."
  [cfg id]
  (bfc/get-file cfg id :decode? false :lock-for-update? true))

(defn persist-file!
  "Function responsible of persisting already encoded file. Should be
  used together with `get-file` and `update-file-data!`.

  It also updates the project modified-at attr."
  [{:keys [::db/conn ::timestamp] :as cfg} file]
  (let [;; The timestamp can be nil because this function is also
        ;; intended to be used outside of this module
        modified-at
        (or timestamp (ct/now))

        file
        (-> file
            (dissoc ::snapshot)
            (assoc :modified-at modified-at)
            (assoc :has-media-trimmed false))]

    (db/update! conn :project
                {:modified-at modified-at}
                {:id (:project-id file)}
                {::db/return-keys false})

    (bfc/update-file! cfg file)))

(defn- persist-branch-file!
  "Persist a branch file save. A branch stores no data payload: the
  change vector is appended to the branch's op log (`file_branch_change`)
  and the `file` row (revn, version, features, modified-at) plus the
  project modified-at are updated as usual, without any `file_data`
  write. The transient `file_change` xlog row (inserted by the caller)
  keeps the lagged-changes machinery working unchanged.

  The vector stores the media fix-up the save ran: `update-file*` passes
  the accepted changes rewritten with the remap that
  `process-changes-and-validate` returns (`bm/remap-changes`), so the
  derive reproduces the copied media rows and their references.

  The row records the data version the changes were applied at:
  `update-file-data!` migrates the document to the current version
  before it applies them, and the derive
  (`app.binfile.common/branch-file-data`) migrates its replay to that
  version before it applies the row.

  It also records the media id map the fix-up applied, as applied
  ({old-id -> new-id}, the branch's copy is the new one), filtered to
  the copies whose source row the branch's source file owns: a copy of
  media from another file is branch-own media with no source counterpart,
  and only the source's pairing is what a comparison rebuilds from the
  stamps (`files_branch.clj::branch-media-pairs`)."
  [{:keys [::db/conn ::timestamp] :as cfg} file changes media-index]
  (let [modified-at (or timestamp (ct/now))

        file
        (-> file
            (dissoc ::snapshot)
            (assoc :modified-at modified-at)
            (assoc :has-media-trimmed false))

        branch
        (db/get* conn :file-branch {:branch-file-id (:id file)})]

    (when (nil? branch)
      (ex/raise :type :not-found
                :code :branch-metadata-missing
                :hint "branch metadata not found for branch file"
                :file-id (:id file)))

    ;; Only an open branch takes saves. A branch kept after its merge has
    ;; its work in the source, and no command integrates ops appended after the
    ;; merge. An archived branch is read-only until it is restored or
    ;; turned into an ordinary file. Refuse instead of stranding the ops.
    (case (:status branch)
      "merged"
      (ex/raise :type :validation
                :code :branch-merged
                :hint "a merged branch is read-only"
                :file-id (:id file))

      "archived"
      (ex/raise :type :validation
                :code :branch-archived
                :hint "an archived branch is read-only"
                :file-id (:id file))

      nil)

    (db/update! conn :project
                {:modified-at modified-at}
                {:id (:project-id file)}
                {::db/return-keys false})

    (db/insert! conn :file-branch-change
                {:id (uuid/next)
                 :branch-id (:id branch)
                 :file-id (:id file)
                 :revn (:revn file)
                 :changes (blob/encode changes)
                 :changes-count (count changes)
                 :media-id-map (media-id-map-from-index
                                conn (:source-file-id branch) media-index)
                 :data-version (fmg/data-version)
                 :created-at modified-at
                 :updated-at modified-at}
                {::db/return-keys false})

    (bfc/update-file-row! cfg file)
    nil))


(defn invalidate-caches!
  "Drop the cached library summary of `file`. Every write path that
  persists a file calls it under the `:redis-cache` flag."
  [cfg {:keys [id] :as file}]
  (rds/run! cfg (fn [{:keys [::rds/conn]}]
                  (let [key (files/file-summary-cache-key id)]
                    (rds/del conn key)))))

(defn- attach-snapshot
  "Attach snapshot data to the file. Snapshots share fragment rows with
  the live file, so the snapshot is kept as-is (with pointers); it is
  NOT realized/materialized here. The file-gc liveness set unions main
  and snapshots, so shared fragments survive while any of them needs
  them."
  [file]
  (assoc file ::snapshot file))

(defn- update-file-data!
  "Perform a file data transformation in with all update context setup.

  This function expected not-decoded file and transformation function. Returns
  an encoded file.

  This function is not responsible of saving the file. Fragment rows are
  persisted later by `persist-file!` (via `bfc/update-file!` inside the
  same transaction); nothing is written to `file_data` here."

  [cfg {:keys [id] :as file} update-fn & args]
  ;; 2.20 only: decode legacy pointers with their owning file id on saves.
  (let [file (-> (fdata/decode-file-data cfg file)
                 (update :data assoc :id id))
        libs (delay (bfc/get-resolved-file-libraries cfg file))

        need-migration?
        (fmg/need-migration? file)

        take-snapshot?
        (take-snapshot? file)

        ;; Captured before anything mutates the data so pages that remain
        ;; value-equal can keep their original fragment ids. Nothing is
        ;; loaded here.
        original
        (fdata/original-pointers (:data file))

        ;; Attach the snapshot before migrating: a migration can rebuild a
        ;; page and give its PointerMap a new id with `modified?` set, and a
        ;; snapshot taken after that would keep the very pointer the save
        ;; then rewrites, ending up with post-save content.
        file
        (cond-> file
          take-snapshot?
          (->> (attach-snapshot)))

        ;; A migration may create modified pointers that reattach-unchanged
        ;; discards. Do not track those intermediate pointers; encode-file
        ;; tracks the pointers that remain in the final data.
        file
        (if need-migration?
          (fdata/with-untracked
            (fmg/migrate-file file libs))
          file)

        file
        (if need-migration?
          (fdata/reattach-unchanged original file)
          file)]

    (apply update-fn cfg file args)))

(defn- soft-validate-file-schema!
  [file changes]
  (try
    (val/validate-file-schema-affected! file changes)
    (catch Throwable cause
      (l/error :hint "file schema validation error" :cause cause))))

(defn- record-validation-timing
  [cfg step-key step-label elapsed-ms]
  (when-let [metrics (::mtx/metrics cfg)]
    (when (mtx/metrics? metrics)
      (mtx/run! metrics {:id :update-file-validation-timing
                         :labels [step-label]
                         :val (double elapsed-ms)})))
  (when-let [timings (::validation-timings cfg)]
    (swap! timings assoc step-key elapsed-ms)))

(defn- soft-validate-file!
  [file libs changes]
  (try
    (val/validate-file-affected! file libs changes)
    (catch Throwable cause
      (l/error :hint "file validation error"
               :cause cause))))

(defmacro ^:private with-validation-timing
  "Runs `body` and records its time as the validation step `step-key`
  (`step-label` in the metric), also when it throws."
  [cfg step-key step-label & body]
  `(let [t# (ct/tpoint)]
     (try
       ~@body
       (finally
         (record-validation-timing ~cfg ~step-key ~step-label (inst-ms (t#)))))))

(defn- validate-file
  "Validates the entities `changes` affect and the schema of the data they
  modify."
  [cfg file libs changes skip-validate]
  (fdata/with-untracked
    (when (contains? cf/flags :soft-file-validation)
      (with-validation-timing cfg :soft-validate-affected-ms "soft-validate-affected"
        (soft-validate-file! file libs changes)))

    (when (contains? cf/flags :soft-file-schema-validation)
      (with-validation-timing cfg :soft-validate-schema-ms "soft-validate-schema"
        (soft-validate-file-schema! file changes)))

    (when (and (contains? cf/flags :file-validation)
               (not skip-validate))
      (with-validation-timing cfg :validate-affected-ms "validate-affected"
        (val/validate-file-affected! file libs changes)))

    (when (and (contains? cf/flags :file-schema-validation)
               (not skip-validate))
      (with-validation-timing cfg :validate-schema-ms "validate-schema"
        (val/validate-file-schema-affected! file changes)))))

(def ^:private debug-fault-prefix
  "Start of the plugin data key that asks for a debug save fault."
  "save-fault:")

(defn- get-debug-fault
  "Name of the fault a debug marker in `changes` asks for, or nil. A marker
  is a `:set-plugin-data` of the file in the `:penpot-debug` namespace with
  no value, so applying it changes nothing."
  [changes]
  (some (fn [{:keys [type namespace key]}]
          (when (and (= :set-plugin-data type)
                     (= :penpot-debug namespace)
                     (str/starts-with? key debug-fault-prefix))
            (subs key (count debug-fault-prefix))))
        changes))

(defn- raise-debug-fault
  "Throws the error named `fault`, standing in for a real failure while the
  changes are applied."
  [fault]
  (let [message "debug save fault"]
    (case fault
      "validation"     (ex/raise :type :validation :code :debug-fault :hint message)
      "runtime"        (throw (RuntimeException. message))
      "ex-info"        (throw (ex-info message {}))
      "assertion"      (throw (AssertionError. message))
      "sql"            (throw (org.postgresql.util.PSQLException.
                               message org.postgresql.util.PSQLState/CONNECTION_FAILURE))
      "io"             (throw (java.net.SocketTimeoutException. message))
      "eof"            (throw (java.io.EOFException. message))
      "interrupted"    (throw (InterruptedException. message))
      "not-found"      (ex/raise :type :not-found :code :object-not-found :hint message)
      "stack-overflow" (throw (StackOverflowError. message))
      (ex/raise :type :validation :code :unknown-debug-fault :hint fault))))

(defn- apply-changes
  "Applies and validates `changes`. With the `debug-save-faults` flag, a
  debug marker in them makes this fail with the error it names."
  [cfg file libs changes skip-validate]
  (when (contains? cf/flags :debug-save-faults)
    (some-> (get-debug-fault changes) (raise-debug-fault)))
  (let [file (with-validation-timing cfg :process-changes-ms "process-changes"
               (update file :data (fn [data]
                                    (binding [cpc/*reject-invalid-moves* true]
                                      (-> data
                                          (cpc/process-changes changes)
                                          (d/without-nils))))))]
    (validate-file cfg file libs changes skip-validate)
    file))

(defn- decode-objects
  "Decodes the objects of the pages `changes` touch. Every file derived from
  `file` shares them, so each attempt does not decode them again."
  [file changes]
  (doseq [page-id (into #{} (keep :page-id) changes)]
    (let [objects (get-in file [:data :pages-index page-id :objects])]
      (doseq [id (keys objects)]
        (get objects id)))))

(defn- infrastructure-error?
  [cause]
  (some (fn [cause]
          (or (instance? java.sql.SQLException cause)
              (instance? java.io.IOException cause)
              (instance? InterruptedException cause)
              ;; A file fragment that cannot be loaded
              (= :not-found (:type (ex-data cause)))))
        (take-while some? (iterate ex-cause cause))))

(defn- change-failure?
  "True when `cause` comes from applying or validating changes. Only these
  reject a commit; any other error fails the whole request."
  [cause]
  (and (or (instance? Exception cause)
           (instance? AssertionError cause))
       (not (infrastructure-error? cause))))

(defn- preexisting-damage?
  "True when `file` already fails validation on the pages and components
  `changes` touch, before they are applied."
  [file libs changes skip-validate]
  (try
    (fdata/with-untracked
      (when (and (contains? cf/flags :file-validation)
                 (not skip-validate))
        (val/validate-file-affected! file libs changes))
      (when (and (contains? cf/flags :file-schema-validation)
                 (not skip-validate))
        (val/validate-file-schema-affected! file changes)))
    false
    (catch Throwable cause
      (if (change-failure? cause)
        true
        (throw cause)))))

(defn- rejection
  "Describes `commits` as rejected, the first one failing with `cause`.
  With `damaged`, the data that commit touches was invalid before it."
  [commits cause damaged]
  (let [data (ex-data cause)]
    (cond-> {:commit-ids       (mapv :commit-id commits)
             :failed-commit-id (:commit-id (first commits))
             ;; An ex-info without a type reports like any unexpected exception
             :error            (if (:type data)
                                 (cond-> {:type (:type data)
                                          :code (:code data)
                                          :hint (or (:hint data) (ex-message cause))}
                                   (:details data)
                                   (assoc :details (mapv #(dissoc % :shape) (:details data))))
                                 {:type :internal
                                  :code :unexpected-error
                                  :hint (or (ex-message cause) (.getName (class cause)))})}
      damaged
      (assoc :preexisting-damage true))))

(defn- apply-prefix
  "Applies and validates the first `n` commits of `attempt`, starting from
  its `:file` and its `:tracked` pointers. Returns the resulting `:file`,
  with the pointers to persist in `:tracked` and the media refs in `:refs`,
  or the cause of the failure."
  [{:keys [cfg file libs commits skip-validate state tracked]} n]
  (reset! pmap/*tracked* tracked)
  (reset! state {})
  (let [changes (into [] (comp (take n) (mapcat :changes)) commits)]
    (try
      (let [file (apply-changes cfg file libs changes skip-validate)]
        {:file    (assoc file ::changes changes)
         :tracked @pmap/*tracked*
         :refs    @state})
      (catch Throwable cause
        (when-not (change-failure? cause)
          (throw cause))
        cause))))

(defn- apply-commits
  "Keeps the longest prefix of the `:commits` of `attempt` that applies and
  validates, found by bisection, and rejects the rest. `cause` is the
  failure of all of them together. Takes about log2 of the commits
  attempts; a commit that repairs an earlier one can keep both. Leaves the
  pointers and media refs of the kept prefix in place and returns its file,
  with the accepted changes in `::changes` and the rejection in
  `::rejected`, which tells whether the data the first rejected commit
  touches was already invalid. The whole search is timed as the `retry`
  step of `cfg`."
  [cfg {:keys [file libs commits skip-validate state tracked] :as attempt} cause]
  (let [tpoint (ct/tpoint)]
    (with-validation-timing cfg :retry-ms "retry"
      (loop [lo       0
             hi       (count commits)
             cause    cause
             attempts 0
             accepted nil]
        (if (> (- hi lo) 1)
          (let [mid    (quot (+ lo hi) 2)
                result (apply-prefix attempt mid)]
            (if (instance? Throwable result)
              (recur lo mid result (inc attempts) accepted)
              (recur mid hi cause (inc attempts) result)))
          (let [rejected (subvec commits lo)
                base     (:file accepted file)
                damaged  (preexisting-damage? base libs (:changes (first rejected))
                                              skip-validate)]
            (reset! pmap/*tracked* (:tracked accepted tracked))
            (reset! state (:refs accepted {}))
            (l/error :hint "update-file commit rejected"
                     :file-id (str (:id file))
                     :commit-id (str (:commit-id (first rejected)))
                     :rejected (count rejected)
                     :commits (count commits)
                     :attempts attempts
                     :preexisting-damage damaged
                     :elapsed (ct/format-duration (tpoint))
                     :cause cause)
            (assoc (:file accepted (assoc file ::changes []))
                   ::rejected (rejection rejected cause damaged))))))))

(defn- fail-repair
  [cfg file errors cause]
  (l/wrn :hint "file auto-repair did not recover the file"
         :file-id (str (:id file))
         :error-codes (error-codes errors)
         :error-count (count errors))
  (record-repair-outcome cfg :unrepaired)
  (throw cause))

(defn- repair-preexisting-damage
  "Repair damage that was already in `original` on the pages/components
  the client's `changes` touch, then re-apply those changes. Starts from
  the `tracked` pointers and leaves the media refs of the changes in
  `cpc/*state*`. Throws `cause` when the client's changes are at fault
  or the repair cannot fix the file."
  [cfg original libs changes tracked cause]
  (let [libs (or libs {})]
    (try
      (let [pre-errors
            (fdata/with-untracked
              (val/validate-file-affected original libs changes))]

        (when (empty? pre-errors)
          (throw cause))

        (reset! pmap/*tracked* tracked)

        (let [result
              (with-validation-timing cfg :repair-ms "repair"
                (cfr/repair-file-until-valid
                 original libs
                 (fn [file applied]
                   (fdata/with-untracked
                     (val/validate-file-affected file libs (into applied changes))))
                 :initial-errors pre-errors))

              repair-changes (:changes result)]

          (when (seq (:errors result))
            (fail-repair cfg original (:errors result) cause))

          (reset! cpc/*state* {})

          (let [repaired (with-validation-timing cfg :reprocess-changes-ms "reprocess-changes"
                           (update (:file result) :data
                                   (fn [data]
                                     (binding [cpc/*reject-invalid-moves* true]
                                       (-> data
                                           (cpc/process-changes changes)
                                           (d/without-nils))))))
                scope    (into repair-changes changes)]

            (fdata/with-untracked
              (val/validate-file-affected! repaired libs scope)

              (when (contains? cf/flags :file-schema-validation)
                (with-validation-timing cfg :validate-schema-ms "validate-schema"
                  (val/validate-file-schema! repaired))))

            (-> repaired
                (assoc :revn (+ (:revn original) 2))
                (assoc ::changes changes)
                (assoc ::repair {:changes repair-changes
                                 :errors  pre-errors
                                 :revn    (inc (:revn original))
                                 :original (dissoc original ::snapshot)})))))
      (catch Throwable inner
        (if (identical? inner cause)
          (throw cause)
          (do
            (l/wrn :hint "file auto-repair failed"
                   :file-id (str (:id original))
                   :cause inner)
            (record-repair-outcome cfg :unrepaired)
            (throw cause)))))))

(defn- repair-or-reject
  "Handles the failure `cause` of applying all `changes` at once. Repairs
  damage `original` already had when `cause` is a referential integrity
  error. If that does not save every change and there are `commits`,
  keeps the longest prefix of them that validates."
  [cfg original file libs changes commits skip-validate tracked cause]
  (let [repaired
        (when (and (referential-integrity-error? cause)
                   (contains? cf/flags :file-validation)
                   (not skip-validate))
          (try
            (repair-preexisting-damage cfg original libs changes tracked cause)
            (catch Throwable inner
              (when-not (identical? inner cause)
                (throw inner)))))]
    (cond
      (some? repaired)
      repaired

      (and (some? commits)
           (change-failure? cause))
      (apply-commits cfg
                     {;; The retries record no step timings
                      :cfg           (dissoc cfg ::mtx/metrics ::validation-timings)
                      :file          file
                      :libs          libs
                      :commits       (vec commits)
                      :skip-validate skip-validate
                      :state         cpc/*state*
                      :tracked       tracked}
                     cause)

      :else
      (throw cause))))

(defn- process-changes-and-validate
  "Applies and validates all `changes` at once. If that fails, repairs
  damage the file already had or keeps the longest prefix of the
  `commits` that validates."
  [cfg file changes commits skip-validate]
  (let [original file

        should-resolve-libs?
        (and (or (contains? cf/flags :file-validation)
                 (contains? cf/flags :soft-file-validation))
             (not skip-validate))

        libs
        (when should-resolve-libs?
          (with-validation-timing cfg :resolve-libs-ms "resolve-libs"
            (bfc/get-resolved-file-libraries cfg file)))

        ;; The main purpose of this atom is provide a contextual state
        ;; for the changes subsystem where optionally some hints can
        ;; be provided for the changes processing. Right now we are
        ;; using it for notify about the existence of media refs when
        ;; a new shape is added.
        state
        (atom {})

        ;; True when validation reads every object of the touched pages
        schema-check?
        (or (contains? cf/flags :soft-file-schema-validation)
            (and (contains? cf/flags :file-schema-validation)
                 (not skip-validate)))

        file
        (-> (files/check-version! file)
            (update :revn inc))

        tracked
        @pmap/*tracked*

        file
        (binding [cpc/*state* state]
          ;; Decoded on `file`, the objects the schema check reads are
          ;; shared by every retry
          (when (and (next commits) schema-check?)
            (decode-objects file changes))
          (try
            (-> (apply-changes cfg file libs changes skip-validate)
                (assoc ::changes changes))
            (catch Throwable cause
              (repair-or-reject cfg original file libs changes commits
                                skip-validate tracked cause))))]

    ;; The media fix-up copies the foreign media rows into the file and
    ;; rewrites the references on the file data. A branch persists no
    ;; data: its state is the change vector, so `update-file*` records
    ;; the same rewrite in it, and stamps the remap in `::media-index`
    ;; on the op log row (`persist-branch-file!`), so the comparison
    ;; reads the pairing from the branch's own record.
    (if-let [media-refs (-> @state :media-refs not-empty)]
      (let [[file media-index] (bfc/update-media-references! cfg file media-refs)]
        (assoc file ::media-index media-index))
      file)))

(defn- take-snapshot?
  "Defines the rule when file `data` snapshot should be saved."
  [{:keys [revn modified-at] :as file}]
  (when (contains? cf/flags :auto-file-snapshot)
    (let [freq    (or (cf/get :auto-file-snapshot-every) 20)
          timeout (or (cf/get :auto-file-snapshot-timeout)
                      (ct/duration {:hours 1}))]

      (or (= 1 freq)
          (zero? (mod revn freq))
          (> (inst-ms (ct/diff modified-at (ct/now)))
             (inst-ms timeout))))))

(def ^:private sql:lagged-changes
  "select s.id, s.revn, s.file_id,
          s.session_id, s.changes
     from file_change as s
    where s.file_id = ?
      and s.revn > ?
    order by s.created_at asc")

(defn- get-lagged-changes
  [conn {:keys [id revn] :as params}]
  (->> (db/exec! conn [sql:lagged-changes id revn])
       (filter :changes)
       (mapv (fn [row]
               (update row :changes blob/decode)))))

(defn- broadcast-changes
  "The changes to send to peers. The frontend-only `:validate-shapes` change
  is stored with the revision but must not reach other sessions: they would
  run it against their own libraries and pending commits, and could drop the
  remote change."
  [changes]
  (vec (cpc/skip-validate-changes changes)))

(defn- send-repair-notifications
  [cfg {:keys [team session-id] :as params} file repair]
  (let [changes  (broadcast-changes (:changes repair))
        lchanges (filter library-change? changes)
        msgbus   (::mbus/msgbus cfg)]

    (mbus/pub! msgbus
               :topic (:id file)
               :message {:type :file-change
                         :profile-id (:profile-id params)
                         :file-id (:id file)
                         :session-id repair-session-id
                         :revn (:revn repair)
                         :vern (:vern file)
                         :changes changes
                         :repaired true})

    (when (and (:is-shared file) (seq lchanges))
      (mbus/pub! msgbus
                 :topic (:id team)
                 :message {:type :library-change
                           :profile-id (:profile-id params)
                           :file-id (:id file)
                           :session-id session-id
                           :revn (:revn repair)
                           :modified-at (ct/now)
                           :changes lchanges}))))

(defn- send-notifications!
  [cfg {:keys [team changes session-id] :as params} file]
  (let [changes  (broadcast-changes changes)
        lchanges (filter library-change? changes)
        msgbus   (::mbus/msgbus cfg)]

    (mbus/pub! msgbus
               :topic (:id file)
               :message {:type :file-change
                         :profile-id (:profile-id params)
                         :file-id (:id file)
                         :session-id (:session-id params)
                         :revn (:revn file)
                         :vern (:vern file)
                         :changes changes})

    (when (and (:is-shared file) (seq lchanges))
      (mbus/pub! msgbus
                 :topic (:id team)
                 :message {:type :library-change
                           :profile-id (:profile-id params)
                           :file-id (:id file)
                           :session-id session-id
                           :revn (:revn file)
                           :modified-at (ct/now)
                           :changes lchanges}))))
