;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.tours
  "The guided tour over the workspace, and over the dashboard, which loads it
  from here: a card beside the real control, and a marker around it. Only the
  card takes pointer events"
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.geom.rect :as grc]
   [app.common.math :as mth]
   [app.main.data.tours :as dt]
   [app.main.data.workspace.tours :as dwtr]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.foundations.assets.icon :as i :refer [icon*]]
   [app.main.ui.ds.foundations.typography :as t]
   [app.main.ui.ds.foundations.typography.heading :refer [heading*]]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.main.ui.hooks :as hooks]
   [app.main.ui.workspace.tours.anchor :as anchor]
   [app.util.dom :as dom]
   [app.util.i18n :refer [c tr]]
   [app.util.keyboard :as kbd]
   [cuerdas.core :as str]
   [goog.events :as events]
   [rumext.v2 :as mf]))

(defn- on-back [] (st/emit! dwtr/prev-step))
(defn- on-next [] (st/emit! dwtr/next-step))
(defn- on-finish [] (st/emit! dwtr/finish-tour))
(defn- on-toggle-hint [] (st/emit! dwtr/toggle-hint))
(defn- on-travel [] (st/emit! dwtr/go-to-place))
(defn- on-show [] (st/emit! dwtr/show-solution))
(defn- on-undo [] (st/emit! dwtr/undo-solution))
(defn- on-leave [] (st/emit! dwtr/leave-tour))
(defn- on-delete-file [] (st/emit! (dwtr/delete-practice-file)))

(defn- get-praise
  [index]
  (case (mod index 3)
    0 (tr "tours.card.praise-1")
    1 (tr "tours.card.praise-2")
    (tr "tours.card.praise-3")))

(defn- get-away-notice
  [{:keys [place step-place] can-travel :can-travel?}]
  (cond
    (= :dashboard step-place) (tr "tours.card.away-dashboard")
    (not can-travel)          (tr "tours.card.away-unreachable")
    (= :dashboard place)      (tr "tours.card.away-in-file")
    :else                     (tr "tours.card.away")))

(mf/defc marked-text*
  "Text whose only markup is `**name**`, the name of a control"
  {::mf/private true}
  [{:keys [content class]}]
  [:> text* {:typography t/body-medium :class class}
   (for [[index part] (d/enumerate (str/split content #"\*\*"))]
     (if (odd? index)
       [:strong {:key index :class (stl/css :control)} part]
       [:span {:key index} part]))])

;; --- Marker

(defn- get-rect-style
  [rect]
  #js {:transform (dm/str "translate(" (:x rect) "px, " (:y rect) "px)")
       :width (dm/str (:width rect) "px")
       :height (dm/str (:height rect) "px")})

(mf/defc marker*
  "Ring around the anchor and, from a nearby `card` at rest, the line to it.
  On entering a step it dims the rest of the window for a moment. It fades
  out once the step is complete, to leave the result in view"
  {::mf/private true}
  [{:keys [rect card step-key position-key over-modal is-complete]}]
  (let [lit-step*  (mf/use-state nil)
        ring       (anchor/pad-rect rect anchor/ring-padding)
        style      (get-rect-style ring)
        connector  (when (some? card)
                     (anchor/get-connector card ring))

        on-spotlight-end
        (mf/use-fn
         (mf/deps step-key)
         #(reset! lit-step* step-key))]

    [:div {:class (stl/css-case :marker-layer true
                                :marker-layer-over-modal over-modal
                                :marker-layer-complete is-complete)
           :aria-hidden true}
     (when (not= step-key (deref lit-step*))
       [:div {:key step-key
              :class (stl/css :spotlight)
              :style style
              :on-animation-end on-spotlight-end}])

     [:div {:class (stl/css :ring)
            :style style}]

     (when-let [{:keys [x1 y1 x2 y2]} connector]
       [:svg {:key position-key
              :class (stl/css :connector)}
        [:line {:class (stl/css :connector-casing)
                :x1 x1 :y1 y1 :x2 x2 :y2 y2}]
        [:line {:class (stl/css :connector-line)
                :x1 x1 :y1 y1 :x2 x2 :y2 y2}]
        [:circle {:class (stl/css :connector-dot)
                  :cx x2 :cy y2 :r 5}]])]))

;; --- Card contents

(mf/defc card-header*
  {::mf/private true}
  [{:keys [title counter on-close on-pointer-down on-pointer-move on-lost-pointer-capture]}]
  [:div {:class (stl/css :header)
         :on-pointer-down on-pointer-down
         :on-pointer-move on-pointer-move
         :on-lost-pointer-capture on-lost-pointer-capture}
   [:> text* {:typography t/headline-small
              :class (stl/css :eyebrow)}
    title]
   (when (some? counter)
     [:> text* {:as "span"
                :typography t/body-small
                :class (stl/css :counter)}
      counter])
   [:> icon-button* {:variant "ghost"
                     :icon i/close
                     :has-tooltip false
                     :aria-label (tr "tours.card.close")
                     :on-click on-close}]])

(mf/defc progress*
  {::mf/private true}
  [{:keys [index total is-complete]}]
  [:div {:class (stl/css :progress)
         :aria-hidden true}
   (for [n (range total)]
     [:span {:key n
             :class (stl/css-case :segment true
                                  :segment-current (and (= n index) (not is-complete))
                                  :segment-done (or (< n index)
                                                    (and (= n index) is-complete)))}])])

(mf/defc tasks*
  {::mf/private true}
  [{:keys [tasks done]}]
  [:ul {:class (stl/css :tasks)}
   (for [{:keys [id label]} tasks]
     (let [is-done (contains? done id)]
       [:li {:key (d/name id)
             :class (stl/css :task)}
        [:span {:class (stl/css-case :tick true
                                     :tick-done is-done)
                :aria-hidden true}
         (when is-done
           [:> icon* {:icon-id i/tick :size "s"}])]
        [:span
         (label)
         (when is-done
           [:span {:class (stl/css :task-state)}
            " " (tr "tours.card.task-done")])]]))])

(mf/defc hint*
  {::mf/private true}
  [{:keys [content is-open]}]
  (let [id (mf/use-id)]
    [:div {:class (stl/css :hint)}
     [:> button* {:variant "ghost"
                  :icon i/help
                  :class (stl/css :hint-button)
                  :aria-expanded (boolean is-open)
                  :aria-controls (when is-open id)
                  :on-click on-toggle-hint}
      (tr "tours.card.hint")]
     (when is-open
       [:div {:id id}
        [:> marked-text* {:content content
                          :class (stl/css :hint-text)}]])]))

(mf/defc leave-footer*
  {::mf/private true}
  [{:keys [on-stay]}]
  [:div {:class (stl/css :footer)}
   [:> text* {:typography t/body-medium
              :role "status"
              :class (stl/css :leave-notice)}
    (tr "tours.card.leave-notice")]
   [:div {:class (stl/css :footer-forward)}
    [:> button* {:variant "ghost" :on-click on-leave}
     (tr "tours.card.leave")]
    [:> button* {:variant "primary" :on-click on-stay}
     (tr "tours.card.stay")]]])

(defn- use-kept-focus
  "A button that is disabled loses the focus. Gives it back to the button in
  `node-ref` that had it, unless it went elsewhere meanwhile"
  [node-ref is-disabled]
  (let [focused (mf/use-ref nil)]
    (mf/with-layout-effect [is-disabled]
      (let [active (dom/get-active)]
        (if is-disabled
          (when (dom/is-child? (mf/ref-val node-ref) active)
            (mf/set-ref-val! focused active))
          (do
            (when (= active (.-body js/document))
              (dom/focus! (mf/ref-val focused)))
            (mf/set-ref-val! focused nil)))))))

(mf/defc step-footer*
  {::mf/private true
   ::mf/wrap [mf/memo]}
  [{:keys [current]}]
  (let [{:keys [step index total can-undo-solution]
         complete :complete? away :away? can-travel :can-travel?
         preparing :preparing? traveling :traveling?} current
        is-last    (= index (dec total))
        footer-ref (mf/use-ref nil)]

    (use-kept-focus footer-ref preparing)

    [:div {:class (stl/css :footer)
           :ref footer-ref}
     (when (pos? index)
       [:> button* {:variant "ghost"
                    :disabled preparing
                    :on-click on-back}
        (tr "tours.card.back")])
     [:div {:class (stl/css :footer-forward)}
      (cond
        ;; Both buttons below act on the file of the step
        away
        nil

        can-undo-solution
        [:> button* {:variant "secondary" :on-click on-undo}
         (tr "tours.card.undo-solution")]

        (and (some? (:solve step)) (not complete))
        [:> button* {:variant "secondary"
                     :disabled preparing
                     :on-click on-show}
         (tr "tours.card.show-solution")])
      [:> button* {:variant (if (and complete (not away)) "primary" "ghost")
                   :disabled preparing
                   :on-click (if is-last on-finish on-next)}
       (cond
         is-last        (tr "tours.card.finish")
         (not complete) (tr "tours.card.skip")
         :else          (tr "tours.card.next"))]
      (when (and away can-travel)
        [:> button* {:variant "primary"
                     :disabled (or preparing traveling)
                     :on-click on-travel}
         (tr "tours.card.go-to-file")])]]))

(mf/defc step-content*
  {::mf/private true
   ::mf/wrap [mf/memo]}
  [{:keys [current title-id]}]
  (let [{:keys [step index total done hint]
         complete :complete? away :away? preparing :preparing?} current
        {:keys [title body tasks]} step
        has-tasks (d/not-empty? tasks)
        content   (:hint step)]
    [:*
     [:> progress* {:index index
                    :total total
                    :is-complete complete}]

     [:div {:class (stl/css :body)}
      ;; The key replays the entrance on every step. The buttons stay out
      ;; of it, so that the keyboard keeps its place between steps
      [:div {:key index
             :class (stl/css :step)}
       [:> heading* {:level 2
                     :id title-id
                     :typography t/title-medium
                     :class (stl/css :title)}
        (title)]
       [:> marked-text* {:content (if away
                                    (get-away-notice current)
                                    (body))
                         :class (stl/css :text)}]]

      (when has-tasks
        [:> tasks* {:key (dm/str "tasks-" index)
                    :tasks tasks
                    :done done}])

      (cond
        preparing
        [:> text* {:typography t/body-medium
                   :role "status"
                   :class (stl/css :text)}
         (tr "tours.card.preparing-step")]

        (and has-tasks complete)
        [:> text* {:typography t/body-large
                   :class (stl/css :praise)}
         (get-praise index)]

        (and (some? content) (not away))
        [:> hint* {:content (content)
                   :is-open hint}])]]))

(mf/defc pending-content*
  {::mf/private true}
  [{:keys [title title-id]}]
  [:div {:class (stl/css :body)}
   [:> heading* {:level 2
                 :id title-id
                 :typography t/title-medium
                 :class (stl/css :title)}
    title]
   [:> text* {:typography t/body-medium
              :role "status"
              :class (stl/css :text)}
    (tr "tours.card.preparing")]])

(def ^:private confetti-pieces
  "Styles of the pieces, thrown upwards in a fan from the top of the card.
  Multiples of irrational numbers spread them without a visible pattern"
  (mapv (fn [n]
          (let [spread   (mod (* n 0.618034) 1)
                strength (mod (* n 0.414214) 1)
                angle    (- (* spread 140) 160)
                distance (+ 110 (* strength 150))
                radians  (mth/radians angle)]
            #js {"--confetti-x" (dm/str (mth/round (* distance (mth/cos radians))) "px")
                 "--confetti-y" (dm/str (mth/round (* distance (mth/sin radians))) "px")
                 "--confetti-turn" (dm/str (mth/round (- (* strength 720) 360)) "deg")
                 "--confetti-delay" (dm/str (/ (mod n 6) 40) "s")}))
        (range 36)))

(mf/defc confetti*
  {::mf/private true
   ::mf/wrap [mf/memo]}
  []
  [:div {:class (stl/css :confetti)
         :aria-hidden true}
   (for [[index style] (d/enumerate confetti-pieces)]
     [:span {:key index
             :class (stl/css :confetti-piece)
             :style style}])])

(defn- get-next-tour
  "First tour of the catalogue, other than `id`, that the reader can take
  and has not completed"
  [profile id]
  (d/seek (fn [tour]
            (and (not= id (:id tour))
                 (not (dt/completed? profile (:id tour)))
                 (dt/available? @st/state (:id tour))))
          dt/catalog))

(mf/defc finished-content*
  {::mf/private true}
  [{:keys [current title title-id]}]
  (let [{:keys [tour-id recap files]} current
        profile      (mf/deref refs/profile)
        next-tour    (mf/with-memo [profile tour-id]
                       (get-next-tour profile tour-id))
        next-id      (:id next-tour)

        on-start-next
        (mf/use-fn
         (mf/deps next-id)
         #(st/emit! (dt/start-tour {:id next-id :origin "tour"})))]
    [:*
     [:> confetti*]
     [:div {:class (stl/css :body)}
      [:div {:class (stl/css :step)}
       [:> heading* {:level 2
                     :id title-id
                     :typography t/title-large
                     :class (stl/css :title)}
        title]
       [:> marked-text* {:content ((:body recap))
                         :class (stl/css :text)}]]]
     [:div {:class (stl/css :finished-actions)}
      (when (some? next-tour)
        [:> button* {:variant "primary"
                     :class (stl/css :finished-action)
                     :on-click on-start-next}
         (tr "tours.card.next-tour" ((:title next-tour)))])
      [:> button* {:variant (if (some? next-tour) "secondary" "primary")
                   :class (stl/css :finished-action)
                   :on-click on-leave}
       (tr "tours.card.keep-file")]
      [:> button* {:variant "ghost"
                   :class (stl/css :finished-action)
                   :on-click on-delete-file}
       (tr "tours.card.delete-file" (c files))]]]))

;; --- Overlay

;; What the live region last took into account. It outlives the card, which
;; mounts again in every file, so that a step is not announced twice
(defonce ^:private last-announced (atom nil))

(defn- use-announcement
  "Text for the live region: the new step, the notice that it happens in
  another place, the tasks that turn true, and the completion of the step"
  [{:keys [tour-id status step index total done]
    complete :complete? away :away? :as current}]
  (let [message* (mf/use-state "")
        notice   (when away (get-away-notice current))]
    (mf/with-effect [tour-id status step index total done complete away notice]
      (let [before    (deref last-announced)
            same-step (and (= tour-id (:tour-id before))
                           (= index (:index before))
                           (= status (:status before)))
            ticked    (when same-step
                        (->> (:tasks step)
                             (filter #(and (contains? done (:id %))
                                           (not (contains? (:done before) (:id %)))))
                             (map (fn [{:keys [label]}]
                                    (tr "tours.card.announce-task" (label))))))
            completed (when (and same-step
                                 complete
                                 (not (:complete before))
                                 (seq (:tasks step)))
                        [(tr "tours.card.announce-complete" (get-praise index))])
            entered   (when (and (= status :running) (not same-step))
                        [(tr "tours.card.announce-step" (inc index) total ((:title step)))])
            left      (when (and (= status :running)
                                 away
                                 (not (and same-step (:away before))))
                        [notice])
            messages  (concat entered left ticked completed)]
        (reset! last-announced {:tour-id tour-id
                                :status status
                                :index index
                                :done done
                                :complete complete
                                :away away})
        ;; Back in the place of the step, the notice is no longer true
        (when (or (seq messages)
                  (and (:away before) (not away)))
          (reset! message* (str/join " " messages)))))
    (deref message*)))

(defn- use-card-focus
  "The card takes the focus when the tour starts and when it ends, never
  between steps. A pointer pressed out of the card takes the focus out of
  it: the canvas is not focusable, and the shortcuts would stay silent"
  [card-ref status index placed]
  (mf/with-effect [status placed]
    (when (and placed
               (or (= status :finished)
                   (and (= status :running) (zero? index))))
      (when-let [^js node (mf/ref-val card-ref)]
        (.focus node #js {:preventScroll true}))))

  (mf/with-effect []
    (let [on-press (fn [event]
                     (let [node   (mf/ref-val card-ref)
                           active (dom/get-active)]
                       (when (and (dom/is-child? node active)
                                  (not (dom/is-child? node (dom/get-target event))))
                         (dom/blur! active))))
          key      (events/listen js/document "pointerdown" on-press true)]
      #(events/unlistenByKey key))))

(defn- use-glide
  "When the card changes place it glides from the old one, unless the reader
  is dragging it"
  [card-ref x y is-dragged]
  (let [previous (mf/use-ref nil)]
    (mf/with-layout-effect [x y is-dragged]
      (let [before (mf/ref-val previous)]
        (when (and (some? before)
                   (not is-dragged)
                   (not (anchor/reduced-motion?)))
          (dom/animate! (mf/ref-val card-ref)
                        #js [#js {:translate (dm/str (- (:x before) x) "px " (- (:y before) y) "px")}
                             #js {:translate "0px 0px"}]
                        #js {:duration 320
                             :easing "cubic-bezier(0.2, 0, 0, 1)"}))
        (when (some? x)
          (mf/set-ref-val! previous {:x x :y y}))))))

(defn- on-card-click
  "A button pressed with the pointer gives the focus back, so the shortcuts
  keep working. Pressed with the keyboard (`detail` 0) it keeps it"
  [^js event]
  (dom/stop-propagation event)
  (let [active (dom/get-active)]
    (when (and (pos? (.-detail event))
               (dom/is-child? (dom/get-current-target event) active))
      (dom/blur! active))))

(mf/defc overlay*
  {::mf/private true}
  [{:keys [current]}]
  (let [{:keys [tour-id status step index total roles] complete :complete?} current
        container    (hooks/use-portal-container :popup)
        card-ref     (mf/use-ref nil)
        title-id     (mf/use-id)

        running      (= status :running)
        finished     (= status :finished)
        title        ((:title (dt/get-tour-info tour-id)))
        step-key     (dm/str (d/name tour-id) "-" (d/name status) "-" index)
        geometry     (anchor/use-geometry card-ref (when running step) finished roles step-key)
        measured-key (:step-key geometry)
        still        (:still geometry)
        in-modal     (:in-modal geometry)
        has-dialog   (some? (:dialog geometry))

        ;; Position the reader dragged the card to. It holds until the next
        ;; step has a place for the card, or a dialog opens or closes
        dragged*     (mf/use-state nil)
        dragged      (deref dragged*)
        outdated     (and still
                          (or (not= measured-key (:step-key dragged))
                              (not= has-dialog (:has-dialog dragged))))
        dragged      (when-not outdated dragged)
        grip-ref     (mf/use-ref nil)

        ;; Step whose card asks for confirmation to leave
        leaving*     (mf/use-state nil)
        leaving      (= step-key (deref leaving*))

        position     (if (some? dragged)
                       (anchor/clamp-position (:x dragged) (:y dragged)
                                              (:card geometry) (:window geometry))
                       (:position geometry))
        x            (:x position)
        y            (:y position)
        position-key (if (some? dragged) "dragged" (dm/str x "-" y))
        announcement (use-announcement current)
        is-complete  (and running complete (d/not-empty? (:tasks step)))

        on-pointer-down
        (mf/use-fn
         (mf/deps x y)
         (fn [^js event]
           (when (and (dom/left-mouse? event)
                      (nil? (.closest ^js (dom/get-target event) "button")))
             (mf/set-ref-val! grip-ref #js {:x (- (.-clientX event) x)
                                            :y (- (.-clientY event) y)})
             (dom/set-pointer-capture (dom/get-current-target event) (.-pointerId event)))))

        on-pointer-move
        (mf/use-fn
         (mf/deps step-key has-dialog)
         (fn [^js event]
           (when-let [^js grip (mf/ref-val grip-ref)]
             (reset! dragged* {:step-key step-key
                               :has-dialog has-dialog
                               :x (- (.-clientX event) (.-x grip))
                               :y (- (.-clientY event) (.-y grip))}))))

        on-lost-pointer-capture
        (mf/use-fn #(mf/set-ref-val! grip-ref nil))

        ;; Nothing left to lose once the tour is over, or before it starts
        on-close
        (mf/use-fn
         (mf/deps running step-key)
         (fn []
           (if running
             (reset! leaving* step-key)
             (on-leave))))

        on-stay
        (mf/use-fn #(reset! leaving* nil))

        on-key-down
        (mf/use-fn
         (fn [event]
           (dom/stop-propagation event)
           (when (kbd/esc? event)
             (reset! leaving* nil))))]

    (mf/with-effect [outdated]
      (when outdated
        (reset! dragged* nil)))

    (use-card-focus card-ref status index (some? position))
    (use-glide card-ref x y (some? dragged))

    (mf/portal
     (mf/html
      [:*
       (when (and (some? (:anchor geometry))
                  (= measured-key step-key))
         [:> marker* {:rect (:anchor geometry)
                      ;; No line to an anchor behind the backdrop: it would
                      ;; run under the dialog
                      :card (when (and still
                                       (some? position)
                                       (or in-modal (not has-dialog)))
                              (grc/make-rect x y
                                             (-> geometry :card :width)
                                             (-> geometry :card :height)))
                      :is-complete is-complete
                      :step-key step-key
                      :position-key position-key
                      :over-modal in-modal}])

       ;; The portal container is a top layer for React Aria, so an open
       ;; dialog leaves the card interactive.
       ;; `keyup` goes through: the workspace must hear the release of a
       ;; modifier that was pressed out of the card
       [:div {:ref card-ref
              :class (stl/css-case :card true
                                   :card-placed (some? position)
                                   :card-over-dialog has-dialog
                                   :card-complete is-complete)
              :style #js {:transform (when (some? position)
                                       (dm/str "translate(" x "px, " y "px)"))}
              :role "dialog"
              :aria-modal false
              :aria-labelledby title-id
              :tab-index -1
              :data-testid "tour-card"
              :on-key-down on-key-down
              :on-pointer-down dom/stop-propagation
              :on-pointer-up dom/stop-propagation
              :on-mouse-down dom/stop-propagation
              :on-double-click dom/stop-propagation
              :on-context-menu dom/stop-propagation
              :on-wheel dom/stop-propagation
              :on-click on-card-click}
        [:div {:class (stl/css :panel)}
         (when is-complete
           [:span {:key step-key
                   :class (stl/css :sweep)
                   :aria-hidden true}])

         [:> card-header* {:title (if finished (tr "tours.card.finished") title)
                           :counter (when running
                                      (tr "tours.card.step" (inc index) total))
                           :on-close on-close
                           :on-pointer-down on-pointer-down
                           :on-pointer-move on-pointer-move
                           :on-lost-pointer-capture on-lost-pointer-capture}]

         (case status
           :running
           [:*
            [:> step-content* {:current current
                               :title-id title-id}]
            (if leaving
              [:> leave-footer* {:on-stay on-stay}]
              [:> step-footer* {:current current}])]

           :finished
           [:> finished-content* {:current current
                                  :title title
                                  :title-id title-id}]

           [:> pending-content* {:title title
                                 :title-id title-id}])]

        [:div {:class (stl/css :announcer)
               :aria-live "polite"}
         announcement]]])
     container)))

(mf/defc open-tour*
  {::mf/private true}
  [{:keys [open-id]}]
  (let [current (mf/deref dwtr/ref:current-step)]
    (mf/with-effect [open-id]
      (st/emit! (dwtr/resume-tour open-id)))

    (when (some? current)
      [:> overlay* {:current current}])))

(mf/defc tour*
  "Resumes the guided tour that runs in the file `file-id`, and shows it.
  Renders nothing in a file that is not part of the tour"
  [{:keys [file-id]}]
  [:> open-tour* {:open-id file-id}])

(mf/defc dashboard-card*
  "Resumes the guided tour on the dashboard of the team, and shows it. The
  dashboard loads it by name"
  {::mf/lazy-load true}
  [{:keys [team-id]}]
  (let [open-id (mf/with-memo [team-id]
                  (dt/get-dashboard-id team-id))]
    [:> open-tour* {:open-id open-id}]))
