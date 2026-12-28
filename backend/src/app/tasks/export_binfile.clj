;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.tasks.export-binfile
  "The `:export-binfile` job: it produces the `.penpot` artifact of the
  set of files frozen in its params."
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.jobs :as bfj]
   [app.binfile.v3 :as bf.v3]
   [app.common.exceptions :as ex]
   [app.common.schema :as sm]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.jobs.storage :as js]
   [app.metrics :as mtx]
   [app.rpc.commands.files :as files]
   [app.storage :as sto]
   [app.storage.tmp :as tmp]
   [app.worker :as-alias wrk]
   [datoteka.fs :as fs]
   [integrant.core :as ig])
  (:import java.sql.SQLException))

(def schema:params
  "Business params of an export: the files to export, frozen when the job
  was created, how their libraries are handled, the base URI for the
  download link, and the layout of their pages."
  [:map {:title "export-binfile-params" :closed true}
   [:file-ids    [::sm/set ::sm/uuid]]
   [:export-type [::sm/one-of #{:include-libraries :merge-libraries
                                :detach-libraries :link-later}]]
   [:public-uri  {:optional true} ::sm/text]
   [:variant     {:optional true} bfc/schema:variant]])

(def schema:create-params
  "Business params an export caller may provide. The backend adds the base
  URI after validating the request origin."
  (sm/dissoc-key schema:params :public-uri))

(def ^:private artifact
  "What the user sees of the package an export produces. A single name
  describes a set of files, so it does not come from any of them."
  {:filename "export.penpot"
   :mtype    "application/zip"})

(def schema:result
  "What the job stores when the export succeeds: where the artifact can be
  downloaded from and what it is."
  [:map {:title "export-binfile-result" :closed true}
   [:resource-uri ::sm/text]
   [:filename     ::sm/text]
   [:mtype        ::sm/text]
   [:size         ::sm/int]])

(def ^:private check-result
  (sm/check-fn schema:result
               :hint "invalid result of an export job"
               :type :validation
               :code :invalid-result))

(defn- lock-job-owner
  [{:keys [::db/conn]} {:keys [id profile-id]}]
  (when-not (uuid? profile-id)
    (ex/raise :type :not-found :code :job-owner-unavailable
              ::wrk/non-retryable true))
  (let [profile (try
                  (db/exec-one! conn ["SELECT id FROM profile WHERE id = ? FOR KEY SHARE NOWAIT" profile-id])
                  (catch SQLException cause
                    (if (= "55P03" (.getSQLState cause))
                      (throw (ex-info "job owner is busy"
                                      {:type ::wrk/retry :strategy ::wrk/noop :code :job-owner-busy}
                                      cause))
                      (throw cause))))
        job     (db/exec-one! conn ["SELECT profile_id FROM job WHERE id = ?" id])]
    (when-not (and profile (= profile-id (:profile-id job)))
      (ex/raise :type :not-found :code :job-owner-unavailable
                ::wrk/non-retryable true))))

(defn execute-export
  "Plain handler, importable and testable without integrant.

  The read permission is checked again here, and not only when the job was
  created: it can be revoked while the job waits in its queue. The artifact
  is stored as the resource of the job, and the completion envelope carries
  its descriptor as the business result and its id for the runner to
  associate."
  [cfg context params]
  (let [profile-id (:profile-id context)
        file-ids   (:file-ids params)]

    (db/tx-run! cfg lock-job-owner context)
    (doseq [file-id file-ids]
      (files/check-read-permissions! cfg profile-id file-id))

    (let [output (tmp/tempfile* :suffix ".penpot")
          cfg    (bfc/export-cfg cfg {:file-ids    file-ids
                                      :export-type (:export-type params)
                                      :profile-id  profile-id
                                      :variant     (:variant params)
                                      :output      output})]
      (try
        (bfj/check-active cfg context)
        (bfj/run cfg context bf.v3/export-files!)
        (db/tx-run! cfg lock-job-owner context)
        (let [resource (->> (assoc artifact
                                   :content    (sto/content output)
                                   :public-uri (:public-uri params))
                            (js/put-resource cfg profile-id))
              result   (check-result (dissoc resource :resource-id))]
          {:result result
           :resource-id (:resource-id resource)})
        (finally
          (fs/delete output))))))

(defmethod ig/assert-key ::job-def
  [_ params]
  (assert (db/pool? (::db/pool params)) "expected a valid database pool")
  (assert (sto/valid-storage? (::sto/storage params)) "expected valid storage to be provided")
  (assert (mtx/metrics? (::mtx/metrics params)) "expected valid metrics"))

(defmethod ig/init-key ::job-def
  [_ cfg]
  {::jobs/name          :export-binfile
   ::jobs/family        :export
   ::jobs/resource-role :output
   ::jobs/schema        schema:params
   ::jobs/handler       (fn [context params]
                          (execute-export cfg context params))
   ::jobs/decoder       (sm/decoder schema:params sm/json-transformer)
   ::jobs/validator     (sm/validator schema:params)})
