;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.purge-file-snapshots-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.time :as ct]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.features.file-snapshots :as fsnap]
   [app.features.logical-deletion :as ldel]
   [app.rpc :as-alias rpc]
   [app.storage :as sto]
   [app.tasks.purge-file-snapshots :as purge-file-snapshots]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [backend-tests.job-attempt-fixture :as attempt]
   [clojure.set :as set]
   [clojure.test :as t])
  (:import
   java.sql.SQLException))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset th/clean-storage)

(def ^:private test-now (ct/inst "2026-12-01T00:00:00Z"))
(def ^:private expired-at (ct/minus test-now "1h"))
(def ^:private future-at (ct/plus test-now "1h"))

(defn- create-file
  ([]
   (create-file (th/create-profile* 1 {:is-active true}) 1))
  ([profile n]
   (th/create-file* n {:profile-id (:id profile)
                       :project-id (:default-project-id profile)})))

(defn- insert-change
  ([file-id attrs]
   (:id (th/insert-history (merge {:kind fchanges/snapshot-kind :revn 1} attrs {:file-id file-id}))))
  ([file-id attrs payload]
   (:id (th/insert-history (merge {:kind fchanges/snapshot-kind :revn 1} attrs {:file-id file-id})
                           payload))))

(defn- insert-snapshot
  ([file-id deleted-at]
   (insert-snapshot file-id deleted-at {}))
  ([file-id deleted-at payload]
   (insert-change file-id {:label "Snapshot" :deleted-at deleted-at}
                  (merge {:type "snapshot" :deleted-at nil} payload))))

(defn- get-change
  [file-id id]
  (th/db-get :file-change {:file-id file-id :id id} {::db/remove-deleted false}))

(defn- get-data
  [file-id id]
  (th/db-get :file-data {:file-id file-id :id id} {::db/remove-deleted false}))

(defn- purge-snapshots
  ([]
   (purge-snapshots {}))
  ([params]
   (binding [ct/*clock* (ct/fixed-clock test-now)]
     (purge-file-snapshots/execute th/*system* params))))

(defn- create-snapshot
  [file-id params]
  (db/tx-run! th/*system*
              (fn [cfg]
                (fsnap/create cfg (bfc/get-file cfg file-id :lock-for-update? true) params))))

(defn- create-edited-file
  [profile]
  (let [file (create-file profile 1)]
    (with-redefs [cf/flags (disj cf/flags :auto-file-snapshot)]
      (th/update-file! :profile-id (:id profile)
                       :file-id (:id file)
                       :changes [(th/add-rect-change (-> file :data :pages first) (uuid/next))]))
    (:id file)))

(defn- collect-after-discovery
  [before-lock]
  (let [guard ldel/lock-files-for-cleanup]
    (with-redefs [ldel/lock-files-for-cleanup
                  (fn [cfg rows]
                    (before-lock)
                    (guard cfg rows))]
      (purge-snapshots))))

(t/deftest manually-deleted-snapshot-has-one-expiration-deadline
  (let [profile (th/create-profile* 1 {:is-active true})
        file-id (create-edited-file profile)
        id      (:id (create-snapshot file-id {:profile-id (:id profile)
                                               :created-by "user"}))]
    (db/tx-run! th/*system* fsnap/delete {:file-id file-id :id id :deleted-at expired-at})
    (t/is (= expired-at (:deleted-at (get-change file-id id))))
    (t/is (some? (get-data file-id id)))
    (t/is (nil? (:deleted-at (get-data file-id id))))
    (t/is (empty? (th/db-query :job {:name "delete-object"})))
    (t/is (= {:processed 1} (purge-snapshots)))
    (t/is (nil? (get-change file-id id)))
    (t/is (nil? (get-data file-id id)))))

(t/deftest automatic-snapshot-with-database-payload-expires-by-metadata
  (let [profile (th/create-profile* 1 {:is-active true})
        file-id (create-edited-file profile)
        id      (:id (create-snapshot file-id {:profile-id (:id profile)
                                               :created-by "system"
                                               :deleted-at expired-at}))]
    (t/is (= expired-at (:deleted-at (get-change file-id id))))
    (t/is (bytes? (:data (get-data file-id id))))
    (t/is (nil? (:deleted-at (get-data file-id id))))
    (t/is (= {:processed 1} (purge-snapshots)))
    (t/is (nil? (get-change file-id id)))
    (t/is (nil? (get-data file-id id)))))

(t/deftest expired-snapshot-releases-storage-without-deleting-the-object
  (let [file-id (:id (create-file))
        id      (uuid/next)
        storage (::sto/storage th/*system*)
        object  (sto/put-object! storage
                                 {::sto/content (sto/content (blob/encode {:snapshot true}))
                                  :content-type "application/octet-stream"
                                  :file-id file-id
                                  :id id
                                  :bucket "file-data"})
        ref-id  (:id object)]
    (insert-change file-id {:id id :label "Snapshot" :deleted-at expired-at}
                   {:type "snapshot" :backend "storage" :storage-object-id ref-id})
    (t/is (nil? (:touched-at (th/db-get :storage-object {:id ref-id}))))
    (t/is (= {:processed 1} (purge-snapshots)))
    (t/is (nil? (get-change file-id id)))
    (t/is (nil? (get-data file-id id)))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id ref-id}))))
    (t/is (= {:snapshot true} (blob/decode (sto/get-object-bytes storage object))))))

(th/deftest-before-payload-fk expired-snapshots-may-have-legacy-inline-bytes-or-no-payload
  (let [file-id (:id (create-file))
        legacy  (:id (th/db-insert! :file-change {:file-id file-id :kind fchanges/snapshot-kind :revn 2
                                                  :label "Legacy snapshot" :deleted-at expired-at
                                                  :data (blob/encode {:legacy true})}))
        absent  (:id (th/db-insert! :file-change {:file-id file-id :kind fchanges/snapshot-kind
                                                  :label "Absent payload" :revn 1 :deleted-at expired-at}))]
    (t/is (= {:processed 2} (purge-snapshots)))
    (t/is (nil? (get-change file-id legacy)))
    (t/is (nil? (get-change file-id absent)))))

(t/deftest expired-payload-does-not-expire-live-metadata
  (let [file-id (:id (create-file))
        id      (insert-snapshot file-id future-at {:deleted-at expired-at})]
    (t/is (= {:processed 0} (purge-snapshots)))
    (t/is (= future-at (:deleted-at (get-change file-id id))))
    (t/is (= expired-at (:deleted-at (get-data file-id id))))))

(t/deftest snapshot-payload-identity-includes-file-and-type
  (let [profile (th/create-profile* 1 {:is-active true})
        file-a  (:id (create-file profile 1))
        file-b  (:id (create-file profile 2))
        id      (insert-snapshot file-a expired-at)
        other   (insert-change file-a {:label "Other" :revn 2 :deleted-at expired-at}
                               {:type "fragment" :deleted-at nil})]
    (insert-change file-b {:id id :label "Retained snapshot" :kind fchanges/snapshot-kind})
    (t/is (= {:processed 2} (purge-snapshots {:chunk-size 1})))
    (t/is (nil? (get-change file-a id)))
    (t/is (nil? (get-change file-a other)))
    (t/is (nil? (get-data file-a id)))
    (t/is (some? (get-change file-b id)))
    (t/is (some? (get-data file-b id)))
    (t/is (= "fragment" (:type (get-data file-a other))))
    (t/is (nil? (:deleted-at (get-data file-a other))))))

(t/deftest a-marked-sole-owner-does-not-prevent-snapshot-expiration
  (let [profile  (th/create-profile* 1 {:is-active true})
        file-id  (:id (create-file profile 1))
        snapshot (insert-snapshot file-id expired-at)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/update! conn :profile {:deleted-at future-at} {:id (:id profile)})))
    (t/is (= {:processed 1} (purge-snapshots)))
    (t/is (nil? (get-change file-id snapshot)))
    (t/is (nil? (get-data file-id snapshot)))))

(t/deftest promotion-between-discovery-and-lock-keeps-the-snapshot
  (let [file-id (:id (create-file))
        id      (insert-snapshot file-id expired-at {:deleted-at expired-at})]
    (t/is (= {:processed 0}
             (collect-after-discovery
              #(db/tx-run! th/*system* fsnap/update {:file-id file-id :id id :label "Promoted"}))))
    (t/is (= "Promoted" (:label (get-change file-id id))))
    (t/is (nil? (:deleted-at (get-change file-id id))))
    (t/is (some? (get-data file-id id)))
    (t/is (nil? (:deleted-at (get-data file-id id))))))

(t/deftest a-new-deadline-between-discovery-and-lock-keeps-the-snapshot
  (let [file-id (:id (create-file))
        id      (insert-snapshot file-id expired-at)]
    (t/is (= {:processed 0}
             (collect-after-discovery
              #(th/db-update! :file-change {:deleted-at future-at} {:file-id file-id :id id}))))
    (t/is (= future-at (:deleted-at (get-change file-id id))))
    (t/is (some? (get-data file-id id)))))

(t/deftest a-branch-created-after-discovery-keeps-its-origin
  (let [file-id (:id (create-file))
        id      (insert-snapshot file-id expired-at)
        other   (insert-change file-id {:label "Unreferenced" :revn 2 :deleted-at expired-at})]
    (t/is (= {:processed 1}
             (collect-after-discovery
              #(th/db-insert! :file-branch {:file-id file-id :id (uuid/next)
                                            :name "Draft" :revn 0 :vern 0 :branch-point-id id}))))
    (t/is (some? (get-change file-id id)))
    (t/is (some? (get-data file-id id)))
    (t/is (nil? (get-change file-id other)))
    (t/is (nil? (get-data file-id other)))))

(t/deftest an-expired-base-snapshot-does-not-block-the-rest-of-the-chunk
  (let [file-id (:id (create-file))
        base    (th/db-get :file-change {:file-id file-id :kind fchanges/revision-kind :revn 0})
        pinned  (:base-source-change-id base)
        expired (insert-snapshot file-id expired-at)]
    (th/db-update! :file-change {:deleted-at expired-at} {:file-id file-id :id pinned})
    (t/is (= {:processed 1} (purge-snapshots)))
    (t/is (= expired-at (:deleted-at (get-change file-id pinned))))
    (t/is (some? (get-data file-id pinned)))
    (t/is (some? (get-change file-id (:id base))))
    (t/is (nil? (get-change file-id expired)))
    (t/is (nil? (get-data file-id expired)))))

(t/deftest a-base-revision-created-after-discovery-keeps-its-snapshot
  (let [file-id (:id (create-file))
        pinned  (insert-snapshot file-id expired-at)
        expired (insert-change file-id {:label "Unreferenced" :revn 2 :deleted-at expired-at})]
    (t/is (= {:processed 1}
             (collect-after-discovery
              #(insert-change file-id {:kind fchanges/revision-kind
                                       :base-source-change-id pinned
                                       :vern 1
                                       :revn 2}
                              {:type "revision"}))))
    (t/is (some? (get-change file-id pinned)))
    (t/is (some? (get-data file-id pinned)))
    (t/is (nil? (get-change file-id expired)))
    (t/is (nil? (get-data file-id expired)))))

(t/deftest a-marked-project-does-not-defer-snapshot-expiration
  (let [profile    (th/create-profile* 1)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile) :team-id (:default-team-id profile)}))
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        other-id   (:id (create-file profile 2))
        snapshot   (insert-snapshot file-id expired-at)
        other      (insert-snapshot other-id expired-at)]
    (th/db-update! :project {:deleted-at future-at} {:id project-id})
    (t/is (= {:processed 2} (purge-snapshots)))
    (t/is (nil? (get-change file-id snapshot)))
    (t/is (nil? (get-data file-id snapshot)))
    (t/is (nil? (get-change other-id other)))
    (t/is (nil? (get-data other-id other)))))

(t/deftest a-marked-file-does-not-defer-snapshot-expiration
  (let [file-id  (:id (create-file))
        snapshot (insert-snapshot file-id expired-at)
        later    (insert-change file-id {:revn 2 :label "Later" :deleted-at future-at})]
    (th/db-update! :file {:deleted-at future-at} {:id file-id})
    (t/is (= {:processed 1} (purge-snapshots)))
    (t/is (nil? (get-change file-id snapshot)))
    (t/is (nil? (get-data file-id snapshot)))
    (t/is (some? (get-change file-id later)))
    (t/is (some? (get-data file-id later)))))

(t/deftest a-marked-team-does-not-defer-snapshot-expiration
  (let [profile  (th/create-profile* 1)
        file-id  (:id (create-file profile 1))
        snapshot (insert-snapshot file-id expired-at)]
    (th/db-update! :team {:deleted-at future-at} {:id (:default-team-id profile)})
    (t/is (= {:processed 1} (purge-snapshots)))
    (t/is (nil? (get-change file-id snapshot)))
    (t/is (nil? (get-data file-id snapshot)))))

(t/deftest a-locked-owner-does-not-defer-any-snapshot-in-the-chunk
  (let [owner  (th/create-profile* 1)
        file-a (:id (create-file owner 1))
        file-b (:id (create-file (th/create-profile* 2) 2))
        file-c (:id (create-file (th/create-profile* 3) 3))
        a      (insert-snapshot file-a (ct/minus test-now "3h"))
        b      (insert-snapshot file-b (ct/minus test-now "2h"))
        c      (insert-snapshot file-c expired-at)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/exec-one! cfg ["SELECT id FROM profile WHERE id = ? FOR UPDATE" (:id owner)])
                  (t/is (= {:processed 3} (purge-snapshots {:chunk-size 2})))
                  (t/is (nil? (get-change file-a a)))
                  (t/is (nil? (get-data file-a a)))
                  (t/is (nil? (get-change file-b b)))
                  (t/is (nil? (get-data file-b b)))
                  (t/is (nil? (get-change file-c c)))
                  (t/is (nil? (get-data file-c c)))))))

(t/deftest a-file-lock-defers-snapshot-expiration
  (let [file-id  (:id (create-file))
        snapshot (insert-snapshot file-id expired-at)
        revision (insert-change file-id {:deleted-at expired-at :kind fchanges/revision-kind})]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  ;; Restore and file purge both hold an exclusive file-row lock.
                  (db/exec-one! conn ["SELECT id FROM file WHERE id = ? FOR UPDATE" file-id])
                  (t/is (= {:processed 0} (purge-snapshots)))
                  (t/is (some? (get-change file-id revision)))
                  (t/is (some? (get-change file-id snapshot)))
                  (t/is (some? (get-data file-id snapshot)))))
    (t/is (= {:processed 1} (purge-snapshots)))
    (t/is (some? (get-change file-id revision)))
    (t/is (nil? (get-change file-id snapshot)))
    (t/is (nil? (get-data file-id snapshot)))))

(t/deftest paired-revisions-survive-expired-metadata-and-payload
  (let [file-id (:id (create-file))
        id      (insert-change file-id {:kind fchanges/revision-kind :deleted-at expired-at}
                               {:type "revision"})]
    (t/is (= {:processed 0} (purge-snapshots)))
    (t/is (some? (get-change file-id id)))
    (t/is (some? (get-data file-id id)))))

(t/deftest snapshot-promotion-locks-metadata-before-payload
  (let [file-id (:id (create-file))
        id      (insert-snapshot file-id future-at {:deleted-at future-at})
        update  db/update!]
    (with-redefs [db/update!
                  (fn [cfg table & args]
                    (let [result (apply update cfg table args)]
                      (when (= :file-change table)
                        ;; This separate connection cannot obtain the payload
                        ;; lock if promotion has already updated it.
                        (t/is (= id (:id (th/db-exec-one!
                                          ["SELECT id FROM file_data
                                             WHERE file_id = ? AND id = ? FOR UPDATE NOWAIT"
                                           file-id id])))))
                      result))]
      (t/is (true? (db/tx-run! th/*system* fsnap/update {:file-id file-id :id id :label "Promoted"}))))
    (t/is (nil? (:deleted-at (get-data file-id id))))))

(t/deftest failed-storage-touch-rolls-back-snapshot-and-payload
  (let [file-id  (:id (create-file))
        ref-id   (:id (th/db-insert! :storage-object {:backend "fs"}))
        snapshot (insert-snapshot file-id expired-at {:backend "storage" :storage-object-id ref-id})
        touch    sto/touch-released]
    (with-redefs [sto/touch-released
                  (fn [cfg ids]
                    (touch cfg ids)
                    (throw (ex-info "Storage touch failed" {})))]
      (t/is (= {:processed 0} (purge-snapshots))))
    (t/is (some? (get-change file-id snapshot)))
    (t/is (some? (get-data file-id snapshot)))
    (t/is (nil? (:touched-at (th/db-get :storage-object {:id ref-id}))))
    (t/is (= {:processed 1} (purge-snapshots)))
    (t/is (nil? (get-change file-id snapshot)))
    (t/is (nil? (get-data file-id snapshot)))))

(defn- create-snapshot-batches
  []
  (let [file-id    (:id (create-file))
        old-touch  (ct/minus expired-at "2h")
        first-ref  (:id (th/db-insert! :storage-object {:backend "fs" :touched-at old-touch}))
        second-ref (:id (th/db-insert! :storage-object {:backend "fs"}))
        first-id   (insert-snapshot file-id (ct/minus expired-at "1h")
                                    {:backend "storage" :storage-object-id first-ref})
        second-id  (insert-change file-id {:revn 2 :deleted-at expired-at}
                                  {:type "snapshot" :backend "storage" :storage-object-id second-ref})]
    {:file-id file-id :old-touch old-touch
     :first-ref first-ref :second-ref second-ref
     :first-id first-id :second-id second-id}))

(defn- get-touched-at
  [id]
  (:touched-at (th/db-get :storage-object {:id id})))

(defn- run-purge-with-failed-touch
  [cause]
  (let [{:keys [file-id old-touch first-ref second-ref first-id second-id]}
        (create-snapshot-batches)
        touch   sto/touch-released
        touched (volatile! #{})
        outcome (try
                  (with-redefs [sto/touch-released
                                (fn [cfg ids]
                                  (touch cfg ids)
                                  (vswap! touched into ids)
                                  (when (contains? ids first-ref)
                                    (throw cause)))]
                    (purge-snapshots {:chunk-size 1}))
                  (catch InterruptedException cause
                    cause))]
    (t/is (some? (get-change file-id first-id)))
    (t/is (= first-ref (:storage-object-id (get-data file-id first-id))))
    (t/is (= old-touch (get-touched-at first-ref)))
    {:outcome outcome
     :later-attempted (contains? @touched second-ref)
     :later-change (get-change file-id second-id)
     :later-data (get-data file-id second-id)
     :later-touch (get-touched-at second-ref)}))

(t/deftest wrapped-jdbc-interruption-rolls-back-snapshot-batch-and-stops-the-scan
  (let [interrupted (InterruptedException.)
        result      (run-purge-with-failed-touch (SQLException. "JDBC interrupted" interrupted))]
    (t/is (identical? interrupted (:outcome result)))
    (t/is (false? (:later-attempted result)))
    (t/is (some? (:later-change result)))
    (t/is (some? (:storage-object-id (:later-data result))))
    (t/is (nil? (:later-touch result)))))

(t/deftest ordinary-sql-error-in-snapshot-batch-allows-the-next-batch
  (let [result (run-purge-with-failed-touch (SQLException. "History touch failed"))]
    (t/is (= {:processed 1} (:outcome result)))
    (t/is (nil? (:later-change result)))
    (t/is (nil? (:later-data result)))
    (t/is (some? (:later-touch result)))))

(t/deftest interrupted-snapshot-purge-rechecks-deadlines-on-the-next-run
  (let [{:keys [file-id old-touch first-ref second-ref first-id second-id]}
        (create-snapshot-batches)
        key    {:file-id file-id :id second-id}
        params {:chunk-size 1}
        job-id (attempt/claim-with-expired-lease :purge-file-snapshots params)]
    (binding [ct/*clock* (ct/fixed-clock test-now)]
      (attempt/interrupt-gc-after-first-batch job-id params))
    (t/is (nil? (get-change file-id first-id)))
    (t/is (nil? (get-data file-id first-id)))
    (t/is (ct/is-after? (get-touched-at first-ref) old-touch))
    (t/is (some? (get-change file-id second-id)))
    (th/db-update! :file-change {:deleted-at future-at} key)
    (t/is (= {:processed 0} (purge-snapshots)))
    (t/is (= second-ref (:storage-object-id (get-data file-id second-id))))
    (t/is (nil? (get-touched-at second-ref)))
    (th/db-update! :file-change {:deleted-at expired-at} key)
    (t/is (= {:processed 1} (purge-snapshots)))
    (t/is (nil? (get-change file-id second-id)))
    (t/is (nil? (get-data file-id second-id)))
    (t/is (some? (get-touched-at second-ref)))))

(t/deftest purge-file-snapshots-leaves-live-and-retained-snapshot-fragments-to-file-gc
  (let [profile   (th/create-profile* 1 {:is-active true})
        file-id   (:id (create-file profile 1))
        retained  (create-snapshot file-id {:profile-id (:id profile) :created-by "user"})
        page-id   (-> (bfc/get-file th/*system* file-id) :data :pages first)
        shape-id  (uuid/next)
        change    {:type :add-obj
                   :page-id page-id
                   :id shape-id
                   :parent-id uuid/zero
                   :frame-id uuid/zero
                   :components-v2 true
                   :obj (cts/setup-shape {:id shape-id :type :rect :name "Rectangle"
                                          :parent-id uuid/zero :frame-id uuid/zero})}
        result    (with-redefs [cf/flags (disj cf/flags :auto-file-snapshot)]
                    (th/command! {::th/type :update-file-v2
                                  ::rpc/profile-id (:id profile)
                                  :id file-id
                                  :revn 0
                                  :vern 0
                                  :session-id (uuid/next)
                                  :features cfeat/supported-features
                                  :commits [(th/editor-commit [change])]}))
        expired   (create-snapshot file-id {:profile-id (:id profile) :deleted-at expired-at})
        live-ids  (-> (bfc/get-file th/*system* file-id) :data fdata/get-used-pointer-ids)
        saved-ids (-> (fsnap/get-snapshot th/*system* file-id (:id retained)) :data fdata/get-used-pointer-ids)
        live?     (fn [id]
                    (let [row (get-data file-id id)]
                      (and (= "fragment" (:type row)) (nil? (:deleted-at row)))))]
    (t/is (nil? (:error result)))
    (t/is (seq (set/difference live-ids saved-ids)))
    (t/is (seq (set/difference saved-ids live-ids)))
    (t/is (pos? (:processed (purge-snapshots))))
    (t/is (nil? (get-change file-id (:id expired))))
    (t/is (every? live? (set/union live-ids saved-ids)))
    (t/is (true? (th/run-legacy-file-gc {:file-id file-id})))
    (t/is (every? live? (set/union live-ids saved-ids)))))
