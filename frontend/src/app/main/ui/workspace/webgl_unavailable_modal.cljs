;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.webgl-unavailable-modal
  (:require-macros [app.main.style :as stl])
  (:require
   [app.main.data.common :as dcm]
   [app.main.data.modal :as modal]
   [app.main.store :as st]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.heading :refer [heading*]]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [app.util.keyboard :as k]
   [goog.events :as events]
   [rumext.v2 :as mf])
  (:import goog.events.EventType))

(defn- close-and-go-dashboard
  []
  (st/emit! (modal/hide)
            (dcm/go-to-dashboard-recent)))

(def ^:const webgl-troubleshooting-url "https://help.penpot.app/user-guide/first-steps/troubleshooting-webgl/")

(defn- get-load-failure-content
  "Modal content shared by every renderer module load failure: its title,
  the help paragraph and the help section at `anchor`."
  [message anchor]
  {:title       (tr "webgl.modals.renderer-load-failed.title")
   :message     message
   :help-url    (str webgl-troubleshooting-url anchor)
   :help-before (tr "webgl.modals.renderer-load-failed.help.before")
   :help-link   (tr "webgl.modals.renderer-load-failed.help.link")
   :help-after  (tr "webgl.modals.renderer-load-failed.help.after")})

(defn get-content
  "Returns the modal's translated `:title`, `:message` and help paragraph
  (`:help-before`, `:help-link`, `:help-after`) and its `:help-url` for a
  renderer module load failure `reason`. Without a `reason` it describes
  WebGL being unavailable."
  [reason]
  (case reason
    :simd-unsupported
    (get-load-failure-content
     (tr "webgl.modals.renderer-load-failed.simd-unsupported")
     "#simd-unsupported")

    :out-of-memory
    (get-load-failure-content
     (tr "webgl.modals.renderer-load-failed.out-of-memory")
     "#out-of-memory")

    :download-failed
    (get-load-failure-content
     (tr "webgl.modals.renderer-load-failed.download-failed")
     "#download-failed")

    :unknown
    (get-load-failure-content
     (tr "webgl.modals.renderer-load-failed.unknown")
     "#canvas-could-not-start")

    {:title       (tr "webgl.modals.webgl-unavailable.title")
     :message     (tr "webgl.modals.webgl-unavailable.message")
     :help-url    webgl-troubleshooting-url
     :help-before (tr "webgl.modals.webgl-unavailable.troubleshooting.before")
     :help-link   (tr "webgl.modals.webgl-unavailable.troubleshooting.link")
     :help-after  (tr "webgl.modals.webgl-unavailable.troubleshooting.after")}))

#_{:clojure-lsp/ignore [:clojure-lsp/unused-public-var]}
(mf/defc webgl-unavailable-modal*
  {::mf/register modal/components
   ::mf/register-as :webgl-unavailable}
  [{:keys [reason]}]

  (let [{:keys [title message help-url help-before help-link help-after]}
        (get-content reason)

        handle-keydown (fn [event]
                         (when (k/esc? event)
                           (dom/stop-propagation event)
                           (close-and-go-dashboard)))]
    (mf/with-effect []
      (let [key (events/listen js/document EventType.KEYDOWN handle-keydown)]
        (fn []
          (events/unlistenByKey key))))

    [:div {:class (stl/css :modal-overlay)}
     [:div {:class (stl/css :modal-dialog)}
      [:header {:class (stl/css :modal-header)}
       [:> icon-button* {:on-click close-and-go-dashboard
                         :class (stl/css :modal-close-btn)
                         :icon i/close
                         :variant "action"
                         :size "medium"
                         :aria-label (tr "labels.close")}]
       [:> heading* {:level 2 :typography t/title-medium}
        title]]

      [:section {:class (stl/css :modal-content)}
       [:> text* {:as "p" :typography t/body-large}
        message]
       [:hr {:class (stl/css :modal-divider)}]
       [:> text* {:as "p" :typography t/body-medium}
        help-before
        [:a {:href help-url
             :target "_blank"
             :rel "noopener noreferrer"
             :class (stl/css :link)}
         help-link]
        help-after]]

      [:footer {:class (stl/css :modal-footer)}
       [:> button* {:on-click close-and-go-dashboard
                    :variant "secondary"}
        (tr "webgl.modals.webgl-unavailable.cta-dashboard")]
       [:> button* {:to help-url :target "_blank" :variant "primary"}
        (tr "webgl.modals.webgl-unavailable.cta-troubleshooting")]]]]))
