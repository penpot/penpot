;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.file-history-gc-test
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
   [app.rpc :as-alias rpc]
   [app.storage :as sto]
   [app.tasks.file-history-gc :as gc]
   [app.tasks.legacy-purge :as legacy-purge]
   [app.tasks.purge-storage :as purge-storage]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [clojure.set :as set]
   [clojure.test :as t]))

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
   (:id (th/insert-history (merge {:kind fchanges/snapshot-kind} attrs {:file-id file-id}))))
  ([file-id attrs payload]
   (:id (th/insert-history (merge {:kind fchanges/snapshot-kind} attrs {:file-id file-id})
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

(defn- collect-history
  ([]
   (collect-history {}))
  ([params]
   (binding [ct/*clock* (ct/fixed-clock test-now)]
     (gc/execute-file-history-gc th/*system* params))))

(defn- create-snapshot
  [file-id params]
  (db/tx-run! th/*system*
              (fn [cfg]
                (fsnap/create! cfg (bfc/get-file cfg file-id :lock-for-update? true) params))))

(defn- collect-after-discovery
  [before-lock]
  (let [guard legacy-purge/get-unblocked-rows]
    (with-redefs [legacy-purge/get-unblocked-rows
                  (fn [cfg object id-fn rows]
                    (before-lock)
                    (guard cfg object id-fn rows))]
      (collect-history))))

(t/deftest manually-deleted-snapshot-has-one-expiration-deadline
  (let [profile (th/create-profile* 1 {:is-active true})
        file-id (:id (create-file profile 1))
        id      (:id (create-snapshot file-id {:profile-id (:id profile)
                                               :created-by "user"}))]
    (db/tx-run! th/*system* fsnap/delete! {:file-id file-id :id id :deleted-at expired-at})
    (t/is (= expired-at (:deleted-at (get-change file-id id))))
    (t/is (some? (get-data file-id id)))
    (t/is (nil? (:deleted-at (get-data file-id id))))
    (t/is (empty? (th/db-query :job {:name "delete-object"})))
    (t/is (= {:processed 1} (collect-history)))
    (t/is (nil? (get-change file-id id)))
    (t/is (nil? (get-data file-id id)))))

(t/deftest automatic-snapshot-with-database-payload-expires-by-metadata
  (let [profile (th/create-profile* 1 {:is-active true})
        file-id (:id (create-file profile 1))
        id      (:id (create-snapshot file-id {:profile-id (:id profile)
                                               :created-by "system"
                                               :deleted-at expired-at}))]
    (t/is (= expired-at (:deleted-at (get-change file-id id))))
    (t/is (bytes? (:data (get-data file-id id))))
    (t/is (nil? (:deleted-at (get-data file-id id))))
    (t/is (= {:processed 1} (collect-history)))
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
    (t/is (= {:processed 1} (collect-history)))
    (t/is (nil? (get-change file-id id)))
    (t/is (nil? (get-data file-id id)))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id ref-id}))))
    (t/is (= {:snapshot true} (blob/decode (sto/get-object-bytes storage object))))))

(th/deftest-before-payload-fk expired-history-may-have-legacy-inline-bytes-or-no-payload
  (let [file-id (:id (create-file))
        legacy  (:id (th/db-insert! :file-change {:file-id file-id :kind fchanges/snapshot-kind
                                                  :label "Legacy snapshot" :deleted-at expired-at
                                                  :data (blob/encode {:legacy true})}))
        absent  (:id (th/db-insert! :file-change {:file-id file-id :kind fchanges/snapshot-kind
                                                  :label "Absent payload" :revn 1 :deleted-at expired-at}))]
    (t/is (= {:processed 2} (collect-history)))
    (t/is (nil? (get-change file-id legacy)))
    (t/is (nil? (get-change file-id absent)))))

(t/deftest expired-payload-does-not-expire-live-metadata
  (let [file-id (:id (create-file))
        id      (insert-snapshot file-id future-at {:deleted-at expired-at})]
    (t/is (= {:processed 0} (collect-history)))
    (t/is (= future-at (:deleted-at (get-change file-id id))))
    (t/is (= expired-at (:deleted-at (get-data file-id id))))))

(t/deftest snapshot-payload-identity-includes-file-and-type
  (let [profile (th/create-profile* 1 {:is-active true})
        file-a  (:id (create-file profile 1))
        file-b  (:id (create-file profile 2))
        id      (insert-snapshot file-a expired-at)
        other   (insert-change file-a {:label "Other" :revn 1 :deleted-at expired-at}
                               {:type "fragment" :deleted-at nil})]
    (insert-change file-b {:id id :label "Retained snapshot" :kind fchanges/snapshot-kind})
    (t/is (= {:processed 2} (collect-history {:chunk-size 1})))
    (t/is (nil? (get-change file-a id)))
    (t/is (nil? (get-change file-a other)))
    (t/is (nil? (get-data file-a id)))
    (t/is (some? (get-change file-b id)))
    (t/is (some? (get-data file-b id)))
    (t/is (= "fragment" (:type (get-data file-a other))))
    (t/is (nil? (:deleted-at (get-data file-a other))))))

(t/deftest independent-revisions-expire-inside-a-protected-branch
  (let [profile  (th/create-profile* 1 {:is-active true})
        file-id  (:id (create-file profile 1))
        snapshot (insert-snapshot file-id expired-at {:deleted-at expired-at})
        legacy   (insert-change file-id {:deleted-at expired-at :revn 1})
        labeled  (insert-change file-id {:deleted-at expired-at :label "Labeled revision"
                                         :kind fchanges/revision-kind})
        revision (insert-change file-id {:deleted-at expired-at :kind fchanges/revision-kind :revn 1
                                         :changes (blob/encode [])})]
    ;; A deleted sole owner protects the branch even when its file,
    ;; project and team have not acquired deleted_at marks.
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/update! conn :profile {:deleted-at future-at} {:id (:id profile)})))
    (t/is (= {:processed 1} (collect-history)))
    (t/is (nil? (get-change file-id revision)))
    (t/is (some? (get-change file-id snapshot)))
    (t/is (some? (get-data file-id snapshot)))
    (t/is (some? (get-change file-id legacy)))
    (t/is (some? (get-change file-id labeled)))))

(t/deftest promotion-between-discovery-and-lock-keeps-the-snapshot
  (let [file-id (:id (create-file))
        id      (insert-snapshot file-id expired-at {:deleted-at expired-at})]
    (t/is (= {:processed 0}
             (collect-after-discovery
              #(db/tx-run! th/*system* fsnap/update! {:file-id file-id :id id :label "Promoted"}))))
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
        other   (insert-change file-id {:label "Unreferenced" :revn 1 :deleted-at expired-at})]
    (t/is (= {:processed 1}
             (collect-after-discovery
              #(th/db-insert! :file-branch {:file-id file-id :id (uuid/next)
                                            :name "Draft" :revn 0 :vern 0 :parent-change-id id}))))
    (t/is (some? (get-change file-id id)))
    (t/is (some? (get-data file-id id)))
    (t/is (nil? (get-change file-id other)))
    (t/is (nil? (get-data file-id other)))))

(t/deftest a-file-lock-defers-history-expiration
  (let [file-id  (:id (create-file))
        snapshot (insert-snapshot file-id expired-at)
        revision (insert-change file-id {:deleted-at expired-at :kind fchanges/revision-kind})]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  ;; Restore and file purge both hold an exclusive file-row lock.
                  (db/exec-one! conn ["SELECT id FROM file WHERE id = ? FOR UPDATE" file-id])
                  (t/is (= {:processed 0} (collect-history)))
                  (t/is (some? (get-change file-id revision)))
                  (t/is (some? (get-change file-id snapshot)))
                  (t/is (some? (get-data file-id snapshot)))))
    (t/is (= {:processed 2} (collect-history)))
    (t/is (nil? (get-change file-id revision)))
    (t/is (nil? (get-change file-id snapshot)))
    (t/is (nil? (get-data file-id snapshot)))))

(t/deftest paired-revisions-survive-expired-metadata-and-payload
  (let [file-id (:id (create-file))
        id      (insert-change file-id {:kind fchanges/revision-kind :deleted-at expired-at}
                               {:type "revision"})]
    (t/is (= {:processed 0} (collect-history)))
    (t/is (some? (get-change file-id id)))
    (t/is (some? (get-data file-id id)))))

(t/deftest inherited-revision-deadline-is-not-independent-under-a-deleted-file
  (let [file-id (:id (create-file))
        inherited (insert-change file-id {:kind fchanges/revision-kind :deleted-at expired-at})
        paired    (insert-change file-id {:kind fchanges/revision-kind :revn 1 :deleted-at expired-at}
                                 {:type "revision"})
        distinct  (insert-change file-id {:kind fchanges/revision-kind :revn 2
                                          :deleted-at (ct/minus expired-at "1h")})]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/update! conn :file {:deleted-at expired-at} {:id file-id})))
    (t/is (= {:processed 1} (collect-history)))
    (t/is (some? (get-change file-id inherited)))
    (t/is (some? (get-change file-id paired)))
    (t/is (some? (get-data file-id paired)))
    (t/is (nil? (get-change file-id distinct)))))

(t/deftest retained-revision-payload-after-discovery-protects-metadata
  (let [file-id (:id (create-file))
        id      (insert-change file-id {:kind fchanges/revision-kind :deleted-at expired-at})
        guard   @#'gc/get-locked-revision-rows]
    (with-redefs-fn {#'gc/get-locked-revision-rows
                     (fn [conn rows]
                       (th/db-update! :file-data {:type "revision"} {:file-id file-id :id id})
                       (guard conn rows))}
      #(t/is (= {:processed 0} (collect-history))))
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
      (t/is (true? (db/tx-run! th/*system* fsnap/update! {:file-id file-id :id id :label "Promoted"}))))
    (t/is (nil? (:deleted-at (get-data file-id id))))))

(t/deftest failed-storage-touch-rolls-back-both-rows-but-not-independent-revisions
  (let [file-id  (:id (create-file))
        ref-id   (:id (th/db-insert! :storage-object {:backend "fs"}))
        snapshot (insert-snapshot file-id expired-at {:backend "storage" :storage-object-id ref-id})
        revision (insert-change file-id {:deleted-at expired-at :kind fchanges/revision-kind})
        touch    purge-storage/touch-released]
    (with-redefs [purge-storage/touch-released
                  (fn [cfg ids]
                    (touch cfg ids)
                    (throw (ex-info "Storage touch failed" {})))]
      (t/is (= {:processed 1} (collect-history))))
    (t/is (nil? (get-change file-id revision)))
    (t/is (some? (get-change file-id snapshot)))
    (t/is (some? (get-data file-id snapshot)))
    (t/is (nil? (:touched-at (th/db-get :storage-object {:id ref-id}))))
    (t/is (= {:processed 1} (collect-history)))
    (t/is (nil? (get-change file-id snapshot)))
    (t/is (nil? (get-data file-id snapshot)))))

(t/deftest history-gc-leaves-live-and-retained-snapshot-fragments-to-file-gc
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
                    (th/command! {::th/type :update-file
                                  ::rpc/profile-id (:id profile)
                                  :id file-id
                                  :revn 0
                                  :vern 0
                                  :session-id (uuid/next)
                                  :features cfeat/supported-features
                                  :changes [change]}))
        expired   (create-snapshot file-id {:profile-id (:id profile) :deleted-at expired-at})
        live-ids  (-> (bfc/get-file th/*system* file-id) :data fdata/get-used-pointer-ids)
        saved-ids (-> (fsnap/get-snapshot th/*system* file-id (:id retained)) :data fdata/get-used-pointer-ids)
        live?     (fn [id]
                    (let [row (get-data file-id id)]
                      (and (= "fragment" (:type row)) (nil? (:deleted-at row)))))]
    (t/is (nil? (:error result)))
    (t/is (seq (set/difference live-ids saved-ids)))
    (t/is (seq (set/difference saved-ids live-ids)))
    (t/is (pos? (:processed (collect-history))))
    (t/is (nil? (get-change file-id (:id expired))))
    (t/is (every? live? (set/union live-ids saved-ids)))
    (t/is (true? (th/run-legacy-file-gc {:file-id file-id})))
    (t/is (every? live? (set/union live-ids saved-ids)))))
