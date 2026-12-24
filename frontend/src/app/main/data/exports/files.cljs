;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.exports.files
  "The file exportation API and events"
  (:require
   [app.common.data :as d]
   [app.common.schema :as sm]
   [app.config :as cf]
   [app.main.data.event :as ev]
   [app.main.data.jobs :as dj]
   [app.main.data.modal :as modal]
   [app.main.data.persistence :as dps]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

(def valid-types
  (d/ordered-set :include-libraries :merge-libraries :detach-libraries :link-later))

(def ^:private schema:export-file-param
  [:map {:title "FileParam"}
   [:id ::sm/uuid]
   [:name :string]
   [:project-id ::sm/uuid]
   [:is-shared ::sm/boolean]
   #_[:has-libraries ::sm/boolean]])

(def ^:private schema:export-files
  [:sequential {:title "Files"} schema:export-file-param])

(def check-export-files
  (sm/check-fn schema:export-files))

;; Longest wait for the pending changes of the downloaded files to be saved.
(def valid-variants
  #{:verbose :compact :compact-zstd})

(def save-wait-timeout-ms 10000)

(defn- export-variant
  "The layout of the package the backend writes, or nil when no layout is
  requested. `:compact` is enabled by default; `:compact-zstd` is optional
  and wins when enabled. Both layouts only open in an importer that reads
  them, so `disable-binfile-v3-compact` suppresses the parameter during a
  mixed deployment."
  []
  (cond
    (contains? cf/flags :binfile-v3-compact-zstd) :compact-zstd
    (contains? cf/flags :binfile-v3-compact)      :compact))

(defn- export-params
  "The params of one export job. An explicit `variant` wins over the flag
  default; otherwise the variant is only sent when the compact flags ask
  for one. The params schema of an older deployment is closed and does not
  know the key, so `disable-binfile-v3-compact` keeps mixed deployments
  working while the new backend still defaults to `:compact`."
  [type file variant]
  (let [variant (or variant (export-variant))]
    (cond-> {:file-ids    #{(:id file)}
             :export-type type}
      (some? variant)
      (assoc :variant variant))))

(defn- show-export-dialog
  "Opens the download dialog, flagging whether the files have changes not
  saved yet."
  [team-id files]
  (ptk/reify ::show-export-dialog
    ptk/WatchEvent
    (watch [_ state _]
      (rx/of (modal/show {:type ::export-files
                          :team-id team-id
                          :files files
                          :unsaved (dps/unsaved-changes? state (into #{} (map :id) files))})))))

(defn open-export-dialog
  [files]
  (let [files    (check-export-files files)
        file-ids (into #{} (map :id) files)]
    (ptk/reify ::export-files
      ptk/WatchEvent
      (watch [_ state _]
        (let [team-id (get state :current-team-id)]
          (rx/merge
           (rx/of (ev/event {::ev/name "export-binary-files"
                             ::ev/origin "dashboard"
                             :format "binfile-v3"
                             :num-files (count files)}))
           ;; The download is built from the server copy: send the pending
           ;; changes first.
           (rx/concat
            (dps/force-persist-files-and-wait file-ids save-wait-timeout-ms)
            (->> (rx/from files)
                 (rx/mapcat
                  (fn [file]
                    (->> (rp/cmd! :has-file-libraries {:file-id (:id file)})
                         (rx/map #(assoc file :has-libraries %)))))
                 (rx/reduce conj [])
                 (rx/map (partial show-export-dialog team-id))))))))))

(defn- export-file
  "One file, one job: the file is exported on its own, so a failure does
  not touch the others, and the artifact is read from the result of the
  job once it is over.

  Every step of the job becomes a message for the caller: the milestone
  under `:progress`, the artifact as `:uri` when the job completed, and
  the public error of the job when it failed. The queue of a file is
  announced by `export-files` before any job exists and only ends with a
  milestone: a worker picking the job up is not one. A `:watch-error`
  marks a failure to observe the job, not a confirmed terminal outcome.

  `on-job` is an optional callback invoked with `{:job-id ... :file-id
  ...}` for the created job, so the caller can track it per file and
  cancel it while it runs."
  [ws-conn type file on-job on-create-start on-create-error & {:keys [variant]}]
  (when (fn? on-create-start)
    (on-create-start (:id file)))
  (->> (rp/cmd! :create-export-binfile-job
                {:params (export-params type file variant)})
       (rx/catch (fn [cause]
                   (when (fn? on-create-error)
                     (on-create-error (:id file) cause))
                   (rx/throw cause)))
       (rx/mapcat (fn [{job-id :id}]
                    (when (fn? on-job)
                      (on-job {:job-id job-id :file-id (:id file)}))
                    (->> (dj/watch-job ws-conn job-id)
                         (rx/mapcat (fn [{:keys [kind status result error] :as emission}]
                                      (cond
                                        (= "completed" status)
                                        (rx/of {:file-id  (:id file)
                                                :uri      (:resource-uri result)
                                                :filename (:name file)
                                                :size     (:size result)})

                                        (= "failed" status)
                                        (rx/of {:file-id (:id file)
                                                :error   error})

                                        (= "cancelled" status)
                                        (rx/of {:file-id   (:id file)
                                                :cancelled true})

                                        (= :progress kind)
                                        (rx/of {:file-id  (:id file)
                                                :progress (:payload emission)})

                                        :else
                                        (rx/empty))))
                         (rx/catch (fn [cause]
                                     (rx/of {:file-id (:id file)
                                             :watch-error true
                                             :error (or (ex-data cause)
                                                        {:type :internal
                                                         :code :unknown-error})}))))))
       ;; a transport failure carries no job error: a nil `ex-data` would
       ;; make the dialog drop the message and leave the row hanging, so a
       ;; synthetic error takes its place and the row reports it
       (rx/catch (fn [cause]
                   (rx/of {:file-id (:id file)
                           :error (or (ex-data cause)
                                      {:type :internal
                                       :code :unknown-error})})))))

(defn export-files
  "Start files exportation process.

  Every file is queued up front, even the ones whose job is only created
  once the previous one is over, so a multiple export shows all of them
  waiting from its first moment.

  The optional `:on-job` callback is invoked with `{:job-id ...
  :file-id ...}` for every file job created, so the caller can track
  them per file and cancel them while they run. `:on-create-start` and
  `:on-create-error` receive the file id synchronously before a creation
   request and with the file id and cause when that request fails. A creation failure
  can be ambiguous: the server may have created a job without returning
  its id."
  [& {:keys [type files on-job on-create-start on-create-error can-start variant]}]
  (assert (check-export-files files) "expected a sequence of files")
  (assert (valid-types type) "expected valid export type")
  (assert (or (nil? variant) (contains? valid-variants variant)) "expected valid variant")

  (let [ws-conn (:ws-conn @st/state)]
    (rx/concat
     (rx/from (map (fn [file] {:file-id (:id file) :queued true}) files))
     (->> (rx/from files)
          (rx/mapcat (fn [file]
                       (if (or (nil? can-start) (can-start))
                         (export-file ws-conn type file on-job on-create-start on-create-error
                                      :variant variant)
                         (rx/empty))))))))

;;;;;;;;;;;;;;;;;;;;;;
;; Team Request
;;;;;;;;;;;;;;;;;;;;;;

(defn create-team-access-request
  [params]
  (ptk/reify ::create-team-access-request
    ptk/WatchEvent
    (watch [_ _ _]
      (let [{:keys [on-success on-error]
             :or {on-success identity
                  on-error rx/throw}} (meta params)]
        (->> (rp/cmd! :create-team-access-request params)
             (rx/tap on-success)
             (rx/catch on-error))))))
