;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.http-debug-test
  "The /dbg validate action walks the whole file and its libraries: it
  must hand `get-resolved-file-libraries` the file (not its id) and
  resolve the pointer-mapped pages with the file's own loader."
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.v3 :as bf.v3]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-snapshots :as fsnap]
   [app.http.debug :as debug]
   [app.http.session :as session]
   [app.storage :as sto]
   [backend-tests.helpers :as th]
   [clojure.string :as str]
   [clojure.test :as t]
   [datoteka.io :as io]
   [yetti.response :as-alias yres]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(t/deftest raw-upload-cannot-replace-an-existing-file
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        result  (#'debug/download-file-data th/*system* {:params {:file-id (str (:id file))
                                                                  :download true}})]
    (with-redefs [io/read* (constantly (::yres/body result))]
      (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"raw imports cannot replace"
                              (#'debug/upload-file-data th/*system*
                                                        {::session/profile-id (:id profile)
                                                         :params {:reuseid true :file {:path "upload" :filename (str (:id file))}}}))))))

(t/deftest validate-file-action-resolves-pointer-mapped-data
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        handler (deref #'debug/validate-file)
        result  (handler th/*system* {:params {:file-id (str (:id file))}})]

    (t/is (= 200 (::yres/status result)))
    (t/is (= "NO VALIDATION ERRORS FOUND" (::yres/body result)))))

(defn- history-state
  [file-id & [except-revision-id]]
  {:changes (th/db-exec! ["SELECT to_jsonb(c)::text AS state FROM file_change c
                          WHERE c.file_id = ? AND c.id IS DISTINCT FROM ?::uuid ORDER BY c.id"
                          file-id except-revision-id])
   :payloads (th/db-exec! ["SELECT to_jsonb(d)::text AS state FROM file_data d
                            WHERE d.file_id = ? AND d.id IS DISTINCT FROM ?::uuid
                              AND d.type IN ('snapshot', 'revision') ORDER BY d.id"
                           file-id except-revision-id])})

(defn- setup-broken-rectangle
  []
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        file-id  (:id file)
        page-id  (first (get-in file [:data :pages]))
        shape-id (uuid/next)
        frame-id (uuid/next)
        path     [:data :pages-index page-id :objects shape-id :frame-id]]
    (th/update-file! :profile-id (:id profile)
                     :file-id file-id
                     :changes [(th/add-rect-change page-id shape-id)])
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [live (bfc/get-file cfg file-id :lock-for-update? true)]
                    (fdata/with-tracked-pointers cfg
                      (bfc/update-file! cfg (assoc-in live path frame-id))))))
    (let [broken (bfc/get-file th/*system* file-id :migrate? false :realize? true)]
      (t/is (= frame-id (get-in broken path))))
    {:file-id file-id :profile-id (:id profile) :frame-path path}))

(defn- repair-file
  [file-id]
  (let [handler (deref #'debug/repair-file)]
    (handler th/*system* {:params {:file-id (str file-id)}})))

(defn- assert-only-repair-appended
  [before updated]
  (let [file-id (:id updated)
        row     (th/db-get :file-change {:file-id file-id :branch-id uuid/zero :kind 2 :revn (:revn updated)})
        id      (:id row)
        payload (th/db-get :file-data {:file-id file-id :id id :type "revision"})]
    (t/is (= 2 (:revn updated)))
    (t/is (uuid? id))
    (t/is (bytes? (:data payload)))
    (t/is (= before (history-state file-id id)))))

(t/deftest repair-file-does-not-write-a-backup-snapshot
  (let [{:keys [file-id frame-path]} (setup-broken-rectangle)
        before  (history-state file-id)
        result  (repair-file file-id)
        updated (bfc/get-file th/*system* file-id :migrate? false :realize? true)]
    (t/is (= 200 (::yres/status result)))
    (t/is (= uuid/zero (get-in updated frame-path)))
    (assert-only-repair-appended before updated)))

(t/deftest repair-file-leaves-an-occupied-snapshot-slot-intact
  (let [{:keys [file-id profile-id frame-path]} (setup-broken-rectangle)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (fsnap/create cfg (bfc/get-file cfg file-id :lock-for-update? true :migrate? false)
                                {:label "Existing system snapshot"
                                 :profile-id profile-id})))
    (let [before  (history-state file-id)
          result  (repair-file file-id)
          updated (bfc/get-file th/*system* file-id :migrate? false :realize? true)]
      (t/is (= 200 (::yres/status result)))
      (t/is (= uuid/zero (get-in updated frame-path)))
      (assert-only-repair-appended before updated))))

(t/deftest debug-download-does-not-expose-the-storage-object-id
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        sobject (sto/put-object! (::sto/storage th/*system*)
                                 {::sto/content (sto/content "sobject")
                                  :content-type "application/octet-stream"
                                  :bucket "file-data"
                                  :file-id (:id file)
                                  :id (:id file)})
        _       (th/db-update! :file-data {:storage-object-id (:id sobject)}
                               {:file-id (:id file)
                                :id (:id file)})
        handler (deref #'debug/download-file-data)
        result  (handler th/*system* {:params {:file-id (str (:id file))
                                               :download true}})
        body    (String. ^bytes (::yres/body result))]

    (t/is (= 200 (::yres/status result)))
    (t/is (str/includes? (get-in result [::yres/headers "content-disposition"])
                         "attachment"))
    (t/is (not (str/includes? body "storage-object-id")))
    (t/is (not (str/includes? body "storage_object_id")))))

(t/deftest debug-import-rejects-v1-by-default
  (let [profile (th/create-profile* 1)
        path    (th/tempfile "backend_tests/test_files/template.penpot")
        cause   (try
                  (debug/import-handler
                   th/*system*
                   {:params {:file {:path path}}
                    :app.http.session/profile-id (:id profile)})
                  nil
                  (catch Throwable error error))]
    (t/is (th/ex-of-code? cause :binfile-v1-disabled))))
(defn- track-output-close
  [closed]
  (let [open-output io/output-stream]
    (fn [path]
      (proxy [java.io.FilterOutputStream] [(open-output path)]
        (close []
          (reset! closed true)
          (proxy-super close))))))

(t/deftest export-handler-closes-output-after-success
  (let [closed (atom false)
        id     (java.util.UUID/randomUUID)]
    (with-redefs [io/output-stream (track-output-close closed)
                  bf.v3/export-files! (fn [cfg]
                                        (.write ^java.io.OutputStream (::bfc/output cfg) (int 65)))]
      (let [result (debug/export-handler th/*system* {:params {:file-ids [(str id)]}})]
        (with-open [input ^java.io.InputStream (::yres/body result)]
          (t/is (= "A" (slurp input))))
        (t/is (= 200 (::yres/status result)))
        (t/is @closed)))))

(t/deftest export-handler-closes-output-after-failure
  (let [closed (atom false)
        cause  (ex-info "export failed" {})
        id     (java.util.UUID/randomUUID)]
    (with-redefs [io/output-stream (track-output-close closed)
                  bf.v3/export-files! (fn [_] (throw cause))]
      (t/is (identical? cause
                        (try (debug/export-handler th/*system* {:params {:file-ids [(str id)]}})
                             (catch Exception e e))))
      (t/is @closed))))
