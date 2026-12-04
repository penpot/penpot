;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.file-pointer-snapshot-test
  "Snapshots share fragment rows with the live file (fdata/pointer-map),
  so file-gc must keep fragments referenced by any live snapshot."
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.migrations :as fmg]
   [app.common.time :as ct]
   [app.common.types.objects-map :as omap]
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
   [clojure.set :as set]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- update-file!
  [& {:keys [profile-id file-id changes changes-with-metadata revn features]
      :or {revn 0
           features cfeat/supported-features}}]
  (let [params (cond-> {::th/type :update-file
                        ::rpc/profile-id profile-id
                        :id file-id
                        :session-id (uuid/random)
                        :revn revn
                        :vern 0
                        :features features}
                 changes (assoc :changes changes)
                 changes-with-metadata (assoc :changes-with-metadata changes-with-metadata))
        out    (th/command! params)]
    (t/is (nil? (:error out)))
    (:result out)))

(defn- fragment-rows
  [file-id]
  (th/db-query :file-data {:file-id file-id :type "fragment"}))

(defn- live-fragment-ids
  [file-id]
  (into #{} (map :id) (filter #(nil? (:deleted-at %)) (fragment-rows file-id))))

(defn- add-rect-change
  [page-id shape-id]
  [{:type :add-obj
    :page-id page-id
    :id shape-id
    :parent-id uuid/zero
    :frame-id uuid/zero
    :components-v2 true
    :obj (cts/setup-shape {:id shape-id
                           :name "rect"
                           :frame-id uuid/zero
                           :parent-id uuid/zero
                           :type :rect})}])

(defn- add-rect-changes
  [page-id n]
  (mapv #(first (add-rect-change page-id %)) (repeatedly n uuid/random)))

(defn- page-pointer-ids
  [file-id & {:as opts}]
  (let [f (apply bfc/get-file th/*system* file-id (mapcat identity opts))]
    (into {} (map (fn [[pid p]] [pid (pmap/get-id p)]))
          (:pages-index (:data f)))))

(defn- fragment-objects
  [file-id fragment-id]
  (some-> (th/db-get :file-data {:file-id file-id
                                 :id fragment-id
                                 :type "fragment"})
          :data blob/decode :objects))

(defn- snapshots-by-revn
  [file-id revn]
  (th/db-exec! ["select id, label, revn from file_change
                  where file_id = ? and label is not null and revn = ?"
                file-id revn]))

(t/deftest legacy-pointers-load-and-save-220
  (let [profile (th/create-profile* 1)
        file (th/create-file* 1 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared false})
        file-id (:id file)
        current (bfc/get-file th/*system* file-id)
        page-id (first (get-in current [:data :pages]))
        pointer-ids (fdata/get-used-pointer-ids (:data current))
        legacy (fdata/process-pointers (:data current)
                                       #(pmap/create (pmap/get-id %) {}))
        snapshot (fsnap/create! th/*system* current {:profile-id (:id profile)})]
    ;; Legacy payloads and their fragment rows both predate fragment identity.
    (doseq [id pointer-ids]
      (th/db-update! :file-data {:metadata nil} {:file-id file-id :id id :type "fragment"}))
    (th/db-exec! ["UPDATE file_data SET data = ? WHERE file_id = ? AND id = ? AND type = 'main'"
                  (blob/encode legacy) file-id file-id])
    (th/db-exec! ["UPDATE file_data SET data = ? WHERE file_id = ? AND id = ? AND type = 'snapshot'"
                  (blob/encode legacy) file-id (:id snapshot)])
    (let [loaded (bfc/get-file th/*system* file-id)
          page (get-in loaded [:data :pages-index page-id])]
      (t/is (= pointer-ids (fdata/get-used-pointer-ids (:data loaded))))
      (t/is (= file-id (:file-id (meta page))))
      (t/is (map? (fdata/with-pointers th/*system* @page))))
    (let [loaded (fsnap/get-snapshot th/*system* file-id (:id snapshot))
          page (get-in loaded [:data :pages-index page-id])]
      (t/is (= file-id (:file-id (meta page))))
      (t/is (map? (fdata/with-pointers th/*system* @page))))
    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :changes (add-rect-change page-id (uuid/random)))
    (t/is (= 1 (:revn (bfc/get-file th/*system* file-id))))))

(defn- check-rejected-fragment-write
  [mutate-data code & [snapshot-code]]
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        rows    (fn []
                  (into #{} (map (juxt :id :type))
                        (th/db-query :file-data {:file-id file-id})))
        read-main (fn []
                    (seq (:data (bfc/get-file th/*system* file-id :migrate? false :decode? false))))
        before    (rows)
        main      (read-main)]
    (t/testing "writing the main file"
      (t/is (th/ex-of-code?
             (try
               (db/tx-run! th/*system*
                           (fn [cfg]
                             (let [file (bfc/get-file cfg file-id :lock-for-update? true :migrate? false)]
                               (bfc/update-file! cfg (mutate-data file)))))
               (catch clojure.lang.ExceptionInfo cause cause))
             code))
      (t/is (= main (read-main)))
      (t/is (= before (rows))))
    (t/testing "writing a snapshot"
      (t/is (th/ex-of-code?
             (try
               (db/tx-run! th/*system*
                           (fn [cfg]
                             (let [file (bfc/get-file cfg file-id :lock-for-update? true :migrate? false)]
                               (fsnap/create! cfg (mutate-data file) {:profile-id (:id profile)}))))
               (catch clojure.lang.ExceptionInfo cause cause))
             (or snapshot-code code)))
      (t/is (empty? (th/db-query :file-change {:file-id file-id})))
      (t/is (= before (rows))))))

(t/deftest writers-reject-a-pointer-owned-by-another-file
  (check-rejected-fragment-write
   (fn [file]
     (assoc-in file [:data :components] (pmap/create (uuid/next) {:file-id (uuid/next)})))
   :foreign-file-fragment))

(t/deftest writers-reject-a-pointer-without-an-owner
  (check-rejected-fragment-write
   #(assoc-in % [:data :components] (pmap/create (uuid/next) {}))
   :pointer-without-file-id))

(t/deftest writers-reject-a-published-page-pointer-in-components
  (check-rejected-fragment-write
   (fn [file]
     (let [page-id (first (get-in file [:data :pages]))]
       (assoc-in file [:data :components] (get-in file [:data :pages-index page-id]))))
   :fragment-identity-mismatch))

(t/deftest writers-reject-a-published-pointer-at-a-different-page-id
  (check-rejected-fragment-write
   (fn [file]
     (let [page-id (first (get-in file [:data :pages]))]
       (assoc-in file [:data :pages-index (uuid/next)] (get-in file [:data :pages-index page-id]))))
   :fragment-identity-mismatch))

(t/deftest writers-reject-pointer-metadata-that-disagrees-with-the-published-row
  (check-rejected-fragment-write
   (fn [file]
     (let [page-id (first (get-in file [:data :pages]))
           path    [:data :pages-index page-id]
           pointer (get-in file path)]
       (assoc-in file path (pmap/create (pmap/get-id pointer)
                                        (assoc (meta pointer) :page-id (uuid/next))))))
   :fragment-identity-mismatch))

(t/deftest writers-reject-a-local-pointer-in-an-invalid-position
  (check-rejected-fragment-write
   (fn [file]
     (let [page-id (first (get-in file [:data :pages]))]
       (assoc-in file [:data :colors] (get-in file [:data :pages-index page-id]))))
   :invalid-fragment-position))

(t/deftest writers-reject-a-pointer-nested-outside-the-supported-positions
  (check-rejected-fragment-write
   (fn [file]
     (let [page-id (first (get-in file [:data :pages]))]
       (assoc-in file [:data :options :nested] (get-in file [:data :pages-index page-id]))))
   :invalid-fragment-position))

(t/deftest writers-reject-a-new-clean-pointer-with-no-fragment-row
  (check-rejected-fragment-write
   #(assoc-in % [:data :components] (pmap/create (uuid/next) {:file-id (:id %)}))
   :fragment-not-found))

(t/deftest writers-reject-a-clean-pointer-to-a-non-fragment-row
  (check-rejected-fragment-write
   #(assoc-in % [:data :components] (pmap/create (:id %) {:file-id (:id %)}))
   :fragment-not-found))

(t/deftest writers-reject-a-clean-pointer-to-a-marked-fragment
  (let [profile  (th/create-profile* 1)
        file-id  (:id (th/create-file* 1 {:profile-id (:id profile)
                                          :project-id (:default-project-id profile)}))
        fragment (uuid/next)]
    (th/db-insert! :file-data {:file-id file-id :id fragment :type "fragment"
                               :backend "db" :data (blob/encode {})
                               :deleted-at (ct/in-future {:days 1})})
    (let [attempt (fn [write]
                    (try
                      (db/tx-run! th/*system*
                                  (fn [cfg]
                                    (let [file (bfc/get-file cfg file-id :lock-for-update? true :migrate? false)]
                                      (write cfg (assoc-in file [:data :components]
                                                           (pmap/create fragment {:file-id file-id}))))))
                      (catch clojure.lang.ExceptionInfo cause cause)))]
      (t/is (th/ex-of-code? (attempt bfc/update-file!) :fragment-not-found))
      (t/is (th/ex-of-code?
             (attempt #(fsnap/create! %1 %2 {:profile-id (:id profile)}))
             :fragment-not-found))
      (t/is (nil? (get-in (bfc/get-file th/*system* file-id :migrate? false) [:data :components])))
      (t/is (empty? (th/db-query :file-change {:file-id file-id}))))))

(t/deftest writers-reject-a-new-fragment-without-content
  (check-rejected-fragment-write
   (fn [file]
     (binding [pmap/*metadata* {:file-id (:id file)}]
       (assoc-in file [:data :components] (pmap/wrap nil))))
   :invalid-fragment-payload
   :modified-fragment-reference))

(t/deftest writers-reject-nil-page-content-before-wrapping-objects
  (check-rejected-fragment-write
   (fn [file]
     (let [page-id (first (get-in file [:data :pages]))]
       (binding [pmap/*metadata* {:file-id (:id file)}]
         (assoc-in file [:data :pages-index page-id] (pmap/wrap nil)))))
   :invalid-fragment-payload
   :modified-fragment-reference))

(t/deftest writer-persists-an-empty-components-map-and-snapshot-reuses-it
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [file       (bfc/get-file cfg file-id :lock-for-update? true :migrate? false)
                        components (with-meta {} {:kind :page :page-id (uuid/next)
                                                  :file-id (uuid/next)})]
                    (bfc/update-file! cfg (assoc-in file [:data :components] components)))))
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [file     (bfc/get-file cfg file-id :lock-for-update? true :migrate? false)
                        pointer  (get-in file [:data :components])
                        snapshot (fsnap/create! cfg file {:profile-id (:id profile)})
                        stored   (fsnap/get-snapshot cfg file-id (:id snapshot))]
                    (t/is (pmap/pointer-map? pointer))
                    (t/is (= {:file-id file-id :kind :components}
                             (select-keys (meta pointer) [:file-id :kind :page-id])))
                    (t/is (= {:kind "components"}
                             (-> (th/db-get :file-data {:file-id file-id :id (pmap/get-id pointer)})
                                 :metadata
                                 db/decode-json-pgobject)))
                    (t/is (= (pmap/get-id pointer)
                             (pmap/get-id (get-in stored [:data :components]))))
                    (t/is (= {} (fdata/load-pointer cfg file-id (pmap/get-id pointer)))))))))

(t/deftest snapshot-rejects-modified-content-with-an-already-published-fragment-id
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        page-id (first (get-in (bfc/get-file th/*system* file-id) [:data :pages]))
        path    [:data :pages-index page-id]
        pointer (db/tx-run! th/*system*
                            (fn [cfg]
                              (fdata/with-pointers cfg
                                (let [file    (bfc/get-file cfg file-id :lock-for-update? true :migrate? false)
                                      pointer (assoc (get-in file path) :name "Published page")]
                                  (bfc/update-file! cfg (assoc-in file path pointer))
                                  pointer))))
        id      (pmap/get-id pointer)
        edit    (assoc pointer :name "Edited only in memory")
        where   {:file-id file-id :id id :type "fragment"}
        bytes   #(vec (:data (th/db-get :file-data where)))
        before  (bytes)
        _       (t/is (= "Published page" (:name (blob/decode (byte-array before)))))
        _       (t/is (pmap/modified? edit))
        _       (t/is (= id (pmap/get-id edit)))
        result  (try
                  (db/tx-run! th/*system*
                              (fn [cfg]
                                (let [file (bfc/get-file cfg file-id :lock-for-update? true :migrate? false)]
                                  (t/is (= id (pmap/get-id (get-in file path))))
                                  (fsnap/create! cfg (assoc-in file path edit) {:profile-id (:id profile)}))))
                  (catch clojure.lang.ExceptionInfo cause cause))]
    (t/is (th/ex-of-code? result :modified-fragment-reference))
    (when (map? result)
      ;; If publication succeeds, compare with what the caller submitted.
      (let [snapshot (fsnap/get-snapshot th/*system* file-id (:id result))
            page     (get-in (fdata/realize th/*system* snapshot) path)]
        (t/is (= (:name edit) (:name page)))))
    (t/is (= before (bytes)))
    (t/is (empty? (th/db-query :file-change {:file-id file-id})))
    (t/is (empty? (th/db-query :file-data {:file-id file-id :type "snapshot"})))

    (t/testing "a fresh reference can reuse the fragment without loading its body"
      (with-redefs [fdata/load-pointer (fn [& _] (throw (ex-info "Unexpected fragment load" {})))]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (let [file     (bfc/get-file cfg file-id :lock-for-update? true :migrate? false)
                            clean    (get-in file path)
                            snapshot (fsnap/create! cfg file {:profile-id (:id profile)})
                            stored   (fsnap/get-snapshot cfg file-id (:id snapshot))]
                        (t/is (not (pmap/modified? clean)))
                        (t/is (not (pmap/loaded? clean)))
                        (t/is (= id (pmap/get-id (get-in stored path)))))))))))

(t/deftest editing-a-legacy-fragment-adds-identity-without-changing-the-new-id
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        data    (:data (bfc/get-file th/*system* file-id))
        page-id (first (:pages data))
        path    [:data :pages-index page-id]
        old-id  (pmap/get-id (get-in data [:pages-index page-id]))
        edit-id (uuid/next)]
    (th/db-update! :file-data {:metadata nil} {:file-id file-id :id old-id})
    (db/tx-run! th/*system*
                (fn [cfg]
                  (fdata/with-tracked-pointers cfg
                    (let [file    (bfc/get-file cfg file-id :lock-for-update? true)
                          pointer (pmap/create old-id {:file-id file-id})
                          edited  (with-redefs [uuid/next (constantly edit-id)]
                                    (assoc pointer :name "Renamed"))]
                      (bfc/update-file! cfg (assoc-in file path edited))))))
    (let [current (get-in (bfc/get-file th/*system* file-id) path)]
      (t/is (= edit-id (pmap/get-id current)))
      (t/is (= {:kind :page :page-id page-id :file-id file-id}
               (select-keys (meta current) [:kind :page-id :file-id])))
      (t/is (= {:kind "page" :page-id (str page-id)}
               (-> (th/db-get :file-data {:file-id file-id :id edit-id})
                   :metadata db/decode-json-pgobject)))
      (t/is (nil? (:metadata (th/db-get :file-data {:file-id file-id :id old-id})))))))

(t/deftest writers-do-not-treat-pointer-metadata-as-legacy-row-identity
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        data    (:data (bfc/get-file th/*system* file-id))
        page-id (first (:pages data))
        id      (pmap/get-id (get-in data [:pages-index page-id]))
        where   {:file-id file-id :id id}
        pointer (pmap/create id {:file-id file-id :kind :page :page-id (uuid/next)})]
    ;; An older writer can copy stale pointer metadata and leave the row untagged.
    (th/db-update! :file-data {:metadata nil} where)
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [file (-> (bfc/get-file cfg file-id :lock-for-update? true)
                                 (assoc-in [:data :pages-index page-id] pointer))]
                    (bfc/update-file! cfg file)
                    (fsnap/create! cfg file {:profile-id (:id profile)}))))
    (t/is (nil? (:metadata (th/db-get :file-data where))))
    (t/is (= id (get (page-pointer-ids file-id) page-id)))
    (t/is (= 1 (count (th/db-query :file-change {:file-id file-id}))))))

(t/deftest duplicate-file-writes-own-fragments
  (let [profile (th/create-profile* 1)
        source  (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        out     (th/command! {::th/type :duplicate-file
                              ::rpc/profile-id (:id profile)
                              :file-id (:id source)})
        file-id (get-in out [:result :id])
        data    (:data (bfc/get-file th/*system* file-id :migrate? false))
        pointer (get-in data [:pages-index (first (:pages data))])]
    (t/is (nil? (:error out)))
    (t/is (not= (:id source) file-id))
    (t/is (pmap/pointer-map? pointer))
    (t/is (= {:file-id file-id :kind :page :page-id (first (:pages data))}
             (select-keys (meta pointer) [:file-id :kind :page-id])))
    (t/is (= {:kind "page" :page-id (str (first (:pages data)))}
             (-> (th/db-get :file-data {:file-id file-id :id (pmap/get-id pointer)})
                 :metadata db/decode-json-pgobject)))
    (t/is (= #{(pmap/get-id pointer)} (live-fragment-ids file-id)))
    (t/is (not (contains? (live-fragment-ids (:id source)) (pmap/get-id pointer))))))

(t/deftest snapshot-shares-fragments-without-duplicates
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        before  (live-fragment-ids file-id)]
    (t/is (pos? (count before)))

    (let [f0       (bfc/get-file th/*system* file-id)
          snapshot (fsnap/create! th/*system* f0 {:profile-id (:id profile)})
          after    (live-fragment-ids file-id)]
      ;; No new fragment rows: the snapshot reuses the live ones.
      (t/is (= before after))
      (t/is (some? (:id snapshot)))

      ;; Snapshot pointers are a subset of the live pointers.
      (let [main-ids (fdata/get-used-pointer-ids (:data f0))
            snap     (fsnap/get-snapshot th/*system* file-id (:id snapshot))
            snap-ids (fdata/get-used-pointer-ids (:data snap))]
        (t/is (pos? (count snap-ids)))
        (t/is (every? #(contains? main-ids %) snap-ids))))))

(t/deftest gc-keeps-fragments-referenced-by-live-snapshot
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        f0      (bfc/get-file th/*system* file-id)
        page-id (first (:pages (:data f0)))
        snap    (fsnap/create! th/*system* f0 {:profile-id (:id profile)})
        old-ids (fdata/get-used-pointer-ids (:data f0))]

    ;; Modify the page: its fragment id changes, the old row is now only
    ;; referenced by the snapshot.
    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes (add-rect-change page-id (uuid/random)))

    (let [f1      (bfc/get-file th/*system* file-id)
          new-ids (fdata/get-used-pointer-ids (:data f1))
          orphan  (first (remove #(contains? new-ids %) old-ids))]
      (t/is (some? orphan))

      (t/is (true? (th/run-task! :file-gc {:file-id file-id})))

      ;; The old fragment is still alive because the snapshot needs it.
      (let [rows (fragment-rows file-id)
            row  (first (filter #(= orphan (:id %)) rows))]
        (t/is (some? row))
        (t/is (nil? (:deleted-at row))))

      ;; The snapshot still restores the pre-change content.
      (let [snap-data (:data (fsnap/get-snapshot th/*system* file-id (:id snap)))
            snap-ids  (fdata/get-used-pointer-ids snap-data)]
        (t/is (contains? snap-ids orphan))))))

(t/deftest snapshot-release-frees-fragments
  ;; Full pin-release lifecycle through the real paths: the replaced
  ;; fragment stays alive while the snapshot exists, and the next
  ;; file-gc after deleting + purging the snapshot marks it.
  ;; Note: every update takes an automatic snapshot, so besides the
  ;; manual one there is also an automatic snapshot of the same state;
  ;; the release phase deletes all of them.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        f0      (bfc/get-file th/*system* file-id)
        page-id (first (:pages (:data f0)))]

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes (add-rect-change page-id (uuid/random)))

    (let [f1   (bfc/get-file th/*system* file-id)
          snap (fsnap/create! th/*system* f1 {:profile-id (:id profile)})]
      (t/is (uuid? (:id snap)))

      (update-file! :profile-id (:id profile)
                    :file-id file-id
                    :revn 1
                    :changes (add-rect-change page-id (uuid/random)))

      (let [f2      (bfc/get-file th/*system* file-id)
            new-ids (fdata/get-used-pointer-ids (:data f2))
            old-ids (fdata/get-used-pointer-ids (:data f1))
            orphan  (first (remove #(contains? new-ids %) old-ids))]
        (t/is (some? orphan))

        (t/is (true? (th/run-task! :file-gc {:file-id file-id})))
        (t/is (nil? (:deleted-at (first (filter #(= orphan (:id %))
                                                (fragment-rows file-id))))))

        ;; Every update takes an automatic snapshot and each of them may
        ;; share the orphan, so release all of them through the real
        ;; path: delete! submits a :delete-object job per snapshot that
        ;; marks both its file_change and its file_data rows as deleted.
        (doseq [{:keys [id]} (filter #(some? (:label %))
                                     (th/db-query :file-change {:file-id file-id}))]
          (fsnap/delete! th/*system* {:id id
                                      :file-id file-id
                                      :deleted-at (ct/minus (ct/now) {:hours 1})}))
        (th/run-pending-jobs)
        (t/is (pos? (:processed (th/run-task! :objects-gc {}))))

        (t/is (true? (th/run-task! :file-gc {:file-id file-id})))
        (let [row (first (filter #(= orphan (:id %)) (fragment-rows file-id)))]
          (t/is (some? row))
          (t/is (some? (:deleted-at row))))))))

(t/deftest file-gc-is-idempotent-on-unchanged-file
  ;; A file-gc pass over an unchanged file must not create fragment
  ;; rows nor mark any: unchanged pages keep their ids.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        before  (live-fragment-ids file-id)]
    (t/is (pos? (count before)))
    (t/is (true? (th/run-task! :file-gc {:file-id file-id})))
    (let [after-first (live-fragment-ids file-id)]
      (t/is (= before after-first))
      (t/is (true? (th/run-task! :file-gc {:file-id file-id})))
      (t/is (= after-first (live-fragment-ids file-id)))
      (t/is (every? #(nil? (:deleted-at %)) (fragment-rows file-id))))))

(t/deftest gc-marks-fragments-without-live-reference
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        f0      (bfc/get-file th/*system* file-id)
        page-id (first (:pages (:data f0)))
        old-ids (fdata/get-used-pointer-ids (:data f0))]

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes (add-rect-change page-id (uuid/random)))

    (let [f1      (bfc/get-file th/*system* file-id)
          new-ids (fdata/get-used-pointer-ids (:data f1))
          orphan  (first (remove #(contains? new-ids %) old-ids))]
      (t/is (some? orphan))
      ;; The update above may have left an automatic snapshot sharing the
      ;; replaced fragment; drop snapshot rows first so the fragment is
      ;; really unreferenced (same cleanup the rpc-file-test fragment
      ;; test performs before asserting GC marking).
      (th/db-delete! :file-change {:file-id file-id})
      (th/db-delete! :file-data {:file-id file-id :type "snapshot"})
      (t/is (true? (th/run-task! :file-gc {:file-id file-id})))
      (let [row (first (filter #(= orphan (:id %)) (fragment-rows file-id)))]
        (t/is (some? row))
        (t/is (some? (:deleted-at row)))))))

(t/deftest pointer-context-contract
  ;; The invariant the whole backend relies on: a pointer can only be
  ;; derefed while a loader is bound; `with-pointers` binds it, and the
  ;; loader takes the file from the pointer's own metadata.
  (let [file-id (uuid/next)
        pointer (pmap/create (uuid/next) {:file-id file-id})]
    (t/is (thrown? UnsupportedOperationException (deref pointer)))
    (fdata/with-pointers th/*system*
      (try
        (deref pointer)
        (t/is false "expected a fragment-not-found error")
        (catch clojure.lang.ExceptionInfo cause
          (t/is (= :fragment-not-found (:code (ex-data cause)))))))
    (t/testing "a pointer without :file-id fails before asking the loader"
      (let [pointer (pmap/create (uuid/next) {})]
        (fdata/with-pointers th/*system*
          (try
            (deref pointer)
            (t/is false "expected a pointer-without-file-id error")
            (catch clojure.lang.ExceptionInfo cause
              (t/is (= :pointer-without-file-id (:code (ex-data cause)))))))))))

(t/deftest restore-returns-snapshot-content
  ;; Snapshot, modify the page so the old fragment is snapshot-only,
  ;; restore, and compare fully resolved content with the snapshot.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        f0      (bfc/get-file th/*system* file-id)
        snap    (fsnap/create! th/*system* f0 {:profile-id (:id profile)})]

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes (add-rect-change
                            (first (:pages (:data f0)))
                            (uuid/random)))

    (db/tx-run! th/*system*
                (fn [cfg] (fsnap/restore! cfg file-id (:id snap))))

    (let [snap-data (:data (fsnap/get-snapshot th/*system* file-id (:id snap)))
          snap-content (:data (fdata/realize th/*system*
                                             {:id file-id :data snap-data}))
          live-content (:data (bfc/get-file th/*system* file-id
                                            :realize? true))]
      (t/is (= snap-content live-content)))))

(t/deftest restore-materializes-pointers-when-feature-disabled-220
  (let [profile (th/create-profile* 1)
        file (th/create-file* 1 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)})
        file-id (:id file)
        original (bfc/get-file th/*system* file-id)
        snapshot (fsnap/create! th/*system* original {:profile-id (:id profile)})
        expected (:data (fdata/realize-pointers th/*system* original))]
    (t/is (seq (fdata/get-used-pointer-ids (:data original))))
    (th/db-exec! ["UPDATE team SET features = array_remove(array_remove(features, 'fdata/pointer-map'), 'storage/pointer-map') WHERE id = (SELECT p.team_id FROM project p JOIN file f ON f.project_id = p.id WHERE f.id = ?)" file-id])
    (binding [cf/flags (disj cf/flags :feature-fdata-pointer-map)]
      (with-redefs [cfeat/get-enabled-features (constantly #{})]
        (db/tx-run! th/*system* #(fsnap/restore! % file-id (:id snapshot)))))
    (let [restored (bfc/get-file th/*system* file-id :migrate? false)]
      (t/is (empty? (fdata/get-used-pointer-ids (:data restored))))
      (t/is (not (contains? (:features restored) "fdata/pointer-map")))
      (t/is (= expected (:data restored))))
    (t/is (seq (fdata/get-used-pointer-ids
                (:data (fsnap/get-snapshot th/*system* file-id (:id snapshot))))))))

(t/deftest restore-keeps-pointers-when-feature-enabled-220
  (let [profile (th/create-profile* 1)
        file (th/create-file* 1 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)})
        file-id (:id file)
        original (bfc/get-file th/*system* file-id)
        snapshot (fsnap/create! th/*system* original {:profile-id (:id profile)})
        pointer-ids (fdata/get-used-pointer-ids (:data original))]
    (t/is (seq pointer-ids))
    (binding [cf/flags (conj cf/flags :feature-fdata-pointer-map)]
      (with-redefs [cfeat/get-enabled-features (constantly #{"fdata/pointer-map"})]
        (db/tx-run! th/*system* #(fsnap/restore! % file-id (:id snapshot)))))
    (let [restored (bfc/get-file th/*system* file-id :migrate? false)]
      (t/is (= pointer-ids (fdata/get-used-pointer-ids (:data restored))))
      (t/is (contains? (:features restored) "fdata/pointer-map")))))

(t/deftest restore-keeps-pointers-when-team-feature-enabled-220
  (let [profile (th/create-profile* 1)
        file (th/create-file* 1 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)})
        file-id (:id file)
        original (bfc/get-file th/*system* file-id)
        snapshot (fsnap/create! th/*system* original {:profile-id (:id profile)})
        pointer-ids (fdata/get-used-pointer-ids (:data original))]
    (t/is (seq pointer-ids))
    (th/db-exec! ["UPDATE team SET features = array_append(array_remove(features, 'fdata/pointer-map'), 'fdata/pointer-map') WHERE id = (SELECT p.team_id FROM project p JOIN file f ON f.project_id = p.id WHERE f.id = ?)" file-id])
    (binding [cf/flags (disj cf/flags :feature-fdata-pointer-map)]
      (with-redefs [cfeat/get-enabled-features (constantly #{})]
        (db/tx-run! th/*system* #(fsnap/restore! % file-id (:id snapshot)))))
    (t/is (= pointer-ids
             (fdata/get-used-pointer-ids (:data (bfc/get-file th/*system* file-id :migrate? false)))))))

(t/deftest restore-with-missing-fragment-rolls-back-220
  (let [profile (th/create-profile* 1)
        file (th/create-file* 1 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)})
        file-id (:id file)
        original (bfc/get-file th/*system* file-id)
        snapshot (fsnap/create! th/*system* original {:profile-id (:id profile)})
        fragment-id (first (fdata/get-used-pointer-ids (:data original)))]
    (t/is (some? fragment-id))
    (th/db-exec! ["UPDATE team SET features = array_remove(array_remove(features, 'fdata/pointer-map'), 'storage/pointer-map') WHERE id = (SELECT p.team_id FROM project p JOIN file f ON f.project_id = p.id WHERE f.id = ?)" file-id])
    (th/db-delete! :file-data {:file-id file-id :id fragment-id :type "fragment"})
    (binding [cf/flags (disj cf/flags :feature-fdata-pointer-map)]
      (with-redefs [cfeat/get-enabled-features (constantly #{})]
        (t/is (thrown? clojure.lang.ExceptionInfo
                       (db/tx-run! th/*system* #(fsnap/restore! % file-id (:id snapshot)))))))
    (let [current (bfc/get-file th/*system* file-id :migrate? false)]
      (t/is (= (:revn original) (:revn current)))
      (t/is (= (fdata/get-used-pointer-ids (:data original))
               (fdata/get-used-pointer-ids (:data current)))))))

(def ^:private stroke-token-migration
  "0031-migrate-stroke-width-token-attr")

(defn- create-user-snapshot
  [profile-id file-id]
  (let [out (th/command! {::th/type :create-file-snapshot
                          ::rpc/profile-id profile-id
                          :file-id file-id
                          :label "Before restore"})]
    (t/is (nil? (:error out)))
    (get-in out [:result :id])))

(defn- prepare-stroke-token-migration
  [profile-id file-id]
  (let [page-id  (first (get-in (bfc/get-file th/*system* file-id) [:data :pages]))
        shape-id (uuid/next)
        change   (-> (first (add-rect-change page-id shape-id))
                     (update :obj assoc :applied-tokens {:stroke-width "token"}))]
    (update-file! :profile-id profile-id :file-id file-id :changes [change])
    (th/db-delete! :file-migration {:file-id file-id :name stroke-token-migration})
    (let [file (bfc/get-file th/*system* file-id :migrate? false :realize? true)]
      (t/is (fmg/need-migration? file))
      (t/is (= {:stroke-width "token"}
               (get-in file [:data :pages-index page-id :objects shape-id :applied-tokens])))
      {:page-id page-id :shape-id shape-id :revn (:revn file)})))

(defn- get-snapshot-stroke-tokens
  [file-id snapshot-id page-id shape-id]
  (let [snapshot (fsnap/get-snapshot th/*system* file-id snapshot-id)]
    (t/is (contains? (:migrations snapshot) stroke-token-migration))
    (get-in (fdata/realize th/*system* snapshot)
            [:data :pages-index page-id :objects shape-id :applied-tokens])))

(t/deftest user-snapshot-keeps-content-from-a-migration-that-rewrites-a-page
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        {:keys [page-id shape-id]} (prepare-stroke-token-migration (:id profile) file-id)
        old-id  (get (page-pointer-ids file-id :migrate? false) page-id)
        snap-id (create-user-snapshot (:id profile) file-id)
        new-id  (get (page-pointer-ids file-id :migrate? false) page-id)
        tokens  (get-snapshot-stroke-tokens file-id snap-id page-id shape-id)]
    (t/is (uuid? new-id))
    (t/is (not= old-id new-id))
    (t/is (= tokens (get-in (fragment-objects file-id new-id) [shape-id :applied-tokens])))
    (t/is (= "token" (:stroke-width-top tokens)))
    (t/is (not (contains? tokens :stroke-width)))))

(t/deftest restore-backup-keeps-content-from-a-migration-that-rewrites-a-page
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        target  (create-user-snapshot (:id profile) file-id)
        {:keys [page-id shape-id revn]} (prepare-stroke-token-migration (:id profile) file-id)
        out     (th/command! {::th/type :restore-file-snapshot
                              ::rpc/profile-id (:id profile)
                              :file-id file-id
                              :id target})
        [backup :as backups] (snapshots-by-revn file-id revn)
        tokens  (get-snapshot-stroke-tokens file-id (:id backup) page-id shape-id)
        live    (bfc/get-file th/*system* file-id :migrate? false :realize? true)]
    (t/is (nil? (:error out)))
    (t/is (= 1 (count backups)))
    (t/is (= "token" (:stroke-width-top tokens)))
    (t/is (not (contains? tokens :stroke-width)))
    (t/is (nil? (get-in live [:data :pages-index page-id :objects shape-id])))))

(t/deftest migrating-save-keeps-snapshot-on-pre-save-content
  ;; A save that triggers a file migration must attach the automatic
  ;; snapshot before migrating. Otherwise the migration gives the page
  ;; pointer a fresh id and `modified?`, the save's change `assoc`s on
  ;; that same pointer (which then keeps its id) and the snapshot ends
  ;; up naming the fragment the save writes with the post-save content.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        page-a  (uuid/random)
        page-b  (uuid/random)
        shape-1 (uuid/random)
        shape-2 (uuid/random)]

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes [{:type :add-page :name "a" :id page-a}
                            {:type :add-page :name "b" :id page-b}])

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 1
                  :changes (add-rect-change page-a shape-1))

    ;; Force a pending migration on the next save: drop one applied
    ;; migration row so `need-migration?` is true again.
    (th/db-delete! :file-migration {:file-id file-id
                                    :name "0031-migrate-stroke-width-token-attr"})

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 2
                  :changes (add-rect-change page-a shape-2))

    (let [snapshot  (first (snapshots-by-revn file-id 2))
          snap-data (:data (fsnap/get-snapshot th/*system* file-id (:id snapshot)))
          snap-id   (pmap/get-id (get-in snap-data [:pages-index page-a]))
          main-id   (pmap/get-id (get-in (:data (bfc/get-file th/*system* file-id))
                                         [:pages-index page-a]))
          snap-objs (:objects (blob/decode
                               (:data (th/db-get :file-data {:file-id file-id
                                                             :id snap-id
                                                             :type "fragment"}))))]

      (t/is (uuid? (:id snapshot)))
      ;; The snapshot must not share the fragment the save rewrites.
      (t/is (not= snap-id main-id))
      (t/is (contains? snap-objs shape-1))
      (t/is (not (contains? snap-objs shape-2)))

      ;; Restoring it gives the pre-save page on a fully migrated file.
      (let [out      (th/command! {::th/type :restore-file-snapshot
                                   ::rpc/profile-id (:id profile)
                                   :file-id file-id
                                   :id (:id snapshot)})
            restored (bfc/get-file th/*system* file-id :realize? true)
            objects  (get-in restored [:data :pages-index page-a :objects])]
        (t/is (nil? (:error out)))
        (t/is (contains? objects shape-1))
        (t/is (not (contains? objects shape-2)))
        (t/is (not (fmg/need-migration? restored)))))))

(t/deftest offload-keeps-fragment-semantics
  ;; Every file_data row (main, snapshot, fragments) moves to storage
  ;; without changing ids, and reads keep working.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        f0      (bfc/get-file th/*system* file-id)
        snap    (fsnap/create! th/*system* f0 {:profile-id (:id profile)})
        _       (update-file! :profile-id (:id profile)
                              :file-id file-id
                              :revn 0
                              :changes (add-rect-change
                                        (first (:pages (:data f0)))
                                        (uuid/random)))
        before  (into {} (map (juxt :id identity))
                      (th/db-query :file-data {:file-id file-id}))
        ;; Snapshot rows are born with a future deleted-at (they expire),
        ;; and offload only moves rows with deleted-at IS NULL.
        live-before (into {} (filter (comp nil? :deleted-at val)) before)
        main-before (fdata/get-used-pointer-ids
                     (:data (bfc/get-file th/*system* file-id)))]
    (t/is (pos? (count before)))
    (t/is (every? #(= "db" (:backend %)) (vals before)))

    (let [result (th/run-task! :offload-file-data {:file-id file-id})]
      (t/is (zero? (:skipped result)))
      (t/is (= (count live-before) (:offloaded result))))

    (let [after (into {} (map (juxt :id identity))
                      (th/db-query :file-data {:file-id file-id}))
          live-after (into {} (filter (comp nil? :deleted-at val)) after)]
      (t/is (= (set (keys live-before)) (set (keys live-after))))
      (t/is (every? #(= "storage" (:backend %)) (vals live-after)))
      ;; Same pointers after the move, and the shared snapshot loads.
      (t/is (= main-before
               (fdata/get-used-pointer-ids
                (:data (bfc/get-file th/*system* file-id)))))
      (t/is (some? (:data (fsnap/get-snapshot th/*system* file-id (:id snap))))))))

(t/deftest gc-reattaches-unchanged-pages-and-marks-orphan
  ;; No-churn boundary when content changes: modify exactly one page of
  ;; a two-page file and run file-gc. Unmodified pages must keep their
  ;; fragment ids (reattach), the replaced fragment must be marked, a
  ;; follow-up objects-gc must purge only that row, and the live file
  ;; must still resolve fully.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        f0      (bfc/get-file th/*system* file-id)
        page-1  (first (:pages (:data f0)))
        page-2  (uuid/next)
        shape-2 (uuid/random)]
    ;; Second page so "unchanged" has a witness.
    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes [{:type :add-page
                             :name "second"
                             :id page-2}
                            {:type :add-obj
                             :page-id page-2
                             :id shape-2
                             :parent-id uuid/zero
                             :frame-id uuid/zero
                             :components-v2 true
                             :obj (cts/setup-shape
                                   {:id shape-2
                                    :name "rect"
                                    :frame-id uuid/zero
                                    :parent-id uuid/zero
                                    :type :rect})}])
    (let [f1        (bfc/get-file th/*system* file-id)
          pages-1   (:pages-index (:data f1))
          id-1-before (pmap/get-id (get pages-1 page-1))
          id-2-before (pmap/get-id (get pages-1 page-2))]
      (t/is (some? id-1-before))
      (t/is (some? id-2-before))
      (t/is (not= id-1-before id-2-before))
      ;; Modify exactly page-1.
      (update-file! :profile-id (:id profile)
                    :file-id file-id
                    :revn 1
                    :changes (add-rect-change page-1 (uuid/random)))
      (let [f2          (bfc/get-file th/*system* file-id)
            pages-2     (:pages-index (:data f2))
            id-1-after  (pmap/get-id (get pages-2 page-1))
            id-2-after  (pmap/get-id (get pages-2 page-2))
            orphan      id-1-before]
        (t/is (not= id-1-before id-1-after))
        (t/is (= id-2-before id-2-after))
        ;; Updates take automatic snapshots that would pin the orphan;
        ;; drop them so it is really unreferenced (same cleanup the
        ;; gc-marks test performs before asserting marking).
        (th/db-delete! :file-change {:file-id file-id})
        (th/db-delete! :file-data {:file-id file-id :type "snapshot"})
        (t/is (true? (th/run-task! :file-gc {:file-id file-id})))
        ;; Unchanged page kept its id through the pass.
        (let [f3     (bfc/get-file th/*system* file-id)
              pages-3 (:pages-index (:data f3))]
          (t/is (= id-2-after (pmap/get-id (get pages-3 page-2)))))
        ;; Orphan marked, nothing else touched.
        (let [rows   (fragment-rows file-id)
              marked (filter #(some? (:deleted-at %)) rows)]
          (t/is (= 1 (count marked)))
          (t/is (= orphan (:id (first marked)))))
        ;; objects-gc purges exactly the orphan row.
        (t/is (pos? (:processed (th/run-task! :objects-gc {}))))
        (let [rows (fragment-rows file-id)]
          (t/is (nil? (some #(= orphan (:id %)) rows)))
          (t/is (= #{id-1-after id-2-after} (live-fragment-ids file-id))))
        ;; Live file still resolves fully.
        (let [live (:data (bfc/get-file th/*system* file-id :realize? true))]
          (t/is (empty? (fdata/get-used-pointer-ids live))))))))

(t/deftest snapshot-preview-resolves-after-offload
  ;; The preview path must resolve fragments that now live in the
  ;; storage backend, not just in db.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        f0      (bfc/get-file th/*system* file-id)
        snap    (fsnap/create! th/*system* f0 {:profile-id (:id profile)})]
    (t/is (uuid? (:id snap)))
    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes (add-rect-change
                            (first (:pages (:data f0)))
                            (uuid/random)))
    (let [result (th/run-task! :offload-file-data {:file-id file-id})]
      (t/is (zero? (:skipped result)))
      (t/is (pos? (:offloaded result))))
    (let [out (th/command! {::th/type :get-file-snapshot
                            ::rpc/profile-id (:id profile)
                            :file-id file-id
                            :id (:id snap)
                            :features cfeat/supported-features})]
      (t/is (nil? (:error out)))
      (t/is (empty? (fdata/get-used-pointer-ids
                     (get-in out [:result :data])))))))

(t/deftest with-tracked-tracks-and-fails-loud-without-loader
  ;; Direct pin of the with-tracked contract: wrapping tracks the new
  ;; pointer, and a pointer that needs loading raises loudly because
  ;; no loader is bound. (`wrap` carries its value inline so it
  ;; derefs fine; `create` with an id starts unloaded, so it must
  ;; load — and there is nothing to load from.)
  (fdata/with-tracked
    (let [wrapped  (pmap/wrap {:a 1})
          unloaded (pmap/create (uuid/next) {})]
      (t/is (pmap/pointer-map? wrapped))
      (t/is (pmap/pointer-map? unloaded))
      (t/is (contains? @pmap/*tracked* (pmap/get-id wrapped)))
      (t/is (contains? @pmap/*tracked* (pmap/get-id unloaded)))
      (t/is (= {:a 1} @wrapped))
      (t/is (thrown? UnsupportedOperationException @unloaded)))))

(t/deftest legacy-snapshot-does-not-break-liveness
  ;; Snapshots written before the feature carry materialized data in
  ;; file_change.data (backend "legacy-db") instead of a file_data row.
  ;; file-gc must scan them without failing, and the legacy preview must
  ;; still resolve. Setup pins the legacy shape: file_change row with
  ;; data, no file_data snapshot row.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        f0      (bfc/get-file th/*system* file-id)
        page-id (first (:pages (:data f0)))]
    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes (add-rect-change page-id (uuid/random)))
    ;; Drop every snapshot row so only the manual one below exists.
    (th/db-delete! :file-change {:file-id file-id})
    (th/db-delete! :file-data {:file-id file-id :type "snapshot"})
    (let [f1       (bfc/get-file th/*system* file-id)
          snap     (fsnap/create! th/*system* f1 {:profile-id (:id profile)})
          snap-id  (:id snap)
          realized (:data (fdata/realize th/*system* {:id file-id :data (:data (fsnap/get-snapshot th/*system* file-id snap-id))}))]
      ;; Convert to the legacy shape: materialize into file_change.data,
      ;; drop the file_data snapshot row.
      (th/db-delete! :file-data {:file-id file-id :type "snapshot"})
      (th/db-update! :file-change {:data (blob/encode realized)} {:id snap-id})
      ;; Pin the legacy shape: data on file_change, no file_data row.
      ;; (db-get filters rows with deleted_at set, and system snapshots
      ;; carry a future one, so opt out of that filter explicitly.)
      (t/is (nil? (seq (th/db-query :file-data {:file-id file-id :type "snapshot"}))))
      (t/is (some? (:data (th/db-get :file-change {:id snap-id} {::db/remove-deleted false})))))
    ;; file-gc scans the legacy snapshot without failing...
    (t/is (true? (th/run-task! :file-gc {:file-id file-id})))
    ;; ...the live file still resolves fully...
    (let [live (:data (bfc/get-file th/*system* file-id :realize? true))]
      (t/is (empty? (fdata/get-used-pointer-ids live))))
    ;; ...and the legacy preview resolves with no leftover pointers.
    (let [snap-data (:data (fsnap/get-snapshot th/*system* file-id
                                               (->> (th/db-query :file-change {:file-id file-id})
                                                    (filter #(some? (:data %)))
                                                    (first)
                                                    (:id))))]
      (t/is (some? snap-data))
      (t/is (empty? (fdata/get-used-pointer-ids snap-data))))))

(t/deftest offload-edit-gc-cycle-keeps-liveness
  ;; Full cycle on one file: offload to cold storage, edit (which brings
  ;; rows back hot), file-gc. Liveness must stay correct throughout and
  ;; the file must resolve fully at the end. (R1's fix is what lets
  ;; metadata-bearing files survive the first step; this file carries no
  ;; metadata, so the cycle also passes without it.)
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        f0      (bfc/get-file th/*system* file-id)
        page-id (first (:pages (:data f0)))
        before  (into {} (map (juxt :id identity))
                      (th/db-query :file-data {:file-id file-id}))]
    (t/is (pos? (count before)))
    (let [result (th/run-task! :offload-file-data {:file-id file-id})]
      (t/is (zero? (:skipped result)))
      (t/is (pos? (:offloaded result))))
    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes (add-rect-change page-id (uuid/random)))
    ;; The edit wrote hot rows back: some file_data is db-backed again.
    (t/is (pos? (count (filter #(= "db" (:backend %))
                               (th/db-query :file-data {:file-id file-id})))))
    (th/db-delete! :file-change {:file-id file-id})
    (th/db-delete! :file-data {:file-id file-id :type "snapshot"})
    (t/is (true? (th/run-task! :file-gc {:file-id file-id})))
    (let [live (:data (bfc/get-file th/*system* file-id :realize? true))]
      (t/is (empty? (fdata/get-used-pointer-ids live))))
    ;; Every referenced fragment is live.
    (let [used (fdata/get-used-pointer-ids (:data (bfc/get-file th/*system* file-id)))
          live (live-fragment-ids file-id)]
      (t/is (pos? (count used)))
      (t/is (every? live used)))))

(defn- check-save-fragment-delta
  [{:keys [snapshot partial]}]
  (let [profile     (th/create-profile* 1)
        file        (th/create-file* 1 {:profile-id (:id profile)
                                        :project-id (:default-project-id profile)})
        file-id     (:id file)
        untouched   (first (get-in file [:data :pages]))
        removed     (uuid/next)
        edited      (uuid/next)
        kept-shape  (uuid/next)
        changes     [(first (add-rect-change removed (uuid/next)))
                     {:type :del-page :id removed}
                     (first (add-rect-change edited kept-shape))]
        rejected-id (uuid/next)]
    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :changes [{:type :add-page :name "Removed" :id removed}
                            {:type :add-page :name "Edited" :id edited}])
    (let [before       (into #{} (map :id) (fragment-rows file-id))
          main-before  (:data (bfc/get-file th/*system* file-id :migrate? false))
          refs-before  (fdata/get-used-pointer-ids main-before)
          args         {:profile-id (:id profile) :file-id file-id :revn 1}
          result       (with-redefs [cf/flags (cond-> (disj cf/flags :auto-file-snapshot)
                                                snapshot (conj :auto-file-snapshot))]
                         (if partial
                           (update-file!
                            (assoc args :changes-with-metadata
                                   [{:commit-id (uuid/next) :changes changes}
                                    {:commit-id rejected-id
                                     :changes [(first (add-rect-change untouched (uuid/next)))
                                               ;; :add-page does not accept both forms at once.
                                               {:type :add-page :id (uuid/next) :name "Invalid"
                                                :page {:id (uuid/next) :name "Invalid" :objects {}}}]}]))
                           (update-file! (assoc args :changes changes))))
          main-after   (:data (bfc/get-file th/*system* file-id :migrate? false))
          snapshot-ids (mapv :id (snapshots-by-revn file-id 1))
          snap-refs    (into #{}
                             (mapcat (fn [id]
                                       (->> (fsnap/get-snapshot th/*system* file-id id)
                                            :data
                                            fdata/get-used-pointer-ids)))
                             snapshot-ids)
          refs         (into (fdata/get-used-pointer-ids main-after) snap-refs)
          after        (into #{} (map :id) (fragment-rows file-id))
          kept-id      (pmap/get-id (get-in main-after [:pages-index edited]))]
      (t/is (= (when partial [rejected-id]) (get-in result [:rejected :commit-ids])))
      (t/is (= #{untouched edited} (set (keys (:pages-index main-after)))))
      (t/is (= (pmap/get-id (get-in main-before [:pages-index untouched]))
               (pmap/get-id (get-in main-after [:pages-index untouched]))))
      (t/is (not (contains? before kept-id)))
      (t/is (contains? (fragment-objects file-id kept-id) kept-shape))
      (t/is (= (if snapshot 1 0) (count snapshot-ids)))
      (t/is (= (if snapshot refs-before #{}) snap-refs))
      (t/is (= (set/difference refs before) (set/difference after before))
            "Every new row must be referenced by the published file or snapshot"))))

(t/deftest save-skips-discarded-fragments-without-auto-snapshot
  (check-save-fragment-delta {:snapshot false}))

(t/deftest save-skips-discarded-fragments-with-auto-snapshot
  (check-save-fragment-delta {:snapshot true}))

(t/deftest partial-save-skips-discarded-fragments-from-the-accepted-prefix
  (check-save-fragment-delta {:snapshot true :partial true}))

(t/deftest save-keeps-untouched-page-fragments
  ;; A save must not rewrite the fragments of pages it does not touch,
  ;; even when the page's :objects map is a hash map (45 shapes), the
  ;; page itself has more than 8 keys (PersistentHashMap) and the
  ;; :pages-index is a hash map (9 pages). Re-assoc with an identical
  ;; value keeps map and pointer identity in array and hash maps alike.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        page-a  (uuid/random)
        others  (vec (repeatedly 8 uuid/random))
        page-b  (first others)
        guide   (uuid/random)
        flow    (uuid/random)
        thread  (uuid/random)]

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes (into [{:type :add-page :name "a" :id page-a}]
                                 (map-indexed (fn [i pid]
                                                {:type :add-page
                                                 :name (str "p" i)
                                                 :id pid})
                                              others)))

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 1
                  :changes (into [{:type :mod-page
                                   :id page-a
                                   :background "#ffffff"
                                   :background-token "token"
                                   :pixel-grid-color "#000000"
                                   :pixel-grid-opacity 0.5}
                                  {:type :set-plugin-data
                                   :object-type :page
                                   :object-id page-a
                                   :page-id page-a
                                   :namespace "probe"
                                   :key "k"
                                   :value "1"}
                                  {:type :set-guide
                                   :page-id page-a
                                   :id guide
                                   :params {:id guide :axis :x :position 10}}
                                  {:type :set-flow
                                   :page-id page-a
                                   :id flow
                                   :params {:id flow
                                            :name "flow"
                                            :starting-frame uuid/zero}}
                                  {:type :set-comment-thread-position
                                   :page-id page-a
                                   :comment-thread-id thread
                                   :frame-id uuid/zero
                                   :position {:x 10 :y 10}}]
                                 (add-rect-changes page-a 45)))

    (let [ids-before (page-pointer-ids file-id)
          page       (fdata/with-pointers th/*system*
                       (deref (get-in (:data (bfc/get-file th/*system* file-id))
                                      [:pages-index page-a])))]

      ;; The page is a hash map and its objects map is a hash map: the
      ;; scenario the churn suspicion was about.
      (t/is (instance? clojure.lang.PersistentHashMap page))
      (t/is (= 46 (count (:objects page))))

      (update-file! :profile-id (:id profile)
                    :file-id file-id
                    :revn 2
                    :changes (add-rect-change page-b (uuid/random)))

      (let [ids-after (page-pointer-ids file-id)]
        (t/is (= (get ids-before page-a) (get ids-after page-a)))
        (t/is (not= (get ids-before page-b) (get ids-after page-b))))

      (update-file! :profile-id (:id profile)
                    :file-id file-id
                    :revn 3
                    :changes (add-rect-change page-b (uuid/random)))

      (t/is (= (get ids-before page-a)
               (get (page-pointer-ids file-id) page-a))))))

(t/deftest objects-map-flip-leaves-unloaded-pages-until-edited
  ;; A data-level flip of `fdata/objects-map` does not rewrite pages the
  ;; save does not load: `enable-objects-map` skips unloaded pointers, so
  ;; the page keeps its plain fragment until it is edited. The first edit
  ;; wraps it once and later saves keep the new id.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        page-a  (uuid/random)
        page-b  (uuid/random)]

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes (into [{:type :add-page :name "a" :id page-a}
                                  {:type :add-page :name "b" :id page-b}]
                                 (add-rect-changes page-a 45)))

    ;; Simulate a file created with pointer-map only: strip the objects
    ;; maps, drop the feature and persist through the same encode path.
    (db/tx-run! th/*system*
                (fn [cfg]
                  (fdata/with-tracked-pointers cfg
                    (let [file (bfc/get-file cfg file-id)
                          file (fdata/disable-objects-map file)]
                      (bfc/update-file! cfg file)))))

    (let [page-plain (get (page-pointer-ids file-id) page-a)]
      (t/is (not (omap/objects-map? (fragment-objects file-id page-plain))))

      ;; Add the feature at data level, the way a migration would.
      (th/db-exec! ["update file
                        set features = array_append(features, 'fdata/objects-map')
                      where id = ?"
                    file-id])

      ;; A save on another page must leave the unloaded page alone.
      (update-file! :profile-id (:id profile)
                    :file-id file-id
                    :revn 1
                    :changes (add-rect-change page-b (uuid/random)))

      (t/is (= page-plain (get (page-pointer-ids file-id) page-a)))
      (t/is (not (omap/objects-map? (fragment-objects file-id page-plain))))

      ;; The first edit of page A loads it and wraps it once.
      (update-file! :profile-id (:id profile)
                    :file-id file-id
                    :revn 2
                    :changes (add-rect-change page-a (uuid/random)))

      (let [page-wrapped (get (page-pointer-ids file-id) page-a)]
        (t/is (not= page-plain page-wrapped))
        (t/is (omap/objects-map? (fragment-objects file-id page-wrapped)))

        (update-file! :profile-id (:id profile)
                      :file-id file-id
                      :revn 3
                      :changes (add-rect-change page-b (uuid/random)))

        ;; Converged: no further rewrite.
        (t/is (= page-wrapped (get (page-pointer-ids file-id) page-a)))))))

(t/deftest save-loads-only-edited-page
  ;; With objects-map enabled, encoding a save must not load the
  ;; fragments of pages the change does not touch: each fragment was
  ;; already wrapped when it was written. A three-page file with a
  ;; one-page edit loads exactly one fragment (the edited page).
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        f0      (bfc/get-file th/*system* file-id)
        page-1  (first (:pages (:data f0)))
        page-2  (uuid/random)
        page-3  (uuid/random)]

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes [{:type :add-page :name "b" :id page-2}
                            {:type :add-page :name "c" :id page-3}
                            (first (add-rect-change page-2 (uuid/random)))])

    (let [loads (atom 0)
          load  fdata/load-pointer]
      (with-redefs [fdata/load-pointer
                    (fn [cfg file-id id]
                      (swap! loads inc)
                      (load cfg file-id id))]
        (update-file! :profile-id (:id profile)
                      :file-id file-id
                      :revn 1
                      :changes (add-rect-change page-2 (uuid/random))))

      (t/is (= 1 @loads))

      (let [ids (page-pointer-ids file-id)]
        (t/is (some? (get ids page-1)))
        (t/is (some? (get ids page-3)))))))

(t/deftest restore-validates-shared-pages-without-rewriting-them
  ;; A system snapshot has its own expiry. Verify its page bytes in storage
  ;; without dereferencing or replacing the pointers during encoding.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        page-1  (first (:pages (:data (bfc/get-file th/*system* file-id))))
        page-2  (uuid/random)]

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes [{:type :add-page :name "b" :id page-2}
                            (first (add-rect-change page-2 (uuid/random)))])

    (let [f1       (bfc/get-file th/*system* file-id)
          snap     (fsnap/create! th/*system* f1 {:profile-id (:id profile)})
          page-ids (page-pointer-ids file-id)]

      (update-file! :profile-id (:id profile)
                    :file-id file-id
                    :revn 1
                    :changes (add-rect-change page-1 (uuid/random)))

      (let [offloaded (th/run-task! :offload-file-data {:file-id file-id})
            reads     (atom #{})
            loads     (atom 0)
            load      fdata/load-pointer
            resolve   fdata/resolve-file-data]
        (t/is (pos? (:offloaded offloaded)))
        (t/is (every? #(= "storage" (:backend %)) (fragment-rows file-id)))
        (t/is (ct/is-before? (ct/now) (:deleted-at snap)))
        (with-redefs [fdata/resolve-file-data
                      (fn [cfg row]
                        (swap! reads conj (:id row))
                        (resolve cfg row))
                      fdata/load-pointer
                      (fn [cfg file-id id]
                        (swap! loads inc)
                        (load cfg file-id id))]
          (db/tx-run! th/*system*
                      (fn [cfg] (fsnap/restore! cfg file-id (:id snap)))))

        (t/is (every? @reads (vals page-ids)))
        (t/is (zero? @loads))
        (t/is (= page-ids (page-pointer-ids file-id)))))))

(t/deftest migration-keeps-unchanged-page-fragments
  ;; Applying a pending migration on read keeps the fragment ids of the
  ;; pages the migration does not change; a page it changes gets a new
  ;; id. The read returns decoded data with pointers for the pages the
  ;; migration does not change; `:realize?` is what returns it plain.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        page-a  (uuid/random)
        page-b  (uuid/random)
        shape-b (uuid/random)]

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes [{:type :add-page :name "a" :id page-a}
                            {:type :add-page :name "b" :id page-b}
                            (first (add-rect-change page-a (uuid/random)))
                            (-> (first (add-rect-change page-b shape-b))
                                (update :obj assoc :applied-tokens
                                        {:stroke-width "token"}))])

    (let [ids-before (page-pointer-ids file-id)]
      ;; Force the 0031 migration on the next read.
      (th/db-delete! :file-migration
                     {:file-id file-id
                      :name "0031-migrate-stroke-width-token-attr"})

      (let [returned (db/tx-run! th/*system*
                                 (fn [cfg] (bfc/get-file cfg file-id)))]
        ;; The migration changed page-b, so it comes plain; page-a keeps
        ;; its pointer (and its fragment id) until someone realizes it.
        (t/is (pmap/pointer-map? (get-in returned [:data :pages-index page-a])))
        (t/is (not (pmap/pointer-map? (get-in returned [:data :pages-index page-b]))))
        (t/is (not (fmg/need-migration? returned)))

        (let [tokens (get-in returned [:data :pages-index page-b
                                       :objects shape-b :applied-tokens])]
          (t/is (contains? tokens :stroke-width-top))
          (t/is (not (contains? tokens :stroke-width)))))

      (let [ids-after (page-pointer-ids file-id)]
        (t/is (= (get ids-before page-a) (get ids-after page-a)))
        (t/is (not= (get ids-before page-b) (get ids-after page-b))))

      ;; A second read neither migrates nor changes ids again.
      (let [ids-after (page-pointer-ids file-id)
            returned  (db/tx-run! th/*system*
                                  (fn [cfg] (bfc/get-file cfg file-id)))]
        (t/is (= ids-after (page-pointer-ids file-id)))
        (t/is (not (fmg/need-migration? returned)))))))

(t/deftest save-migration-keeps-unchanged-page-fragments
  ;; A save that triggers a pending migration keeps the fragment ids of pages
  ;; the migration does not change, persists pages changed by the migration,
  ;; and does not write fragments for discarded intermediate pointers.
  ;; `update-file` reads with `:decode? false`, so the migration runs on save.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        page-a  (uuid/random)
        page-b  (uuid/random)
        page-c  (uuid/random)
        shape-b (uuid/random)]

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes [{:type :add-page :name "a" :id page-a}
                            {:type :add-page :name "b" :id page-b}
                            {:type :add-page :name "c" :id page-c}
                            (first (add-rect-change page-a (uuid/random)))
                            (-> (first (add-rect-change page-b shape-b))
                                (update :obj assoc :applied-tokens
                                        {:stroke-width "token"}))
                            (first (add-rect-change page-c (uuid/random)))])

    (let [ids-before (page-pointer-ids file-id)]
      (t/is (contains? ids-before page-a))
      (t/is (contains? ids-before page-b))
      (t/is (contains? ids-before page-c))

      ;; Force the 0031 migration on the next save.
      (th/db-delete! :file-migration
                     {:file-id file-id
                      :name "0031-migrate-stroke-width-token-attr"})

      (let [fragments-before (live-fragment-ids file-id)]
        (update-file! :profile-id (:id profile)
                      :file-id file-id
                      :revn 1
                      :changes (add-rect-change page-c (uuid/random)))

        (let [main             (bfc/get-file th/*system* file-id :migrate? false)
              snapshot         (first (snapshots-by-revn file-id 1))
              snapshot-data    (when snapshot
                                 (:data (fsnap/get-snapshot th/*system*
                                                            file-id
                                                            (:id snapshot))))
              refs             (into (fdata/get-used-pointer-ids (:data main))
                                     (when snapshot-data
                                       (fdata/get-used-pointer-ids snapshot-data)))
              fragments-after  (live-fragment-ids file-id)
              ids-after        (into {} (map (fn [[pid pointer]]
                                               [pid (pmap/get-id pointer)]))
                                     (:pages-index (:data main)))
              migrated-page-id (get ids-after page-b)]

          ;; Use the same non-migrating read for both assertions. A normal
          ;; read here could apply a migration that the save failed to record.
          (t/is (not (fmg/need-migration? main)))
          (t/is (= (get ids-before page-a) (get ids-after page-a)))
          (t/is (not= (get ids-before page-b) (get ids-after page-b)))
          (t/is (not= (get ids-before page-c) (get ids-after page-c)))
          (t/is (some? snapshot) "the save should keep its pre-migration snapshot")
          (t/is (= (get ids-before page-b)
                   (pmap/get-id (get-in snapshot-data [:pages-index page-b]))))
          (t/is (= {:stroke-width "token"}
                   (get-in (fragment-objects file-id (get ids-before page-b))
                           [shape-b :applied-tokens])))

          ;; Every newly written fragment must be referenced by the saved
          ;; main file or this save's snapshot. An unreferenced migration
          ;; pointer would add an id to fragments-after but not refs.
          (t/is (= (set/difference fragments-after fragments-before)
                   (set/difference refs fragments-before)))

          ;; The migration-only change must still be persisted even though
          ;; tracking is disabled while the migration runs.
          (let [tokens (get-in (fragment-objects file-id migrated-page-id)
                               [shape-b :applied-tokens])]
            (t/is (contains? tokens :stroke-width-top))
            (t/is (not (contains? tokens :stroke-width)))))))))

(t/deftest migration-read-only-keeps-fragments-untouched
  ;; A read-only migration returns realized data but does not persist:
  ;; the stored pointers and the pending migration stay as they were.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        page-1  (first (:pages (:data (bfc/get-file th/*system* file-id))))]

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes (add-rect-change page-1 (uuid/random)))

    (th/db-delete! :file-migration
                   {:file-id file-id
                    :name "0031-migrate-stroke-width-token-attr"})

    (let [ids-before (page-pointer-ids file-id {:migrate? false})
          returned   (db/tx-run! th/*system*
                                 (fn [cfg] (bfc/get-file cfg file-id
                                                         :read-only? true)))]
      (t/is (not (pmap/pointer-map? (get-in returned [:data :pages-index page-1]))))
      (t/is (empty? (th/db-query :file-migration
                                 {:file-id file-id
                                  :name "0031-migrate-stroke-width-token-attr"})))
      (t/is (= ids-before (page-pointer-ids file-id {:migrate? false}))))

    ;; A normal read migrates, and the unchanged page keeps its id.
    (let [ids-before (page-pointer-ids file-id {:migrate? false})]
      (db/tx-run! th/*system* (fn [cfg] (bfc/get-file cfg file-id)))
      (t/is (= ids-before (page-pointer-ids file-id)))
      (t/is (seq (th/db-query :file-migration
                              {:file-id file-id
                               :name "0031-migrate-stroke-width-token-attr"}))))))

(t/deftest libraries-stay-lazy-and-resolve-their-own-fragments
  ;; A library is read lazily: its pages stay as pointers until something
  ;; walks them, and each pointer resolves itself with the file id in its
  ;; metadata (fragment rows are keyed by (file_id, id)).
  (let [profile  (th/create-profile* 1)
        library  (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared true})
        file     (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})
        lib-page (uuid/random)]

    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (update-file! :profile-id (:id profile)
                  :file-id (:id library)
                  :changes (-> (pcb/empty-changes nil)
                               (pcb/with-library-data (:data library))
                               (pcb/add-empty-page lib-page "library page")
                               (:redo-changes)))

    ;; Precondition: the library stores the page as a fragment pointer.
    (t/is (contains? (page-pointer-ids (:id library)) lib-page))

    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [loads (atom 0)
                        load  fdata/load-pointer]
                    (with-redefs [fdata/load-pointer
                                  (fn [cfg file-id id]
                                    (swap! loads inc)
                                    (load cfg file-id id))]
                      (fdata/with-pointers cfg
                        (let [consumer (bfc/get-file cfg (:id file))
                              libs     (bfc/get-resolved-file-libraries cfg consumer)
                              page     (get-in (get libs (:id library))
                                               [:data :pages-index lib-page])]
                          ;; Resolving the library does not materialize it.
                          (t/is (pmap/pointer-map? page))
                          (t/is (not (pmap/loaded? page)))
                          ;; The page resolves with the library's own file id:
                          ;; exactly one fragment is loaded, not the whole
                          ;; library.
                          (t/is (= lib-page (:id @page)))
                          (t/is (= 1 @loads))))))))))

(t/deftest feature-off-keeps-plain-snapshots-and-gc
  ;; The feature is disabled by default (`fdata/pointer-map` is not in
  ;; `cfeat/default-features`, only an explicit flag or team feature
  ;; enables it). Pin that the paths this branch touches stay plain for
  ;; such a file: a save takes a snapshot without pointers, no fragment
  ;; rows appear, file-gc writes nothing, and the preview still resolves.
  (with-redefs [cfeat/get-enabled-features (fn [& _] cfeat/default-features)]
    (let [features (disj cfeat/supported-features
                         "fdata/pointer-map"
                         "fdata/objects-map")
          profile  (th/create-profile* 1)
          file     (th/create-file* 1 {:profile-id (:id profile)
                                       :project-id (:default-project-id profile)
                                       :is-shared false})
          file-id  (:id file)
          page-id  (first (get-in file [:data :pages]))]

      (t/is (not (contains? (:features file) "fdata/pointer-map")))
      (t/is (not (contains? (:features file) "fdata/objects-map")))
      (t/is (empty? (fragment-rows file-id)))

      (update-file! :profile-id (:id profile)
                    :file-id file-id
                    :revn 0
                    :features features
                    :changes (add-rect-change page-id (uuid/random)))

      (t/is (empty? (fragment-rows file-id)))

      (let [snapshot (first (snapshots-by-revn file-id 0))
            snap     (fsnap/get-snapshot th/*system* file-id (:id snapshot))]
        (t/is (uuid? (:id snapshot)))
        (t/is (empty? (fdata/get-used-pointer-ids (:data snap))))
        (t/is (true? (th/run-task! :file-gc {:file-id file-id})))
        (t/is (empty? (fragment-rows file-id)))

        (let [out (th/command! {::th/type :get-file-snapshot
                                ::rpc/profile-id (:id profile)
                                :file-id file-id
                                :id (:id snapshot)
                                :features features})]
          (t/is (nil? (:error out)))
          (t/is (map? (get-in out [:result :data])))
          (t/is (empty? (fdata/get-used-pointer-ids
                         (get-in out [:result :data])))))))))
