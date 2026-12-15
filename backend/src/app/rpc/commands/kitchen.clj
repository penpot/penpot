;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.kitchen
  "Kitchen RPC commands."
  (:require
   [app.common.schema :as sm]
   [app.kitchen :as kitchen]
   [app.rpc :as-alias rpc]
   [app.rpc.doc :as-alias doc]
   [app.util.services :as sv]))

(def ^:private schema:get-kitchen-status
  [:map {:title "get-kitchen-status"}])

(def ^:private schema:get-kitchen-status-result
  [:map {:title "get-kitchen-status-result"}
   ;; Experiments the kill switch turns off
   [:disabled [::sm/set :keyword]]
   ;; Experiments the registry dropped
   [:removed [::sm/set :keyword]]])

(sv/defmethod ::get-kitchen-status
  "Returns the instance's Kitchen state the client needs to tell what
  a file's required experiments are: the ones the kill switch turns off
  and the ones the registry dropped. Share-link visitors need it too,
  so it needs no session."
  {::rpc/auth false
   ::doc/added "2.17"
   ::doc/module :kitchen
   ::sm/params schema:get-kitchen-status
   ::sm/result schema:get-kitchen-status-result}
  [cfg _params]
  {:disabled (kitchen/get-disabled cfg)
   :removed  (kitchen/get-removed cfg)})
