;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.types.grid
  (:require
   [app.common.schema :as sm]
   [app.common.schema.generators :as sg]
   [app.common.types.color :as clr]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SCHEMA
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private schema:color-ref
  "Files imported while the grid color did not declare its reference keep it
  as a string. They must stay valid."
  [:or {:gen/schema ::sm/uuid} ::sm/uuid :string])

(def schema:grid-color
  [:map {:title "GridColor"}
   [:color clr/schema:hex-color]
   [:opacity ::sm/safe-number]
   [:ref-id {:optional true} schema:color-ref]
   [:ref-file {:optional true} schema:color-ref]])

(def schema:grid-count
  [:and {:gen/gen (sg/small-double :min 1)}
   ::sm/safe-number
   [:fn #(<= 1 %)]])

(def schema:square-size
  [:and {:gen/gen (sg/small-double :min 0.01)}
   ::sm/safe-number
   [:fn #(<= 0.01 %)]])

(def schema:column-params
  [:map {:title "ColumnGridParams"}
   [:color schema:grid-color]
   [:type {:optional true} [::sm/one-of #{:stretch :left :center :right}]]
   [:size {:optional true} [:maybe schema:grid-count]]
   [:margin {:optional true} [:maybe ::sm/safe-number]]
   [:item-length {:optional true} [:maybe ::sm/safe-number]]
   [:gutter {:optional true} [:maybe ::sm/safe-number]]])

(def schema:square-params
  [:map {:title "SquareGridParams"}
   [:size {:optional true} [:maybe schema:square-size]]
   [:color schema:grid-color]])

(def schema:grid
  [:multi {:title "Grid"
           :dispatch :type
           :decode/json #(update % :type keyword)}
   [:column
    [:map {:title "ColumnGridAttrs"}
     [:type [:= :column]]
     [:display :boolean]
     [:params schema:column-params]]]

   [:row
    [:map {:title "RowGridAttrs"}
     [:type [:= :row]]
     [:display :boolean]
     [:params schema:column-params]]]

   [:square
    [:map {:title "SquareGridAttrs"}
     [:type [:= :square]]
     [:display :boolean]
     [:params schema:square-params]]]])

(def schema:default-grids
  [:map {:title "PageGrid"}
   [:square {:optional true} schema:square-params]
   [:row {:optional true} schema:column-params]
   [:column {:optional true} schema:column-params]])

(def ^:private default-square-params
  {:size 16
   :color {:color clr/info
           :opacity 0.4}})

(def ^:private default-layout-params
  {:size 12
   :type :stretch
   :item-length nil
   :gutter 8
   :margin 0
   :color {:color clr/default-layout
           :opacity 0.1}})

(def default-grid-params
  {:square default-square-params
   :column default-layout-params
   :row    default-layout-params})
