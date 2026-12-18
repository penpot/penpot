;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.modal
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data.macros :as dm]
   [app.main.data.modal :as modal]
   [app.main.store :as st]
   [app.main.ui.ds.layout.modal :refer [modal*]]
   [app.main.ui.hooks :as hooks]
   [app.util.dom :as dom]
   [app.util.keyboard :as k]
   [goog.events :as events]
   [okulary.core :as l]
   [rumext.v2 :as mf])
  (:import goog.events.EventType))

(def ^:private wrapper-context
  "Refs the registered modal shares with the wrapper: `:escape` holds an
  Escape handler, `:ds-dialog` is true while the modal renders a DS
  dialog, which handles its own Escape and outside clicks."
  (mf/create-context nil))

(defn use-escape-handler
  "Register the current modal's Escape handler. Receives the keyboard event."
  [handler]
  (let [handler-ref (:escape (mf/use-ctx wrapper-context))]
    (mf/with-layout-effect [handler-ref handler]
      (when handler-ref
        (mf/set-ref-val! handler-ref handler)
        (fn []
          (when (identical? handler (mf/ref-val handler-ref))
            (mf/set-ref-val! handler-ref nil)))))))

(mf/defc dialog*
  "DS modal for a registered modal. It is always open: the registered
  modal is shown or hidden with `modal/show` and `modal/hide`. The close
  button, Escape and, when `is-dismissable`, a click outside all run
  `on-close` (by default, hide the modal); a dialog with a cancel
  action passes it as `on-close`."
  [{:keys [on-close size is-dismissable hide-close children] :as props}]
  (let [ds-dialog-ref (:ds-dialog (mf/use-ctx wrapper-context))
        testid        (unchecked-get props "data-testid")

        on-open-change
        (mf/use-fn
         (mf/deps on-close)
         (fn [open?]
           (when-not open?
             (if (fn? on-close)
               (on-close)
               (st/emit! (modal/hide))))))]

    (mf/with-layout-effect [ds-dialog-ref]
      (when ds-dialog-ref
        (mf/set-ref-val! ds-dialog-ref true)
        #(mf/set-ref-val! ds-dialog-ref false)))

    [:> modal* {:is-open true
                :on-open-change on-open-change
                :is-dismissable (boolean is-dismissable)
                :hide-close (boolean hide-close)
                :size (or size "medium")}
     ;; The DS modal drops unknown props, so the test id goes on a
     ;; wrapper that takes no room in the DS layout.
     [:div {:class (stl/css :dialog-body)
            :data-testid testid}
      children]]))

(defn- on-esc-clicked
  [event allow-click-outside handler-ref]
  (when (and (k/esc? event) (not allow-click-outside))
    (dom/stop-propagation event)
    (if-let [handler (mf/ref-val handler-ref)]
      (handler event)
      (st/emit! (modal/hide)))))

(defn- on-pop-state
  [event]
  (dom/prevent-default event)
  (dom/stop-propagation event)
  (st/emit! (modal/hide))
  (.forward js/history))

(defn- on-click-outside
  [event wrapper-ref type allow-click-outside]
  (let [wrapper (mf/ref-val wrapper-ref)
        current (dom/get-target event)]

    (when (and wrapper
               (not allow-click-outside)
               (not (.contains wrapper current))
               (not (= type (keyword (dom/get-data current "allow-click-modal"))))
               (= (.-button event) 0))
      (dom/stop-propagation event)
      (dom/prevent-default event)
      (st/emit! (modal/hide)))))

(mf/defc modal-wrapper*
  {::mf/wrap [mf/memo]}
  [{:keys [data]}]
  (let [wrapper-ref    (mf/use-ref nil)
        handler-ref    (mf/use-ref nil)
        ds-dialog-ref  (mf/use-ref false)
        context        (mf/with-memo [] {:escape handler-ref :ds-dialog ds-dialog-ref})
        components     (mf/deref modal/components)

        allow-click-outside (:allow-click-outside data)

        ;; A DS dialog renders in its own portal, outside the wrapper,
        ;; and closes itself: the wrapper must not close it again.
        handle-click-outside
        (fn [event]
          (when-not (mf/ref-val ds-dialog-ref)
            (on-click-outside event wrapper-ref (:type data) allow-click-outside)))

        handle-keydown
        (fn [event]
          (when-not (mf/ref-val ds-dialog-ref)
            (on-esc-clicked event allow-click-outside handler-ref)))]

    (mf/with-effect [allow-click-outside]
      (let [keys [(events/listen js/window   EventType.POPSTATE    on-pop-state)
                  (events/listen js/document EventType.KEYDOWN     handle-keydown)

                  ;; Changing to js/document breaks the color picker
                  (events/listen (dom/get-root) EventType.POINTERDOWN handle-click-outside)

                  (events/listen js/document EventType.CONTEXTMENU handle-click-outside)]]
        (fn []
          (run! events/unlistenByKey keys))))

    (when-let [component (get components (:type data))]
      [:> (mf/provider wrapper-context) {:value context}
       [:div {:ref wrapper-ref
              :class (stl/css :modal-wrapper)}
        (mf/element component (:props data))]])))

(def ^:private ref:modal
  (l/derived ::modal/modal st/state))

(mf/defc modal-container*
  []
  (let [container (hooks/use-portal-container :modal)]
    (when-let [modal (mf/deref ref:modal)]
      (mf/portal
       (mf/html [:> modal-wrapper* {:data modal :key (dm/str (:id modal))}])
       container))))
