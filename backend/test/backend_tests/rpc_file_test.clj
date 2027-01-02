;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-file-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.migrations :as fmg]
   [app.common.files.tokens :as cfo]
   [app.common.pprint :as pp]
   [app.common.thumbnails :as thc]
   [app.common.time :as ct]
   [app.common.types.objects-map :as omap]
   [app.common.types.page :as ctp]
   [app.common.types.shape :as cts]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.db.sql :as sql]
   [app.features.fdata :as fdata]
   [app.features.file-lifecycle :as lifecycle]
   [app.features.file-snapshots :as fsnap]
   [app.http :as http]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.redis :as rds]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files :as files]
   [app.rpc.quotes :as quotes]
   [app.storage :as sto]
   [app.util.blob :as blob]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [cuerdas.core :as str]
   [mockery.core :refer [with-mocks]]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private update-file! th/update-file!)
(defn- drain-purge-jobs
  []
  (loop [remaining 12]
    (when-let [row (th/db-exec-one! ["SELECT * FROM job WHERE status IN ('new', 'retry')
                                       AND queue = 'maintenance'
                                     ORDER BY scheduled_at, id LIMIT 1"])]
      (t/is (pos? remaining) "Purge jobs must finish")
      (when (pos? remaining)
        (when (= "retry" (:status row))
          (th/db-exec! ["UPDATE job SET scheduled_at = clock_timestamp() WHERE id = ?" (:id row)]))
        (let [{:keys [status retry-num]} (th/execute-job th/*system* row)]
          (t/is (or (= "completed" status)
                    (and (= "retry" status) (zero? retry-num)))))
        (recur (dec remaining))))))

(defn- purge-root
  [object id]
  (th/db-update! object {:deleted-at (ct/in-past "1h")} {:id id})
  (t/is (= {:admitted 1} (th/run-task! (keyword (str "purge-" (name object) "-scheduler")) {})))
  (drain-purge-jobs))

(t/deftest get-file-info-returns-a-live-file
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        result  (th/command! {::th/type :get-file-info :id (:id file)})]
    (t/is (nil? (:error result)))
    (t/is (= (:id file) (get-in result [:result :id])))))

(t/deftest get-file-info-hides-a-file-in-a-deleted-project
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    (th/db-update! :project {:deleted-at (ct/in-future "24h")} {:id (:default-project-id profile)})
    (let [result (th/command! {::th/type :get-file-info :id (:id file)})]
      (t/is (th/ex-of-type? (:error result) :not-found)))))

(t/deftest get-file-info-hides-a-file-in-a-deleted-team
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    (th/db-update! :team {:deleted-at (ct/in-future "24h")} {:id (:default-team-id profile)})
    (let [result (th/command! {::th/type :get-file-info :id (:id file)})]
      (t/is (th/ex-of-type? (:error result) :not-found)))))

(t/deftest get-file-info-hides-a-file-in-a-root-only-profile-team
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id (:id profile)})
    (let [result (th/command! {::th/type :get-file-info :id (:id file)})]
      (t/is (th/ex-of-type? (:error result) :not-found)))))

(t/deftest get-file-info-hides-shared-team-at-sole-owner-expiry
  (let [profile (th/create-profile* 1)
        member  (th/create-profile* 2)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    (th/db-insert! :team-profile-rel {:team-id (:default-team-id profile)
                                      :profile-id (:id member)
                                      :is-owner false
                                      :is-admin false
                                      :can-edit true})
    (let [query {::th/type :get-file-info :id (:id file)}]
      (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id (:id profile)})
      (t/is (= (:id file) (get-in (th/command! query) [:result :id])))
      (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id (:id profile)})
      (t/is (th/ex-of-type? (:error (th/command! query)) :not-found)))))

(defn- get-file-stats
  [profile file]
  (th/command-raw! {::th/type :get-file-stats
                    ::rpc/profile-id (:id profile)
                    :id (:id file)}))

(t/deftest library-references-include-a-consumer-in-a-restorable-project
  (let [profile  (th/create-profile* 1)
        project  (th/create-project* 1 {:profile-id (:id profile)
                                        :team-id (:default-team-id profile)})
        library  (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared true})
        consumer (th/create-file* 2 {:profile-id (:id profile) :project-id (:id project)})]
    (th/link-file-to-library* {:file-id (:id consumer) :library-id (:id library)})
    (th/db-update! :project {:deleted-at (ct/in-future "24h")} {:id (:id project)})
    (t/is (= 1 (:referenced-by-count (get-file-stats profile library))))
    (let [out (th/command! {::th/type :get-library-file-references
                            ::rpc/profile-id (:id profile)
                            :file-id (:id library)})]
      (t/is (nil? (:error out)))
      (t/is (some #(= (:id consumer) (:id %)) (:result out))))))

(t/deftest library-references-exclude-a-consumer-in-an-expired-project
  (let [profile  (th/create-profile* 1)
        project  (th/create-project* 1 {:profile-id (:id profile)
                                        :team-id (:default-team-id profile)})
        library  (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared true})
        consumer (th/create-file* 2 {:profile-id (:id profile) :project-id (:id project)})]
    (th/link-file-to-library* {:file-id (:id consumer) :library-id (:id library)})
    (th/db-update! :project {:deleted-at (ct/in-past "1h")} {:id (:id project)})
    (t/is (= 0 (:referenced-by-count (get-file-stats profile library))))
    (let [out (th/command! {::th/type :get-library-file-references
                            ::rpc/profile-id (:id profile)
                            :file-id (:id library)})]
      (t/is (nil? (:error out)))
      (t/is (not-any? #(= (:id consumer) (:id %)) (:result out))))))

(defn- create-file-across-project-change
  [profile project-id change-project]
  (let [check quotes/check!]
    (with-redefs [quotes/check! (fn [& args]
                                  (apply check args)
                                  (db/tx-run! th/*system*
                                              (fn [cfg]
                                                (db/exec-one! cfg ["SET LOCAL lock_timeout = '3s'"])
                                                (change-project cfg))))]
      (th/command! {::th/type :create-file
                    ::rpc/profile-id (:id profile)
                    :project-id project-id
                    :name "late file"}))))

(t/deftest create-file-rejects-a-project-deleted-after-permission-check
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        out        (create-file-across-project-change
                    profile project-id
                    #(db/update! % :project {:deleted-at (ct/now)} {:id project-id}))]
    (t/is (th/ex-of-type? (:error out) :not-found))
    (t/is (empty? (th/db-query :file {:project-id project-id})))))

(t/deftest create-file-rechecks-the-team-after-permission-check
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        out        (create-file-across-project-change
                    profile project-id
                    #(db/update! % :team {:deleted-at (ct/now)} {:id (:default-team-id profile)}))]
    (t/is (th/ex-of-type? (:error out) :not-found))
    (t/is (empty? (th/db-query :file {:project-id project-id})))))

(t/deftest create-file-retries-if-the-project-moved-to-another-team
  (let [profile    (th/create-profile* 1)
        project    (th/create-project* 1 {:team-id (:default-team-id profile)
                                          :profile-id (:id profile)})
        project-id (:id project)
        other-team (th/create-team* 1 {:profile-id (:id profile)})
        out        (create-file-across-project-change
                    profile project-id
                    #(db/update! % :project {:team-id (:id other-team)} {:id project-id}))]
    (t/is (instance? java.sql.SQLTransientException (:error out)))
    (t/is (empty? (th/db-query :file {:project-id project-id})))))

(t/deftest new-file-starts-with-a-retained-base
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        file-id  (:id file)
        branch   (th/db-get :file-branch {:file-id file-id :id uuid/zero})
        snapshot (th/db-get :file-change {:file-id file-id :kind 1 :revn 0})
        revision (th/db-get :file-change {:file-id file-id :kind 2 :revn 0})
        payload  (th/db-get :file-data {:file-id file-id :id (:id revision)})
        bytes    (:data (th/db-get :file-data {:file-id file-id :id (:id snapshot)}))
        main     (th/db-get :file-data {:file-id file-id :id file-id})]
    (t/is (= [0 0] ((juxt :replay-base-revn :replay-base-vern) branch)))
    (t/is (not (contains? (fdata/decode-metadata (:metadata main)) :catch-up-boundary)))
    (t/is (uuid? (:id snapshot)))
    (t/is (= "system" (:created-by snapshot)))
    (t/is (nil? (:deleted-at snapshot)))
    (t/is (= (:id snapshot) (:base-source-change-id revision)))
    (t/is (= 0 (:vern revision)))
    (t/is (nil? (:metadata payload)))
    (t/is (nil? (:data payload)))
    (t/is (java.util.Arrays/equals ^bytes (:data main) ^bytes bytes))))

(t/deftest new-file-does-not-commit-without-its-base
  (let [profile    (th/create-profile* 1 {:is-active true})
        project-id (:default-project-id profile)
        params     {::th/type :create-file
                    ::rpc/profile-id (:id profile)
                    :project-id project-id
                    :name "File with a failed base"}]
    (with-redefs [fsnap/record-current-base (fn [& _] (throw (ex-info "Base write failed" {})))]
      (t/is (some? (:error (th/command! params)))))
    (t/is (empty? (th/db-query :file {:project-id project-id :name (:name params)})))))

(t/deftest files-crud
  (let [prof    (th/create-profile* 1 {:is-active true})
        team-id (:default-team-id prof)
        proj-id (:default-project-id prof)
        page-id (uuid/next)
        data    {::th/type :create-file
                 ::rpc/profile-id (:id prof)
                 :project-id proj-id
                 :name "foobar"
                 :is-shared false}
        out     (th/command! data)
        file-id (:id (:result out))]

    (t/testing "create file"
      ;; (th/print-result! out)
      (t/is (nil? (:error out)))

      (let [result (:result out)]
        (t/is (uuid? file-id))
        (t/is (= (:name data) (:name result)))
        (t/is (= proj-id (:project-id result)))
        (t/is (not (contains? result :storage-object-id)))))

    (t/testing "rename file"
      (let [data {::th/type :rename-file
                  :id file-id
                  :name "new name"
                  ::rpc/profile-id (:id prof)}
            out  (th/command! data)]

        ;; (th/print-result! out)
        (let [result (:result out)]
          (t/is (= (:id data) (:id result)))
          (t/is (= (:name data) (:name result))))))

    (t/testing "query files"
      (let [data {::th/type :get-project-files
                  ::rpc/profile-id (:id prof)
                  :project-id proj-id}
            out  (th/command! data)]

        ;; (th/print-result! out)
        (t/is (nil? (:error out)))

        (let [result (:result out)]
          (t/is (= 1 (count result)))
          (t/is (= file-id (get-in result [0 :id])))
          (t/is (= "new name" (get-in result [0 :name]))))))

    (t/testing "query single file without users"
      (let [data {::th/type :get-file
                  ::rpc/profile-id (:id prof)
                  :id file-id}
            out  (th/command! data)]

        ;; (th/print-result! out)
        (t/is (nil? (:error out)))

        (let [result (:result out)]
          (t/is (= file-id (:id result)))
          (t/is (= "new name" (:name result)))
          (t/is (= 1 (count (get-in result [:data :pages]))))
          (t/is (nil? (:users result))))))

    (t/testing "delete file"
      (let [data {::th/type :delete-file
                  :id file-id
                  ::rpc/profile-id (:id prof)}
            out (th/command! data)]
        ;; (th/print-result! out)
        (t/is (nil? (:error out)))
        (t/is (nil? (:result out)))))


    (t/testing "query single file after delete"
      (let [data {::th/type :get-file
                  ::rpc/profile-id (:id prof)
                  :id file-id}
            out (th/command! data)]
        (let [error      (:error out)
              error-data (ex-data error)]
          (t/is (th/ex-info? error))
          (t/is (= (:type error-data) :not-found)))))

    (t/testing "query list files after delete"
      (let [data {::th/type :get-project-files
                  ::rpc/profile-id (:id prof)
                  :project-id proj-id}
            out  (th/command! data)]

        ;; (th/print-result! out)
        (t/is (nil? (:error out)))

        (let [result (:result out)]
          (t/is (= 0 (count result))))))))

(t/deftest file-gc-with-fragments
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})

        page-id  (uuid/random)
        shape-id (uuid/random)]

    ;; Preventive file-gc
    (t/is (true? (th/run-legacy-file-gc {:file-id (:id file) :revn (:revn file)})))

    ;; Check the number of fragments before adding the page
    ;; (no churn: the preventive GC above reuses the single id).
    (let [rows (th/db-query :file-data {:file-id (:id file) :type "fragment"})]
      (t/is (= 1 (count rows))))

    ;; Add page
    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :add-page
       :name "test"
       :id page-id}])

    ;; Check the number of fragments before adding the page
    ;; (add-page adds exactly one fragment; the existing page keeps
    ;; its id).
    (let [rows (th/db-query :file-data {:file-id (:id file) :type "fragment"})]
      (t/is (= 2 (count rows))))

    ;; Snapshots share fragment rows with the live file; drop them so
    ;; this GC-mechanics test asserts only on unreferenced fragments
    ;; (snapshot retention itself is covered in file-pointer-snapshot-test).
    (th/delete-file-snapshots (:id file))

    ;; The file-gc should mark for remove unused fragments
    (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))

    ;; Check the number of fragments (no churn: unchanged pages keep
    ;; their ids, so nothing is marked and nothing new is persisted).
    (let [rows (th/db-query :file-data {:file-id (:id file) :type "fragment"})]
      (t/is (= 2 (count rows)))
      (t/is (= 0 (count (filterv :deleted-at rows)))))


    ;; Check the number of fragments
    (let [rows (th/db-query :file-data {:file-id (:id file) :type "fragment"})]
      (t/is (= 2 (count rows))))

    ;; Add shape to page that should add a new fragment
    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :add-obj
       :page-id page-id
       :id shape-id
       :parent-id uuid/zero
       :frame-id uuid/zero
       :obj (cts/setup-shape
             {:id shape-id
              :name "image"
              :frame-id uuid/zero
              :parent-id uuid/zero
              :type :rect})}])

    ;; Check the number of fragments
    (let [rows (th/db-query :file-data {:file-id (:id file) :type "fragment"})]
      (t/is (= 3 (count rows))))

    ;; Same snapshot cleanup as above: isolate GC mechanics from
    ;; snapshot retention.
    (th/delete-file-snapshots (:id file))

    ;; The file-gc should mark for remove unused fragments
    (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))

    ;; The replaced page fragment remains marked until its future collector runs.

    ;; Check the number of fragments;
    (let [rows (th/db-query :file-data {:file-id (:id file)
                                        :type "fragment"
                                        :deleted-at nil})]
      (t/is (= 2 (count rows))))

    ;; Running file-gc again on unchanged data leaves the live fragments alone.
    (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))

    ;; Check the number of fragments; without churn the two live
    ;; pages simply stay where they are (was 4 with 2 re-persisted).
    (let [rows (th/db-query :file-data {:file-id (:id file) :type "fragment"})]
      ;; (pp/pprint rows)
      (t/is (= 3 (count rows)))
      (t/is (= 2 (count (remove :deleted-at rows)))))

    (let [rows (th/db-query :file-data {:file-id (:id file) :type "fragment"})]
      (t/is (= 3 (count rows))))))

(t/deftest file-gc-preserves-media-without-live-references
  (letfn [(add-file-media-object [& {:keys [profile-id file-id]}]
            (let [mfile  {:filename "sample.jpg"
                          :path (th/tempfile "backend_tests/test_files/sample.jpg")
                          :mtype "image/jpeg"
                          :size 312043}
                  params {::th/type :upload-file-media-object
                          ::rpc/profile-id profile-id
                          :file-id file-id
                          :is-local true
                          :name "testfile"
                          :content mfile}
                  out    (th/multipart-command! params)]

              ;; (th/print-result! out)
              (t/is (nil? (:error out)))
              (:result out)))]

    (let [storage (:app.storage/storage th/*system*)

          profile (th/create-profile* 1)
          file    (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)
                                      :is-shared false})

          fmo1    (add-file-media-object :profile-id (:id profile) :file-id (:id file))
          fmo2    (add-file-media-object :profile-id (:id profile) :file-id (:id file))
          shid    (uuid/random)

          page-id (first (get-in file [:data :pages]))]


      ;; Update file inserting a new image object
      (update-file!
       :file-id (:id file)
       :profile-id (:id profile)
       :revn 0
       :vern 0
       :changes
       [{:type :add-obj
         :page-id page-id
         :id shid
         :parent-id uuid/zero
         :frame-id uuid/zero
         :obj (cts/setup-shape
               {:id shid
                :name "image"
                :frame-id uuid/zero
                :parent-id uuid/zero
                :type :rect
                :fills [{:fill-opacity 1
                         :fill-image {:id (:id fmo1) :width 100 :height 100 :mtype "image/jpeg"}}]})}])

      ;; Check that reference storage objects on file_media_objects
      ;; are the same because of deduplication feature.
      (t/is (= (:media-id fmo1) (:media-id fmo2)))
      (t/is (= (:thumbnail-id fmo1) (:thumbnail-id fmo2)))

      ;; If we launch gc-touched-task, we should have 2 items to
      ;; freeze because of the deduplication (we have uploaded 2 times
      ;; the same files).

      (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:hours 3}))]
                  (th/run-task! :storage-gc-touched {}))]
        (t/is (= 2 (:freeze res)))
        (t/is (= 0 (:delete res))))

      ;; run the task again
      (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))

      ;; retrieve file and check trimmed attribute
      (let [row (th/db-get :file {:id (:id file)})]
        (t/is (true? (:has-media-trimmed row))))

      (t/testing "media that no shape ever referenced stays live"
        (let [rows (th/db-query :file-media-object {:file-id (:id file) :deleted-at nil})]
          (t/is (= #{(:id fmo1) (:id fmo2)} (into #{} (map :id) rows)))))

      ;; proceed to remove usage of the file
      (update-file!
       :file-id (:id file)
       :profile-id (:id profile)
       :revn 0
       :vern 0
       :changes [{:type :del-obj
                  :page-id (first (get-in file [:data :pages]))
                  :id shid}])

      (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))

      ;; The deleted shape's fragment is pinned by the automatic
      ;; snapshot taken before the deletion, and its media is still
      ;; referenced there too: nothing is marked, nothing to purge.
      (t/is (= {:processed 0} (th/run-task! :purge-file-assets)))

      ;; Unpin the snapshots without removing the ordinary revisions.
      (th/delete-snapshot-base-revisions th/*system* (:id file))
      ;; Expire both snapshots; their payloads have no independent deadline.
      (th/db-exec! ["update file_change set deleted_at = now() where file_id = ? and kind = 1" (:id file)])

      (t/is (= {:processed 2} (th/run-task! :purge-file-snapshots)))
      (t/is (empty? (th/db-query :file-data {:file-id (:id file) :type "snapshot"}
                                 {::db/remove-deleted false})))

      (t/testing "media named only by a retained revision survives fragment and storage GC"
        (let [head  (bfc/get-file th/*system* (:id file) :realize? true)
              rows  (th/db-query :file-data {:file-id (:id file)
                                             :type "revision"
                                             :deleted-at nil})
              edits (sequence (comp (map (comp blob/decode :data))
                                    (mapcat :commits)
                                    (mapcat :redo-changes))
                              rows)]
          (t/is (nil? (get-in head [:data :pages-index page-id :objects shid])))
          (t/is (some #(= (:id fmo1) (get-in % [:obj :fills 0 :fill-image :id])) edits)))

        (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))
        ;; Orphaned page fragments remain until their future collector runs.
        (let [rows (th/db-query :file-data {:file-id (:id file) :type "fragment"})]
          (t/is (= 2 (count (filter :deleted-at rows)))))
        (t/is (= {:processed 0} (th/run-task! :purge-file-assets)))

        (let [rows (th/db-query :file-media-object {:file-id (:id file) :deleted-at nil})]
          (t/is (= #{(:id fmo1) (:id fmo2)} (into #{} (map :id) rows))))

        (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:hours 3}))]
                    (th/run-task! :storage-gc-touched {}))]
          (t/is (= 0 (:delete res))))

        (t/is (some? (sto/get-object storage (:media-id fmo1))))
        (t/is (some? (sto/get-object storage (:thumbnail-id fmo1))))))))

(t/deftest file-gc-image-fills-and-strokes
  (letfn [(add-file-media-object [& {:keys [profile-id file-id]}]
            (let [mfile  {:filename "sample.jpg"
                          :path (th/tempfile "backend_tests/test_files/sample.jpg")
                          :mtype "image/jpeg"
                          :size 312043}
                  params {::th/type :upload-file-media-object
                          ::rpc/profile-id profile-id
                          :file-id file-id
                          :is-local true
                          :name "testfile"
                          :content mfile}
                  out    (th/multipart-command! params)]

              ;; (th/print-result! out)
              (t/is (nil? (:error out)))
              (:result out)))]

    (let [storage (:app.storage/storage th/*system*)

          profile (th/create-profile* 1)
          file    (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)
                                      :is-shared false})

          fmo1    (add-file-media-object :profile-id (:id profile) :file-id (:id file))
          fmo2    (add-file-media-object :profile-id (:id profile) :file-id (:id file))
          fmo3    (add-file-media-object :profile-id (:id profile) :file-id (:id file))
          fmo4    (add-file-media-object :profile-id (:id profile) :file-id (:id file))
          fmo5    (add-file-media-object :profile-id (:id profile) :file-id (:id file))
          s1-shid  (uuid/random)
          s2-shid  (uuid/random)
          t-shid  (uuid/random)

          page-id (first (get-in file [:data :pages]))]


      (let [rows (th/db-query :file-data {:file-id (:id file)
                                          :type "fragment"
                                          :deleted-at nil})]
        (t/is (= (count rows) 1)))

      ;; Update file inserting a new image object
      (update-file!
       :file-id (:id file)
       :profile-id (:id profile)
       :revn 0
       :vern 0
       :changes
       [{:type :add-obj
         :page-id page-id
         :id s1-shid
         :parent-id uuid/zero
         :frame-id uuid/zero
         :obj (cts/setup-shape
               {:id s1-shid
                :name "image"
                :frame-id uuid/zero
                :parent-id uuid/zero
                :type :rect
                :fills [{:fill-opacity 1 :fill-image {:id (:id fmo2) :width 101 :height 100 :mtype "image/jpeg"}}]
                :strokes [{:stroke-opacity 1 :stroke-image {:id (:id fmo3) :width 102 :height 100 :mtype "image/jpeg"}}]})}
        {:type :add-obj
         :page-id page-id
         :id s2-shid
         :parent-id uuid/zero
         :frame-id uuid/zero
         :obj (cts/setup-shape
               {:id s2-shid
                :name "image"
                :frame-id uuid/zero
                :parent-id uuid/zero
                :type :rect
                :fills [{:fill-opacity 1 :fill-image {:id (:id fmo1) :width 103 :height 100 :mtype "image/jpeg"}}]})}
        {:type :add-obj
         :page-id page-id
         :id t-shid
         :parent-id uuid/zero
         :frame-id uuid/zero
         :obj (cts/setup-shape
               {:id t-shid
                :name "text"
                :frame-id uuid/zero
                :parent-id uuid/zero
                :type :text
                :content {:type "root"
                          :children [{:type "paragraph-set"
                                      :children [{:type "paragraph"
                                                  :children [{:fills [{:fill-opacity 1
                                                                       :fill-image {:id (:id fmo4)
                                                                                    :width 417
                                                                                    :height 354
                                                                                    :mtype "image/png"
                                                                                    :name "text fill image"}}]
                                                              :text "hi"}
                                                             {:fills [{:fill-opacity 1
                                                                       :fill-color "#000000"}]
                                                              :text "bye"}]}]}]}
                :strokes [{:stroke-opacity 1 :stroke-image {:id (:id fmo5) :width 100 :height 100 :mtype "image/jpeg"}}]})}])


      ;; run the task again
      (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))

      ;; Every replaced page fragment stays pinned by an automatic snapshot.

      (t/is (= {:processed 0} (th/run-task! :purge-file-assets)))

      (let [rows (th/db-query :file-data {:file-id (:id file)
                                          :type "fragment"
                                          :deleted-at nil})]
        ;; 2 live (was 1): the snapshot-pinned fragment survives.
        (t/is (= (count rows) 2)))

      ;; retrieve file and check trimmed attribute
      (let [row (th/db-get :file {:id (:id file)})]
        (t/is (true? (:has-media-trimmed row))))

      ;; check file media objects
      (let [rows (th/db-exec! ["select * from file_media_object where file_id = ?" (:id file)])]
        (t/is (= 5 (count rows))))

      ;; The underlying storage objects are still available.
      (t/is (some? (sto/get-object storage (:media-id fmo5))))
      (t/is (some? (sto/get-object storage (:media-id fmo4))))
      (t/is (some? (sto/get-object storage (:media-id fmo3))))
      (t/is (some? (sto/get-object storage (:media-id fmo2))))
      (t/is (some? (sto/get-object storage (:media-id fmo1))))

      ;; proceed to remove usage of the file
      (update-file!
       :file-id (:id file)
       :profile-id (:id profile)
       :revn 0
       :vern 0
       :changes [{:type :del-obj
                  :page-id (first (get-in file [:data :pages]))
                  :id s1-shid}
                 {:type :del-obj
                  :page-id (first (get-in file [:data :pages]))
                  :id t-shid}
                 {:type :del-obj
                  :page-id (first (get-in file [:data :pages]))
                  :id s2-shid}])

      (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))

      ;; The deleted shapes' fragments stay pinned by the automatic
      ;; snapshots taken before the deletion, and the media is still
      ;; referenced there too: nothing is marked, nothing to purge.

      (t/is (= {:processed 0} (th/run-task! :purge-file-assets)))

      ;; Drop the snapshots so only revision history names the media.
      (th/delete-file-snapshots (:id file))

      (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))
      ;; The marked fragments remain; the media is still retained.
      (let [rows (th/db-query :file-data {:file-id (:id file) :type "fragment"})]
        (t/is (= 2 (count (filter :deleted-at rows)))))
      (t/is (= {:processed 0} (th/run-task! :purge-file-assets)))

      (let [rows (th/db-query :file-data {:file-id (:id file)
                                          :type "fragment"
                                          :deleted-at nil})]
        (t/is (= (count rows) 1)))

      (let [rows (th/db-query :file-media-object {:file-id (:id file) :deleted-at nil})]
        (t/is (= (into #{} (map :id) [fmo1 fmo2 fmo3 fmo4 fmo5])
                 (into #{} (map :id) rows))))

      (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:hours 3}))]
                  (th/run-task! :storage-gc-touched {}))]
        (t/is (= 2 (:freeze res)))
        (t/is (= 0 (:delete res))))

      (t/is (some? (sto/get-object storage (:media-id fmo1))))
      (t/is (some? (sto/get-object storage (:thumbnail-id fmo1)))))))

(t/deftest object-thumbnails-survive-file-gc-until-explicitly-deleted
  (letfn [(insert-file-object-thumbnail! [& {:keys [profile-id file-id page-id frame-id]}]
            (let [object-id (thc/fmt-object-id file-id page-id frame-id "frame")
                  mfile     {:filename "sample.jpg"
                             :path (th/tempfile "backend_tests/test_files/sample.jpg")
                             :mtype "image/jpeg"
                             :size 312043}

                  params    {::th/type :create-file-object-thumbnail
                             ::rpc/profile-id profile-id
                             :file-id file-id
                             :object-id object-id
                             :tag "frame"
                             :media mfile}
                  out       (th/multipart-command! params)]

              ;; (th/print-result! out)
              (t/is (nil? (:error out)))
              (:result out)))]

    (let [storage  (:app.storage/storage th/*system*)
          profile  (th/create-profile* 1)
          file     (th/create-file* 1 {:profile-id (:id profile)
                                       :project-id (:default-project-id profile)
                                       :is-shared false})

          file-id  (get file :id)
          page-id  (first (get-in file [:data :pages]))

          frame-id-1 (uuid/random)
          frame-id-2 (uuid/random)

          fot-1      (insert-file-object-thumbnail! :profile-id (:id profile)
                                                    :file-id file-id
                                                    :page-id page-id
                                                    :frame-id frame-id-1)
          fot-2      (insert-file-object-thumbnail! :profile-id (:id profile)
                                                    :page-id page-id
                                                    :file-id file-id
                                                    :frame-id frame-id-2)]

      ;; Add a two frames
      (update-file!
       :file-id (:id file)
       :profile-id (:id profile)
       :revn 0
       :vern 0
       :changes
       [{:type :add-obj
         :page-id page-id
         :id frame-id-1
         :parent-id uuid/zero
         :frame-id uuid/zero
         :obj (cts/setup-shape
               {:id frame-id-1
                :name "Board"
                :frame-id uuid/zero
                :parent-id uuid/zero
                :type :frame})}

        {:type :add-obj
         :page-id page-id
         :id frame-id-2
         :parent-id uuid/zero
         :frame-id uuid/zero
         :obj (cts/setup-shape
               {:id frame-id-2
                :name "Board"
                :frame-id uuid/zero
                :parent-id uuid/zero
                :type :frame})}])

      ;; Check that reference storage objects are the same because of
      ;; deduplication feature.
      (t/is (= (:media-id fot-1) (:media-id fot-2)))

      ;; If we launch gc-touched-task, we should have 1 item to freeze
      ;; because of the deduplication (we have uploaded 2 times the
      ;; same files).

      (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:hours 3}))]
                  (th/run-task! :storage-gc-touched {}))]
        (t/is (= 1 (:freeze res)))
        (t/is (= 0 (:delete res))))

      (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))

      ;; retrieve file and check trimmed attribute
      (let [row (th/db-get :file {:id (:id file)})]
        (t/is (true? (:has-media-trimmed row))))

      ;; check file media objects
      (let [rows (th/db-exec! ["select * from file_tagged_object_thumbnail where file_id = ?" file-id])]
        ;; (pp/pprint rows)
        (t/is (= 2 (count rows))))

      ;; check file media objects
      (let [rows (th/db-exec! ["select * from storage_object where deleted_at is null"])]
        ;; (pp/pprint rows)
        (t/is (= 1 (count rows))))

      ;; The underlying storage objects are available.
      (t/is (some? (sto/get-object storage (:media-id fot-1))))
      (t/is (some? (sto/get-object storage (:media-id fot-2))))

      ;; proceed to remove one frame
      (update-file!
       :file-id file-id
       :profile-id (:id profile)
       :revn 0
       :vern 0
       :changes [{:type :del-obj
                  :page-id page-id
                  :id frame-id-2}])

      (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))

      (let [rows (th/db-query :file-tagged-object-thumbnail {:file-id file-id :deleted-at nil})]
        (t/is (= 2 (count rows))))

      (let [out (th/command! {::th/type :delete-file-object-thumbnail
                              ::rpc/profile-id (:id profile)
                              :file-id file-id
                              :object-id (thc/fmt-object-id file-id page-id frame-id-2 "frame")})]
        (t/is (th/success? out)))

      (t/is (= {:processed 1} (th/run-task! :purge-file-assets)))


      ;; The other thumbnail still references the shared storage object.
      (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:hours 3}))]
                  (th/run-task! :storage-gc-touched {}))]
        (t/is (= 1 (:freeze res)))
        (t/is (= 0 (:delete res))))

      ;; check file media objects
      (let [rows (th/db-query :storage-object {:deleted-at nil})]
        ;; (pp/pprint rows)
        (t/is (= 1 (count rows))))

      ;; proceed to remove one frame
      (update-file!
       :file-id file-id
       :profile-id (:id profile)
       :revn 0
       :vern 0
       :changes [{:type :del-obj
                  :page-id page-id
                  :id frame-id-1}])

      (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))

      (let [rows (th/db-query :file-tagged-object-thumbnail {:file-id file-id :deleted-at nil})]
        (t/is (= 1 (count rows)))
        (t/is (= (thc/fmt-object-id file-id page-id frame-id-1 "frame")
                 (:object-id (first rows)))))

      (let [out (th/command! {::th/type :delete-file-object-thumbnail
                              ::rpc/profile-id (:id profile)
                              :file-id file-id
                              :object-id (thc/fmt-object-id file-id page-id frame-id-1 "frame")})]
        (t/is (th/success? out)))

      (t/is (= {:processed 1} (th/run-task! :purge-file-assets)))


      ;; We still have th storage objects in the table
      (let [rows (th/db-query :storage-object {:deleted-at nil})]
        ;; (pp/pprint rows)
        (t/is (= 1 (count rows))))

      ;; Without either reference, storage GC can mark the object.
      (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:hours 3}))]
                  (th/run-task! :storage-gc-touched {}))]
        (t/is (= 1 (:delete res))))

      ;; check file media objects
      (let [rows (th/db-query :storage-object {:deleted-at nil})]
        ;; (pp/pprint rows)
        (t/is (= 0 (count rows)))))))


(t/deftest permissions-checks-creating-file
  (let [profile1 (th/create-profile* 1)
        profile2 (th/create-profile* 2)

        data     {::th/type :create-file
                  ::rpc/profile-id (:id profile2)
                  :project-id (:default-project-id profile1)
                  :name "foobar"
                  :is-shared false}
        out      (th/command! data)
        error    (:error out)]

    ;; (th/print-result! out)
    (t/is (th/ex-info? error))
    (t/is (th/ex-of-type? error :not-found))))

(t/deftest permissions-checks-rename-file
  (let [profile1 (th/create-profile* 1)
        profile2 (th/create-profile* 2)

        file     (th/create-file* 1 {:project-id (:default-project-id profile1)
                                     :profile-id (:id profile1)})
        data     {::th/type :rename-file
                  :id (:id file)
                  ::rpc/profile-id (:id profile2)
                  :name "foobar"}
        out      (th/command! data)
        error    (:error out)]

    ;; (th/print-result! out)
    (t/is (th/ex-info? error))
    (t/is (th/ex-of-type? error :not-found))))

(t/deftest permissions-checks-delete-file
  (let [profile1 (th/create-profile* 1)
        profile2 (th/create-profile* 2)

        file     (th/create-file* 1 {:project-id (:default-project-id profile1)
                                     :profile-id (:id profile1)})
        data     {::th/type :delete-file
                  ::rpc/profile-id (:id profile2)
                  :id (:id file)}
        out      (th/command! data)
        error    (:error out)]

    ;; (th/print-result! out)
    (t/is (th/ex-info? error))
    (t/is (th/ex-of-type? error :not-found))))

(t/deftest delete-file-audit-includes-team-id
  ;; Assert result metadata directly: wrap-audit is inactive in the
  ;; default test flags, so mocking audit/submit would never see this.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:project-id (:default-project-id profile)
                                    :profile-id (:id profile)})
        result  (db/tx-run! th/*system*
                            (fn [cfg]
                              (#'files/delete-file cfg {:id (:id file)
                                                        :profile-id (:id profile)})))
        props   (::audit/props (meta result))]
    (t/is (= (:default-team-id profile) (:team-id props)))
    (t/is (= (:project-id file) (:project-id props)))))

(t/deftest permissions-checks-set-file-shared
  (let [profile1 (th/create-profile* 1)
        profile2 (th/create-profile* 2)
        file     (th/create-file* 1 {:project-id (:default-project-id profile1)
                                     :profile-id (:id profile1)})
        data     {::th/type :set-file-shared
                  ::rpc/profile-id (:id profile2)
                  :id (:id file)
                  :is-shared true}
        out      (th/command! data)
        error    (:error out)]

    ;; (th/print-result! out)
    (t/is (th/ex-info? error))
    (t/is (th/ex-of-type? error :not-found))))

(t/deftest set-file-shared-idempotent
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:project-id (:default-project-id profile)
                                    :profile-id (:id profile)})]

    ;; Share the file
    (let [data {::th/type :set-file-shared
                ::rpc/profile-id (:id profile)
                :id (:id file)
                :is-shared true}
          out  (th/command! data)]
      (t/is (nil? (:error out)))
      (t/is (true? (-> out :result :is-shared))))

    ;; Calling set-file-shared with is-shared=true again should be a
    ;; no-op success (idempotent), not an error.
    (let [data {::th/type :set-file-shared
                ::rpc/profile-id (:id profile)
                :id (:id file)
                :is-shared true}
          out  (th/command! data)]
      (t/is (nil? (:error out)))
      (t/is (true? (-> out :result :is-shared))))

    ;; Unshare the file
    (let [data {::th/type :set-file-shared
                ::rpc/profile-id (:id profile)
                :id (:id file)
                :is-shared false}
          out  (th/command! data)]
      (t/is (nil? (:error out)))
      (t/is (false? (-> out :result :is-shared))))

    ;; Calling set-file-shared with is-shared=false again should also
    ;; be a no-op success (idempotent).
    (let [data {::th/type :set-file-shared
                ::rpc/profile-id (:id profile)
                :id (:id file)
                :is-shared false}
          out  (th/command! data)]
      (t/is (nil? (:error out)))
      (t/is (false? (-> out :result :is-shared))))))

(t/deftest unsharing-a-library-preserves-the-consumer-storage-object
  (let [profile  (th/create-profile* 1 {:is-active true})
        library  (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared true})
        consumer (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})]

    (th/link-file-to-library* {:file-id (:id consumer)
                               :library-id (:id library)})

    (th/store-file-data-in-storage (:id consumer) (:id consumer))
    (th/run-task! :storage-gc-touched {:skip-delay true})

    (let [sobject (:storage-object-id (th/db-get :file-data {:file-id (:id consumer)
                                                             :id (:id consumer)}))]
      (t/is (uuid? sobject))
      (t/is (nil? (:touched-at (th/db-get :storage-object {:id sobject}
                                          {::db/remove-deleted false}))))

      (let [out (th/command! {::th/type :set-file-shared
                              ::rpc/profile-id (:id profile)
                              :id (:id library)
                              :is-shared false})]
        (t/is (nil? (:error out)))

        (t/testing "the consumer's offloaded data remains unchanged"
          (let [row (th/db-get :file-data {:file-id (:id consumer) :id (:id consumer)})]
            (t/is (= sobject (:storage-object-id row)))
            (t/is (nil? (:touched-at (th/db-get :storage-object {:id sobject}
                                                {::db/remove-deleted false}))))))))))

(t/deftest unpublish-removes-incoming-links-and-sync-but-keeps-outgoing-links
  (let [profile  (th/create-profile* 1)
        opts     {:profile-id (:id profile) :project-id (:default-project-id profile)}
        upstream (th/create-file* 1 (assoc opts :is-shared true))
        library  (th/create-file* 2 (assoc opts :is-shared true))
        consumer (th/create-file* 3 opts)
        incoming {:file-id (:id consumer) :library-file-id (:id library)}
        outgoing {:file-id (:id library) :library-file-id (:id upstream)}
        command  {::th/type :set-file-shared ::rpc/profile-id (:id profile)
                  :id (:id library) :is-shared false}]
    (th/link-file-to-library* {:file-id (:id consumer) :library-id (:id library)})
    (th/link-file-to-library* {:file-id (:id library) :library-id (:id upstream)})
    (let [before (th/db-get :file {:id (:id consumer)})]
      (t/is (nil? (:error (th/command! command))))
      (t/is (= (dissoc before :features)
               (dissoc (th/db-get :file {:id (:id consumer)}) :features)))
      (t/is (nil? (th/db-get :file-library-rel incoming)))
      (t/is (nil? (th/db-get :file-library-sync incoming)))
      (t/is (some? (th/db-get :file-library-rel outgoing)))
      (t/is (some? (th/db-get :file-library-sync outgoing)))
      (t/is (nil? (:error (th/command! command)))))))

(t/deftest link-requires-a-published-library
  (let [profile (th/create-profile* 1)
        opts    {:profile-id (:id profile) :project-id (:default-project-id profile)}
        library (th/create-file* 1 opts)
        file    (th/create-file* 2 opts)
        link    {:file-id (:id file) :library-file-id (:id library)}
        command {::th/type :link-file-to-library ::rpc/profile-id (:id profile)
                 :file-id (:id file) :library-id (:id library)}]
    (t/is (some? (:error (th/command! command))))
    (t/is (nil? (th/db-get :file-library-rel link)))
    (t/is (nil? (th/db-get :file-library-sync link)))
    (t/is (nil? (:error (th/command! {::th/type :set-file-shared
                                      ::rpc/profile-id (:id profile)
                                      :id (:id library) :is-shared true}))))
    (t/is (nil? (:error (th/command! command))))
    (t/is (some? (th/db-get :file-library-rel link)))))

(t/deftest unpublish-cleans-up-legacy-links-to-a-private-library
  (let [profile (th/create-profile* 1)
        opts    {:profile-id (:id profile) :project-id (:default-project-id profile)}
        library (th/create-file* 1 (assoc opts :is-shared true))
        file    (th/create-file* 2 opts)
        link    {:file-id (:id file) :library-file-id (:id library)}]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (th/db-update! :file {:is-shared false} {:id (:id library)})
    (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id (:id file)})
    (let [before (th/db-get :file {:id (:id file)} {::db/remove-deleted false})]
      (t/is (nil? (:error (th/command! {::th/type :set-file-shared
                                        ::rpc/profile-id (:id profile)
                                        :id (:id library) :is-shared false}))))
      (t/is (nil? (th/db-get :file-library-rel link)))
      (t/is (nil? (th/db-get :file-library-sync link)))
      (t/is (= (dissoc before :features)
               (dissoc (th/db-get :file {:id (:id file)} {::db/remove-deleted false}) :features))))))

(t/deftest link-rejects-a-library-in-a-deleted-project
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        library (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:id project)
                                    :is-shared true})
        file    (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        link    {:file-id (:id file) :library-file-id (:id library)}]
    (th/db-update! :project {:deleted-at (ct/in-future "1h")} {:id (:id project)})
    (t/is (some? (:error (th/command! {::th/type :link-file-to-library
                                       ::rpc/profile-id (:id profile)
                                       :file-id (:id file)
                                       :library-id (:id library)}))))
    (t/is (nil? (th/db-get :file-library-rel link)))
    (t/is (nil? (th/db-get :file-library-sync link)))))

(t/deftest get-file-does-not-expose-the-storage-pointer
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]

    (th/store-file-data-in-storage (:id file) (:id file))
    (t/is (uuid? (:storage-object-id (th/db-get :file-data {:file-id (:id file)
                                                            :id (:id file)}))))

    ;; A row the migration does not backfill keeps the old pointer in the
    ;; metadata. The metadata schema is open, so it would travel in the
    ;; response unless `file->response` strips it.
    (th/db-update! :file-data
                   {:metadata (db/json {"storage-ref-id" (str (uuid/next))})}
                   {:file-id (:id file) :id (:id file)})

    (let [out (th/command! {::th/type :get-file
                            ::rpc/profile-id (:id profile)
                            :id (:id file)})]
      (t/is (nil? (:error out)))
      (t/is (= (:id file) (-> out :result :id)))
      (t/testing "the internal storage object id never reaches the client"
        (t/is (not (contains? (:result out) :storage-object-id))))
      (t/testing "a residual metadata pointer does not reach the client"
        (t/is (not (contains? (:metadata (:result out)) :storage-ref-id)))))))

(t/deftest permissions-checks-link-to-library-1
  (let [profile1 (th/create-profile* 1)
        profile2 (th/create-profile* 2)
        file1    (th/create-file* 1 {:project-id (:default-project-id profile1)
                                     :profile-id (:id profile1)
                                     :is-shared true})
        file2    (th/create-file* 2 {:project-id (:default-project-id profile1)
                                     :profile-id (:id profile1)})

        data     {::th/type :link-file-to-library
                  ::rpc/profile-id (:id profile2)
                  :file-id (:id file2)
                  :library-id (:id file1)}

        out      (th/command! data)
        error    (:error out)]

    ;; (th/print-result! out)
    (t/is (th/ex-info? error))
    (t/is (th/ex-of-type? error :not-found))))

(t/deftest permissions-checks-link-to-library-2
  (let [profile1 (th/create-profile* 1)
        profile2 (th/create-profile* 2)
        file1    (th/create-file* 1 {:project-id (:default-project-id profile1)
                                     :profile-id (:id profile1)
                                     :is-shared true})

        file2    (th/create-file* 2 {:project-id (:default-project-id profile2)
                                     :profile-id (:id profile2)})

        data     {::th/type :link-file-to-library
                  ::rpc/profile-id (:id profile2)
                  :file-id (:id file2)
                  :library-id (:id file1)}

        out      (th/command! data)
        error    (:error out)]

    ;; (th/print-result! out)
    (t/is (th/ex-info? error))
    (t/is (th/ex-of-type? error :not-found))))

(t/deftest permissions-checks-unlink-library
  (let [profile1 (th/create-profile* 1)
        profile2 (th/create-profile* 2)
        file1    (th/create-file* 1 {:project-id (:default-project-id profile1)
                                     :profile-id (:id profile1)
                                     :is-shared true})
        file2    (th/create-file* 2 {:project-id (:default-project-id profile1)
                                     :profile-id (:id profile1)})]


    (let [data     {::th/type :unlink-file-from-library
                    ::rpc/profile-id (:id profile2)
                    :file-id (:id file2)
                    :library-id (:id file1)}

          out      (th/command! data)
          error    (:error out)]

      ;; (th/print-result! out)
      (t/is (th/ex-info? error))
      (t/is (th/ex-of-type? error :not-found)))))

(t/deftest unlink-marked-library-removes-direct-link-and-sync
  (let [profile  (th/create-profile* 1)
        library  (th/create-file* 1 {:project-id (:default-project-id profile)
                                     :profile-id (:id profile) :is-shared true})
        file     (th/create-file* 2 {:project-id (:default-project-id profile)
                                     :profile-id (:id profile)})
        link     {:file-id (:id file) :library-file-id (:id library)}]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
    (let [out (th/command! {::th/type :unlink-file-from-library
                            ::rpc/profile-id (:id profile)
                            :file-id (:id file) :library-id (:id library)})]
      (t/is (nil? (:error out)))
      (t/is (nil? (th/db-get :file-library-rel link)))
      (t/is (nil? (th/db-get :file-library-sync link))))))

(t/deftest unlink-library-in-marked-project
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        library (th/create-file* 1 {:project-id (:id project)
                                    :profile-id (:id profile) :is-shared true})
        file    (th/create-file* 2 {:project-id (:default-project-id profile)
                                    :profile-id (:id profile)})
        link    {:file-id (:id file) :library-file-id (:id library)}]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (th/db-update! :project {:deleted-at (ct/now)} {:id (:id project)})
    (let [out (th/command! {::th/type :unlink-file-from-library
                            ::rpc/profile-id (:id profile)
                            :file-id (:id file) :library-id (:id library)})]
      (t/is (nil? (:error out)))
      (t/is (nil? (th/db-get :file-library-rel link)))
      (t/is (nil? (th/db-get :file-library-sync link))))))

(t/deftest unlink-marked-library-requires-direct-link
  (let [profile (th/create-profile* 1)
        params  {:project-id (:default-project-id profile) :profile-id (:id profile)}
        library (th/create-file* 1 (assoc params :is-shared true))
        bridge  (th/create-file* 2 (assoc params :is-shared true))
        file    (th/create-file* 3 params)
        link    {:file-id (:id bridge) :library-file-id (:id library)}]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id bridge)})
    (th/link-file-to-library* {:file-id (:id bridge) :library-id (:id library)})
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
    (let [out (th/command! {::th/type :unlink-file-from-library
                            ::rpc/profile-id (:id profile)
                            :file-id (:id file) :library-id (:id library)})]
      (t/is (th/ex-of-type? (:error out) :not-found))
      (t/is (some? (th/db-get :file-library-rel link)))
      (t/is (some? (th/db-get :file-library-sync link))))))

(t/deftest unlink-marked-library-requires-consumer-permission
  (let [owner   (th/create-profile* 1)
        other   (th/create-profile* 2)
        params  {:project-id (:default-project-id owner) :profile-id (:id owner)}
        library (th/create-file* 1 (assoc params :is-shared true))
        file    (th/create-file* 2 params)
        link    {:file-id (:id file) :library-file-id (:id library)}]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
    (let [out (th/command! {::th/type :unlink-file-from-library
                            ::rpc/profile-id (:id other)
                            :file-id (:id file) :library-id (:id library)})]
      (t/is (th/ex-of-type? (:error out) :not-found))
      (t/is (some? (th/db-get :file-library-rel link)))
      (t/is (some? (th/db-get :file-library-sync link))))))

(defn- prepare-unlink-file-editor
  []
  (let [owner   (th/create-profile* 1)
        editor  (th/create-profile* 2)
        params  {:project-id (:default-project-id owner) :profile-id (:id owner)}
        library (th/create-file* 1 (assoc params :is-shared true))
        file    (th/create-file* 2 params)]
    (th/db-insert! :team-profile-rel {:team-id (:default-team-id owner)
                                      :profile-id (:id editor)
                                      :is-owner false :is-admin false :can-edit true})
    (th/db-insert! :file-profile-rel {:file-id (:id file) :profile-id (:id editor)
                                      :is-owner false :is-admin false :can-edit true})
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    {:owner owner :editor editor :file file :library library}))

(t/deftest team-editor-can-unlink-marked-library
  (let [{:keys [editor file library]} (prepare-unlink-file-editor)]
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
    (let [out (th/command! {::th/type :unlink-file-from-library
                            ::rpc/profile-id (:id editor)
                            :file-id (:id file) :library-id (:id library)})]
      (t/is (nil? (:error out)))
      (t/is (nil? (th/db-get :file-library-rel {:file-id (:id file)
                                                :library-file-id (:id library)}))))))

(t/deftest demoted-file-editor-cannot-unlink-active-library
  (let [{:keys [owner editor file library]} (prepare-unlink-file-editor)
        link {:file-id (:id file) :library-file-id (:id library)}]
    (th/db-update! :team-profile-rel {:can-edit false}
                   {:team-id (:default-team-id owner) :profile-id (:id editor)})
    (let [out (th/command! {::th/type :unlink-file-from-library
                            ::rpc/profile-id (:id editor)
                            :file-id (:id file) :library-id (:id library)})]
      (t/is (th/ex-of-type? (:error out) :not-found))
      (t/is (some? (th/db-get :file-library-rel link)))
      (t/is (some? (th/db-get :file-library-sync link))))))

(t/deftest unlink-marked-library-keeps-indirect-dependency
  (let [profile (th/create-profile* 1)
        params  {:project-id (:default-project-id profile) :profile-id (:id profile)}
        library (th/create-file* 1 (assoc params :is-shared true))
        bridge  (th/create-file* 2 (assoc params :is-shared true))
        file    (th/create-file* 3 params)]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id bridge)})
    (th/link-file-to-library* {:file-id (:id bridge) :library-id (:id library)})
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
    (let [out       (th/command! {::th/type :unlink-file-from-library
                                  ::rpc/profile-id (:id profile)
                                  :file-id (:id file) :library-id (:id library)})
          inventory (th/command! {::th/type :get-file-libraries
                                  ::rpc/profile-id (:id profile)
                                  :file-id (:id file)})
          found     (some #(when (= (:id %) (:id library)) %) (:result inventory))]
      (t/is (nil? (:error out)))
      (t/is (nil? (:error inventory)))
      (t/is (true? (:is-indirect found))))))

(defn- check-library-locks
  [command expected]
  (let [live   lifecycle/lock-live-file-path
        unlink @#'files/get-locked-unlink-library-path
        graph  lifecycle/lock-team-library-links
        calls  (atom [])]
    (with-redefs [lifecycle/lock-live-file-path
                  (fn
                    ([conn id] (live conn id))
                    ([conn id mode]
                     (swap! calls conj [:live id])
                     (live conn id mode)))
                  files/get-locked-unlink-library-path
                  (fn [conn id]
                    (swap! calls conj [:unlink id])
                    (unlink conn id))
                  lifecycle/lock-team-library-links
                  (fn [conn id]
                    (swap! calls conj [:graph id])
                    (graph conn id))]
      (let [out (th/command! command)]
        (t/is (= expected @calls))
        out))))

(t/deftest unlink-marked-library-rejects-cross-team-link
  (let [owner   (th/create-profile* 1)
        other   (th/create-profile* 2)
        library (th/create-file* 1 {:project-id (:default-project-id other)
                                    :profile-id (:id other) :is-shared true})
        file    (th/create-file* 2 {:project-id (:default-project-id owner)
                                    :profile-id (:id owner)})
        link    {:file-id (:id file) :library-file-id (:id library)}]
    (th/db-insert! :file-library-rel link)
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
    (let [data {::th/type :unlink-file-from-library
                ::rpc/profile-id (:id owner)
                :file-id (:id file) :library-id (:id library)}
          out  (check-library-locks data [[:live (:id file)] [:unlink (:id library)]])]
      (t/is (th/ex-of-type? (:error out) :not-found))
      (t/is (some? (th/db-get :file-library-rel link))))))

(t/deftest unlink-marked-library-rechecks-a-removed-link
  (let [profile (th/create-profile* 1)
        params  {:project-id (:default-project-id profile) :profile-id (:id profile)}
        library (th/create-file* 1 (assoc params :is-shared true))
        file    (th/create-file* 2 params)
        link    {:file-id (:id file) :library-file-id (:id library)}
        lock    lifecycle/lock-team-library-links
        changed (atom false)]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
    (with-redefs [lifecycle/lock-team-library-links
                  (fn [conn team-id]
                    (when (compare-and-set! changed false true)
                      (db/tx-run! th/*system*
                                  (fn [cfg]
                                    (lock (::db/conn cfg) team-id)
                                    (db/delete! cfg :file-library-rel link))))
                    (lock conn team-id))]
      (let [out (th/command! {::th/type :unlink-file-from-library
                              ::rpc/profile-id (:id profile)
                              :file-id (:id file) :library-id (:id library)})]
        (t/is @changed)
        (t/is (th/ex-of-type? (:error out) :not-found))
        (t/is (some? (th/db-get :file-library-sync link)))))))

(t/deftest unlink-marked-library-retries-graph-contention
  (let [profile (th/create-profile* 1)
        params  {:project-id (:default-project-id profile) :profile-id (:id profile)}
        library (th/create-file* 1 (assoc params :is-shared true))
        file    (th/create-file* 2 params)
        link    {:file-id (:id file) :library-file-id (:id library)}]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (lifecycle/lock-team-library-links conn (:default-team-id profile))
                  (let [out (th/command! {::th/type :unlink-file-from-library
                                          ::rpc/profile-id (:id profile)
                                          :file-id (:id file) :library-id (:id library)})]
                    (t/is (instance? java.sql.SQLTransientException (:error out)))
                    (t/is (some? (th/db-get :file-library-rel link))))))))

(t/deftest file-graph-lock-serializes-with-team-graph-lock
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:project-id (:default-project-id profile)
                                    :profile-id (:id profile)})]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (lifecycle/lock-team-library-links conn (:default-team-id profile))
                  (t/is (thrown? java.sql.SQLTransientException
                                 (db/tx-run! th/*system*
                                             (fn [{:keys [::db/conn]}]
                                               (lifecycle/lock-file-library-links conn [(:id file)])))))))))

(t/deftest team-graph-locks-serialize
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (lifecycle/lock-team-library-links conn team-id)
                  (t/is (thrown? java.sql.SQLTransientException
                                 (db/tx-run! th/*system*
                                             (fn [{:keys [::db/conn]}]
                                               (lifecycle/lock-teams-library-links conn [team-id])))))))))

(t/deftest consumer-editor-can-unlink-library-in-marked-project
  (let [{:keys [owner editor file library]} (prepare-unlink-file-editor)
        link {:file-id (:id file) :library-file-id (:id library)}
        project (th/create-project* 1 {:profile-id (:id owner)
                                       :team-id (:default-team-id owner)})]
    (th/db-update! :file {:project-id (:id project)} {:id (:id library)})
    (th/db-update! :project {:deleted-at (ct/now)} {:id (:id project)})
    (let [out (th/command! {::th/type :unlink-file-from-library
                            ::rpc/profile-id (:id editor)
                            :file-id (:id file) :library-id (:id library)})]
      (t/is (nil? (:error out)))
      (t/is (nil? (th/db-get :file-library-rel link)))
      (t/is (nil? (th/db-get :file-library-sync link))))))


(t/deftest permissions-checks-update-file-library-status
  (let [profile1 (th/create-profile* 1)
        profile2 (th/create-profile* 2)
        file1    (th/create-file* 1 {:project-id (:default-project-id profile1)
                                     :profile-id (:id profile1)
                                     :is-shared true})
        file2    (th/create-file* 2 {:project-id (:default-project-id profile1)
                                     :profile-id (:id profile1)})]


    (let [data     {::th/type :update-file-library-sync-status
                    ::rpc/profile-id (:id profile2)
                    :file-id (:id file2)
                    :library-id (:id file1)}

          out      (th/command! data)
          error    (:error out)]

      ;; (th/print-result! out)
      (t/is (th/ex-info? error))
      (t/is (th/ex-of-type? error :not-found)))))

(defn- prepare-library-link
  []
  (let [owner   (th/create-profile* 1)
        opts    {:profile-id (:id owner) :project-id (:default-project-id owner) :is-shared true}
        file    (th/create-file* 1 opts)
        library (th/create-file* 2 opts)]
    {::th/type :link-file-to-library ::rpc/profile-id (:id owner)
     :file-id (:id file) :library-id (:id library)}))

(t/deftest library-writes-lock-each-path-and-the-common-graph-once
  (let [{:keys [file-id library-id] :as data} (prepare-library-link)
        file    (th/db-get :file {:id file-id})
        team-id (:team-id (th/db-get :project {:id (:project-id file)}))
        pair    {:file-id file-id :library-file-id library-id}
        locks   [[:live file-id] [:live library-id] [:graph team-id]]
        before  (ct/in-past "1h")]
    (t/is (nil? (:error (check-library-locks data locks))))
    (th/db-update! :file-library-sync {:synced-at before} pair)
    (t/is (nil? (:error (check-library-locks data locks))))
    (t/is (pos? (compare (:synced-at (th/db-get :file-library-sync pair)) before)))
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id library-id})
    (let [out (check-library-locks (assoc data ::th/type :unlink-file-from-library)
                                   [[:live file-id] [:unlink library-id] [:graph team-id]])]
      (t/is (nil? (:error out)))
      (t/is (nil? (th/db-get :file-library-rel pair)))
      (t/is (nil? (th/db-get :file-library-sync pair))))))

(t/deftest library-link-rolls-back-when-sync-fails
  (let [{:keys [file-id library-id] :as data} (prepare-library-link)
        pair {:file-id file-id :library-file-id library-id}]
    (with-redefs [bfc/write-file-library-sync
                  (fn [conn _]
                    (t/is (some? (db/get* conn :file-library-rel pair)))
                    (throw (ex-info "sync failed" {})))]
      (t/is (thrown-with-msg? Exception #"sync failed" (th/command-raw! data)))
      (t/is (thrown-with-msg? Exception #"sync failed" (th/link-file-to-library* data))))
    (t/is (nil? (th/db-get :file-library-rel pair)))
    (t/is (nil? (th/db-get :file-library-sync pair)))))

(t/deftest library-link-excludes-move-unpublish-and-reverse-link-through-sync
  (let [{:keys [file-id library-id] :as data} (prepare-library-link)
        profile-id (::rpc/profile-id data)
        team       (th/create-team* 2 {:profile-id profile-id})
        project    (th/create-project* 2 {:profile-id profile-id :team-id (:id team)})
        move       {::th/type :move-files ::rpc/profile-id profile-id
                    :ids #{file-id} :project-id (:id project)}
        unpublish  {::th/type :set-file-shared ::rpc/profile-id profile-id
                    :id library-id :is-shared false}
        reverse    (assoc data :file-id library-id :library-id file-id)
        pair       {:file-id file-id :library-file-id library-id}
        inverse    {:file-id library-id :library-file-id file-id}
        write-sync bfc/write-file-library-sync]
    (with-redefs [bfc/write-file-library-sync
                  (fn [conn params]
                    (when (= file-id (:file-id params))
                      (t/is (instance? java.sql.SQLTransientException (:error (th/command! move))))
                      (t/is (instance? java.sql.SQLTransientException (:error (th/command! unpublish))))
                      (t/is (instance? java.sql.SQLTransientException (:error (th/command! reverse)))))
                    (write-sync conn params))]
      (t/is (nil? (:error (th/command! data)))))
    (t/is (th/ex-of-code? (:error (th/command! reverse)) :circular-library-reference))
    (t/is (nil? (th/db-get :file-library-rel inverse)))
    (t/is (nil? (th/db-get :file-library-sync inverse)))
    (t/is (some? (th/db-get :file-library-rel pair)))
    (t/is (some? (th/db-get :file-library-sync pair)))
    (t/is (nil? (:error (th/command! unpublish))))
    (t/is (nil? (th/db-get :file-library-rel pair)))
    (t/is (nil? (th/db-get :file-library-sync pair)))
    (t/is (nil? (:error (th/command! move))))))

(t/deftest link-file-to-library-creates-sync-row
  (let [profile (th/create-profile* 1)
        file1   (th/create-file* 1 {:project-id (:default-project-id profile)
                                    :profile-id (:id profile)
                                    :is-shared true})
        file2   (th/create-file* 2 {:project-id (:default-project-id profile)
                                    :profile-id (:id profile)})
        data    {::th/type :link-file-to-library
                 ::rpc/profile-id (:id profile)
                 :file-id (:id file2)
                 :library-id (:id file1)}
        out     (th/command! data)
        rel     (th/db-get :file-library-rel {:file-id (:id file2)
                                              :library-file-id (:id file1)})
        sync    (th/db-get :file-library-sync {:file-id (:id file2)
                                               :library-file-id (:id file1)})]

    (t/is (nil? (:error out)))
    (t/is (some? rel))
    (t/is (some? sync))
    (t/is (some? (:synced-at sync)))))

(t/deftest link-file-to-library-rejects-cross-team
  ;; N1-08: A file in team2 must not be linked to a library in team1,
  ;; even when the user has edit permissions on both (BOLA / CWE-639).
  (let [prof1  (th/create-profile* 1)
        prof2  (th/create-profile* 2)
        team1  (th/create-team* 1 {:profile-id (:id prof1)})
        team2  (th/create-team* 2 {:profile-id (:id prof2)})
        proj1  (th/create-project* 1 {:profile-id (:id prof1)
                                      :team-id (:id team1)})
        proj2  (th/create-project* 2 {:profile-id (:id prof2)
                                      :team-id (:id team2)})
        lib    (th/create-file* 1 {:project-id (:id proj1)
                                   :profile-id (:id prof1)
                                   :is-shared true})
        file2  (th/create-file* 2 {:project-id (:id proj2)
                                   :profile-id (:id prof2)})]

    ;; Add prof2 as editor to team1 so they have edit access to the library
    (th/db-insert! :team-profile-rel {:team-id (:id team1)
                                      :profile-id (:id prof2)
                                      :is-owner false
                                      :is-admin false
                                      :can-edit true})

    ;; prof2 tries to link file2 (team2) to lib (team1) — must fail
    (let [data {::th/type :link-file-to-library
                ::rpc/profile-id (:id prof2)
                :file-id (:id file2)
                :library-id (:id lib)}
          out  (check-library-locks data [])]
      (t/is (some? (:error out))))))

(t/deftest update-file-library-sync-status-updates-sync-row
  (let [profile  (th/create-profile* 1)
        file1    (th/create-file* 1 {:project-id (:default-project-id profile)
                                     :profile-id (:id profile)
                                     :is-shared true})
        file2    (th/create-file* 2 {:project-id (:default-project-id profile)
                                     :profile-id (:id profile)})
        _        (th/link-file-to-library* {:file-id (:id file2)
                                            :library-id (:id file1)})
        _        (th/db-update! :file-library-sync {:synced-at (ct/in-past "1h")}
                                {:file-id (:id file2) :library-file-id (:id file1)})
        before   (th/db-get :file-library-sync {:file-id (:id file2)
                                                :library-file-id (:id file1)})
        data     {::th/type :update-file-library-sync-status
                  ::rpc/profile-id (:id profile)
                  :file-id (:id file2)
                  :library-id (:id file1)}
        out      (th/command! data)
        after    (th/db-get :file-library-sync {:file-id (:id file2)
                                                :library-file-id (:id file1)})]

    (t/is (nil? (:error out)))
    (t/is (some? before))
    (t/is (some? after))
    (t/is (pos? (compare (:synced-at after) (:synced-at before))))))

(t/deftest update-file-library-sync-status-without-link-does-not-create-sync-row
  (let [profile (th/create-profile* 1)
        file1   (th/create-file* 1 {:project-id (:default-project-id profile)
                                    :profile-id (:id profile)
                                    :is-shared true})
        file2   (th/create-file* 2 {:project-id (:default-project-id profile)
                                    :profile-id (:id profile)})
        data    {::th/type :update-file-library-sync-status
                 ::rpc/profile-id (:id profile)
                 :file-id (:id file2)
                 :library-id (:id file1)}
        out     (th/command! data)
        sync    (th/db-get :file-library-sync {:file-id (:id file2)
                                               :library-file-id (:id file1)})]

    (t/is (some? (:error out)))
    (t/is (nil? sync))))

(defn- prepare-indirect-library
  []
  (let [owner   (th/create-profile* 1)
        params  {:project-id (:default-project-id owner) :profile-id (:id owner)}
        file    (th/create-file* 1 params)
        bridge  (th/create-file* 2 (assoc params :is-shared true))
        project (th/create-project* 1 {:profile-id (:id owner)
                                       :team-id (:default-team-id owner)})
        library (th/create-file* 3 (assoc params :is-shared true :project-id (:id project)))
        pair    {:file-id (:id file) :library-file-id (:id library)}]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id bridge)})
    (th/link-file-to-library* {:file-id (:id bridge) :library-id (:id library)})
    {:owner owner :file file :bridge bridge :library library :pair pair}))

(defn- update-library-sync
  [profile file library]
  (th/command! {::th/type :update-file-library-sync-status
                ::rpc/profile-id (:id profile)
                :file-id (:id file)
                :library-id (:id library)}))

(defn- get-library-inventory
  [profile file]
  (let [out (th/command! {::th/type :get-file-libraries
                          ::rpc/profile-id (:id profile)
                          :file-id (:id file)})]
    (t/is (nil? (:error out)))
    (into {} (map (juxt :id identity)) (:result out))))

(defn- check-direct-libraries
  [owner file expected]
  (let [inventory (get-library-inventory owner file)
        present   (th/command-raw! {::th/type :has-file-libraries
                                    ::rpc/profile-id (:id owner)
                                    :file-id (:id file)})]
    (t/is (= expected (update-vals inventory :is-indirect)))
    (t/is (= (boolean (seq expected)) present))
    (t/is (= (count (filter false? (vals expected))) (:library-count (get-file-stats owner file))))))

(t/deftest direct-library-count-follows-the-link-not-the-library-deadline
  (let [{:keys [owner file bridge library]} (prepare-indirect-library)
        project  (:project-id library)
        expected {(:id bridge) false (:id library) true}]
    (th/db-update! :file {:project-id project} {:id (:id bridge)})
    (check-direct-libraries owner file expected)
    (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id (:id bridge)})
    (check-direct-libraries owner file expected)
    (th/db-update! :file {:deleted-at (ct/in-past "1h")} {:id (:id bridge)})
    (check-direct-libraries owner file expected)
    (th/db-update! :file {:deleted-at nil} {:id (:id bridge)})
    (th/db-update! :project {:deleted-at (ct/in-past "1h")} {:id project})
    (check-direct-libraries owner file expected)
    (th/db-delete! :file-library-rel {:file-id (:id file) :library-file-id (:id bridge)})
    (check-direct-libraries owner file {})))

(t/deftest direct-library-count-excludes-self-and-cross-team-links
  (let [owner (th/create-profile* 1)
        other (th/create-profile* 2)
        file  (th/create-file* 1 {:profile-id (:id owner) :project-id (:default-project-id owner)})
        lib   (th/create-file* 2 {:profile-id (:id other) :project-id (:default-project-id other)
                                  :is-shared true})]
    (th/db-insert! :file-library-rel {:file-id (:id file) :library-file-id (:id file)})
    (th/db-insert! :file-library-rel {:file-id (:id file) :library-file-id (:id lib)})
    (check-direct-libraries owner file {})))

(t/deftest inventory-deduplicates-paths-through-a-marked-library
  (let [{:keys [owner file bridge library pair]} (prepare-indirect-library)
        query {::th/type :get-file-libraries ::rpc/profile-id (:id owner) :file-id (:id file)}]
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id bridge)})
    (th/db-insert! :file-library-rel {:file-id (:id library) :library-file-id (:id file)})
    (let [rows (th/command-raw! query)]
      (t/is (= 2 (count rows)))
      (t/is (= {(:id bridge) false (:id library) true} (into {} (map (juxt :id :is-indirect)) rows))))
    (th/db-insert! :file-library-rel pair)
    (let [rows (th/command-raw! query)]
      (t/is (= 2 (count rows)))
      (t/is (= {(:id bridge) false (:id library) false} (into {} (map (juxt :id :is-indirect)) rows))))))

(t/deftest update-library-sync-persists-indirect-date
  (let [{:keys [owner file library pair]} (prepare-indirect-library)]
    (t/is (nil? (th/db-get :file-library-rel pair)))
    (t/is (nil? (th/db-get :file-library-sync pair)))
    (t/is (nil? (:error (update-library-sync owner file library))))
    (let [entry (get (get-library-inventory owner file) (:id library))
          sync  (th/db-get :file-library-sync pair)]
      (t/is (true? (:is-indirect entry)))
      (t/is (some? (:synced-at sync)))
      (t/is (= (:synced-at sync) (:synced-at entry))))))

(t/deftest update-library-sync-can-traverse-a-marked-intermediary
  (let [{:keys [owner file bridge library pair]} (prepare-indirect-library)]
    (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id (:id bridge)})
    (t/is (some? (get-in (get-library-inventory owner file) [(:id bridge) :deleted-at])))
    (t/is (nil? (:error (update-library-sync owner file library))))
    (t/is (some? (:synced-at (th/db-get :file-library-sync pair))))))

(t/deftest update-library-sync-rejects-a-marked-destination-file
  (let [{:keys [owner file library pair]} (prepare-indirect-library)]
    (th/db-update! :file {:deleted-at (ct/in-future "1h")} {:id (:id library)})
    (t/is (some? (get-in (get-library-inventory owner file) [(:id library) :deleted-at])))
    (t/is (th/ex-of-type? (:error (update-library-sync owner file library)) :not-found))
    (t/is (nil? (th/db-get :file-library-sync pair)))))

(t/deftest update-library-sync-rejects-a-destination-in-a-marked-project
  (let [{:keys [owner file library pair]} (prepare-indirect-library)]
    (th/db-update! :project {:deleted-at (ct/in-future "1h")} {:id (:project-id library)})
    (t/is (some? (get-in (get-library-inventory owner file) [(:id library) :deleted-at])))
    (t/is (th/ex-of-type? (:error (update-library-sync owner file library)) :not-found))
    (t/is (nil? (th/db-get :file-library-sync pair)))))

(defn- grant-library-sync-editor
  [owner file editor]
  (th/db-insert! :team-profile-rel {:team-id (:default-team-id owner)
                                    :profile-id (:id editor)
                                    :is-owner false :is-admin false :can-edit false})
  (th/db-insert! :file-profile-rel {:file-id (:id file) :profile-id (:id editor)
                                    :is-owner false :is-admin false :can-edit true}))

(t/deftest update-library-sync-requires-edit-permission-on-the-library
  (let [{:keys [owner file library pair]} (prepare-indirect-library)
        editor (th/create-profile* 2)]
    (grant-library-sync-editor owner file editor)
    (t/is (contains? (get-library-inventory editor file) (:id library)))
    (t/is (th/ex-of-type? (:error (update-library-sync editor file library)) :not-found))
    (t/is (nil? (th/db-get :file-library-sync pair)))))

(t/deftest update-library-sync-requires-edit-permission-on-the-consumer
  (let [{:keys [owner file library pair]} (prepare-indirect-library)
        editor (th/create-profile* 2)]
    (grant-library-sync-editor owner library editor)
    (t/is (th/ex-of-type? (:error (update-library-sync editor file library)) :not-found))
    (t/is (nil? (th/db-get :file-library-sync pair)))))

(t/deftest update-library-sync-rejects-a-cross-team-destination
  (let [{:keys [owner file bridge library pair]} (prepare-indirect-library)
        team    (th/create-team* 1 {:profile-id (:id owner)})
        project (th/create-project* 2 {:profile-id (:id owner) :team-id (:id team)})]
    (th/db-update! :file {:project-id (:id project)} {:id (:id library)})
    (th/db-insert! :file-library-rel pair)
    (t/is (not (contains? (get-library-inventory owner file) (:id library))))
    (t/is (th/ex-of-type? (:error (update-library-sync owner file library)) :not-found))
    (t/is (nil? (th/db-get :file-library-sync pair)))
    (t/is (some? (th/db-get :file-library-rel {:file-id (:id bridge)
                                               :library-file-id (:id library)})))))

(t/deftest update-library-sync-rejects-a-path-that-leaves-and-reenters-the-team
  (let [{:keys [owner file bridge library pair]} (prepare-indirect-library)
        team    (th/create-team* 1 {:profile-id (:id owner)})
        project (th/create-project* 2 {:profile-id (:id owner) :team-id (:id team)})]
    (th/db-update! :file {:project-id (:id project)} {:id (:id bridge)})
    (t/is (not (contains? (get-library-inventory owner file) (:id library))))
    (t/is (th/ex-of-type? (:error (update-library-sync owner file library)) :not-found))
    (t/is (nil? (th/db-get :file-library-sync pair)))))

(t/deftest update-library-sync-traverses-a-cycle-but-excludes-the-consumer
  (let [{:keys [owner file bridge library pair]} (prepare-indirect-library)
        self-pair {:file-id (:id file) :library-file-id (:id file)}]
    (th/db-insert! :file-library-rel {:file-id (:id bridge) :library-file-id (:id file)})
    (t/is (nil? (:error (update-library-sync owner file library))))
    (t/is (some? (:synced-at (th/db-get :file-library-sync pair))))
    (t/is (th/ex-of-type? (:error (update-library-sync owner file file)) :not-found))
    (t/is (nil? (th/db-get :file-library-sync self-pair)))))

(defn- sync-after-graph-change
  "Let a separate connection commit immediately before acquiring the real
  graph lock in the sync transaction."
  [profile file library change]
  (let [lock-graph lifecycle/lock-team-library-links
        changed    (atom false)]
    (with-redefs [lifecycle/lock-team-library-links
                  (fn [conn team-id]
                    (when (compare-and-set! changed false true)
                      (change))
                    (lock-graph conn team-id))]
      (let [out (update-library-sync profile file library)]
        (t/is @changed)
        out))))

(defn- sync-after-unlink
  [{:keys [owner file bridge library]}]
  (sync-after-graph-change
   owner file library
   (fn []
     (let [out (th/command! {::th/type :unlink-file-from-library
                             ::rpc/profile-id (:id owner)
                             :file-id (:id bridge)
                             :library-id (:id library)})]
       (t/is (nil? (:error out)))))))

(t/deftest update-library-sync-rechecks-edit-permission-under-the-graph-lock
  (let [{:keys [owner file library pair]} (prepare-indirect-library)
        editor (th/create-profile* 2)
        role   {:team-id (:default-team-id owner) :profile-id (:id editor)}]
    (th/db-insert! :team-profile-rel (assoc role :is-owner false :is-admin false :can-edit true))
    (t/is (th/ex-of-type? (:error (sync-after-graph-change editor file library
                                                           #(th/db-update! :team-profile-rel {:can-edit false} role)))
                          :not-found))
    (t/is (nil? (th/db-get :file-library-sync pair)))))

(t/deftest update-library-sync-does-not-create-a-date-after-the-last-path-is-removed
  (let [{:keys [owner file library pair] :as graph} (prepare-indirect-library)]
    (t/is (th/ex-of-type? (:error (sync-after-unlink graph)) :not-found))
    (t/is (nil? (th/db-get :file-library-sync pair)))
    (t/is (not (contains? (get-library-inventory owner file) (:id library))))))

(t/deftest update-library-sync-does-not-advance-a-date-after-the-last-path-is-removed
  (let [{:keys [owner file library pair] :as graph} (prepare-indirect-library)
        before (ct/minus (ct/truncate (ct/now) :seconds) "1h")]
    (th/db-insert! :file-library-sync (assoc pair :synced-at before))
    (t/is (th/ex-of-type? (:error (sync-after-unlink graph)) :not-found))
    (t/is (= before (:synced-at (th/db-get :file-library-sync pair))))
    (t/is (not (contains? (get-library-inventory owner file) (:id library))))))

(t/deftest update-library-sync-keeps-an-alternative-path-after-unlink
  (let [{:keys [owner file library pair] :as graph} (prepare-indirect-library)
        alt (th/create-file* 4 {:profile-id (:id owner)
                                :project-id (:default-project-id owner)
                                :is-shared true})]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id alt)})
    (th/link-file-to-library* {:file-id (:id alt) :library-id (:id library)})
    (t/is (nil? (:error (sync-after-unlink graph))))
    (t/is (true? (get-in (get-library-inventory owner file) [(:id library) :is-indirect])))
    (t/is (some? (:synced-at (th/db-get :file-library-sync pair))))))

(t/deftest update-library-sync-retries-graph-contention-without-writing
  (let [{:keys [owner file library pair]} (prepare-indirect-library)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (lifecycle/lock-team-library-links conn (:default-team-id owner))
                  (t/is (instance? java.sql.SQLTransientException
                                   (:error (update-library-sync owner file library))))))
    (t/is (nil? (th/db-get :file-library-sync pair)))))


(t/deftest deletion
  (let [profile1 (th/create-profile* 1)
        file     (th/create-file* 1 {:project-id (:default-project-id profile1)
                                     :profile-id (:id profile1)})]
    (t/is (= {:admitted 0} (th/run-task! :purge-file-scheduler)))

    ;; query the list of files
    (let [data {::th/type :get-project-files
                ::rpc/profile-id (:id profile1)
                :project-id (:default-project-id profile1)}
          out  (th/command! data)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out)))
      (let [result (:result out)]
        (t/is (= 1 (count result)))))

    ;; Request file to be deleted
    (let [params {::th/type :delete-file
                  :id (:id file)
                  ::rpc/profile-id (:id profile1)}
          out    (th/command! params)]
      (t/is (nil? (:error out))))

    (th/run-pending-jobs)

    ;; query the list of files after soft deletion
    (let [data {::th/type :get-project-files
                ::rpc/profile-id (:id profile1)
                :project-id (:default-project-id profile1)}
          out  (th/command! data)]
      ;; (th/print-result! out)
      (t/is (nil? (:error out)))
      (let [result (:result out)]
        (t/is (= 0 (count result)))))

    (let [data {::th/type :get-file-libraries
                ::rpc/profile-id (:id profile1)
                :file-id (:id file)}
          out  (th/command! data)]
      ;; (th/print-result! out)

      (let [error (:error out)
            error-data (ex-data error)]
        (t/is (th/ex-info? error))
        (t/is (= (:type error-data) :not-found))))

    (t/is (= {:admitted 0} (th/run-task! :purge-file-scheduler)))

    ;; Advance the deadline and run the registered root through the purge queue.
    (purge-root :file (:id file))
    (t/is (nil? (th/db-get :file {:id (:id file)} {::db/remove-deleted false})))

    ;; query the list of file libraries of a after hard deletion
    (let [data {::th/type :get-file-libraries
                ::rpc/profile-id (:id profile1)
                :file-id (:id file)}
          out  (th/command! data)]
      ;; (th/print-result! out)
      (let [error (:error out)
            error-data (ex-data error)]
        (t/is (th/ex-info? error))
        (t/is (= (:type error-data) :not-found))))))

(t/deftest object-thumbnails-ops
  (let [prof (th/create-profile* 1 {:is-active true})
        file (th/create-file* 1 {:profile-id (:id prof)
                                 :project-id (:default-project-id prof)
                                 :is-shared false})
        page-id   (get-in file [:data :pages 0])
        frame1-id (uuid/next)
        shape1-id (uuid/next)
        frame2-id (uuid/next)
        shape2-id (uuid/next)

        changes   [{:type :add-obj
                    :page-id page-id
                    :id frame1-id
                    :parent-id uuid/zero
                    :frame-id uuid/zero
                    :obj (cts/setup-shape
                          {:id frame1-id
                           :use-for-thumbnail? true
                           :name "test-frame1"
                           :type :frame})}
                   {:type :add-obj
                    :page-id page-id
                    :id shape1-id
                    :parent-id frame1-id
                    :frame-id frame1-id
                    :obj (cts/setup-shape
                          {:id shape1-id
                           :name "test-shape1"
                           :type :rect})}
                   {:type :add-obj
                    :page-id page-id
                    :id frame2-id
                    :parent-id uuid/zero
                    :frame-id uuid/zero
                    :obj (cts/setup-shape
                          {:id frame2-id
                           :name "test-frame2"
                           :type :frame})}
                   {:type :add-obj
                    :page-id page-id
                    :id shape2-id
                    :parent-id frame2-id
                    :frame-id frame2-id
                    :obj (cts/setup-shape
                          {:id shape2-id
                           :name "test-shape2"
                           :type :rect})}]]
    ;; Update the file
    (th/update-file! :file-id (:id file) :profile-id (:id prof) :changes changes)

    (t/testing "RPC page query (rendering purposes)"

      ;; Query :page RPC method without passing page-id
      (let [data {::th/type :get-page
                  ::rpc/profile-id (:id prof)
                  :file-id (:id file)
                  :features cfeat/supported-features}
            {:keys [error result] :as out} (th/command! data)]

        ;; (th/print-result! out)
        (t/is (nil? error))
        (t/is (map? result))
        (t/is (contains? result :objects))
        (t/is (contains? (:objects result) frame1-id))
        (t/is (contains? (:objects result) shape1-id))
        (t/is (contains? (:objects result) frame2-id))
        (t/is (contains? (:objects result) shape2-id))
        (t/is (contains? (:objects result) uuid/zero)))

      ;; Query :page RPC method with page-id
      (let [data {::th/type :get-page
                  ::rpc/profile-id (:id prof)
                  :file-id (:id file)
                  :page-id page-id
                  :features cfeat/supported-features}
            {:keys [error result] :as out} (th/command! data)]
        ;; (th/print-result! out)
        (t/is (map? result))
        (t/is (contains? result :objects))
        (t/is (contains? (:objects result) frame1-id))
        (t/is (contains? (:objects result) shape1-id))
        (t/is (contains? (:objects result) frame2-id))
        (t/is (contains? (:objects result) shape2-id))
        (t/is (contains? (:objects result) uuid/zero)))

      ;; Query :page RPC method with page-id and object-id
      (let [data {::th/type :get-page
                  ::rpc/profile-id (:id prof)
                  :file-id (:id file)
                  :page-id page-id
                  :object-id frame1-id
                  :features cfeat/supported-features}
            {:keys [error result] :as out} (th/command! data)]
        ;; (th/print-result! out)
        (t/is (nil? error))
        (t/is (map? result))
        (t/is (contains? result :objects))
        (t/is (contains? (:objects result) frame1-id))
        (t/is (contains? (:objects result) shape1-id))
        (t/is (not (contains? (:objects result) uuid/zero)))
        (t/is (not (contains? (:objects result) frame2-id)))
        (t/is (not (contains? (:objects result) shape2-id))))

      ;; Query :page RPC method with wrong params
      (let [data {::th/type :get-page
                  ::rpc/profile-id (:id prof)
                  :file-id (:id file)
                  :object-id frame1-id
                  :features cfeat/supported-features}
            out  (th/command! data)]

        ;; (th/print-result! out)
        (t/is (not (th/success? out)))
        (let [{:keys [type code]} (-> out :error ex-data)]
          (t/is (= :validation type))
          (t/is (= :params-validation code)))))

    (t/testing "RPC :file-data-for-thumbnail"
      ;; Insert a thumbnail data for the frame-id
      (let [data {::th/type :create-file-object-thumbnail
                  ::rpc/profile-id (:id prof)
                  :file-id (:id file)
                  :object-id (thc/fmt-object-id (:id file) page-id frame1-id "frame")
                  :media {:filename "sample.jpg"
                          :size 7923
                          :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                          :mtype "image/jpeg"}}
            {:keys [error result] :as out} (th/multipart-command! data)]
        (t/is (nil? error))
        (t/is (map? result)))

      ;; Check the result
      (let [data {::th/type :get-file-data-for-thumbnail
                  ::rpc/profile-id (:id prof)
                  :file-id (:id file)
                  :features cfeat/supported-features}
            {:keys [error result] :as out} (th/command! data)]
        ;; (th/print-result! out)
        (t/is (nil? error))
        (t/is (map? result))
        (t/is (contains? result :page))
        (t/is (contains? result :revn))
        (t/is (contains? result :file-id))

        (t/is (= (:id file) (:file-id result)))
        (t/is (uuid? (get-in result [:page :objects frame1-id :thumbnail-id])))
        (t/is (= [] (get-in result [:page :objects frame1-id :shapes]))))

      ;; Delete thumbnail data
      (let [data {::th/type :delete-file-object-thumbnail
                  ::rpc/profile-id (:id prof)
                  :file-id (:id file)
                  :object-id (thc/fmt-object-id (:id file) page-id frame1-id "frame")}
            {:keys [error result] :as out} (th/command! data)]
        ;; (th/print-result! out)
        (t/is (nil? error))
        (t/is (nil? result)))

      ;; Check the result
      (let [data {::th/type :get-file-data-for-thumbnail
                  ::rpc/profile-id (:id prof)
                  :file-id (:id file)
                  :features cfeat/supported-features}
            {:keys [error result] :as out} (th/command! data)]
        ;; (th/print-result! out)
        (t/is (map? result))
        (t/is (contains? result :page))
        (t/is (contains? result :revn))
        (t/is (contains? result :file-id))
        (t/is (= (:id file) (:file-id result)))
        (t/is (nil? (get-in result [:page :objects frame1-id :thumbnail])))
        (t/is (not= [] (get-in result [:page :objects frame1-id :shapes])))))

    (t/testing "TASK :file-gc"

      ;; insert object snapshot for known frame
      (let [data {::th/type :create-file-object-thumbnail
                  ::rpc/profile-id (:id prof)
                  :file-id (:id file)
                  :object-id (thc/fmt-object-id (:id file) page-id frame1-id "frame")
                  :media {:filename "sample.jpg"
                          :size 7923
                          :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                          :mtype "image/jpeg"}}
            {:keys [error result] :as out} (th/multipart-command! data)]
        (t/is (nil? error))
        (t/is (map? result)))

      ;; Wait to file be ellegible for GC
      (th/sleep 300)

      ;; run the task
      (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))

      ;; check that object thumbnails are still here
      (let [rows (th/db-query :file-tagged-object-thumbnail {:file-id (:id file)})]
        ;; (app.common.pprint/pprint rows)
        (t/is (= 1 (count rows))))

      ;; insert object snapshot for for unknown frame
      (let [data {::th/type :create-file-object-thumbnail
                  ::rpc/profile-id (:id prof)
                  :file-id (:id file)
                  :object-id (thc/fmt-object-id (:id file) page-id (uuid/next) "frame")
                  :media {:filename "sample.jpg"
                          :size 7923
                          :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                          :mtype "image/jpeg"}}
            {:keys [error result] :as out} (th/multipart-command! data)]
        (t/is (nil? error))
        (t/is (map? result)))

      ;; Mark file as modified
      (th/db-exec! ["update file set has_media_trimmed=false where id=?" (:id file)])

      ;; check that we have all object thumbnails
      (let [rows (th/db-query :file-tagged-object-thumbnail {:file-id (:id file)})]
        ;; (app.common.pprint/pprint rows)
        (t/is (= 2 (count rows))))

      ;; run the task again
      (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))

      ;; check that we have all object thumbnails
      (let [rows (th/db-query :file-tagged-object-thumbnail {:file-id (:id file)})]
        ;; (app.common.pprint/pprint rows)
        (t/is (= 2 (count rows))))


      ;; Both known and unknown frame thumbnails remain live.
      (let [rows (th/db-query :file-tagged-object-thumbnail {:file-id (:id file)})]
        (t/is (= 2 (count rows)))
        (t/is (= 2 (count (remove :deleted-at rows)))))

      ;; Neither thumbnail is marked, and unchanged pages keep their IDs.
      (t/is (= {:processed 0} (th/run-task! :purge-file-assets)))


      (let [rows (th/db-query :file-tagged-object-thumbnail {:file-id (:id file)})]
        ;; (app.common.pprint/pprint rows)
        (t/is (= 2 (count rows)))))))

(t/deftest file-data-for-thumbnail-frame-on-other-page
  (let [prof     (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id prof)
                                     :project-id (:default-project-id prof)
                                     :is-shared false})
        page1-id (get-in file [:data :pages 0])
        page2-id (uuid/next)
        rect-id  (uuid/next)
        frame-id (uuid/next)

        get-data (fn []
                   (th/command! {::th/type :get-file-data-for-thumbnail
                                 ::rpc/profile-id (:id prof)
                                 :file-id (:id file)
                                 :features cfeat/supported-features}))]

    (th/update-file! :file-id (:id file)
                     :profile-id (:id prof)
                     :changes [{:type :add-obj
                                :page-id page1-id
                                :id rect-id
                                :parent-id uuid/zero
                                :frame-id uuid/zero
                                :obj (cts/setup-shape
                                      {:id rect-id
                                       :name "rect"
                                       :type :rect})}
                               {:type :add-page
                                :id page2-id
                                :name "page 2"}
                               {:type :add-obj
                                :page-id page2-id
                                :id frame-id
                                :parent-id uuid/zero
                                :frame-id uuid/zero
                                :obj (cts/setup-shape
                                      {:id frame-id
                                       :name "frame"
                                       :type :frame})}])

    (t/testing "no marked frame falls back to the first page"
      (let [{:keys [error result]} (get-data)]
        (t/is (nil? error))
        (t/is (= page1-id (get-in result [:page :id])))
        (t/is (nil? (get-in result [:page :thumbnail-frame-id])))
        (t/is (contains? (get-in result [:page :objects]) rect-id))))

    (th/update-file! :file-id (:id file)
                     :profile-id (:id prof)
                     :revn 1
                     :changes [{:type :mod-obj
                                :page-id page2-id
                                :id frame-id
                                :operations [{:type :set
                                              :attr :use-for-thumbnail
                                              :val true}]}])

    (t/testing "marked frame on another page is used"
      (let [{:keys [error result]} (get-data)]
        (t/is (nil? error))
        (t/is (= page2-id (get-in result [:page :id])))
        (t/is (= frame-id (get-in result [:page :thumbnail-frame-id])))
        (t/is (contains? (get-in result [:page :objects]) frame-id))))))

(t/deftest file-thumbnail-ops
  (let [prof (th/create-profile* 1 {:is-active true})
        file (th/create-file* 1 {:profile-id (:id prof)
                                 :project-id (:default-project-id prof)
                                 :revn 2
                                 :vern 0
                                 :is-shared false})]

    (t/testing "create a file thumbnail"
      ;; insert object snapshot for known frame
      (let [data {::th/type :create-file-thumbnail
                  ::rpc/profile-id (:id prof)
                  :file-id (:id file)
                  :revn 1
                  :media {:filename "sample.jpg"
                          :size 7923
                          :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                          :mtype "image/jpeg"}}
            {:keys [error result] :as out} (th/multipart-command! data)]

        ;; (th/print-result! out)
        (t/is (nil? error))
        (t/is (map? result)))

      ;; insert another thumbnail with different revn
      (let [data {::th/type :create-file-thumbnail
                  ::rpc/profile-id (:id prof)
                  :file-id (:id file)
                  :revn 2
                  :media {:filename "sample.jpg"
                          :size 7923
                          :path (th/tempfile "backend_tests/test_files/sample2.jpg")
                          :mtype "image/jpeg"}}
            {:keys [error result] :as out} (th/multipart-command! data)]

        ;; (th/print-result! out)
        (t/is (nil? error))
        (t/is (map? result)))

      (let [rows (th/db-query :file-thumbnail {:file-id (:id file)})]
        (t/is (= 2 (count rows)))))

    (t/testing "file GC retains both thumbnail revisions"
      (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))
      (t/is (= {:processed 0} (th/run-task! :purge-file-assets)))

      (let [rows (th/db-query :file-thumbnail {:file-id (:id file) :deleted-at nil})]
        (t/is (= #{1 2} (into #{} (map :revn) rows)))
        (t/is (= 1 (count (into #{} (map :media-id) rows))))))))

;; TODO(P13): Re-enable after offload can process files with retained bases.
#_(t/deftest file-tiered-storage
    (let [profile (th/create-profile* 1)
          file    (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)
                                      :is-shared false})

          page-id  (uuid/random)
          shape-id (uuid/random)
          sobject  (volatile! nil)]

      ;; Preventive file-gc
      (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))

      ;; Check the number of fragments before adding the page
      (let [rows (th/db-query :file-data {:file-id (:id file) :type "fragment"})]
        (t/is (= 1 (count rows)))
        (t/is (every? #(some? (:data %)) rows)))

      ;; Mark the file ellegible again for GC
      (th/db-update! :file
                     {:has-media-trimmed false}
                     {:id (:id file)})

      ;; Run FileGC again, with tiered storage activated
      (with-redefs [app.config/flags (conj app.config/flags :tiered-file-data-storage)]
        (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)}))))

      ;; The FileGC task will schedule an inner taskq
      (th/run-pending-jobs)

      (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:hours 3}))]
                  (th/run-task! :storage-gc-touched {}))]
        (t/is (= 2 (:freeze res)))
        (t/is (= 0 (:delete res))))

      ;; Check the number of fragments before adding the page
      (let [rows (th/db-query :file-data {:file-id (:id file) :type "fragment"})]
        ;; (pp/pprint rows)
        (t/is (= 1 (count rows)))
        (t/is (every? #(nil? (:data %)) rows))
        (t/is (every? #(= "storage" (:backend %)) rows)))

      (let [file    (th/db-get :file-data {:id (:id file) :type "main"})
            storage (sto/resolve th/*system*)]
        ;; (pp/pprint file)
        (t/is (= "storage" (:backend file)))
        (t/is (nil? (:data file)))

        (let [sobj (sto/get-object storage (:storage-object-id file))]
          (vreset! sobject sobj)
          ;; (pp/pprint (meta sobj))
          (t/is (= "file-data" (:bucket (meta sobj))))
          (t/is (= (:id file) (:file-id (meta sobj))))))

      ;; Add shape to page that should load from cold storage again into the hot storage (db)
      (update-file!
       :file-id (:id file)
       :profile-id (:id profile)
       :revn 0
       :vern 0
       :changes
       [{:type :add-page
         :name "test"
         :id page-id}])

      ;; Check the number of fragments
      (let [[row1 row2 :as rows]
            (th/db-query :file-data
                         {:file-id (:id file)
                          :type "fragment"}
                         {:order-by [:created-at]})]
        ;; (pp/pprint rows)
        (t/is (= 2 (count rows)))
        (t/is (nil? (:data row1)))
        (t/is (= "storage" (:backend row1)))
        (t/is (bytes? (:data row2)))
        (t/is (= "db" (:backend row2))))


      ;; The file-gc should mark for remove unused fragments
      (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))

      ;; The file-gc only marks fragments nothing references: the live
      ;; pages keep their ids (no churn re-persist), row1 stays alive on
      ;; cold storage pinned by the automatic snapshot, row2 is the new
      ;; hot page.
      (let [[row1 row2 :as rows]
            (th/db-query :file-data
                         {:file-id (:id file)
                          :type "fragment"}
                         {:order-by [:created-at]})]
        ;; (pp/pprint rows)
        ;; No churn: live pages keep their ids, so there are no
        ;; re-persisted duplicates and nothing is marked. row1 stays on
        ;; cold storage pinned by the automatic snapshot.
        (t/is (= 2 (count rows)))

        (t/is (nil? (:data row1)))
        (t/is (nil? (:deleted-at row1)))
        (t/is (= "storage" (:backend row1)))

        (t/is (bytes? (:data row2)))
        (t/is (= "db" (:backend row2)))
        (t/is (nil? (:deleted-at row2))))

      (let [rows (th/db-query :file-data {:file-id (:id file) :type "fragment"})]
        ;; 2 rows (was 3): the snapshot-pinned offloaded fragment plus
        ;; the single live hot row. No churn duplicates.
        (t/is (= 2 (count rows)))
        (t/is (= 1 (count (filter #(bytes? (:data %)) rows))))
        (t/is (= 1 (count (filter #(= "storage" (:backend %)) rows))))
        (t/is (= 1 (count (filter #(= "db" (:backend %)) rows)))))

      ;; storage-gc-touched marks the replaced main payload object for deletion.
      (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:hours 3}))]
                  (th/run-task! :storage-gc-touched {}))]
        (t/is (= 0 (:freeze res)))
        ;; The pinned fragment's object is still referenced.
        (t/is (= 1 (:delete res))))

      (let [storage (sto/resolve th/*system*)]
        (t/is (uuid? (:id @sobject)))
        (t/is (nil? (sto/get-object storage (:id @sobject)))))))

(t/deftest file-gc-preserves-deleted-components-without-local-instances
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})

        s-id-1  (uuid/random)
        s-id-2  (uuid/random)
        c-id    (uuid/random)

        page-id (first (get-in file [:data :pages]))]

    (let [rows (th/db-query :file-data {:file-id (:id file)
                                        :type "fragment"
                                        :deleted-at nil})]
      (t/is (= (count rows) 1)))

    ;; Update file inserting new component
    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :add-obj
       :page-id page-id
       :id s-id-1
       :parent-id uuid/zero
       :frame-id uuid/zero
       :obj (cts/setup-shape
             {:id s-id-1
              :name "Board"
              :frame-id uuid/zero
              :parent-id uuid/zero
              :type :frame
              :main-instance true
              :component-root true
              :component-file (:id file)
              :component-id c-id})}

      {:type :add-obj
       :page-id page-id
       :id s-id-2
       :parent-id uuid/zero
       :frame-id uuid/zero
       :obj (cts/setup-shape
             {:id s-id-2
              :name "Board"
              :frame-id uuid/zero
              :parent-id uuid/zero
              :type :frame
              :main-instance false
              :component-root true
              :component-file (:id file)
              :component-id c-id})}

      {:type :add-component
       :path ""
       :name "Board"
       :main-instance-id s-id-1
       :main-instance-page page-id
       :id c-id
       :anotation nil}])

    ;; Run the task again
    (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))

    ;; Retrieve file and check trimmed attribute
    (let [row (th/db-get :file {:id (:id file)})]
      (t/is (true? (:has-media-trimmed row))))

    ;; Check that component exists
    (let [data {::th/type :get-file
                ::rpc/profile-id (:id profile)
                :id (:id file)}
          out  (th/command! data)]

      (t/is (th/success? out))
      (let [result     (:result out)
            component (get-in result [:data :components c-id])]

        (t/is (some? component))
        (t/is (nil? (:objects component)))))

    ;; Now proceed to delete a component
    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :del-component
       :id c-id}
      {:type :del-obj
       :page-id page-id
       :id s-id-1
       :ignore-touched true}])

    ;; ;; Check that component is marked as deleted
    (let [data {::th/type :get-file
                ::rpc/profile-id (:id profile)
                :id (:id file)}
          out  (th/command! data)]

      (t/is (th/success? out))
      (let [result (:result out)
            component (get-in result [:data :components c-id])]
        (t/is (true? (:deleted component)))
        (t/is (some? (not-empty (:objects component))))))

    ;; Re-run the file-gc task
    (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))
    (let [row (th/db-get :file {:id (:id file)})]
      (t/is (true? (:has-media-trimmed row))))

    ;; Check that component is still there after file-gc task
    (let [data {::th/type :get-file
                ::rpc/profile-id (:id profile)
                :id (:id file)}
          out  (th/command! data)]

      (t/is (th/success? out))
      (let [result (:result out)
            component (get-in result [:data :components c-id])]
        (t/is (true? (:deleted component)))
        (t/is (some? (not-empty (:objects component))))))

    ;; Now delete the last instance using deleted component
    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :del-obj
       :page-id page-id
       :id s-id-2
       :ignore-touched true}])

    (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))

    ;; The deleted component stays available even without a live instance.
    (let [data {::th/type :get-file
                ::rpc/profile-id (:id profile)
                :id (:id file)}
          out  (th/command! data)]

      (t/is (th/success? out))
      (let [component (get-in out [:result :data :components c-id])]
        (t/is (true? (:deleted component)))
        (t/is (seq (:objects component)))))))

(t/deftest file-gc-preserves-deleted-library-components-without-remote-instances
  (let [profile (th/create-profile* 1)
        file-1  (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true})

        file-2  (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})

        s-id-1  (uuid/random)
        s-id-2  (uuid/random)
        c-id    (uuid/random)

        f1-page-id (first (get-in file-1 [:data :pages]))
        f2-page-id (first (get-in file-2 [:data :pages]))]

    (th/link-file-to-library* {:file-id (:id file-2) :library-id (:id file-1)})

    ;; Update file library inserting new component
    (update-file!
     :file-id (:id file-1)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :add-obj
       :page-id f1-page-id
       :id s-id-1
       :parent-id uuid/zero
       :frame-id uuid/zero
       :obj (cts/setup-shape
             {:id s-id-1
              :name "Board"
              :frame-id uuid/zero
              :parent-id uuid/zero
              :type :frame
              :main-instance true
              :component-root true
              :component-file (:id file-1)
              :component-id c-id})}
      {:type :add-component
       :path ""
       :name "Board"
       :main-instance-id s-id-1
       :main-instance-page f1-page-id
       :id c-id
       :anotation nil}])

    ;; Instanciate a component in a different file
    (update-file!
     :file-id (:id file-2)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :add-obj
       :page-id f2-page-id
       :id s-id-2
       :parent-id uuid/zero
       :frame-id uuid/zero
       :obj (cts/setup-shape
             {:id s-id-2
              :name "Board"
              :frame-id uuid/zero
              :parent-id uuid/zero
              :type :frame
              :main-instance false
              :component-root true
              :component-file (:id file-1)
              :component-id c-id})}])

    ;; Run the file-gc on file and library
    (t/is (true? (th/run-legacy-file-gc {:file-id (:id file-1)})))
    (t/is (true? (th/run-legacy-file-gc {:file-id (:id file-2)})))

    ;; Check that component exists
    (let [data {::th/type :get-file
                ::rpc/profile-id (:id profile)
                :id (:id file-1)}
          out  (th/command! data)]

      (t/is (th/success? out))
      (let [result     (:result out)
            component (get-in result [:data :components c-id])]

        (t/is (some? component))
        (t/is (nil? (:objects component)))))

    ;; Now proceed to delete a component
    (update-file!
     :file-id (:id file-1)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :del-component
       :id c-id}
      {:type :del-obj
       :page-id f1-page-id
       :id s-id-1
       :ignore-touched true}])

    ;; Check that component is marked as deleted
    (let [data {::th/type :get-file
                ::rpc/profile-id (:id profile)
                :id (:id file-1)}
          out  (th/command! data)]

      (t/is (th/success? out))
      (let [result (:result out)
            component (get-in result [:data :components c-id])]
        (t/is (true? (:deleted component)))
        (t/is (some? (not-empty (:objects component))))))

    ;; Re-run the file-gc task
    (t/is (true? (th/run-legacy-file-gc {:file-id (:id file-1)})))

    ;; Check that component is still there after file-gc task
    (let [data {::th/type :get-file
                ::rpc/profile-id (:id profile)
                :id (:id file-1)}
          out  (th/command! data)]

      (t/is (th/success? out))
      (let [result (:result out)
            component (get-in result [:data :components c-id])]
        (t/is (true? (:deleted component)))
        (t/is (some? (not-empty (:objects component))))))

    ;; Now delete the last instance using deleted component
    (update-file!
     :file-id (:id file-2)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :del-obj
       :page-id f2-page-id
       :id s-id-2
       :ignore-touched true}])

    (t/is (true? (th/run-legacy-file-gc {:file-id (:id file-1)})))

    ;; The library keeps the deleted component after its last remote instance goes away.
    (let [data {::th/type :get-file
                ::rpc/profile-id (:id profile)
                :id (:id file-1)}
          out  (th/command! data)]

      (t/is (th/success? out))
      (let [component (get-in out [:result :data :components c-id])]
        (t/is (true? (:deleted component)))
        (t/is (seq (:objects component)))))))




(defn add-file-media-object
  [& {:keys [profile-id file-id]}]
  (let [mfile  {:filename "sample.jpg"
                :path (th/tempfile "backend_tests/test_files/sample.jpg")
                :mtype "image/jpeg"
                :size 312043}
        params {::th/type :upload-file-media-object
                ::rpc/profile-id profile-id
                :file-id file-id
                :is-local true
                :name "testfile"
                :content mfile}
        out    (th/multipart-command! params)]

    ;; (th/print-result! out)
    (t/is (nil? (:error out)))
    (:result out)))



(t/deftest file-gc-with-media-assets-and-deleted-library
  (let [storage (:app.storage/storage th/*system*)
        profile (th/create-profile* 1)

        file-1  (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true})

        file-2  (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})

        fmedia  (add-file-media-object :profile-id (:id profile) :file-id (:id file-1))


        rel     (th/link-file-to-library*
                 {:file-id (:id file-2)
                  :library-id (:id file-1)})

        s-id-1  (uuid/random)
        s-id-2  (uuid/random)
        c-id    (uuid/random)

        f1-page-id (first (get-in file-1 [:data :pages]))
        f2-page-id (first (get-in file-2 [:data :pages]))

        fills
        [{:fill-image
          {:id (:id fmedia)
           :name "test"
           :mtype "image/jpeg"
           :width 200
           :height 200}}]]

    ;; Update file library inserting new component
    (update-file!
     :file-id (:id file-1)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :add-obj
       :page-id f1-page-id
       :id s-id-1
       :parent-id uuid/zero
       :frame-id uuid/zero
       :obj (cts/setup-shape
             {:id s-id-1
              :name "Board"
              :frame-id uuid/zero
              :parent-id uuid/zero
              :type :frame
              :fills fills
              :main-instance true
              :component-root true
              :component-file (:id file-1)
              :component-id c-id})}
      {:type :add-component
       :path ""
       :name "Board"
       :main-instance-id s-id-1
       :main-instance-page f1-page-id
       :id c-id
       :anotation nil}])

    ;; Instanciate a component in a different file
    (update-file!
     :file-id (:id file-2)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :add-obj
       :page-id f2-page-id
       :id s-id-2
       :parent-id uuid/zero
       :frame-id uuid/zero
       :obj (cts/setup-shape
             {:id s-id-2
              :name "Board"
              :frame-id uuid/zero
              :parent-id uuid/zero
              :type :frame
              :fills fills
              :main-instance false
              :component-root true
              :component-file (:id file-1)
              :component-id c-id})}])

    ;; Check that file media object references are present for both objects
    ;; the original one and the instance.
    (let [rows (th/db-exec! ["SELECT * FROM file_media_object ORDER BY created_at ASC"])]
      (t/is (= 2 (count rows)))
      (t/is (= (:id file-1) (:file-id (get rows 0))))
      (t/is (= (:id file-2) (:file-id (get rows 1))))
      (t/is (every? (comp nil? :deleted-at) rows)))

    ;; Check if the underlying media reference on shape is different
    ;; from the instantiation
    (let [data {::th/type :get-file
                ::rpc/profile-id (:id profile)
                :id (:id file-2)}
          out  (th/command! data)]

      (t/is (th/success? out))
      (let [result (:result out)
            fill   (get-in result [:data :pages-index f2-page-id :objects s-id-2 :fills 0 :fill-image])]
        (t/is (some? fill))
        (t/is (not= (:id fill) (:id fmedia)))))

    ;; Run the file-gc on file and library
    (t/is (true? (th/run-legacy-file-gc {:file-id (:id file-1)})))
    (t/is (true? (th/run-legacy-file-gc {:file-id (:id file-2)})))

    ;; Deleting the library keeps its media until the file is purged.
    (let [data {::th/type :delete-file
                ::rpc/profile-id (:id profile)
                :id (:id file-1)}
          out  (th/command! data)]
      (t/is (th/success? out)))

    (let [rows (th/db-exec! ["SELECT * FROM file_media_object ORDER BY created_at ASC"])]
      ;; (pp/pprint rows)
      (t/is (= 2 (count rows)))

      (t/is (= (:id file-1) (:file-id (get rows 0))))
      (t/is (nil? (:deleted-at (get rows 0))))

      (t/is (= (:id file-2) (:file-id (get rows 1))))
      (t/is (nil? (:deleted-at (get rows 1)))))

    (purge-root :file (:id file-1))

    (let [rows (th/db-exec! ["SELECT * FROM file_media_object ORDER BY created_at ASC"])]
      (t/is (= 1 (count rows)))
      (t/is (= (:id file-2) (:file-id (get rows 0))))
      (t/is (every? (comp nil? :deleted-at) rows)))))

(defn- create-library-copy
  "Create a shared library with a component and a file using it with a copy
  of it. Returns the profile, both files and the ids involved."
  []
  (let [profile (th/create-profile* 1)
        params  {:profile-id (:id profile)
                 :project-id (:default-project-id profile)}
        library (th/create-file* 1 (assoc params :is-shared true))
        file    (th/create-file* 2 params)
        c-id    (uuid/random)
        main-id (uuid/random)
        inst-id (uuid/random)
        l-page  (first (get-in library [:data :pages]))
        f-page  (first (get-in file [:data :pages]))]
    (th/link-file-to-library* {:file-id (:id file)
                               :library-id (:id library)})

    (update-file!
     :file-id (:id library)
     :profile-id (:id profile)
     :changes
     [{:type :add-obj
       :page-id l-page
       :id main-id
       :parent-id uuid/zero
       :frame-id uuid/zero
       :obj (cts/setup-shape
             {:id main-id
              :name "Board"
              :frame-id uuid/zero
              :parent-id uuid/zero
              :type :frame
              :main-instance true
              :component-root true
              :component-file (:id library)
              :component-id c-id})}
      {:type :add-component
       :path ""
       :name "Board"
       :main-instance-id main-id
       :main-instance-page l-page
       :id c-id
       :anotation nil}])

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :changes
     [{:type :add-obj
       :page-id f-page
       :id inst-id
       :parent-id uuid/zero
       :frame-id uuid/zero
       :obj (cts/setup-shape
             {:id inst-id
              :name "Board"
              :frame-id uuid/zero
              :parent-id uuid/zero
              :type :frame
              :main-instance false
              :component-root true
              :component-file (:id library)
              :component-id c-id})}])

    {:profile profile :library library :file file
     :c-id c-id :inst-id inst-id :f-page f-page}))

(defn- check-component-was-not-absorbed
  [{:keys [profile file library c-id inst-id f-page]}]
  (let [out (th/command! {::th/type :get-file
                          ::rpc/profile-id (:id profile)
                          :id (:id file)})]
    (t/is (th/success? out))
    (t/is (nil? (get-in out [:result :data :components c-id])))
    (t/is (= (:id library)
             (get-in out [:result :data :pages-index f-page :objects inst-id :component-file])))))

(t/deftest unpublish-library-removes-the-link-without-absorbing-its-components
  (let [{:keys [profile file library] :as setup} (create-library-copy)
        link {:file-id (:id file) :library-file-id (:id library)}]
    (t/is (th/success? (th/command! {::th/type :set-file-shared
                                     ::rpc/profile-id (:id profile)
                                     :id (:id library)
                                     :is-shared false})))
    (t/is (nil? (th/db-get :file-library-rel link)))
    (check-component-was-not-absorbed setup)))

(t/deftest delete-shared-library-keeps-the-link-until-purge-without-absorbing-its-components
  (let [{:keys [profile file library] :as setup} (create-library-copy)
        link {:file-id (:id file) :library-file-id (:id library)}]
    (t/is (th/success? (th/command! {::th/type :delete-file
                                     ::rpc/profile-id (:id profile)
                                     :id (:id library)})))
    (t/is (some? (th/db-get :file-library-rel link)))
    (purge-root :file (:id library))
    (t/is (nil? (th/db-get :file-library-rel link)))
    (check-component-was-not-absorbed setup)))

(t/deftest delete-shared-library-with-storage-file-data
  (binding [cf/config (assoc cf/config :file-data-backend "storage")]
    ;; Keep this test focused on the storage-backed file-data fix: create
    ;; the files without the fdata/pointer-map optimization so the data is
    ;; stored as a single object and no separate fragments are involved.
    (with-redefs [cfeat/get-enabled-features
                  (fn [& _] (disj cfeat/supported-features "fdata/pointer-map"))]
      (let [profile (th/create-profile* 1)
            params  {:profile-id (:id profile)
                     :project-id (:default-project-id profile)}
            library (th/create-file* 1 (assoc params :is-shared true))
            file    (th/create-file* 2 params)
            c-id    (uuid/random)
            main-id (uuid/random)
            inst-id (uuid/random)
            l-page  (first (get-in library [:data :pages]))
            f-page  (first (get-in file [:data :pages]))]
        (th/link-file-to-library* {:file-id (:id file)
                                   :library-id (:id library)})

        ;; Add a component and an instance referencing the library.
        (update-file!
         :file-id (:id library)
         :profile-id (:id profile)
         :revn 0
         :vern 0
         :changes
         [{:type :add-obj
           :page-id l-page
           :id main-id
           :parent-id uuid/zero
           :frame-id uuid/zero
           :obj (cts/setup-shape
                 {:id main-id
                  :name "Board"
                  :frame-id uuid/zero
                  :parent-id uuid/zero
                  :type :frame
                  :main-instance true
                  :component-root true
                  :component-file (:id library)
                  :component-id c-id})}
          {:type :add-component
           :path ""
           :name "Board"
           :main-instance-id main-id
           :main-instance-page l-page
           :id c-id
           :anotation nil}])

        (update-file!
         :file-id (:id file)
         :profile-id (:id profile)
         :revn 0
         :vern 0
         :changes
         [{:type :add-obj
           :page-id f-page
           :id inst-id
           :parent-id uuid/zero
           :frame-id uuid/zero
           :obj (cts/setup-shape
                 {:id inst-id
                  :name "Board"
                  :frame-id uuid/zero
                  :parent-id uuid/zero
                  :type :frame
                  :main-instance false
                  :component-root true
                  :component-file (:id library)
                  :component-id c-id})}])

        ;; Ensure the test exercises storage reads for both files.
        (let [rows (th/db-exec! ["SELECT backend, data FROM file_data WHERE type = 'main'"])]
          (t/is (= 2 (count rows)))
          (t/is (every? #(= "storage" (:backend %)) rows))
          (t/is (every? (comp nil? :data) rows)))

        ;; Baseline revn after adding the instance to the file.
        (let [baseline (get-in (th/command! {::th/type :get-file
                                             ::rpc/profile-id (:id profile)
                                             :id (:id file)})
                               [:result :revn])]
          (t/is (th/success? (th/command! {::th/type :delete-file
                                           ::rpc/profile-id (:id profile)
                                           :id (:id library)})))
          (th/run-pending-jobs)

          (let [deleted (db/get* th/*pool* :file {:id (:id library)}
                                 {::db/remove-deleted false})
                out     (th/command! {::th/type :get-file
                                      ::rpc/profile-id (:id profile)
                                      :id (:id file)})]
            (t/is (some? (:deleted-at deleted)))
            (t/is (true? (:is-shared deleted)))
            (t/is (th/success? out))
            (t/is (= baseline (get-in out [:result :revn])))
            (t/is (= (:id file) (get-in out [:result :data :id])))

            (t/is (nil? (get-in out [:result :data :components c-id])))
            (t/is (= (:id library)
                     (get-in out [:result :data :pages-index f-page
                                  :objects inst-id :component-file])))))))))

(defn- prepare-tokens-library
  "A shared library with a tokens lib, a file linked to it that uses it
  as its tokens source, and another linked file that does not."
  [profile]
  (let [set-id     (uuid/next)
        theme-id   (uuid/next)
        tokens-lib (-> (ctob/make-tokens-lib)
                       (ctob/add-set (ctob/make-token-set :id set-id :name "test-set"))
                       (ctob/add-theme (ctob/make-token-theme :id theme-id
                                                              :name "test-theme"
                                                              :sets #{"test-set"}))
                       (ctob/add-token set-id (ctob/make-token :name "token-radius"
                                                               :type :border-radius
                                                               :value 10)))
        params     {:profile-id (:id profile)
                    :project-id (:default-project-id profile)}
        library    (th/create-file* 1 (assoc params :is-shared true))
        file       (th/create-file* 2 params)
        other      (th/create-file* 3 params)]

    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (th/link-file-to-library* {:file-id (:id other) :library-id (:id library)})

    (update-file!
     :file-id (:id library)
     :profile-id (:id profile)
     :changes
     (-> (pcb/empty-changes nil)
         (pcb/with-library-data (:data library))
         (pcb/set-tokens-lib tokens-lib)
         (:redo-changes)))

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :changes
     (-> (pcb/empty-changes nil)
         (pcb/with-library-data (:data file))
         (pcb/set-tokens-source (:id library))
         (pcb/set-tokens-status (ctos/make-tokens-status :active-theme-ids #{theme-id}
                                                         :active-set-ids #{set-id}))
         (:redo-changes)))

    {:library library :file file :other other :tokens-lib tokens-lib}))

(defn- update-file-response
  [profile-id file-id changes]
  (th/command! {::th/type :update-file-v2
                ::rpc/profile-id profile-id
                :id file-id
                :session-id (uuid/random)
                :revn 0
                :vern 0
                :features cfeat/supported-features
                :commits [(th/editor-commit changes)]}))

(t/deftest update-file-rejects-tokens-source-from-another-team
  (let [profile (th/create-profile* 1)
        other   (th/create-profile* 2)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        foreign (th/create-file* 2 {:profile-id (:id other)
                                    :project-id (:default-project-id other)})
        before  (bfc/get-file th/*system* (:id file))
        out     (update-file-response
                 (:id profile)
                 (:id file)
                 [{:type :set-tokens-source
                   :file-id (:id file)
                   :library-id (:id foreign)}])
        error   (:error out)
        after   (bfc/get-file th/*system* (:id file))]

    (t/is (th/ex-info? error))
    (t/is (= :not-found (:type (ex-data error))))
    (t/is (= :object-not-found (:code (ex-data error))))
    (t/is (= (:revn before) (:revn after)))
    (t/is (nil? (cfo/get-tokens-source (:data after))))))

(t/deftest update-file-rejects-missing-tokens-source
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        before  (bfc/get-file th/*system* (:id file))
        out     (update-file-response
                 (:id profile)
                 (:id file)
                 [{:type :set-tokens-source
                   :file-id (:id file)
                   :library-id (uuid/next)}])
        error   (:error out)
        after   (bfc/get-file th/*system* (:id file))]

    (t/is (th/ex-info? error))
    (t/is (= :not-found (:type (ex-data error))))
    (t/is (= :object-not-found (:code (ex-data error))))
    (t/is (= (:revn before) (:revn after)))
    (t/is (nil? (cfo/get-tokens-source (:data after))))))

(t/deftest update-file-rejects-deleted-tokens-source
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        library (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true})
        _       (th/db-update! :file
                               {:deleted-at (ct/in-future {:days 7})}
                               {:id (:id library)})
        out     (update-file-response
                 (:id profile)
                 (:id file)
                 [{:type :set-tokens-source
                   :file-id (:id file)
                   :library-id (:id library)}])
        error   (:error out)
        after   (bfc/get-file th/*system* (:id file))]

    (t/is (th/ex-info? error))
    (t/is (= :not-found (:type (ex-data error))))
    (t/is (= :object-not-found (:code (ex-data error))))
    (t/is (nil? (cfo/get-tokens-source (:data after))))))

(t/deftest update-file-accepts-own-tokens-source
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        out     (update-file-response
                 (:id profile)
                 (:id file)
                 [{:type :set-tokens-source
                   :file-id (:id file)
                   :library-id (:id file)}])
        after   (bfc/get-file th/*system* (:id file))]

    (t/is (nil? (:error out)))
    (t/is (nil? (cfo/get-tokens-source (:data after))))))

(t/deftest delete-shared-library-preserves-its-tokens-link
  (let [profile (th/create-profile* 1)
        {:keys [library file]} (prepare-tokens-library profile)
        out     (th/command! {::th/type :delete-file
                              ::rpc/profile-id (:id profile)
                              :id (:id library)})]
    (t/is (nil? (:error out)))

    (t/is (not (empty? (th/db-query :file-library-rel {:library-file-id (:id library)}))))
    (t/is (= (:id library)
             (cfo/get-tokens-source (:data (bfc/get-file th/*system* (:id file))))))

    (th/run-pending-jobs)
    (t/is (not (empty? (th/db-query :file-library-rel {:library-file-id (:id library)}))))
    (t/is (= (:id library)
             (cfo/get-tokens-source (:data (bfc/get-file th/*system* (:id file))))))))

(t/deftest delete-shared-library-marks-root-without-cascade-job
  (let [profile (th/create-profile* 1)
        {:keys [library]} (prepare-tokens-library profile)
        submitted (atom nil)]
    (with-redefs [jobs/submit (fn [_ params] (reset! submitted params) (uuid/next))]
      (let [out (th/command! {::th/type :delete-file
                              ::rpc/profile-id (:id profile)
                              :id (:id library)})]
        (t/is (nil? (:error out)))))
    (t/is (nil? @submitted))
    (t/is (some? (:deleted-at (th/db-get :file {:id (:id library)} {::db/remove-deleted false}))))
    (t/is (seq (th/db-query :file-library-rel {:library-file-id (:id library)})))))

(t/deftest delete-project-skips-absorb-for-files-dying-together
  ;; When the whole project dies, absorbing the shared library into
  ;; its own dying files is wasted work: the cascade cleans the
  ;; relations but leaves the dependents untouched.
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        proj    (th/create-project* 1 {:profile-id (:id profile) :team-id team-id})
        library (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:id proj)
                                    :is-shared true})
        file    (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:id proj)})
        _       (th/link-file-to-library* {:file-id (:id file)
                                           :library-id (:id library)})
        revn    (:revn (th/db-get :file {:id (:id file)}))]
    (let [out (th/command! {::th/type :delete-project
                            ::rpc/profile-id (:id profile)
                            :id (:id proj)})]
      (t/is (nil? (:error out))))
    (th/run-pending-jobs)
    ;; Nothing outside the cascade uses the library, so the relations
    ;; stay until the hard delete removes them with their files.
    (t/is (not (empty? (th/db-query :file-library-rel {:library-file-id (:id library)}))))
    (t/is (= revn (:revn (th/db-get :file {:id (:id file)} {::db/remove-deleted false}))))
    ;; The hard delete cascades the relations away with their files.
    (purge-root :project (:id proj))
    (t/is (nil? (th/db-get :file {:id (:id file)} {::db/remove-deleted false})))
    (t/is (empty? (th/db-query :file-library-rel {:library-file-id (:id library)})))))

(t/deftest delete-project-preserves-links-to-surviving-dependent
  ;; A dependent in another project keeps its link without a payload rewrite.
  (let [profile  (th/create-profile* 5 {:is-active true})
        team-id  (:default-team-id profile)
        proj-a   (th/create-project* 5 {:profile-id (:id profile) :team-id team-id})
        proj-b   (th/create-project* 6 {:profile-id (:id profile) :team-id team-id})
        library  (th/create-file* 5 {:profile-id (:id profile)
                                     :project-id (:id proj-a)
                                     :is-shared true})
        doomed   (th/create-file* 6 {:profile-id (:id profile)
                                     :project-id (:id proj-a)})
        survivor (th/create-file* 7 {:profile-id (:id profile)
                                     :project-id (:id proj-b)})
        _        (th/link-file-to-library* {:file-id (:id survivor)
                                            :library-id (:id library)})
        revn-sur (:revn (th/db-get :file {:id (:id survivor)}))
        revn-doom (:revn (th/db-get :file {:id (:id doomed)}))]
    (let [out (th/command! {::th/type :delete-project
                            ::rpc/profile-id (:id profile)
                            :id (:id proj-a)})]
      (t/is (nil? (:error out))))
    (th/run-pending-jobs)
    (t/is (= (:revn (th/db-get :file {:id (:id survivor)} {::db/remove-deleted false}))
             revn-sur))
    (t/is (not (empty? (th/db-query :file-library-rel {:file-id (:id survivor)}))))
    (t/is (= revn-doom (:revn (th/db-get :file {:id (:id doomed)} {::db/remove-deleted false}))))))

(t/deftest delete-team-skips-absorb-for-files-dying-together
  ;; Links between projects stay until the hard delete.
  (let [profile (th/create-profile* 4 {:is-active true})
        team    (th/create-team* 4 {:profile-id (:id profile)})
        proj-a  (th/create-project* 4 {:profile-id (:id profile) :team-id (:id team)})
        proj-b  (th/create-project* 5 {:profile-id (:id profile) :team-id (:id team)})
        library (th/create-file* 6 {:profile-id (:id profile)
                                    :project-id (:id proj-a)
                                    :is-shared true})
        file    (th/create-file* 7 {:profile-id (:id profile)
                                    :project-id (:id proj-b)})
        _       (th/link-file-to-library* {:file-id (:id file)
                                           :library-id (:id library)})
        revn    (:revn (th/db-get :file {:id (:id file)}))]
    (let [out (th/command! {::th/type :delete-team
                            ::rpc/profile-id (:id profile)
                            :id (:id team)})]
      (t/is (nil? (:error out))))
    (th/run-pending-jobs)
    (t/is (not (empty? (th/db-query :file-library-rel {:library-file-id (:id library)}))))
    (t/is (= revn (:revn (th/db-get :file {:id (:id file)} {::db/remove-deleted false}))))
    ;; The hard delete cascades the relations away with their files.
    (purge-root :team (:id team))
    (t/is (nil? (th/db-get :file {:id (:id file)} {::db/remove-deleted false})))
    (t/is (empty? (th/db-query :file-library-rel {:library-file-id (:id library)})))))

(t/deftest unpublish-shared-library-does-not-copy-its-tokens-lib
  (let [profile (th/create-profile* 1)
        {:keys [library file]} (prepare-tokens-library profile)
        out     (th/command! {::th/type :set-file-shared
                              ::rpc/profile-id (:id profile)
                              :id (:id library)
                              :is-shared false})]
    (t/is (nil? (:error out)))
    (t/is (= (:id library)
             (cfo/get-tokens-source (:data (bfc/get-file th/*system* (:id file))))))))

(t/deftest unpublishing-a-library-keeps-its-consumers-readable
  ;; The test helpers enable fdata/pointer-map for these files.
  (let [profile  (th/create-profile* 1 {:is-active true})
        library  (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared true})
        consumer (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})
        _        (th/link-file-to-library* {:file-id (:id consumer) :library-id (:id library)})
        color-id (uuid/random)
        page-id  (first (get-in consumer [:data :pages]))
        shape-id (uuid/random)]

    (update-file! :file-id (:id library)
                  :profile-id (:id profile)
                  :revn 0
                  :changes [{:type :add-color
                             :color {:id color-id :name "Brand" :color "#abcdef" :opacity 1}}])
    (update-file!
     :file-id (:id consumer)
     :profile-id (:id profile)
     :revn 0
     :changes
     [{:type :add-obj
       :page-id page-id
       :id shape-id
       :parent-id uuid/zero
       :frame-id uuid/zero
       :components-v2 true
       :obj (cts/setup-shape {:id shape-id :name "Rect" :frame-id uuid/zero
                              :parent-id uuid/zero :type :rect
                              :fills [{:fill-color "#abcdef"
                                       :fill-opacity 1
                                       :fill-color-ref-id color-id
                                       :fill-color-ref-file (:id library)}]})}])

    (let [out (th/command! {::th/type :set-file-shared
                            ::rpc/profile-id (:id profile)
                            :id (:id library)
                            :is-shared false})]
      (t/is (nil? (:error out))))

    (let [out  (th/command! {::th/type :get-file
                             ::rpc/profile-id (:id profile)
                             :id (:id consumer)})
          data (-> out :result :data)
          fill (get-in data [:pages-index page-id :objects shape-id :fills 0])]
      (t/is (nil? (:error out)))
      (t/is (not (contains? (:colors data) color-id)))
      (t/is (= (:id library) (:fill-color-ref-file fill))))))

(t/deftest deleted-files-permanently-delete
  (let [prof    (th/create-profile* 1 {:is-active true})
        team-id (:default-team-id prof)
        proj-id (:default-project-id prof)
        now     (ct/inst "2025-10-31T00:00:00Z")]

    (binding [ct/*clock* (ct/fixed-clock now)]
      (let [data {::th/type :create-file
                  ::rpc/profile-id (:id prof)
                  :project-id proj-id
                  :name "foobar"
                  :is-shared false}
            out  (th/command! data)
            _    (t/is (nil? (:error out)))
            file-id (:id (:result out))]

        ;; (th/print-result! out)
        (let [result (:result out)]
          (t/is (= (:name data) (:name result)))
          (t/is (= proj-id (:project-id result))))

        (let [data {::th/type :delete-file
                    :id file-id
                    ::rpc/profile-id (:id prof)}
              out (th/command! data)]
          ;; (th/print-result! out)
          (t/is (nil? (:error out)))
          (t/is (nil? (:result out))))

        ;; get deleted files
        (let [data {::th/type :get-team-deleted-files
                    ::rpc/profile-id (:id prof)
                    :team-id team-id}
              out (th/command! data)]
          ;; (th/print-result! out)
          (t/is (nil? (:error out)))
          (let [[row1 :as result] (:result out)]
            (t/is (= 1 (count result)))
            (t/is (= (:will-be-deleted-at row1) #penpot/inst "2025-11-07T00:00:00Z"))
            (t/is (= (:created-at row1) #penpot/inst "2025-10-31T00:00:00Z"))
            (t/is (= (:modified-at row1) #penpot/inst "2025-10-31T00:00:00Z"))))

        (let [data {::th/type :permanently-delete-team-files
                    ::rpc/profile-id (:id prof)
                    :team-id team-id
                    :ids #{file-id}}
              out (th/command! data)]
          ;; (th/print-result! out)
          (t/is (nil? (:error out)))
          (let [result (:result out)]
            (t/is (fn? result))

            (let [[ev1 ev2 :as events] (th/consume-sse result)]
              (t/is (= 2 (count events)))
              (t/is (= (:ids data) (val ev2)))))

          (let [row (th/db-exec-one! ["select * from file where id = ?" file-id])]
            (t/is (= (:deleted-at row) now))))))))

(t/deftest permanently-delete-a-trashed-project-with-its-files
  (let [prof    (th/create-profile* 1 {:is-active true})
        other   (th/create-profile* 2 {:is-active true})
        team-id (:default-team-id prof)
        project (th/create-project* 1 {:profile-id (:id prof) :team-id team-id})
        file    (th/create-file* 1 {:profile-id (:id prof) :project-id (:id project)})
        foreign (th/create-project* 2 {:profile-id (:id other)
                                       :team-id (:default-team-id other)})
        live    (th/create-project* 3 {:profile-id (:id prof) :team-id team-id})
        now     (ct/inst "2025-10-31T00:00:00Z")
        trashed (ct/inst "2025-11-07T00:00:00Z")]
    (th/db-update! :project {:deleted-at trashed} {:id (:id project)})
    (th/db-update! :project {:deleted-at trashed} {:id (:id foreign)})
    (th/db-update! :file {:deleted-at trashed} {:id (:id file)})
    (binding [ct/*clock* (ct/fixed-clock now)]
      (let [out (th/command! {::th/type :permanently-delete-team-files
                              ::rpc/profile-id (:id prof)
                              :team-id team-id
                              :ids #{(:id file)}
                              :project-ids #{(:id project) (:id foreign) (:id live)}})]
        (t/is (nil? (:error out)))
        (th/consume-sse (:result out))))
    (t/is (= now (:deleted-at (th/db-exec-one! ["select deleted_at from project where id = ?" (:id project)]))))
    (t/is (= now (:deleted-at (th/db-exec-one! ["select deleted_at from file where id = ?" (:id file)]))))
    (t/is (= trashed (:deleted-at (th/db-exec-one! ["select deleted_at from project where id = ?" (:id foreign)]))))
    (t/is (nil? (:deleted-at (th/db-exec-one! ["select deleted_at from project where id = ?" (:id live)]))))))

(t/deftest restore-deleted-files
  (let [prof    (th/create-profile* 1 {:is-active true})
        team-id (:default-team-id prof)
        proj-id (:default-project-id prof)
        now     (ct/inst "2025-10-31T00:00:00Z")]

    (binding [ct/*clock* (ct/fixed-clock now)]
      (let [data {::th/type :create-file
                  ::rpc/profile-id (:id prof)
                  :project-id proj-id
                  :name "foobar"
                  :is-shared false}
            out  (th/command! data)
            _    (t/is (nil? (:error out)))
            file-id (:id (:result out))]

        ;; (th/print-result! out)
        (let [result (:result out)]
          (t/is (= (:name data) (:name result)))
          (t/is (= proj-id (:project-id result))))

        (let [data {::th/type :delete-file
                    :id file-id
                    ::rpc/profile-id (:id prof)}
              out (th/command! data)]
          ;; (th/print-result! out)
          (t/is (nil? (:error out)))
          (t/is (nil? (:result out))))

        ;; get deleted files
        (let [data {::th/type :get-team-deleted-files
                    ::rpc/profile-id (:id prof)
                    :team-id team-id}
              out (th/command! data)]
          ;; (th/print-result! out)
          (t/is (nil? (:error out)))
          (let [[row1 :as result] (:result out)]
            (t/is (= 1 (count result)))
            (t/is (= (:will-be-deleted-at row1) #penpot/inst "2025-11-07T00:00:00Z"))
            (t/is (= (:created-at row1) #penpot/inst "2025-10-31T00:00:00Z"))
            (t/is (= (:modified-at row1) #penpot/inst "2025-10-31T00:00:00Z"))))

        (let [data {::th/type :restore-deleted-team-files
                    ::rpc/profile-id (:id prof)
                    :team-id team-id
                    :ids #{file-id}}
              out (th/command! data)]
          ;; (th/print-result! out)
          (t/is (nil? (:error out)))
          (let [result (:result out)]
            (t/is (fn? result))

            (let [events (th/consume-sse result)]
              ;; (pp/pprint events)
              (t/is (= 2 (count events)))
              (t/is (= :end (first (last events))))
              (t/is (= (:ids data) (last (last events)))))))

        (let [row (th/db-exec-one! ["select * from file where id = ?" file-id])]
          (t/is (nil? (:deleted-at row))))))))


(t/deftest restore-deleted-files-and-projets
  (let [profile (th/create-profile* 1 {:is-active true})
        team-id (:default-team-id profile)
        now     (ct/inst "2025-10-31T00:00:00Z")]

    (binding [ct/*clock* (ct/fixed-clock now)]
      (let [project (th/create-project* 1 {:profile-id (:id profile)
                                           :team-id team-id})
            file    (th/create-file* 1 {:profile-id (:id profile)
                                        :project-id (:id project)})

            data    {::th/type :delete-project
                     :id (:id project)
                     ::rpc/profile-id (:id profile)}
            out     (th/command! data)]

        ;; (th/print-result! out)
        (t/is (nil? (:error out)))
        (t/is (nil? (:result out)))

        (th/run-pending-jobs)

        ;; get deleted files
        (let [data {::th/type :get-team-deleted-files
                    ::rpc/profile-id (:id profile)
                    :team-id team-id}
              out (th/command! data)]
          ;; (th/print-result! out)
          (t/is (nil? (:error out)))
          (let [[row1 :as result] (:result out)]
            (t/is (= 1 (count result)))
            (t/is (= (:will-be-deleted-at row1) #penpot/inst "2025-11-07T00:00:00Z"))
            (t/is (= (:created-at row1) #penpot/inst "2025-10-31T00:00:00Z"))
            (t/is (= (:modified-at row1) #penpot/inst "2025-10-31T00:00:00Z"))))

        ;; Check if project is deleted
        (let [[row1 :as rows] (th/db-query :project {:id (:id project)})]
          ;; (pp/pprint rows)
          (t/is (= 1 (count rows)))
          (t/is (= (:deleted-at row1) #penpot/inst "2025-11-07T00:00:00Z"))
          (t/is (= (:created-at row1) #penpot/inst "2025-10-31T00:00:00Z"))
          (t/is (= (:modified-at row1) #penpot/inst "2025-10-31T00:00:00Z")))

        ;; Restore files
        (let [data {::th/type :restore-deleted-team-files
                    ::rpc/profile-id (:id profile)
                    :team-id team-id
                    :ids #{(:id file)}}
              out (th/command! data)]
          ;; (th/print-result! out)
          (t/is (nil? (:error out)))
          (let [result (:result out)]
            (t/is (fn? result))
            (let [events (th/consume-sse result)]
              ;; (pp/pprint events)
              (t/is (= 2 (count events)))
              (t/is (= :end (first (last events))))
              (t/is (= (:ids data) (last (last events)))))))


        (let [[row1 :as rows] (th/db-query :file {:project-id (:id project)})]
          ;; (pp/pprint rows)
          (t/is (= 1 (count rows)))
          (t/is (= (:created-at row1) #penpot/inst "2025-10-31T00:00:00Z"))
          (t/is (nil? (:deleted-at row1))))


        ;; Check if project is restored
        (let [[row1 :as rows] (th/db-query :project {:id (:id project)})]
          ;; (pp/pprint rows)
          (t/is (= 1 (count rows)))
          (t/is (= (:created-at row1) #penpot/inst "2025-10-31T00:00:00Z"))
          (t/is (nil? (:deleted-at row1))))))))

(defn- get-trash-deadlines
  [profile]
  (let [out (th/command! {::th/type :get-team-deleted-files
                          ::rpc/profile-id (:id profile)
                          :team-id (:default-team-id profile)})]
    (t/is (th/success? out))
    (into {} (map (juxt :id :will-be-deleted-at)) (:result out))))

(defn- run-trash-command
  [type profile ids]
  (let [out (th/command! {::th/type type
                          ::rpc/profile-id (:id profile)
                          :team-id (:default-team-id profile)
                          :ids ids})]
    (t/is (th/success? out))
    (let [[event result] (last (th/consume-sse (:result out)))]
      (t/is (= :end event))
      result)))

(defn- check-restore-expired
  [profile ids]
  (let [out (th/command! {::th/type :restore-deleted-team-files
                          ::rpc/profile-id (:id profile)
                          :team-id (:default-team-id profile)
                          :ids ids})]
    (t/is (th/success? out))
    (let [frames (th/consume-sse (:result out))]
      (t/is (= [:error] (mapv first frames)))
      (t/is (= :restore-deadline-expired (get-in frames [0 1 :code]))))))

(defn- get-deletion-date
  [table where]
  (:deleted-at (th/db-get table where {::db/remove-deleted false})))

(defn- check-permanent-deletion-contention [table]
  (let [profile  (th/create-profile* 1 {:is-active true})
        team-id  (:default-team-id profile)
        project  (th/create-project* 1 {:profile-id (:id profile) :team-id team-id})
        file     (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
        now      (ct/inst "2026-10-31T00:00:00Z")
        deadline (ct/inst "2026-11-07T00:00:00Z")
        request  {::th/type :permanently-delete-team-files
                  ::rpc/profile-id (:id profile)
                  :team-id team-id
                  :project-ids #{(:id project)}
                  :ids #{(:id file)}}]
    (th/db-update! :project {:deleted-at deadline} {:id (:id project)})
    (th/db-update! :file {:deleted-at deadline} {:id (:id file)})
    (binding [ct/*clock* (ct/fixed-clock now)]
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (db/get cfg table {:id (:id (case table :project project :file file))}
                            {::db/for-update true ::db/remove-deleted false})
                    (let [frames (th/consume-sse (:result (th/command! request)))]
                      (t/is (= [:error] (mapv first frames)))
                      (t/is (= :database-unavailable (get-in frames [0 1 :code]))))))
      (t/is (= deadline (get-deletion-date :project {:id (:id project)})))
      (t/is (= deadline (get-deletion-date :file {:id (:id file)})))
      (t/is (= [:end #{(:id file)}] (last (th/consume-sse (:result (th/command! request))))))
      (t/is (= now (get-deletion-date :project {:id (:id project)})))
      (t/is (= now (get-deletion-date :file {:id (:id file)}))))))

(t/deftest permanent-deletion-with-busy-project
  (check-permanent-deletion-contention :project))

(t/deftest permanent-deletion-with-busy-file
  (check-permanent-deletion-contention :file))

(t/deftest permanent-deletion-preserves-earlier-deadlines
  (let [profile  (th/create-profile* 1)
        team-id  (:default-team-id profile)
        project  (th/create-project* 1 {:profile-id (:id profile) :team-id team-id})
        file     (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
        now      (ct/inst "2026-10-31T00:00:00Z")
        earlier  (ct/minus now (ct/duration {:days 1}))]
    (th/db-update! :project {:deleted-at earlier} {:id (:id project)})
    (th/db-update! :file {:deleted-at earlier} {:id (:id file)})
    (binding [ct/*clock* (ct/fixed-clock now)]
      (let [out (th/command! {::th/type :permanently-delete-team-files
                              ::rpc/profile-id (:id profile)
                              :team-id team-id
                              :ids #{(:id file)}
                              :project-ids #{(:id project)}})]
        (t/is (th/success? out))
        (t/is (= [:end #{(:id file)}] (last (th/consume-sse (:result out)))))))
    (t/is (= earlier (get-deletion-date :project {:id (:id project)})))
    (t/is (= earlier (get-deletion-date :file {:id (:id file)})))))

(t/deftest restore-rejects-expired-files-after-locking
  (let [profile  (th/create-profile* 1)
        project  (th/create-project* 1 {:profile-id (:id profile) :team-id (:default-team-id profile)})
        file     (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
        deadline (ct/inst "2026-10-31T00:00:00Z")]
    (th/db-update! :project {:deleted-at deadline} {:id (:id project)})
    (binding [ct/*clock* (ct/fixed-clock deadline)]
      (check-restore-expired profile #{(:id file)}))
    (t/is (= deadline (get-deletion-date :project {:id (:id project)})))
    (t/is (nil? (get-deletion-date :file {:id (:id file)})))))

(t/deftest partial-restore-preserves-independent-sibling-deadline
  (let [profile  (th/create-profile* 1)
        project  (th/create-project* 1 {:profile-id (:id profile) :team-id (:default-team-id profile)})
        opts     {:profile-id (:id profile) :project-id (:id project)}
        selected (th/create-file* 1 opts)
        sibling  (th/create-file* 2 opts)
        now      (ct/inst "2026-10-31T00:00:00Z")
        deadline (ct/plus now (ct/duration {:days 1}))
        later    (ct/plus deadline (ct/duration {:days 1}))]
    (th/db-update! :project {:deleted-at deadline} {:id (:id project)})
    (th/db-update! :file {:deleted-at later} {:id (:id sibling)})
    (binding [ct/*clock* (ct/fixed-clock now)]
      (t/is (= #{(:id selected)} (th/request-restore profile selected))))
    (t/is (nil? (get-deletion-date :project {:id (:id project)})))
    (t/is (= later (get-deletion-date :file {:id (:id sibling)})))))

(t/deftest trash-restore-preserves-independent-sibling-and-marks-unselected-file
  (let [profile    (th/create-profile* 1)
        project    (th/create-project* 1 {:profile-id (:id profile) :team-id (:default-team-id profile)})
        options    {:profile-id (:id profile) :project-id (:id project)}
        selected   (th/create-file* 1 options)
        sibling    (th/create-file* 2 options)
        unmarked   (th/create-file* 3 options)
        now        (ct/inst "2026-10-31T00:00:00Z")
        deadline   (ct/plus now (ct/duration {:days 1}))
        later      (ct/plus deadline (ct/duration {:days 1}))]
    (th/db-update! :project {:deleted-at deadline} {:id (:id project)})
    (th/db-update! :file {:deleted-at later} {:id (:id sibling)})
    (binding [ct/*clock* (ct/fixed-clock now)]
      (t/is (= #{(:id selected)}
               (run-trash-command :restore-deleted-team-files profile #{(:id selected)}))))
    (t/is (= later (get-deletion-date :file {:id (:id sibling)})))
    (t/is (nil? (get-deletion-date :project {:id (:id project)})))
    (t/is (nil? (get-deletion-date :file {:id (:id selected)})))
    (t/is (= deadline (get-deletion-date :file {:id (:id unmarked)})))))

(t/deftest permanently-deleting-a-project-purges-history-of-unlisted-files
  (let [profile (th/create-profile* 1 {:is-active true})
        team-id (:default-team-id profile)
        project (th/create-project* 1 {:profile-id (:id profile) :team-id team-id})
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
        now     (ct/truncate (ct/now) :millisecond)
        later   (ct/plus now (ct/duration {:days 7}))
        version {:id (uuid/next) :file-id (:id file)}]
    (th/db-update! :project {:deleted-at later} {:id (:id project)})
    (th/insert-history (assoc version :kind 1 :revn 1 :label "System" :deleted-at later))
    (binding [ct/*clock* (ct/fixed-clock now)]
      (let [out (th/command! {::th/type :permanently-delete-team-files
                              ::rpc/profile-id (:id profile)
                              :team-id team-id
                              :ids #{}
                              :project-ids #{(:id project)}})]
        (t/is (th/success? out))
        (t/is (= [:end #{}] (last (th/consume-sse (:result out))))))
      (th/run-pending-jobs))
    (t/is (= now (get-deletion-date :project {:id (:id project)})))
    (t/is (nil? (get-deletion-date :file {:id (:id file)})))
    (t/testing "the purge leaves the version's own schedule alone"
      (t/is (= later (get-deletion-date :file-change version)))
      (t/is (= later (get-deletion-date :file-data version))))
    (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler {})))
    (drain-purge-jobs)
    (t/testing "the collector takes the version with the expired file"
      (t/is (nil? (th/db-get :project {:id (:id project)} {::db/remove-deleted false})))
      (t/is (nil? (th/db-get :file {:id (:id file)} {::db/remove-deleted false})))
      (t/is (nil? (th/db-get :file-change {:id (:id version)} {::db/remove-deleted false})))
      (t/is (nil? (th/db-get :file-data {:file-id (:id file) :id (:id version)}
                             {::db/remove-deleted false}))))))

(t/deftest restore-root-only-project-keeps-unselected-siblings-in-trash
  (let [profile (th/create-profile* 1 {:is-active true})
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        params  {:profile-id (:id profile) :project-id (:id project)}
        first-id (:id (th/create-file* 1 params))
        other-id (:id (th/create-file* 2 params))]
    (t/is (th/success? (th/command! {::th/type :delete-project
                                     ::rpc/profile-id (:id profile)
                                     :id (:id project)})))
    (let [deadline (get-deletion-date :project {:id (:id project)})]
      (t/is (nil? (get-deletion-date :file {:id first-id})))
      (t/is (nil? (get-deletion-date :file {:id other-id})))
      (t/is (= {first-id deadline other-id deadline} (get-trash-deadlines profile)))

      (t/is (= #{first-id} (run-trash-command :restore-deleted-team-files profile #{first-id})))
      (t/is (= {other-id deadline} (get-trash-deadlines profile)))
      (th/run-pending-jobs)
      (t/is (nil? (get-deletion-date :project {:id (:id project)})))
      (t/is (nil? (get-deletion-date :file {:id first-id})))
      (t/is (nil? (get-deletion-date :file-data {:file-id first-id :id first-id})))
      (t/is (= deadline (get-deletion-date :file {:id other-id})))
      (t/is (= {other-id deadline} (get-trash-deadlines profile))))))

(defn- check-restore-file-descendant-marks
  [root-only]
  (let [profile  (th/create-profile* 1 {:is-active true})
        file-id  (:id (th/create-file* 1 {:profile-id (:id profile)
                                          :project-id (:default-project-id profile)}))
        same     {:id (uuid/next) :file-id file-id}
        distinct {:id (uuid/next) :file-id file-id}
        revision {:id (uuid/next) :file-id file-id}
        old-revision {:id (uuid/next) :file-id file-id}
        hidden   {:id (uuid/next) :file-id file-id}
        fragment {:id (uuid/next) :file-id file-id}
        same-fragment {:id (uuid/next) :file-id file-id}
        distinct-fragment {:id (uuid/next) :file-id file-id}
        blob     (uuid/next)
        other    (uuid/next)
        hidden-blob (uuid/next)
        fragment-blob (uuid/next)]
    (if root-only
      (t/is (th/success? (th/command! {::th/type :delete-file
                                       ::rpc/profile-id (:id profile) :id file-id})))
      (th/db-update! :file {:deleted-at (ct/in-future {:days 7})} {:id file-id}))
    (let [deadline (get-deletion-date :file {:id file-id})
          later    (ct/plus deadline (ct/duration {:days 1}))]
      (th/db-insert! :storage-object {:id blob :size 10 :backend "test" :deleted-at deadline})
      (th/db-insert! :storage-object {:id other :size 10 :backend "test" :deleted-at later})
      (th/db-insert! :storage-object {:id hidden-blob :size 10 :backend "test" :deleted-at later})
      (th/db-insert! :storage-object {:id fragment-blob :size 10 :backend "test" :deleted-at later})
      (th/insert-history (assoc same :kind 1 :revn 4 :label "Same" :deleted-at deadline)
                         {:type "snapshot" :storage-object-id blob})
      (th/insert-history (assoc distinct :kind 1 :revn 1 :label "Distinct" :deleted-at later)
                         {:type "snapshot" :storage-object-id other})
      (th/insert-history (assoc revision :kind 2 :revn 1 :deleted-at deadline) {:type "revision"})
      (th/insert-history (assoc old-revision :kind 2 :revn 4 :deleted-at later))
      (th/insert-history (assoc hidden :kind 1 :revn 2 :label "Hidden" :deleted-at later)
                         {:type "snapshot" :deleted-at deadline :storage-object-id hidden-blob})
      ;; A fragment can share an ID with unrelated, still-marked metadata.
      (th/insert-history (assoc fragment :kind 1 :revn 3 :label "Other" :deleted-at later)
                         {:type "fragment" :deleted-at nil :storage-object-id fragment-blob})
      (th/db-insert! :file-data (assoc same-fragment :type "fragment" :deleted-at deadline))
      (th/db-insert! :file-data (assoc distinct-fragment :type "fragment" :deleted-at later))
      (th/db-insert! :file-thumbnail {:file-id file-id :revn 1 :media-id blob :deleted-at deadline})
      (th/db-insert! :file-thumbnail {:file-id file-id :revn 2 :media-id other :deleted-at later})
      (th/db-insert! :file-tagged-object-thumbnail {:file-id file-id :object-id "same"
                                                    :media-id blob :deleted-at deadline})
      (th/db-insert! :file-tagged-object-thumbnail {:file-id file-id :object-id "different"
                                                    :media-id other :deleted-at later})
      (let [media (th/create-file-media-object* {:file-id file-id :media-id blob})
            kept  (th/create-file-media-object* {:file-id file-id :media-id other})]
        (th/db-update! :file-media-object {:deleted-at deadline} {:id (:id media)})
        (th/db-update! :file-media-object {:deleted-at later} {:id (:id kept)})
        (t/is (= #{file-id} (run-trash-command :restore-deleted-team-files profile #{file-id})))
        (t/is (nil? (get-deletion-date :file-change same)))
        (t/is (nil? (get-deletion-date :file-data same)))
        (t/is (nil? (get-deletion-date :file-change revision)))
        (t/is (nil? (get-deletion-date :file-data revision)))
        (t/is (nil? (get-deletion-date :file-data same-fragment)))
        (t/is (nil? (get-deletion-date :file-data hidden)))
        (t/is (nil? (get-deletion-date :file-media-object {:id (:id media)})))
        (t/is (nil? (get-deletion-date :file-thumbnail {:file-id file-id :revn 1})))
        (t/is (nil? (get-deletion-date :file-tagged-object-thumbnail {:file-id file-id :object-id "same"})))
        (t/is (nil? (get-deletion-date :storage-object {:id blob})))
        (t/is (nil? (get-deletion-date :storage-object {:id fragment-blob})))
        (t/is (= later (get-deletion-date :file-change distinct)))
        (t/is (= later (get-deletion-date :file-data distinct)))
        (t/is (= later (get-deletion-date :file-change old-revision)))
        (t/is (= later (get-deletion-date :file-data old-revision)))
        (t/is (= later (get-deletion-date :file-data distinct-fragment)))
        (t/is (= later (get-deletion-date :file-media-object {:id (:id kept)})))
        (t/is (= later (get-deletion-date :file-thumbnail {:file-id file-id :revn 2})))
        (t/is (= later (get-deletion-date :file-tagged-object-thumbnail {:file-id file-id :object-id "different"})))
        (t/is (= later (get-deletion-date :storage-object {:id other})))
        (t/is (= later (get-deletion-date :storage-object {:id hidden-blob})))))))

(t/deftest restore-root-only-file-clears-only-matching-descendant-marks
  (check-restore-file-descendant-marks true))

(t/deftest restore-legacy-file-clears-only-matching-descendant-marks
  (check-restore-file-descendant-marks false))

(t/deftest restore-root-only-project-preserves-unselected-files
  (let [profile  (th/create-profile* 1 {:is-active true})
        project  (th/create-project* 1 {:profile-id (:id profile) :team-id (:default-team-id profile)})
        options  {:profile-id (:id profile) :project-id (:id project)}
        selected (:id (th/create-file* 1 options))
        same     (:id (th/create-file* 2 options))
        distinct (:id (th/create-file* 3 options))
        version  {:id (uuid/next) :file-id same}
        blocked  {:id (uuid/next) :file-id distinct}
        active   {:id (uuid/next) :file-id selected}]
    (t/is (th/success? (th/command! {::th/type :delete-project
                                     ::rpc/profile-id (:id profile) :id (:id project)})))
    (let [deadline (get-deletion-date :project {:id (:id project)})
          later    (ct/plus deadline (ct/duration {:days 1}))]
      (th/db-update! :file {:deleted-at deadline} {:id same})
      (th/db-update! :file {:deleted-at later} {:id distinct})
      (th/insert-history (assoc version :kind 1 :revn 1 :label "Version" :deleted-at deadline))
      (th/insert-history (assoc blocked :kind 1 :revn 1 :label "Blocked" :deleted-at deadline))
      (th/insert-history (assoc active :kind 1 :revn 1 :label "Active" :deleted-at deadline))
      (t/is (= #{selected} (run-trash-command :restore-deleted-team-files profile #{selected})))
      (t/is (nil? (get-deletion-date :project {:id (:id project)})))
      (t/is (nil? (get-deletion-date :file {:id selected})))
      (t/is (= deadline (get-deletion-date :file {:id same})))
      (t/is (= deadline (get-deletion-date :file-change version)))
      (t/is (= deadline (get-deletion-date :file-data version)))
      (t/is (nil? (get-deletion-date :file-change active)))
      (t/is (nil? (get-deletion-date :file-data active)))
      (t/is (= later (get-deletion-date :file {:id distinct})))
      (t/is (= deadline (get-deletion-date :file-change blocked)))
      (t/is (= deadline (get-deletion-date :file-data blocked))))))

(t/deftest restore-legacy-project-uses-deadline-for-unmarked-file
  (let [profile  (th/create-profile* 1 {:is-active true})
        project  (th/create-project* 1 {:profile-id (:id profile) :team-id (:default-team-id profile)})
        file-id  (:id (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)}))
        same     {:id (uuid/next) :file-id file-id}
        distinct {:id (uuid/next) :file-id file-id}]
    (th/db-update! :project {:deleted-at (ct/in-future {:days 7})} {:id (:id project)})
    (let [deadline (get-deletion-date :project {:id (:id project)})
          later    (ct/plus deadline (ct/duration {:days 1}))]
      (th/insert-history (assoc same :kind 1 :revn 2 :label "Same" :deleted-at deadline))
      (th/insert-history (assoc distinct :kind 1 :revn 1 :label "Different" :deleted-at later))
      (t/is (= #{file-id} (run-trash-command :restore-deleted-team-files profile #{file-id})))
      (t/is (nil? (get-deletion-date :file-change same)))
      (t/is (nil? (get-deletion-date :file-data same)))
      (t/is (= later (get-deletion-date :file-change distinct)))
      (t/is (= later (get-deletion-date :file-data distinct))))))

(t/deftest restore-legacy-project-stops-at-independently-marked-file
  (let [profile  (th/create-profile* 1 {:is-active true})
        project  (th/create-project* 1 {:profile-id (:id profile) :team-id (:default-team-id profile)})
        file-id  (:id (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)}))
        version  {:id (uuid/next) :file-id file-id}]
    (th/db-update! :project {:deleted-at (ct/in-future {:days 7})} {:id (:id project)})
    (let [deadline (get-deletion-date :project {:id (:id project)})
          later    (ct/plus deadline (ct/duration {:days 1}))]
      (th/db-update! :file {:deleted-at later} {:id file-id})
      (th/insert-history (assoc version :kind 1 :revn 1 :label "Version" :deleted-at deadline))
      (t/is (= #{} (run-trash-command :restore-deleted-team-files profile #{file-id})))
      (t/is (nil? (get-deletion-date :project {:id (:id project)})))
      (t/is (= later (get-deletion-date :file {:id file-id})))
      (t/is (= deadline (get-deletion-date :file-change version)))
      (t/is (= deadline (get-deletion-date :file-data version))))))

(t/deftest restore-project-preserves-unselected-and-independent-files
  (let [profile    (th/create-profile* 1 {:is-active true})
        project    (th/create-project* 1 {:profile-id (:id profile) :team-id (:default-team-id profile)})
        options    {:profile-id (:id profile) :project-id (:id project)}
        selected   (:id (th/create-file* 1 options))
        matching   (:id (th/create-file* 2 options))
        independent (:id (th/create-file* 3 options))]
    (t/is (th/success? (th/command! {::th/type :delete-project
                                     ::rpc/profile-id (:id profile) :id (:id project)})))
    (let [deadline (get-deletion-date :project {:id (:id project)})
          later    (ct/plus deadline (ct/duration {:days 1}))]
      (th/db-update! :file {:deleted-at deadline} {:id matching})
      (th/db-update! :file {:deleted-at later} {:id independent})
      (t/is (= #{selected} (run-trash-command :restore-deleted-team-files profile #{selected})))
      (t/is (nil? (get-deletion-date :project {:id (:id project)})))
      (t/is (nil? (get-deletion-date :file {:id selected})))
      (t/is (= deadline (get-deletion-date :file {:id matching})))
      (t/is (= later (get-deletion-date :file {:id independent}))))))

(t/deftest legacy-project-restore-keeps-unselected-siblings-deleted
  (let [profile    (th/create-profile* 1 {:is-active true})
        team-id    (:default-team-id profile)
        project    (th/create-project* 1 {:profile-id (:id profile) :team-id team-id})
        options    {:profile-id (:id profile) :project-id (:id project)}
        selected   (:id (th/create-file* 1 options))
        sibling    (:id (th/create-file* 2 options))
        matching   (:id (th/create-file* 3 options))
        version    {:id (uuid/next) :file-id matching}
        deadline   (ct/truncate (ct/in-future {:days 7}) :millisecond)]
    (th/db-update! :project {:deleted-at deadline} {:id (:id project)})
    (th/db-update! :file {:deleted-at deadline} {:id selected})
    (th/db-update! :file {:deleted-at deadline} {:id matching})
    (th/insert-history (assoc version :kind 1 :revn 1 :label "Version" :deleted-at deadline))
    (t/is (= #{selected} (run-trash-command :restore-deleted-team-files profile #{selected})))
    (t/is (nil? (get-deletion-date :project {:id (:id project)})))
    (t/is (nil? (get-deletion-date :file {:id selected})))
    (t/is (= deadline (get-deletion-date :file {:id sibling})))
    (t/is (= deadline (get-deletion-date :file {:id matching})))
    (t/is (= deadline (get-deletion-date :file-change version)))
    (t/is (= deadline (get-deletion-date :file-data version)))))

(t/deftest expired-project-prevents-restore-even-with-a-later-file-deadline
  (let [profile  (th/create-profile* 1 {:is-active true})
        project  (th/create-project* 1 {:profile-id (:id profile)
                                        :team-id (:default-team-id profile)})
        params   {:profile-id (:id profile) :project-id (:id project)}
        first-id (:id (th/create-file* 1 params))
        later-id (:id (th/create-file* 2 params))]
    (t/is (th/success? (th/command! {::th/type :delete-project
                                     ::rpc/profile-id (:id profile)
                                     :id (:id project)})))
    (let [deadline (get-deletion-date :project {:id (:id project)})
          later    (ct/plus deadline (ct/duration {:days 1}))]
      (th/db-update! :file {:deleted-at later} {:id later-id})
      (t/is (= {first-id deadline later-id deadline} (get-trash-deadlines profile)))
      (binding [ct/*clock* (ct/fixed-clock deadline)]
        (t/testing "at the deadline"
          (t/is (empty? (get-trash-deadlines profile)))
          (check-restore-expired profile #{later-id})
          (check-restore-expired profile #{first-id later-id})
          (t/is (= deadline (get-deletion-date :project {:id (:id project)})))
          (t/is (= later (get-deletion-date :file {:id later-id}))))
        (t/testing "repeating a deletion does not reopen the restore window"
          (t/is (some? (:error (th/command! {::th/type :delete-project
                                             ::rpc/profile-id (:id profile)
                                             :id (:id project)}))))
          (t/is (= deadline (get-deletion-date :project {:id (:id project)})))
          (t/is (empty? (get-trash-deadlines profile))))))))

(defn- setup-live-project-with-expired-files
  []
  (let [profile   (th/create-profile* 1 {:is-active true})
        project   (th/create-project* 1 {:profile-id (:id profile)
                                         :team-id (:default-team-id profile)})
        params    {:profile-id (:id profile) :project-id (:id project)}
        expired   (:id (th/create-file* 1 params))
        purged    (:id (th/create-file* 2 params))
        available (:id (th/create-file* 3 params))
        now       (ct/inst "2025-10-31T00:00:00Z")
        earlier   (ct/minus now (ct/duration {:days 1}))]
    (th/db-update! :file {:deleted-at earlier} {:id expired})
    (binding [ct/*clock* (ct/fixed-clock now)]
      ;; Simulate a legacy project mark without a root-only marker.
      (th/db-update! :project {:deleted-at (ct/in-future "48h")} {:id (:id project)})
      (t/is (= #{purged} (run-trash-command :permanently-delete-team-files profile #{purged}))))
    {:profile profile :project project :expired expired :purged purged
     :available available :now now :earlier earlier
     :deadline (get-deletion-date :project {:id (:id project)})}))

(defn- check-independent-expired-files-after-restore
  [{:keys [profile project expired purged available now earlier deadline]}]
  (t/is (= {available deadline} (get-trash-deadlines profile)))
  (t/is (= #{} (run-trash-command :restore-deleted-team-files profile #{expired purged})))
  (t/is (nil? (get-deletion-date :project {:id (:id project)})))
  (t/is (= earlier (get-deletion-date :file {:id expired})))
  (t/is (= now (get-deletion-date :file {:id purged})))
  (t/is (nil? (get-deletion-date :file-data {:file-id purged :id purged})))
  (t/is (not-any? #{expired purged} (keys (get-trash-deadlines profile)))))

(t/deftest live-project-restore-preserves-expired-files-before-cascade
  (let [{:keys [now] :as fixture} (setup-live-project-with-expired-files)]
    (binding [ct/*clock* (ct/fixed-clock now)]
      (check-independent-expired-files-after-restore fixture))))

(t/deftest live-project-restore-preserves-expired-files-after-cascade
  (let [{:keys [now available deadline] :as fixture} (setup-live-project-with-expired-files)]
    (binding [ct/*clock* (ct/fixed-clock now)]
      ;; Legacy cascade marked the previously live sibling.
      (th/db-update! :file {:deleted-at deadline} {:id available})
      (check-independent-expired-files-after-restore fixture))))

(t/deftest queued-file-deletion-does-not-remark-a-restored-file
  (let [profile (th/create-profile* 1 {:is-active true})
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (t/is (th/success? (th/command! {::th/type :delete-file
                                     ::rpc/profile-id (:id profile)
                                     :id file-id})))
    (t/is (= #{file-id} (run-trash-command :restore-deleted-team-files profile #{file-id})))
    (th/run-pending-jobs)
    (t/is (nil? (get-deletion-date :file {:id file-id})))
    (t/is (nil? (get-deletion-date :file-data {:file-id file-id :id file-id})))
    (t/is (= #{file-id} (run-trash-command :permanently-delete-team-files profile #{file-id})))
    (th/run-pending-jobs)
    (t/is (some? (get-deletion-date :file {:id file-id})))
    (t/is (nil? (get-deletion-date :file-data {:file-id file-id :id file-id})))))

(t/deftest queued-file-deletion-does-not-replace-a-later-deletion
  (let [profile (th/create-profile* 1 {:is-active true})
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))
        delete  {::th/type :delete-file ::rpc/profile-id (:id profile) :id file-id}
        now     (ct/inst "2025-10-31T00:00:00Z")]
    (binding [ct/*clock* (ct/fixed-clock now)]
      (t/is (th/success? (th/command! delete)))
      (t/is (= #{file-id} (run-trash-command :restore-deleted-team-files profile #{file-id}))))
    (binding [ct/*clock* (ct/fixed-clock (ct/plus now (ct/duration {:days 1})))]
      (t/is (th/success? (th/command! delete)))
      (let [deadline (get-deletion-date :file {:id file-id})]
        (th/run-pending-jobs)
        (t/is (= deadline (get-deletion-date :file {:id file-id})))
        (t/is (nil? (get-deletion-date :file-data {:file-id file-id :id file-id})))))))

(t/deftest get-file-stats-empty-file
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared  false})
        out     (th/command! {::th/type :get-file-stats
                              ::rpc/profile-id (:id profile)
                              :id (:id file)})]

    ;; (th/print-result! out)
    (t/is (nil? (:error out)))

    (let [result (:result out)]
      (t/is (= (:id file) (:file-id result)))
      (t/is (pos? (:page-count result)))
      (t/is (zero? (:component-count result)))
      (t/is (zero? (:deleted-component-count result)))
      (t/is (zero? (:color-count result)))
      (t/is (zero? (:typography-count result)))
      (t/is (zero? (:library-count result)))
      (t/is (zero? (:referenced-by-count result)))
      (t/is (contains? result :shape-counts))
      (t/is (zero? (get-in result [:shape-counts :total])))
      (t/is (= {} (get-in result [:shape-counts :by-type]))))))

(t/deftest get-file-stats-with-shapes
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared  false})
        page-id  (-> file :data :pages first)
        rect-id  (uuid/random)
        frame-id (uuid/random)]

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :add-obj
       :page-id page-id
       :id frame-id
       :parent-id uuid/zero
       :frame-id uuid/zero
       :obj (cts/setup-shape
             {:id frame-id
              :name "frame"
              :frame-id uuid/zero
              :parent-id uuid/zero
              :type :frame})}
      {:type :add-obj
       :page-id page-id
       :id rect-id
       :parent-id frame-id
       :frame-id frame-id
       :obj (cts/setup-shape
             {:id rect-id
              :name "rect"
              :frame-id frame-id
              :parent-id frame-id
              :type :rect})}])

    (let [out    (th/command! {::th/type :get-file-stats
                               ::rpc/profile-id (:id profile)
                               :id (:id file)})
          result (:result out)]

      (t/is (nil? (:error out)))
      (t/is (= 2 (get-in result [:shape-counts :total])))
      (t/is (= 1 (get-in result [:shape-counts :by-type :rect])))
      (t/is (= 1 (get-in result [:shape-counts :by-type :frame]))))))

(t/deftest get-file-stats-forbidden
  (let [owner (th/create-profile* 1 {:is-active true})
        other (th/create-profile* 2 {:is-active true})
        file  (th/create-file* 1 {:profile-id (:id owner)
                                  :project-id (:default-project-id owner)
                                  :is-shared  false})
        out   (th/command! {::th/type :get-file-stats
                            ::rpc/profile-id (:id other)
                            :id (:id file)})]

    (t/is (not (nil? (:error out))))
    (let [edata (-> out :error ex-data)]
      (t/is (= :not-found (:type edata))))))

(t/deftest link-file-to-library-circular-reference
  (let [profile (th/create-profile* 1)
        file1   (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true})
        file2   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true})
        file3   (th/create-file* 3 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})]
    (th/link-file-to-library* {:file-id (:id file3) :library-id (:id file2)})
    (th/link-file-to-library* {:file-id (:id file2) :library-id (:id file1)})
    (let [data {::th/type :link-file-to-library
                ::rpc/profile-id (:id profile)
                :file-id (:id file1)
                :library-id (:id file3)}
          out  (th/command! data)]
      (t/is (th/ex-info? (:error out)))
      (t/is (th/ex-of-type? (:error out) :validation))
      (let [edata (-> out :error ex-data)]
        (t/is (= :circular-library-reference (:code edata)))))))

(t/deftest link-file-to-library-self-reference
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    (let [out (th/command! {::th/type :link-file-to-library
                            ::rpc/profile-id (:id profile)
                            :file-id (:id file)
                            :library-id (:id file)})]
      (t/is (th/ex-info? (:error out)))
      (t/is (th/ex-of-type? (:error out) :validation))
      (t/is (= :invalid-library (:code (ex-data (:error out))))))))

(t/deftest permissions-check-precedes-circular-library-check
  ;; A caller without edition permission must get `:not-found`, not the
  ;; circular error: the permission checks run before the cycle check, so
  ;; the dependency structure of files the caller cannot read never leaks.
  (let [profile1 (th/create-profile* 1)
        profile2 (th/create-profile* 2)
        file1    (th/create-file* 1 {:profile-id (:id profile1)
                                     :project-id (:default-project-id profile1)
                                     :is-shared true})
        file2    (th/create-file* 2 {:profile-id (:id profile1)
                                     :project-id (:default-project-id profile1)
                                     :is-shared true})
        file3    (th/create-file* 3 {:profile-id (:id profile1)
                                     :project-id (:default-project-id profile1)
                                     :is-shared true})]
    ;; file3 -> file2 -> file1 makes linking file1 -> file3 circular
    (th/link-file-to-library* {:file-id (:id file3) :library-id (:id file2)})
    (th/link-file-to-library* {:file-id (:id file2) :library-id (:id file1)})
    (let [out (th/command! {::th/type :link-file-to-library
                            ::rpc/profile-id (:id profile2)
                            :file-id (:id file1)
                            :library-id (:id file3)})]
      (t/is (th/ex-info? (:error out)))
      (t/is (th/ex-of-type? (:error out) :not-found)))))

(t/deftest get-file-etag-includes-deleted-at
  (let [profile-id (uuid/random)
        file1      {:modified-at (ct/now)
                    :revn 1
                    :vern 0
                    :deleted-at nil
                    :permissions {:can-edit true}}
        file2      (assoc file1 :deleted-at (ct/now))]
    (t/is (not= (files/get-file-etag {::rpc/profile-id profile-id} file1)
                (files/get-file-etag {::rpc/profile-id profile-id} file2)))))

(t/deftest search-files-with-permission
  (let [profile (th/create-profile* 1)
        _       (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        data    {::th/type :search-files
                 ::rpc/profile-id (:id profile)
                 :team-id (:default-team-id profile)
                 :search-term "test"}
        out     (th/command! data)]
    (t/is (nil? (:error out)))
    (t/is (vector? (:result out)))))

(t/deftest search-files-forbidden
  (let [profile (th/create-profile* 1)
        other   (th/create-profile* 2)
        data    {::th/type :search-files
                 ::rpc/profile-id (:id other)
                 :team-id (:default-team-id profile)
                 :search-term "test"}
        out     (th/command! data)]
    (t/is (th/ex-info? (:error out)))
    (let [edata (-> out :error ex-data)]
      (t/is (= :not-found (:type edata))))))

(t/deftest search-files-term-too-long
  (let [profile (th/create-profile* 1)
        data    {::th/type :search-files
                 ::rpc/profile-id (:id profile)
                 :team-id (:default-team-id profile)
                 :search-term (apply str (repeat 300 "x"))}
        out     (th/command! data)]
    (t/is (th/ex-info? (:error out)))
    (let [edata (-> out :error ex-data)]
      (t/is (= :validation (:type edata))))))

(t/deftest get-file-libraries-nonexistent-file
  (let [prof (th/create-profile* 1 {:is-active true})
        out  (th/command! {::th/type :get-file-libraries
                           ::rpc/profile-id (:id prof)
                           :file-id (uuid/random)})
        err  (:error out)]
    (t/is (th/ex-info? err))
    (t/is (th/ex-of-type? err :not-found))))

(t/deftest get-file-libraries-no-permission
  (let [owner (th/create-profile* 1 {:is-active true})
        other (th/create-profile* 2 {:is-active true})
        file  (th/create-file* 1 {:profile-id (:id owner)
                                  :project-id (:default-project-id owner)})
        out   (th/command! {::th/type :get-file-libraries
                            ::rpc/profile-id (:id other)
                            :file-id (:id file)})
        err   (:error out)]
    (t/is (th/ex-info? err))
    (t/is (th/ex-of-type? err :not-found))))

(t/deftest share-link-deletion-idor
  (let [owner   (th/create-profile* 1 {:is-active true})
        editor  (th/create-profile* 2 {:is-active true})
        admin   (th/create-profile* 3 {:is-active true})
        proj-id (:default-project-id owner)
        team-id (:default-team-id owner)

        file    (th/create-file* 1 {:profile-id (:id owner)
                                    :project-id proj-id
                                    :is-shared false})

        ;; Invite editor to the team with edit permissions
        _       (th/create-team-role* {:team-id team-id
                                       :profile-id (:id editor)
                                       :role :editor})

        ;; Invite admin to the team with admin permissions
        _       (th/create-team-role* {:team-id team-id
                                       :profile-id (:id admin)
                                       :role :admin})

        ;; Owner creates a share-link
        slink   (th/command! {::th/type :create-share-link
                              ::rpc/profile-id (:id owner)
                              :file-id (:id file)
                              :pages #{(get-in file [:data :pages 0])}
                              :who-comment "team"
                              :who-inspect "all"})
        slink-id (get-in slink [:result :id])]

    (t/testing "owner can delete their own share-link"
      (let [out (th/command! {::th/type :delete-share-link
                              ::rpc/profile-id (:id owner)
                              :id slink-id})]
        (t/is (nil? (:error out)))))

    (t/testing "editor CANNOT delete owner's share-link (IDOR)"
      ;; Recreate the share-link for this test
      (let [slink2 (th/command! {::th/type :create-share-link
                                 ::rpc/profile-id (:id owner)
                                 :file-id (:id file)
                                 :pages #{}
                                 :who-comment "team"
                                 :who-inspect "team"})
            slink2-id (get-in slink2 [:result :id])

            ;; Editor tries to delete owner's share-link
            out (th/command! {::th/type :delete-share-link
                              ::rpc/profile-id (:id editor)
                              :id slink2-id})
            err (:error out)
            edata (ex-data err)]

        ;; Should be denied with authorization error
        (t/is (th/ex-info? err))
        (t/is (= :authorization (:type edata)))

        ;; Verify the share-link still exists
        (let [check (th/command! {::th/type :get-view-only-bundle
                                  ::rpc/profile-id (:id owner)
                                  :file-id (:id file)})
              share-links (:share-links (:result check))]
          (t/is (some #(= slink2-id (:id %)) share-links)))))))

(t/deftest share-link-page-scope-enforcement
  (let [owner   (th/create-profile* 1 {:is-active true})
        viewer  (th/create-profile* 2 {:is-active true})
        proj-id (:default-project-id owner)

        file    (th/create-file* 1 {:profile-id (:id owner)
                                    :project-id proj-id
                                    :is-shared false})

        page-a  (get-in file [:data :pages 0])
        page-b  (uuid/random)

        ;; Add a second page to the file
        _       (th/update-file! :profile-id (:id owner)
                                 :file-id (:id file)
                                 :changes [{:type :add-page
                                            :id page-b
                                            :page {:id page-b
                                                   :name "Page B"
                                                   :options {}
                                                   :objects {}}}])

        ;; Create share-link scoped to page A only
        share   (th/command! {::th/type :create-share-link
                              ::rpc/profile-id (:id owner)
                              :file-id (:id file)
                              :pages #{page-a}
                              :who-comment "team"
                              :who-inspect "all"})
        share-id (get-in share [:result :id])]

    (t/testing "share-link holder can access authorized page"
      (let [out (th/command! {::th/type :get-page
                              ::rpc/profile-id (:id viewer)
                              :file-id (:id file)
                              :page-id page-a
                              :share-id share-id})]
        (t/is (nil? (:error out)))
        (t/is (some? (:result out)))))

    (t/testing "share-link holder cannot access out-of-scope page"
      (let [out (th/command! {::th/type :get-page
                              ::rpc/profile-id (:id viewer)
                              :file-id (:id file)
                              :page-id page-b
                              :share-id share-id})
            err (:error out)
            edata (ex-data err)]
        (t/is (th/ex-info? err))
        (t/is (= :not-found (:type edata)))
        (t/is (= :object-not-found (:code edata)))))

    (t/testing "team member can access all pages"
      (let [out-a (th/command! {::th/type :get-page
                                ::rpc/profile-id (:id owner)
                                :file-id (:id file)
                                :page-id page-a})
            out-b (th/command! {::th/type :get-page
                                ::rpc/profile-id (:id owner)
                                :file-id (:id file)
                                :page-id page-b})]
        (t/is (nil? (:error out-a)))
        (t/is (nil? (:error out-b)))))))

(t/deftest share-link-deletion-escape-hatches
  (let [owner   (th/create-profile* 1 {:is-active true})
        editor  (th/create-profile* 2 {:is-active true})
        admin   (th/create-profile* 3 {:is-active true})
        proj-id (:default-project-id owner)
        team-id (:default-team-id owner)

        file    (th/create-file* 1 {:profile-id (:id owner)
                                    :project-id proj-id
                                    :is-shared false})

        ;; Invite editor to the team with edit permissions
        _       (th/create-team-role* {:team-id team-id
                                       :profile-id (:id editor)
                                       :role :editor})

        ;; Invite admin to the team with admin permissions
        _       (th/create-team-role* {:team-id team-id
                                       :profile-id (:id admin)
                                       :role :admin})]

    (t/testing "editor CAN delete their own share-link"
      (let [slink (th/command! {::th/type :create-share-link
                                ::rpc/profile-id (:id editor)
                                :file-id (:id file)
                                :pages #{}
                                :who-comment "team"
                                :who-inspect "team"})
            slink-id (get-in slink [:result :id])

            out (th/command! {::th/type :delete-share-link
                              ::rpc/profile-id (:id editor)
                              :id slink-id})]
        (t/is (nil? (:error out)))))

    (t/testing "admin CAN delete editor's share-link"
      (let [slink (th/command! {::th/type :create-share-link
                                ::rpc/profile-id (:id editor)
                                :file-id (:id file)
                                :pages #{}
                                :who-comment "team"
                                :who-inspect "team"})
            slink-id (get-in slink [:result :id])

            out (th/command! {::th/type :delete-share-link
                              ::rpc/profile-id (:id admin)
                              :id slink-id})]
        (t/is (nil? (:error out)))))

    (t/testing "owner CAN delete editor's share-link"
      (let [slink (th/command! {::th/type :create-share-link
                                ::rpc/profile-id (:id editor)
                                :file-id (:id file)
                                :pages #{}
                                :who-comment "team"
                                :who-inspect "team"})
            slink-id (get-in slink [:result :id])

            out (th/command! {::th/type :delete-share-link
                              ::rpc/profile-id (:id owner)
                              :id slink-id})]
        (t/is (nil? (:error out)))))))

(t/deftest get-file-keeps-the-stored-pointer-without-objects-map-feature
  ;; `fdata/objects-map` is not negotiated. A client that declares
  ;; pointer-map but not objects-map makes the server skip both
  ;; realizations: the page arrives as its stored pointer, with the very
  ;; id persisted in the main blob. Converting the objects of a page that
  ;; is still a pointer would give it a fresh id with no row behind it.
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        page-id (first (get-in file [:data :pages]))]

    ;; The save unions the client features into the file, so it ends up
    ;; with both pointer-map and objects-map and every page wrapped.
    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes [{:type :add-page :name "extra" :id (uuid/random)}])

    (let [before (-> (bfc/get-file th/*system* file-id)
                     (get-in [:data :pages-index page-id])
                     (pmap/get-id))
          out    (th/command! {::th/type :get-file
                               ::rpc/profile-id (:id profile)
                               :id file-id
                               :features (disj cfeat/supported-features
                                               "fdata/objects-map")})]

      (t/is (nil? (:error out)))
      (let [page (get-in out [:result :data :pages-index page-id])]
        (t/is (= before (pmap/get-id page)))))))

(t/deftest get-file-keeps-objects-map-for-a-client-without-the-features
  ;; A client that declares neither feature gets the pages materialized,
  ;; but their objects stay as an `ObjectsMap`: the server never converts
  ;; that structure any more.
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file-id (:id file)
        page-id (first (get-in file [:data :pages]))]

    (update-file! :profile-id (:id profile)
                  :file-id file-id
                  :revn 0
                  :changes [{:type :add-page :name "extra" :id (uuid/random)}])

    (let [out (th/command! {::th/type :get-file
                            ::rpc/profile-id (:id profile)
                            :id file-id
                            :features (disj cfeat/supported-features
                                            "fdata/pointer-map"
                                            "fdata/objects-map")})]

      (t/is (nil? (:error out)))
      (let [page (get-in out [:result :data :pages-index page-id])]
        (t/is (not (pmap/pointer-map? page)))
        (t/is (omap/objects-map? (:objects page)))))))

(t/deftest get-file-fragment-rejects-a-marked-fragment
  ;; Public contract: the RPC serves unmarked rows only. The internal
  ;; loader can still read an existing row marked for deletion.
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        fragment (first (th/db-query :file-data {:file-id (:id file)
                                                 :type "fragment"}))]
    (t/is (uuid? (:id fragment)))

    ;; Mark it the way a file-gc pass does.
    (th/db-update! :file-data
                   {:deleted-at (ct/now)}
                   {:file-id (:id file)
                    :id (:id fragment)
                    :type "fragment"})

    (t/testing "the internal loader still reads the marked row"
      (let [data (db/tx-run! th/*system*
                             (fn [cfg]
                               (fdata/load-pointer cfg (:id file) (:id fragment))))]
        (t/is (map? data))
        (t/is (contains? data :objects))))

    (t/testing "the public RPC rejects it"
      (let [out (th/command! {::th/type :get-file-fragment
                              ::rpc/profile-id (:id profile)
                              :file-id (:id file)
                              :fragment-id (:id fragment)})
            err (:error out)]
        (t/is (th/ex-info? err))
        (t/is (= :not-found (:type (ex-data err))))
        (t/is (= :object-not-found (:code (ex-data err))))))))

(t/deftest get-file-fragment-returns-only-public-fields
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        fragment (first (th/db-query :file-data {:file-id (:id file)
                                                 :type "fragment"}))]

    (t/is (uuid? (:id fragment)))

    (t/testing "a fragment on hot storage resolves"
      (let [out (th/command! {::th/type :get-file-fragment
                              ::rpc/profile-id (:id profile)
                              :file-id (:id file)
                              :fragment-id (:id fragment)})]
        (t/is (nil? (:error out)))
        (let [result (:result out)]
          (t/is (contains? result :data))
          (t/is (= #{:id :file-id :created-at :data}
                   (set (keys result)))))))

    (t/testing "a fragment moved to cold storage still resolves"
      (let [stored (th/store-file-data-in-storage (:id file) (:id fragment))]
        (t/is (uuid? (:storage-object-id stored))))
      (let [out (th/command! {::th/type :get-file-fragment
                              ::rpc/profile-id (:id profile)
                              :file-id (:id file)
                              :fragment-id (:id fragment)})]
        (t/is (nil? (:error out)))
        (t/is (contains? (:result out) :data))
        (t/is (not (contains? (:result out) :storage-object-id)))))))

(defn- create-linked-library
  []
  (let [profile (th/create-profile* 1)
        params  {:profile-id (:id profile) :project-id (:default-project-id profile)}
        source  (th/create-file* 1 params)
        library (th/create-file* 2 (assoc params :is-shared true))]
    (th/link-file-to-library* {:file-id (:id source) :library-id (:id library)})
    {:profile profile :source source :library library}))

(t/deftest inventory-includes-marked-libraries
  (let [{:keys [profile source library]} (create-linked-library)
        query {::th/type :get-file-libraries
               ::rpc/profile-id (:id profile)
               :file-id (:id source)}
        at    (ct/now)]
    (th/db-update! :file {:deleted-at at} {:id (:id library)})
    (let [result (th/command-raw! query)]
      (t/is (= "no-store" (get-in (meta result) [::http/headers "cache-control"])))
      (t/is (= [(:id library)] (mapv :id result)))
      (t/is (some? (:deleted-at (first result))))
      (t/is (false? (:is-indirect (first result)))))
    (t/is (= [(:id library)] (mapv :id (th/command-raw! (assoc query :include-deleted-libraries false)))))))

(t/deftest library-resolution-can-load-marked-dependencies-of-a-marked-library
  (let [{:keys [profile source library]} (create-linked-library)
        nested (th/create-file* 3 {:profile-id (:id profile)
                                   :project-id (:default-project-id profile)
                                   :is-shared true})]
    (th/link-file-to-library* {:file-id (:id library) :library-id (:id nested)})
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id nested)})
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [libs   (bfc/get-resolved-file-libraries cfg source)
                        parent (get libs (:id library))
                        deps   (bfc/get-resolved-file-libraries cfg parent)
                        child  (get deps (:id nested))
                        id     (first (get-in nested [:data :pages]))
                        page   (get-in child [:data :pages-index id])]
                    (t/is (identical? source (get libs (:id source))))
                    (t/is (= (:id library) (:id parent)))
                    (t/is (= (:id nested) (:id (get libs (:id nested)))))
                    (t/is (identical? parent (get deps (:id parent))))
                    (t/is (= (:id nested) (:id child)))
                    (t/is (pmap/pointer-map? page))
                    (t/is (not (pmap/loaded? page)))
                    (fdata/with-pointers cfg
                      (t/is (= id (:id page)))))))))

(t/deftest repeatable-read-loads-the-original-library-after-its-project-moves
  (let [{:keys [owner file library]} (prepare-indirect-library)
        team (th/create-team* 2 {:profile-id (:id owner)})]
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
    (db/tx-run! (assoc th/*system* ::db/isolation :repeatable-read ::db/read-only true)
                (fn [cfg]
                  (let [libs (bfc/get-resolved-file-libraries cfg file)]
                    (th/command-raw! {::th/type :move-project
                                      ::rpc/profile-id (:id owner)
                                      :project-id (:project-id library)
                                      :team-id (:id team)})
                    (t/is (= (:default-team-id owner) (:team-id (get libs (:id library))))))))
    (t/is (= (:id team) (:team-id (th/db-get :project {:id (:project-id library)}))))
    (t/is (not (contains? (get-library-inventory owner file) (:id library))))))

(t/deftest get-linked-library-keeps-direct-file-access-restricted
  (let [{:keys [profile source library]} (create-linked-library)
        fragment (first (th/db-query :file-data {:file-id (:id library) :type "fragment"}))
        params   {::rpc/profile-id (:id profile)
                  :file-id (:id source)
                  :library-id (:id library)}
        at       (ct/now)]
    (th/store-file-data-in-storage (:id library) (:id library))
    (th/store-file-data-in-storage (:id library) (:id fragment))
    (th/db-update! :file {:deleted-at at} {:id (:id library)})
    (th/db-update! :file-data {:deleted-at at} {:file-id (:id library)})
    (let [file (th/command-raw! (assoc params ::th/type :get-linked-library))
          page (th/command-raw! (assoc params
                                       ::th/type :get-linked-library-fragment
                                       :fragment-id (:id fragment)))]
      (t/is (= (:id library) (:id file)))
      (t/is (= [(:id fragment)] (vec (fdata/get-used-pointer-ids (:data file)))))
      (t/is (not (contains? file :storage-object-id)))
      (t/is (= #{:id :file-id :created-at :data} (set (keys page))))
      (t/is (= (:id library) (:file-id page)))
      (t/is (map? (:data page)))
      (t/is (= "no-store" (get-in (meta file) [::http/headers "cache-control"])))
      (t/is (= "no-store" (get-in (meta page) [::http/headers "cache-control"]))))
    (let [out (th/command! {::th/type :get-file
                            ::rpc/profile-id (:id profile)
                            :id (:id library)})]
      (t/is (th/ex-of-type? (:error out) :not-found)))
    (let [out (th/command! {::th/type :get-file-fragment
                            ::rpc/profile-id (:id profile)
                            :file-id (:id library)
                            :fragment-id (:id fragment)})]
      (t/is (th/ex-of-type? (:error out) :not-found)))))

(t/deftest linked-library-fragment-rejects-pointers-outside-the-current-library
  (let [{:keys [profile source library]} (create-linked-library)
        old-page (first (th/db-query :file-data {:file-id (:id library) :type "fragment"}))
        page-id  (first (get-in library [:data :pages]))
        other    (first (th/db-query :file-data {:file-id (:id source) :type "fragment"}))
        query    {::th/type :get-linked-library-fragment
                  ::rpc/profile-id (:id profile)
                  :file-id (:id source)
                  :library-id (:id library)}]
    (update-file! :profile-id (:id profile)
                  :file-id (:id library)
                  :changes [{:type :mod-page :id page-id :name "Changed"}])
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
    (t/is (some? (th/db-get :file-data {:file-id (:id library) :id (:id old-page)})))
    (t/is (th/ex-of-type? (:error (th/command! (assoc query :fragment-id (:id old-page)))) :not-found))
    (t/is (th/ex-of-type? (:error (th/command! (assoc query :fragment-id (:id other)))) :not-found))))

(t/deftest linked-library-fragment-rechecks-origin-access
  (let [{:keys [profile source library]} (create-linked-library)
        fragment (first (th/db-query :file-data {:file-id (:id library) :type "fragment"}))
        viewer   (th/create-profile* 2)
        member   {:profile-id (:id viewer) :team-id (:default-team-id profile)}
        query    {::th/type :get-linked-library-fragment
                  ::rpc/profile-id (:id viewer)
                  :file-id (:id source)
                  :library-id (:id library)
                  :fragment-id (:id fragment)}]
    (th/db-insert! :team-profile-rel member)
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
    (t/is (= (:id fragment) (get-in (th/command! query) [:result :id])))
    (db/delete! th/*system* :team-profile-rel member)
    (t/is (th/ex-of-type? (:error (th/command! query)) :not-found))
    (t/is (th/ex-of-type? (:error (th/command! (-> query
                                                   (assoc ::th/type :get-linked-library)
                                                   (dissoc :fragment-id))))
                          :not-found))))

(t/deftest linked-library-dependency-cannot-cross-a-team-and-return
  (let [{:keys [profile source library]} (create-linked-library)
        outsider (th/create-profile* 2)
        bridge   (th/create-file* 3 {:profile-id (:id outsider)
                                     :project-id (:default-project-id outsider)
                                     :is-shared true})
        query    {::rpc/profile-id (:id profile)
                  :file-id (:id source)}]
    (db/delete! th/*system* :file-library-rel {:file-id (:id source) :library-file-id (:id library)})
    (th/db-insert! :file-library-rel {:file-id (:id source) :library-file-id (:id bridge)})
    (th/db-insert! :file-library-rel {:file-id (:id bridge) :library-file-id (:id library)})
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
    (t/is (= [] (:result (th/command! (assoc query
                                             ::th/type :get-file-libraries)))))
    (t/is (th/ex-of-type? (:error (th/command! (assoc query
                                                      ::th/type :get-linked-library
                                                      :library-id (:id library))))
                          :not-found))))

(t/deftest linked-library-fragment-follows-the-last-valid-path
  (let [{:keys [profile source library]} (create-linked-library)
        project  (th/create-project* 2 {:profile-id (:id profile)
                                        :team-id (:default-team-id profile)})
        bridge   (th/create-file* 3 {:profile-id (:id profile)
                                     :project-id (:id project)
                                     :is-shared true})
        fragment (first (th/db-query :file-data {:file-id (:id library) :type "fragment"}))
        direct   {:file-id (:id source) :library-file-id (:id library)}
        query    {::th/type :get-linked-library-fragment
                  ::rpc/profile-id (:id profile)
                  :file-id (:id source)
                  :library-id (:id library)
                  :fragment-id (:id fragment)}]
    (th/link-file-to-library* {:file-id (:id source) :library-id (:id bridge)})
    (th/link-file-to-library* {:file-id (:id bridge) :library-id (:id library)})
    (th/db-insert! :file-library-rel {:file-id (:id library) :library-file-id (:id source)})
    (th/db-update! :project {:deleted-at (ct/now)} {:id (:id project)})
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
    (db/delete! th/*system* :file-library-rel direct)
    (let [query' (-> query
                     (select-keys [::rpc/profile-id :file-id])
                     (assoc ::th/type :get-file-libraries))
          rows   (th/command-raw! query')
          libs   (into {} (map (juxt :id identity)) rows)]
      (t/is (= 2 (count rows)))
      (t/is (= #{(:id bridge) (:id library)} (set (keys libs))))
      (t/is (some? (:deleted-at (get libs (:id bridge)))))
      (t/is (true? (:is-indirect (get libs (:id library))))))
    (t/is (= (:id fragment) (get-in (th/command! query) [:result :id])))
    (db/delete! th/*system* :file-library-rel {:file-id (:id source) :library-file-id (:id bridge)})
    (t/is (some? (th/db-get :file-library-sync direct)))
    (t/is (= [] (th/command-raw! {::th/type :get-file-libraries
                                  ::rpc/profile-id (:id profile) :file-id (:id source)})))
    (t/is (th/ex-of-type? (:error (th/command! (-> query
                                                   (assoc ::th/type :get-linked-library)
                                                   (dissoc :fragment-id))))
                          :not-found))
    (t/is (th/ex-of-type? (:error (th/command! query)) :not-found))))

(t/deftest share-link-fragment-access-denied
  (let [owner   (th/create-profile* 1 {:is-active true})
        viewer  (th/create-profile* 2 {:is-active true})
        proj-id (:default-project-id owner)

        file    (th/create-file* 1 {:profile-id (:id owner)
                                    :project-id proj-id
                                    :is-shared false})

        page-a  (get-in file [:data :pages 0])

        ;; Create share-link
        share   (th/command! {::th/type :create-share-link
                              ::rpc/profile-id (:id owner)
                              :file-id (:id file)
                              :pages #{page-a}
                              :who-comment "team"
                              :who-inspect "all"})
        share-id (get-in share [:result :id])]

    (t/testing "share-link holder cannot access file fragments"
      (let [out (th/command! {::th/type :get-file-fragment
                              ::rpc/profile-id (:id viewer)
                              :file-id (:id file)
                              :fragment-id (uuid/random)
                              :share-id share-id})
            err (:error out)
            edata (ex-data err)]
        (t/is (th/ex-info? err))
        (t/is (= :not-found (:type edata)))
        (t/is (= :object-not-found (:code edata)))))))

(t/deftest create-file-rejects-client-id
  (let [prof    (th/create-profile* 1 {:is-active true})
        sent-id (uuid/next)
        out     (th/command! {::th/type :create-file
                              ::rpc/profile-id (:id prof)
                              :project-id (:default-project-id prof)
                              :name "file with client id"
                              :id sent-id})]
    (t/is (th/ex-info? (:error out)))
    (t/is (th/ex-of-type? (:error out) :validation))
    (t/is (th/ex-of-code? (:error out) :params-validation))))
(t/deftest get-file-plugin-data
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared  false})]

    ;; A file without plugin data returns an empty map
    (let [out (th/command! {::th/type :get-file-plugin-data
                            ::rpc/profile-id (:id profile)
                            :id (:id file)})]
      (t/is (nil? (:error out)))
      (t/is (= {} (:result out))))

    ;; Set file-level plugin data through a change
    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :set-plugin-data
       :object-type :file
       :namespace :shared/traceability
       :key "req-id"
       :value "REQ-123"}])

    ;; The full plugin-data map is returned
    (let [out (th/command! {::th/type :get-file-plugin-data
                            ::rpc/profile-id (:id profile)
                            :id (:id file)})]
      (t/is (nil? (:error out)))
      (t/is (= {:shared/traceability {"req-id" "REQ-123"}} (:result out))))

    ;; A namespace filter narrows the result
    (let [out (th/command! {::th/type :get-file-plugin-data
                            ::rpc/profile-id (:id profile)
                            :id (:id file)
                            :namespace :shared/traceability})]
      (t/is (nil? (:error out)))
      (t/is (= {:shared/traceability {"req-id" "REQ-123"}} (:result out))))

    ;; A filter on an absent namespace returns an empty map
    (let [out (th/command! {::th/type :get-file-plugin-data
                            ::rpc/profile-id (:id profile)
                            :id (:id file)
                            :namespace :plugin/absent})]
      (t/is (nil? (:error out)))
      (t/is (= {} (:result out))))))

(t/deftest get-file-plugin-data-forbidden
  (let [owner (th/create-profile* 1 {:is-active true})
        other (th/create-profile* 2 {:is-active true})
        file  (th/create-file* 1 {:profile-id (:id owner)
                                  :project-id (:default-project-id owner)
                                  :is-shared  false})
        out   (th/command! {::th/type :get-file-plugin-data
                            ::rpc/profile-id (:id other)
                            :id (:id file)})]

    (t/is (not (nil? (:error out))))
    (let [edata (-> out :error ex-data)]
      (t/is (= :not-found (:type edata))))))

(t/deftest get-file-tokens-without-tokens
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared  false})
        out     (th/command! {::th/type :get-file-tokens
                              ::rpc/profile-id (:id profile)
                              :file-id (:id file)})]
    (t/is (nil? (:error out)))
    (t/is (nil? (:result out)))))

(t/deftest get-file-tokens-with-tokens
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared  false})
        set-id   (uuid/next)
        token-id (uuid/next)]

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :changes
     [{:type :set-token-set
       :id set-id
       :attrs {:id set-id :name "brand-core"}}
      {:type :set-token
       :set-id set-id
       :token-id token-id
       :attrs {:id token-id
               :name "color.primary-base"
               :type :color
               :value "#ff0000"}}])

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 1
     :changes
     [{:type :set-tokens-status
       :theme-ids #{}
       :set-ids #{set-id}}])

    (let [out (th/command! {::th/type :get-file-tokens
                            ::rpc/profile-id (:id profile)
                            :file-id (:id file)})
          dtcg (:result out)]
      (t/is (nil? (:error out)))
      (t/is (= "#ff0000" (get-in dtcg ["brand-core" "color" "primary-base" "$value"])))
      (t/is (= "color" (get-in dtcg ["brand-core" "color" "primary-base" "$type"])))
      (t/is (= ["brand-core"] (get-in dtcg ["$metadata" "tokenSetOrder"])))
      (t/is (= #{"brand-core"} (set (get-in dtcg ["$metadata" "activeSets"])))))))

(t/deftest get-file-tokens-of-a-file-without-tokens-status
  ;; Some files hold a tokens library and no status: they export with
  ;; every theme and set inactive
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared  false})]

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :changes
     [{:type :set-tokens-lib
       :tokens-lib (-> (ctob/make-tokens-lib)
                       (ctob/add-set (ctob/make-token-set :name "brand-core"))
                       (ctob/add-theme (ctob/make-token-theme :name "Dark"
                                                              :group ""
                                                              :sets #{"brand-core"})))}])

    (let [out  (th/command! {::th/type :get-file-tokens
                             ::rpc/profile-id (:id profile)
                             :file-id (:id file)})
          dtcg (:result out)]
      (t/is (nil? (:error out)))
      (t/is (= ["brand-core"] (get-in dtcg ["$metadata" "tokenSetOrder"])))
      (t/is (empty? (get-in dtcg ["$metadata" "activeSets"])))
      (t/is (empty? (get-in dtcg ["$metadata" "activeThemes"]))))))

(t/deftest get-file-tokens-forbidden
  (let [owner (th/create-profile* 1 {:is-active true})
        other (th/create-profile* 2 {:is-active true})
        file  (th/create-file* 1 {:profile-id (:id owner)
                                  :project-id (:default-project-id owner)
                                  :is-shared  false})
        out   (th/command! {::th/type :get-file-tokens
                            ::rpc/profile-id (:id other)
                            :file-id (:id file)})]
    (t/is (th/ex-info? (:error out)))
    (t/is (th/ex-of-type? (:error out) :not-found))))

(t/deftest delete-file-audit-event-carries-team-id
  ;; The event already carries the project id, so the resolver could find the
  ;; team; the command has the team row and sets the id without a lookup.
  (let [profile (th/create-profile* 1 {:is-active true})
        team    (th/create-team* 1 {:profile-id (:id profile)})
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:id team)})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:id project)})
        wrapped (th/command-raw! {::th/type :delete-file
                                  ::rpc/profile-id (:id profile)
                                  :id (:id file)})]
    (t/is (= (:id team)
             (get-in (meta wrapped) [:app.loggers.audit/props :team-id])))))

(t/deftest create-file-audit-event-carries-its-id
  ;; The command returns the new file but did not emit its id, so a consumer
  ;; could not key a local projection.
  (let [profile (th/create-profile* 1 {:is-active true})
        team    (th/create-team* 1 {:profile-id (:id profile)})
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:id team)})
        out     (th/command! {::th/type :create-file
                              ::rpc/profile-id (:id profile)
                              :project-id (:id project)
                              :name "foobar"
                              :is-shared false})]
    (t/is (th/success? out))
    (t/is (= (get-in out [:result :id])
             (get-in (meta (:result out)) [:app.loggers.audit/props :id])))
    (t/is (= (:id team)
             (get-in (meta (:result out)) [:app.loggers.audit/props :team-id])))))

(t/deftest file-gc-does-not-audit-a-media-trim
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        so-id   (uuid/next)]
    (th/db-insert! :storage-object {:id so-id :size 10 :backend "test"})
    (th/create-file-media-object* {:file-id (:id file)
                                   :media-id so-id
                                   :name "unused-media"
                                   :mtype "image/svg+xml"})

    ;; Even with audit persistence on, file-gc does not trim media or report a trim.
    (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
      (th/with-audit-config (conj cf/flags :nexus)
        (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))
        (t/is (not-any? #(= "file-gc" (:name (second %)))
                        (:call-args-list @audit-mock)))))

    (t/is (some? (th/db-get :file-media-object {:file-id (:id file) :media-id so-id})))))

(t/deftest update-file-audit-event-carries-the-file-change-id
  ;; The event says that a file was saved, but not what changed: the
  ;; revision row records what changed, so its id travels in the event.
  (let [profile    (th/create-profile* 1 {:is-active true})
        file       (th/create-file* 1 {:profile-id (:id profile)
                                       :project-id (:default-project-id profile)
                                       :is-shared false})
        result     (update-file! :file-id (:id file)
                                 :profile-id (:id profile)
                                 :revn 0
                                 :changes [{:type :mod-page
                                            :id (-> file :data :pages first)
                                            :name "Renamed"}])
        props      (get-in (meta result) [:app.loggers.audit/replace-props])
        change-id  (:file-change-id props)
        revision   (th/db-get :file-change {:file-id (:id file) :kind 2 :revn 1})]
    ;; The event points at the change row of this save.
    (t/is (uuid? change-id))
    (t/is (= (:id revision) change-id))
    ;; The prop survives `clean-props`: a plain key with a uuid value.
    (t/is (= change-id
             (:file-change-id (audit/clean-props props))))))

(t/deftest get-team-shared-files-skips-files-that-fail-to-load
  (let [profile  (th/create-profile* 1)
        file1    (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared true})
        file2    (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared true})
        get-file (deref #'files/get-file-with-summary)]

    ;; Old file data can fail with a JVM Error (an assert or a deep
    ;; recursion), not only with an exception.
    (doseq [cause [(ex-info "broken file" {:type :assertion})
                   (AssertionError. "point instance expected")
                   (StackOverflowError.)]]
      (let [broken  (fn [cfg id]
                      (if (= id (:id file1))
                        (throw cause)
                        (get-file cfg id)))
            out     (with-redefs-fn {#'files/get-file-with-summary broken}
                      #(th/command! {::th/type :get-team-shared-files
                                     ::rpc/profile-id (:id profile)
                                     :team-id (:default-team-id profile)}))]
        (t/is (th/success? out) (str "skips file failing with " (class cause)))
        (t/is (= #{(:id file2)} (into #{} (map :id) (:result out))))))))

(t/deftest get-team-shared-files-repairs-invalid-children-ids
  ;; A stored shared file that lists nil and a dangling id in :shapes and
  ;; has not run 0033 yet: the migrations repair it on load, so it is
  ;; listed instead of skipped.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true})
        page-id (first (get-in file [:data :pages]))
        root    [:data :pages-index page-id :objects uuid/zero :shapes]
        broken  (-> (bfc/get-file th/*system* (:id file) :realize? true)
                    (update-in root conj nil (str (uuid/next)))
                    (assoc :migrations (disj fmg/available-migrations
                                             "0033-normalize-main-instance-names-v3")))
        _       (db/tx-run! th/*system*
                            (fn [cfg]
                              (bfc/update-file! cfg broken ::bfc/reset-migrations? true)))
        out     (th/command! {::th/type :get-team-shared-files
                              ::rpc/profile-id (:id profile)
                              :team-id (:default-team-id profile)})]

    (t/is (th/success? out))
    (t/is (= #{(:id file)} (into #{} (map :id) (:result out))))
    (t/is (= [] (get-in (bfc/get-file th/*system* (:id file) :realize? true) root))
          "the repaired data is stored")))

(t/deftest clients-without-token-values-cant-save
  (let [prof     (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id prof)
                                     :project-id (:default-project-id prof)})
        page-id  (get-in file [:data :pages 0])
        save     (fn [features revn]
                   (let [id (uuid/next)]
                     (th/command! {::th/type :update-file-v2
                                   ::rpc/profile-id (:id prof)
                                   :id (:id file)
                                   :session-id (uuid/next)
                                   :revn revn
                                   :vern 0
                                   :features features
                                   :commits [(th/editor-commit [(th/add-rect-change page-id id)] revn)]})))
        current  (cfeat/get-enabled-features cf/flags)]

    (t/testing "a client that records token values saves"
      (t/is (contains? current "token-values/v1"))
      (t/is (nil? (:error (save current 0)))))

    (t/testing "a client from before the token values is refused"
      (let [{:keys [error]} (save (disj current "token-values/v1") 1)]
        (t/is (th/ex-info? error))
        (t/is (= :feature-not-supported (th/ex-code error)))))))

(t/deftest token-values-is-only-enabled-by-its-flag
  (t/is (not (contains? cfeat/default-features "token-values/v1")))
  (t/is (= "token-values/v1" (#'cfeat/flag->feature :feature-token-values))))

(t/deftest get-team-shared-files-does-not-expose-the-storage-pointer
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true})]

    (let [stored (th/store-file-data-in-storage (:id file) (:id file))]
      (t/is (uuid? (:storage-object-id stored))))

    (let [out    (th/command! {::th/type :get-team-shared-files
                               ::rpc/profile-id (:id profile)
                               :team-id (:default-team-id profile)})
          result (:result out)]
      (t/is (nil? (:error out)))
      (t/is (= #{(:id file)} (into #{} (map :id) result)))
      (t/is (every? #(not (contains? % :storage-object-id)) result)))))

(t/deftest save-reads-the-file-row-for-update
  ;; The save persists the map it read, so the read holds the `file` row from
  ;; the read to the write, with the exclusive lock: the migration-on-read
  ;; re-read cannot upgrade a shared one and deadlock with another reader.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        page-id (first (get-in file [:data :pages]))
        [_ sqls] (th/read-recording-sql
                  #(update-file! :profile-id (:id profile)
                                 :file-id (:id file)
                                 :revn 0
                                 :changes [(th/add-rect-change page-id (uuid/random))]))]
    (t/is (some #(= (str bfc/sql:get-file " FOR UPDATE of f") %) sqls))
    (t/is (not-any? #(str/includes? % "FOR SHARE") sqls))))

(t/deftest get-team-shared-files-does-not-return-the-applied-migrations
  ;; The applied migrations are read bookkeeping for the write path: this
  ;; summary is not where a client completes a read, so both cache paths strip
  ;; the key. The recorded SQL proves which path ran: a miss reads the file, a
  ;; hit reads the row only.
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true})
        shared  (fn []
                  (th/command! {::th/type :get-team-shared-files
                                ::rpc/profile-id (:id profile)
                                :team-id (:default-team-id profile)}))]
    ;; Redis is not reset between tests and the helper builds deterministic
    ;; file ids: drop the entry so the first call is a real cache miss.
    (rds/run! th/*system*
              (fn [{:keys [::rds/conn]}]
                (rds/del conn (files/file-summary-cache-key (:id file)))))
    (with-redefs [cf/flags (conj cf/flags :redis-cache)]
      (let [[miss sqls-miss] (th/read-recording-sql shared)
            [hit  sqls-hit]  (th/read-recording-sql shared)]
        (t/is (= [bfc/sql:get-file] sqls-miss))
        (t/is (= [bfc/sql:get-file-without-data] sqls-hit))

        (t/testing "the cache miss does not carry the applied migrations"
          (t/is (nil? (:error miss)))
          (t/is (= #{(:id file)} (into #{} (map :id) (:result miss))))
          (t/is (every? #(not (contains? % :migrations)) (:result miss))))

        (t/testing "the cache hit does not carry the applied migrations"
          (t/is (nil? (:error hit)))
          (t/is (= (into #{} (map :id) (:result miss))
                   (into #{} (map :id) (:result hit))))
          (t/is (every? #(not (contains? % :migrations)) (:result hit))))))))

(t/deftest add-page-rejects-an-invalid-shape
  ;; Duplicate page and the undo of a page deletion send the whole page as
  ;; the client holds it. A tab that loaded the file before a migration
  ;; ran holds the old format, here camelCase svg attrs (#13107), and the
  ;; page must not reach the file: the next migrating read would reject
  ;; the whole file.
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})
        page-id  (uuid/next)
        shape-id (uuid/next)
        shape    (cts/setup-shape {:id shape-id :type :rect :name "rect"
                                   :x 0 :y 0 :width 10 :height 10
                                   :parent-id uuid/zero :frame-id uuid/zero
                                   :svg-attrs {:fillRule "nonzero"}})
        page     (-> (ctp/make-empty-page {:id page-id :name "Copy"})
                     (assoc-in [:objects shape-id] shape)
                     (update-in [:objects uuid/zero :shapes] (fnil conj []) shape-id))
        out      (th/command! {::th/type :update-file-v2
                               ::rpc/profile-id (:id profile)
                               :id (:id file)
                               :session-id (uuid/random)
                               :revn 0
                               :vern 0
                               :features cfeat/supported-features
                               :commits [(th/editor-commit [{:type :add-page :id page-id :page page}])]})
        stored   (bfc/get-file th/*system* (:id file) :migrate? false :realize? true)]
    (t/is (th/success? out))
    (t/is (= :data-validation (get-in out [:result :rejected :error :code])))
    (t/is (not (contains? (get-in stored [:data :pages-index]) page-id)))))
