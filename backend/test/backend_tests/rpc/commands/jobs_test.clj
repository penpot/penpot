;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc.commands.jobs-test
  "The creation of a user-facing job: what it answers, what it freezes and
  what it refuses before anything is stored."
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.v3 :as v3]
   [app.common.exceptions :as ex]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.http :as http]
   [app.http.session :as session]
   [app.jobs :as jobs]
   [app.jobs.storage :as js]
   [app.loggers.audit :as audit]
   [app.loggers.webhooks :as webhooks]
   [app.nitrate :as nitrate]
   [app.rpc :as-alias rpc]
   [app.rpc.climit :as-alias climit]
   [app.rpc.commands.jobs :as cmd-jobs]
   [app.rpc.commands.management :as management]
   [app.rpc.commands.projects :as projects]
   [app.rpc.quotes :as-alias quotes]
   [app.storage :as sto]
   [app.storage.tmp :as tmp]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [clojure.java.io :as jio]
   [clojure.test :as t]
   [cuerdas.core :as str]
   [datoteka.fs :as fs]
   [datoteka.io :as io]
   [mockery.core :refer [with-mocks]]
   [yetti.response :as yres])
  (:import
   java.io.ByteArrayOutputStream
   java.util.zip.ZipEntry
   java.util.zip.ZipFile
   java.util.zip.ZipOutputStream))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each (th/serial th/database-reset th/clean-storage))

(def ^:private fixture
  "A real penpot export, the same fixture the binfile tests read."
  "backend_tests/test_files/svg-attrs-camel-case.penpot")

(def ^:private real-audit-submit audit/submit)

(defn- import-fixture!
  "A file in the default project of the profile, imported from the
  fixture through the core."
  [profile]
  (-> th/*system*
      (assoc ::bfc/project-id (:default-project-id profile))
      (assoc ::bfc/profile-id (:id profile))
      (assoc ::bfc/team-id (:default-team-id profile))
      (assoc ::bfc/input (-> fixture io/resource jio/file))
      (v3/import-files!)))

(defn- create-export-binfile-job
  [profile-id file-ids & {:as extra}]
  (th/command! (merge {::th/type       :create-export-binfile-job
                       ::rpc/profile-id profile-id
                       :params         {:file-ids    file-ids
                                        :export-type :detach-libraries}}
                      extra)))

(defn- count-jobs
  []
  (count (th/db-exec! ["SELECT id FROM job"])))

(defn- count-storage-objects
  []
  (count (th/db-exec! ["SELECT id FROM storage_object"])))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; TESTS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest create-export-binfile-job-answers-with-a-pending-job
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        before  (count-storage-objects)
        out     (create-export-binfile-job (:id profile) #{file-id})]

    (t/is (th/success? out))

    (let [result (:result out)
          job    (jobs/get-job th/*system* (:id result))]

      (t/testing "the answer is enough to follow the job"
        (t/is (uuid? (:id result)))
        (t/is (= "pending" (:status result)))
        (t/is (= "export-binfile" (:name result)))
        (t/is (ct/inst? (:created-at result)))
        (t/is (pos? (- (inst-ms (:expires-at result)) (inst-ms (ct/now))))))

      (t/testing "and the row freezes what the job will do"
        (let [job-def (jobs/get-job-def (::jobs/defs th/*system*) :export-binfile)
              params  (jobs/decode-params job-def (:params job))]
          (t/is (= "new" (:status job)))
          (t/is (= "binfile" (:queue job)))
          (t/is (= 0 (:max-retries job)))
          (t/is (= (:id profile) (:profile-id job)))
          (t/is (= #{file-id} (:file-ids params)))
          (t/is (= :detach-libraries (:export-type params)))))

      (t/testing "creating a job does not run it"
        ;; no runner is running here, so a call that waited for one would
        ;; hang instead of answering: seeing the job pending and no
        ;; artifact produced is what proves the call does not wait
        (t/is (= before (count-storage-objects)))))))

(t/deftest create-export-binfile-job-freezes-the-effective-public-uri
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        data    {::th/type       :create-export-binfile-job
                 ::rpc/profile-id (:id profile)
                 :params         {:file-ids    #{file-id}
                                  :export-type :detach-libraries}}
        out     (binding [cf/config (assoc cf/config
                                           :public-uri "https://canonical.example.com/penpot"
                                           :trusted-origins #{"https://alt.example.com"})]
                  (th/command-through-middleware
                   data {:headers {"x-penpot-origin" "https://alt.example.com"}}))]
    (t/is (th/success? out))
    (let [job      (jobs/get-job th/*system* (:id (:result out)))
          job-def  (jobs/get-job-def (::jobs/defs th/*system*) :export-binfile)
          params   (jobs/decode-params job-def (:params job))]
      (t/is (= "https://alt.example.com/penpot" (:public-uri params))))))

(t/deftest create-export-binfile-job-rejects-client-public-uri
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        out     (th/command! {::th/type       :create-export-binfile-job
                              ::rpc/profile-id (:id profile)
                              :params         {:file-ids    #{file-id}
                                               :export-type :detach-libraries
                                               :public-uri  "https://client.example.com"}})]
    (t/is (not (th/success? out)))
    (t/is (= :params-validation (th/ex-code (:error out))))
    (t/is (zero? (count-jobs)))))

(t/deftest create-export-binfile-job-requires-the-export-type
  ;; the type is part of the contract of the job: a caller that does not
  ;; say how to handle the libraries gets an error, not a package it did
  ;; not ask for
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        out     (th/command! {::th/type       :create-export-binfile-job
                              ::rpc/profile-id (:id profile)
                              :params         {:file-ids #{file-id}}})]

    (t/is (not (th/success? out)))
    (t/is (= :params-validation (th/ex-code (:error out))))
    (t/testing "and nothing was created"
      (t/is (zero? (count-jobs))))))

(t/deftest create-export-binfile-job-requires-at-least-one-file
  (let [profile (th/create-profile* 1)
        out     (create-export-binfile-job (:id profile) #{})]

    (t/is (not (th/success? out)))
    (t/is (= :validation (th/ex-type (:error out))))
    (t/is (= :no-files-to-export (th/ex-code (:error out))))
    (t/testing "and nothing was created"
      (t/is (zero? (count-jobs))))))

(t/deftest create-export-binfile-job-checks-the-read-permission
  (let [owner   (th/create-profile* 1)
        other   (th/create-profile* 2)
        file-id (first (:file-ids (import-fixture! owner)))
        out     (create-export-binfile-job (:id other) #{file-id})]

    (t/testing "a file the caller cannot read is not exported"
      (t/is (not (th/success? out)))
      (t/is (= :not-found (th/ex-type (:error out)))))

    (t/testing "and no job was created for it"
      (t/is (zero? (count-jobs))))))

(t/deftest create-export-binfile-job-enforces-the-quote
  (with-mocks [mock {:target 'app.config/get
                     :return (th/config-get-mock
                              {:quotes-export-jobs-per-profile 1})}]

    (let [profile (th/create-profile* 1)
          file-id (first (:file-ids (import-fixture! profile)))]

      (t/testing "the first job fits in the quote"
        (t/is (th/success? (create-export-binfile-job (:id profile) #{file-id})))
        (t/is (= 1 (count-jobs))))

      (t/testing "the one that would go over it is refused"
        (let [out (create-export-binfile-job (:id profile) #{file-id})]
          (t/is (not (th/success? out)))
          (t/is (= :restriction (th/ex-type (:error out))))
          (t/is (= :max-quote-reached (th/ex-code (:error out))))
          (t/is (= "export-jobs-per-profile" (:target (ex-data (:error out)))))))

      (t/testing "so the quote is what stopped the second job"
        (t/is (= 1 (count-jobs)))))))

(t/deftest create-export-binfile-job-adds-the-job-id-to-the-audit-props
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        out     (create-export-binfile-job (:id profile) #{file-id})
        props   (::audit/props (meta (:result out)))]

    (t/testing "the audit of the call points at the job and its team"
      (t/is (= (:id (:result out)) (:job-id props)))
      (t/is (= 1 (:files props)))
      (t/is (= "detach-libraries" (:export-type props)))
      (t/is (= (:default-team-id profile) (:team-id props)))
      (t/is (= #{:job-id :files :export-type :team-id} (set (keys props))))
      (t/is (not (contains? (:result out) :team-id))))))

(t/deftest create-export-binfile-job-records-the-team-when-files-share-one
  (let [profile (th/create-profile* 1)
        file-a  (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        file-b  (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        out     (create-export-binfile-job (:id profile)
                                           #{(:id file-a) (:id file-b)})
        props   (::audit/props (meta (:result out)))]
    (t/is (th/success? out))
    (t/is (= (:default-team-id profile) (:team-id props)))
    (t/is (= 2 (:files props)))
    (t/is (not (contains? (:result out) :team-id)))))

(t/deftest create-export-binfile-job-omits-the-team-when-files-span-teams
  (let [profile (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id profile)})
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:id team)})
        file-a  (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        file-b  (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:id project)})
        out     (create-export-binfile-job (:id profile)
                                           #{(:id file-a) (:id file-b)})
        props   (::audit/props (meta (:result out)))]
    (t/is (th/success? out))
    (t/is (nil? (:team-id props)))
    (t/is (= #{:job-id :files :export-type} (set (keys props))))
    (t/is (not (contains? (:result out) :team-id)))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; ASSETS EXPORT
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- export-item
  [file-id & {:keys [page-id object-id type name scale suffix share-id]}]
  (let [file    (when (th/db-get :file {:id file-id})
                  (bfc/get-file th/*system* file-id :read-only? true))
        page-id (or page-id (first (get-in file [:data :pages])) (uuid/next))
        page    (fdata/with-pointers th/*system*
                  (let [page (get-in file [:data :pages-index page-id])]
                    (if (pmap/pointer-map? page) @page page)))]
    (cond-> {:file-id   file-id
             :page-id   page-id
             :object-id (or object-id (first (keys (:objects page))) (uuid/next))
             :type      (or type :png)
             :name      (or name "shape")
             :suffix    (or suffix "")
             :scale     (or scale 1)}
      share-id (assoc :share-id share-id))))

(defn- create-export-assets-job
  [profile-id exports & {:as extra}]
  (th/command! (merge {::th/type       :create-export-assets-job
                       ::rpc/profile-id profile-id
                       :params         {:exports exports}}
                      extra)))

(defn- with-active-export-sso
  [f]
  (let [org-id  (uuid/next)
        request (assoc (th/make-dummy-request)
                       :app.http.session/session
                       {:props {:sso {org-id (ct/plus (ct/now) (ct/duration {:hours 1}))}}})]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/call (fn [_ method _]
                                   (when (= method :get-export-sso-by-team)
                                     {:status 200
                                      :sso {:active true :issuer "https://idp.example.com"
                                            :organization-id org-id}}))]
        (f (fn [profile-id exports]
             (th/command! (with-meta {::th/type :create-export-assets-job
                                      ::rpc/profile-id profile-id
                                      :params {:exports exports}}
                            {:app.http/request request}))))))))

(defn- get-export-assets-params
  [out]
  (let [job-def (jobs/get-job-def (::jobs/defs th/*system*) :export-assets)
        job     (jobs/get-job th/*system* (get-in out [:result :id]))]
    (jobs/decode-params job-def (:params job))))

(defn- export-assets-http-request
  [token params origin]
  (let [handler (#'http/router-handler (::http/router th/*system*))]
    (handler
     (th/make-dummy-request
      {:path "/api/main/methods/create-export-assets-job"
       :method :post
       :headers (cond-> {"content-type" "application/transit+json"
                         "accept" "application/transit+json"
                         "x-client" "penpot"}
                  origin (assoc "x-penpot-origin" origin))
       :cookies {(cf/get :auth-token-cookie-name) token}
       :body-bytes (transit/encode-str params)
       :query ""}))))

(defn- get-http-response-body
  [response]
  (let [output (ByteArrayOutputStream.)]
    (yres/write-body-to-stream (::yres/body response) response output)
    (transit/decode-str (.toString output "UTF-8"))))

(defn- get-export-session-token
  [profile]
  (let [manager (::session/manager th/*system*)
        session (session/create-session manager {:profile-id (:id profile)})]
    (session/generate-token th/*system* session)))

(defn- get-http-export-params
  [response]
  (let [job-def (jobs/get-job-def (::jobs/defs th/*system*) :export-assets)
        job     (jobs/get-job th/*system* (:id (get-http-response-body response)))]
    (jobs/decode-params job-def (:params job))))

(t/deftest create-export-assets-http-captures-trusted-origin-with-subpath
  (let [profile (th/create-profile* 1 {:is-active true})
        file-id (first (:file-ids (import-fixture! profile)))
        token   (get-export-session-token profile)
        params  {:params {:exports [(export-item file-id)]}}]
    (binding [cf/config (assoc cf/config
                               :public-uri "https://canonical.example.com/penpot"
                               :trusted-origins #{"https://trusted.example.com"})]
      (let [response (export-assets-http-request token params "https://trusted.example.com")]
        (t/is (= 200 (::yres/status response)))
        (t/is (= "https://trusted.example.com/penpot"
                 (:public-uri (get-http-export-params response))))
        (t/is (= 1 (count-jobs)))))))

(t/deftest create-export-assets-http-uses-canonical-fallback-for-untrusted-origin
  (let [profile (th/create-profile* 1 {:is-active true})
        file-id (first (:file-ids (import-fixture! profile)))
        token   (get-export-session-token profile)
        params  {:params {:exports [(export-item file-id)]}}]
    (binding [cf/config (assoc cf/config
                               :public-uri "https://canonical.example.com/penpot"
                               :trusted-origins #{"https://trusted.example.com"})]
      (let [response (export-assets-http-request token params "https://attacker.example.com")]
        (t/is (= 200 (::yres/status response)))
        (t/is (not (contains? (get-http-export-params response) :public-uri)))
        (t/is (= 1 (count-jobs)))))))

(t/deftest create-export-assets-http-rejects-public-uri-injection
  (let [profile (th/create-profile* 1 {:is-active true})
        file-id (first (:file-ids (import-fixture! profile)))
        token   (get-export-session-token profile)
        params  {:params {:exports [(export-item file-id)]
                          :public-uri "https://attacker.example.com"}}]
    (binding [cf/config (assoc cf/config
                               :public-uri "https://canonical.example.com/penpot"
                               :trusted-origins #{"https://trusted.example.com"})]
      (let [response (export-assets-http-request token params "https://trusted.example.com")]
        (t/is (= 400 (::yres/status response)))
        (t/is (= :params-validation (:code (get-http-response-body response))))
        (t/is (zero? (count-jobs)))))))

(t/deftest create-export-assets-job-freezes-distinct-trusted-public-uris
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        item    (export-item file-id)
        data    {::th/type :create-export-assets-job
                 ::rpc/profile-id (:id profile)
                 :params {:exports [item]}}]
    (binding [cf/config (assoc cf/config
                               :public-uri "https://canonical.example.com/penpot"
                               :trusted-origins #{"https://one.example.com"
                                                  "https://two.example.com"})]
      (let [first-out  (th/command-through-middleware data {:headers {"x-penpot-origin" "https://one.example.com"}})
            second-out (th/command-through-middleware data {:headers {"x-penpot-origin" "https://two.example.com"}})]
        (t/is (th/success? first-out))
        (t/is (th/success? second-out))
        (t/is (not= (get-in first-out [:result :id]) (get-in second-out [:result :id])))
        (t/is (= "https://one.example.com/penpot" (:public-uri (get-export-assets-params first-out))))
        (t/is (= "https://two.example.com/penpot" (:public-uri (get-export-assets-params second-out))))
        (t/is (= 2 (count-jobs)))))))

(t/deftest create-export-assets-job-omits-public-uri-without-origin
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        data    {::th/type :create-export-assets-job
                 ::rpc/profile-id (:id profile)
                 :params {:exports [(export-item file-id)]}}]
    (binding [cf/config (assoc cf/config
                               :public-uri "https://canonical.example.com/penpot"
                               :trusted-origins #{"https://trusted.example.com"})]
      (let [out (th/command-through-middleware data)]
        (t/is (th/success? out))
        (t/is (not (contains? (get-export-assets-params out) :public-uri)))))))

(t/deftest create-export-assets-job-ignores-untrusted-origin
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        data    {::th/type :create-export-assets-job
                 ::rpc/profile-id (:id profile)
                 :params {:exports [(export-item file-id)]}}]
    (binding [cf/config (assoc cf/config
                               :public-uri "https://canonical.example.com/penpot"
                               :trusted-origins #{"https://trusted.example.com"})]
      (let [out (th/command-through-middleware data {:headers {"x-penpot-origin" "https://attacker.example.com"}})]
        (t/is (th/success? out))
        (t/is (not (contains? (get-export-assets-params out) :public-uri)))))))

(t/deftest create-export-assets-job-rejects-client-public-uri
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        item    (export-item file-id)
        out     (th/command-through-middleware
                 {::th/type :create-export-assets-job
                  ::rpc/profile-id (:id profile)
                  :params {:exports [item] :public-uri "https://attacker.example.com"}}
                 {:headers {"x-penpot-origin" "https://trusted.example.com"}})]
    (t/is (= :params-validation (th/ex-code (:error out))))
    (t/is (zero? (count-jobs)))))

(t/deftest create-export-assets-job-preserves-sso-with-trusted-origin
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        org-id  (uuid/next)
        data    {::th/type :create-export-assets-job
                 ::rpc/profile-id (:id profile)
                 :params {:exports [(export-item file-id)]}}
        call    (fn [expiry]
                  (th/command-through-middleware
                   data {:headers {"x-penpot-origin" "https://trusted.example.com"}
                         :request-attrs {:app.http.session/session {:props {:sso {org-id expiry}}}}}))]
    (binding [cf/flags (conj cf/flags :admin-console)
              cf/config (assoc cf/config
                               :public-uri "https://canonical.example.com/penpot"
                               :trusted-origins #{"https://trusted.example.com"})]
      (with-redefs [nitrate/call (fn [_ method _]
                                   (when (= method :get-export-sso-by-team)
                                     {:status 200
                                      :sso {:active true :issuer "https://idp.example.com"
                                            :organization-id org-id}}))]
        (let [denied (call (ct/minus (ct/now) (ct/duration {:hours 1})))]
          (t/is (= :nitrate-sso-required (th/ex-code (:error denied))))
          (t/is (zero? (count-jobs))))
        (let [allowed (call (ct/plus (ct/now) (ct/duration {:hours 1})))]
          (t/is (th/success? allowed))
          (t/is (= "https://trusted.example.com/penpot" (:public-uri (get-export-assets-params allowed))))
          (t/is (= 1 (count-jobs))))))))

(t/deftest create-export-assets-job-rejects-a-missing-page
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        out     (create-export-assets-job (:id profile) [(export-item file-id :page-id (uuid/next))])]
    (t/is (not (th/success? out)))
    (t/is (= :not-found (th/ex-type (:error out))))
    (t/is (zero? (count-jobs)))))

(t/deftest create-export-assets-job-rejects-any-missing-object
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        item    (export-item file-id)
        out     (create-export-assets-job (:id profile)
                                          [item (assoc item :object-id (uuid/next))])]
    (t/is (not (th/success? out)))
    (t/is (= :not-found (th/ex-type (:error out))))
    (t/is (zero? (count-jobs)))))

(t/deftest create-export-assets-job-freezes-every-valid-root
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        item    (export-item file-id)
        file    (bfc/get-file th/*system* file-id :read-only? true)
        ids     (fdata/with-pointers th/*system*
                  (let [page (get-in file [:data :pages-index (:page-id item)])
                        page (if (pmap/pointer-map? page) @page page)]
                    (vec (take 2 (keys (:objects page))))))
        items   (mapv #(assoc item :object-id %) ids)
        out     (create-export-assets-job (:id profile) items)
        job-def (jobs/get-job-def (::jobs/defs th/*system*) :export-assets)]
    (t/is (= 2 (count ids)))
    (t/is (th/success? out))
    (let [job (jobs/get-job th/*system* (get-in out [:result :id]))]
      (t/is (= ids (mapv :object-id (:exports (jobs/decode-params job-def (:params job))))))
      (t/is (not (contains? (:params job) :scope))))))

(t/deftest create-export-assets-job-rejects-injected-scope
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        out     (create-export-assets-job (:id profile) [(export-item file-id)]
                                          :params {:exports [(export-item file-id)]
                                                   :scope {:file-id file-id}})]
    (t/is (= :params-validation (th/ex-code (:error out))))
    (t/is (zero? (count-jobs)))))

(t/deftest create-export-assets-job-rejects-injected-service-identity
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        out     (create-export-assets-job (:id profile) [(export-item file-id)]
                                          :params {:exports [(export-item file-id)]
                                                   :service :exporter})]
    (t/is (= :params-validation (th/ex-code (:error out))))
    (t/is (zero? (count-jobs)))))

(t/deftest create-export-assets-job-share-page-and-membership-precedence
  (let [owner   (th/create-profile* 1)
        viewer  (th/create-profile* 2)
        file-id (first (:file-ids (import-fixture! owner)))
        item    (export-item file-id)
        share   (th/command! {::th/type :create-share-link
                              ::rpc/profile-id (:id owner)
                              :file-id file-id
                              :pages #{(uuid/next)}
                              :who-comment "team"
                              :who-inspect "all"})
        item    (assoc item :share-id (get-in share [:result :id]))
        denied  (create-export-assets-job (:id viewer) [item])
        allowed (create-export-assets-job (:id owner) [item])]
    (t/is (= :not-found (th/ex-type (:error denied))))
    (t/is (th/success? allowed))
    (t/is (= 1 (count-jobs)))))

(t/deftest create-export-assets-job-keeps-params-after-share-revocation
  (let [owner   (th/create-profile* 1)
        viewer  (th/create-profile* 2)
        file-id (first (:file-ids (import-fixture! owner)))
        item    (export-item file-id)
        share   (th/command! {::th/type :create-share-link
                              ::rpc/profile-id (:id owner)
                              :file-id file-id
                              :pages #{(:page-id item)}
                              :who-comment "team"
                              :who-inspect "all"})
        share-id (get-in share [:result :id])
        out      (create-export-assets-job (:id viewer) [(assoc item :share-id share-id)])
        job-id   (get-in out [:result :id])
        job-def  (jobs/get-job-def (::jobs/defs th/*system*) :export-assets)]
    (t/is (th/success? out))
    (th/db-delete! :share-link {:id share-id})
    (let [params (jobs/decode-params job-def (:params (jobs/get-job th/*system* job-id)))]
      (t/is (= [(assoc item :share-id share-id)] (:exports params)))
      (t/is (not (contains? (:params (jobs/get-job th/*system* job-id)) :scope))))))

(t/deftest create-export-assets-job-checks-original-session-without-cache
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        item    (export-item file-id)
        org-id  (uuid/next)
        call    (fn [expiry]
                  (th/command!
                   (with-meta {::th/type :create-export-assets-job
                               ::rpc/profile-id (:id profile)
                               :params {:exports [item]}}
                     {:app.http/request
                      (assoc (th/make-dummy-request)
                             :app.http.session/session
                             {:props {:sso {org-id expiry}}})})))]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/call (fn [_ method _]
                                   (when (= method :get-export-sso-by-team)
                                     {:status 200
                                      :sso {:active true :issuer "https://idp.example.com"
                                            :organization-id org-id}}))]
        (let [out     (call (ct/plus (ct/now) (ct/duration {:hours 1})))
              job     (jobs/get-job th/*system* (get-in out [:result :id]))
              job-def (jobs/get-job-def (::jobs/defs th/*system*) :export-assets)
              params  (jobs/decode-params job-def (:params job))]
          (t/is (th/success? out))
          (t/is (= #{:exports} (set (keys params))))
          (t/is (= :nitrate-sso-required (th/ex-code (:error (call nil)))))
          (t/is (= :nitrate-sso-required
                   (th/ex-code (:error (call (ct/minus (ct/now) (ct/duration {:hours 1})))))))
          (t/is (= 1 (count-jobs))))))))

(t/deftest create-export-assets-job-rejects-invalid-nitrate-response
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        item    (export-item file-id)]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/call (fn [_ method _]
                                   (when (= method :get-export-sso-by-team)
                                     nil))]
        (let [out (create-export-assets-job (:id profile) [item])]
          (t/is (= :nitrate-unavailable (th/ex-type (:error out))))
          (t/is (not= :nitrate-sso-required (th/ex-code (:error out))))
          (t/is (zero? (count-jobs))))))))

(t/deftest create-export-assets-job-checks-page-and-object-after-valid-sso
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        item    (export-item file-id)
        org-id  (uuid/next)
        request (assoc (th/make-dummy-request)
                       :app.http.session/session
                       {:props {:sso {org-id (ct/plus (ct/now) (ct/duration {:hours 1}))}}})
        create  (fn [item]
                  (th/command! (with-meta {::th/type :create-export-assets-job
                                           ::rpc/profile-id (:id profile)
                                           :params {:exports [item]}}
                                 {:app.http/request request})))]
    (binding [cf/flags (conj cf/flags :admin-console)]
      (with-redefs [nitrate/call (fn [_ method _]
                                   (when (= method :get-export-sso-by-team)
                                     {:status 200
                                      :sso {:active true :issuer "https://idp.example.com"
                                            :organization-id org-id}}))]
        (t/is (= :not-found (th/ex-type (:error (create (assoc item :page-id (uuid/next)))))))
        (t/is (= :not-found (th/ex-type (:error (create (assoc item :object-id (uuid/next)))))))
        (t/is (zero? (count-jobs)))))))

(t/deftest create-export-assets-job-denies-inaccessible-file-with-active-sso
  (let [owner   (th/create-profile* 1)
        other   (th/create-profile* 2)
        file-id (first (:file-ids (import-fixture! owner)))
        item    (export-item file-id)]
    (with-active-export-sso
      (fn [create]
        (let [out (create (:id other) [item])]
          (t/is (= :not-found (th/ex-type (:error out))))
          (t/is (zero? (count-jobs))))))))

(t/deftest create-export-assets-job-denies-excluded-share-page-with-active-sso
  (let [owner    (th/create-profile* 1)
        viewer   (th/create-profile* 2)
        file-id  (first (:file-ids (import-fixture! owner)))
        item     (export-item file-id)
        share    (th/command! {::th/type :create-share-link
                               ::rpc/profile-id (:id owner)
                               :file-id file-id
                               :pages #{(uuid/next)}
                               :who-comment "team"
                               :who-inspect "all"})
        share-id (get-in share [:result :id])]
    (t/is (some? share-id))
    (with-active-export-sso
      (fn [create]
        (let [out (create (:id viewer) [(assoc item :share-id share-id)])]
          (t/is (= :not-found (th/ex-type (:error out))))
          (t/is (zero? (count-jobs))))))))

(t/deftest create-export-assets-job-membership-precedes-share-with-active-sso
  (let [owner    (th/create-profile* 1)
        file-id  (first (:file-ids (import-fixture! owner)))
        item     (export-item file-id)
        share    (th/command! {::th/type :create-share-link
                               ::rpc/profile-id (:id owner)
                               :file-id file-id
                               :pages #{(uuid/next)}
                               :who-comment "team"
                               :who-inspect "all"})
        share-id (get-in share [:result :id])]
    (t/is (some? share-id))
    (with-active-export-sso
      (fn [create]
        (t/is (th/success? (create (:id owner) [(assoc item :share-id share-id)])))
        (t/is (= 1 (count-jobs)))))))

(t/deftest create-export-assets-job-allows-included-share-page-with-active-sso
  (let [owner    (th/create-profile* 1)
        viewer   (th/create-profile* 2)
        file-id  (first (:file-ids (import-fixture! owner)))
        item     (export-item file-id)
        share    (th/command! {::th/type :create-share-link
                               ::rpc/profile-id (:id owner)
                               :file-id file-id
                               :pages #{(:page-id item)}
                               :who-comment "team"
                               :who-inspect "all"})
        share-id (get-in share [:result :id])]
    (t/is (some? share-id))
    (with-active-export-sso
      (fn [create]
        (t/is (th/success? (create (:id viewer) [(assoc item :share-id share-id)])))
        (t/is (= 1 (count-jobs)))))))

(defn- assert-mixed-export-scope-denied
  [change-item]
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        item    (export-item file-id)]
    (with-active-export-sso
      (fn [create]
        (let [out (create (:id profile) [item (change-item item)])]
          (t/is (= :mixed-export-scope (th/ex-code (:error out))))
          (t/is (zero? (count-jobs))))))))

(t/deftest create-export-assets-job-rejects-mixed-files-with-active-sso
  (assert-mixed-export-scope-denied #(assoc % :file-id (uuid/next))))

(t/deftest create-export-assets-job-rejects-mixed-pages-with-active-sso
  (assert-mixed-export-scope-denied #(assoc % :page-id (uuid/next))))

(t/deftest create-export-assets-job-rejects-mixed-shares-with-active-sso
  (assert-mixed-export-scope-denied #(assoc % :share-id (uuid/next))))

(t/deftest create-export-assets-job-answers-with-a-pending-job
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        item    (export-item file-id)
        before  (count-storage-objects)
        out     (create-export-assets-job (:id profile) [item])]

    (t/is (th/success? out))

    (let [result (:result out)
          job    (jobs/get-job th/*system* (:id result))]

      (t/testing "the answer is enough to follow the job"
        (t/is (uuid? (:id result)))
        (t/is (= "pending" (:status result)))
        (t/is (= "export-assets" (:name result)))
        (t/is (ct/inst? (:created-at result))))

      (t/testing "and the row routes to the external worker queue"
        (let [job-def (jobs/get-job-def (::jobs/defs th/*system*) :export-assets)
              params  (jobs/decode-params job-def (:params job))]
          (t/is (= "exporter" (:queue job)))
          (t/is (= 0 (:max-retries job)))
          (t/is (= (:id profile) (:profile-id job)))
          (t/is (= 1 (count (:exports params))))
          (t/is (= :png (:type (first (:exports params)))))
          (t/is (= #{:exports} (set (keys params))))
          (t/is (not (contains? (:params job) :scope)))))

      (t/testing "creating the job stores no artifact"
        (t/is (= before (count-storage-objects)))))))

(t/deftest create-export-assets-job-checks-the-read-permission
  (let [owner   (th/create-profile* 1)
        other   (th/create-profile* 2)
        file-id (first (:file-ids (import-fixture! owner)))
        out     (create-export-assets-job (:id other) [(export-item file-id)])]

    (t/testing "a file the caller cannot read is not exported"
      (t/is (not (th/success? out)))
      (t/is (= :not-found (th/ex-type (:error out)))))

    (t/testing "and no job was created for it"
      (t/is (zero? (count-jobs))))))

(t/deftest create-export-assets-job-rejects-an-unknown-type
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        out     (create-export-assets-job (:id profile)
                                          [(export-item file-id :type :psd)])]

    (t/is (not (th/success? out)))
    ;; refused by the RPC wrapper before the command runs (the same
    ;; `:params-validation` a real caller sees over HTTP)
    (t/is (= :params-validation (th/ex-code (:error out))))
    (t/testing "and nothing was created"
      (t/is (zero? (count-jobs))))))

(t/deftest create-export-assets-job-transient-expires-in-minutes
  ;; A single-use export (clipboard image, plugin shape export) is
  ;; consumed in the same flow: minutes, not the user ledger's days.
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        item    (export-item file-id)
        life    (fn [out]
                  (let [row (th/db-get :job {:id (:id (:result out))}
                                       :expires-at :created-at)]
                    (- (inst-ms (:expires-at row))
                       (inst-ms (:created-at row)))))
        plain   (create-export-assets-job (:id profile) [item])
        quick   (create-export-assets-job (:id profile) [item] :transient true)]
    (t/is (th/success? plain))
    (t/is (th/success? quick))
    (t/testing "a plain export keeps the user ledger"
      ;; the expiry is computed before the row is written, so the life is
      ;; at most the ttl and at least it minus the insert
      (t/is (<= (- (inst-ms (cf/get-jobs-user-ttl)) 1000)
                (life plain)
                (inst-ms (cf/get-jobs-user-ttl)))))
    (t/testing "a transient export lives minutes"
      (t/is (<= (- (inst-ms (ct/duration {:minutes 10})) 1000)
                (life quick)
                (inst-ms (ct/duration {:minutes 10})))))))

(t/deftest create-export-assets-job-rejects-a-mixed-scope
  ;; One job renders one batch: the worker groups by scale and type and
  ;; renders each group against the page of its first item, so items
  ;; from two files, pages or shares would render against the wrong
  ;; page. Refused here, synchronously, before any permission check.
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        page-id (uuid/next)
        one     (export-item file-id :page-id page-id)
        other   (export-item (uuid/next) :page-id page-id)]
    (t/testing "items from two files are refused"
      (let [out (create-export-assets-job (:id profile) [one other])]
        (t/is (not (th/success? out)))
        (t/is (= :mixed-export-scope (th/ex-code (:error out))))))
    (t/testing "items from two pages are refused"
      (let [out (create-export-assets-job (:id profile) [one (export-item file-id :page-id (uuid/next))])]
        (t/is (not (th/success? out)))
        (t/is (= :mixed-export-scope (th/ex-code (:error out))))))
    (t/testing "and nothing was created"
      (t/is (zero? (count-jobs))))))

(t/deftest create-export-assets-job-accepts-an-empty-suffix
  ;; the export form sends `""` when the user types no suffix (it is the
  ;; normal case, not an edge): the legacy `/api/export` surface took a
  ;; plain string, so the job must take it too
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        item    (assoc (export-item file-id) :suffix "")
        out     (create-export-assets-job (:id profile) [item])]

    (t/is (th/success? out))

    (t/testing "and the empty suffix is frozen as-is for the worker"
      (let [job     (jobs/get-job th/*system* (:id (:result out)))
            job-def (jobs/get-job-def (::jobs/defs th/*system*) :export-assets)
            params  (jobs/decode-params job-def (:params job))]
        (t/is (= "" (:suffix (first (:exports params)))))))))

(t/deftest create-export-assets-job-accepts-a-frames-kind
  ;; the frames dialog freezes fully typed pages plus an explicit kind,
  ;; so the worker joins them into one pdf instead of inferring it
  ;; from missing keys
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        item    (assoc (export-item file-id) :type :pdf :scale 1 :suffix "")
        out     (th/command! {::th/type       :create-export-assets-job
                              ::rpc/profile-id (:id profile)
                              :params         {:exports [item]
                                               :kind    :frames}})]

    (t/is (th/success? out))

    (t/testing "and the kind is frozen as-is for the worker"
      (let [job     (jobs/get-job th/*system* (:id (:result out)))
            job-def (jobs/get-job-def (::jobs/defs th/*system*) :export-assets)
            params  (jobs/decode-params job-def (:params job))]
        (t/is (= :frames (:kind params)))))))

(t/deftest create-export-assets-job-accepts-a-file-nameable-through-a-share
  ;; the viewer that renders a file through a public share exports the
  ;; same way every share fetch goes: the share id names the file, the
  ;; share-link permissions answer (a logged viewer is enough), and the
  ;; workspace membership is never touched
  (let [owner     (th/create-profile* 1 {:is-active true})
        viewer    (th/create-profile* 2 {:is-active true})
        file-id   (first (:file-ids (import-fixture! owner)))
        item      (export-item file-id)
        share     (th/command! {::th/type       :create-share-link
                                ::rpc/profile-id (:id owner)
                                :file-id         file-id
                                :pages           #{(:page-id item)}
                                :who-comment     "team"
                                :who-inspect     "all"})
        share-id  (:id (:result share))

        out       (create-export-assets-job (:id viewer)
                                            [(assoc item :share-id share-id)])]

    (t/testing "a logged viewer of the share can have the job"
      (t/is (th/success? out))
      (t/is (= 1 (count-jobs)))))

  (t/testing "a share id that names another file is not a pass"
    (let [owner    (th/create-profile* 3 {:is-active true})
          viewer   (th/create-profile* 4 {:is-active true})
          file-a   (first (:file-ids (import-fixture! owner)))
          file-b   (first (:file-ids (import-fixture! viewer)))
          share    (th/command! {::th/type       :create-share-link
                                 ::rpc/profile-id (:id viewer)
                                 :file-id         file-b
                                 :pages           #{(uuid/next)}
                                 :who-comment     "team"
                                 :who-inspect     "all"})
          share-id (:id (:result share))
          out      (create-export-assets-job (:id viewer)
                                             [(export-item file-a
                                                           :share-id share-id)])]
      (t/is (not (th/success? out)))
      (t/is (= :not-found (th/ex-type (:error out))))
      (t/testing "and nothing was created for it"
        ;; only the accepted share job of the first case exists
        (t/is (= 1 (count-jobs)))))))

(t/deftest create-export-assets-job-adds-the-job-id-to-the-audit-props
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        given   {:exports [(export-item file-id :share-id (uuid/next))]}
        out     (create-export-assets-job (:id profile) (:exports given))
        props   (::audit/replace-props (meta (:result out)))
        [mdata _] (get (::rpc/methods th/*system*) :create-export-assets-job)
        params  (with-meta {::rpc/profile-id (:id profile)
                            ::rpc/request-id (uuid/next)
                            ::rpc/request-at (ct/now)
                            :params given}
                  {:app.http/request (th/make-dummy-request)})
        event   (audit/prepare-rpc-event (assoc th/*system* ::rpc/module "main"
                                                ::rpc/type "command")
                                         mdata params (:result out))]
    (t/is (th/success? out))
    (t/testing "the audit of the call points at the job and its items"
      (t/is (= (:id (:result out)) (:job-id props)))
      (t/is (= 1 (:files props)))
      (t/is (= #{:job-id :files} (set (keys props))))
      (t/is (= props (:props event)))
      (t/is (= (:id profile) (:profile-id event)))
      (t/is (= "create-export-assets-job" (:name event))))))

(t/deftest create-export-assets-job-counts-in-the-export-quote
  ;; the quote of the family counts every job of it, so a mixed backlog
  ;; of binfile and assets jobs fills the same quote
  (with-mocks [mock {:target 'app.config/get
                     :return (th/config-get-mock
                              {:quotes-export-jobs-per-profile 1})}]
    (let [profile (th/create-profile* 1)
          file-id (first (:file-ids (import-fixture! profile)))]

      (t/is (th/success? (create-export-assets-job (:id profile)
                                                   [(export-item file-id)])))

      (t/testing "the next export job of the family is refused, whatever its type"
        (let [out (create-export-binfile-job (:id profile) #{file-id})]
          (t/is (not (th/success? out)))
          (t/is (= :max-quote-reached (th/ex-code (:error out))))))

      (t/is (= 1 (count-jobs))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; IMPORT
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- tempfile-with
  "A temporary file holding `content`, as the http layer would leave one
  for a plain upload."
  [content]
  (let [path (fs/create-tempfile :dir tmp/default-tmp-dir
                                 :prefix "test-upload-")]
    (with-open [out (io/output-stream path)]
      (io/write* out (.getBytes ^String content "UTF-8")))
    path))

(defn- upload-chunk
  "One chunk of the fixture, as the upload command takes it. `content`
  replaces the fixture with something that is no package at all."
  [& {:keys [content]}]
  (if (some? content)
    {:filename "package.penpot"
     :path     (tempfile-with content)
     :mtype    "application/zip"
     :size     (count content)}
    (let [source (-> fixture io/resource jio/file)]
      {:filename "package.penpot"
       :path     (th/tempfile fixture)
       :mtype    "application/zip"
       :size     (.length source)})))
(defn- upload-chunked!
  "Upload one chunk and return the session id. By default the chunk is the
  fixture; `:path` uploads another file and `:content` uploads a string
  that is no package at all."
  [profile & {:keys [content path]}]
  (let [session-id (-> (th/command! {::th/type       :create-upload-session
                                     ::rpc/profile-id (:id profile)
                                     :total-chunks  1})
                       :result :session-id)
        out        (th/multipart-command! {::th/type        :upload-chunk
                                           ::rpc/profile-id (:id profile)
                                           :session-id    session-id
                                           :index         0
                                           :content       (if (some? path)
                                                            (let [size (.length (jio/file path))]
                                                              {:filename "package.penpot"
                                                               :path     path
                                                               :mtype    "application/zip"
                                                               :size     size})
                                                            (upload-chunk :content content))})]
    (t/is (nil? (:error out)))
    session-id))

(defn- create-import-binfile-job
  [profile-id project-id & {:keys [upload-id] :as extra}]
  (th/command! (merge {::th/type       :create-import-binfile-job
                       ::rpc/profile-id profile-id
                       :params         {:project-id project-id
                                        :name       "imported"}
                       :upload-id      upload-id}
                      extra)))

(defn- session-row
  [session-id]
  (th/db-get :upload-session {:id session-id} {::db/remove-deleted false}))

(defn- package-with-refer
  "The fixture with the key of its manifest renamed to the old spelling,
  `refer`, and keeping the value it already had."
  []
  (let [source (-> fixture io/resource jio/file)
        target (fs/create-tempfile :dir tmp/default-tmp-dir
                                   :prefix "test-refer-")]
    (with-open [zip (ZipFile. source)
                out (ZipOutputStream. (io/output-stream target))]
      (doseq [entry (enumeration-seq (.entries zip))]
        (.putNextEntry out (ZipEntry. (.getName entry)))
        (when-not (.isDirectory entry)
          (let [content (slurp (.getInputStream zip entry))
                content (if (= "manifest.json" (.getName entry))
                          (str/replace content #"\"referer\"(?=\s*:)" "\"refer\"")
                          content)]
            (.write out (.getBytes content "UTF-8"))))
        (.closeEntry out)))
    target))

(defn- manifest-of
  "The manifest of a package, as the reader of the import sees it."
  [path]
  (v3/get-manifest th/*system* path))

(defn- live-storage-objects
  []
  (count (th/db-exec! ["SELECT id FROM storage_object WHERE deleted_at IS NULL"])))

(defn- session-row
  [session-id]
  (th/db-get :upload-session {:id session-id} {::db/remove-deleted false}))

(defn- package-with-refer
  "The fixture with the key of its manifest renamed to the old spelling,
  `refer`, and keeping the value it already had."
  []
  (let [source (-> fixture io/resource jio/file)
        target (fs/create-tempfile :dir tmp/default-tmp-dir
                                   :prefix "test-refer-")]
    (with-open [zip (ZipFile. source)
                out (ZipOutputStream. (io/output-stream target))]
      (doseq [entry (enumeration-seq (.entries zip))]
        (.putNextEntry out (ZipEntry. (.getName entry)))
        (when-not (.isDirectory entry)
          (let [content (slurp (.getInputStream zip entry))
                content (if (= "manifest.json" (.getName entry))
                          (str/replace content #"\"referer\"(?=\s*:)" "\"refer\"")
                          content)]
            (.write out (.getBytes content "UTF-8"))))
        (.closeEntry out)))
    target))

(defn- manifest-of
  "The manifest of a package, as the reader of the import sees it."
  [path]
  (v3/get-manifest th/*system* path))

(defn- assembled-tempfiles
  "The temporary files the chunk assembly leaves behind. The copies this
  test uploads are its own business."
  []
  (->> (.list (jio/file tmp/default-tmp-dir))
       (filter #(str/starts-with? % "penpot.chunked-upload."))
       (seq)))

(t/deftest create-import-binfile-job-audits-the-old-spelling-of-the-manifest-tool
  (let [profile    (th/create-profile* 1)
        package    (package-with-refer)
        expected   (:referer (manifest-of (-> fixture io/resource jio/file)))
        session-id (upload-chunked! profile :path package)
        out        (create-import-binfile-job (:id profile) (:default-project-id profile)
                                              :upload-id session-id)
        props      (::audit/props (meta (:result out)))]

    (t/testing "the package names its tool with the old spelling only"
      (t/is (some? expected))
      (t/is (nil? (:referer (manifest-of package))))
      (t/is (= expected (:refer (manifest-of package)))))

    (t/testing "and the audit carries that value anyway"
      (t/is (th/success? out))
      (t/is (= expected (:referer props))))))

(t/deftest create-import-binfile-job-limits-its-own-concurrency
  ;; the command assembles and stores the package inside the request, so
  ;; it declares the same kind of limit the legacy import command has
  (let [[mdata _] (get (::rpc/methods th/*system*) :create-import-binfile-job)]
    (t/is (= [[:create-import-binfile-job/by-profile ::rpc/profile-id]
              [:create-import-binfile-job/global]]
             (::climit/id mdata)))))

(t/deftest create-export-binfile-job-accepts-the-params-of-a-json-client
  ;; a JSON body carries text and lists, not uuids or sets: the command
  ;; has to read them with the decoder of the job-def, like the runner
  ;; does when it reads a job from its row
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        out     (th/command! {::th/type       :create-export-binfile-job
                              ::rpc/profile-id (:id profile)
                              :params         {:file-ids    [(str file-id)]
                                               :export-type "detach-libraries"}})]

    (t/is (th/success? out))

    (let [job-def (jobs/get-job-def (::jobs/defs th/*system*) :export-binfile)
          params  (jobs/decode-params job-def
                                      (:params (jobs/get-job th/*system*
                                                             (:id (:result out)))))]
      (t/is (= #{file-id} (:file-ids params)))
      (t/is (= :detach-libraries (:export-type params))))))

(t/deftest create-import-binfile-job-accepts-the-params-of-a-json-client
  (let [profile    (th/create-profile* 1)
        session-id (upload-chunked! profile)
        out        (th/command! {::th/type       :create-import-binfile-job
                                 ::rpc/profile-id (:id profile)
                                 :params         {:project-id (str (:default-project-id profile))
                                                  :name       "imported"}
                                 :upload-id      session-id})]

    (t/is (th/success? out))))

(t/deftest create-import-binfile-job-never-takes-a-path-from-the-caller
  (let [profile (th/create-profile* 1)
        out     (create-import-binfile-job (:id profile) (:default-project-id profile)
                                           :file {:filename "package.penpot"
                                                  :path     (jio/file "/etc/passwd")
                                                  :mtype    "application/zip"
                                                  :size     0})]

    (t/testing "a plain upload is not a way to name a package"
      (t/is (not (th/success? out)))
      (t/is (= :params-validation (th/ex-code (:error out)))))

    (t/testing "and no job is created"
      (t/is (zero? (count-jobs))))))

(t/deftest create-import-binfile-job-answers-with-a-pending-job
  (let [profile (th/create-profile* 1)
        out     (create-import-binfile-job (:id profile) (:default-project-id profile)
                                           :upload-id (upload-chunked! profile))]

    (t/is (th/success? out))

    (let [result (:result out)
          job    (jobs/get-job th/*system* (:id result))
          staged (sto/get-object (:app.storage/storage th/*system*) (:resource-id job))]

      (t/testing "the answer is enough to follow the job"
        (t/is (uuid? (:id result)))
        (t/is (= "pending" (:status result)))
        (t/is (= "import-binfile" (:name result))))

      (t/testing "the row points at the package the job will consume"
        (t/is (some? (:resource-id job)))
        (t/is (= "binfile" (:queue job)))
        (t/is (= sto/job-resource-bucket (:bucket (meta staged))))
        (t/is (= (:id profile) (:profile-id (meta staged)))))

      (t/testing "and freezes the destination and the manifest metadata"
        (let [job-def (jobs/get-job-def (::jobs/defs th/*system*) :import-binfile)
              params  (jobs/decode-params job-def (:params job))]
          (t/is (= (:default-project-id profile) (:project-id params)))
          (t/is (= (:default-team-id profile) (:team-id params)))
          (t/is (= "imported" (:name params)))
          (t/is (= 3 (:version params)))
          (t/is (string? (:generated-by params)))))

      (t/testing "the audit points at the job and the manifest, not the package"
        (let [props (::audit/props (meta (:result out)))]
          (t/is (= (:id result) (:job-id props)))
          (t/is (= (:default-team-id profile) (:team-id props)))
          (t/is (= #{:job-id :team-id :generated-by :referer} (set (keys props))))
          (t/is (not (contains? result :team-id))))))))

(t/deftest create-import-binfile-job-rejects-a-client-supplied-team
  (let [profile    (th/create-profile* 1)
        session-id (upload-chunked! profile)
        before     (live-storage-objects)
        out        (create-import-binfile-job
                    (:id profile) (:default-project-id profile)
                    :upload-id session-id
                    :params {:project-id (:default-project-id profile)
                             :name "imported"
                             :team-id (uuid/next)})]
    (t/is (not (th/success? out)))
    (t/is (= :params-validation (th/ex-code (:error out))))
    (t/is (zero? (count-jobs)))
    (t/is (= before (live-storage-objects)))
    (t/is (nil? (:deleted-at (session-row session-id))))))

(t/deftest create-import-binfile-job-routes-its-audit-to-the-frozen-team
  (with-redefs [audit/submit real-audit-submit
                cf/audit-persist? true
                cf/webhooks-enabled? true]
    (let [profile     (th/create-profile* 1)
          original-id (:default-team-id profile)
          destination (th/create-team* 1 {:profile-id (:id profile)})
          original    (th/create-webhook* {:team-id original-id})
          _           (th/create-webhook* {:team-id (:id destination)})
          upload-id   (upload-chunked! profile)
          names       {(uuid/next) "Renamed file"}
          given       {:project-id (:default-project-id profile) :name names}
          out         (create-import-binfile-job (:id profile) (:default-project-id profile)
                                                 :upload-id upload-id :params given)
          job-id      (:id (:result out))]
      (t/is (th/success? out))
      (th/db-update! :project {:team-id (:id destination)}
                     {:id (:default-project-id profile)})
      ;; The test system does not install the RPC audit wrapper. Prepare the
      ;; event after the move, as that wrapper does after the command returns.
      (let [[mdata _] (get (::rpc/methods th/*system*) :create-import-binfile-job)
            request   (reify
                        yetti.request/IRequest
                        (get-header [_ _] nil)
                        (remote-addr [_] "127.0.0.1"))
            params    (with-meta {::rpc/profile-id (:id profile)
                                  ::rpc/request-id (uuid/next)
                                  ::rpc/request-at (ct/now)
                                  :upload-id upload-id
                                  :params given}
                        {:app.http/request request})
            event     (audit/prepare-rpc-event (assoc th/*system* ::rpc/module "main"
                                                      ::rpc/type "command")
                                               mdata params (:result out))]
        (audit/submit th/*system* event))
      (let [rows  (th/db-exec! ["SELECT * FROM job WHERE name = 'process-webhook-event'"])
            blobs (map #(db/decode-json-pgobject (:params %)) rows)
            blob  (first (filter #(= "create-import-binfile-job"
                                     (:name (transit/decode-str (:event-blob %))))
                                 blobs))]
        (t/is (some? blob))
        (when blob
          (webhooks/process-event-impl th/*system* blob)
          (let [deliveries (th/db-exec! ["SELECT * FROM job WHERE name = 'run-webhook'"])
                params     (map #(db/decode-json-pgobject (:params %)) deliveries)
                delivery   (first params)
                payload    (some-> delivery :event transit/decode-str)
                props      (:props payload)]
            (t/is (= 1 (count deliveries)))
            (t/is (= (str (:id original)) (get-in delivery [:config :id])))
            (t/is (= original-id (:team-id props)))
            (t/is (= job-id (:job-id props)))
            (t/is (= (cond-> {:upload-id upload-id
                              :params given
                              :team-id original-id
                              :job-id job-id}
                       (some? (:generated-by (::audit/props (meta (:result out)))))
                       (assoc :generated-by (:generated-by (::audit/props (meta (:result out)))))
                       (some? (:referer (::audit/props (meta (:result out)))))
                       (assoc :referer (:referer (::audit/props (meta (:result out))))))
                     props))))))))

(defn- await-concurrent
  [p]
  (let [value (deref p 15000 ::timeout)]
    (when (= ::timeout value)
      (throw (ex-info "Timed out waiting for concurrent operation" {})))
    value))

(defn- await-db-blocked
  [pid]
  (let [deadline (+ (System/nanoTime) 10000000000)]
    (loop []
      (cond
        (:blocked (db/exec-one! th/*system*
                                ["SELECT cardinality(pg_blocking_pids(?)) > 0 AS blocked" pid]))
        true
        (< (System/nanoTime) deadline) (recur)
        :else (throw (ex-info "Database operation did not block" {:pid pid}))))))

(t/deftest create-import-after-move-rechecks-permission-and-releases-resource
  (let [owner       (th/create-profile* 1)
        actor       (th/create-profile* 2)
        project     (th/create-project* 1 {:profile-id (:id owner)
                                           :team-id (:default-team-id owner)})
        destination (th/create-team* 1 {:profile-id (:id owner)})
        _           (th/db-insert! :team-profile-rel {:team-id (:default-team-id owner)
                                                      :profile-id (:id actor)
                                                      :is-owner false
                                                      :is-admin false
                                                      :can-edit true})
        upload-id   (upload-chunked! actor)
        before      (live-storage-objects)
        staged      (promise)
        proceed     (promise)
        moved       (promise)
        release     (promise)
        create-pid  (promise)
        put         js/put-resource
        lock        projects/get-project-for-update]
    (with-redefs [js/put-resource (fn [& args]
                                    (let [resource (apply put args)]
                                      (deliver staged resource)
                                      (await-concurrent proceed)
                                      resource))
                  projects/get-project-for-update
                  (fn [cfg id]
                    (when (realized? moved)
                      (deliver create-pid (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"]))))
                    (lock cfg id))]
      (let [creating (future (create-import-binfile-job (:id actor) (:id project) :upload-id upload-id))]
        (try
          (await-concurrent staged)
          (let [moving (future
                         (db/tx-run! th/*system*
                                     (fn [cfg]
                                       (management/move-project cfg {:profile-id (:id owner)
                                                                     :project-id (:id project)
                                                                     :team-id (:id destination)})
                                       (deliver moved true)
                                       (await-concurrent release))))]
            (try
              (await-concurrent moved)
              (deliver proceed true)
              (t/is (true? (await-db-blocked (await-concurrent create-pid))))
              (deliver release true)
              (await-concurrent moving)
              (let [out (await-concurrent creating)]
                (t/is (not (th/success? out)))
                (t/is (= :not-found (th/ex-type (:error out))))
                (t/is (zero? (count-jobs)))
                (t/is (= before (live-storage-objects)))
                (t/is (some? (:deleted-at (session-row upload-id)))))
              (finally
                (deliver proceed true)
                (deliver release true)
                (await-concurrent moving))))
          (finally
            (deliver proceed true)
            (deliver release true)
            (await-concurrent creating)))))))

(t/deftest move-waits-for-import-job-submission
  (let [profile     (th/create-profile* 1)
        project     (th/create-project* 1 {:profile-id (:id profile)
                                           :team-id (:default-team-id profile)})
        destination (th/create-team* 1 {:profile-id (:id profile)})
        upload-id   (upload-chunked! profile)
        entered     (promise)
        release     (promise)
        move-pid    (promise)
        submit      jobs/submit]
    (with-redefs [jobs/submit (fn [cfg params]
                                (when (= :import-binfile (::jobs/name params))
                                  (deliver entered true)
                                  (await-concurrent release))
                                (submit cfg params))]
      (let [creating (future (create-import-binfile-job (:id profile) (:id project) :upload-id upload-id))]
        (try
          (await-concurrent entered)
          (let [moving (future
                         (db/tx-run! th/*system*
                                     (fn [cfg]
                                       (deliver move-pid (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"])))
                                       (management/move-project cfg {:profile-id (:id profile)
                                                                     :project-id (:id project)
                                                                     :team-id (:id destination)}))))]
            (try
              (t/is (true? (await-db-blocked (await-concurrent move-pid))))
              (deliver release true)
              (let [out     (await-concurrent creating)
                    job     (jobs/get-job th/*system* (:id (:result out)))
                    job-def (jobs/get-job-def (::jobs/defs th/*system*) :import-binfile)
                    params  (jobs/decode-params job-def (:params job))]
                (t/is (th/success? out))
                (t/is (= (:default-team-id profile) (:team-id params)))
                (t/is (= (:default-team-id profile)
                         (:team-id (::audit/props (meta (:result out))))))
                (t/is (some? (:resource-id job))))
              (await-concurrent moving)
              (t/is (= (:id destination) (:team-id (th/db-get :project {:id (:id project)}))))
              (finally
                (deliver release true)
                (await-concurrent moving))))
          (finally
            (deliver release true)
            (await-concurrent creating)))))))

(t/deftest create-import-binfile-job-assembles-the-chunks-of-its-upload
  (let [profile    (th/create-profile* 1)
        session-id (upload-chunked! profile)
        out        (create-import-binfile-job (:id profile) (:default-project-id profile)
                                              :upload-id session-id)]

    (t/is (th/success? out))

    (t/testing "the assembled package is the resource of the job"
      (let [job (jobs/get-job th/*system* (:id (:result out)))]
        (t/is (some? (:resource-id job)))))

    (t/testing "the upload session is consumed"
      (t/is (some? (:deleted-at (session-row session-id)))))

    (t/testing "and the temporary file of the assembly is gone"
      (t/is (empty? (assembled-tempfiles))))))

(t/deftest create-import-binfile-job-rejects-an-incomplete-upload
  (let [profile    (th/create-profile* 1)
        session-id (-> (th/command! {::th/type       :create-upload-session
                                     ::rpc/profile-id (:id profile)
                                     :total-chunks  2})
                       :result :session-id)
        out        (create-import-binfile-job (:id profile) (:default-project-id profile)
                                              :upload-id session-id)]

    (t/is (not (th/success? out)))
    (t/is (= :missing-chunks (th/ex-code (:error out))))
    (t/is (zero? (count-jobs)))))

(t/deftest create-import-binfile-job-refuses-an-upload-of-another-profile
  (let [owner      (th/create-profile* 1)
        other      (th/create-profile* 2)
        session-id (upload-chunked! owner)
        out        (create-import-binfile-job (:id other) (:default-project-id other)
                                              :upload-id session-id)]

    (t/testing "the upload belongs to the profile that made it"
      (t/is (not (th/success? out)))
      (t/is (= :not-found (th/ex-type (:error out)))))

    (t/testing "and it is not consumed by the attempt"
      (t/is (nil? (:deleted-at (session-row session-id)))))

    (t/testing "nor is any job created"
      (t/is (zero? (count-jobs))))))

(t/deftest create-import-binfile-job-checks-the-edition-permission
  (let [owner      (th/create-profile* 1)
        other      (th/create-profile* 2)
        session-id (upload-chunked! other)
        out        (create-import-binfile-job (:id other) (:default-project-id owner)
                                              :upload-id session-id)]

    (t/testing "a job that cannot edit the destination is refused"
      (t/is (not (th/success? out))))

    (t/testing "before the upload is assembled"
      (t/is (nil? (:deleted-at (session-row session-id)))))

    (t/testing "and no job is created"
      (t/is (zero? (count-jobs))))))

(t/deftest create-import-binfile-job-refuses-a-version-that-does-not-exist
  (let [profile    (th/create-profile* 1)
        session-id (upload-chunked! profile)
        ;; the chunks of the upload are alive: the GC reclaims them later
        before     (live-storage-objects)
        out        (create-import-binfile-job (:id profile) (:default-project-id profile)
                                              :params {:project-id (:default-project-id profile)
                                                       :name       "imported"
                                                       :version    2}
                                              :upload-id session-id)]

    (t/is (not (th/success? out)))
    (t/is (= :params-validation (th/ex-code (:error out))))
    (t/is (zero? (count-jobs)))

    (t/testing "no package was staged for it"
      (t/is (= before (live-storage-objects))))

    (t/testing "and the upload is not consumed by the rejection"
      (t/is (nil? (:deleted-at (session-row session-id)))))

    (t/testing "so nothing had to be assembled either"
      (t/is (empty? (assembled-tempfiles))))))

(t/deftest create-import-binfile-job-rejects-malformed-params-before-assembling
  ;; the shape of the caller params is checked before the chunks are
  ;; assembled: a name over the limit never copies the package to disk
  (let [profile    (th/create-profile* 1)
        session-id (upload-chunked! profile)
        before     (live-storage-objects)
        out        (with-redefs [cmd-jobs/assemble-upload
                                 (fn [& _]
                                   (throw (ex-info "assembled" {})))]
                     (create-import-binfile-job (:id profile) (:default-project-id profile)
                                                :params {:project-id (:default-project-id profile)
                                                         :name       (apply str (repeat 251 "x"))}
                                                :upload-id session-id))]

    (t/is (not (th/success? out)))
    (t/is (= :params-validation (th/ex-code (:error out))))
    (t/is (zero? (count-jobs)))

    (t/testing "no package was staged for it"
      (t/is (= before (live-storage-objects))))

    (t/testing "so nothing had to be assembled either"
      (t/is (empty? (assembled-tempfiles))))))

(t/deftest create-import-binfile-job-leaves-no-temporary-when-the-package-is-corrupt
  (let [profile    (th/create-profile* 1)
        ;; a header that says "version 3" (the zip magic) over bytes that
        ;; are not a zip at all: what fails is reading the manifest, once
        ;; the chunks have already been assembled
        session-id (upload-chunked! profile
                                    {:content (str "PK\u0003\u0004" "not a zip")})
        before     (live-storage-objects)
        out        (create-import-binfile-job (:id profile) (:default-project-id profile)
                                              :upload-id session-id)]

    (t/is (not (th/success? out)))
    (t/is (zero? (count-jobs)))

    (t/testing "no package was staged"
      (t/is (= before (live-storage-objects))))

    (t/testing "and the file assembled from the chunks is gone"
      (t/is (empty? (assembled-tempfiles))))))

(t/deftest create-import-binfile-job-releases-the-package-when-the-submit-fails
  (let [profile    (th/create-profile* 1)
        session-id (upload-chunked! profile)
        ;; the chunks of the upload are alive: the GC reclaims them later
        before     (live-storage-objects)
        out        (with-redefs [jobs/submit (fn [& _]
                                               (ex/raise :type :internal
                                                         :code :boom
                                                         :hint "cannot create the job"))]
                     (create-import-binfile-job (:id profile) (:default-project-id profile)
                                                :upload-id session-id))]

    (t/testing "the failure reaches the caller"
      (t/is (not (th/success? out))))

    (t/testing "the staged package does not stay alive"
      (t/is (= before (live-storage-objects))))

    (t/testing "and no job row was left behind"
      (t/is (zero? (count-jobs))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; READ
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- get-job!
  [profile-id job-id]
  (th/command! {::th/type       :get-job
                ::rpc/profile-id profile-id
                :id             job-id}))

(defn- claim-job!
  "Drive a pending job to `running`, as the dispatcher would: the terminal
  writers only accept a job that is being executed."
  [job-id]
  (jobs/claim th/*system* job-id
              (:scheduled-at (th/db-get :job {:id job-id} :id :scheduled-at))))

(t/deftest get-job-answers-with-the-state-of-the-job
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (:id (:result (create-export-binfile-job (:id profile) #{file-id})))
        out     (get-job! (:id profile) job-id)]

    (t/is (th/success? out))
    (let [result (:result out)]
      (t/is (= job-id (:id result)))
      (t/is (= "pending" (:status result)))
      (t/is (= "export-binfile" (:name result)))
      (t/is (ct/inst? (:created-at result)))
      (t/is (ct/inst? (:expires-at result)))

      (t/testing "a job that has not finished has nothing to report yet"
        (t/is (not (contains? result :result)))
        (t/is (not (contains? result :error)))))))

(t/deftest get-job-answers-with-the-result-of-a-finished-job
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (:id (:result (create-export-binfile-job (:id profile) #{file-id})))]

    (t/is (pos? (claim-job! job-id)))
    (t/is (pos? (jobs/complete th/*system* :job-id job-id
                               :result {:value 42 :file-ids [file-id]})))

    (let [result (:result (get-job! (:id profile) job-id))]
      (t/is (= "completed" (:status result)))
      (t/testing "the result comes back as the map the handler produced"
        ;; the row holds plain json, so a uuid comes back as the text it is
        (t/is (= {:value 42 :file-ids [(str file-id)]} (:result result))))
      (t/is (not (contains? result :error))))))

(t/deftest get-job-answers-with-the-error-of-a-failed-job
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (:id (:result (create-export-binfile-job (:id profile) #{file-id})))]

    (t/is (pos? (claim-job! job-id)))
    (t/is (pos? (jobs/fail th/*system* job-id {:type :internal
                                               :code :boom
                                               :hint "boom"})))

    (let [result (:result (get-job! (:id profile) job-id))]
      (t/is (= "failed" (:status result)))
      (t/testing "the error is the public summary, with its keywords back"
        (t/is (= {:type :internal :code :boom :hint "boom"} (:error result))))
      (t/testing "and it carries no result"
        (t/is (not (contains? result :result)))))))

(t/deftest get-job-hides-a-job-of-another-profile
  (let [owner   (th/create-profile* 1)
        other   (th/create-profile* 2)
        file-id (first (:file-ids (import-fixture! owner)))
        job-id  (:id (:result (create-export-binfile-job (:id owner) #{file-id})))]

    (t/testing "the owner reads it"
      (t/is (th/success? (get-job! (:id owner) job-id))))

    (t/testing "another profile gets the answer of a job that does not exist"
      (let [out (get-job! (:id other) job-id)]
        (t/is (not (th/success? out)))
        (t/is (= :not-found (th/ex-type (:error out))))))

    (t/testing "and so does an unknown id"
      (let [out (get-job! (:id owner) (uuid/next))]
        (t/is (not (th/success? out)))
        (t/is (= :not-found (th/ex-type (:error out))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; CANCEL
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- cancel-job
  [profile-id job-id]
  (th/command! {::th/type       :cancel-job
                ::rpc/profile-id profile-id
                :id             job-id}))

(t/deftest cancel-job-cancels-a-running-job
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (:id (:result (create-export-binfile-job (:id profile) #{file-id})))]

    (t/is (pos? (claim-job! job-id)))

    (let [out (cancel-job (:id profile) job-id)]
      (t/is (th/success? out))
      (t/testing "the answer names the cancelled job"
        (t/is (= job-id (:id (:result out))))
        (t/is (= "cancelled" (:status (:result out)))))
      (t/testing "and the row is cancelled"
        (t/is (= "cancelled" (:status (jobs/get-job th/*system* job-id))))))))

(t/deftest cancel-job-hides-a-job-of-another-profile
  (let [owner   (th/create-profile* 1)
        other   (th/create-profile* 2)
        file-id (first (:file-ids (import-fixture! owner)))
        job-id  (:id (:result (create-export-binfile-job (:id owner) #{file-id})))]

    (t/testing "another profile gets the answer of a job that does not exist"
      (let [out (cancel-job (:id other) job-id)]
        (t/is (not (th/success? out)))
        (t/is (= :not-found (th/ex-type (:error out))))))

    (t/testing "and the job keeps running untouched"
      (t/is (pos? (claim-job! job-id)))
      (t/is (= "running" (:status (jobs/get-job th/*system* job-id)))))))

(t/deftest cancel-job-answers-a-finished-job-without-error
  (let [profile (th/create-profile* 1)
        file-id (first (:file-ids (import-fixture! profile)))
        job-id  (:id (:result (create-export-binfile-job (:id profile) #{file-id})))]

    (t/is (pos? (claim-job! job-id)))
    (t/is (pos? (jobs/complete th/*system* :job-id job-id
                               :result {:value 42})))

    (t/testing "cancelling what is already over answers its state"
      (let [out (cancel-job (:id profile) job-id)]
        (t/is (th/success? out))
        (t/is (= "completed" (:status (:result out))))))))

(t/deftest cancel-job-rejects-a-malformed-id
  (let [profile (th/create-profile* 1)
        out     (cancel-job (:id profile) "nope")]
    (t/is (not (th/success? out)))
    (t/is (= :validation (th/ex-type (:error out))))))
