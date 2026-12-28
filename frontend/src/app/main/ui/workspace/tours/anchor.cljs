;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.tours.anchor
  "Where the card of a guided tour stands. The first half is pure geometry
  over rects in window coordinates; the second half measures those rects
  while a tour runs."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.geom.rect :as grc]
   [app.common.math :as mth]
   [app.main.data.helpers :as dsh]
   [app.main.data.tours :as dt]
   [app.main.store :as st]
   [app.main.ui.workspace.viewport.viewport-ref :as uwvv]
   [app.util.dom :as dom]
   [app.util.timers :as ts]
   [rumext.v2 :as mf]))

;; --- Pure geometry

(def ^:const window-margin
  "Least distance between the card and the window edges"
  12)

(def ^:const canvas-margin
  "Distance to the canvas edges of a card with no anchor in sight; it
  clears the rulers"
  32)

(def ^:const anchor-gap
  "Distance between the card and what it stands beside; the connector is
  drawn in it"
  28)

(def ^:const connector-limit
  "Longest line from the card to its anchor. Beyond it the line crosses the
  reader's work, and the ring alone says where to look"
  140)

(def ^:private ^:const settle-ms
  "How long the view must rest before the card moves to its place"
  130)

(def ^:private ^:const settle-frames
  "Frames the view must rest too: on a busy machine one frame can outlast
  `settle-ms` in the middle of a camera movement"
  3)

(def ^:const ring-padding
  "Space between the anchor and the ring around it"
  6)

(def ^:private ^:const connector-inset
  "Keeps the connector away from the rounded corners of the card"
  20)

(def ^:private side-order
  {:left   [:left :right :bottom :top]
   :right  [:right :left :bottom :top]
   :top    [:top :bottom :right :left]
   :bottom [:bottom :top :right :left]})

(defn- get-overlap-area
  [a b]
  (* (mth/max 0 (- (mth/min (:x2 a) (:x2 b)) (mth/max (:x1 a) (:x1 b))))
     (mth/max 0 (- (mth/min (:y2 a) (:y2 b)) (mth/max (:y1 a) (:y1 b))))))

(defn intersect-rects
  "Shared area of two rects, or nil when they share none"
  [a b]
  (when (pos? (get-overlap-area a b))
    (grc/clip-rect a b)))

(defn pad-rect
  [rect padding]
  (grc/make-rect (- (:x rect) padding)
                 (- (:y rect) padding)
                 (+ (:width rect) (* 2 padding))
                 (+ (:height rect) (* 2 padding))))

(defn canvas-rect->window
  "Moves a rect from canvas to window coordinates. `vbox` is the visible
  part of the canvas and `canvas` the window rect that shows it, fitted and
  centred as an SVG view box is"
  [rect vbox canvas]
  (let [zoom     (mth/min (/ (:width canvas) (:width vbox))
                          (/ (:height canvas) (:height vbox)))
        offset-x (+ (:x canvas) (/ (- (:width canvas) (* zoom (:width vbox))) 2))
        offset-y (+ (:y canvas) (/ (- (:height canvas) (* zoom (:height vbox))) 2))]
    (grc/make-rect (+ offset-x (* zoom (- (:x rect) (:x vbox))))
                   (+ offset-y (* zoom (- (:y rect) (:y vbox))))
                   (* zoom (:width rect))
                   (* zoom (:height rect)))))

(defn- clamp-axis
  "A card larger than the window keeps its start in view"
  [value size limit]
  (mth/clamp value window-margin (mth/max window-margin (- limit size window-margin))))

(defn clamp-position
  "Nearest position to `x`,`y` with the whole card inside the window"
  [x y card window]
  {:x (mth/round (clamp-axis x (:width card) (:width window)))
   :y (mth/round (clamp-axis y (:height card) (:height window)))})

(defn center-card
  [{:keys [card canvas window]}]
  (clamp-position (+ (:x canvas) (/ (- (:width canvas) (:width card)) 2))
                  (+ (:y canvas) (/ (- (:height canvas) (:height card)) 2))
                  card
                  window))

(defn corner-card
  "Bottom left of the canvas: the place of a card whose anchor is not in
  sight, or has no free side"
  [{:keys [card canvas window]}]
  (clamp-position (+ (:x1 canvas) canvas-margin)
                  (- (:y2 canvas) canvas-margin (:height card))
                  card
                  window))

(defn get-host
  "The rect the card must stay beside, which holds the anchor: the modal
  the anchor lives in, or the anchor stretched to the canvas when it lives
  in a side panel, so that the card does not cover the rest of the panel"
  [anchor canvas modal]
  (cond
    (some? modal)
    modal

    (>= (:x1 anchor) (:x2 canvas))
    (grc/corners->rect (:x2 canvas) (:y1 anchor) (:x2 anchor) (:y2 anchor))

    (<= (:x2 anchor) (:x1 canvas))
    (grc/corners->rect (:x1 anchor) (:y1 anchor) (:x1 canvas) (:y2 anchor))

    :else
    anchor))

(defn below-card
  "Under `:work`, all that the reader made, or as low as the canvas allows"
  [{:keys [card canvas window work]}]
  (clamp-position (+ (:x canvas) (/ (- (:width canvas) (:width card)) 2))
                  (mth/min (+ (:y2 work) anchor-gap)
                           (- (:y2 canvas) window-margin (:height card)))
                  card
                  window))

(defn split-boards
  "Splits the rects of a scene into its `:shapes` and the `:boards` that
  hold some of them. The card stands off a board when its side has room for
  that; if not, it covers the empty parts of the board before a shape"
  [rects]
  (let [board? (fn [rect]
                 (some #(and (not (identical? rect %))
                             (grc/contains-rect? rect %))
                       rects))]
    {:shapes (into [] (remove board?) rects)
     :boards (filterv board? rects)}))

(defn- horizontal-side?
  [side]
  (or (= side :left) (= side :right)))

(defn- get-beside
  "Start of the card on the main axis of `side` when it stands beside `rect`"
  [side rect card]
  (case side
    :left   (- (:x1 rect) anchor-gap (:width card))
    :right  (+ (:x2 rect) anchor-gap)
    :top    (- (:y1 rect) anchor-gap (:height card))
    :bottom (+ (:y2 rect) anchor-gap)))

(defn- get-farthest
  [side a b]
  (if (or (= side :left) (= side :top))
    (mth/min a b)
    (mth/max a b)))

(defn- get-aligned
  "Start of the card on the cross axis of `side`"
  [side {:keys [anchor card align]}]
  (cond
    (not (horizontal-side? side)) (- (+ (:x anchor) (/ (:width anchor) 2))
                                     (/ (:width card) 2))
    (= align :start)              (:y2 anchor)
    (= align :end)                (- (:y1 anchor) (:height card))
    :else                         (- (+ (:y anchor) (/ (:height anchor) 2))
                                     (/ (:height card) 2))))

(defn- get-side-offsets
  "Positions to try at one side, as [main cross]: aligned with the anchor,
  slid along the side to clear an obstacle, and pushed past it"
  [side {:keys [host card obstacles boards] :as params}]
  (let [obstacles  (into (vec obstacles) boards)
        horizontal (horizontal-side? side)
        main       (get-beside side host card)
        aligned    (get-aligned side params)
        before     (if horizontal :top :left)
        after      (if horizontal :bottom :right)]
    (-> [[main aligned]]
        (into (mapcat (fn [obstacle]
                        [[main (get-beside before obstacle card)]
                         [main (get-beside after obstacle card)]]))
              obstacles)
        (into (map (fn [obstacle]
                     [(get-farthest side main (get-beside side obstacle card)) aligned]))
              obstacles))))

(defn- get-card-rect
  [{:keys [x y]} card]
  (grc/make-rect x y (:width card) (:height card)))

(defn- get-covered-area
  [rect others]
  (reduce (fn [area other]
            (+ area (get-overlap-area rect other)))
          0
          others))

(defn- get-cost
  "Area that the card covers of what the reader needs: the panels around the
  canvas, and the obstacles. Rounded positions leave a sliver, not counted"
  [rect {:keys [canvas obstacles]}]
  (let [outside (- (* (:width rect) (:height rect))
                   (get-overlap-area rect canvas))
        cost    (+ outside (get-covered-area rect obstacles))]
    (if (< cost 1) 0 cost)))

(defn- get-shift
  [a b]
  (+ (mth/abs (- (:x a) (:x b)))
     (mth/abs (- (:y a) (:y b)))))

(defn- get-candidate
  "A place for the card, or nil when it is on the anchor. `:rank` orders the
  places: by what they cover, then by side, then by how much they cover of
  the boards, then by the distance `shift` to the wanted place"
  [{:keys [anchor card boards] :as params} position side order shift]
  (let [rect (get-card-rect position card)]
    (when (< (get-overlap-area rect anchor) 1)
      (let [cost (get-cost rect params)]
        {:x (:x position)
         :y (:y position)
         :side side
         :cost cost
         :rank [cost order (get-covered-area rect boards) shift]}))))

(defn- get-side-candidates
  "Places at one side of the host, without those that leave the window"
  [{:keys [card window] :as params} side order]
  (let [horizontal  (horizontal-side? side)
        size        (if horizontal (:width card) (:height card))
        limit       (if horizontal (:width window) (:height window))
        to-position (fn [[main cross]]
                      (if horizontal
                        (clamp-position main cross card window)
                        (clamp-position cross main card window)))
        offsets     (get-side-offsets side params)
        wanted      (to-position (first offsets))]
    (keep (fn [[main :as offset]]
            (when (and (>= main window-margin)
                       (<= (+ main size) (- limit window-margin)))
              (let [position (to-position offset)]
                (get-candidate params position side order (get-shift position wanted)))))
          offsets)))

(defn- get-corner-candidates
  "The corners of the canvas, for an anchor with no free side"
  [{:keys [anchor card canvas window] :as params} order]
  (let [start-x (+ (:x1 canvas) canvas-margin)
        end-x   (- (:x2 canvas) canvas-margin (:width card))
        start-y (+ (:y1 canvas) canvas-margin)
        end-y   (- (:y2 canvas) canvas-margin (:height card))]
    (keep (fn [[x y]]
            (let [position (clamp-position x y card window)]
              (get-candidate params position nil order (get-shift position anchor))))
          [[start-x end-y] [end-x end-y] [start-x start-y] [end-x start-y]])))

(defn- get-best
  "The candidate of lowest `:rank`; the first one wins a tie"
  [candidates]
  (reduce (fn [best candidate]
            (if (or (nil? best)
                    (neg? (compare (:rank candidate) (:rank best))))
              candidate
              best))
          nil
          candidates))

(defn place-card
  "Position of the card beside its anchor: at the preferred side, or at the
  first one that covers nothing the reader needs, or in a corner of the
  canvas, with a nil `:side`. It never leaves the window, and covers the
  anchor only when the anchor leaves no place at all.

  `:anchor`, `:host`, `:canvas`, `:window`, and each of `:obstacles` and
  `:boards` are rects in window coordinates, and `:card` holds a `:width`
  and `:height`. `:align` says how the card stands at the left or the right
  of the anchor: `:center`, below it with `:start`, above it with `:end`"
  [{:keys [placement] :as params}]
  (let [sides      (get side-order placement (:left side-order))
        candidates (concat (mapcat (fn [[order side]]
                                     (get-side-candidates params side order))
                                   (d/enumerate sides))
                           (get-corner-candidates params (count sides)))
        best       (get-best candidates)]
    (if (some? best)
      (dissoc best :rank)
      (corner-card params))))

(defn- get-dialog-geometry
  "The geometry as it counts while a dialog is open. Its backdrop puts the
  rest of the window out of reach, so the card may stand on any part of it,
  and only the dialog is in the way"
  [{:keys [dialog window in-modal] :as geometry}]
  (cond-> (assoc geometry :canvas window :obstacles [dialog] :boards [])
    (not in-modal)
    (dissoc :anchor)))

(defn- clear-dialog
  "Nearest place to `position` that leaves the dialog uncovered. With no room
  at any side, one of the corners of the window covers the least of it"
  [{:keys [x y] :as position} {:keys [anchor dialog card window] :as params}]
  (let [end-x    (- (:width window) (:width card))
        end-y    (- (:height window) (:height card))
        to-place (fn [[x y]]
                   (let [place     (clamp-position x y card window)
                         rect      (get-card-rect place card)
                         cost      (get-cost rect params)
                         on-anchor (and (some? anchor)
                                        (>= (get-overlap-area rect anchor) 1))]
                     (assoc place
                            :cost cost
                            :rank [(if on-anchor 1 0) cost (get-shift place position)])))]
    (-> (map to-place [[x y]
                       [(get-beside :left dialog card) y]
                       [(get-beside :right dialog card) y]
                       [x (get-beside :top dialog card)]
                       [x (get-beside :bottom dialog card)]
                       [0 0]
                       [end-x 0]
                       [0 end-y]
                       [end-x end-y]])
        (get-best)
        (dissoc :rank))))

(defn- get-clear-corner
  "The corner of the canvas that covers the least of the `:obstacles`, the
  usual one before the others"
  [{:keys [card canvas window] :as params}]
  (let [start   (corner-card params)
        end-x   (- (:x2 canvas) canvas-margin (:width card))
        start-y (+ (:y1 canvas) canvas-margin)
        places  [start
                 (clamp-position end-x (:y start) card window)
                 (clamp-position end-x start-y card window)
                 (clamp-position (:x start) start-y card window)]]
    (-> (map (fn [place]
               (let [cost (get-cost (get-card-rect place card) params)]
                 (assoc place :cost cost :rank [cost])))
             places)
        (get-best)
        (dissoc :rank))))

(defn- get-usual-position
  "Under the finished work, beside the anchor, in the corner while the anchor
  of the step is not in sight, or centred when the step has none"
  [geometry]
  (cond
    (some? (:work geometry))   (below-card geometry)
    (some? (:anchor geometry)) (place-card geometry)
    (:has-anchor geometry)     (get-clear-corner geometry)
    :else                      (center-card geometry)))

(defn get-position
  "Position of the card for a measured geometry: its usual one, or the
  nearest that does not cover the open `:dialog`"
  [{:keys [dialog in-modal] :as geometry}]
  (if (some? dialog)
    (let [params (get-dialog-geometry geometry)]
      (-> (get-usual-position (if in-modal params geometry))
          (clear-dialog params)))
    (get-usual-position geometry)))

(defn fits?
  "True when a card that grew or shrank in `position` can stay there"
  [position geometry]
  (let [{:keys [anchor card window] :as geometry}
        (cond-> geometry
          (some? (:dialog geometry))
          (get-dialog-geometry))

        {:keys [x y]} (clamp-position (:x position) (:y position) card window)
        rect          (get-card-rect position card)]
    (and (= x (:x position))
         (= y (:y position))
         (<= (get-cost rect geometry) (d/nilv (:cost position) 0))
         (or (nil? anchor)
             (< (get-overlap-area rect anchor) 1)))))

(defn- get-line
  [card anchor]
  (let [gap-x   (mth/max (- (:x1 anchor) (:x2 card))
                         (- (:x1 card) (:x2 anchor)))
        gap-y   (mth/max (- (:y1 anchor) (:y2 card))
                         (- (:y1 card) (:y2 anchor)))]
    (cond
      (and (<= gap-x 0) (<= gap-y 0))
      nil

      (>= gap-x gap-y)
      (let [forward (>= (:x1 anchor) (:x2 card))
            y       (mth/clamp (+ (:y anchor) (/ (:height anchor) 2))
                               (+ (:y1 card) connector-inset)
                               (- (:y2 card) connector-inset))]
        {:x1 (if forward (:x2 card) (:x1 card))
         :y1 y
         :x2 (if forward (:x1 anchor) (:x2 anchor))
         :y2 (mth/clamp y (:y1 anchor) (:y2 anchor))})

      :else
      (let [forward (>= (:y1 anchor) (:y2 card))
            x       (mth/clamp (+ (:x anchor) (/ (:width anchor) 2))
                               (+ (:x1 card) connector-inset)
                               (- (:x2 card) connector-inset))]
        {:x1 x
         :y1 (if forward (:y2 card) (:y1 card))
         :x2 (mth/clamp x (:x1 anchor) (:x2 anchor))
         :y2 (if forward (:y1 anchor) (:y2 anchor))}))))

(defn get-connector
  "Ends of the line from the card to its anchor, or nil when they overlap or
  stand more than `connector-limit` apart"
  [card anchor]
  (when-let [{:keys [x1 y1 x2 y2] :as line} (get-line card anchor)]
    (when (<= (mth/hypot (- x2 x1) (- y2 y1)) connector-limit)
      line)))

(defn- near?
  [a b]
  (< (mth/abs (- a b)) 0.5))

(defn- near-rects?
  [a b]
  (or (identical? a b)
      (and (some? a)
           (some? b)
           (near? (:x a) (:x b))
           (near? (:y a) (:y b))
           (near? (:width a) (:width b))
           (near? (:height a) (:height b)))))

(defn- all-near-rects?
  [as bs]
  (and (= (count as) (count bs))
       (every? true? (map near-rects? as bs))))

(defn same-view?
  "True when nothing around the card moved or grew by half a pixel"
  [a b]
  (and (some? a)
       (some? b)
       (= (:step-key a) (:step-key b))
       (= (:in-modal a) (:in-modal b))
       (near-rects? (:dialog a) (:dialog b))
       (near-rects? (:anchor a) (:anchor b))
       (near-rects? (:host a) (:host b))
       (near-rects? (:work a) (:work b))
       (near-rects? (:canvas a) (:canvas b))
       (near-rects? (:window a) (:window b))
       (all-near-rects? (:obstacles a) (:obstacles b))
       (all-near-rects? (:boards a) (:boards b))))

(defn same-geometry?
  [a b]
  (and (same-view? a b)
       (near-rects? (:card a) (:card b))
       (= (:still a) (:still b))
       (= (:position a) (:position b))))

;; --- Measuring

(defn reduced-motion?
  []
  (.-matches ^js (.matchMedia js/window "(prefers-reduced-motion: reduce)")))

(defn- get-rect
  [^js node]
  (let [brect (.getBoundingClientRect node)]
    (grc/make-rect (.-left brect) (.-top brect) (.-width brect) (.-height brect))))

(defn- rendered?
  [^js node]
  (and (.-isConnected node)
       (let [brect (.getBoundingClientRect node)]
         (and (pos? (.-width brect))
              (pos? (.-height brect))))))

(defn get-element-name
  "The `data-tour` of the element that `anchor` names. `:file` is the key of
  a place, whose card the dashboard marks with the id of its file"
  [{:keys [element file]} places]
  (or element
      (when-let [file-id (dm/get-in places [file :file-id])]
        (dt/get-file-mark file-id))))

(defn- find-element
  [name]
  (->> (dom/query-all (dm/str "[data-tour=\"" name "\"]"))
       (array-seq)
       (d/seek rendered?)))

(defn- find-scroller
  "Nearest ancestor that scrolls its content vertically"
  [^js node]
  (loop [^js parent (.-parentElement node)]
    (when (some? parent)
      (let [^js styles (when (> (.-scrollHeight parent) (inc (.-clientHeight parent)))
                         (dom/get-computed-styles parent))]
        (if (and (some? styles)
                 (contains? #{"auto" "scroll"} (.-overflowY styles)))
          parent
          (recur (.-parentElement parent)))))))

(defn- reveal-in-scroller
  "Scrolls only the panel. The native `scrollIntoView` also moves the
  ancestors that hide their overflow, which displaces the workspace"
  [^js scroller node-rect scroller-rect]
  (when (or (< (:y1 node-rect) (:y1 scroller-rect))
            (> (:y2 node-rect) (:y2 scroller-rect)))
    (let [free (mth/max 0 (- (:height scroller-rect) (:height node-rect)))]
      (.scrollBy scroller #js {:top (- (:y1 node-rect) (:y1 scroller-rect) (/ free 3))
                               :behavior "instant"}))))

(defn- get-overlays
  "What may float over the workspace, in painting order: the contents of the
  modal container, and what React Aria (`data-rac`) mounts in the body. It
  walks the few children of the body, not the whole document"
  []
  (into []
        (comp (mapcat (fn [^js node]
                        (cond
                          (= (.-id node) "portal-container-modal")
                          (array-seq (dom/query-all node ":scope > * > *"))

                          (.hasAttribute node "data-rac")
                          [node])))
              (filter rendered?))
        (array-seq (.-children ^js (dom/get-body)))))

(defn- fills-window?
  "Allows for the fractions of a pixel that a zoomed page measures"
  [rect window]
  (and (> (:width rect) (dec (:width window)))
       (> (:height rect) (dec (:height window)))))

(defn- get-box-rect
  "Visible part of the dialog box that a backdrop holds"
  [^js backdrop window]
  (or (some-> (into []
                    (comp (filter rendered?)
                          (map get-rect))
                    (array-seq (.-children backdrop)))
              (grc/join-rects)
              (intersect-rects window))
      window))

(defn- measure-modals
  "The rects of the `:floating` modals, such as the colour picker or a token
  form, and the topmost `:dialog` with a backdrop, as `{:rect :node}`. A
  backdrop is what fills the window"
  [window]
  (let [body (dom/get-body)]
    (reduce (fn [modals ^js node]
              (let [rect (get-rect node)]
                (cond
                  (fills-window? rect window)
                  (assoc modals :dialog {:rect (get-box-rect node window) :node node})

                  ;; A popover of React Aria, not a modal
                  (identical? body (.-parentElement node))
                  modals

                  :else
                  (update modals :floating conj rect))))
            {:floating []}
            (get-overlays))))

(defn- find-toolbar
  "Box of the top toolbar, around its list of tools"
  []
  (when-let [^js options (dom/query "[data-testid=\"toolbar-options\"]")]
    (.-parentElement options)))

(defn- get-vbox
  "View box as the viewport last painted it"
  [^js viewport]
  (let [vbox (.. viewport -viewBox -baseVal)]
    (when (and (some? vbox) (pos? (.-width vbox)) (pos? (.-height vbox)))
      (grc/make-rect (.-x vbox) (.-y vbox) (.-width vbox) (.-height vbox)))))

(defn- measure-element
  "Visible part of the element, as `{:rect :node}`, or nil"
  [name window tracker]
  (let [previous (:node @tracker)
        node     (if (and (some? previous) (rendered? previous))
                   previous
                   (find-element name))]
    (vswap! tracker assoc :node node)
    (when (some? node)
      (let [scroller      (find-scroller node)
            scroller-rect (some-> scroller (get-rect))]
        (when-not (:revealed @tracker)
          (vswap! tracker assoc :revealed true)
          (when (some? scroller)
            (reveal-in-scroller scroller (get-rect node) scroller-rect)))
        (when-let [rect (cond-> (intersect-rects (get-rect node) window)
                          (some? scroller-rect)
                          (some-> (intersect-rects scroller-rect)))]
          {:rect rect :node node})))))

(defn- get-scene
  "Rects on the canvas of the shapes the tour names, which the step may ask
  the reader to select or to compare, computed again only when the page
  changes"
  [objects roles tracker]
  (let [{prev-objects :objects scene :scene} @tracker]
    (if (identical? prev-objects objects)
      scene
      (let [rects (into []
                        (comp (keep (d/getf objects))
                              (keep :selrect))
                        (vals roles))
            scene (assoc (split-boards rects) :work (grc/join-rects rects))]
        (vswap! tracker assoc :objects objects :scene scene)
        scene))))

(defn- measure
  [^js card-node {:keys [anchor placement align clear] :as step} finished roles step-key tracker]
  (let [state       @st/state
        window      (grc/make-rect 0 0 (.-innerWidth js/window) (.-innerHeight js/window))
        viewport    @uwvv/viewport-ref
        vbox        (some-> viewport (get-vbox))
        vport       (some-> viewport (get-rect))
        canvas      (or (some-> vport (intersect-rects window)) window)
        objects     (dsh/lookup-page-objects state)
        to-window   (fn [rect]
                      (when (and (some? rect) (some? vbox))
                        (-> (canvas-rect->window rect vbox vport)
                            (intersect-rects canvas))))

        element     (when-let [name (get-element-name anchor (dm/get-in state [:tour :places]))]
                      (measure-element name window tracker))

        rect        (if (some? element)
                      (:rect element)
                      (when-let [shape (get objects (get roles (:shape anchor)))]
                        (to-window (or (grc/points->rect (:points shape))
                                       (:selrect shape)))))

        {:keys [floating dialog]} (measure-modals window)

        toolbar     (find-toolbar)

        ;; Under an open dialog, a floating modal is behind the backdrop
        in-modal    (and (some? element)
                         (dom/is-child? (if (some? dialog)
                                          (:node dialog)
                                          (dom/get-element "portal-container-modal"))
                                        (:node element)))

        ;; The floating box that holds the anchor
        holder      (cond
                      (and in-modal (some? dialog))
                      (:rect dialog)

                      in-modal
                      (d/seek #(some? (intersect-rects rect %)) floating)

                      (and (some? element)
                           (dom/is-child? toolbar (:node element)))
                      (get-rect toolbar))

        scene       (get-scene objects roles tracker)

        ;; What the step needs in sight goes before the rest of the scene
        clear-rects (into []
                          (comp (keep #(get objects (get roles %)))
                                (keep :selrect)
                                (keep to-window))
                          clear)
        scene       (cond-> scene
                      (seq clear)
                      (assoc :shapes []
                             :boards (into (:shapes scene) (:boards scene))))

        ;; The anchor is one of the shapes
        not-anchor? #(not (and (some? rect) (grc/contains-rect? % rect)))]

    {:step-key   step-key
     ;; The step is about to move the camera until its `:enter` events run
     :entering   (and (some? step)
                      (not (dm/get-in state [:tour :entered])))
     :placement  placement
     :align      align
     :has-anchor (some? anchor)
     :work       (when finished
                   (some-> (:work scene) (to-window)))
     :window     window
     :canvas     canvas
     :card       (grc/make-rect 0 0 (.-offsetWidth card-node) (.-offsetHeight card-node))
     :anchor     rect
     :host       (when (some? rect)
                   (get-host rect canvas holder))
     :in-modal   in-modal
     :dialog     (:rect dialog)
     :obstacles  (if (some? rect)
                   (-> floating
                       (cond-> (some? toolbar) (conj (get-rect toolbar)))
                       (into (comp (keep to-window)
                                   (filter not-anchor?))
                             (:shapes scene))
                       (into (filter not-anchor?) clear-rects))
                   (not-empty clear-rects))
     :boards     (when (some? rect)
                   (into [] (keep to-window) (:boards scene)))}))

(defn- settle
  "Adds the `:position` of the card to a measured geometry. The card waits
  where it is while the view moves, and goes to its place once the view
  rests (`:still`). When only the card grows, it stays if it can: the button
  under the pointer must not move away"
  [geometry placed-ref tracker]
  (let [now   (.now js/performance)
        moved (or (:entering geometry)
                  (not (same-view? (:view @tracker) geometry)))]
    (if moved
      (vswap! tracker assoc :view geometry :moved-at now :frames 0 :displaced true)
      (vswap! tracker update :frames inc))
    (let [placed   (mf/ref-val placed-ref)
          still    (and (>= (- now (:moved-at @tracker)) settle-ms)
                        (>= (:frames @tracker) settle-frames))
          position (if (or (not still)
                           (and (some? placed)
                                (not (:displaced @tracker))
                                (fits? placed geometry)))
                     placed
                     (get-position geometry))]
      (when still
        (vswap! tracker assoc :displaced false))
      (mf/set-ref-val! placed-ref position)
      (assoc geometry :still still :position position))))

(defn use-geometry
  "Measures, once per frame, the card in `card-ref` and what is around it,
  and returns the last geometry that differs from the one before by half a
  pixel. Its `:position` is nil until the view rests for the first time.

  `step` is the running step, or nil. With `finished` the card stands under
  the work in `roles`. `step-key` names what the card shows"
  [card-ref step finished roles step-key]
  (let [geometry*  (mf/use-state nil)
        placed-ref (mf/use-ref nil)]
    (mf/with-layout-effect [step finished roles step-key]
      (let [tracker (volatile! {})
            current (volatile! nil)
            frame   (volatile! nil)
            track   (fn track []
                      (when-let [node (mf/ref-val card-ref)]
                        (let [geometry (-> (measure node step finished roles step-key tracker)
                                           (settle placed-ref tracker))]
                          (when-not (same-geometry? @current geometry)
                            (vreset! current geometry)
                            (reset! geometry* geometry))))
                      (vreset! frame (ts/raf track)))]
        (track)
        #(ts/cancel-af! @frame)))

    (deref geometry*)))
