;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.loggers.audit.consumers.file-change
  (:require
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.loggers.audit.consumers :as consumers]
   [app.metrics :as mtx]
   [app.tasks.reconcile-file-fragments-gc :as fragment-check]
   [integrant.core :as ig]))

(defn- make-file-event-xf
  [event-name get-file-id]
  (comp
   (filter #(and (= "backend" (:source %))
                 (= event-name (:name %))))
   (map consumers/decode-row)
   (filter #(= "app" (get-in % [:context :initiator])))
   (map (comp get-file-id :props))
   (filter uuid?)))

(def ^:private xf:saved-file-ids
  (make-file-event-xf "update-file"
                      (fn [{:keys [id outcome]}]
                        (when (contains? #{"saved" "partial"} outcome)
                          id))))

(def ^:private xf:snapshot-file-ids
  (make-file-event-xf "create-file-snapshot" :file-id))

(def ^:private xf:migrated-file-ids
  (comp
   (filter #(and (= "backend" (:source %)) (= "get-file" (:name %))))
   (keep (fn [row]
           ;; Most reads do not migrate. Decode their context only.
           (let [{:keys [context]} (consumers/decode-row (select-keys row [:context]))]
             (when (and (= "app" (:initiator context))
                        (true? (:fragment-gc-needed context)))
               (get-in (consumers/decode-row (select-keys row [:props])) [:props :id])))))
   (filter uuid?)))

(def ^:private xf:purged-snapshot-file-ids
  (comp
   (filter #(and (= "worker" (:source %))
                 (= "command" (:type %))
                 (= "file-snapshots-purged" (:name %))))
   (map consumers/decode-row)
   (filter #(= "objects-gc" (get-in % [:context :initiator])))
   (mapcat (fn [event]
             (let [ids (get-in event [:props :file-ids])]
               (when (vector? ids) ids))))
   (filter uuid?)))

(defn- process-chunk
  [cfg rows]
  (let [saved-ids            (into #{} xf:saved-file-ids rows)
        snapshot-ids         (into #{} xf:snapshot-file-ids rows)
        snapshot-only-ids    (remove saved-ids snapshot-ids)
        fragment-gc-enabled? (contains? cf/flags :feature-fdata-pointer-map)]
    (doseq [file-id (into saved-ids snapshot-ids)]
      (jobs/submit cfg {::jobs/name :index-file-change-refs-scheduler
                        ::jobs/params {:file-id file-id}
                        ::jobs/label (str file-id)
                        ::jobs/dedupe true}))

    (when fragment-gc-enabled?
      (let [delay (cf/get-file-clean-delay)]
        (doseq [file-id saved-ids]
          (jobs/submit cfg {::jobs/name :file-fragments-gc
                            ::jobs/params {:file-id file-id}
                            ::jobs/label (str file-id)
                            ::jobs/delay delay
                            ::jobs/debounce true})))

      ;; A snapshot does not reset inactivity or move pending GC.
      (doseq [file-id snapshot-only-ids]
        (jobs/submit cfg {::jobs/name :file-fragments-gc
                          ::jobs/params {:file-id file-id}
                          ::jobs/label (str file-id)
                          ::jobs/delay (ct/duration "10m")
                          ::jobs/dedupe true})))

    (doseq [file-id (sort (into (into #{} xf:purged-snapshot-file-ids rows)
                                xf:migrated-file-ids rows))]
      (fragment-check/register cfg file-id :require-fragments true :schedule fragment-gc-enabled?))

    {:processed (count rows)}))

(def consumer
  {:id      consumers/file-change-refs
   :always  true
   :label   "file-change-refs"
   :process process-chunk})

(defmethod ig/assert-key ::consumer
  [_ cfg]
  (assert (db/pool? (::db/pool cfg)) "expected a valid database pool")
  (assert (mtx/metrics? (::mtx/metrics cfg)) "expected a valid metrics instance"))

(defmethod ig/init-key ::consumer
  [_ cfg]
  (consumers/init cfg consumer))

(defmethod ig/halt-key! ::consumer
  [_ thread]
  (consumers/halt thread))
