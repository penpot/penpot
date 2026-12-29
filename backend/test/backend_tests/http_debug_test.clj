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
   [app.db :as db]
   [app.http.debug :as debug]
   [app.rpc.commands.access-token :as access-token]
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

(t/deftest block-profile-revokes-access-tokens
  (let [profile (th/create-profile* 1 {:is-active true})
        other   (th/create-profile* 2 {:is-active true})
        _       (db/tx-run! th/*system* access-token/create-access-token
                            (:id profile) "personal" nil nil)
        _       (db/tx-run! th/*system* access-token/create-access-token
                            (:id other) "other" nil nil)
        handler (deref #'debug/resend-email-notification)
        result  (handler th/*system* {:params {:email (:email profile)
                                               :force true
                                               :block true}})]
    (t/is (= 200 (::yres/status result)))
    (t/is (true? (:is-blocked (th/db-get :profile {:id (:id profile)}))))
    (t/is (empty? (th/db-query :access-token {:profile-id (:id profile)})))
    (t/is (= 1 (count (th/db-query :access-token {:profile-id (:id other)}))))))
