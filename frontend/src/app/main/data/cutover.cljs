;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.cutover
  (:require
   [app.config :as cf]
   [app.main.data.notifications :as ntf]
   [app.util.i18n :refer [tr]]))

(defn paused?
  []
  (contains? cf/flags :pause-file-history))

(defn paused-error?
  [{:keys [type code]}]
  (and (= :restriction type) (= :cutover-operation-paused code)))

(defn paused-notification
  []
  (ntf/warn (tr "errors.cutover-operation-paused")))
