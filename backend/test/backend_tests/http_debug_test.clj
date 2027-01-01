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
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-snapshots :as fsnap]
   [app.http :as http]
   [app.http.debug :as debug]
   [app.http.session :as session]
   [app.setup.clock :as clock]
   [app.storage :as sto]
   [backend-tests.helpers :as th]
   [clojure.string :as str]
   [clojure.test :as t]
   [datoteka.io :as io]
   [yetti.response :as-alias yres]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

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
  [file-id]
  {:changes (th/db-exec! ["SELECT to_jsonb(c)::text AS state FROM file_change c
                          WHERE c.file_id = ? ORDER BY c.id" file-id])
   :payloads (th/db-exec! ["SELECT to_jsonb(d)::text AS state FROM file_data d
                           WHERE d.file_id = ? AND d.type IN ('snapshot', 'revision') ORDER BY d.id"
                           file-id])})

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

(t/deftest repair-file-does-not-write-a-backup-snapshot
  (let [{:keys [file-id frame-path]} (setup-broken-rectangle)
        before  (history-state file-id)
        result  (repair-file file-id)
        updated (bfc/get-file th/*system* file-id :migrate? false :realize? true)]
    (t/is (= 200 (::yres/status result)))
    (t/is (= uuid/zero (get-in updated frame-path)))
    (t/is (= before (history-state file-id)))))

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
      (t/is (= before (history-state file-id))))))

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

(defn- admin-cookie
  [profile]
  (let [cfg   th/*system*
        sess  (session/create-session (:app.http.session/manager cfg)
                                      {:profile-id (:id profile)})
        token (:token (#'session/assign-token cfg sess))]
    {(cf/get :auth-token-cookie-name) token}))

(defn- debug-request
  [admin {:keys [method path params site]
          :or   {method :get}}]
  (binding [cf/config (assoc cf/config :admins #{(:email admin)})]
    (let [router  (#'http/router-handler (:app.http/router th/*system*))
          headers (cond-> {} site (assoc "sec-fetch-site" site))
          request (assoc (th/make-dummy-request
                          {:method method
                           :path path
                           :headers headers
                           :cookies (admin-cookie admin)})
                         :params (or params {}))]
      (router request))))

(t/deftest debug-resend-email-action-rejects-get
  (let [admin   (th/create-profile* 1 {:is-active true})
        target  (th/create-profile* 2 {:is-active true})
        response (debug-request admin
                                {:method :get
                                 :path "/dbg/actions/resend-email-verification"
                                 :params {:email (:email target)
                                          :force "on"
                                          :block "Block"}})]
    (t/is (= 405 (::yres/status response)))
    (t/is (not (:is-blocked (th/db-get :profile {:id (:id target)}))))))

(t/deftest debug-action-routes-reject-get
  (let [admin (th/create-profile* 1 {:is-active true})]
    (t/is (= 405 (::yres/status (debug-request admin {:method :get :path "/dbg/actions/file-repair"}))))
    (t/is (= 405 (::yres/status (debug-request admin {:method :get :path "/dbg/actions/file-export"}))))
    (t/is (= 405 (::yres/status (debug-request admin {:method :get :path "/dbg/actions/file-import"}))))
    (t/is (= 405 (::yres/status (debug-request admin {:method :get :path "/dbg/actions/file-raw-export-import"}))))))

(t/deftest debug-set-virtual-clock-rejects-get
  (let [admin  (th/create-profile* 1 {:is-active true})
        before (clock/get-offset (:id admin))
        result (debug-request admin
                              {:method :get
                               :path "/dbg/actions/set-virtual-clock"
                               :params {:offset "3h"}})]
    (t/is (= 405 (::yres/status result)))
    (t/is (= before (clock/get-offset (:id admin))))))

(t/deftest debug-handle-team-features-rejects-get
  (let [admin    (th/create-profile* 1 {:is-active true})
        team-id  (:default-team-id admin)
        features #(db/decode-pgarray (:features (th/db-get :team {:id team-id})) #{})
        before   (features)
        feature  (first before)
        result   (debug-request admin
                                {:method :get
                                 :path "/dbg/actions/handle-team-features"
                                 :params {:team-id (str team-id)
                                          :feature feature
                                          :action "disable"
                                          :force "on"
                                          :skip-check "on"}})]
    (t/is (some? feature))
    (t/is (= 405 (::yres/status result)))
    (t/is (= before (features)))))

(t/deftest debug-actions-reject-cross-site-fetch-metadata
  (let [admin  (th/create-profile* 1 {:is-active true})
        target (th/create-profile* 2 {:is-active true})
        path   "/dbg/actions/resend-email-verification"
        params {:email (:email target)
                :force "on"
                :block "Block"}]
    (t/is (= 403 (::yres/status (debug-request admin
                                               {:method :post
                                                :path path
                                                :params params
                                                :site "cross-site"}))))
    (t/is (= 403 (::yres/status (debug-request admin
                                               {:method :post
                                                :path path
                                                :params params
                                                :site "same-site"}))))
    (t/is (= 403 (::yres/status (debug-request admin
                                               {:method :post
                                                :path path
                                                :params params
                                                :site "none"}))))
    (t/is (not (:is-blocked (th/db-get :profile {:id (:id target)}))))))

(t/deftest debug-actions-allow-same-origin-and-missing-fetch-metadata
  (let [admin   (th/create-profile* 1 {:is-active true})
        target1 (th/create-profile* 2 {:is-active true})
        target2 (th/create-profile* 3 {:is-active true})
        path    "/dbg/actions/resend-email-verification"]
    (t/is (= 200 (::yres/status (debug-request admin
                                               {:method :post
                                                :path path
                                                :params {:email (:email target1)
                                                         :force "on"
                                                         :block "Block"}
                                                :site "same-origin"}))))
    (t/is (:is-blocked (th/db-get :profile {:id (:id target1)})))
    (t/is (= 200 (::yres/status (debug-request admin
                                               {:method :post
                                                :path path
                                                :params {:email (:email target2)
                                                         :force "on"
                                                         :block "Block"}}))))
    (t/is (:is-blocked (th/db-get :profile {:id (:id target2)})))))

(t/deftest debug-read-actions-enforce-fetch-metadata
  (let [admin  (th/create-profile* 1 {:is-active true})
        file   (th/create-file* 1 {:profile-id (:id admin)
                                   :project-id (:default-project-id admin)
                                   :is-shared false})
        path   "/dbg/actions/file-validate"
        params {:file-id (str (:id file))}]
    (t/is (= 403 (::yres/status (debug-request admin
                                               {:method :get
                                                :path path
                                                :params params
                                                :site "cross-site"}))))
    (t/is (= 403 (::yres/status (debug-request admin
                                               {:method :get
                                                :path path
                                                :params params
                                                :site "same-site"}))))
    (t/is (= 200 (::yres/status (debug-request admin
                                               {:method :get
                                                :path path
                                                :params params
                                                :site "same-origin"}))))
    (t/is (= 200 (::yres/status (debug-request admin
                                               {:method :get
                                                :path path
                                                :params params
                                                :site "none"}))))
    (t/is (= 200 (::yres/status (debug-request admin
                                               {:method :get
                                                :path path
                                                :params params}))))))

(t/deftest debug-read-only-actions-reject-post
  (let [admin  (th/create-profile* 1 {:is-active true})
        file   (th/create-file* 1 {:profile-id (:id admin)
                                   :project-id (:default-project-id admin)
                                   :is-shared false})
        result (debug-request admin
                              {:method :post
                               :path "/dbg/actions/file-validate"
                               :params {:file-id (str (:id file))}})]
    (t/is (= 405 (::yres/status result)))))

(t/deftest debug-graph-action-routes-declare-methods
  (let [routes (into {}
                     (map (fn [[path route]]
                            [path (:allowed-methods route)]))
                     (#'debug/graph-action-routes th/*system*))]
    (t/is (= {"/graph-export" #{:post}
              "/graph-load" #{:post}
              "/graph-query" #{:post}
              "/graph-unload" #{:post}
              "/graph-reload" #{:post}
              "/graph-sync-status" #{:get}
              "/graph-data" #{:get}
              "/graph-files" #{:get}}
             routes))))

(t/deftest debug-raw-export-import-dispatches-by-params
  (let [admin         (th/create-profile* 1 {:is-active true})
        file          (th/create-file* 1 {:profile-id (:id admin)
                                          :project-id (:default-project-id admin)
                                          :is-shared false})
        path          "/dbg/actions/file-raw-export-import"
        files-count   #(count (th/db-query :file {:project-id (:default-project-id admin)}))
        download      (debug-request admin
                                     {:method :post
                                      :path path
                                      :params {:file-id (str (:id file))
                                               :download "Download"}
                                      :site "same-origin"})
        body          (::yres/body download)]
    (t/is (= 200 (::yres/status download)))
    (t/is (= 1 (files-count)))
    (t/is (= 405 (::yres/status (debug-request admin
                                               {:method :get
                                                :path path
                                                :params {:file-id (str (:id file))
                                                         :clone "Clone"}}))))
    (t/is (= 1 (files-count)))
    (let [clone (debug-request admin
                               {:method :post
                                :path path
                                :params {:file-id (str (:id file))
                                         :clone "Clone"}
                                :site "same-origin"})]
      (t/is (= 201 (::yres/status clone)))
      (t/is (= "OK CLONED" (::yres/body clone))))
    (t/is (= 2 (files-count)))
    (let [tmp (java.io.File/createTempFile "penpot-raw-" ".bin")]
      (try
        (with-open [out (java.io.FileOutputStream. tmp)]
          (.write out ^bytes body))
        (let [upload (debug-request admin
                                    {:method :post
                                     :path path
                                     :params {:file {:path (str tmp)}}
                                     :site "same-origin"})]
          (t/is (= 201 (::yres/status upload)))
          (t/is (= "OK CREATED" (::yres/body upload))))
        (t/is (= 3 (files-count)))
        (finally
          (.delete tmp))))))
