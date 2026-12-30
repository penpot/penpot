;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.comments
  (:require-macros [app.main.style :as stl])
  (:require
   [app.main.data.comments :as dcmt]
   [app.main.data.event :as ev]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.comments :as dwcm]
   [app.main.data.workspace.drawing.common :as dwdc]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.comments :as cmt]
   [app.main.ui.context :as ctx]
   [app.main.ui.ds.foundations.assets.icon :refer [icon*] :as i]
   [app.main.ui.ds.layout.menu :as menu :refer [menu* menu-item* menu-section* menu-separator*]]
   [app.main.ui.ds.product.empty-state :refer [empty-state*]]
   [app.main.ui.ds.product.panel-title :refer [panel-title*]]
   [app.util.dom :as dom]
   [app.util.i18n :as i18n :refer [tr]]
   [rumext.v2 :as mf]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Sidebar
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(mf/defc sidebar-options
  {::mf/props :obj}
  [{:keys [from-viewer]}]
  (let [{cmode :mode cshow :show} (mf/deref refs/comments-local)
        selected-mode
        (mf/with-memo [cmode]
          #js [(name (or cmode :all))])
        selected-show
        (mf/with-memo [cshow]
          (if (= :pending cshow) #js ["pending"] #js []))

        show-dropdown?*
        (mf/use-state false)
        show-dropdown?
        (deref show-dropdown?*)

        set-dropdown
        (mf/use-fn
         (fn [open?]
           (reset! show-dropdown?* open?)))

        toggle-dropdown
        (mf/use-fn
         (fn [event]
           (dom/stop-propagation event)
           (swap! show-dropdown?* not)))

        update-mode
        (mf/use-fn
         (fn [selection]
           (when-let [keys (menu/selection->array selection)]
             (when-let [mode (first keys)]
               (st/emit! (dcmt/update-filters {:mode (keyword mode)}))))))

        update-show
        (mf/use-fn
         (fn [selection]
           (when-let [keys (menu/selection->array selection)]
             (let [show (if (some #{"pending"} keys) :pending :all)]
               (st/emit! (dcmt/update-filters {:show show}))))))]

    [:> menu* {:is-open show-dropdown?
               :on-open-change set-dropdown
               :placement "bottom start"
               :max-width 256
               :class (stl/css :comment-mode-menu)
               :trigger-class (stl/css-case :mode-dropdown-trigger true
                                            :viewer-mode-dropdown-trigger from-viewer)
               :trigger
               (mf/html
                [:button {:class (stl/css :mode-dropdown-wrapper)
                          :type "button"
                          :aria-haspopup "menu"
                          :aria-expanded show-dropdown?
                          :on-click toggle-dropdown}
                 [:span {:class (stl/css :mode-label)}
                  (case cmode
                    (nil :all) (tr "labels.show-all-comments")
                    :yours     (tr "labels.show-your-comments")
                    :mentions  (tr "labels.show-mentions"))]
                 [:div {:class (stl/css :arrow-icon)}
                  [:> icon* {:icon-id i/arrow-down :size "s" :class (stl/css :arrow-svg)}]]])}
     [:> menu-section* {:selection-mode "single"
                        :selected-keys selected-mode
                        :on-selection-change update-mode}
      [:> menu-item* {:id "all"}
       (tr "labels.show-all-comments")]
      [:> menu-item* {:id "yours"}
       (tr "labels.show-your-comments")]
      [:> menu-item* {:id "mentions"}
       (tr "labels.show-mentions")]]

     [:> menu-separator*]

     [:> menu-section* {:selection-mode "multiple"
                        :selected-keys selected-show
                        :on-selection-change update-show}
      [:> menu-item* {:id "pending" :should-close-on-select true}
       (tr "labels.hide-resolved-comments")]]]))

(mf/defc comments-sidebar*
  [{:keys [profiles threads page-id from-viewer]}]
  (let [threads-map (mf/deref refs/threads)
        profile     (mf/deref refs/profile)
        profiles'   (mf/deref refs/profiles)
        profiles    (or profiles profiles')
        local       (mf/deref refs/comments-local)

        threads     (if (nil? threads)
                      (->> (vals threads-map)
                           (sort-by :modified-at)
                           (reverse)
                           (dcmt/apply-filters local profile))
                      threads)

        close-section
        (mf/use-fn
         (mf/deps from-viewer)
         (fn []
           (if from-viewer
             (st/emit! (dcmt/update-options {:show-sidebar? false}))
             (st/emit! (dwdc/clear-drawing)
                       (dw/clear-edition-mode)
                       (dw/deselect-all true)))))

        tgroups     (->> threads
                         (dcmt/group-threads-by-page))

        page-id     (or page-id (mf/use-ctx ctx/current-page-id))

        on-thread-click
        (mf/use-fn
         (mf/deps page-id from-viewer)
         (fn [thread]
           (if from-viewer
             (st/emit! (with-meta (dcmt/open-thread thread) {::ev/origin "viewer"}))
             (st/emit! (dwcm/navigate-to-comment thread)))))]

    [:div {:class (stl/css-case :comments-section true
                                :from-viewer from-viewer)}

     [:> panel-title* {:class (stl/css :comments-title)
                       :text (tr "labels.comments")
                       :on-close close-section}]

     [:& sidebar-options {:from-viewer from-viewer}]

     [:div {:class (stl/css :comments-section-content)}

      (if (seq tgroups)
        [:div {:class (stl/css :thread-groups)}
         [:> cmt/comment-sidebar-thread-group*
          {:group (first tgroups)
           :on-thread-click on-thread-click
           :profiles profiles}]
         (for [tgroup (rest tgroups)]
           [:> cmt/comment-sidebar-thread-group*
            {:group tgroup
             :on-thread-click on-thread-click
             :profiles profiles
             :key (:page-id tgroup)}])]

        [:div {:class (stl/css :thread-group-placeholder)}
         [:> empty-state* {:icon i/comments
                           :text (tr "labels.no-comments-available")}]])]]))
