;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.deletion-deadline
  (:require
   [app.common.exceptions :as ex]
   [app.common.time :as ct]))

(defn- expired?
  [now deadline]
  (and (some? deadline) (not (ct/is-after? deadline now))))

(defn raise-restore-expired
  []
  (ex/raise :type :restriction
            :code :restore-deadline-expired
            :hint "the deadline to restore this content has passed"))

(defn check-restore-deadlines
  "Check the deadlines after locking the rows that the restore depends on."
  [now deadlines]
  (when (some #(expired? now %) deadlines)
    (raise-restore-expired)))
