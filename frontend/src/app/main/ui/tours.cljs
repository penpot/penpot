;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.tours
  "Catalogue of the guided tours, as the modal `:tours`"
  (:require-macros [app.main.style :as stl])
  (:require
   [app.config :as cf]
   [app.main.data.modal :as modal]
   [app.main.data.tours :as dt]
   [app.main.features :as features]
   [app.main.refs :as refs]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.foundations.assets.icon :as i :refer [icon*]]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.heading :refer [heading*]]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.main.ui.ds.layout.modal :refer [modal-content* modal-header*]]
   [app.main.ui.modal :refer [dialog*]]
   [app.util.i18n :refer [tr]]
   [okulary.core :as l]
   [rumext.v2 :as mf]))

(def ^:private ref:available-tours
  (l/derived (fn [state]
               (into #{}
                     (comp (map :id)
                           (filter #(dt/available? state %)))
                     dt/catalog))
             st/state
             =))

(mf/defc stroke-per-side-illustration*
  {::mf/private true}
  []
  [:svg {:class (stl/css :illustration)
         :view-box "0 0 320 160"
         :aria-hidden true}
   [:rect {:class (stl/css :art-surface) :x 84 :y 28 :width 152 :height 104 :rx 8}]
   [:path {:class (stl/css :art-side)
           :d "M92 28H98V132H92A8 8 0 0 1 84 124V36A8 8 0 0 1 92 28Z"}]
   [:circle {:class (stl/css :art-detail) :cx 126 :cy 58 :r 12}]
   [:rect {:class (stl/css :art-detail) :x 148 :y 48 :width 64 :height 7 :rx 3.5}]
   [:rect {:class (stl/css :art-detail-soft) :x 148 :y 62 :width 40 :height 7 :rx 3.5}]
   [:rect {:class (stl/css :art-detail-soft) :x 114 :y 88 :width 98 :height 7 :rx 3.5}]
   [:rect {:class (stl/css :art-detail-soft) :x 114 :y 103 :width 72 :height 7 :rx 3.5}]])

(mf/defc design-tokens-illustration*
  {::mf/private true}
  []
  [:svg {:class (stl/css :illustration)
         :view-box "0 0 320 160"
         :aria-hidden true}
   [:g {:class (stl/css :art-link)}
    [:path {:d "M144 80C184 80 176 34 216 34"}]
    [:path {:d "M144 80H216"}]
    [:path {:d "M144 80C184 80 176 126 216 126"}]]
   [:rect {:class (stl/css :art-pill) :x 40 :y 62 :width 104 :height 36 :rx 18}]
   [:circle {:class (stl/css :art-token) :cx 60 :cy 80 :r 9}]
   [:rect {:class (stl/css :art-pill-label) :x 78 :y 76.5 :width 48 :height 7 :rx 3.5}]
   [:circle {:class (stl/css :art-token) :cx 236 :cy 34 :r 18}]
   [:rect {:class (stl/css :art-token) :x 218 :y 62 :width 36 :height 36 :rx 6}]
   [:rect {:class (stl/css :art-token) :x 218 :y 113 :width 62 :height 26 :rx 13}]])

(mf/defc shared-library-illustration*
  "The button of a kit, and its copy with a text of its own in a screen"
  {::mf/private true}
  []
  [:svg {:class (stl/css :illustration)
         :view-box "0 0 320 160"
         :aria-hidden true}
   [:g {:class (stl/css :art-link)}
    [:path {:d "M136 80C172 80 172 107 208 107"}]]
   [:rect {:class (stl/css :art-surface) :x 36 :y 44 :width 112 :height 72 :rx 8}]
   [:rect {:class (stl/css :art-side) :x 52 :y 66 :width 80 :height 28 :rx 8}]
   [:rect {:class (stl/css :art-surface) :x 76 :y 76.5 :width 32 :height 7 :rx 3.5}]
   [:rect {:class (stl/css :art-surface) :x 196 :y 20 :width 80 :height 120 :rx 10}]
   [:rect {:class (stl/css :art-detail) :x 208 :y 34 :width 36 :height 7 :rx 3.5}]
   [:rect {:class (stl/css :art-detail-soft) :x 208 :y 50 :width 56 :height 7 :rx 3.5}]
   [:rect {:class (stl/css :art-detail-soft) :x 208 :y 64 :width 44 :height 7 :rx 3.5}]
   [:rect {:class (stl/css :art-side) :x 208 :y 96 :width 56 :height 22 :rx 7}]
   [:rect {:class (stl/css :art-surface) :x 218 :y 103.5 :width 36 :height 7 :rx 3.5}]])

(mf/defc component-swap-illustration*
  "Three copies of one card, each with another content"
  {::mf/private true}
  []
  [:svg {:class (stl/css :illustration)
         :view-box "0 0 320 160"
         :aria-hidden true}
   (for [x [32 120 208]]
     [:g {:key x}
      [:rect {:class (stl/css :art-surface) :x x :y 32 :width 80 :height 96 :rx 8}]
      [:circle {:class (stl/css :art-side) :cx (+ x 15) :cy 47 :r 5}]
      [:rect {:class (stl/css :art-detail) :x (+ x 26) :y 43.5 :width 38 :height 7 :rx 3.5}]
      [:rect {:class (stl/css :art-pill) :x (+ x 10) :y 62 :width 60 :height 54 :rx 6}]])
   [:path {:class (stl/css :art-token) :d "M48 110L62 84L72 98L79 90L96 110Z"}]
   [:circle {:class (stl/css :art-token) :cx 86 :cy 76 :r 6}]
   [:g {:class (stl/css :art-link)}
    [:path {:d "M131 98C146 90 152 112 188 102"}]]
   [:path {:class (stl/css :art-token)
           :d "M160 98C152 88 150 84 150 80A10 10 0 0 1 170 80C170 84 168 88 160 98Z"}]
   [:g {:class (stl/css :art-link)}
    [:circle {:cx 248 :cy 89 :r 17}]
    [:path {:d "M248 79V89L255 94"}]]])

(mf/defc tour-card*
  {::mf/private true}
  [{:keys [tour is-available is-completed]}]
  (let [id           (:id tour)
        title-id     (mf/use-id)
        webgl-ready? (features/use-feature "render-wasm/v1")
        needs-webgl? (and (contains? (:requires tour) "render-wasm/v1")
                          (not webgl-ready?))

        on-start
        (mf/use-fn
         (mf/deps id)
         #(st/emit! (modal/hide)
                    (dt/start-tour {:id id :origin "catalogue"})))

        on-open-settings
        (mf/use-fn
         #(st/emit! (modal/hide)
                    (rt/nav :settings-options)))]

    [:li {:class (stl/css :card)}
     [:div {:class (stl/css :card-art)}
      (case id
        :stroke-per-side [:> stroke-per-side-illustration*]
        :design-tokens   [:> design-tokens-illustration*]
        :shared-library  [:> shared-library-illustration*]
        :component-swap  [:> component-swap-illustration*]
        nil)]

     [:div {:class (stl/css :card-body)}
      [:div {:class (stl/css :card-heading)}
       [:> heading* {:level 3
                     :id title-id
                     :typography t/title-medium
                     :class (stl/css :card-title)}
        ((:title tour))]
       (when is-completed
         [:> text* {:as "span"
                    :typography t/body-small
                    :class (stl/css :completed)}
          [:> icon* {:icon-id i/tick
                     :size "s"
                     :class (stl/css :completed-icon)
                     :aria-hidden true}]
          (tr "tours.catalogue.completed")])]

      [:> text* {:typography t/body-medium
                 :class (stl/css :card-gloss)}
       ((:gloss tour))]

      [:div {:class (stl/css :card-meta)}
       [:> text* {:as "span" :typography t/body-small}
        (tr "tours.catalogue.minutes" (:minutes tour))]
       [:> text* {:as "span" :typography t/body-small}
        (tr "tours.catalogue.since-version" (:version tour))]]]

     [:div {:class (stl/css :card-action)}
      (cond
        is-available
        [:> button* {:variant "primary"
                     :aria-describedby title-id
                     :on-click on-start}
         (if is-completed
           (tr "tours.catalogue.take-again")
           (tr "tours.catalogue.start"))]

        needs-webgl?
        [:*
         [:> text* {:typography t/body-small
                    :class (stl/css :card-notice)}
          (tr "tours.catalogue.needs-webgl")]
         ;; Without this flag the settings page has no renderer switch
         (when (contains? cf/flags :render-switch)
           [:> button* {:variant "secondary"
                        :aria-describedby title-id
                        :on-click on-open-settings}
            (tr "tours.catalogue.open-settings")])]

        :else
        [:> text* {:typography t/body-small
                   :class (stl/css :card-notice)}
         (tr "tours.catalogue.unavailable")])]]))

(mf/defc tours-modal*
  {::mf/register modal/components
   ::mf/register-as :tours}
  []
  (let [profile   (mf/deref refs/profile)
        available (mf/deref ref:available-tours)]
    [:> dialog* {:size "xlarge"
                 :is-dismissable true
                 :data-testid "tours-modal"}
     [:> modal-header* {:title (tr "labels.guided-tours")}]
     [:> modal-content* {}
      [:> text* {:typography t/body-large
                 :class (stl/css :intro)}
       (tr "tours.catalogue.intro")]
      [:ul {:class (stl/css :cards)}
       (for [{:keys [id] :as tour} (dt/get-listed-tours)]
         [:> tour-card* {:key (name id)
                         :tour tour
                         :is-available (contains? available id)
                         :is-completed (boolean (dt/completed? profile id))}])]]]))
