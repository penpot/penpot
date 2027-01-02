;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.worker.reconciler
  "Recover jobs independently of runner capacity."
  (:require
   [app.common.logging :as l]
   [app.common.time :as ct]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.worker :as-alias wrk]
   [integrant.core :as ig]
   [promesa.exec :as px]))

(defmethod ig/init-key ::wrk/reconciler
  [_ {:keys [::db/pool ::wrk/tenant] :as cfg}]
  (when-not (db/read-only? pool)
    (px/thread
      {:name "penpot/job-reconciler"}
      (try
        (loop [cursors nil]
          (when-not (px/interrupted?)
            (let [next-cursors (try
                                 (jobs/reconcile-expired cfg tenant cursors)
                                 (catch InterruptedException cause
                                   (throw cause))
                                 (catch Exception cause
                                   (l/err :hint "unable to reconcile jobs" :tenant tenant :cause cause)
                                   cursors))]
              (px/sleep (ct/duration (+ 1000 (rand-int 500))))
              (recur next-cursors))))
        (catch InterruptedException _)))))

(defmethod ig/halt-key! ::wrk/reconciler
  [_ thread]
  (when thread
    (px/interrupt! thread)))
