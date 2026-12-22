;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.types.file.revision
  (:require
   [app.common.files.revision-commits :as rc]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.types.file.change :as ctc]))

(def ^:private schema:tags
  (let [tags (into rc/editor-tags [:derived/migration :derived/repair :derived/media-relink])]
    [:and
     [:vector {:max (count tags)} (into [:enum] tags)]
     [:fn (fn [value] (= (count value) (count (set value))))]]))

(def ^:private commit-fields
  [[:id ::sm/uuid]
   [:base-revn [:maybe [::sm/int {:min 0}]]]
   [:undo-group [:maybe ::sm/uuid]]
   [:tags schema:tags]
   [:received-at {:optional true} ct/schema:inst]])

(def ^:private schema:source-commit
  (into [:map {:closed true}] commit-fields))

(def ^:private schema:commit
  (conj schema:source-commit [:redo-changes [:vector ctc/schema:change]]))

(def schema:payload
  "The retained blob: one executable effect or a legacy replacement marker."
  [:or
   [:map {:closed true}
    [:commits [:vector {:min 1} schema:commit]]
    [:source-commits {:optional true} [:vector {:min 1} schema:source-commit]]]
   [:map {:closed true}
    [:replacement
     [:map {:closed true}
      [:vern ::sm/safe-int]
      [:file-media-ids [:set ::sm/uuid]]
      [:snapshot-id {:optional true} ::sm/uuid]]]]])

(def valid-payload?
  (sm/lazy-validator schema:payload))
