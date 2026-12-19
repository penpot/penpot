;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns app.tasks.purge-storage
  (:require
   [app.db :as db]
   [app.storage :as sto]))

(def ^:private sql:lock-objects
  "SELECT id FROM storage_object
    WHERE id = ANY(?::uuid[])
    ORDER BY id
      FOR UPDATE")

(defn touch-released
  "Touch released objects under ascending UUID locks in the caller's transaction."
  [{:keys [::db/conn] :as cfg} ids]
  (when (seq ids)
    (let [locked  (db/exec! conn [sql:lock-objects (db/create-array conn "uuid" ids)])
          storage (sto/resolve cfg ::db/reuse-conn true)]
      (doseq [{:keys [id]} locked]
        (sto/touch-object! storage id)))))
