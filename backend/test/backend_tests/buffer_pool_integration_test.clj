;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.buffer-pool-integration-test
  (:require
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.jobs :as jobs]
   [app.main :as main]
   [app.rpc :as rpc]
   [app.setup.buffer-pool :as buffers]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(defn- init-pooled-system
  [next]
  (with-redefs [main/system-config
                (assoc main/system-config ::buffers/pool
                       {:backend :heap
                        :classes [{:capacity 65536 :slots 1}]
                        :max-bytes 65536})]
    (th/state-init next)))

(t/use-fixtures :once init-pooled-system)
(t/use-fixtures :each (th/serial th/database-reset th/clean-storage))

(def ^:private ^:dynamic *entry* nil)

(defn- wait-for
  [pending]
  (let [result (deref pending 20000 ::timeout)]
    (when (= ::timeout result)
      (throw (ex-info "Timed out waiting for the read" {})))
    result))

(defn- get-page-fragment
  [file-id page-id]
  (let [rows (th/db-query :file-data {:file-id file-id :type "fragment"})]
    (or (some (fn [row]
                (let [data (blob/decode (:data row))]
                  (when (= page-id (:id data))
                    (assoc row :data data))))
              rows)
        (throw (ex-info "Page fragment not found" {})))))

(defn- get-fragment-through-rpc
  [profile-id file-id fragment-id]
  (binding [*entry* :rpc]
    (th/command! {::th/type :get-file-fragment
                  ::rpc/profile-id profile-id
                  :file-id file-id
                  :fragment-id fragment-id})))

(defn- run-export
  [profile-id file-id]
  (binding [*entry* :export]
    (let [job-id (th/create-job* :export-binfile {:profile-id profile-id})]
      (jobs/invoke (assoc th/*system*
                          ::jobs/name :export-binfile
                          ::jobs/params {:file-ids #{file-id}
                                         :export-type :detach-libraries}
                          ::jobs/context (jobs/make-context (jobs/get-job th/*system* job-id)))))))

(t/deftest fragment-rpc-and-export-job-share-the-configured-pool
  (let [profile    (th/create-profile* 1 {:is-active true})
        profile-id (:id profile)
        page-id    (uuid/next)
        file-id    (binding [cf/config (assoc cf/config
                                              :file-data-backend "db"
                                              :default-blob-version 5)]
                     (:id (th/create-file* 1 {:profile-id profile-id
                                              :project-id (:default-project-id profile)
                                              :page-id page-id})))
        fragment   (get-page-fragment file-id page-id)
        pool       (::buffers/pool th/*system*)
        borrowed   (promise)
        release    (promise)
        attempts   (atom [])
        try-use    buffers/try-use-with-capacity]
    ;; Use v4 only for the page fragment to isolate the pool request.
    (th/db-update! :file-data
                   {:data (blob/encode (:data fragment) {:version 4})}
                   {:id (:id fragment) :file-id file-id})
    (with-redefs [buffers/try-use-with-capacity
                  (fn [p size decode]
                    (let [result (try-use p size (fn [scratch capacity]
                                                   (when (= :rpc *entry*)
                                                     (deliver borrowed true)
                                                     (wait-for release))
                                                   (decode scratch capacity)))]
                      (swap! attempts conj [*entry* (identical? p pool)
                                            (if (identical? result buffers/miss) :miss :hit)])
                      result))]
      (let [rpc-result (future (get-fragment-through-rpc profile-id file-id (:id fragment)))]
        (try
          (wait-for borrowed)
          (t/testing "export can read the same fragment when the RPC holds the only slot"
            (let [result (wait-for (future (run-export profile-id file-id)))]
              (t/is (uuid? (:resource-id result)))
              (t/is (= [[:export true :miss]] @attempts))))
          (finally
            (deliver release true)))

        (t/testing "the RPC decodes through its loan, and export can reuse that slot"
          (let [out (wait-for rpc-result)
                result (run-export profile-id file-id)]
            (t/is (nil? (:error out)))
            (t/is (= page-id (get-in out [:result :data :id])))
            (t/is (uuid? (:resource-id result)))
            (t/is (= [[:export true :miss] [:rpc true :hit] [:export true :hit]]
                     @attempts))))

        (t/testing "a subsequent internal read outside either entry point does not borrow"
          (let [before @attempts
                loaded (db/tx-run! th/*system*
                                   (fn [cfg]
                                     (fdata/load-pointer cfg file-id (:id fragment))))]
            (t/is (= page-id (:id loaded)))
            (t/is (= before @attempts))))))))
