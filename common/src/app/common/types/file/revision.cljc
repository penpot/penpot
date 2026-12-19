;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.common.types.file.revision
  (:require
   [app.common.files.changes :as cpc]
   [app.common.files.revision-commits :as rc]
   [app.common.schema :as sm]))

(def ^:private schema:tags
  (let [tags (into rc/editor-tags [:derived/repair :derived/media-relink])]
    [:and
     [:vector {:max (count tags)} (into [:enum] tags)]
     [:fn (fn [value]
            (and (vector? value)
                 (= (count value) (count (set value)))))]]))

(def ^:private schema:commit
  [:map {:closed true}
   [:id ::sm/uuid]
   [:base-revn [:maybe [::sm/int {:min 0}]]]
   [:undo-group [:maybe ::sm/uuid]]
   [:tags schema:tags]
   [:redo-changes [:vector cpc/schema:change]]])

(def schema:payload
  "The stored revision payload, including server-generated commits.
  Legacy saves can have an unknown base and an empty redo vector."
  [:map {:closed true}
   [:commits [:vector {:min 1} schema:commit]]])

(def valid-payload?
  (sm/lazy-validator schema:payload))
