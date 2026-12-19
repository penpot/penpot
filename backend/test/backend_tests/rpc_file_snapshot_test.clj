;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-file-snapshot-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.data :as d]
   [app.common.features :as cfeat]
   [app.common.files.defaults :as cfd]
   [app.common.files.migrations :as fmg]
   [app.common.time :as ct]
   [app.common.types.objects-map :as omap]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-snapshots :as fsnap]
   [app.loggers.audit :as-alias audit]
   [app.msgbus :as mbus]
   [app.rpc :as-alias rpc]
   [app.srepl.main :as srepl]
   [app.storage :as sto]
   [app.storage.fs :as-alias sto.fs]
   [app.system :as sys]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [clojure.set :as set]
   [clojure.test :as t]
   [datoteka.fs :as fs]
   [integrant.core :as ig])
  (:import
   java.net.SocketTimeoutException
   java.nio.file.Files))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- update-file!
  [& {:keys [profile-id file-id changes revn] :or {revn 0}}]
  (let [params {::th/type :update-file
                ::rpc/profile-id profile-id
                :id file-id
                :session-id (uuid/random)
                :revn revn
                :vern 0
                :features cfeat/supported-features
                :changes changes}
        out    (th/command! params)]
    ;; (th/print-result! out)
    (t/is (nil? (:error out)))
    (:result out)))

(defn- setup-file
  []
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    [(:id profile) (:id file) (:default-team-id profile)]))

(defn- save-version
  [profile-id file-id label]
  (th/command! {::th/type :create-file-snapshot
                ::rpc/profile-id profile-id
                :file-id file-id
                :label label}))

(defn- create-snapshot
  [file-id opts]
  (db/tx-run! th/*system*
              (fn [cfg]
                (fsnap/create! cfg (bfc/get-file cfg file-id :lock-for-update? true) opts))))

(defn- get-snapshot-state
  "Include physically present rows and compare the complete stored metadata and payload by value."
  [file-id]
  {:metadata (th/db-exec! ["SELECT c.id, to_jsonb(c)::text AS state FROM file_change c
                           WHERE file_id = ? AND (kind IS DISTINCT FROM 2) ORDER BY id" file-id])
   :payload  (th/db-exec! ["SELECT d.id, to_jsonb(d)::text AS state FROM file_data d
                           WHERE file_id = ? AND type = 'snapshot' ORDER BY id" file-id])})

(defn- assert-slot-conflict
  [file-id attempt]
  (let [before (get-snapshot-state file-id)
        error  (try
                 (:error (attempt))
                 (catch clojure.lang.ExceptionInfo cause
                   cause))]
    (t/is (= {:type :validation :code :snapshot-version-conflict}
             (select-keys (ex-data error) [:type :code])))
    (t/is (= before (get-snapshot-state file-id)))))

(defn- with-private-file-storage
  [f]
  (let [dir             (fs/create-tempdir :dir (th/get-test-tmp-dir) :prefix "snapshot-storage-")
        backend         (ig/init-key ::sto.fs/backend {::sto.fs/directory (str dir)})
        resolve-storage sto/resolve]
    (try
      (with-redefs [sto/resolve
                    (fn [cfg & opts]
                      (-> (apply resolve-storage cfg opts)
                          (assoc ::sto/backend :fs)
                          (assoc-in [::sto/backends :fs] backend)))]
        (f))
      (finally
        (when (fs/exists? dir)
          (fs/delete dir))))))

(defn- store-file-data-in-fs
  [file-id id]
  (let [row (th/db-get :file-data {:file-id file-id :id id})]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (bfc/get-file cfg file-id :lock-for-update? true :load-data? false)
                  (fdata/upsert! cfg (-> (select-keys row [:id :file-id :type :data :created-at :modified-at])
                                         (assoc :backend "storage" :storage-object-id nil)))))))

(defn- await-result
  [result]
  (let [value (deref result 15000 ::timeout)]
    (when (= ::timeout value)
      (throw (ex-info "Timed out waiting for concurrent snapshot operation" {})))
    value))

(defn- get-backend-pid
  [cfg]
  (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"])))

(defn- await-blocked-by
  [waiting holder]
  (let [deadline (+ (System/nanoTime) 10000000000)]
    (loop []
      (let [row (db/exec-one! th/*system*
                              ["SELECT ? = ANY(pg_blocking_pids(?)) AS blocked"
                               holder waiting])]
        (cond
          (:blocked row) true
          (< (System/nanoTime) deadline) (recur)
          :else (throw (ex-info "Second snapshot did not wait for the first transaction"
                                {:waiting waiting :holder holder})))))))

(t/deftest repeated-save-version-preserves-owner-label-and-quota
  (let [[owner file-id team-id] (setup-file)
        editor                  (:id (th/create-profile* 2))]
    (th/create-team-role* {:team-id team-id :profile-id editor :role :editor})
    (with-redefs [cf/get (th/config-get-mock {:quotes-snapshots-per-file 1})]
      (let [first-out  (save-version owner file-id "original")
            before     (get-snapshot-state file-id)
            second-out (save-version editor file-id "different name")
            id         (get-in first-out [:result :id])
            row        (th/db-get :file-change {:id id :file-id file-id})]
        (t/is (th/success? first-out))
        (t/is (th/success? second-out))
        (t/is (= id (get-in second-out [:result :id])))
        (t/is (= "original" (:label row)))
        (t/is (= owner (:profile-id row)))
        (t/is (= [id] (mapv :id (:metadata before))))
        (t/is (= [id] (mapv :id (:payload before))))
        (t/is (= before (get-snapshot-state file-id)))))))

(t/deftest concurrent-save-version-reuses-one-metadata-and-payload-row
  (let [[owner file-id team-id] (setup-file)
        editor          (:id (th/create-profile* 2))
        inserted        (promise)
        release         (promise)
        second-pid      (promise)
        create          fsnap/create!
        get-file        bfc/get-file]
    (th/create-team-role* {:team-id team-id :profile-id editor :role :editor})
    ;; Distinct editors bypass the per-profile limiter, so the second RPC
    ;; actually contends on the PostgreSQL row, not on an in-process permit.
    (with-redefs [fsnap/create!
                  (fn [cfg file & args]
                    (let [result (apply create cfg file args)]
                      (when-not (realized? inserted)
                        (deliver inserted (get-backend-pid cfg))
                        (await-result release))
                      result))
                  bfc/get-file
                  (fn [cfg id & args]
                    (when (and (= id file-id) (realized? inserted))
                      (deliver second-pid (get-backend-pid cfg)))
                    (apply get-file cfg id args))]
      (let [first-call (future (save-version owner file-id "first"))]
        (try
          (let [holder      (await-result inserted)
                second-call (future (save-version editor file-id "second"))]
            (try
              (let [waiting (await-result second-pid)]
                (t/is (not= waiting holder))
                (t/is (await-blocked-by waiting holder)))
              (finally
                (deliver release true)
                (let [first-out  (await-result first-call)
                      second-out (await-result second-call)
                      id         (get-in first-out [:result :id])
                      state      (get-snapshot-state file-id)]
                  (t/is (th/success? first-out))
                  (t/is (th/success? second-out))
                  (t/is (= id (get-in second-out [:result :id])))
                  (t/is (= [id] (mapv :id (:metadata state))))
                  (t/is (= [id] (mapv :id (:payload state))))))))
          (finally
            (deliver release true)
            (await-result first-call)))))))

(t/deftest save-version-promotes-automatic-snapshot-in-place
  (let [[profile-id file-id] (setup-file)
        snapshot (create-snapshot file-id {:skip-existing true})
        id       (:id snapshot)
        payload  (th/db-get :file-data {:file-id file-id :id id} {::db/remove-deleted false})
        out      (save-version profile-id file-id "Pinned")
        after    (th/db-get :file-data {:file-id file-id :id id} {::db/remove-deleted false})
        row      (th/db-get :file-change {:file-id file-id :id id})]
    (t/is (some? (:deleted-at payload)))
    (t/is (th/success? out))
    (t/is (= id (get-in out [:result :id])))
    (t/is (= {:label "Pinned" :created-by "user" :profile-id profile-id}
             (select-keys row [:label :created-by :profile-id])))
    (t/is (nil? (:deleted-at row)))
    (t/is (nil? (:deleted-at after)))
    (t/is (= (vec (:data payload)) (vec (:data after))))
    (t/is (= (:created-at payload) (:created-at after)))
    (let [state (get-snapshot-state file-id)]
      (t/is (= [id] (mapv :id (:metadata state))))
      (t/is (= [id] (mapv :id (:payload state)))))))

(t/deftest automatic-snapshot-promotion-requires-quota
  (let [[profile-id file-id] (setup-file)
        _      (create-snapshot file-id {:skip-existing true})
        before (get-snapshot-state file-id)]
    (with-redefs [cf/get (th/config-get-mock {:quotes-snapshots-per-file 0})]
      (let [out (save-version profile-id file-id "Pinned")]
        (t/is (th/ex-of-code? (:error out) :max-quote-reached))
        (t/is (= before (get-snapshot-state file-id)))))))

(t/deftest save-version-rejects-different-fragment-content-at-the-same-revn
  (let [[profile-id file-id] (setup-file)
        out     (save-version profile-id file-id "original")
        before  (bfc/get-file th/*system* file-id)
        page-id (first (get-in before [:data :pages]))]
    (t/is (th/success? out))
    (t/is (seq (fdata/get-used-pointer-ids (:data before))))
    ;; Simulate a non-versioning writer changing a page fragment, not the
    ;; rest of the top-level file data or the revision.
    (db/tx-run! th/*system*
                (fn [cfg]
                  (fdata/with-tracked-pointers cfg
                    (let [file (bfc/get-file cfg file-id :lock-for-update? true)]
                      (bfc/update-file! cfg file
                                        :data (assoc-in (:data file)
                                                        [:pages-index page-id :name]
                                                        "Changed outside update-file"))))))
    (let [after (bfc/get-file th/*system* file-id :realize? true)]
      (t/is (= (:revn before) (:revn after)))
      (t/is (= "Changed outside update-file" (get-in after [:data :pages-index page-id :name]))))
    (assert-slot-conflict file-id #(save-version profile-id file-id "different"))))

(t/deftest save-version-conflicts-when-the-candidate-blob-is-missing
  (with-private-file-storage
    (fn []
      (let [[profile-id file-id] (setup-file)
            first-out (save-version profile-id file-id "original")
            id        (get-in first-out [:result :id])
            object-id (:storage-object-id (store-file-data-in-fs file-id id))
            storage   (sto/resolve th/*system*)
            object    (sto/get-object storage object-id)
            path      (sto/get-object-path storage object)]
        (t/is (th/success? first-out))
        (t/is (true? (Files/deleteIfExists path)))
        (t/is (= object-id (:id (sto/get-object storage object-id))))
        (assert-slot-conflict file-id #(save-version profile-id file-id "replacement"))))))

(t/deftest save-version-propagates-a-candidate-blob-read-timeout
  (with-private-file-storage
    (fn []
      (let [[profile-id file-id] (setup-file)
            first-out (save-version profile-id file-id "original")
            id        (get-in first-out [:result :id])
            object-id (:storage-object-id (store-file-data-in-fs file-id id))
            before    (get-snapshot-state file-id)
            timeout   (SocketTimeoutException. "Candidate blob read timed out")
            get-bytes sto/get-object-bytes]
        (t/is (th/success? first-out))
        (with-redefs [sto/get-object-bytes
                      (fn [storage object & opts]
                        (if (= object-id (:id object))
                          (throw timeout)
                          (apply get-bytes storage object opts)))]
          (t/is (identical? timeout (:error (save-version profile-id file-id "replacement")))))
        (t/is (= before (get-snapshot-state file-id)))))))

(t/deftest save-version-propagates-a-missing-storage-root
  (with-private-file-storage
    (fn []
      (let [[profile-id file-id] (setup-file)
            first-out (save-version profile-id file-id "original")
            id        (get-in first-out [:result :id])
            storage   (sto/resolve th/*system*)
            root      (get-in storage [::sto/backends :fs ::sto.fs/directory])]
        (store-file-data-in-fs file-id id)
        (let [before (get-snapshot-state file-id)]
          (t/is (th/success? first-out))
          (fs/delete (fs/path root))
          (t/is (instance? java.nio.file.NoSuchFileException
                           (:error (save-version profile-id file-id "replacement"))))
          (t/is (= before (get-snapshot-state file-id))))))))

(t/deftest save-version-propagates-a-missing-live-file-blob
  (with-private-file-storage
    (fn []
      (let [[profile-id file-id] (setup-file)
            first-out (save-version profile-id file-id "original")
            object-id (:storage-object-id (store-file-data-in-fs file-id file-id))
            storage   (sto/resolve th/*system*)
            object    (sto/get-object storage object-id)
            path      (sto/get-object-path storage object)
            before    (get-snapshot-state file-id)]
        (t/is (th/success? first-out))
        (t/is (true? (Files/deleteIfExists path)))
        (let [error (:error (save-version profile-id file-id "replacement"))]
          (t/is (= {:type :internal :code :filesystem-object-does-not-exists :path (str path)}
                   (select-keys (ex-data error) [:type :code :path]))))
        (t/is (= before (get-snapshot-state file-id)))))))

(t/deftest save-version-rejects-soft-deleted-user-snapshot
  (let [[profile-id file-id] (setup-file)
        out (save-version profile-id file-id "deleted")
        id  (get-in out [:result :id])]
    (t/is (th/success? out))
    (t/is (th/success? (th/command! {::th/type :delete-file-snapshot
                                     ::rpc/profile-id profile-id
                                     :file-id file-id
                                     :id id})))
    (assert-slot-conflict file-id #(save-version profile-id file-id "replacement"))))

(t/deftest save-version-rejects-expired-system-snapshot
  (let [[profile-id file-id] (setup-file)
        _ (create-snapshot file-id {:skip-existing true
                                    :deleted-at (ct/minus (ct/now) {:days 1})})]
    (assert-slot-conflict file-id #(save-version profile-id file-id "replacement"))))

(t/deftest save-version-rejects-ambiguous-historical-slot
  (let [[profile-id file-id] (setup-file)
        out (save-version profile-id file-id "original")]
    (t/is (th/success? out))
    (th/db-insert! :file-change {:file-id file-id :revn 0 :label "duplicate" :kind 1})
    (assert-slot-conflict file-id #(save-version profile-id file-id "replacement"))))

(t/deftest save-version-reuses-labeled-legacy-snapshot-with-null-kind
  (let [[profile-id file-id] (setup-file)
        out (save-version profile-id file-id "legacy")
        id  (get-in out [:result :id])]
    (t/is (th/success? out))
    (th/db-exec! ["UPDATE file_change SET kind = NULL WHERE file_id = ? AND id = ?" file-id id])
    (let [before (get-snapshot-state file-id)
          retry  (save-version profile-id file-id "different label")]
      (t/is (th/success? retry))
      (t/is (= id (get-in retry [:result :id])))
      (t/is (= before (get-snapshot-state file-id))))))

(t/deftest save-version-rejects-unlabeled-inline-legacy-snapshot
  (let [[profile-id file-id] (setup-file)
        data (:data (bfc/get-file th/*system* file-id :realize? true))]
    (th/db-insert! :file-change {:file-id file-id :revn 0 :data (blob/encode data)})
    (assert-slot-conflict file-id #(save-version profile-id file-id "replacement"))))

(t/deftest legacy-revision-without-label-or-inline-data-does-not-occupy-slot
  (let [[profile-id file-id] (setup-file)]
    (th/db-insert! :file-change {:file-id file-id :revn 0 :changes (blob/encode [])})
    (t/is (th/success? (save-version profile-id file-id "first version")))))

(t/deftest explicit-revision-kind-overrides-legacy-snapshot-markers
  (let [[profile-id file-id] (setup-file)]
    (th/db-insert! :file-change {:file-id file-id
                                 :revn 0
                                 :kind 2
                                 :label "Not a snapshot"
                                 :data (blob/encode {})})
    (t/is (th/success? (save-version profile-id file-id "first version")))))

(defn- restore-version
  [profile-id file-id snapshot-id & {:as params}]
  (th/command! (merge {::th/type :restore-file-snapshot
                       ::rpc/profile-id profile-id
                       :file-id file-id
                       :id snapshot-id}
                      params)))

(t/deftest paused-file-history-keeps-saving-and-restoring
  (let [[profile-id file-id] (setup-file)
        snapshot (save-version profile-id file-id "Before the cutover")
        id       (get-in snapshot [:result :id])
        page-id  (uuid/next)
        stale-page-id (uuid/next)
        history  (get-snapshot-state file-id)]
    (t/is (th/success? snapshot))
    (with-redefs [cf/flags (conj cf/flags :pause-file-history :auto-file-snapshot)
                  cf/config (assoc cf/config :auto-file-snapshot-every 1)]
      (let [save (fn [id]
                   (th/command-raw! {::th/type :update-file
                                     ::rpc/profile-id profile-id
                                     :id file-id
                                     :session-id (uuid/next)
                                     :revn 0
                                     :vern 0
                                     :features cfeat/supported-features
                                     :changes [{:type :add-page :id id :name "Cutover edit"}]}))
            out  (save page-id)
            stale-out (save stale-page-id)
            file (bfc/get-file th/*system* file-id)]
        (t/is (= 2 (:revn file)))
        (t/is (= [page-id stale-page-id] (take-last 2 (get-in file [:data :pages]))))
        (t/is (= {:revn 0 :lagged []} out))
        (t/is (= {:revn 1 :lagged []} stale-out))
        (t/is (= "saved" (-> out meta ::audit/replace-props :outcome)))
        (t/is (not (contains? (-> out meta ::audit/replace-props) :file-change-id)))
        (t/is (empty? (th/db-query :file-change {:file-id file-id :kind 2}
                                   {::db/remove-deleted false}))))
      (t/is (= {:type :restriction :code :file-history-paused}
               (select-keys (ex-data (:error (save-version profile-id file-id "During cutover")))
                            [:type :code])))
      (with-redefs [sys/system th/*system*]
        (let [error (try
                      (srepl/take-file-snapshot! :file-id file-id :label "During cutover")
                      (catch clojure.lang.ExceptionInfo cause cause))]
          (t/is (= :file-history-paused (:code (ex-data error))))))
      (t/is (th/success? (restore-version profile-id file-id id)))
      (t/is (not-any? #{page-id} (get-in (bfc/get-file th/*system* file-id) [:data :pages])))
      (t/is (= history (get-snapshot-state file-id))))
    (t/is (th/success? (save-version profile-id file-id "After the cutover")))))

(t/deftest srepl-reuses-and-restores-named-admin-backup
  (let [[profile-id file-id] (setup-file)
        original (:data (bfc/get-file th/*system* file-id :realize? true))
        page-id  (uuid/random)]
    (with-redefs [sys/system th/*system*]
      (let [first-backup (srepl/take-file-snapshot! :file-id file-id :label "release")
            id           (:id first-backup)
            state        (get-snapshot-state file-id)
            repeat       (srepl/take-file-snapshot! :file-id file-id :label "release")
            row          (th/db-get :file-change {:file-id file-id :id id})]
        (t/is (uuid? id))
        (t/is (= "admin" (:created-by row)))
        (t/is (nil? (:profile-id row)))
        (t/is (nil? (:deleted-at row)))
        (t/is (= id (:id repeat)))
        (t/is (= id (:id (create-snapshot file-id {:created-by "admin"
                                                   :label "release"
                                                   :deleted-at (ct/in-future {:days 1})}))))
        (t/is (= [id] (mapv :id (:metadata state))))
        (t/is (= [id] (mapv :id (:payload state))))
        (t/is (= state (get-snapshot-state file-id))))

      (update-file! :profile-id profile-id :file-id file-id
                    :changes [{:type :add-page :id page-id :name "After backup"}])
      (srepl/take-file-snapshot! :file-id file-id :label "release-later")
      (t/is (contains? (get-in (bfc/get-file th/*system* file-id) [:data :pages-index]) page-id))

      (srepl/restore-file-snapshot! file-id :label "release")
      (t/is (= original (:data (bfc/get-file th/*system* file-id :realize? true)))))))

(t/deftest save-version-does-not-promote-named-admin-backup
  (let [[profile-id file-id] (setup-file)]
    (with-redefs [sys/system th/*system*]
      (srepl/take-file-snapshot! :file-id file-id :label "release")
      (assert-slot-conflict file-id #(save-version profile-id file-id "different name"))
      (assert-slot-conflict file-id #(save-version profile-id file-id "release")))))

(t/deftest save-version-does-not-promote-unmarked-system-backup
  (let [[profile-id file-id] (setup-file)]
    (create-snapshot file-id {:created-by "system" :label "before transformation"})
    (assert-slot-conflict file-id #(save-version profile-id file-id "before transformation"))))

(t/deftest admin-backup-does-not-reuse-a-mutable-user-version
  (let [[profile-id file-id] (setup-file)]
    (t/is (th/success? (save-version profile-id file-id "release")))
    (with-redefs [sys/system th/*system*]
      (assert-slot-conflict file-id #(srepl/take-file-snapshot! :file-id file-id :label "release")))))

(t/deftest admin-backup-reuse-requires-exact-label
  (let [[_ file-id] (setup-file)]
    (with-redefs [sys/system th/*system*]
      (srepl/take-file-snapshot! :file-id file-id :label "release")
      (assert-slot-conflict file-id #(srepl/take-file-snapshot! :file-id file-id :label "release-2")))))

(t/deftest admin-backup-reuse-requires-sufficient-retention
  (let [[_ file-id] (setup-file)]
    (create-snapshot file-id {:created-by "admin"
                              :label "release"
                              :deleted-at (ct/in-future {:days 2})})
    (assert-slot-conflict file-id #(create-snapshot file-id {:created-by "admin"
                                                             :label "release"
                                                             :deleted-at (ct/in-future {:days 3})}))
    (with-redefs [sys/system th/*system*]
      (assert-slot-conflict file-id #(srepl/take-file-snapshot! :file-id file-id :label "release")))))

(t/deftest admin-backup-reuse-rejects-a-label-shadowed-by-a-newer-snapshot
  (let [[_ file-id] (setup-file)
        clock       (ct/now)]
    (with-redefs [sys/system th/*system*]
      (binding [ct/*clock* (ct/fixed-clock clock)]
        (srepl/take-file-snapshot! :file-id file-id :label "release"))
      ;; Advance the revision without changing content so the older snapshot
      ;; is still equivalent and label resolution is the only conflict.
      (th/db-update! :file {:revn 1} {:id file-id})
      (binding [ct/*clock* (ct/fixed-clock (ct/plus clock {:seconds 1}))]
        (srepl/take-file-snapshot! :file-id file-id :label "release"))
      (th/db-update! :file {:revn 0} {:id file-id})
      (assert-slot-conflict file-id #(srepl/take-file-snapshot! :file-id file-id :label "release")))))

(t/deftest admin-backup-is-not-exposed-through-public-snapshot-rpcs
  (let [[profile-id file-id] (setup-file)
        backup      (create-snapshot file-id {:created-by "admin" :label "internal"})
        snapshot-id (:id backup)
        page-id     (uuid/random)
        _           (update-file! :profile-id profile-id :file-id file-id
                                  :changes [{:type :add-page :id page-id :name "Current"}])
        visible     (save-version profile-id file-id "Visible")
        params      {::rpc/profile-id profile-id :file-id file-id :operator true}
        listed      (th/command! (assoc params ::th/type :get-file-snapshots))
        preview     (th/command! (assoc params ::th/type :get-file-snapshot :id snapshot-id))
        restore     (restore-version profile-id file-id snapshot-id)
        override    (restore-version profile-id file-id snapshot-id :operator true)]
    (t/is (uuid? snapshot-id))
    (t/is (th/success? visible))
    (t/is (th/success? listed))
    (t/is (= [(get-in visible [:result :id])] (mapv :id (:result listed))))
    (t/is (th/ex-of-code? (:error preview) :snapshot-not-found))
    (t/is (th/ex-of-code? (:error restore) :snapshot-not-found))
    (t/is (th/ex-of-code? (:error override) :snapshot-not-found))
    (t/is (contains? (get-in (bfc/get-file th/*system* file-id) [:data :pages-index]) page-id))))

(t/deftest srepl-cannot-restore-expired-admin-backup
  (let [[_ file-id] (setup-file)
        _      (create-snapshot file-id {:created-by "admin"
                                         :label "release"
                                         :deleted-at (ct/in-future {:days 1})})
        before (bfc/get-minimal-file th/*system* file-id)]
    (with-redefs [sys/system th/*system*]
      (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:days 2}))]
        (t/is (thrown? clojure.lang.ExceptionInfo
                       (srepl/restore-file-snapshot! file-id :label "release")))))
    (t/is (= before (bfc/get-minimal-file th/*system* file-id)))))

(t/deftest operator-cannot-restore-admin-backup-with-payload-marked-for-deletion
  (let [[_ file-id] (setup-file)
        backup (create-snapshot file-id {:created-by "admin" :label "release"})
        before (bfc/get-minimal-file th/*system* file-id)]
    (th/db-update! :file-data {:deleted-at (ct/in-future {:days 1})}
                   {:file-id file-id :id (:id backup) :type "snapshot"})
    (with-redefs [sys/system th/*system*]
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (srepl/restore-file-snapshot! file-id :label "release"))))
    (t/is (= before (bfc/get-minimal-file th/*system* file-id)))))

(t/deftest snapshots-crud
  (let [profile (th/create-profile* 1 {:is-active true})
        team-id (:default-team-id profile)
        proj-id (:default-project-id profile)

        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id proj-id
                                    :is-shared false})
        snapshot-id (volatile! nil)]

    (t/testing "create snapshot"
      (let [params {::th/type :create-file-snapshot
                    ::rpc/profile-id (:id profile)
                    :file-id (:id file)
                    :label "label1"}
            out    (th/command! params)]
        ;; (th/print-result! out)

        (t/is (nil? (:error out)))
        (let [result (:result out)]
          (t/is (= "label1" (:label result)))
          (t/is (uuid? (:id result)))
          (vswap! snapshot-id (constantly (:id result))))))

    (t/testing "list snapshots"
      (let [params {::th/type :get-file-snapshots
                    ::rpc/profile-id (:id profile)
                    :file-id (:id file)}
            out    (th/command! params)]
        ;; (th/print-result! out)
        (t/is (nil? (:error out)))
        (let [[row :as result] (:result out)]
          (t/is (= 1 (count result)))
          (t/is (= "label1" (:label row)))
          (t/is (uuid? (:id row)))
          (t/is (= @snapshot-id (:id row)))
          (t/is (= 0 (:revn row)))
          (t/is (= (:id profile) (:profile-id row))))))

    (t/testing "update snapshot with file-id"
      (let [params {::th/type :update-file-snapshot
                    ::rpc/profile-id (:id profile)
                    :file-id (:id file)
                    :id @snapshot-id
                    :label "label1-updated"}
            out    (th/command! params)]
        ;; (th/print-result! out)
        (t/is (nil? (:error out)))
        (t/is (true? (:result out)))
        (t/is (= "label1-updated"
                 (:label (th/db-get :file-change {:id @snapshot-id}))))))

    (t/testing "restore snapshot"
      (let [out (restore-version (:id profile) (:id file) @snapshot-id)]
        (t/is (nil? (:error out)))
        (t/is (nil? (:result out)))))

    (t/testing "delete snapshot"
      (let [system-snapshot (create-snapshot (:id file) {:created-by "system"})]

        (t/testing "delete user created snapshot"
          (let [params {::th/type :delete-file-snapshot
                        ::rpc/profile-id (:id profile)
                        :file-id (:id file)
                        :id @snapshot-id}
                out    (th/command! params)]

            ;; (th/print-result! out)
            (t/is (nil? (:error out)))
            (t/is (true? (:result out)))))

        (t/testing "delete system created snapshot"
          (let [params {::th/type :delete-file-snapshot
                        ::rpc/profile-id (:id profile)
                        :file-id (:id file)
                        :id (:id system-snapshot)}
                out    (th/command! params)]

            ;; (th/print-result! out)
            (let [error (:error out)
                  data  (ex-data error)]
              (t/is (th/ex-info? error))
              (t/is (= (:type data) :validation))
              (t/is (= (:code data) :system-snapshots-cant-be-deleted)))))

        ;; this will run pending task triggered by deleting user snapshot
        (th/run-pending-jobs)

        (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:days 8}))]
          (let [res (th/run-task! :objects-gc {})]
            ;; delete 2 snapshots and 2 file data entries
            (t/is (= 4 (:processed res)))))))))

(t/deftest snapshot-preview-resolves-fragments
  ;; Regression test (R1): previewing an automatic snapshot of a
  ;; pointer-mapped file must return plain data, not pointer
  ;; placeholders the preview UI cannot render.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        page-id (first (get-in file [:data :pages]))
        shape-id (uuid/random)]

    ;; An update at revn 0 takes an automatic (system) snapshot of the
    ;; pre-change state; with pointer-map that snapshot shares fragments
    ;; with the live file.
    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes [{:type :add-obj
                             :page-id page-id
                             :id shape-id
                             :parent-id uuid/zero
                             :frame-id uuid/zero
                             :components-v2 true
                             :obj (cts/setup-shape
                                   {:id shape-id
                                    :name "rect"
                                    :frame-id uuid/zero
                                    :parent-id uuid/zero
                                    :type :rect})}])

    ;; Single labeled snapshot here, but order explicitly so a
    ;; future edit adding more snapshots cannot pick the wrong one.
    (let [snap-id (->> (th/db-query :file-change {:file-id file-id} {:order-by [:created-at]})
                       (filter #(some? (:label %)))
                       (first)
                       (:id))
          _       (t/is (uuid? snap-id))
          out     (th/command! {::th/type :get-file-snapshot
                                ::rpc/profile-id (:id profile)
                                :file-id file-id
                                :id snap-id
                                :features cfeat/supported-features})]
      (t/is (nil? (:error out)))
      (let [data (get-in (:result out) [:data])]
        (t/is (map? data))
        (t/is (empty? (fdata/get-used-pointer-ids data)))))))

(defn- live-fragment-ids
  [file-id]
  (into #{}
        (comp (filter #(nil? (:deleted-at %)))
              (map :id))
        (th/db-query :file-data {:file-id file-id :type "fragment"})))

(t/deftest user-snapshot-shares-fragments
  ;; User-pinned versions share fragment rows like automatic snapshots
  ;; instead of storing a materialized copy.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        page-id (first (get-in file [:data :pages]))
        before  (live-fragment-ids file-id)
        out     (th/command! {::th/type :create-file-snapshot
                              ::rpc/profile-id (:id profile)
                              :file-id file-id
                              :label "v1"})
        _       (t/is (nil? (:error out)))
        snap-id (:id (:result out))]

    ;; No new fragment rows: the version reuses the live ones.
    (t/is (uuid? snap-id))
    (t/is (= before (live-fragment-ids file-id)))

    ;; The version pointers are a subset of the live pointers.
    (let [live (fdata/get-used-pointer-ids
                (:data (bfc/get-file th/*system* file-id)))
          snap (fdata/get-used-pointer-ids
                (:data (fsnap/get-snapshot th/*system* file-id snap-id)))]
      (t/is (pos? (count snap)))
      (t/is (every? #(contains? live %) snap)))

    (let [shape-id (uuid/random)]

      ;; Modify the file, then restore the version and compare resolved
      ;; content with the version preview (both materialized).
      (update-file! :profile-id (:id profile)
                    :file-id file-id
                    :revn 0
                    :changes [{:type :add-obj
                               :page-id page-id
                               :id shape-id
                               :parent-id uuid/zero
                               :frame-id uuid/zero
                               :components-v2 true
                               :obj (cts/setup-shape
                                     {:id shape-id
                                      :name "rect"
                                      :frame-id uuid/zero
                                      :parent-id uuid/zero
                                      :type :rect})}]))
    (let [preview-out (th/command! {::th/type :get-file-snapshot
                                    ::rpc/profile-id (:id profile)
                                    :file-id file-id
                                    :id snap-id
                                    :features cfeat/supported-features})
          _           (t/is (nil? (:error preview-out)))
          preview     (:result preview-out)
          restore-out (th/command! {::th/type :restore-file-snapshot
                                    ::rpc/profile-id (:id profile)
                                    :file-id file-id
                                    :id snap-id})
          _           (t/is (nil? (:error restore-out)))
          live        (:data (bfc/get-file th/*system* file-id :realize? true))
          ;; The preview resolves pointers but keeps objects-maps
          ;; encoded; realize them too so both sides are plain data.
          preview-data (:data (fdata/realize-objects
                               nil {:data (:data preview)}))]
      (t/is (= preview-data live)))))

(t/deftest user-snapshot-of-file-needing-migration-shares-fragments
  ;; A file with pending migrations is migrated on read before the snapshot
  ;; is taken. The read keeps the pointers of the pages the migration does
  ;; not change, so the snapshot shares those fragments with the live file
  ;; like any other snapshot instead of storing a materialized copy.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)]
    (th/db-update! :file {:version (dec (:version file))} {:id file-id})
    (let [out     (th/command! {::th/type :create-file-snapshot
                                ::rpc/profile-id (:id profile)
                                :file-id file-id
                                :label "v1"})
          _       (t/is (nil? (:error out)))
          snap-id (:id (:result out))
          snap    (fsnap/get-snapshot th/*system* file-id snap-id)]
      (t/is (uuid? snap-id))
      (let [snap-pointers (fdata/get-used-pointer-ids (:data snap))
            live-pointers (fdata/get-used-pointer-ids
                           (:data (bfc/get-file th/*system* file-id)))]
        (t/is (seq snap-pointers))
        (t/is (every? live-pointers snap-pointers)))
      ;; ...while preview keeps working on the migrated content.
      (let [preview (th/command! {::th/type :get-file-snapshot
                                  ::rpc/profile-id (:id profile)
                                  :file-id file-id
                                  :id snap-id
                                  :features cfeat/supported-features})]
        (t/is (nil? (:error preview)))
        (t/is (map? (get-in preview [:result :data])))))))

(t/deftest snapshots-locking
  (let [profile-1 (th/create-profile* 1 {:is-active true})
        profile-2 (th/create-profile* 2 {:is-active true})

        team
        (th/create-team* 1 {:profile-id (:id profile-1)})

        project
        (th/create-project* 1 {:profile-id (:id profile-1)
                               :team-id (:id team)})

        file
        (th/create-file* 1 {:profile-id (:id profile-1)
                            :project-id (:id project)
                            :is-shared false})

        snapshot
        (let [params {::th/type :create-file-snapshot
                      ::rpc/profile-id (:id profile-1)
                      :file-id (:id file)
                      :label "label1"}
              out    (th/command! params)]
          ;; (th/print-result! out)

          (t/is (nil? (:error out)))
          (:result out))]

    ;; Add the secont profile to the team
    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id profile-2)
                           :role :admin})

    (t/testing "lock snapshot"
      (let [params {::th/type :lock-file-snapshot
                    ::rpc/profile-id (:id profile-1)
                    :file-id (:id file)
                    :id (:id snapshot)}
            out    (th/command! params)]
        ;; (th/print-result! out)
        (t/is (nil? (:error out)))
        (t/is (true? (:result out)))

        (let [snapshot (th/db-get :file-change {:id (:id snapshot)} {::db/remove-deleted false})]
          (t/is (= (:id profile-1) (:locked-by snapshot))))))

    (t/testing "delete locked snapshot"
      (let [params {::th/type :delete-file-snapshot
                    ::rpc/profile-id (:id profile-2)
                    :file-id (:id file)
                    :id (:id snapshot)}
            out    (th/command! params)]

        ;; (th/print-result! out)
        (let [error (:error out)
              data  (ex-data error)]
          (t/is (th/ex-info? error))
          (t/is (= (:type data) :validation))
          (t/is (= (:code data) :snapshot-is-locked)))))

    (t/testing "unlock snapshot"
      (let [params {::th/type :unlock-file-snapshot
                    ::rpc/profile-id (:id profile-1)
                    :file-id (:id file)
                    :id (:id snapshot)}
            out    (th/command! params)]
        ;; (th/print-result! out)
        (t/is (nil? (:error out)))
        (t/is (true? (:result out)))

        (let [snapshot (th/db-get :file-change {:id (:id snapshot)})]
          (t/is (= nil (:locked-by snapshot))))))

    (t/testing "delete locked snapshot"
      (let [params {::th/type :delete-file-snapshot
                    ::rpc/profile-id (:id profile-2)
                    :file-id (:id file)
                    :id (:id snapshot)}
            out    (th/command! params)]

        ;; (th/print-result! out)
        (t/is (nil? (:error out)))
        (t/is (true? (:result out)))))))

(t/deftest snapshot-creation-reads-the-file-row-for-update
  ;; The read inherits the caller's lock, and the migration-on-read path may
  ;; re-read the same row with FOR UPDATE. A shared lock would be an upgrade,
  ;; and two concurrent readers can deadlock there. The read of the command
  ;; takes the exclusive lock.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        [out sqls] (th/read-recording-sql
                    #(th/command! {::th/type :create-file-snapshot
                                   ::rpc/profile-id (:id profile)
                                   :file-id (:id file)
                                   :label "pinned"}))]
    (t/is (nil? (:error out)))
    (t/is (uuid? (get-in out [:result :id])))
    (t/is (= [(str bfc/sql:get-file " FOR UPDATE of f")]
             sqls))))

(t/deftest restore-keeps-the-snapshot-at-the-current-revision-and-publishes-after-commit
  (let [[profile-id file-id] (setup-file)
        source     (save-version profile-id file-id "Original")
        source-id  (get-in source [:result :id])
        page-id    (uuid/random)
        session-id (uuid/random)]
    (t/is (th/success? source))
    (update-file! :profile-id profile-id :file-id file-id
                  :changes [{:type :add-page :id page-id :name "Current"}])
    (let [current (save-version profile-id file-id "Current")
          before  (get-snapshot-state file-id)
          calls   (atom [])
          out     (with-redefs [mbus/pub! (fn [_ & {:keys [topic message]}]
                                            (when (= :file-restored (:type message))
                                              (swap! calls conj
                                                     {:topic topic
                                                      :message message
                                                      ;; This read uses a separate connection.
                                                      :committed-revn (:revn (bfc/get-minimal-file th/*system* file-id))})))]
                    (restore-version profile-id file-id source-id ::rpc/session-id session-id))
          live    (bfc/get-file th/*system* file-id :realize? true)
          created (:created-at (th/db-get :file-change {:file-id file-id :id source-id}))]
      (t/is (th/success? current))
      (t/is (not= source-id (get-in current [:result :id])))
      (t/is (th/success? out))
      (t/is (= 2 (:revn live)))
      (t/is (not (contains? (get-in live [:data :pages-index]) page-id)))
      (t/is (= before (get-snapshot-state file-id)))
      (t/is (= [{:topic file-id
                 :committed-revn 2
                 :message {:type :file-restored
                           :file-id file-id
                           :profile-id profile-id
                           :session-id session-id
                           :vern (:vern live)
                           :label "Original"
                           :created-at created}}]
               @calls)))))

(t/deftest snapshot-creation-serializes-with-file-gc
  ;; A user snapshot shares fragment rows with the live file, so its
  ;; creation must serialize with a concurrent :file-gc pass (which
  ;; takes FOR UPDATE + SKIP LOCKED on the file row): creation holds
  ;; FOR UPDATE, the GC skips locked files instead of racing it.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)]

    (t/testing "gc skips a file locked for update"
      (db/tx-run! th/*system*
                  (fn [cfg]
                    ;; Hold FOR UPDATE to commit, like create-file-snapshot does.
                    (bfc/get-file cfg file-id :lock-for-update? true)
                    ;; The GC uses SKIP LOCKED on a different connection, so it
                    ;; must skip instead of blocking or marking.
                    (t/is (not (th/run-task! :file-gc {:file-id file-id}))))))

    (t/testing "creation cannot slip between gc scan and mark"
      ;; Deterministic interleaving: pause the GC right after its
      ;; snapshot scan, then create a snapshot. With the FOR UPDATE lock
      ;; the creation waits at the read and sees post-GC fragment ids;
      ;; without it, it reads pre-GC ids and pins a fragment the pass
      ;; is about to mark.
      (let [orig-reduce      @#'fsnap/reduce-snapshots
            orig-create      @#'fsnap/create!
            scan-started     (promise)
            release-scan     (promise)
            reached-insert   (promise)
            do-create        (fn []
                               (th/command! {::th/type :create-file-snapshot
                                             ::rpc/profile-id (:id profile)
                                             :file-id file-id
                                             :label "pinned"}))]
        (with-redefs [fsnap/reduce-snapshots
                      (fn [cfg file-id xform f init]
                        (deliver scan-started true)
                        @release-scan
                        (orig-reduce cfg file-id xform f init))
                      fsnap/create!
                      (fn [& args]
                        (deliver reached-insert true)
                        (apply orig-create args))]
          (let [gc-done (future (th/run-task! :file-gc {:file-id file-id}))]
            (t/is (= true (deref scan-started 10000 ::timeout)))
            (let [created (future (do-create))]
              ;; The creation must not reach the insert while the GC
              ;; pass holds the file row: with FOR UPDATE it waits at the
              ;; read instead of snapshotting pre-GC fragment ids.
              (t/is (= ::timeout (deref reached-insert 10000 ::timeout)))
              (deliver release-scan true)
              (t/is (some? (deref gc-done 30000 ::timeout)))
              (let [out (deref created 30000 ::timeout)]
                (t/is (not= ::timeout out))
                (t/is (nil? (:error out)))
                (t/is (uuid? (get-in out [:result :id])))))))))

    (t/testing "snapshot taken around gc still resolves"
      ;; The racing pass marks nothing (the file is unchanged, so
      ;; reattach keeps every id), therefore there is nothing to purge;
      ;; the snapshot keeps resolving afterwards.
      (t/is (zero? (:processed (th/run-task! :objects-gc {}))))
      (t/is (true? (th/run-task! :file-gc {:file-id file-id})))
      ;; The pinned snapshot (not an arbitrary autosnapshot: those may
      ;; reference fragments an earlier pass already marked) must keep
      ;; resolving after another GC cycle.
      (let [snap-id (->> (th/db-query :file-change {:file-id file-id} {:order-by [:created-at]})
                         (filter #(= "pinned" (:label %)))
                         (first)
                         (:id))
            out     (th/command! {::th/type :get-file-snapshot
                                  ::rpc/profile-id (:id profile)
                                  :file-id file-id
                                  :id snap-id
                                  :features cfeat/supported-features})]
        (t/is (uuid? snap-id))
        (t/is (nil? (:error out)))
        (t/is (empty? (fdata/get-used-pointer-ids
                       (get-in out [:result :data]))))))))

(defn- interleave-with-restore
  [profile-id file-id snapshot-id change-file]
  (let [read-header bfc/get-minimal-file
        observed    (promise)
        resume      (promise)
        events      (atom [])]
    (with-redefs [bfc/get-minimal-file
                  (fn [cfg id & args]
                    (let [header (apply read-header cfg id args)]
                      (when (and (= file-id id) (not (realized? observed)))
                        (deliver observed (:revn header))
                        (await-result resume))
                      header))
                  mbus/pub!
                  (fn [_ & {:keys [message]}]
                    (when (= :file-restored (:type message))
                      (swap! events conj message)))]
      (let [restore (future (restore-version profile-id file-id snapshot-id))]
        (try
          (change-file (await-result observed))
          (finally
            (deliver resume true)
            (await-result restore)))
        {:error (:error @restore)
         :events @events}))))

(t/deftest restore-rejects-a-save-committed-after-it-read-the-revision
  (let [[profile-id file-id] (setup-file)
        source  (save-version profile-id file-id "Before save")
        id      (get-in source [:result :id])
        page-id (uuid/random)
        before  (get-snapshot-state file-id)
        result  (interleave-with-restore
                 profile-id file-id id
                 (fn [revn]
                   (t/is (= 0 revn))
                   (update-file! :profile-id profile-id :file-id file-id :revn revn
                                 :changes [{:type :add-page :id page-id :name "Concurrent save"}])))
        live    (bfc/get-file th/*system* file-id :realize? true)]
    (t/is (th/success? source))
    (t/is (= {:type :conflict :code :file-modified}
             (select-keys (ex-data (:error result)) [:type :code])))
    (t/is (empty? (:events result)))
    (t/is (= before (get-snapshot-state file-id)))
    (t/is (= 1 (:revn live)))
    (t/is (= "Concurrent save" (get-in live [:data :pages-index page-id :name])))))

(t/deftest restore-rejects-a-file-marked-for-deletion-after-it-read-the-revision
  (let [[profile-id file-id] (setup-file)
        source (save-version profile-id file-id "Before deletion")
        id     (get-in source [:result :id])
        before (get-snapshot-state file-id)
        result (interleave-with-restore
                profile-id file-id id
                (fn [revn]
                  (t/is (= 0 revn))
                  (th/db-update! :file {:deleted-at (ct/now)} {:id file-id})))
        row    (th/db-get :file {:id file-id} {::db/remove-deleted false})]
    (t/is (th/success? source))
    (t/is (= :not-found (:type (ex-data (:error result)))))
    (t/is (empty? (:events result)))
    (t/is (= before (get-snapshot-state file-id)))
    (t/is (= 0 (:revn row)))
    (t/is (some? (:deleted-at row)))))

(t/deftest restore-reports-a-locked-file-without-waiting-for-the-lock
  (let [[profile-id file-id] (setup-file)
        source (save-version profile-id file-id "Version")
        id     (get-in source [:result :id])]
    (t/is (th/success? source))
    (db/tx-run! th/*system*
                (fn [cfg]
                  (bfc/get-file cfg file-id :lock-for-update? true)
                  (let [out (await-result (future (restore-version profile-id file-id id)))]
                    (t/is (= {:type :conflict :code :file-locked}
                             (select-keys (ex-data (:error out)) [:type :code]))))))
    (t/is (= 0 (:revn (bfc/get-minimal-file th/*system* file-id))))))

(t/deftest restore-does-not-publish-when-its-transaction-rolls-back
  (let [[profile-id file-id] (setup-file)
        source   (save-version profile-id file-id "Version")
        id       (get-in source [:result :id])
        before   (get-snapshot-state file-id)
        restored (atom false)
        events   (atom [])
        transact db/transact!
        restore  fsnap/restore!
        out      (with-redefs [fsnap/restore! (fn [& args]
                                                (let [vern (apply restore args)]
                                                  (reset! restored true)
                                                  vern))
                               mbus/pub! (fn [_ & {:keys [message]}]
                                           (when (= :file-restored (:type message))
                                             (swap! events conj message)))
                               db/transact! (fn [conn f opts]
                                              (transact conn
                                                        (fn [conn]
                                                          (let [result (f conn)]
                                                            (when @restored
                                                              (throw (ex-info "Force rollback after restore" {:code ::rollback})))
                                                            result))
                                                        opts))]
                   (restore-version profile-id file-id id))]
    (t/is (th/success? source))
    (t/is (true? @restored))
    (t/is (th/ex-of-code? (:error out) ::rollback))
    (t/is (empty? @events))
    (t/is (= 0 (:revn (bfc/get-minimal-file th/*system* file-id))))
    (t/is (= before (get-snapshot-state file-id)))))

(t/deftest snapshot-preview-applies-pending-migrations
  ;; A snapshot taken while a migration was pending stores the old
  ;; format. The preview must apply the pending migration in memory
  ;; (the same pure step a normal read runs) instead of handing the old
  ;; format to the UI, and must not persist anything: the stored
  ;; version keeps its data so restoring it re-migrates on next read.
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})
        file-id  (:id file)
        page-id  (first (get-in file [:data :pages]))
        shape-id (uuid/random)]

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes [{:type :add-obj
                             :page-id page-id
                             :id shape-id
                             :parent-id uuid/zero
                             :frame-id uuid/zero
                             :components-v2 true
                             :obj (-> (cts/setup-shape {:id shape-id
                                                        :name "rect"
                                                        :frame-id uuid/zero
                                                        :parent-id uuid/zero
                                                        :type :rect})
                                      (assoc :applied-tokens {:stroke-width "token"}))}])

    ;; Force the 0031 migration on the next save.
    (th/db-delete! :file-migration {:file-id file-id
                                    :name "0031-migrate-stroke-width-token-attr"})

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 1
                  :changes [{:type :add-page :name "b" :id (uuid/random)}])

    (let [snapshot (->> (th/db-query :file-change {:file-id file-id})
                        (filter #(and (some? (:label %))
                                      (= 1 (:revn %))))
                        (first))
          snapshot-id (:id snapshot)
          stored      (fdata/realize th/*system*
                                     (assoc (fsnap/get-snapshot th/*system* file-id snapshot-id)
                                            :id file-id))
          out         (th/command! {::th/type :get-file-snapshot
                                    ::rpc/profile-id (:id profile)
                                    :file-id file-id
                                    :id snapshot-id
                                    :features cfeat/supported-features})]

      (t/is (uuid? snapshot-id))

      ;; The stored version keeps the old format and the pending
      ;; migration: the preview must not touch the stored row.
      (t/is (not (contains? (set (:migrations stored))
                            "0031-migrate-stroke-width-token-attr")))
      (t/is (= {:stroke-width "token"}
               (get-in stored [:data :pages-index page-id
                               :objects shape-id :applied-tokens])))

      ;; The preview migrates it in memory.
      (t/is (nil? (:error out)))
      (t/is (= file-id (get-in out [:result :data :id])))
      (let [tokens (get-in out [:result :data :pages-index page-id
                                :objects shape-id :applied-tokens])]
        (t/is (not (contains? tokens :stroke-width)))
        (t/is (contains? tokens :stroke-width-top))
        (t/is (contains? tokens :stroke-width-bottom)))

      ;; The migration branch materializes the pointers only: the objects
      ;; keep the `ObjectsMap` structure, like in an already-migrated
      ;; snapshot.
      (t/is (omap/objects-map?
             (get-in out [:result :data :pages-index page-id :objects])))

      ;; The preview declared the migrated set in the payload.
      (t/is (contains? (set (get-in out [:result :migrations]))
                       "0031-migrate-stroke-width-token-attr")))

    ;; Nothing was persisted by the preview.
    (let [snapshot-id (:id (->> (th/db-query :file-change {:file-id file-id})
                                (filter #(and (some? (:label %))
                                              (= 1 (:revn %))))
                                (first)))
          stored      (fdata/realize th/*system*
                                     (assoc (fsnap/get-snapshot th/*system* file-id snapshot-id)
                                            :id file-id))]
      (t/is (= {:stroke-width "token"}
               (get-in stored [:data :pages-index page-id
                               :objects shape-id :applied-tokens]))))))

(t/deftest snapshot-preview-keeps-objects-map-for-any-client
  ;; `fdata/objects-map` is not negotiated: the preview materializes the
  ;; pointers but the pages keep the `ObjectsMap` structure, whatever the
  ;; client declares. Converting it here would rewrite the page map.
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})
        file-id  (:id file)
        page-id  (first (get-in file [:data :pages]))
        shape-id (uuid/random)
        _        (update-file! :profile-id (:id profile)
                               :file-id file-id
                               :revn 0
                               :changes [{:type :add-obj
                                          :page-id page-id
                                          :id shape-id
                                          :parent-id uuid/zero
                                          :frame-id uuid/zero
                                          :components-v2 true
                                          :obj (cts/setup-shape
                                                {:id shape-id
                                                 :name "rect"
                                                 :frame-id uuid/zero
                                                 :parent-id uuid/zero
                                                 :type :rect})}])

        snapshot-id (:id (:result (th/command! {::th/type :create-file-snapshot
                                                ::rpc/profile-id (:id profile)
                                                :file-id file-id
                                                :label "v1"})))
        without-feature (th/command! {::th/type :get-file-snapshot
                                      ::rpc/profile-id (:id profile)
                                      :file-id file-id
                                      :id snapshot-id
                                      :features (disj cfeat/supported-features
                                                      "fdata/objects-map")})]

    (t/is (nil? (:error without-feature)))
    (t/is (omap/objects-map?
           (get-in without-feature [:result :data :pages-index page-id :objects])))))

(t/deftest snapshot-preview-migrates-legacy-snapshots-without-migrations
  ;; Snapshots written before the `migrations` column existed (SQL
  ;; migration 0140) store NULL and the format version of their time.
  ;; The decoder must hand an ordered set (a vector would make
  ;; `need-migration?` compare indexes), and the preview must
  ;; regenerate the applied set from the stored version, migrate the
  ;; data in memory and leave the row untouched.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        snap-id (:id (:result (th/command! {::th/type :create-file-snapshot
                                            ::rpc/profile-id (:id profile)
                                            :file-id file-id
                                            :label "legacy"})))]

    (t/is (d/ordered-set? (:migrations (fsnap/get-snapshot th/*system* file-id snap-id))))

    ;; Turn the version into a pre-0140 snapshot: no applied set and an
    ;; old format version.
    (th/db-exec! ["UPDATE file_change SET migrations = NULL, version = 60 WHERE id = ?"
                  snap-id])

    (let [stored (fsnap/get-snapshot th/*system* file-id snap-id)
          out    (th/command! {::th/type :get-file-snapshot
                               ::rpc/profile-id (:id profile)
                               :file-id file-id
                               :id snap-id
                               :features cfeat/supported-features})
          result (:result out)]

      (t/is (nil? (:migrations stored)))
      (t/is (= 60 (:version stored)))

      (t/is (nil? (:error out)))
      (t/is (d/ordered-set? (:migrations result)))
      ;; The preview regenerates everything the stored version lacks
      ;; instead of trusting the absent applied set.
      (t/is (= cfd/version (:version result)))
      (t/is (= (into #{} fmg/available-migrations)
               (set (:migrations result))))
      (t/is (set/subset? (into #{} (fmg/generate-migrations-from-version cfd/version))
                         (set (:migrations result))))

      ;; Nothing is persisted.
      (let [stored (fsnap/get-snapshot th/*system* file-id snap-id)]
        (t/is (nil? (:migrations stored)))
        (t/is (= 60 (:version stored)))))))
(t/deftest snapshots-require-file-id
  ;; Since version 2.20 the snapshot commands require the `file-id`
  ;; parameter, so partition pruning can always be applied on the
  ;; `file_change` table.
  (let [profile (th/create-profile* 1 {:is-active true})
        team-id (:default-team-id profile)
        proj-id (:default-project-id profile)

        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id proj-id
                                    :is-shared false})

        snapshot
        (let [params {::th/type :create-file-snapshot
                      ::rpc/profile-id (:id profile)
                      :file-id (:id file)
                      :label "label1"}
              out    (th/command! params)]
          ;; (th/print-result! out)

          (t/is (nil? (:error out)))
          (:result out))]

    (doseq [type [:update-file-snapshot :lock-file-snapshot
                  :unlock-file-snapshot :delete-file-snapshot]]
      (let [params (merge {::th/type type
                           ::rpc/profile-id (:id profile)
                           :id (:id snapshot)}
                          (when (= type :update-file-snapshot)
                            {:label "label2"}))
            out    (th/command! params)]

        (t/testing (str (name type) " without file-id")
          (t/is (th/ex-of-code? (:error out) :params-validation)))))))

(t/deftest snapshots-reject-a-file-id-that-does-not-match
  ;; The snapshot commands filter by `file_id` so that, once `file_change` is
  ;; hash-partitioned by it, the lookup prunes to a single partition. Sending
  ;; a `file-id` of another file must not find nor touch the snapshot.
  (let [profile  (th/create-profile* 1 {:is-active true})
        file-a   (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})
        file-b   (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})

        snapshot (-> (th/command! {::th/type :create-file-snapshot
                                   ::rpc/profile-id (:id profile)
                                   :file-id (:id file-a)
                                   :label "label1"})
                     :result)]

    (doseq [type [:update-file-snapshot :lock-file-snapshot
                  :unlock-file-snapshot :delete-file-snapshot]]
      (let [params (merge {::th/type type
                           ::rpc/profile-id (:id profile)
                           :file-id (:id file-b)
                           :id (:id snapshot)}
                          (when (= type :update-file-snapshot)
                            {:label "label2"}))
            out    (th/command! params)]

        (t/testing (name type)
          (t/is (th/ex-info? (:error out)))
          (t/is (= :not-found (:type (ex-data (:error out)))))
          (t/is (= :snapshot-not-found (:code (ex-data (:error out)))))
          (t/is (= "label1"
                   (:label (th/db-get :file-change {:id (:id snapshot)}
                                      {::db/remove-deleted false})))
                "the snapshot of file-a stays intact"))))))

(t/deftest file-change-mutations-maintain-updated-at
  ;; `updated_at` is the per-row watermark used by the online partitioning
  ;; copy of `file_change` (hash partitioning by file_id): every mutation
  ;; must bump it, otherwise the copy misses the row. Lock, unlock and the
  ;; soft-delete used to leave it stale.
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})

        snapshot
        (let [params {::th/type :create-file-snapshot
                      ::rpc/profile-id (:id profile)
                      :file-id (:id file)
                      :label "label1"}
              out    (th/command! params)]
          ;; (th/print-result! out)

          (t/is (nil? (:error out)))
          (:result out))

        stale-at #inst "2020-01-01T00:00:00.000Z"]

    (doseq [type [:lock-file-snapshot :unlock-file-snapshot
                  :update-file-snapshot :delete-file-snapshot]]
      (t/testing (name type)
        ;; make the row look old, so the mutation has to bump it
        (th/db-update! :file-change {:updated-at stale-at}
                       {:id (:id snapshot)}
                       {::db/remove-deleted false})

        (let [params (cond-> {::th/type type
                              ::rpc/profile-id (:id profile)
                              :file-id (:id file)
                              :id (:id snapshot)}
                       (= :update-file-snapshot type)
                       (assoc :label "renamed"))
              out    (th/command! params)
              row    (th/db-get :file-change {:id (:id snapshot)}
                                {::db/remove-deleted false})]

          (t/is (nil? (:error out)))
          (t/is (true? (:result out)))
          (t/is (pos? (- (inst-ms (:updated-at row)) (inst-ms stale-at)))
                "updated_at must be bumped by the mutation")
          (t/is (<= (inst-ms (:updated-at row)) (inst-ms (ct/now)))
                "updated_at must not be in the future")
          (t/is (<= (- (inst-ms (ct/now)) (inst-ms (:updated-at row))) 60000)
                "updated_at must be the moment of the mutation")
          (when (= type :delete-file-snapshot)
            (t/is (< (inst-ms (:updated-at row)) (inst-ms (:deleted-at row)))
                  "the soft delete must not stamp updated_at with the future deleted_at")))))

    (t/testing "the deleted snapshot is marked as deleted"
      (t/is (some? (:deleted-at (th/db-get :file-change {:id (:id snapshot)}
                                           {::db/remove-deleted false})))))

    ;; process the delete-object job enqueued by the snapshot delete
    (th/run-pending-jobs)))

(t/deftest unknown-snapshot-is-reported-as-not-found
  ;; The error points at the id that was not found: the snapshots are looked
  ;; up by id, not by label. Both commands that resolve a snapshot report it
  ;; the same way.
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})

        params  {::rpc/profile-id (:id profile)
                 :file-id (:id file)
                 :id (uuid/random)}]

    (doseq [type [:restore-file-snapshot :get-file-snapshot]]
      (t/testing (name type)
        (let [out (th/command! (assoc params ::th/type type))]

          (t/is (th/ex-of-code? (:error out) :snapshot-not-found))
          (t/is (= "unable to find snapshot with the provided id"
                   (:hint (ex-data (:error out))))))))))

(t/deftest revision-and-snapshot-carry-different-content
  ;; A revision is the delta of a save: it carries the changes and nothing
  ;; else. A snapshot is the state of the file at a point: it carries the
  ;; features and the migrations.
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        page-id (uuid/random)]

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 0
     :changes
     [{:type :add-page
       :name "test"
       :id page-id}])

    (t/testing "the revision carries the changes and not the features"
      (let [rows     (th/db-query :file-change {:file-id (:id file)})
            revision (first (filter #(nil? (:label %)) rows))]

        (t/is (some? revision))
        (t/is (some? (:changes revision)))
        (t/is (nil? (:features revision)))))

    (t/testing "the snapshot carries the migrations and the features"
      (let [out (th/command! {::th/type :create-file-snapshot
                              ::rpc/profile-id (:id profile)
                              :file-id (:id file)
                              :label "label1"})]

        (t/is (nil? (:error out)))

        (let [snapshot (th/db-get :file-change {:id (get-in out [:result :id])})]
          (t/is (= "label1" (:label snapshot)))
          (t/is (some? (:migrations snapshot)))
          (t/is (some? (:features snapshot))))))))

(t/deftest file-change-rows-have-a-kind
  ;; The kind tells the two kinds of rows of `file_change` apart: a snapshot
  ;; (1) and a revision (2). The values are the contract with the database.
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        page-id (uuid/random)]

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 0
     :changes
     [{:type :add-page
       :name "test"
       :id page-id}])

    (t/testing "the revision is a revision"
      (let [rows     (th/db-query :file-change {:file-id (:id file)})
            revision (first (filter #(nil? (:label %)) rows))]

        (t/is (some? revision))
        (t/is (= 2 (:kind revision)))))

    (t/testing "the snapshot is a snapshot"
      (let [out (th/command! {::th/type :create-file-snapshot
                              ::rpc/profile-id (:id profile)
                              :file-id (:id file)
                              :label "label1"})]

        (t/is (nil? (:error out)))

        (let [snapshot (th/db-get :file-change {:id (get-in out [:result :id])})]
          (t/is (= 1 (:kind snapshot))))))))
