;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.util.shape-icon
  (:require
   [app.common.data.macros :as dm]
   [app.common.types.component :as ctk]
   [app.common.types.shape :as cts]
   [app.common.types.shape.layout :as ctl]))

(defn- get-bool-icon
  "Returns the icon for a boolean shape"
  [shape]
  (case (get shape :bool-type)
    :difference   "boolean-difference"
    :exclude      "boolean-exclude"
    :intersection "boolean-intersection"
    :union        "boolean-union"
    nil))

(defn- get-frame-icon
  "Returns the icon for a frame shape"
  [shape]
  (cond
    (ctk/is-variant-container? shape)
    "component"

    (and (ctl/flex-layout? shape) (ctl/col? shape))
    "flex-horizontal"

    (and (ctl/flex-layout? shape) (ctl/row? shape))
    "flex-vertical"

    (ctl/grid-layout? shape)
    "flex-grid"

    :else
    "board"))

(defn get-shape-icon
  "Returns the icon for a shape based on its type and properties. A
  type core doesn't know, such as one of a Kitchen experiment that was
  turned off while its shapes are still on screen, gets the path icon:
  those shapes become paths when the experiment leaves the file."
  [shape]
  (if (ctk/instance-head? shape)
    (if (ctk/main-instance? shape)
      (if (ctk/is-variant? shape)
        "variant"
        "component")
      "component-copy")
    (case (dm/get-prop shape :type)
      :frame (get-frame-icon shape)
      :image "img"
      :line (if (cts/has-images? shape)
              "img"
              "rectangle")
      :circle (if (cts/has-images? shape)
                "img"
                "ellipse")
      :path (if (cts/has-images? shape)
              "img"
              "path")
      :rect (if (cts/has-images? shape)
              "img"
              "rectangle")
      :text "text"
      :group (if (:masked-group shape)
               "mask"
               "group")
      :bool (get-bool-icon shape)
      :svg-raw "img"
      "path")))

(defn get-shape-icon-by-type
  "Returns the icon for a shape based on its type"
  [type]
  (if (= type :component)
    "component"
    (case type
      :frame "board"
      :image "img"
      :shape "path"
      :text "text"
      :mask "mask"
      :group "group"
      nil)))
