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
   [app.common.files.changes :as cpc]
   [app.common.files.changes-json :as changes-json]
   [app.common.files.helpers :as cfh]
   [app.common.files.migrations :as fmg]
   [app.common.files.repair :as cfr]
   [app.common.files.revision-commits :as rc]
   [app.common.files.revision-replay :as replay]
   [app.common.files.validate :as val]
   [app.common.logging :as l]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.types.container :as ctn]
   [app.common.types.tokens-lib :as tokens]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.features.file-migrations :as fmigr]
   [app.features.file-revisions :as frev]
   [app.features.file-snapshots :as fsnap]
   [app.features.logical-deletion :as ldel]
   [app.http.content-negotiation :as cnegot]
   [app.http.errors :as errors]
   [app.loggers.audit :as audit]
   [app.loggers.webhooks :as webhooks]
   [app.metrics :as mtx]
   [app.redis :as rds]
   [app.rpc :as-alias rpc]
   [app.rpc.climit :as climit]
   [app.rpc.commands.files :as files]
   [app.rpc.commands.teams :as teams]
   [app.rpc.doc :as-alias doc]
   [app.rpc.helpers :as rph]
   [app.rpc.notifications :as notifications]
   [app.rpc.rlimit :as-alias rlimit]
   [app.storage.impl :as-alias stimpl]
   [app.util.pointer-map :as pmap]
   [app.util.services :as sv]
   [clojure.set :as set]
   [cuerdas.core :as str]))

(declare ^:private send-notifications)
(declare ^:private update-file)
(declare ^:private update-file*)
(declare ^:private process-changes-and-validate)
(declare ^:private take-snapshot?)
(declare ^:private invalidate-caches!)
(declare ^:private infrastructure-error?)
(declare ^:private sql:catch-up-head)
(declare ^:private valid-catch-up-boundary?)

;; PUBLIC API; intended to be used outside of this module
(declare update-file-data!)
(declare persist-file!)
(declare get-file)

(def ^:private catch-up-row-limit 128)
(def ^:private catch-up-redo-limit (* 4 1024 1024))
(def ^:private catch-up-decoded-limit (* 16 1024 1024))
(def ^:private catch-up-window (ct/duration "24h"))

;; --- SCHEMA

(def ^:private
  schema:update-file
  [:map {:title "update-file"}
   [:id ::sm/uuid]
   [:session-id ::sm/uuid]
   [:revn {:min 0} ::sm/int]
   [:vern {:min 0} ::sm/int]
   [:features {:optional true} ::cfeat/features]
   [:changes {:optional true} [:vector cpc/schema:legacy-editor-change]]
   [:changes-with-metadata {:optional true}
    [:vector [:map
              [:changes [:vector cpc/schema:legacy-editor-change]]
              [:commit-id {:optional true} ::sm/uuid]
              [:hint-origin {:optional true} :keyword]
              [:hint-events {:optional true} [:vector [:string {:max 250}]]]]]]
   [:skip-validate {:optional true} ::sm/boolean]])

(def ^:private
  schema:editor-tags
  [:and
   ;; Keep the wire type: the RPC collection transformer would otherwise
   ;; coerce a Transit set or list to a vector.
   {:decode/json (fn [tags] (when (vector? tags) tags))}
   [:vector {:max (count rc/editor-tags)} (into [:enum] rc/editor-tags)]
   ;; The explainer can run this predicate even if the vector schema fails.
   [:fn (fn [tags]
          (and (vector? tags)
               (<= (count tags) (count rc/editor-tags))
               (= (count tags) (count (set tags)))))]])

(def ^:private
  schema:update-file-v2
  [:map {:title "update-file-v2" :closed true}
   [:id ::sm/uuid]
   [:session-id ::sm/uuid]
   [:revn {:min 0} ::sm/int]
   [:vern {:min 0} ::sm/int]
   [:features {:optional true} ::cfeat/features]
   [:skip-validate {:optional true} ::sm/boolean]
   [:commits
    [:vector {:min 1}
     [:map {:closed true}
      [:commit-id ::sm/uuid]
      [:base-revn [::sm/int {:min 0}]]
      [:undo-group [:maybe ::sm/uuid]]
      [:tags schema:editor-tags]
      [:changes [:vector {:min 1} cpc/schema:editor-change]]]]]])

(def ^:private schema:rejection-detail
  [:or
   [:map {:closed true}
    [:code [::sm/one-of val/error-codes]]
    [:hint :string]
    [:file-id ::sm/uuid]
    [:page-id {:optional true} ::sm/uuid]
    [:shape-id {:optional true} ::sm/uuid]]
   [:map {:closed true}
    [:code [:= :invalid-move]]
    [:hint :string]
    [:page-id [:maybe ::sm/uuid]]
    [:component-id [:maybe ::sm/uuid]]
    [:parent-id ::sm/uuid]
    [:shape-ids [:vector ::sm/uuid]]
    [:reason [:enum :parent-not-found :shape-not-found]]]])

(def ^:private schema:rejected-commits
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
     [:details {:optional true} [:vector schema:rejection-detail]]]]])

(def ^:private schema:update-file-result
  [:map {:title "update-file-result"}
   [:reload {:optional true} :boolean]
   ;; The revision the file had before this update
   [:revn {:min 0} ::sm/int]
   ;; Only complete legacy projections after the incoming revision.
   [:lagged
    [:vector
     [:map
      [:changes [:vector cpc/schema:legacy-editor-change]]
      [:file-id ::sm/uuid]
      [:id ::sm/uuid]
      [:revn {:min 0} ::sm/int]
      [:session-id ::sm/uuid]]]]
   ;; Commits not saved: the first one that failed and every later one
   [:rejected {:optional true} schema:rejected-commits]])

(def ^:private schema:confirmed-row
  [:map {:closed true}
   [:revn [::sm/int {:min 0}]]
   [:id ::sm/uuid]])

(def ^:private schema:save-recovery
  [:or
   [:map {:closed true}
    [:mode [:enum :none :reload]]]
   [:map {:closed true}
    [:mode [:enum :wait :catch-up :reload]]
    [:since [::sm/int {:min 0}]]
    [:until [::sm/int {:min 0}]]
    [:required [:vector {:min 1 :max catch-up-row-limit} schema:confirmed-row]]]])

(def ^:private schema:update-file-v2-result
  [:map {:title "update-file-v2-result" :closed true}
   ;; The revision the file had before this update
   [:revn {:min 0} ::sm/int]
   [:vern {:min 0} ::sm/int]
   [:written
    [:vector {:max 1}
     [:map {:closed true}
      [:id ::sm/uuid]
      [:revn {:min 0} ::sm/int]
      [:kind [:enum :edit]]]]]
   [:recovery schema:save-recovery]
   ;; Present only when the request wrote a revision
   [:saved-revn {:optional true :min 0} ::sm/int]
   [:received-at {:optional true} ::ct/inst]
   [:edit-matches-request {:optional true} ::sm/boolean]
   [:media-relinked {:optional true} ::sm/boolean]
   [:effective-row {:optional true}
    (conj schema:confirmed-row
          [:vern [::sm/int {:min 0}]]
          [:changes [:vector {:min 1} cpc/schema:change]])]
   [:repair {:optional true}
    [:map {:closed true}
     [:id ::sm/uuid]
     [:revn {:min 0} ::sm/int]
     [:position [:enum :before-edit]]
     [:changes [:vector cpc/schema:change]]]]
   [:rejected {:optional true} schema:rejected-commits]])

(def ^:private schema:get-file-changes
  [:map {:title "get-file-changes" :closed true}
   [:file-id ::sm/uuid]
   [:since [::sm/int {:min 0}]]
   [:vern [::sm/int {:min 0}]]
   [:until {:optional true} [::sm/int {:min 0}]]
   [:confirm-revn {:optional true} [::sm/int {:min 0}]]
   [:confirm-id {:optional true} ::sm/uuid]])

(def ^:private schema:catch-up-row
  (let [row (into schema:confirmed-row
                  [[:changes [:vector {:min 1} cpc/schema:change]]
                   [:repaired {:optional true} :boolean]
                   [:library-change {:optional true} :boolean]])]
    [:or
     (conj row [:session-id ::sm/uuid])
     (conj row [:origin [:= :system]])]))

(def ^:private schema:get-file-changes-result
  [:or
   [:map {:closed true}
    [:head [::sm/int {:min 0}]]
    [:vern [::sm/int {:min 0}]]
    [:reload :boolean]]
   [:map {:closed true}
    [:head [::sm/int {:min 0}]]
    [:vern [::sm/int {:min 0}]]
    [:through [::sm/int {:min 0}]]
    [:rows [:vector schema:catch-up-row]]
    [:confirmed-row {:optional true} schema:confirmed-row]]])

;; --- JSON boundary

(defn- decode-v2-json-params
  [decode {:keys [commits] :as params}]
  (if (vector? commits)
    ;; Decode the envelope separately so Malli cannot transform the codec's
    ;; already decoded native values a second time.
    (let [envelope (update params :commits (partial mapv #(cond-> % (map? %) (dissoc :changes))))]
      (update (decode envelope) :commits
              (fn [decoded]
                (mapv (fn [commit original]
                        (if (and (map? commit) (contains? original :changes))
                          (assoc commit :changes
                                 (try
                                   (changes-json/decode-changes (:changes original))
                                   (catch clojure.lang.ExceptionInfo cause
                                     (when-not (= :params-validation (:code (ex-data cause)))
                                       (throw cause))
                                     nil)))
                          commit))
                      decoded commits))))
    (decode params)))

(defn- with-wire-changes
  "Prepare the whole JSON vector before committing to a replay response.
  The native value stays available for validation and Transit."
  [json? {:keys [changes] :as row}]
  (if (and row json?)
    (try
      (vary-meta row assoc ::wire-changes (changes-json/encode-changes changes))
      (catch InterruptedException cause (throw cause))
      (catch Exception _ nil))
    row))

(defn- get-wire-row
  [row]
  (assoc row :changes (::wire-changes (meta row))))

(defn- encode-update-response
  [{:keys [effective-row repair] :as result}]
  (cond-> result
    effective-row (update :effective-row get-wire-row)
    repair (update :repair get-wire-row)))

(defn- encode-catch-up-response
  [result]
  (cond-> result
    (contains? result :rows) (update :rows #(mapv get-wire-row %))))

;; --- HELPERS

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

(defn- record-metric
  "Bisection and callers outside the service can run without metrics."
  [cfg params]
  (when (mtx/metrics? (::mtx/metrics cfg))
    (mtx/run! (mtx/instance cfg) params)))

(defn- data-code
  "Use only server error codes or types, never exception messages."
  [{:keys [type code]}]
  (let [code (or code type)]
    (if (and (keyword? type) (keyword? code))
      (name code)
      "unexpected-error")))

(defn- refusal-code
  [cause]
  (if (infrastructure-error? cause)
    "infrastructure"
    (data-code (ex-data cause))))

(defn- step-stage
  "Timings are recorded even when a step raises. Use the last hard step."
  [timings]
  (cond
    (contains? timings :validate-schema-ms)   "schema"
    (contains? timings :validate-affected-ms) "referential"
    (contains? timings :process-changes-ms)   "changes"
    :else                                     "pre-changes"))

(defn- refusal-stage
  [timings]
  (or (::failed-stage timings) (step-stage timings)))

(defn- record-refusal
  [cfg timings code outcome]
  (record-metric cfg {:id :update-file-refused
                      :labels [(refusal-stage timings) code outcome]
                      :inc 1}))

(defn- record-rejection
  [cfg rejected total]
  (let [code       (data-code (:error rejected))
        rejected-n (count (:commit-ids rejected))
        outcome    (if (= rejected-n total) "refused" "partial")]
    (record-refusal cfg @(::validation-timings cfg) code outcome)
    (record-metric cfg {:id :update-file-rejected-commits
                        :labels [code]
                        :inc rejected-n})))

(defn- record-repair-outcome
  [cfg outcome]
  (record-metric cfg {:id :update-file-repair
                      :labels [(name outcome)]
                      :inc 1}))

(defn- error-codes
  [errors]
  (into [] (keep :code) errors))

(defn- legacy-params
  "Normalizes the params of `update-file`: the flat list and the groups of
  `:changes-with-metadata` are the forward changes of the save. The command
  keeps its old contract and carries no inverse."
  [{:keys [changes changes-with-metadata] :as params}]
  (let [groups (when (some? changes-with-metadata)
                 (mapv (fn [{:keys [commit-id] :as group}]
                         {:commit-id commit-id
                          :redo-changes (vec (:changes group))})
                       changes-with-metadata))
        redo-changes (if (some? groups)
                       (cpc/flatten-commit-redo groups)
                       (vec changes))]
    (assoc params
           :redo-changes redo-changes
           ;; Saved commit by commit only when every group names its commit
           :commits (when (and (seq groups) (every? :commit-id groups))
                      groups))))

(defn- commit-params
  "Normalizes `update-file-v2` commits and flattens their changes in edit order."
  [{:keys [commits] :as params} received-at]
  (let [groups (mapv (fn [{:keys [changes] :as commit}]
                       (-> commit
                           (assoc :received-at received-at :redo-changes changes)
                           (dissoc :changes)))
                     commits)]
    (assoc params
           :redo-changes (cpc/flatten-commit-redo groups)
           :commits groups)))

(defn- update-file
  "The body of the `update-file` and `update-file-v2` commands. `params`
  carries the changes already normalized: the forward list in
  `:redo-changes` and the per-commit groups, when present, in `:commits`."
  [{:keys [::mtx/metrics ::db/conn] :as cfg}
   {:keys [::rpc/profile-id id redo-changes] :as params}
   response-version]

  (files/check-edition-permissions! conn profile-id id)
  (db/xact-lock! conn id)

  (let [file     (get-file cfg id)
        team     (teams/get-team conn
                                 :profile-id profile-id
                                 :team-id (:team-id file))

        features (-> (cfeat/get-team-enabled-features cf/flags team)
                     (cfeat/check-client-features! (:features params))
                     (cfeat/check-file-features! (:features file)))

        params   (-> params
                     (assoc :profile-id profile-id)
                     (assoc :features (set/difference features cfeat/frontend-only-features))
                     (assoc :team team)
                     (assoc :file file))

        ;; Transit carries instants at millisecond precision. Use the
        ;; same instant for PostgreSQL and live Document projection.
        cfg      (assoc cfg ::timestamp (ct/truncate (ct/now) :millis)
                        ::validation-timings (atom {})
                        ::incoming-revn (:revn params)
                        ::stored-revn (:revn file))

        tpoint   (ct/tpoint)]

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

    (when (and (= :v2 response-version)
               (some #(> (:base-revn %) (:revn file)) (:commits params)))
      (ex/raise :type :validation
                :code :base-revn-conflict
                :hint "A commit base revision is ahead of the stored revision."))

    (when (< (::incoming-revn cfg) (::stored-revn cfg))
      (record-metric cfg {:id :update-file-lagged :inc 1}))

    (binding [l/*context* (some-> (meta params)
                                  (get :app.http/request)
                                  (errors/request->context))]
      (try
        ;; Persist newly inherited features as part of the admitted save.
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

        (mtx/run! metrics {:id :update-file-changes :inc (count redo-changes)})

        (-> (update-file* cfg params response-version)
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
            (record-refusal cfg timings (refusal-code cause) "refused")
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

(sv/defmethod ::update-file
  "Save legacy editor changes. Lagged omits incompatible revisions;
  reload after a committed write."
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
  [cfg params]
  (update-file cfg (legacy-params params) :v1))

(defn- json-response?
  [params]
  (when-let [request (-> params meta :app.http/request)]
    (= :json (cnegot/negotiate-format request))))

(sv/defmethod ::update-file-v2
  "Save editor commits. Server-only changes are never writable."
  {::rpc/id-type :file
   ::climit/id [[:update-file/by-profile ::rpc/profile-id]
                [:update-file/global]]

   ;; The command replaces `update-file`: the rate limits keep one bucket and
   ;; one counter per profile for both, so moving a client does not double
   ;; the quota.
   ::rlimit/method "update-file"

   ::webhooks/event? true
   ::webhooks/batch-timeout (ct/duration "2m")
   ::webhooks/batch-key (webhooks/key-fn ::rpc/profile-id :id)

   ::sm/params schema:update-file-v2
   ::rpc/schema-only-validation-error true
   ::sm/result schema:update-file-v2-result
   ::rpc/decode-json-params decode-v2-json-params
   ::rpc/encode-json-response encode-update-response
   ::doc/module :files
   ::doc/added "2.21"
   ::db/transaction true}
  [cfg params]
  (let [received-at (ct/truncate (ct/now) :millis)
        json?       (json-response? params)
        params      (commit-params params received-at)]
    ;; The audit log, the webhooks and the telemetry keep the name of the
    ;; command this one replaces.
    (-> (update-file cfg (assoc params ::json-response json?) :v2)
        (rph/with-meta {::audit/name "update-file"}))))

(defn- revision-commit
  [{:keys [commit-id base-revn undo-group tags redo-changes received-at] :or {tags []}}]
  (cond-> {:id commit-id
           :base-revn base-revn
           :undo-group undo-group
           :tags tags
           :redo-changes redo-changes}
    received-at (assoc :received-at received-at)))

(defn- generated-commit
  [base-revn tags redo-changes]
  (revision-commit {:commit-id (uuid/next) :base-revn base-revn
                    :tags tags :redo-changes redo-changes}))

(defn- revision-with-commits
  [row commits]
  (assoc row :commits commits :redo-changes (cpc/flatten-commit-redo commits)))

(defn- build-save-revision
  [file-change-id session-id revn commits repair media-relink-changes]
  (let [fix     (when repair (generated-commit revn [:derived/repair] (:changes repair)))
        commits (cond-> (mapv revision-commit commits)
                  fix (->> (into [fix]))
                  (some? media-relink-changes)
                  (conj (generated-commit revn [:derived/media-relink] media-relink-changes)))]
    (revision-with-commits {:id file-change-id :kind :edit
                            :session-id session-id :revn (inc revn)}
                           commits)))

(defn- build-legacy-save-revisions
  [file-change-id session-id revn redo-changes commits repair media-relink-changes]
  (let [fix     (when repair (generated-commit revn [:derived/repair] (:changes repair)))
        commits (if (some? commits)
                  (mapv revision-commit commits)
                  ;; A legacy request without complete IDs is all-or-nothing.
                  [(generated-commit nil [] (vec redo-changes))])
        commits (cond-> commits
                  media-relink-changes
                  (conj (generated-commit (if fix (inc revn) revn)
                                          [:derived/media-relink] media-relink-changes)))
        edit    (revision-with-commits {:id file-change-id :kind :edit
                                        :session-id session-id :revn (+ revn (if fix 2 1))}
                                       commits)]
    (if fix
      [(revision-with-commits {:id (uuid/next) :kind :repair
                               :session-id repair-session-id :revn (inc revn)}
                              [fix])
       edit]
      [edit])))

(def ^:private sql:revisions-for-save-recovery
  "Reads the IDs and retention metadata for revisions between the client's
   cursor (exclusive) and the locked file's pre-save revision (inclusive).
   The save response uses these IDs to check the client's base without
   returning redo or including the revision written by this save. Historical
   rows without a file version or payload can still prove identity. For a
   current write a missing payload cannot establish continuity.
   Requires migration 0160 to have classified the history by kind."
  "SELECT s.id, s.revn, s.created_at, s.session_id, s.profile_id, s.version, fd.metadata,
          ((s.deleted_at IS NULL OR s.deleted_at > now()) AND
           (fd.deleted_at IS NULL OR fd.deleted_at > now())) AS live
     FROM file_change AS s
     LEFT JOIN file_data AS fd ON (fd.file_id = s.file_id AND fd.id = s.id)
    WHERE s.file_id = ? AND s.revn > ? AND s.revn <= ?
      AND s.kind = ?
      AND (fd.type = 'revision' OR (fd.id IS NULL AND s.version IS NULL))
    ORDER BY s.revn
    LIMIT ?")

(defn- contiguous-revisions?
  [since until rows]
  (and (= (- until since) (count rows))
       (every? true? (map-indexed (fn [i row] (= (+ since i 1) (:revn row))) rows))))

(defn- recent-revision?
  [cutoff {:keys [created-at]}]
  (ct/is-after-or-equal? created-at cutoff))

(defn- get-revision-candidates
  [conn query]
  (mapv #(update % :metadata db/decode-json-pgobject) (db/exec! conn query)))

(defn- get-save-recovery
  [{:keys [::db/conn ::timestamp]} {:keys [id vern] since :revn} until can-confirm?]
  (cond
    (= since until)
    {:mode :none}

    (> (- until since) catch-up-row-limit)
    {:mode :reload}

    :else
    (let [rows (get-revision-candidates conn [sql:revisions-for-save-recovery id since until
                                              fchanges/revision-kind (inc catch-up-row-limit)])]
      ;; Age and expiry affect recovery but do not erase a complete identity proof.
      (if (and (contiguous-revisions? since until rows)
               (every? #(frev/readable-revision? vern %) rows))
        (let [cutoff (ct/minus timestamp catch-up-window)
              mode   (cond
                       (not-every? #(and (:live %) (recent-revision? cutoff %)) rows)
                       :reload

                       (not (and can-confirm? (contains? cf/flags :file-catch-up)))
                       :wait

                       ;; The save must prove the same epoch the GET requires.
                       (not (valid-catch-up-boundary?
                             (db/exec-one! conn [sql:catch-up-head id])
                             since))
                       :reload

                       ;; The GET must also prove the one edit just written.
                       (> (inc (count rows)) catch-up-row-limit)
                       :reload

                       :else
                       :catch-up)]
          {:mode mode
           :since since
           :until until
           :required (mapv #(select-keys % [:id :revn]) rows)})
        {:mode :reload}))))

(declare ^:private same-data?)

(defn- projection-file
  "Identical persistent pages cannot contribute to a diff. Exclude them
  on both sides before realizing pointers, not from the file we write."
  [cfg file other]
  (let [pages (get-in other [:data :pages-index])]
    (->> (update-in file [:data :pages-index]
                    #(d/removem (fn [[id page]] (identical? page (get pages id ::absent))) %))
         (fdata/realize cfg))))

(defn- matches-data?
  [before after changes]
  (fdata/with-untracked
    (binding [cpc/*state* (atom {})]
      (same-data? (:data after) (cpc/process-changes (:data before) changes)))))

(declare ^:private generates-edit-values?)

(defn- verify-projection
  "A flat public batch can have different derived effects than several
  repair passes. Record exact operations as the canonical redo
  when the public projection would lose part of the transition."
  [cfg row before after normalized?]
  (cond
    (::resolve-edit cfg)
    (fdata/with-untracked
      (frev/resolve-edit row (projection-file cfg before after) (projection-file cfg after before)))

    ;; The legacy response cannot carry a resolved effect. Keep it in
    ;; canonical history even when an immediate replay reads the same clock.
    (or (and (::legacy-save cfg)
             (or normalized?
                 (generates-edit-values? (:data before) (:data after) (:redo-changes row))))
        (not (matches-data? before after (:redo-changes row))))
    (frev/with-exact-redo row
      (fdata/with-untracked
        (replay/derive-changes (projection-file cfg before after)
                               (projection-file cfg after before))))

    :else
    row))

(defn- get-effective-row
  "A proof is optional. Budget and validate the canonical revision
  without turning an unavailable proof into a failed acknowledgement."
  [{:keys [id revn replay-vern] :as row} {:keys [bytes metadata]}]
  (when (and replay-vern (<= (alength ^bytes bytes) catch-up-redo-limit)
             (frev/replay-certified? replay-vern (assoc row :metadata metadata)))
    (when-let [{:keys [changes]} (frev/decode-public-projection metadata bytes catch-up-decoded-limit)]
      {:id id :revn revn :vern replay-vern :changes changes})))

(defn- get-inline-repair
  "An author using just the repair has only it and the submitted edits. Do not
  offer that path when it would miss another server-side effect."
  [row before file repair]
  (when (and repair
             (or (not (:source-commits row))
                 (and (::effective-row row)
                      (matches-data? before (:repaired-file repair) (:changes repair))
                      ;; The recipient of the repair never has the clocks
                      ;; used to apply the accepted commits.
                      (let [raw (into [] (mapcat :redo-changes) (::frev/request-commits row))]
                        (and (not (generates-edit-values? (:data before) (:data file) raw))
                             (matches-data? before file raw))))))
    repair))

(defn- get-update-file-v2-result
  [cfg {:keys [vern redo-changes ::json-response] :as params} revn revisions repair rejected media-relinked]
  (let [row       (peek revisions)
        written   (mapv #(select-keys % [:id :revn :kind]) revisions)
        effective (with-wire-changes json-response (::effective-row row))
        received  (when-not effective
                    (some :received-at (:source-commits row)))
        inline    (with-wire-changes json-response
                    (when repair
                      {:id (:id row) :revn (:revn row) :position :before-edit
                       :changes (vec (cpc/skip-validate-changes (:changes repair)))}))
        reload?   (and (:source-commits row) (not effective) (not inline))
        ;; A single edit with no inline repair, rejection or relink needs
        ;; a boolean acknowledgement independent of optional replay evidence.
        report?   (and row (nil? inline) (nil? rejected) (not media-relinked))
        matches?  (and report? (not reload?) (= redo-changes (:redo-changes row)))]
    (cond-> {:revn revn
             :vern vern
             :written written
             :recovery (if reload?
                         (if received
                           ;; Predecessor IDs can prove History, not replay of
                           ;; this save. A full read remains mandatory.
                           (assoc (get-save-recovery cfg params revn false) :mode :reload)
                           {:mode :reload})
                         (get-save-recovery cfg params revn
                                            (or effective
                                                (and matches?
                                                     (not (frev/includes-shape-validation? redo-changes))))))}
      row (assoc :saved-revn (:revn row))
      received (assoc :received-at received)
      effective (assoc :effective-row effective)
      (and row inline) (assoc :repair inline)
      report? (assoc :edit-matches-request matches?))))

(defn- write-save-revision
  [{:keys [::timestamp] :as cfg} {:keys [profile-id]} file row]
  (let [row       (cond-> (assoc row :profile-id profile-id :file-id (:id file)
                                 :version (:version file) :created-at timestamp)
                    (and (:replay-vern row) (:is-shared file)
                         (some fchanges/library-effect? (:redo-changes row)))
                    (assoc :library-change true))
        canonical (frev/insert-revision cfg row)]
    (cond-> row
      (:replay-vern row) (assoc ::effective-row (get-effective-row row canonical)))))

(defn- notify-save
  [cfg params file revisions written repair v2?]
  (let [edit (peek revisions)]
    (cond
      (::effective-row edit)
      (notifications/notify-revision cfg (assoc file :modified-at (::timestamp cfg)) edit
                                     (:document-attrs written))

      (some :source-commits revisions)
      (notifications/notify-file-invalidated cfg file (when (::resolve-edit cfg) (:session-id edit)))

      :else
      (doseq [{:keys [id kind session-id revn redo-changes catch-up-vern]} revisions]
        (let [attrs (if (and (= :repair kind) (::document-before file))
                      (frev/document-attrs (::document-before file)
                                           (assoc (:repaired-file repair) :revn revn) nil)
                      (:document-attrs written))
              event (cond-> {:session-id session-id :revn revn :changes redo-changes}
                      (or (= :repair kind) (and v2? repair)) (assoc :repaired true)
                      v2? (assoc :revision-ids [id])
                      attrs (assoc :document-attrs attrs)
                      (and attrs v2? catch-up-vern) (assoc :catch-up-verified true))]
          (send-notifications cfg params file event))))))

(defn- update-file*
  "Internal function, part of the update-file process, that encapsulates
  the changes application offload to a separated thread and emit all
  corresponding notifications.

  Follow the inner implementation to `update-file-data!` function.

  Only intended for internal use on this module."
  [{:keys [::timestamp] :as cfg}
   {:keys [profile-id file team features redo-changes commits session-id skip-validate] :as params}
   response-version]

  (fdata/with-tracked-pointers cfg

    (let [v2?           (= :v2 response-version)
          cfg           (cond-> cfg
                          (not v2?) (assoc ::legacy-save true)
                          v2?
                          (assoc ::resolve-edit true ::requested-redo redo-changes))
          file-features (-> features
                            (set/difference cfeat/frontend-only-features)
                            (set/union (:features file)))
          can-classify? (and (contains? cf/flags :file-catch-up)
                             (not (:is-shared file))
                             (= file-features (:features file)))

          ;; We need to preserve the original revn for the response
          revn
          (get file :revn)

          file
          (binding [cfeat/*current*  features
                    cfeat/*previous* (:features file)]
            (update-file-data! (assoc cfg ::file-features file-features
                                      ::classify-catch-up can-classify?)
                               file
                               process-changes-and-validate
                               redo-changes commits skip-validate))

          ;; Only the accepted changes are stored and broadcast
          redo-changes         (::redo-changes file)
          accepted-commits     (::accepted-commits file)
          rejected             (::rejected file)
          repair               (::repair file)
          before               (::projection-base file)
          normalized?          (::normalized file)
          media-relink-changes (::media-relink-changes file)
          media-relinked       (some? media-relink-changes)
          catch-up-vern        (::catch-up-vern file)
          file                 (dissoc file ::redo-changes ::accepted-commits ::rejected
                                       ::repair ::projection-base ::normalized
                                       ::media-relink-changes ::catch-up-vern)

          ;; A request whose first commit is rejected leaves the file as is
          saved?    (if v2? (seq accepted-commits) (or (nil? rejected) (seq redo-changes)))
          snapshot  (when saved? (::snapshot file))
          migration (when saved? (::migration file))
          base-revn (or (get-in migration [:file :revn]) revn)
          revn      (if v2? base-revn revn)

          ;; The id of the change row (xlog) goes to the audit event
          ;; too: a consumer that reads the event needs to know what the
          ;; save changed, and that row is the only place with it.
          file-change-id
          (uuid/next)

          revisions
          (when saved?
            (if v2?
              [(build-save-revision file-change-id session-id revn accepted-commits
                                    repair media-relink-changes)]
              (build-legacy-save-revisions file-change-id session-id base-revn redo-changes
                                           accepted-commits repair media-relink-changes)))

          file
          (cond-> file
            saved? (assoc :revn (:revn (peek revisions))))

          _ (when snapshot
              (fsnap/create! cfg snapshot
                             {:label (str "internal/snapshot/" (:revn snapshot))
                              :created-by "system"
                              :deleted-at (ct/plus timestamp (ldel/get-deletion-delay team))
                              :profile-id profile-id
                              :session-id session-id
                              :skip-existing true}))

          written
          (when saved?
            (persist-file! cfg (cond-> file
                                 (next revisions)
                                 (assoc ::document-before
                                        (frev/document-fields (assoc (:repaired-file repair)
                                                                     :revn (:revn (first revisions))))))))

          ;; The registration order belongs to the migration, not the
          ;; following edit. Read it once under the lock after the write.
          file
          (if migration
            (fmigr/resolve-applied-migrations cfg file)
            file)

          _ (when migration
              (bfc/record-transition cfg migration (assoc (:file migration) :migrations (:migrations file)) nil))

          revisions
          (cond
            (not (and saved? before)) revisions
            (next revisions)
            [(verify-projection cfg (first revisions) before (:repaired-file repair) false)
             (verify-projection cfg (peek revisions) (:repaired-file repair) file normalized?)]
            :else
            [(verify-projection cfg (first revisions) (assoc before :migrations (:migrations file)) file normalized?)])

          revisions
          (when saved?
            (let [first-row (cond-> (first revisions)
                              (and v2? repair) (assoc :repaired true)
                              (and catch-up-vern (not (:source-commits (first revisions))))
                              (assoc :catch-up-vern catch-up-vern))]
              (cond-> [(write-save-revision cfg params file first-row)]
                ;; Keep the legacy repair and edit in timestamp order.
                (next revisions)
                (conj (write-save-revision (assoc cfg ::timestamp (ct/plus timestamp (ct/duration {:millis 1})))
                                           params file (peek revisions))))))

          inline-repair
          ;; The author has the submitted edit and can apply the repair,
          ;; but has no redo for the server's media relink.
          (when (and v2? (not media-relinked))
            (get-inline-repair (peek revisions) before file repair))]

      (when saved?
        (when repair
          (l/wrn :hint "file auto-repaired"
                 :file-id (str (:id file))
                 :error-codes (error-codes (:errors repair))
                 :error-count (count (:errors repair))
                 :change-count (count (:changes repair)))
          (record-repair-outcome cfg :repaired))

        (when (contains? cf/flags :redis-cache)
          (invalidate-caches! cfg file))
        (notify-save cfg params file revisions written repair v2?))

      ;; A rejection result is counted only if this transaction commits,
      ;; even when the accepted prefix wrote no revision.
      (when (some? rejected)
        (db/after-commit #(record-rejection cfg rejected (count commits))))

      (with-meta (cond-> (if v2?
                           (get-update-file-v2-result cfg params revn revisions inline-repair
                                                      rejected media-relinked)
                           {:revn revn :lagged []})
                   (and saved? (not v2?))
                   (assoc :reload true)

                   (and v2? media-relinked)
                   (assoc :media-relinked true)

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
           (assoc :file-change-id file-change-id))}))))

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

    (let [written (bfc/update-file! cfg file)]
      (if-let [before (::document-before file)]
        (assoc written :document-attrs (frev/document-attrs before file written))
        written))))

(defn- invalidate-caches!
  [cfg {:keys [id] :as file}]
  (rds/run! cfg (fn [{:keys [::rds/conn]}]
                  (let [key (files/file-summary-cache-key id)]
                    (rds/del conn key)))))

(defn- update-file-data!
  "Perform a file data transformation in with all update context setup.

  This function expected not-decoded file and transformation function. Returns
  an encoded file.

  This function is not responsible of saving the file. Fragment rows are
  persisted later by `persist-file!` (via `bfc/update-file!` inside the
  same transaction); nothing is written to `file_data` here."

  [cfg {:keys [id] :as file} update-fn & args]
  ;; 2.20 only: decode legacy pointers with their owning file id on saves.
  (let [base (fdata/decode-file-data cfg file)
        file (-> base
                 (assoc :features (::file-features cfg))
                 (update :data assoc :id id))
        libs (delay (bfc/get-resolved-file-libraries cfg file))

        need-migration?
        (fmg/need-migration? file)

        take-snapshot?
        (take-snapshot? base)

        ;; Capture before migration so untouched, value-equal fragments can
        ;; keep their ids. Nothing is loaded here.
        original
        (fdata/original-pointers (:data file))

        ;; Attach the snapshot before migrating: a migration can rebuild a
        ;; page and give its PointerMap a new id with `modified?` set, and a
        ;; snapshot taken after that would keep the very pointer the save
        ;; then rewrites, ending up with post-save content.
        file
        (cond-> file
          take-snapshot?
          (assoc ::snapshot base))

        ;; Do not track intermediate migration pointers. The accepted
        ;; materialized result is wrapped and tracked by encode-file.
        file
        (if need-migration?
          (fdata/with-untracked
            (fmg/migrate-file file libs))
          file)

        step
        (when (or need-migration?
                  (not= id (get-in base [:data :id]))
                  (not= (:features base) (:features file)))
          (frev/migration-transition (fdata/realize cfg base)
                                     (fdata/realize cfg file)
                                     (if need-migration? (fmg/get-emitted-changes file) [])))

        file
        (if step
          (assoc (fdata/reattach-after-migration original (:emitted-content step) (:file step))
                 ::migration step)
          file)]

    (-> (apply update-fn (cond-> cfg step (assoc ::file-migrated true)) file args)
        (assoc ::document-before (frev/document-fields file)))))

(defn- get-schema-error-path
  "Get declared keys from the deepest Malli schema path, not instance keys."
  [cause]
  (let [{:keys [path type]}
        (reduce (fn [deepest error]
                  (if (>= (count (:path error)) (count (:path deepest)))
                    error
                    deepest))
                nil
                (get-in (ex-data cause) [::sm/explain :errors]))]
    (when (seq path)
      ;; Malli appends the document's key to the schema path for extra keys.
      (let [path (if (= type :malli.core/extra-key) (pop path) path)]
        (not-empty (filterv keyword? path))))))

(defn- soft-validate-file-schema!
  [cfg file changes]
  (try
    (val/validate-file-schema-affected! file changes)
    (catch Throwable cause
      (let [path (get-schema-error-path cause)]
        (record-metric cfg {:id :update-file-soft-failure
                            :labels ["schema" (or (some-> path peek name) "unknown")]
                            :inc 1})
        (l/error :hint "file schema validation error"
                 :file-id (str (:id file))
                 :incoming-revn (::incoming-revn cfg)
                 :stored-revn (::stored-revn cfg)
                 :code (refusal-code cause)
                 :path path
                 :cause cause)))))

(defn- record-validation-timing
  [cfg step-key step-label elapsed-ms]
  (record-metric cfg {:id :update-file-validation-timing
                      :labels [step-label]
                      :val (double elapsed-ms)})
  (when-let [timings (::validation-timings cfg)]
    (swap! timings assoc step-key elapsed-ms)))

(defn- soft-validate-file!
  [cfg file libs changes]
  (try
    (val/validate-file-affected! file libs changes)
    (catch Throwable cause
      (let [{:keys [code page-id shape-id]} (get-in (ex-data cause) [:details 0])
            reason (if (contains? val/error-codes code) (name code) "unknown")]
        (record-metric cfg {:id :update-file-soft-failure
                            :labels ["affected" reason]
                            :inc 1})
        (l/error :hint "file validation error"
                 :file-id (str (:id file))
                 :incoming-revn (::incoming-revn cfg)
                 :stored-revn (::stored-revn cfg)
                 :code reason
                 :page-id (when (uuid? page-id) (str page-id))
                 :shape-id (when (uuid? shape-id) (str shape-id))
                 :cause cause)))))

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
        (soft-validate-file! cfg file libs changes)))

    (when (contains? cf/flags :soft-file-schema-validation)
      (with-validation-timing cfg :soft-validate-schema-ms "soft-validate-schema"
        (soft-validate-file-schema! cfg file changes)))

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

(defn- apply-normalized-redo
  [{:keys [::resolve-edit ::timestamp]} file changes]
  ;; Only the editor attempt gets the time captured after locking the
  ;; file. The recorded effect carries the resulting dates, not a clock.
  (let [changed (binding [cpc/*reject-invalid-moves* true
                          ct/*asset-change-instant* (when resolve-edit timestamp)]
                  (cpc/process-changes (:data file) changes))
        data    (d/without-nils changed)]
    (cond-> (assoc file :data data)
      (not (identical? changed data)) (assoc ::normalized true))))

(defn- apply-redo-changes
  "Applies the edit. With the `debug-save-faults` flag, a debug marker
  in the changes makes this fail with the error it names."
  [cfg file changes]
  (when (contains? cf/flags :debug-save-faults)
    (some-> (get-debug-fault changes) (raise-debug-fault)))
  (with-validation-timing cfg :process-changes-ms "process-changes"
    (apply-normalized-redo cfg file changes)))

(defn- apply-changes
  [cfg file libs changes skip-validate]
  (let [file (apply-redo-changes cfg file changes)]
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
              ;; An application interrupt or file data that cannot be
              ;; loaded (even when another exception wraps the failure).
              (contains? #{:not-found :interrupt} (:type (ex-data cause)))
              (contains? #{:fragment-not-found :missing-storage-object ::stimpl/object-bytes-not-found}
                         (:code (ex-data cause)))))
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
                                   (seq (:details data))
                                   (merge (case (:code data)
                                            :referential-integrity
                                            {:details (mapv #(select-keys % [:code :hint :file-id :page-id :shape-id])
                                                            (:details data))}

                                            :invalid-move
                                            {:details (mapv #(-> (select-keys % [:code :hint :page-id :component-id
                                                                                 :parent-id :shape-ids :reason])
                                                                 (update :shape-ids (partial filterv uuid?)))
                                                            (:details data))}

                                            nil)))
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
  (let [prefix       (subvec commits 0 n)
        redo-changes (cpc/flatten-commit-redo prefix)]
    (try
      (let [file (apply-changes cfg file libs redo-changes skip-validate)]
        {:file    (assoc file ::redo-changes redo-changes ::accepted-commits prefix)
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
   with `::accepted-commits`, their `::redo-changes` and the rejection in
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
                damaged  (preexisting-damage? base libs (:redo-changes (first rejected))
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
            (assoc (:file accepted (assoc file ::redo-changes [] ::accepted-commits []))
                   ::rejected (rejection rejected cause damaged))))))))

(defn- run-repair
  [file libs changes errors]
  (cfr/repair-file-until-valid
   file libs
   (fn [file applied]
     (fdata/with-untracked
       (val/validate-file-affected file libs (into applied changes))))
   :initial-errors errors))

(defn- repair-before-edit
  "Repairs preexisting damage in the affected data, then reapplies and
   validates the submitted changes on the repaired base."
  [cfg original libs changes]
  (try
    (when-let [errors (fdata/with-untracked
                        (val/validate-file-affected original libs changes))]
      (let [result (with-validation-timing cfg :repair-ms "repair"
                     (run-repair original libs changes errors))
            fixes  (:changes result)]
        (if-let [remaining (seq (:errors result))]
          (do
            (l/wrn :hint "file auto-repair did not recover the file"
                   :file-id (str (:id original))
                   :error-codes (error-codes remaining)
                   :error-count (count remaining))
            (record-repair-outcome cfg :unrepaired)
            nil)
          (do
            ;; Collect media refs from the edit, not intermediate repair passes.
            (reset! cpc/*state* {})
            (let [file (with-validation-timing cfg :reprocess-changes-ms "reprocess-changes"
                         (apply-normalized-redo cfg (:file result) changes))]
              (fdata/with-untracked
                (val/validate-file-affected! file libs (into fixes changes))
                (when (contains? cf/flags :file-schema-validation)
                  (with-validation-timing cfg :validate-schema-ms "validate-schema"
                    (val/validate-file-schema! file))))
              {:file file :repaired-file (:file result) :changes fixes :errors errors})))))
    (catch Throwable cause
      (when-not (change-failure? cause)
        (throw cause))
      (l/wrn :hint "file auto-repair failed"
             :file-id (str (:id original))
             :cause cause)
      (record-repair-outcome cfg :unrepaired)
      nil)))

(defn- same-entries?
  [a b]
  (or (identical? a b)
      (and (= (count a) (count b))
           (every? (fn [[id a-entry]]
                     (when-let [entry (find b id)]
                       (let [b-entry (val entry)]
                         (or (identical? a-entry b-entry)
                             (= (fdata/realize-entry a-entry)
                                (fdata/realize-entry b-entry))))))
                   a))))

(defn- same-data?
  "Compare values rather than PointerMap identities. Every replay starts
  from the same base; its shared, untouched pages need not be loaded."
  [a b]
  (and (same-entries? (:pages-index a) (:pages-index b))
       (same-entries? (dissoc a :pages-index) (dissoc b :pages-index))))

(defn- ordinary-shape?
  [objects id]
  (loop [id id seen #{}]
    (when-let [shape (get objects id)]
      (and (= id (:id shape))
           (not (contains? seen id))
           (not-any? #(some? (get shape %))
                     [:component-id :component-file :component-root :main-instance :shape-ref])
           (or (= id uuid/zero)
               (let [parent-id (:parent-id shape)
                     children  (:shapes (get objects parent-id))]
                 (and (vector? children)
                      (some #{id} children)
                      (recur parent-id (conj seen id)))))))))

(defn- get-expected-rename
  "Apply only the reproducible effect, without the generic change processor."
  [data {:keys [type id page-id operations] :as change}]
  (when (and (= :mod-obj type)
             (= #{:type :id :page-id :operations} (set (keys change)))
             (uuid? page-id)
             (not= uuid/zero id)
             (= 1 (count operations)))
    (let [{op-type :type :keys [attr val] :as op} (first operations)]
      (when (and (= :set op-type)
                 (= :name attr)
                 (string? val)
                 (every? #{:type :attr :val :ignore-touched :ignore-geometry} (keys op))
                 (every? boolean? (vals (select-keys op [:ignore-touched :ignore-geometry]))))
        (let [objects-path [:pages-index page-id :objects]
              objects      (get-in data objects-path)
              shape        (get objects id)
              children     (:shapes shape)]
          (when (and (string? (:name shape))
                     (or (nil? children) (= [] children))
                     (ordinary-shape? objects id))
            (assoc-in data (into objects-path [id :name]) val)))))))

(defn- exactly-reproducible-redo?
  [before after changes]
  (when (seq changes)
    (fdata/with-untracked
      (let [expected (reduce (fn [data change]
                               (or (get-expected-rename data change)
                                   (reduced nil)))
                             before changes)]
        ;; Compare the whole persisted document, not just the shapes. A save
        ;; can, for example, remove top-level nils that the client would keep.
        (and expected (same-data? expected after))))))

(defn- repair-or-reject
  "Handles the failure `cause` of applying all `changes` at once. Repairs
  damage `original` already had when `cause` is a referential integrity
  error. If that does not save every change and there are `commits`,
  keeps the longest prefix of them that validates."
  [cfg original file libs changes commits skip-validate tracked cause]
  ;; The repair can time its own schema check. Keep the stage that failed
  ;; before it or the bisection runs.
  (when-let [timings (::validation-timings cfg)]
    (swap! timings #(assoc % ::failed-stage (step-stage %))))
  (let [repaired
        (when (and (change-failure? cause)
                   (referential-integrity-error? cause)
                   (contains? cf/flags :file-validation)
                   (not skip-validate))
          (reset! pmap/*tracked* tracked)
          (reset! cpc/*state* {})
          (repair-before-edit cfg original (or libs {}) changes))]
    (cond
      (some? repaired)
      (assoc (:file repaired)
             ::redo-changes changes
             ::accepted-commits commits
             ::repair (dissoc repaired :file))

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

(defn- get-media-relink-changes
  "Describe the file rewrite on just the page shapes visited by relinking."
  [before after media-refs]
  (letfn [(shape-change [[page-id id]]
            (let [path     [:data :pages-index page-id :objects id]
                  shape    (get-in before path)
                  relinked (get-in after path)]
              (when (not= shape relinked)
                (let [ops (reduce-kv (fn [ops attr value]
                                       (cond-> ops
                                         (not= value (get shape attr))
                                         (conj {:type :set :attr attr :val value :ignore-touched true})))
                                     [] relinked)]
                  ;; ignore-touched protects copy overrides but does not
                  ;; suppress the second pass that marks a main modified.
                  ;; A final no-op setter clears the flag for this change.
                  {:type :mod-obj :page-id page-id :id id
                   :operations (conj ops (peek ops))}))))]
    (into [] (comp (filter :page-id)
                   (map (juxt :page-id :shape-id))
                   (distinct)
                   (keep shape-change))
          media-refs)))

(defn- relink-media
  [cfg file media-refs]
  (let [relinked (bfc/update-media-references! cfg file media-refs)
        changes  (get-media-relink-changes file relinked media-refs)]
    (cond-> relinked
      (seq changes) (assoc ::media-relink-changes changes))))

(defn- may-touch-component?
  [data {:keys [component-id page-id id type]} check-touched?]
  ;; Only a single edit still has its own touched flag. A later edit
  ;; can clear it without cancelling the first edit's pending touch.
  (let [objects (when page-id (get-in data [:pages-index page-id :objects]))]
    (or component-id
        (and id objects
             (or (not check-touched?) (= :reorder-children type) (::ctn/touched (meta (get objects id))))
             (some #(:main-instance (get objects %))
                   (take (count objects) (cfh/get-parent-ids-seq-with-self objects id)))))))

(defn- generates-component-date?
  [before after changes]
  ;; Only a direct date write, a structural edit or a final touched
  ;; shape can renew the date. An annotation alone does not.
  (let [components     (:components before)
        updated        (:components after)
        check-touched? (and (identical? components updated) (= 1 (count changes)))]
    ;; A touched component was necessarily read, but assoc can reuse
    ;; the original map if the clock returned the very same Instant.
    (and updated
         (or (not (pmap/pointer-map? updated)) (pmap/loaded? updated))
         (some (fn [{:keys [type id skip-undelete?] :as change}]
                 (case type
                   (:add-component :restore-component) true
                   (:mod-obj :reorder-children) (may-touch-component? after change check-touched?)
                   :del-component (not skip-undelete?)
                   :mod-component
                   (let [old (get components id)]
                     (or (and (some? (:modified-at change))
                              (or (::cpc/received-at (meta change))
                                  (not= (:modified-at old) (:modified-at change))))
                         (contains? change :objects)
                         (some #(and (some? (get change %)) (not= (get change %) (get old %)))
                               [:name :path :main-instance-id :main-instance-page])))
                   false))
               changes))))

(defn- generates-token-values?
  [before after changes]
  (let [old (:tokens-lib before)
        lib (:tokens-lib after)]
    (when-not (identical? old lib)
      ;; A complete assignment supplies the final values. In contrast,
      ;; even a status change can create the library and its hidden theme.
      (let [definitions (filter #(token-change-types (:type %)) changes)
            {:keys [type id attrs from-path to-path]} (first definitions)]
        (cond
          (and lib (some #(identical? lib (:tokens-lib %)) definitions)) false
          (or (nil? old) (next definitions)) true
          ;; Replacing a set can also rename it in existing themes.
          (= :set-token-set type)
          (or (nil? (:modified-at attrs))
              (when-let [prev (tokens/get-set old id)]
                (not= (tokens/get-name prev) (:name attrs))))

          (= :set-token-theme type)
          (and attrs
               ;; Updating an existing theme renews its date even when
               ;; the request supplies both fields.
               (or (some? (tokens/get-theme old id))
                   (nil? (:external-id attrs))
                   (nil? (:modified-at attrs))))

          (= :move-token-set-group type) (not= from-path to-path)
          :else true)))))

(defn- generates-edit-values?
  [before after changes]
  (or (some (fn [{:keys [type color typography]}]
              (case type
                (:add-color :add-typography) true
                :mod-color (contains? (:colors before) (:id color))
                :mod-typography (contains? (:typographies before) (:id typography))
                false))
            changes)
      (generates-component-date? before after changes)
      (generates-token-values? before after changes)))

(defn- needs-effective-edit?
  [cfg original file]
  (or (::normalized file)
      (and (::resolve-edit cfg)
           (or (::rejected file) (not= (::requested-redo cfg) (::redo-changes file))))
      (and (or (::resolve-edit cfg) (::legacy-save cfg))
           (generates-edit-values? (:data original) (:data file) (::redo-changes file)))))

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
            (assoc (apply-changes cfg file libs changes skip-validate)
                   ::redo-changes changes ::accepted-commits commits)
            (catch Throwable cause
              (repair-or-reject cfg original file libs changes commits skip-validate tracked cause))))]

    (let [refs (not-empty (:media-refs @state))
          file (if refs (relink-media cfg file refs) file)]
      (cond-> file
        (or (::repair file) (::media-relink-changes file)
            (needs-effective-edit? cfg original file)
            (some nil? (vals (:data original))))
        (assoc ::projection-base original)

        (and (::classify-catch-up cfg)
             (not refs)
             (or (not (::file-migrated cfg)) (::resolve-edit cfg))
             (not (::repair file))
             (not (::rejected file))
             (exactly-reproducible-redo? (:data original) (:data file) (::redo-changes file)))
        (assoc ::catch-up-vern (:vern original))))))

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

(def ^:private sql:catch-up-head
  "SELECT f.id, f.revn, f.vern, f.version, f.features,
          fd.metadata -> 'catch-up-boundary' AS boundary
     FROM file AS f
     JOIN project AS p ON (p.id = f.project_id AND p.deleted_at IS NULL)
     JOIN team AS t ON (t.id = p.team_id AND t.deleted_at IS NULL)
     LEFT JOIN file_data AS fd ON (fd.file_id = f.id AND fd.id = f.id
                                  AND fd.type = 'main' AND fd.deleted_at IS NULL)
    WHERE f.id = ? AND f.deleted_at IS NULL")

(def ^:private sql:catch-up-candidates
  "WITH candidates AS MATERIALIZED (
     SELECT s.id, s.file_id, s.revn, s.session_id, s.profile_id, s.version, s.created_at,
            (s.deleted_at IS NULL OR s.deleted_at > now()) AS live
       FROM file_change AS s
      WHERE s.file_id = ? AND s.revn > ? AND s.revn <= ?
        AND s.kind = ?
      ORDER BY s.revn
      LIMIT ?
   ), payloads AS (
     SELECT c.id, c.revn, c.session_id, c.profile_id, c.version, c.created_at, c.live,
            fd.metadata, fd.backend, fd.storage_object_id,
            CASE fd.backend
              WHEN 'db' THEN CASE WHEN fd.storage_object_id IS NULL THEN octet_length(fd.data) END
              WHEN 'storage' THEN CASE WHEN fd.data IS NULL AND so.size >= 0 THEN so.size END
            END AS payload_size
       FROM candidates AS c
       LEFT JOIN file_data AS fd ON (fd.file_id = c.file_id AND fd.id = c.id
                                    AND fd.type = 'revision'
                                    AND (fd.deleted_at IS NULL OR fd.deleted_at > now()))
       LEFT JOIN storage_object AS so ON (so.id = fd.storage_object_id
                                          AND so.deleted_at IS NULL AND so.status = 'valid')
   )
   SELECT *, sum(payload_size) OVER () <= ? AS within_budget
     FROM payloads
    ORDER BY revn")

(defn- valid-catch-up-boundary?
  "Only an explicit boundary can prove the current epoch. Restoring a
  snapshot can assign zero again, so `file.vern = 0` proves nothing alone."
  [{:keys [boundary vern revn]} since]
  (let [{kind :kind boundary-vern :vern boundary-revn :revn}
        (some-> boundary db/decode-json-pgobject)]
    (and (= vern boundary-vern)
         (int? boundary-revn)
         (<= 0 boundary-revn since revn)
         (case kind
           "genesis" (zero? boundary-vern)
           "restore" (pos? boundary-revn)
           false))))

(defn- eligible-catch-up-row?
  [vern {:keys [live within-budget payload-size] :as row}]
  (and live within-budget payload-size (frev/replay-certified? vern row)))

(defn- get-catch-up-candidates
  [conn file-id since through vern confirm-revn confirm-id cutoff]
  (let [end        (or confirm-revn through)
        candidates (if (= since end)
                     []
                     (get-revision-candidates conn [sql:catch-up-candidates file-id since end
                                                    fchanges/revision-kind (inc catch-up-row-limit)
                                                    catch-up-redo-limit]))]
    ;; Check the full revision range before rejecting expired or unproved rows.
    (when (and (contiguous-revisions? since end candidates)
               (every? #(eligible-catch-up-row? vern %) candidates)
               (or (nil? confirm-id) (= confirm-id (:id (peek candidates))))
               ;; The confirmation counts toward every budget and still has
               ;; to be live, but it isn't one of the missing deltas.
               (every? #(recent-revision? cutoff %)
                       (if confirm-id (pop candidates) candidates)))
      candidates)))

(defn- get-catch-up-rows
  [cfg file-id candidates]
  (try
    (let [{inline "db" offloaded "storage"} (group-by :backend candidates)
          inline-limit (reduce - catch-up-redo-limit (map :payload-size offloaded))]
      (when-let [blobs (if (seq inline)
                         (fdata/get-inline-revision-bytes cfg file-id inline inline-limit)
                         {})]
        (loop [candidates (seq candidates)
               encoded    catch-up-redo-limit
               decoded    catch-up-decoded-limit
               result     []]
          (if-let [{:keys [id revn session-id metadata payload-size backend] :as candidate} (first candidates)]
            (when-let [bytes (case backend
                               "db" (get blobs id)
                               "storage" (fdata/get-offloaded-revision-bytes cfg candidate encoded)
                               nil)]
              ;; Decode even the adjacent confirmation before omitting its redo.
              (when (= payload-size (alength ^bytes bytes))
                (when-let [{:keys [changes uncompressed-size]} (frev/decode-public-projection metadata bytes decoded)]
                  (let [row (cond-> {:id id :revn revn :changes changes}
                              session-id (assoc :session-id session-id)
                              (:origin metadata) (assoc :origin :system)
                              :always (merge (select-keys metadata [:repaired :library-change])))]
                    (recur (next candidates)
                           (- encoded payload-size)
                           (- decoded uncompressed-size)
                           (conj result row))))))
            result))))
    (catch InterruptedException cause (throw cause))
    (catch Exception _ nil)))

(defn- get-file-changes*
  [{:keys [::db/conn] :as cfg}
   {:keys [::rpc/profile-id file-id since until vern confirm-revn confirm-id] :as params}]
  (files/check-read-permissions! cfg profile-id file-id)
  (let [{head :revn head-vern :vern :as file}
        (files/decode-row (db/get-with-sql conn [sql:catch-up-head file-id]))
        through (or until head)
        result  {:head head :vern head-vern}
        cutoff  (ct/minus (ct/now) catch-up-window)]
    (or (when (and (contains? cf/flags :file-catch-up)
                   (= vern head-vern)
                   (<= since through head)
                   (or (nil? confirm-revn)
                       (and (< through confirm-revn)
                            (= confirm-revn (inc through))
                            (<= confirm-revn head)))
                   (<= (- (or confirm-revn through) since) catch-up-row-limit)
                   (valid-catch-up-boundary? file since)
                   (let [file (fmigr/resolve-applied-migrations cfg file)]
                     (and (frev/compatible-context? file) (not (fmg/need-migration? file)))))
          (when-let [candidates (get-catch-up-candidates conn file-id since through vern
                                                         confirm-revn confirm-id cutoff)]
            (when-let [rows (get-catch-up-rows cfg file-id candidates)]
              (let [missing (if confirm-id (pop rows) rows)
                    wire    (if (json-response? params) (mapv #(with-wire-changes true %) missing) missing)]
                (when (every? some? wire)
                  (cond-> (assoc result :through through :rows wire)
                    confirm-id (assoc :confirmed-row {:revn confirm-revn :id confirm-id})))))))
        (assoc result :reload true))))

(sv/defmethod ::get-file-changes
  "Read a complete reproducible revision range, or require a full file read."
  {::doc/added "2.21"
   ::doc/module :files
   ::audit/skip true
   ::rpc/id-type :file
   ::sm/params schema:get-file-changes
   ::rpc/encode-json-response encode-catch-up-response
   ::sm/result schema:get-file-changes-result}
  [cfg {:keys [confirm-revn confirm-id] :as params}]
  (when (not= (some? confirm-revn) (some? confirm-id))
    (ex/raise :type :validation
              :code :params-validation
              :hint "confirm-revn and confirm-id must be supplied together"))
  (-> (db/transact! (::db/pool cfg)
                    (fn [conn] (get-file-changes* (assoc cfg ::db/conn conn) params))
                    {:read-only true :isolation :repeatable-read})
      (rph/with-header "cache-control" "no-store")))

(defn- send-notifications
  [cfg {:keys [session-id profile-id]} file
   {:keys [changes revn repaired revision-ids] :as event}]
  ;; The editor validates shapes against its own libraries. Keep the marker
  ;; in the revision but never ask peers to validate it against theirs.
  (let [changes  (vec (cpc/skip-validate-changes changes))
        lchanges (when (:is-shared file)
                   (not-empty (filterv library-change? changes)))
        common   {:profile-id profile-id :file-id (:id file) :revn revn}
        message  (cond-> (merge common event {:type :file-change :vern (:vern file) :changes changes})
                   lchanges (assoc :library-change true))
        library  (when lchanges
                   (cond-> (assoc common :type :library-change :session-id session-id
                                  :modified-at (::timestamp cfg) :changes lchanges)
                     revision-ids (assoc :vern (:vern file))
                     revision-ids (assoc :revision-ids revision-ids)
                     (and revision-ids repaired) (assoc :repaired true)))]
    (notifications/notify-change cfg file message library)))
