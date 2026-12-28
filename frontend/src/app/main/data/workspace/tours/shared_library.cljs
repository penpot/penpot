;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.tours.shared-library
  "The tour \"One button, two files\": a kit publishes a button, a design uses
  it, and a change in the kit reaches the design.

  The practice file is the kit. The design is the place `:design`, which the
  engine makes. The copies of the button are found by their `:shape-ref`,
  because the reader may make the component and place it in many ways."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.math :as mth]
   [app.common.time :as ct]
   [app.common.types.component :as ctk]
   [app.common.types.shape :as cts]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.common :as dcm]
   [app.main.data.helpers :as dsh]
   [app.main.data.modal :as modal]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.colors :as dc]
   [app.main.data.workspace.layout :as dwly]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.tours.camera :as camera]
   [app.main.data.workspace.tours.world :as tw]
   [app.main.repo :as rp]
   [app.util.i18n :refer [tr]]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]))

;; --- Scene

(def ^:private ink "#1f2937")
(def ^:private muted "#667085")
(def ^:private line "#d0d5dd")
(def ^:private white "#ffffff")
(def ^:private paper "#faf3e7")
(def ^:private mint "#e3f1ef")
(def ^:private teal "#14746f")
(def ^:private coral "#d1495b")

(def ^:private button-width 240)
(def ^:private button-height 56)

(def ^:private screen-width 320)
(def ^:private screen-height 568)

(defn- make-fills
  [color]
  [{:fill-color color :fill-opacity 1}])

(defn- make-corners
  [radius]
  {:r1 radius :r2 radius :r3 radius :r4 radius})

(defn- make-decoration
  "A shape the reader cannot pick: a click goes to what lies under it."
  [type attrs]
  (cts/setup-shape (merge {:type type :blocked true} attrs)))

(defn- make-box
  [color radius attrs]
  (make-decoration :rect (merge {:fills (make-fills color)}
                                (make-corners radius)
                                attrs)))

(defn- make-text
  [text attrs {:keys [color size bold align]}]
  (-> (make-decoration :text (merge {:name text :grow-type :fixed} attrs))
      (assoc :content (txt/change-text nil text
                                       {:fills (make-fills color)
                                        :font-size size
                                        :font-weight (if bold "700" "400")
                                        :font-variant-id (if bold "bold" "regular")
                                        :text-align (d/nilv align "left")}))))

(defn- make-board
  [attrs]
  (cts/setup-shape (merge {:type :frame :fills (make-fills white)} attrs)))

(defn- put-in-board
  "The board, then `shapes`, with the ones that hang from the root moved in."
  [board shapes]
  (let [id (:id board)]
    (into [board]
          (map (fn [shape]
                 (cond-> shape
                   (= uuid/zero (:parent-id shape))
                   (assoc :parent-id id :frame-id id))))
          shapes)))

(defn- make-bike
  "A bicycle in a box of 128 by 80, times `scale`, with its corner at `x`,
  `y`."
  [x y scale color]
  (let [bike   (tr "tours.shared-library.scene.bike")
        point  (fn [[px py]]
                 {:x (+ x (* px scale)) :y (+ y (* py scale))})
        stroke {:stroke-style :solid
                :stroke-alignment :center
                :stroke-color color
                :stroke-opacity 1
                :stroke-width (* 4 scale)}
        wheel  (fn [left]
                 (let [{:keys [x y]} (point [left 34])]
                   (make-decoration :circle {:name bike
                                             :x x :y y
                                             :width (* 44 scale) :height (* 44 scale)
                                             :fills []
                                             :strokes [stroke]})))
        lines  [;; Frame
                [[24 56] [46 26] [90 26] [60 56] [24 56]]
                [[42 14] [60 56]]
                ;; Saddle
                [[33 14] [52 14]]
                ;; Fork and handlebar
                [[104 56] [86 12] [98 9]]]]
    [(wheel 2)
     (wheel 82)
     (make-decoration :path {:name bike
                             :fills []
                             :strokes [stroke]
                             :content (into []
                                            (mapcat (fn [[start & others]]
                                                      (into [{:command :move-to :params (point start)}]
                                                            (map (fn [other]
                                                                   {:command :line-to :params (point other)}))
                                                            others)))
                                            lines)})]))

(defn- make-search-field
  [x y width]
  (let [text (tr "tours.shared-library.scene.search-text")]
    [(make-box white 12 {:name (tr "tours.shared-library.scene.search")
                         :x x :y y :width width :height 48
                         :strokes [{:stroke-style :solid
                                    :stroke-alignment :inner
                                    :stroke-color line
                                    :stroke-opacity 1
                                    :stroke-width 1}]})
     (make-text text
                {:x (+ x 16) :y (+ y 15) :width (- width 32) :height 18}
                {:color muted :size "15"})]))

(defn- make-tag
  [x y]
  [(make-box mint 14 {:name (tr "tours.shared-library.scene.tag")
                      :x x :y y :width 104 :height 28})
   (make-text (tr "tours.shared-library.scene.tag-text")
              {:x x :y (+ y 7) :width 104 :height 14}
              {:color teal :size "12" :bold true :align "center"})])

(defn- make-button
  "The label is not locked: in a copy, the reader writes another text."
  [x y]
  (put-in-board
   (make-board (merge {:name (tr "tours.shared-library.scene.button")
                       :x x :y y :width button-width :height button-height
                       :fills (make-fills teal)
                       :tour/role :button}
                      (make-corners 16)))
   [(make-text (tr "tours.shared-library.scene.button-text")
               {:x (+ x 40) :y (+ y 18) :width (- button-width 80) :height 20
                :blocked false
                :tour/role :label}
               {:color white :size "16" :bold true :align "center"})]))

(defn- make-kit
  "The button stands inside a board, because a click selects a nested board
  but not a filled board at the root."
  []
  (let [caption (fn [text x y]
                  (make-text text
                             {:x x :y y :width 200 :height 16}
                             {:color muted :size "13"}))]
    (put-in-board
     (make-board (merge {:name (tr "tours.shared-library.scene.kit")
                         :x 0 :y 0 :width 560 :height 400
                         :tour/role :kit}
                        (make-corners 20)))
     (concat
      [(make-text (tr "tours.shared-library.scene.kit")
                  {:x 40 :y 36 :width 480 :height 36}
                  {:color ink :size "28" :bold true})
       (make-text (tr "tours.shared-library.scene.kit-intro")
                  {:x 40 :y 78 :width 480 :height 20}
                  {:color muted :size "15"})
       (caption (tr "tours.shared-library.scene.button") 40 136)]
      (make-button 40 160)
      [(caption (tr "tours.shared-library.scene.search") 40 256)]
      (make-search-field 40 280 button-width)
      [(caption (tr "tours.shared-library.scene.tag") 336 136)]
      (make-tag 336 160)
      [(caption (tr "tours.shared-library.scene.bike") 336 224)
       (make-box paper 16 {:name (tr "tours.shared-library.scene.bike")
                           :x 336 :y 248 :width 184 :height 112})]
      (make-bike 364 264 1 ink)))))

(defn- make-screen
  [role name x shapes]
  (put-in-board
   (make-board (merge {:name name
                       :x x :y 0 :width screen-width :height screen-height
                       :tour/role role}
                      (make-corners 24)))
   (cons (make-text name
                    {:x (+ x 24) :y 32 :width 272 :height 34}
                    {:color ink :size "26" :bold true})
         shapes)))

(defn- make-bike-card
  [x y color name price]
  (concat
   [(make-box color 16 {:name name :x x :y y :width 272 :height 188})]
   (make-bike (+ x 72) (+ y 32) 1 ink)
   [(make-text name
               {:x (+ x 20) :y (+ y 146) :width 130 :height 20}
               {:color ink :size "16" :bold true})
    (make-text price
               {:x (+ x 152) :y (+ y 147) :width 100 :height 18}
               {:color muted :size "14" :align "right"})]))

(defn- make-search-screen
  [x]
  (make-screen
   :search (tr "tours.shared-library.scene.search-screen") x
   (concat
    (make-search-field (+ x 24) 84 272)
    (make-bike-card (+ x 24) 152 paper
                    (tr "tours.shared-library.scene.city-bike")
                    (tr "tours.shared-library.scene.city-bike-price"))
    (make-bike-card (+ x 24) 356 mint
                    (tr "tours.shared-library.scene.trail-bike")
                    (tr "tours.shared-library.scene.trail-bike-price")))))

(defn- make-details-screen
  [x]
  (let [fact (fn [text left color]
               [(make-box color 12 {:name text :x left :y 456 :width 128 :height 64})
                (make-text text
                           {:x left :y 478 :width 128 :height 20}
                           {:color ink :size "16" :bold true :align "center"})])]
    (make-screen
     :details (tr "tours.shared-library.scene.city-bike") x
     (concat
      [(make-box paper 16 {:name (tr "tours.shared-library.scene.bike")
                           :x (+ x 24) :y 84 :width 272 :height 216})]
      (make-bike (+ x 58) 128 1.6 ink)
      (make-tag (+ x 24) 324)
      [(make-text (tr "tours.shared-library.scene.details-text")
                  {:x (+ x 24) :y 368 :width 272 :height 68}
                  {:color muted :size "15"})]
      (fact (tr "tours.shared-library.scene.gears") (+ x 24) mint)
      (fact (tr "tours.shared-library.scene.weight") (+ x 168) mint)))))

(defn- make-checkout-screen
  [x]
  (let [row    (fn [text price y styles]
                 [(make-text text
                             {:x (+ x 24) :y y :width 160 :height 20}
                             (merge {:color muted :size "15"} styles))
                  (make-text price
                             {:x (+ x 196) :y y :width 100 :height 20}
                             (merge {:color ink :size "15" :align "right"} styles))])
        slot-x (+ x (/ (- screen-width button-width) 2))
        slot-y 464]
    (make-screen
     :checkout (tr "tours.shared-library.scene.checkout-screen") x
     (concat
      [(make-box paper 16 {:name (tr "tours.shared-library.scene.city-bike")
                           :x (+ x 24) :y 84 :width 272 :height 112})]
      (make-bike (+ x 40) 108 0.8 ink)
      [(make-text (tr "tours.shared-library.scene.city-bike")
                  {:x (+ x 164) :y 118 :width 120 :height 20}
                  {:color ink :size "16" :bold true})
       (make-text (tr "tours.shared-library.scene.one-day")
                  {:x (+ x 164) :y 142 :width 120 :height 18}
                  {:color muted :size "14"})]
      (row (tr "tours.shared-library.scene.rent")
           (tr "tours.shared-library.scene.rent-price") 232 nil)
      (row (tr "tours.shared-library.scene.insurance")
           (tr "tours.shared-library.scene.insurance-price") 268 nil)
      [(make-box line 0 {:name (tr "tours.shared-library.scene.divider")
                         :x (+ x 24) :y 306 :width 272 :height 1})]
      (row (tr "tours.shared-library.scene.total")
           (tr "tours.shared-library.scene.total-price") 326
           {:color ink :size "16" :bold true})
      [(make-box white 16 {:name (tr "tours.shared-library.scene.slot")
                           :x slot-x :y slot-y
                           :width button-width :height button-height
                           :strokes [{:stroke-style :dashed
                                      :stroke-alignment :inner
                                      :stroke-color muted
                                      :stroke-opacity 1
                                      :stroke-width 2}]
                           :tour/role :slot})
       (make-text (tr "tours.shared-library.scene.slot")
                  {:x slot-x :y (+ slot-y 19) :width button-width :height 18}
                  {:color muted :size "14" :align "center"})]))))

(defn- make-design
  []
  (into []
        cat
        [(make-search-screen 0)
         (make-details-screen 380)
         (make-checkout-screen 760)]))

;; --- What the tour sees

(def ^:private dialog-type :libraries-dialog)

(defn- observe
  "The button as the kit holds it now. In the design the kit is there only as
  a connected library, so what needs the kit waits for it to load."
  [state]
  (let [{:keys [places roles]}    (:tour state)
        {:keys [file-id page-id]} (:home places)
        kit                       (dm/get-in state [:files file-id])
        objects                   (dm/get-in kit [:data :pages-index page-id :objects])
        button                    (get objects (:button roles))
        ;; A component of the whole kit is not one of the button
        main                      (when (some? button)
                                    (->> (cfh/get-parents-with-self objects (:id button))
                                         (take-while #(not= (:kit roles) (:id %)))
                                         (d/seek ctk/main-instance?)))]
    {:connected    (and (some? (:data kit))
                        (= (:library-of kit) (:current-file-id state)))
     :component-id (:component-id main)
     :fills        (:fills button)
     :label        (:content (get objects (:label roles)))}))

(defn- get-kit-id
  [world]
  (dm/get-in world [:places :home]))

(defn- get-design-id
  [world]
  (dm/get-in world [:places :design]))

(defn- get-look
  "`fills` as the eye sees them: a link to a library color or another
  spelling of the same color make no difference."
  [fills]
  (mapv (fn [{:keys [fill-color fill-opacity fill-color-gradient fill-image]}]
          [(some-> fill-color str/lower)
           (d/nilv fill-opacity 1)
           fill-color-gradient
           fill-image])
        fills))

(def ^:private first-look
  (get-look (make-fills teal)))

(defn- get-text
  [content]
  (some-> content txt/content->text str/trim))

(defn- get-copies
  "The copies of the button in the open file."
  [world]
  (when-let [id (dm/get-in world [:roles :button])]
    (filter #(= id (:shape-ref %)) (vals (:objects world)))))

(defn- in-slot?
  "True when the middle of `copy` is in the empty place, or anywhere on the
  screen once the reader has deleted the outline."
  [world copy]
  (let [area (or (tw/get-shape world :slot)
                 (tw/get-shape world :checkout))]
    (and (some? area)
         (grc/contains-point? (:selrect area)
                              (grc/rect->center (:selrect copy))))))

(defn- get-copy-label
  [world copy]
  (when-let [id (dm/get-in world [:roles :label])]
    (->> (:shapes copy)
         (map #(get (:objects world) %))
         (d/seek #(= id (:shape-ref %))))))

(defn- own-text?
  "True when the text of `copy` is an override. Until the kit has loaded, the
  override alone answers."
  [world copy]
  (let [label (get-copy-label world copy)
        text  (get-text (:content label))]
    (and (contains? (:touched label) :text-content-text)
         (not (str/blank? text))
         (not= text (get-text (dm/get-in world [:observed :label]))))))

;; --- Checks

(defn- component?
  [world]
  (some? (dm/get-in world [:observed :component-id])))

(defn- published?
  [world]
  (true? (dm/get-in world [:file :is-shared])))

(defn- dialog-seen?
  "Publishing took the reader through the dialog."
  [world]
  (or (tw/modal-open? world dialog-type)
      (published? world)))

(defn- connected?
  [world]
  (true? (dm/get-in world [:observed :connected])))

(defn- placed?
  [world]
  (boolean (some #(in-slot? world %) (get-copies world))))

(defn- labelled?
  [world]
  (boolean (some #(own-text? world %) (get-copies world))))

(defn- changed?
  "True when the kit is loaded and its button no longer looks as it did."
  [world]
  (let [{:keys [component-id fills]} (:observed world)]
    (and (some? component-id)
         (not= first-look (get-look fills)))))

(defn- updated?
  "True when one same copy looks as the button of the kit does now and still
  has its own text."
  [world]
  (let [look (get-look (dm/get-in world [:observed :fills]))]
    (and (changed? world)
         (boolean (some #(and (= look (get-look (:fills %)))
                              (own-text? world %))
                        (get-copies world))))))

;; --- Events

(defn- link-kit
  "Connects the kit, unless the server says that it already is. The libraries
  of a file load after it, so one that is not there yet may only be late.
  Connecting it again would mark the file as up to date, and Penpot would no
  longer offer the change of the kit. The server may also be about to carry
  out an undo of the connection, so it is asked twice."
  [design-id kit-id]
  (ptk/reify ::link-kit
    ptk/WatchEvent
    (watch [_ _ stream]
      (->> (rx/timer 0 2000)
           (rx/take 2)
           (rx/mapcat (fn [_] (rp/cmd! :get-file-libraries {:file-id design-id})))
           (rx/filter (fn [libraries]
                        (not-any? #(= kit-id (:id %)) libraries)))
           (rx/take 1)
           (rx/map (fn [_] (dwl/link-file-to-library design-id kit-id)))
           (rx/take-until (rx/filter (ptk/type? ::dw/finalize-workspace) stream))))))

(defn- offer-update
  "Forgets when the design last took the changes of the kit, and looks for
  them again. Undoing an update brings back the old button but not that
  date, so Penpot would offer nothing."
  [kit-id]
  (ptk/reify ::offer-update
    ptk/UpdateEvent
    (update [_ state]
      (d/update-in-when state [:files kit-id] assoc :synced-at (ct/inst 0)))

    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (dwl/notify-sync-file)))))

(defn- unfold-kit
  "Shows the components of the kit in the Assets panel, where a connected
  library starts folded."
  [kit-id]
  (ptk/reify ::unfold-kit
    ptk/UpdateEvent
    (update [_ state]
      (update-in state [:workspace-assets :open-status kit-id]
                 assoc :library true :components true))))

(defn- make-component
  [world]
  (when-let [id (:id (tw/get-shape world :button))]
    [(dwl/add-component nil [id])]))

(defn- publish
  [world]
  (when-let [kit-id (get-kit-id world)]
    [(dwl/set-file-shared kit-id true)]))

(defn- connect
  [world]
  (let [kit-id    (get-kit-id world)
        design-id (get-design-id world)]
    (when (and (some? kit-id) (some? design-id))
      [(link-kit design-id kit-id)])))

(defn- place-copy
  [world]
  (let [slot         (tw/get-shape world :slot)
        component-id (dm/get-in world [:observed :component-id])]
    (when (and (some? slot) (some? component-id) (connected? world))
      [(dwl/instantiate-component (get-kit-id world)
                                  component-id
                                  (gpt/point (:x slot) (:y slot))
                                  {:origin "workspace:tour"})])))

(defn- write-label
  [world]
  (let [copies (get-copies world)
        copy   (or (d/seek #(in-slot? world %) copies)
                   (first copies))]
    (when-let [id (:id (get-copy-label world copy))]
      [(dwsh/update-shapes [id] #(update % :content txt/change-text
                                         (tr "tours.shared-library.scene.own-text")))])))

(defn- change-fill
  [world]
  (when-let [id (:id (tw/get-shape world :button))]
    [(dc/change-fill [id] {:color coral :opacity 1} 0)]))

(defn- change-kit-fill
  "Changes the button from the design, where the kit is a library. It dates
  the component too, as a change made in the kit does: Penpot compares that
  date to offer the update."
  [component-id]
  (ptk/reify ::change-kit-fill
    ptk/WatchEvent
    (watch [it state _]
      (let [{:keys [places roles]}    (:tour state)
            {:keys [file-id page-id]} (:home places)]
        (rx/of (-> (pcb/empty-changes it page-id)
                   (pcb/with-objects (dsh/lookup-page-objects state file-id page-id))
                   (pcb/with-library-data (dsh/lookup-file-data state file-id))
                   (pcb/update-shapes [(:button roles)] #(assoc % :fills (make-fills coral)))
                   (pcb/touch-component component-id (ct/now))
                   (assoc :file-id file-id :save-undo? false)
                   (dch/commit-changes)))))))

(defn- change-kit
  [world]
  (when-let [component-id (dm/get-in world [:observed :component-id])]
    (when (connected? world)
      [(change-kit-fill component-id)])))

(defn- accept-update
  "Without the kit loaded there is nothing to take, and Penpot would still
  note that the design is up to date."
  [world]
  (when (connected? world)
    [(dwl/update-libraries (get-design-id world) [(get-kit-id world)])]))

(defn- select-button
  [world]
  (when-let [id (:id (tw/get-shape world :button))]
    (when-not (tw/selected? world :button)
      [(dws/select-shape id)])))

(defn- close-dialog
  [world]
  (when (tw/modal-open? world dialog-type)
    [(modal/hide)]))

(defn- restore-dialog
  "Closes the dialog when it was \"Show me\" that opened it."
  [world before]
  (when-not (tw/modal-open? before dialog-type)
    (close-dialog world)))

;; --- Views

(def ^:private card-inset
  "Pixels the card takes at one side of the view: its 352, and a gap of 28 at
  each side of it. At the end, its height is about the same."
  408)

(defn- show
  "Fits the shapes of `roles` in the part of the view that the card leaves
  free when it stands at `side`."
  [world roles side]
  (when-let [{:keys [width height]} (dm/get-in world [:local :vport])]
    (let [share (mth/min 0.6 (/ card-inset (if (= side :bottom) height width)))
          shift (/ share 2)]
      (camera/glide-to world roles
                       {:scale (- 1 share)
                        :dx    (case side :left (- shift) :right shift 0)
                        :dy    (if (= side :bottom) shift 0)}))))

(def ^:private flags-hiding-assets
  "Layout flags that take the place of the Assets panel, even with `:assets`
  on."
  [:layers :collapse-left-sidebar :shortcuts :debug-panel])

(defn- open-assets
  [{:keys [layout]}]
  (when-not (and (contains? layout :assets)
                 (not-any? #(contains? layout %) flags-hiding-assets))
    (-> (into []
              (comp (filter #(contains? layout %))
                    (map dwly/remove-layout-flag))
              [:collapse-left-sidebar :shortcuts :debug-panel])
        (conj (dcm/go-to-workspace :layout :assets)))))

(defn- start-afresh
  "Nothing selected, no dialog left open by the step before, and the Design
  tab open."
  [world]
  (-> [(dwly/set-options-mode :design)]
      (into (close-dialog world))
      (cond-> (seq (:selected world))
        (conj (dws/deselect-all)))))

(defn- enter-kit
  [world]
  (conj (start-afresh world)
        (show world [:kit] :right)))

(defn- enter-with-assets
  "Leaves the Assets panel open and the card beside it."
  [world roles]
  (-> (start-afresh world)
      (conj (show world roles :left))
      ;; Last: deselecting navigates too, with the layout the route had
      (into (open-assets world))))

(defn- enter-place
  [world]
  (let [kit-id (get-kit-id world)]
    (cond->> (enter-with-assets world [:checkout])
      (some? kit-id)
      (into [(unfold-kit kit-id)]))))

(defn- enter-checkout
  [world]
  (conj (start-afresh world)
        (show world [:checkout] :right)))

(defn- enter-update
  "Penpot offers the update by itself when the file opens. A reader who undid
  it, or who comes back later, needs the offer again."
  [world]
  (cond-> (enter-checkout world)
    (and (connected? world) (not (updated? world)))
    (conj (offer-update (get-kit-id world)))))

;; --- Tour

(def ^:private needs
  {:component {:met? component?
               :make make-component}
   :published {:met? published?
               :make publish}
   :connected {:place :design
               :met? connected?
               :make connect}
   :placed    {:place :design
               :met? placed?
               :make place-copy}
   :labelled  {:place :design
               :met? labelled?
               :make write-label}
   ;; Made in the design: a reader who skips the exercise from there never
   ;; opens the kit
   :changed   {:place :design
               :met?  changed?
               :make  change-kit}})

(def ^:private libraries-button
  {:element "libraries-button"})

(def tour
  {:id      :shared-library
   :scene   make-kit
   :observe observe
   :needs   needs
   :places  {:design {:name  (fn [] (tr "tours.shared-library.scene.design-file"))
                      :scene make-design}}
   :steps
   [{:id        :welcome
     :title     (fn [] (tr "tours.shared-library.welcome.title"))
     :body      (fn [] (tr "tours.shared-library.welcome.body"))
     :anchor    {:shape :kit}
     :placement :right
     :enter     (fn [world] [(show world [:kit] :right)])}

    {:id        :component
     :title     (fn [] (tr "tours.shared-library.component.title"))
     :body      (fn [] (tr "tours.shared-library.component.body"))
     :hint      (fn [] (tr "tours.shared-library.component.hint"))
     :anchor    {:shape :button}
     :placement :right
     :enter     enter-kit
     :tasks     [{:id    :component
                  :label (fn [] (tr "tours.shared-library.component.task"))
                  :done? component?}]
     :solve     make-component}

    {:id        :publish
     :needs     [:component]
     :title     (fn [] (tr "tours.shared-library.publish.title"))
     :body      (fn [] (tr "tours.shared-library.publish.body"))
     :hint      (fn [] (tr "tours.shared-library.publish.hint"))
     :anchor    libraries-button
     :placement :right
     :enter     (fn [world] (enter-with-assets world [:kit]))
     :tasks     [{:id    :dialog
                  :label (fn [] (tr "tours.shared-library.publish.task-dialog"))
                  :done? dialog-seen?
                  :latch true}
                 {:id    :published
                  :label (fn [] (tr "tours.shared-library.publish.task-publish"))
                  :done? published?}]
     :solve     (fn [world]
                  (when-let [kit-id (get-kit-id world)]
                    (into [(modal/show dialog-type {:file-id kit-id})]
                          (publish world))))
     :undo      (fn [world before]
                  (cond-> (vec (restore-dialog world before))
                    (not (published? before))
                    (conj (dwl/set-file-shared (get-kit-id world) false))))}

    {:id        :connect
     :place     :design
     :needs     [:component :published]
     :title     (fn [] (tr "tours.shared-library.connect.title"))
     :body      (fn [] (tr "tours.shared-library.connect.body"))
     :hint      (fn [] (tr "tours.shared-library.connect.hint"))
     :anchor    libraries-button
     :placement :right
     :enter     (fn [world] (enter-with-assets world [:search :details :checkout]))
     :tasks     [{:id    :connected
                  :label (fn [] (tr "tours.shared-library.connect.task"))
                  :done? connected?}]
     :solve     (fn [world]
                  (when-let [design-id (get-design-id world)]
                    (into [(modal/show dialog-type {:file-id design-id
                                                    :starting-tab "libraries"})]
                          (connect world))))
     :undo      (fn [world before]
                  (cond-> (vec (restore-dialog world before))
                    (not (connected? before))
                    (conj (dwl/unlink-file-from-library (get-design-id world)
                                                        (get-kit-id world)))))}

    {:id        :place
     :place     :design
     :needs     [:component :published :connected]
     :title     (fn [] (tr "tours.shared-library.place.title"))
     :body      (fn [] (tr "tours.shared-library.place.body"))
     :hint      (fn [] (tr "tours.shared-library.place.hint"))
     :anchor    {:element "library-component"}
     :clear     [:slot]
     :placement :right
     :enter     enter-place
     :tasks     [{:id    :placed
                  :label (fn [] (tr "tours.shared-library.place.task"))
                  :done? placed?}]
     :solve     place-copy}

    {:id        :label
     :place     :design
     :needs     [:component :published :connected :placed]
     :title     (fn [] (tr "tours.shared-library.label.title"))
     :body      (fn [] (tr "tours.shared-library.label.body"))
     :hint      (fn [] (tr "tours.shared-library.label.hint"))
     ;; The copy has no role, but it covers the empty place
     :anchor    {:shape :slot}
     :placement :right
     :enter     enter-checkout
     :tasks     [{:id    :labelled
                  :label (fn [] (tr "tours.shared-library.label.task"))
                  :done? labelled?}]
     :solve     write-label}

    {:id        :change
     :needs     [:component :published :connected :placed :labelled]
     :title     (fn [] (tr "tours.shared-library.change.title"))
     :body      (fn [] (tr "tours.shared-library.change.body"))
     :hint      (fn [] (tr "tours.shared-library.change.hint"))
     :anchor    {:shape :button}
     :placement :right
     :enter     enter-kit
     :tasks     [{:id    :changed
                  :label (fn [] (tr "tours.shared-library.change.task"))
                  :done? changed?}]
     :solve     (fn [world]
                  (into (vec (select-button world))
                        (change-fill world)))}

    {:id        :update
     :place     :design
     :needs     [:component :published :connected :placed :labelled :changed]
     :title     (fn [] (tr "tours.shared-library.update.title"))
     :body      (fn [] (tr "tours.shared-library.update.body"))
     :hint      (fn [] (tr "tours.shared-library.update.hint"))
     :anchor    {:element "library-update"}
     ;; The copy that changes covers the empty place
     :clear     [:slot]
     :placement :bottom
     :enter     enter-update
     :tasks     [{:id    :updated
                  :label (fn [] (tr "tours.shared-library.update.task"))
                  :done? updated?}]
     :solve     accept-update
     :undo      (fn [world _]
                  (when-let [kit-id (get-kit-id world)]
                    [(offer-update kit-id)]))}]

   :recap
   {:body  (fn [] (tr "tours.shared-library.recap.body"))
    :enter (fn [world]
             (conj (start-afresh world)
                   (show world [:search :details :checkout] :bottom)))}})
