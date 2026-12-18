;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.page-id-migration-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.files.page-id-repair :as page-id-repair]
   [app.common.fressian :as fres]
   [app.common.transit :as transit]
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
   [app.util.objects-map :as legacy-omap]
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

(defn- make-page-with-shape
  [page-id shape-id]
  (let [shape   (cts/setup-shape {:id shape-id :type :rect :name "Decode witness"
                                  :parent-id uuid/zero :frame-id uuid/zero})
        objects {shape-id shape}]
    (assoc (ctp/make-empty-page {:id page-id})
           :objects (assoc objects uuid/zero (ctp/make-root-shape objects)))))

(defn- make-lazy-fixture
  []
  (let [profile        (th/create-profile* 1)
        file           (th/create-file* 1 {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)})
        file-id        (:id file)
        page-id        (first (get-in file [:data :pages]))
        other-page-id  (uuid/next)
        shape-id       (uuid/next)
        other-shape-id (uuid/next)
        file           (-> (get-raw-file file-id)
                           (update-in [:data :pages] conj other-page-id)
                           (assoc-in [:data :pages-index]
                                     {page-id (make-page-with-shape page-id shape-id)
                                      other-page-id (make-page-with-shape other-page-id other-shape-id)}))]
    (db/tx-run! th/*system* #(bfc/update-file! % file))
    (th/db-delete! :file-migration {:file-id file-id :name migration-id})
    (let [stored (get-raw-file file-id)
          page   (get-in stored [:data :pages-index page-id])
          other  (get-in stored [:data :pages-index other-page-id])]
      {:file-id file-id :profile-id (:id profile)
       :page-id page-id :shape-id shape-id :pointer-id (pmap/get-id page)
       :other-page-id other-page-id :other-shape-id other-shape-id :other-pointer-id (pmap/get-id other)
       :revn (:revn stored) :vern (:vern stored)})))

(defn- with-shape-decodes
  [run]
  (let [decoded (atom #{})
        watch   (fn [decode]
                  (fn [& args]
                    (let [value (apply decode args)]
                      (when (cts/shape? value)
                        (swap! decoded conj (:id value)))
                      value)))]
    ;; ObjectsMap v2 uses Transit for individual shapes; v1 uses Fressian.
    (with-redefs [fres/decode (watch fres/decode)
                  transit/decode-str (watch transit/decode-str)]
      (run decoded))))

(defn- seed-legacy-fragment
  [file-id fragment-id]
  (let [row-key {:file-id file-id :id fragment-id :type "fragment"}
        page    (-> (th/db-get :file-data row-key) :data blob/decode
                    (update :objects legacy-omap/wrap))]
    (th/db-update! :file-data {:data (blob/encode page)} row-key)))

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

(t/deftest a-cold-fragment-decodes-a-shape-when-it-is-read
  (let [{:keys [file-id other-page-id other-shape-id]} (make-lazy-fixture)]
    (with-shape-decodes
      (fn [decoded]
        (let [page (get-in (get-raw-file file-id) [:data :pages-index other-page-id])]
          (t/is (not (pmap/loaded? page)))
          (fdata/with-pointers th/*system*
            (let [objects (:objects @page)]
              (t/is (omap/objects-map? objects))
              (t/is (empty? @decoded))
              (t/is (= other-shape-id (:id (get objects other-shape-id))))
              (t/is (contains? @decoded other-shape-id)))))))))

(t/deftest first-open-keeps-unedited-shapes-deferred
  (let [{:keys [file-id other-page-id other-shape-id other-pointer-id] :as fixture}
        (make-lazy-fixture)]
    (with-shape-decodes
      (fn [decoded]
        (let [{:keys [error result]} (open-file fixture)]
          (t/is (nil? error))
          (t/is (not (contains? @decoded other-shape-id)))
          (t/is (= other-pointer-id (pmap/get-id (get-in result [:data :pages-index other-page-id])))))))
    (let [stored (get-raw-file file-id)]
      (t/is (contains? (:migrations stored) migration-id))
      (t/is (= other-pointer-id (pmap/get-id (get-in stored [:data :pages-index other-page-id])))))))

(t/deftest first-open-replaces-only-the-fragment-with-a-missing-page-id
  (let [{:keys [file-id page-id shape-id pointer-id other-page-id other-pointer-id] :as fixture}
        (make-lazy-fixture)
        fragment-key {:file-id file-id :id pointer-id :type "fragment"}
        damaged      (-> (th/db-get :file-data fragment-key) :data blob/decode (dissoc :id))]
    (th/db-update! :file-data {:data (blob/encode damaged)} fragment-key)
    (t/is (nil? (:error (open-file fixture))))
    (let [stored (get-raw-file file-id)
          page   (get-in stored [:data :pages-index page-id])]
      (t/is (not= pointer-id (pmap/get-id page)))
      (t/is (= other-pointer-id (pmap/get-id (get-in stored [:data :pages-index other-page-id]))))
      (fdata/with-pointers th/*system*
        (t/is (= page-id (:id @page)))
        (t/is (= shape-id (get-in @page [:objects shape-id :id])))))))

(t/deftest first-save-validates-the-edited-page-without-decoding-other-shapes
  (let [{:keys [file-id page-id shape-id pointer-id other-page-id other-shape-id other-pointer-id] :as fixture}
        (make-lazy-fixture)]
    (with-shape-decodes
      (fn [decoded]
        (with-redefs [cf/flags (conj cf/flags :file-validation :file-schema-validation)]
          (let [{:keys [error]} (update-page fixture)]
            (t/is (nil? error))
            (t/is (contains? @decoded shape-id))
            (t/is (not (contains? @decoded other-shape-id)))))))
    (let [stored (get-raw-file file-id)
          page   (get-in stored [:data :pages-index page-id])]
      (t/is (contains? (:migrations stored) migration-id))
      (t/is (not= pointer-id (pmap/get-id page)))
      (t/is (= other-pointer-id (pmap/get-id (get-in stored [:data :pages-index other-page-id]))))
      (fdata/with-pointers th/*system*
        (t/is (= "Edited after recovery" (:name @page)))))))

(t/deftest first-open-keeps-a-lazy-legacy-fragment
  (let [{:keys [file-id other-page-id other-shape-id other-pointer-id] :as fixture}
        (make-lazy-fixture)]
    (seed-legacy-fragment file-id other-pointer-id)
    (with-shape-decodes
      (fn [decoded]
        (t/is (nil? (:error (open-file fixture))))
        (t/is (empty? @decoded))
        (let [page (get-in (get-raw-file file-id) [:data :pages-index other-page-id])]
          (t/is (= other-pointer-id (pmap/get-id page)))
          (fdata/with-pointers th/*system*
            (let [objects (:objects @page)]
              (t/is (legacy-omap/objects-map? objects))
              (t/is (= other-shape-id (:id (get objects other-shape-id))))
              (t/is (contains? @decoded other-shape-id)))))))))

(t/deftest first-save-does-not-reencode-an-unedited-legacy-fragment
  (let [{:keys [file-id page-id shape-id pointer-id other-page-id other-shape-id other-pointer-id] :as fixture}
        (make-lazy-fixture)]
    (seed-legacy-fragment file-id pointer-id)
    (seed-legacy-fragment file-id other-pointer-id)
    (with-shape-decodes
      (fn [decoded]
        (with-redefs [cf/flags (conj cf/flags :file-validation :file-schema-validation)]
          (t/is (nil? (:error (update-page fixture)))))
        (t/is (contains? @decoded shape-id))
        (t/is (not (contains? @decoded other-shape-id)))))
    (let [pages (get-in (get-raw-file file-id) [:data :pages-index])
          page  (get pages page-id)]
      (t/is (= other-pointer-id (pmap/get-id (get pages other-page-id))))
      (t/is (not= pointer-id (pmap/get-id page)))
      (fdata/with-pointers th/*system*
        (t/is (= "Edited after recovery" (:name @page)))
        (t/is (omap/objects-map? (:objects @page)))))))

(t/deftest inspecting-an-empty-page-placeholder-does-not-decode-healthy-shapes
  (let [{:keys [file-id page-id other-page-id] :as fixture} (make-lazy-fixture)
        data           (-> (:data (get-raw-file file-id))
                           (assoc :pages [page-id nil other-page-id])
                           (assoc-in [:pages-index nil] {:objects (omap/wrap {})}))
        repair         page-id-repair/repair
        during-inspect (atom nil)]
    (th/db-update! :file-data {:data (blob/encode data)}
                   {:file-id file-id :id file-id :type "main"})
    (with-shape-decodes
      (fn [decoded]
        (with-redefs [page-id-repair/repair
                      (fn [& args]
                        (let [before @decoded
                              result (apply repair args)]
                          (reset! during-inspect [before @decoded])
                          result))]
          (let [{:keys [error result]} (open-file fixture)]
            (t/is (nil? error))
            (t/is (= [#{} #{}] @during-inspect))
            (t/is (= [page-id other-page-id] (get-in result [:data :pages])))))))))

(t/deftest explicit-realization-still-decodes-shapes-during-a-pending-repair
  (let [{:keys [file-id other-page-id other-shape-id]} (make-lazy-fixture)]
    (with-shape-decodes
      (fn [decoded]
        (let [file    (bfc/get-file th/*system* file-id :realize? true)
              objects (get-in file [:data :pages-index other-page-id :objects])]
          (t/is (contains? @decoded other-shape-id))
          (t/is (not (omap/objects-map? objects)))
          (t/is (= other-shape-id (:id (get objects other-shape-id)))))))))

(t/deftest missing-migration-history-still-applies-the-general-migration-path
  (let [{:keys [file-id other-page-id other-shape-id]} (make-lazy-fixture)]
    (th/db-delete! :file-migration {:file-id file-id})
    (with-shape-decodes
      (fn [decoded]
        (let [file    (bfc/get-file th/*system* file-id :read-only? true)
              objects (get-in file [:data :pages-index other-page-id :objects])]
          (t/is (contains? @decoded other-shape-id))
          (t/is (not (omap/objects-map? objects)))
          (t/is (= other-shape-id (:id (get objects other-shape-id))))
          (t/is (contains? (:migrations file) "0040-repair-collapsed-layout-children"))
          (t/is (contains? (:migrations file) migration-id)))))))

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
