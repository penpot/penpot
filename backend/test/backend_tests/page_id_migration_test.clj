;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.page-id-migration-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.types.objects-map :as omap]
   [app.common.types.page :as ctp]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-snapshots :as fsnap]
   [app.rpc :as-alias rpc]
   [app.util.blob :as blob]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private migration-id "0041-repair-nil-page-ids")

(defn- make-fixture
  [damaged-page & pending]
  (let [profile    (th/create-profile* 1)
        file       (th/create-file* 1 {:profile-id (:id profile)
                                       :project-id (:default-project-id profile)})
        file-id    (:id file)
        file       (bfc/get-file th/*system* file-id :migrate? false)
        original   (:data file)
        page-id    (first (:pages original))
        pointer-id (pmap/get-id (get-in original [:pages-index page-id]))
        damaged    (-> original
                       (update :pages conj nil)
                       (assoc-in [:pages-index nil] damaged-page))]
    ;; Seed the stored forms without passing through a modern writer.
    (th/db-update! :file-data {:data (blob/encode damaged)}
                   {:file-id file-id :id file-id :type "main"})
    (doseq [id (conj pending migration-id)]
      (th/db-delete! :file-migration {:file-id file-id :name id}))
    {:file-id file-id :profile-id (:id profile) :page-id page-id :pointer-id pointer-id}))

(defn- get-raw-file
  [file-id]
  (bfc/get-file th/*system* file-id :migrate? false))

(defn- open-file
  [{:keys [file-id profile-id]}]
  (th/command! {::th/type :get-file
                ::rpc/profile-id profile-id
                :id file-id
                :features cfeat/supported-features}))

(defn- get-share-id
  [{:keys [file-id profile-id]} page-id]
  (let [{:keys [error result]}
        (th/command! {::th/type :create-share-link
                      ::rpc/profile-id profile-id
                      :file-id file-id
                      :pages #{page-id}
                      :who-comment "team"
                      :who-inspect "all"})]
    (t/is (nil? error))
    (:id result)))

(defn- get-fragment
  [file-id share-id fragment-id]
  (th/command! {::th/type :get-file-fragment
                :file-id file-id
                :fragment-id fragment-id
                :share-id share-id}))

(defn- update-page
  [{:keys [file-id profile-id page-id revn vern]}]
  (th/command! {::th/type :update-file
                ::rpc/profile-id profile-id
                :id file-id
                :session-id (uuid/random)
                :revn revn
                :vern vern
                :features cfeat/supported-features
                :changes [{:type :mod-page :id page-id :name "Edited after recovery"}]}))

(t/deftest realize-objects-keeps-a-nil-page
  (let [data {:pages-index {nil nil}}]
    (t/is (= data (:data (fdata/realize-objects nil {:data data}))))))

(t/deftest realize-objects-keeps-a-page-without-an-objects-key
  (let [data {:pages-index {nil {}}}]
    (t/is (= data (:data (fdata/realize-objects nil {:data data}))))))

(t/deftest encode-does-not-wrap-nil-into-an-empty-fragment
  (let [file {:id (uuid/random) :features #{} :data {:pages-index {nil nil}}}]
    (t/is (= (:data file) (:data (fdata/enable-pointer-map file))))))

(t/deftest normal-open-persists-the-empty-placeholder-repair
  (let [{:keys [file-id page-id pointer-id] :as fixture} (make-fixture {:objects (omap/wrap {})})
        {:keys [error result]} (open-file fixture)
        stored                (get-raw-file file-id)]
    (t/is (nil? error))
    (t/is (= [page-id] (get-in result [:data :pages])))
    (t/is (= #{page-id} (set (keys (get-in stored [:data :pages-index])))))
    (t/is (contains? (:migrations stored) migration-id))
    (t/is (= pointer-id (pmap/get-id (get-in stored [:data :pages-index page-id]))))))

(t/deftest a-no-op-migration-does-not-block-a-previously-readable-file
  (let [{:keys [file-id page-id] :as fixture} (make-fixture nil)
        data (-> (:data (get-raw-file file-id))
                 (assoc :pages [page-id]
                        :pages-index {page-id (assoc (ctp/make-empty-page {:id page-id}) :name nil)}))]
    ;; This old schema defect is unrelated to page identities.
    (th/db-update! :file-data {:data (blob/encode data)}
                   {:file-id file-id :id file-id :type "main"})
    (t/is (nil? (:error (open-file fixture))))
    (let [stored (get-raw-file file-id)]
      (t/is (= data (:data (fdata/realize th/*system* stored))))
      (t/is (contains? (:migrations stored) migration-id)))))

(t/deftest a-pending-repair-does-not-hide-an-authorized-fragment
  (let [{:keys [file-id page-id pointer-id] :as fixture} (make-fixture {})
        share-id (get-share-id fixture page-id)
        result   (get-fragment file-id share-id pointer-id)]
    (t/is (nil? (:error result)))
    (t/is (= pointer-id (get-in result [:result :id])))
    (t/is (not (contains? (:migrations (get-raw-file file-id)) migration-id)))))

(t/deftest an-old-share-link-cannot-read-a-recovered-page-with-unverified-identity
  (let [page (ctp/make-empty-page {:name "Recovered content"})
        {:keys [file-id profile-id] :as fixture} (make-fixture page)
        link     (get-share-id fixture (:id page))
        snapshot (fsnap/create! th/*system* (get-raw-file file-id) {:profile-id profile-id})]
    (db/tx-run! th/*system* #(fsnap/restore! % file-id (:id snapshot)))
    (let [{:keys [error result]} (open-file fixture)
          recovered   (peek (get-in result [:data :pages]))
          fragment-id (pmap/get-id (get-in (get-raw-file file-id) [:data :pages-index recovered]))
          fragment    (get-fragment file-id link fragment-id)]
      (t/is (nil? error))
      (t/is (not= (:id page) recovered))
      (t/is (= :object-not-found (:code (ex-data (:error fragment))))))))

(t/deftest restoring-an-empty-damaged-file-does-not-reuse-a-shared-replacement-id
  (let [{:keys [file-id profile-id] :as fixture} (make-fixture {})
        data (-> (:data (get-raw-file file-id))
                 (assoc :pages [nil] :pages-index {nil {}}))]
    (th/db-update! :file-data {:data (blob/encode data)}
                   {:file-id file-id :id file-id :type "main"})
    (let [snapshot (fsnap/create! th/*system* (get-raw-file file-id) {:profile-id profile-id})
          opened   (open-file fixture)
          old-id   (get-in opened [:result :data :pages 0])
          link     (get-share-id fixture old-id)]
      (t/is (nil? (:error opened)))
      (db/tx-run! th/*system* #(fsnap/restore! % file-id (:id snapshot)))
      (let [{:keys [error result]} (open-file fixture)
            new-id      (get-in result [:data :pages 0])
            fragment-id (pmap/get-id (get-in (get-raw-file file-id) [:data :pages-index new-id]))]
        (t/is (nil? error))
        (t/is (= [new-id] (get-in result [:data :pages])))
        (t/is (not= old-id new-id))
        (t/is (= :object-not-found (:code (ex-data (:error (get-fragment file-id link fragment-id))))))))))

(t/deftest preview-agrees-with-the-persisted-id-for-objects-map-content
  (let [page     (-> (ctp/make-empty-page {:name "Recovered content"})
                     (dissoc :id)
                     (update :objects omap/wrap))
        {:keys [file-id profile-id] :as fixture} (make-fixture page)
        snapshot (fsnap/create! th/*system* (get-raw-file file-id) {:profile-id profile-id})
        preview  (th/command! {::th/type :get-file-snapshot
                               ::rpc/profile-id profile-id
                               :file-id file-id
                               :id (:id snapshot)})
        readonly (bfc/get-file th/*system* file-id :read-only? true)
        opened   (open-file fixture)
        order    (get-in opened [:result :data :pages])]
    (t/is (nil? (:error preview)))
    (t/is (nil? (:error opened)))
    (t/is (= 2 (count order)))
    (t/is (= order (get-in readonly [:data :pages])
             (get-in preview [:result :data :pages])))))

(t/deftest first-save-recovers-page-content-before-pending-legacy-migrations
  (let [shape-id (uuid/next)
        shape    (cts/setup-shape {:id shape-id :type :rect :name "Recovered shape"
                                   :parent-id uuid/zero :frame-id uuid/zero})
        objects  {shape-id shape}
        page     {:name "Old page" :objects {nil shape uuid/zero (ctp/make-root-shape objects)}}
        {:keys [file-id page-id pointer-id] :as fixture}
        (make-fixture page "legacy-57" "0036-clear-nil-keys-in-objects")
        pending  (get-raw-file file-id)]
    (binding [cf/flags (conj cf/flags :auto-file-snapshot)]
      (let [{:keys [error]} (update-page (merge fixture (select-keys pending [:revn :vern])))]
        (t/is (nil? error))))
    (let [stored      (get-raw-file file-id)
          realized    (fdata/realize th/*system* stored)
          recovered   (peek (get-in realized [:data :pages]))
          snapshot-id (:id (th/db-exec-one! ["SELECT id FROM file_change
                                             WHERE file_id = ? AND label IS NOT NULL"
                                             file-id]))
          snapshot    (fsnap/get-snapshot th/*system* file-id snapshot-id)]
      (t/is (uuid/user-provided? recovered))
      (t/is (= [page-id recovered] (get-in realized [:data :pages])))
      (t/is (not (contains? (get-in stored [:data :pages-index]) nil)))
      (t/is (= "Edited after recovery" (get-in realized [:data :pages-index page-id :name])))
      (t/is (= shape (get-in realized [:data :pages-index recovered :objects shape-id])))
      (t/is (not= pointer-id (pmap/get-id (get-in stored [:data :pages-index page-id]))))
      (t/is (contains? (:migrations stored) migration-id))
      (t/is (= (:migrations pending) (:migrations snapshot)))
      (t/is (= page (get-in snapshot [:data :pages-index nil])))
      (t/is (nil? (:error (open-file fixture)))))))

(t/deftest snapshot-preview-and-restore-recover-the-same-page
  (let [{:keys [profile-id file-id page-id pointer-id] :as fixture}
        (make-fixture {:objects nil})
        snapshot (fsnap/create! th/*system* (get-raw-file file-id) {:profile-id profile-id})
        snap-id  (:id snapshot)
        preview  (th/command! {::th/type :get-file-snapshot
                               ::rpc/profile-id profile-id
                               :file-id file-id
                               :id snap-id})
        opened   (open-file fixture)
        order    (get-in opened [:result :data :pages])]
    (t/is (nil? (:error preview)))
    (t/is (nil? (:error opened)))
    (t/is (= 2 (count order)))
    (t/is (= order (get-in preview [:result :data :pages])))
    (t/is (= {:objects nil} (get-in (fsnap/get-snapshot th/*system* file-id snap-id)
                                    [:data :pages-index nil])))
    (db/tx-run! th/*system* #(fsnap/restore! % file-id snap-id))
    (let [restored (get-raw-file file-id)
          page     (fdata/with-pointers th/*system*
                     (fdata/realize-entry (get-in restored [:data :pages-index nil])))]
      (t/is (= {:objects nil} page))
      (t/is (not (contains? (:migrations restored) migration-id))))
    (let [{:keys [error result]} (open-file fixture)
          stored                (get-raw-file file-id)]
      (t/is (nil? error))
      (t/is (= order (get-in result [:data :pages])))
      (t/is (contains? (:migrations stored) migration-id))
      (t/is (= pointer-id (pmap/get-id (get-in stored [:data :pages-index page-id]))))
      (t/is (not (contains? (get-in stored [:data :pages-index]) nil))))))
