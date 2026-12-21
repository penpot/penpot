;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.ds.controls.checkbox
  (:require-macros
   [app.main.style :as stl])
  (:require
   [app.main.ui.ds.foundations.assets.icon :as i :refer [icon*]]
   [rumext.v2 :as mf]))

(def ^:private schema:checkbox
  [:map
   [:id {:optional true} :string]
   [:label {:optional true} :string]
   [:checked {:optional true} :boolean]
   [:is-mixed {:optional true} [:maybe :boolean]]
   [:on-change {:optional true} fn?]
   [:disabled {:optional true} :boolean]])

(mf/defc checkbox*
  "A checkbox. `is-mixed` is for one that sums up a group of others of
  which only some are checked: it wins over `checked`."
  {::mf/schema schema:checkbox}
  [{:keys [id class label checked is-mixed on-change disabled] :rest props}]
  (let [input-ref (mf/use-ref nil)
        is-mixed  (boolean is-mixed)
        checked   (and checked (not is-mixed))
        props
        (mf/spread-props props {:type "checkbox"
                                :ref input-ref
                                :class (stl/css :checkbox-input)
                                :id id
                                :checked checked
                                :on-change on-change
                                :disabled disabled})]

    ;; the mixed state is a property of the element, not an attribute:
    ;; it is what a screen reader reads
    (mf/with-effect [is-mixed]
      (when-let [node (mf/ref-val input-ref)]
        (set! (.-indeterminate ^js node) is-mixed)))

    [:div {:class [class (stl/css :checkbox)]}
     [:label {:for id
              :class (stl/css :checkbox-label)}
      [:div {:class (stl/css-case :checkbox-box true
                                  :checked (or checked is-mixed)
                                  :disabled disabled)}
       (when (or checked is-mixed)
         [:> icon* {:icon-id (if is-mixed i/remove i/tick)
                    :size "s"}])]

      [:div {:class (stl/css :checkbox-text)} label]

      [:> :input props]]]))
