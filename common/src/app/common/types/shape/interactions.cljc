;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.types.shape.interactions
  (:require
   [app.common.data :as d]
   [app.common.files.helpers :as cfh]
   [app.common.geom.point :as gpt]
   [app.common.schema :as sm]
   [app.common.schema.generators :as sg]
   [app.common.uri :as uri]
   [cuerdas.core :as str]))

;; WARNING: options are not deleted when changing event or action
;; type, so it can be restored if the user changes it back later.
;;
;; But that means that an interaction may have for example a delay or
;; destination, even if its type does not require it (but a previous
;; type did).
;;
;; So make sure to use has-delay/has-destination... functions, or
;; similar, before reading them.

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SCHEMA
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def event-types
  #{:click
    :mouse-press
    :mouse-over
    :mouse-enter
    :mouse-leave
    :after-delay
    :while-scrolling})

(def trigger-event-types
  "The events that run an action once. While scrolling is different: it moves an
  animation back and forth, so it has its own action."
  (disj event-types :while-scrolling))

(def action-types
  #{:navigate
    :open-overlay
    :toggle-overlay
    :close-overlay
    :prev-screen
    :open-url
    :animate-to})

(def scroll-start-types
  "When the scroll starts to count: when the top of the board gets to the top of
  the window or when it enters from the bottom."
  #{:top :enter})

(def overlay-positioning-types
  #{:manual
    :center
    :top-left
    :top-right
    :top-center
    :bottom-left
    :bottom-right
    :bottom-center})

(def easing-types
  #{:linear
    :ease
    :ease-in
    :ease-out
    :ease-in-out})

(def direction-types
  #{:right
    :left
    :up
    :down})

(def way-types
  #{:in :out})

(def animation-types
  #{:dissolve :slide :push :smart-animate})

(def schema:dissolve-animation
  [:map {:title "AnimationDisolve"}
   [:animation-type [:= :dissolve]]
   [:duration ::sm/safe-int]
   [:easing [::sm/one-of easing-types]]
   [:way {:optional true} [::sm/one-of way-types]]
   [:offset-effect {:optional true} :boolean]
   [:direction {:optional true} [::sm/one-of direction-types]]])

(def schema:slide-animation
  [:map {:title "AnimationSlide"}
   [:animation-type [:= :slide]]
   [:duration ::sm/safe-int]
   [:easing [::sm/one-of easing-types]]
   [:way [::sm/one-of way-types]]
   [:direction [::sm/one-of direction-types]]
   [:offset-effect :boolean]])

(def schema:push-animation
  [:map {:title "PushAnimation"}
   [:animation-type [:= :push]]
   [:duration ::sm/safe-int]
   [:easing [::sm/one-of easing-types]]
   [:direction [::sm/one-of direction-types]]])

(def schema:smart-animate-animation
  [:map {:title "SmartAnimateAnimation"}
   [:animation-type [:= :smart-animate]]
   [:duration ::sm/safe-int]
   [:easing [::sm/one-of easing-types]]])

(def schema:animation
  [:multi {:dispatch :animation-type
           :title "Animation"
           :gen/gen (sg/one-of (sg/generator schema:dissolve-animation)
                               (sg/generator schema:slide-animation)
                               (sg/generator schema:push-animation)
                               (sg/generator schema:smart-animate-animation))
           :decode/json #(update % :animation-type keyword)}
   [:dissolve schema:dissolve-animation]
   [:slide schema:slide-animation]
   [:push schema:push-animation]
   [:smart-animate schema:smart-animate-animation]])

(sm/register! ::animation schema:animation)

(def check-animation!
  (sm/check-fn schema:animation))

(def schema:scroll-distance
  [::sm/int {:min 1 :max 100000}])

(def schema:generic-interaction-attrs
  [:map {:title "GenericInteractionAttrs"}
   [:action-type {:optional true} [::sm/one-of action-types]]
   [:event-type {:optional true} [::sm/one-of event-types]]
   [:destination {:optional true} [:maybe ::sm/uuid]]
   [:preserve-scroll {:optional true} :boolean]
   [:animation {:optional true} schema:animation]
   [:overlay-position {:optional true} ::gpt/point]
   [:overlay-pos-type {:optional true} [::sm/one-of overlay-positioning-types]]
   [:close-click-outside {:optional true} :boolean]
   [:background-overlay {:optional true} :boolean]
   [:position-relative-to {:optional true} [:maybe ::sm/uuid]]
   [:url {:optional true} :string]
   [:scroll-start {:optional true} [::sm/one-of scroll-start-types]]
   [:scroll-distance {:optional true} schema:scroll-distance]
   [:scroll-pin {:optional true} :boolean]])

(def schema:navigate-interaction
  [:map {:title "NavigateInteraction"}
   [:action-type [:= :navigate]]
   [:event-type [::sm/one-of trigger-event-types]]
   [:destination {:optional true} [:maybe ::sm/uuid]]
   [:preserve-scroll {:optional true} :boolean]
   [:animation {:optional true} schema:animation]])

(def schema:open-overlay-interaction
  [:map {:title "OpenOverlayInteraction"}
   [:action-type [:= :open-overlay]]
   [:event-type [::sm/one-of trigger-event-types]]
   [:overlay-position {:optional true} ::gpt/point]
   [:overlay-pos-type {:optional true} [::sm/one-of overlay-positioning-types]]
   [:destination {:optional true} [:maybe ::sm/uuid]]
   [:close-click-outside {:optional true} :boolean]
   [:background-overlay {:optional true} :boolean]
   [:animation {:optional true} schema:animation]
   [:position-relative-to {:optional true} [:maybe ::sm/uuid]]])

(def schema:toggle-overlay-interaction
  [:map {:title "ToggleOverlayInteraction"}
   [:action-type [:= :toggle-overlay]]
   [:event-type [::sm/one-of trigger-event-types]]
   [:overlay-position {:optional true} ::gpt/point]
   [:overlay-pos-type {:optional true} [::sm/one-of overlay-positioning-types]]
   [:destination {:optional true} [:maybe ::sm/uuid]]
   [:close-click-outside {:optional true} :boolean]
   [:background-overlay {:optional true} :boolean]
   [:animation {:optional true} schema:animation]
   [:position-relative-to {:optional true} [:maybe ::sm/uuid]]])

(def schema:close-overlay-interaction
  [:map {:title "CloseOverlayInteraction"}
   [:action-type [:= :close-overlay]]
   [:event-type [::sm/one-of trigger-event-types]]
   [:destination {:optional true} [:maybe ::sm/uuid]]
   [:animation {:optional true} schema:animation]
   [:position-relative-to {:optional true} [:maybe ::sm/uuid]]])

(def schema:prev-scren-interaction
  [:map {:title "PrevScreenInteraction"}
   [:action-type [:= :prev-screen]]
   [:event-type [::sm/one-of trigger-event-types]]])

(def schema:open-url-interaction
  [:map {:title "OpenUrlInteraction"}
   [:action-type [:= :open-url]]
   [:event-type [::sm/one-of trigger-event-types]]
   [:url :string]])

(def schema:animate-to-interaction
  [:map {:title "AnimateToInteraction"}
   [:action-type [:= :animate-to]]
   [:event-type [:= :while-scrolling]]
   [:destination {:optional true} [:maybe ::sm/uuid]]
   [:scroll-start [::sm/one-of scroll-start-types]]
   [:scroll-distance schema:scroll-distance]
   [:scroll-pin :boolean]
   [:animation schema:smart-animate-animation]])

(def schema:interaction
  [:schema {:title "Interaction"
            :gen/gen (sg/one-of (sg/generator schema:navigate-interaction)
                                (sg/generator schema:open-overlay-interaction)
                                (sg/generator schema:close-overlay-interaction)
                                (sg/generator schema:toggle-overlay-interaction)
                                (sg/generator schema:prev-scren-interaction)
                                (sg/generator schema:open-url-interaction)
                                (sg/generator schema:animate-to-interaction))}
   [:and
    schema:generic-interaction-attrs
    [:multi {:dispatch :action-type :title "InteractionAttrs"}
     [:navigate schema:navigate-interaction]
     [:open-overlay schema:open-overlay-interaction]
     [:toggle-overlay schema:toggle-overlay-interaction]
     [:close-overlay schema:close-overlay-interaction]
     [:prev-screen schema:prev-scren-interaction]
     [:open-url schema:open-url-interaction]
     [:animate-to schema:animate-to-interaction]]]])

(def check-interaction
  (sm/check-fn schema:interaction))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; HELPERS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def default-interaction
  {:event-type :click
   :action-type :navigate
   :destination nil
   :position-relative-to nil
   :preserve-scroll false})

(def default-delay 600)

(def default-scroll-options
  {:action-type :animate-to
   :scroll-start :top
   :scroll-distance 900
   :scroll-pin true
   :animation {:animation-type :smart-animate
               :duration 1000
               :easing :linear}})

;; -- Helpers for interaction

(declare calc-overlay-pos-initial)
(declare allowed-animation?)

(defn valid-event-type-for-shape?
  [shape event-type]
  (and (contains? event-types event-type)
       (or (not (contains? #{:after-delay :while-scrolling} event-type))
           (cfh/frame-shape? shape))))

(defn has-scroll-options?
  [interaction]
  (= (:event-type interaction) :while-scrolling))

(defn set-event-type
  [interaction event-type shape]
  (assert (check-interaction interaction))
  (assert (valid-event-type-for-shape? shape event-type)
          "event type incompatible with shape")

  (if (= (:event-type interaction) event-type)
    interaction
    (let [interaction
          (cond-> interaction
            (has-scroll-options? interaction)
            (-> (dissoc :scroll-start :scroll-distance :scroll-pin :animation)
                (assoc :action-type :navigate
                       :preserve-scroll false)))]
      (case event-type

        :after-delay
        (assoc interaction
               :event-type event-type
               :delay (get interaction :delay default-delay))

        :while-scrolling
        (-> (select-keys interaction [:destination])
            (assoc :event-type event-type)
            (merge default-scroll-options))

        (assoc interaction
               :event-type event-type)))))

(defn set-action-type
  [interaction action-type]
  (assert (check-interaction interaction))
  (assert (contains? action-types action-type)
          "Should be a valid event type")
  (assert (= (= :animate-to action-type)
             (has-scroll-options? interaction))
          "action type incompatible with the event type")

  (let [new-interaction
        (if (= (:action-type interaction) action-type)
          interaction
          (case action-type
            :navigate
            (assoc interaction
                   :action-type action-type
                   :destination (get interaction :destination)
                   :preserve-scroll (get interaction :preserve-scroll false))

            (:open-overlay :toggle-overlay)
            (let [overlay-pos-type (get interaction :overlay-pos-type :center)
                  overlay-position (get interaction :overlay-position (gpt/point 0 0))]
              (assoc interaction
                     :action-type action-type
                     :overlay-pos-type overlay-pos-type
                     :overlay-position overlay-position))

            :close-overlay
            (assoc interaction
                   :action-type action-type
                   :destination (get interaction :destination))

            :prev-screen
            (assoc interaction
                   :action-type action-type)

            :open-url
            (assoc interaction
                   :action-type action-type
                   :url (get interaction :url ""))))]

    (cond-> new-interaction
      (not (allowed-animation? action-type
                               (-> new-interaction :animation :animation-type)))
      (dissoc :animation-type :animation))))

;; FIXME: should be renamed to has-delay?

(defn has-delay
  [interaction]
  (= (:event-type interaction) :after-delay))

(defn set-delay
  [interaction delay]
  (assert (check-interaction interaction))
  (assert (and (sm/check-safe-int delay) (not (neg? delay))))
  (assert (has-delay interaction)
          "expected compatible interaction event type")

  (assoc interaction :delay delay))

(defn valid-delay?
  [interaction]
  (or (not (has-delay interaction))
      (let [delay (:delay interaction)]
        (and (sm/valid-safe-int? delay)
             (not (neg? delay))))))

(defn set-scroll-start
  [interaction scroll-start]
  (assert (check-interaction interaction))
  (assert (contains? scroll-start-types scroll-start)
          "expected valid scroll start")
  (assert (has-scroll-options? interaction)
          "expected compatible interaction event type")
  (assoc interaction :scroll-start scroll-start))

(defn set-scroll-distance
  [interaction distance]
  (assert (check-interaction interaction))
  (assert (sm/validate schema:scroll-distance distance)
          "expected a positive distance")
  (assert (has-scroll-options? interaction)
          "expected compatible interaction event type")
  (assoc interaction :scroll-distance distance))

(defn set-scroll-pin
  [interaction pin?]
  (assert (check-interaction interaction))
  (assert (boolean? pin?)
          "expected boolean for `pin?`")
  (assert (has-scroll-options? interaction)
          "expected compatible interaction event type")
  (assoc interaction :scroll-pin pin?))

;; FIXME: rename to proper name, very confusing one because it does
;; not checks if interaction has distination, it checks if it can have
;; one.

(defn has-destination
  [interaction]
  (#{:navigate :open-overlay :toggle-overlay :close-overlay :animate-to}
   (:action-type interaction)))

(defn destination?
  [interaction]
  (and (has-destination interaction)
       (some? (:destination interaction))))

(defn set-destination
  [interaction destination]
  (assert (check-interaction interaction))
  (assert (has-destination interaction)
          "expected compatible interaction event type")

  (cond-> interaction
    :always
    (assoc :destination destination)

    (or (= (:action-type interaction) :open-overlay)
        (= (:action-type interaction) :toggle-overlay))
    (assoc :overlay-pos-type :center
           :overlay-position (gpt/point 0 0))))

(defn valid-destination?
  [objects shape destination]
  (or (nil? destination)
      (let [target (get objects destination)]
        (and (cfh/frame-shape? target)
             (not= destination (:id shape))
             (not= destination (:frame-id shape))))))

(defn normalize-url
  [value]
  (when (string? value)
    (let [value (str/trim value)
          ;; A colon followed by a digit is a port (`localhost:3000`), not a scheme
          explicit-scheme? (re-find #"(?i)^[a-z][a-z0-9+.-]*:(?!\d)" value)]
      (when (or (not explicit-scheme?)
                (re-find #"(?i)^https?://" value))
        (let [value (if explicit-scheme? value (str "http://" value))]
          (try
            (let [parsed (uri/uri value)]
              (when (and (not (re-find #"\s" value))
                         (contains? #{"http" "https"} (:scheme parsed))
                         (seq (:host parsed)))
                value))
            (catch #?(:clj Exception :cljs :default) _
              nil)))))))

(defn has-preserve-scroll
  [interaction]
  (= (:action-type interaction) :navigate))

(defn set-preserve-scroll
  [interaction preserve-scroll]

  (assert (check-interaction interaction))
  (assert (boolean? preserve-scroll)
          "expected boolean for `preserve-scroll`")
  (assert (has-preserve-scroll interaction)
          "expected compatible interaction map with preserve-scroll")

  (assoc interaction :preserve-scroll preserve-scroll))

(defn has-url
  [interaction]
  (= (:action-type interaction) :open-url))

(defn set-url
  [interaction url]

  (assert (check-interaction interaction))
  (assert (string? url)
          "expected a string for `url`")
  (assert (has-url interaction)
          "expected compatible interaction map with url param")

  (assoc interaction :url url))

(defn has-overlay-opts
  [interaction]
  (#{:open-overlay :toggle-overlay} (:action-type interaction)))

(defn set-overlay-pos-type
  [interaction overlay-pos-type shape objects]

  (assert (check-interaction interaction))

  (assert (contains? overlay-positioning-types overlay-pos-type)
          "expected valid overlay positioning type")
  (assert (has-overlay-opts interaction)
          "expected compatible interaction map")

  (assoc interaction
         :overlay-pos-type overlay-pos-type
         :overlay-position (calc-overlay-pos-initial (:destination interaction)
                                                     shape
                                                     objects
                                                     overlay-pos-type)))
(defn toggle-overlay-pos-type
  [interaction overlay-pos-type shape objects]

  (assert (check-interaction interaction))
  (assert (contains? overlay-positioning-types overlay-pos-type)
          "expected valid overlay positioning type")
  (assert (has-overlay-opts interaction)
          "expected compatible interaction map")

  (let [new-pos-type (if (= (:overlay-pos-type interaction) overlay-pos-type)
                       :manual
                       overlay-pos-type)]
    (assoc interaction
           :overlay-pos-type new-pos-type
           :overlay-position (calc-overlay-pos-initial (:destination interaction)
                                                       shape
                                                       objects
                                                       new-pos-type))))
(defn set-overlay-position
  [interaction overlay-position]

  (assert (check-interaction interaction))
  (assert (gpt/point? overlay-position)
          "expected valid overlay position")
  (assert (has-overlay-opts interaction)
          "expected compatible interaction map")


  (assoc interaction
         :overlay-pos-type :manual
         :overlay-position overlay-position))

(defn set-close-click-outside
  [interaction close-click-outside]

  (assert (check-interaction interaction))
  (assert (boolean? close-click-outside)
          "expected boolean value for `close-click-outside`")
  (assert (has-overlay-opts interaction)
          "expected compatible interaction map")

  (assoc interaction :close-click-outside close-click-outside))

(defn set-background-overlay
  [interaction background-overlay]

  (assert (check-interaction interaction))
  (assert (boolean? background-overlay)
          "expected boolean value for `background-overlay`")
  (assert (has-overlay-opts interaction)
          "expected compatible interaction map")

  (assoc interaction :background-overlay background-overlay))

(defn set-position-relative-to
  [interaction position-relative-to]

  (assert (check-interaction interaction))
  (assert (or (nil? position-relative-to)
              (uuid? position-relative-to))
          "expected valid uuid for `position-relative-to`")
  (assert (has-overlay-opts interaction)
          "expected compatible interaction map")

  (assoc interaction :position-relative-to position-relative-to))

(defn- calc-overlay-pos-initial
  [destination shape objects overlay-pos-type]
  (if (and (= overlay-pos-type :manual) (some? destination))
    (let [dest-frame   (get objects destination)
          overlay-size (:selrect dest-frame)
          orig-frame   (if (= (:type shape) :frame)
                         shape
                         (get objects (:frame-id shape)))
          frame-size   (:selrect orig-frame)]
      (gpt/point (/ (- (:width frame-size) (:width overlay-size)) 2)
                 (/ (- (:height frame-size) (:height overlay-size)) 2)))
    (gpt/point 0 0)))

(defn calc-overlay-position
  [interaction         ; interaction data
   shape               ; Shape with the interaction
   objects             ; the objects tree
   relative-to-shape   ; the interaction position is realtive to this shape
   base-frame          ; the base frame of the current interaction
   dest-frame          ; the frame to display with this interaction
   frame-offset]       ; if this interaction starts in a frame opened
                       ; on another interaction, this is the position
                       ; of that frame
  (assert (check-interaction interaction))
  (assert (has-overlay-opts interaction)
          "expected compatible interaction map")

  (let [;; When the interactive item is inside a nested frame we need to add to the offset the position
        ;; of the parent-frame otherwise the position won't match
        shape-frame (cfh/get-frame objects shape)

        frame-offset (if (or (not= :manual (:overlay-pos-type interaction))
                             (nil? shape-frame)
                             (cfh/is-direct-child-of-root? shape-frame)
                             (cfh/root? shape-frame))
                       frame-offset
                       (gpt/add frame-offset (gpt/point shape-frame)))]

    (if (nil? dest-frame)
      [(gpt/point 0 0) [:top :left]]
      (let [;; Use the destination frame selrect (the visible frame box) to compute
            ;; the overlay position, not its full object bounds. Bounds include
            ;; padding for shadows, blur, strokes and overflowing children, which
            ;; would make centered/right/bottom positions off by half that padding
            ;; (the visible frame ends up shifted). The viewer reserves the bounds
            ;; size and re-aligns the selrect separately (see viewer/calculate-delta).
            overlay-size           (:selrect dest-frame)
            base-frame-size        (:selrect base-frame)
            relative-to-shape-size (:selrect relative-to-shape)
            relative-to-adjusted-to-base-frame {:x (- (:x relative-to-shape-size) (:x base-frame-size))
                                                :y (- (:y relative-to-shape-size) (:y base-frame-size))}
            relative-to-is-auto?   (and (nil? (:position-relative-to interaction)) (not= :manual (:overlay-pos-type interaction)))
            base-position          (if relative-to-is-auto?
                                     {:x 0 :y 0}
                                     {:x (+ (:x frame-offset)
                                            (:x relative-to-adjusted-to-base-frame))
                                      :y (+ (:y frame-offset)
                                            (:y relative-to-adjusted-to-base-frame))})
            overlay-position       (:overlay-position interaction)
            overlay-position       (if (= (:type relative-to-shape) :frame)
                                     overlay-position
                                     {:x (- (:x overlay-position) (:x relative-to-adjusted-to-base-frame))
                                      :y (- (:y overlay-position) (:y relative-to-adjusted-to-base-frame))})]

        (case (:overlay-pos-type interaction)
          :center
          [(gpt/point (+ (:x base-position) (/ (- (:width relative-to-shape-size) (:width overlay-size)) 2))
                      (+ (:y base-position) (/ (- (:height relative-to-shape-size) (:height overlay-size)) 2)))
           [:center :center]]

          :top-left
          [(gpt/point (:x base-position) (:y base-position))
           [:top :left]]

          :top-right
          [(gpt/point (+ (:x base-position) (- (:width relative-to-shape-size) (:width overlay-size)))
                      (:y base-position))
           [:top :right]]

          :top-center
          [(gpt/point (+ (:x base-position) (/ (- (:width relative-to-shape-size) (:width overlay-size)) 2))
                      (:y base-position))
           [:top :center]]

          :bottom-left
          [(gpt/point (:x base-position)
                      (+ (:y base-position) (- (:height relative-to-shape-size) (:height overlay-size))))
           [:bottom :left]]

          :bottom-right
          [(gpt/point (+ (:x base-position) (- (:width relative-to-shape-size) (:width overlay-size)))
                      (+ (:y base-position) (- (:height relative-to-shape-size) (:height overlay-size))))
           [:bottom :right]]

          :bottom-center
          [(gpt/point (+ (:x base-position) (/ (- (:width relative-to-shape-size) (:width overlay-size)) 2))
                      (+ (:y base-position) (- (:height relative-to-shape-size) (:height overlay-size))))
           [:bottom :center]]

          :manual
          [(gpt/point (+ (:x base-position) (:x overlay-position))
                      (+ (:y base-position) (:y overlay-position)))
           [:top :left]])))))

(defn has-animation?
  [interaction]
  (#{:navigate :open-overlay :close-overlay :toggle-overlay} (:action-type interaction)))

(defn allow-push?
  [action-type]
  ; Push animation is not allowed for overlay actions
  (= :navigate action-type))

(defn allow-smart-animate?
  [action-type]
  ; Smart animate needs an origin and a destination board to match their layers,
  ; so it is not allowed for overlay actions
  (contains? #{:navigate :animate-to} action-type))

(defn allowed-animation?
  [action-type animation-type]
  ; Some specific combinations are forbidden, but may occur if the action type
  ; is changed from a type that allows the animation to another one that doesn't.
  ; Currently the only cases are the overlay actions with push or smart animate,
  ; and the scroll, that only has smart animate.
  (case animation-type
    :push          (allow-push? action-type)
    :smart-animate (allow-smart-animate? action-type)
    (not= :animate-to action-type)))

(defn set-animation-type
  [interaction animation-type]

  (assert (check-interaction interaction))
  (assert (or (nil? animation-type)
              (contains? animation-types animation-type))
          "expected valid value for `animation-type`")
  (assert (has-animation? interaction)
          "expected interaction map compatible with animation")
  (assert (allowed-animation? (:action-type interaction) animation-type)
          "expected allowed animation type")

  (if (= (-> interaction :animation :animation-type) animation-type)
    interaction
    (if (nil? animation-type)
      (dissoc interaction :animation)
      (cond-> interaction
        :always
        (update :animation assoc :animation-type animation-type)

        (= animation-type :dissolve)
        (update :animation assoc
                :duration (get-in interaction [:animation :duration] 300)
                :easing (get-in interaction [:animation :easing] :linear))

        (= animation-type :slide)
        (update :animation assoc
                :duration (get-in interaction [:animation :duration] 300)
                :easing (get-in interaction [:animation :easing] :linear)
                :way (get-in interaction [:animation :way] :in)
                :direction (get-in interaction [:animation :direction] :right)
                :offset-effect (get-in interaction [:animation :offset-effect] false))

        (= animation-type :push)
        (update :animation assoc
                :duration (get-in interaction [:animation :duration] 300)
                :easing (get-in interaction [:animation :easing] :linear)
                :direction (get-in interaction [:animation :direction] :right))

        (= animation-type :smart-animate)
        (assoc :animation
               {:animation-type animation-type
                :duration (get-in interaction [:animation :duration] 300)
                :easing (get-in interaction [:animation :easing] :ease-out)})))))

(defn has-duration?
  [interaction]
  (#{:dissolve :slide :push :smart-animate} (-> interaction :animation :animation-type)))

(defn set-duration
  [interaction duration]

  (assert (check-interaction interaction))
  (assert (sm/check-safe-int duration))
  (assert (has-duration? interaction)
          "expected compatible interaction map")

  (update interaction :animation assoc :duration duration))

(defn has-easing?
  [interaction]
  (#{:dissolve :slide :push :smart-animate} (-> interaction :animation :animation-type)))

(defn set-easing
  [interaction easing]

  (assert (check-interaction interaction))
  (assert (contains? easing-types easing)
          "expected valid easing")
  (assert (has-easing? interaction)
          "expected compatible interaction map")

  (update interaction :animation assoc :easing easing))

(defn has-way?
  [interaction]
  ; Way is ignored in slide animations of overlay actions
  (and (= (:action-type interaction) :navigate)
       (= (-> interaction :animation :animation-type) :slide)))

(defn set-way
  [interaction way]

  (assert (check-interaction interaction))
  (assert (contains? way-types way)
          "expected valid way")
  (assert (has-way? interaction)
          "expected compatible interaction map")

  (update interaction :animation assoc :way way))

(defn has-direction?
  [interaction]
  (#{:slide :push} (-> interaction :animation :animation-type)))

(defn set-direction
  [interaction direction]

  (assert (check-interaction interaction))
  (assert (contains? direction-types direction)
          "expected valid direction")

  (assert (has-direction? interaction)
          "expected compatible interaction map")

  (update interaction :animation assoc :direction direction))

(defn invert-direction
  [animation]
  (assert (or (nil? animation)
              (check-animation! animation))
          "expected valid animation map")

  (case (:direction animation)
    :right
    (assoc animation :direction :left)
    :left
    (assoc animation :direction :right)
    :up
    (assoc animation :direction :down)
    :down
    (assoc animation :direction :up)

    animation))

(defn has-offset-effect?
  [interaction]
  ;; Offset-effect is ignored in slide animations of overlay actions
  (and (= (:action-type interaction) :navigate)
       (= (-> interaction :animation :animation-type) :slide)))

(defn set-offset-effect
  [interaction offset-effect]

  (assert (check-interaction interaction))
  (assert (boolean? offset-effect)
          "expected valid boolean for `offset-effect`")
  (assert (has-offset-effect? interaction)
          "expected compatible interaction map")

  (update interaction :animation assoc :offset-effect offset-effect))

(defn dest-to?
  "Check if the interaction has the given frame as destination."
  [interaction frame-id]
  (and (has-destination interaction)
       (= (:destination interaction) frame-id)))

(defn navs-to?
  "Check if the interaction is a navigation to the given frame."
  [interaction frame-id]
  (and (= (:action-type interaction) :navigate)
       (= (:destination interaction) frame-id)))

;; -- Helpers for interactions

(defn add-interaction
  [interactions interaction]
  (conj (or interactions []) interaction))

(defn remove-interaction
  "Interactions without the one at `index`; unchanged when `index` addresses none."
  [interactions index]
  (let [interactions (or interactions [])]
    (if (and (int? index) (< -1 index (count interactions)))
      (into (subvec interactions 0 index)
            (subvec interactions (inc index)))
      interactions)))

(defn update-interaction
  "Interactions with `update-fn` applied at `index`; unchanged when `index`
  addresses none."
  [interactions index update-fn]
  (if (and (int? index) (< -1 index (count interactions)))
    (update interactions index update-fn)
    interactions))

(defn remap-interactions
  "Update all interactions whose destination points to a shape in the
  map to the new id. And remove the ones whose destination does not exist
  in the map nor in the objects tree."
  [interactions ids-map objects]
  (when (some? interactions)
    (let [xform (comp (filter (fn [interaction]
                                (let [destination (:destination interaction)]
                                  (or (nil? destination)
                                      (contains? ids-map destination)
                                      (contains? objects destination)))))
                      (map (fn [interaction]
                             (d/update-when interaction :destination #(get ids-map % %)))))]
      (into [] xform interactions))))

(defn remove-interactions
  "Remove all interactions that the fn returns true."
  [f interactions]
  (-> (d/removev f interactions)
      not-empty))

(defn actionable?
  "Check if there is any interaction that is clickable by the user"
  [interactions]
  (some #(= (:event-type %) :click) interactions))

(defn flow-origin?
  "Check if there is any interaction that is the start or the continuation of a flow"
  [interactions]
  (some #(and (#{:navigate :open-overlay :toggle-overlay :close-overlay} (:action-type %))
              (some? (:destination %)))
        interactions))

(defn flow-to?
  "Check if there is any interaction that flows into the given frame"
  [interactions frame-id]
  (some #(and (#{:navigate :open-overlay :toggle-overlay :close-overlay} (:action-type %))
              (= (:destination %) frame-id))
        interactions))
