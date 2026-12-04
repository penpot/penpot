;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.inspect.common.colors
  (:require
   [app.main.refs :as refs]
   [app.main.store :as st]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(def file-colors-ref
  (l/derived (l/in [:viewer :file :data :colors]) st/state))

(defn make-colors-library-ref
  [libraries-place file-id]
  (let [get-library
        (fn [state]
          (get-in state [libraries-place file-id :data :colors]))]
    (l/derived get-library st/state)))

(defn use-colors-library
  [{:keys [ref-file] :as color}]
  (let [library (mf/with-memo [ref-file]
                  (make-colors-library-ref :files ref-file))]
    (mf/deref library)))

(defn use-color-name
  "The name of the library color that `color` references, or nil when it
  references none."
  [{:keys [ref-id] :as color}]
  (let [colors-library   (use-colors-library color)
        viewer-colors    (mf/deref file-colors-ref)
        workspace-colors (mf/deref refs/workspace-file-colors)
        file-colors      (or viewer-colors workspace-colors)]
    (when (some? ref-id)
      (get-in (or colors-library file-colors) [ref-id :name]))))
