;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.tours.component-swap
  "The tour \"One card, many contents\": three copies of a card take different
  contents, and keep them when the main card changes.

  The engine names only the shapes of the scene. So the scene holds a plain
  board in each place that a copy takes, and the copy takes its id too."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes :as cfc]
   [app.common.files.changes-builder :as pcb]
   [app.common.geom.point :as gpt]
   [app.common.logic.instances :as cli]
   [app.common.math :as mth]
   [app.common.path-names :as cpn]
   [app.common.types.component :as ctk]
   [app.common.types.pages-list :as ctpl]
   [app.common.types.shape :as cts]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.common :as dcm]
   [app.main.data.helpers :as dsh]
   [app.main.data.workspace.colors :as dc]
   [app.main.data.workspace.layout :as dwly]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.specialized-panel :as dwsp]
   [app.main.data.workspace.tours.camera :as camera]
   [app.main.data.workspace.tours.world :as tw]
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
(def ^:private teal "#14746f")
(def ^:private coral "#d1495b")
(def ^:private gold "#edae49")

(def ^:private changed-color
  "What \"Show me\" gives to the main card: far from `paper`, and light enough
  for the heading."
  "#fbd87f")

(def ^:private card-width 272)
(def ^:private card-height 184)
(def ^:private card-radius 16)
(def ^:private content-width 240)
(def ^:private content-height 120)

(def ^:private content-roles [:placeholder :photo :map :hours])
(def ^:private copy-roles [:card-1 :card-2 :card-3])

(defn- make-fills
  [color]
  [{:fill-color color :fill-opacity 1}])

(defn- make-stroke
  [color width]
  {:stroke-style :solid
   :stroke-alignment :center
   :stroke-color color
   :stroke-opacity 1
   :stroke-width width})

(defn- make-corners
  [radius]
  {:r1 radius :r2 radius :r3 radius :r4 radius})

(defn- make-decoration
  "A shape the reader cannot pick: a click goes to what lies under it."
  [type attrs]
  (cts/setup-shape (merge {:type type :blocked true} attrs)))

(defn- make-box
  [name color radius x y width height]
  (make-decoration :rect (merge {:name name
                                 :fills (make-fills color)
                                 :x x :y y :width width :height height}
                                (make-corners radius))))

(defn- make-circle
  [name color x y size]
  (make-decoration :circle {:name name
                            :fills (make-fills color)
                            :x x :y y :width size :height size}))

(defn- make-path
  "A line through `points`, which count from `x`, `y`."
  [name x y [start & others] attrs]
  (let [params (fn [[px py]] {:x (+ x px) :y (+ y py)})]
    (make-decoration :path (merge {:name name
                                   :fills []
                                   :strokes []
                                   :content (into [{:command :move-to :params (params start)}]
                                                  (map (fn [point]
                                                         {:command :line-to :params (params point)}))
                                                  others)}
                                  attrs))))

(defn- make-area
  [name color x y points]
  (make-path name x y (conj points (first points)) {:fills (make-fills color)}))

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

(defn- make-content
  "The group in the name makes the list to swap from show the contents and
  nothing else."
  [role name color x y shapes]
  (put-in-board
   (make-board (merge {:name (cpn/merge-path-item (tr "tours.component-swap.scene.contents") name)
                       :x x :y y :width content-width :height content-height
                       :fills (make-fills color)
                       :tour/role role}
                      (make-corners 12)))
   shapes))

(defn- make-placeholder
  [x y]
  (let [name (tr "tours.component-swap.scene.placeholder")]
    (make-content
     :placeholder name "#e4e7ec" x y
     [(make-box name white 8 (+ x 90) (+ y 22) 60 46)
      (make-circle name line (+ x 100) (+ y 31) 11)
      (make-area name line x y [[96 62] [112 46] [120 53] [130 40] [144 62]])
      (make-text (tr "tours.component-swap.scene.placeholder-text")
                 {:x (+ x 20) :y (+ y 82) :width 200 :height 18}
                 {:color muted :size "13" :align "center"})])))

(defn- make-photo
  "A town by the river at sunset."
  [x y]
  (let [name  (tr "tours.component-swap.scene.photo")
        house (fn [left top width color roof]
                [(make-box name color 0 (+ x left) (+ y top) width (- 98 top))
                 (make-area name roof x y [[(- left 3) top]
                                           [(+ left (/ width 2)) (- top 12)]
                                           [(+ left width 3) top]])
                 (make-box name ink 0 (+ x left (/ width 2) -3) (+ y top 9) 6 9)])]
    (make-content
     :photo name "#f7b98b" x y
     (concat
      [(make-circle name "#fde3a7" (+ x 150) (+ y 16) 48)
       (make-area name "#e08a6d" x y [[0 72] [48 44] [92 66] [150 38] [240 74] [240 100] [0 100]])
       (make-area name "#a8576a" x y [[0 88] [70 66] [130 84] [196 60] [240 78] [240 100] [0 100]])]
      (house 24 66 26 white coral)
      (house 50 56 22 "#fbe3c8" teal)
      (house 72 70 30 gold coral)
      (house 166 62 24 white teal)
      (house 190 72 28 "#fbe3c8" coral)
      [(make-box name teal 0 x (+ y 98) content-width 22)
       (make-box name "#fde3a7" 1 (+ x 154) (+ y 103) 40 2)
       (make-box name "#fde3a7" 1 (+ x 162) (+ y 109) 24 2)
       (make-box name "#5fa8a3" 1 (+ x 34) (+ y 106) 32 2)
       (make-box name "#5fa8a3" 1 (+ x 84) (+ y 112) 26 2)]))))

(defn- make-map
  [x y]
  (let [name (tr "tours.component-swap.scene.map")
        road (fn [width points]
               (make-path name x y points {:strokes [(make-stroke white width)]}))]
    (make-content
     :map name "#eee7da" x y
     [(make-area name "#bfdcae" x y [[0 0] [74 0] [62 46] [0 54]])
      (make-area name "#bfdcae" x y [[178 76] [240 68] [240 120] [168 120]])
      (make-path name x y [[-10 104] [58 92] [104 58] [168 44] [250 6]]
                 {:strokes [(make-stroke "#9ccbdd" 20)]})
      (road 7 [[-10 62] [66 52] [84 -10]])
      (road 7 [[66 52] [96 130]])
      (road 7 [[140 -10] [152 70] [146 130]])
      (road 5 [[152 70] [250 62]])
      (road 5 [[196 -10] [204 66]])
      (road 5 [[78 84] [150 92]])
      (make-area name coral x y [[111 50] [129 50] [120 68]])
      (make-circle name coral (+ x 107) (+ y 26) 26)
      (make-circle name white (+ x 115) (+ y 34) 10)])))

(defn- make-hours
  [x y]
  (let [name (tr "tours.component-swap.scene.hours")]
    (make-content
     :hours name teal x y
     [(make-circle name white (+ x 20) (+ y 22) 44)
      (make-path name x y [[42 30] [42 45] [52 51]] {:strokes [(make-stroke teal 4)]})
      (make-text (tr "tours.component-swap.scene.hours-title")
                 {:x (+ x 80) :y (+ y 24) :width 148 :height 20}
                 {:color white :size "16" :bold true})
      (make-text (tr "tours.component-swap.scene.hours-text")
                 {:x (+ x 80) :y (+ y 47) :width 148 :height 18}
                 {:color "#cfe7e5" :size "14"})
      (make-box name "#3b908b" 5 (+ x 20) (+ y 88) 200 10)
      (make-box name gold 5 (+ x 92) (+ y 88) 92 10)])))

(defn- make-card
  "The main card, with a plain board where the placeholder goes. That board is
  on top, so a double click on the card goes to it."
  [x y]
  (put-in-board
   (make-board (merge {:name (tr "tours.component-swap.scene.card")
                       :x x :y y :width card-width :height card-height
                       :fills (make-fills paper)
                       :tour/role :card}
                      (make-corners card-radius)))
   [(make-circle (tr "tours.component-swap.scene.heading") coral (+ x 16) (+ y 18) 12)
    (make-text (tr "tours.component-swap.scene.heading")
               {:x (+ x 36) :y (+ y 14) :width 220 :height 20}
               {:color ink :size "16" :bold true})
    (make-board {:name (tr "tours.component-swap.scene.placeholder")
                 :x (+ x 16) :y (+ y 48) :width content-width :height content-height
                 :tour/role :content})]))

(defn- make-kit
  "The mains stand inside a board, with the main card on the side of the
  phone: one view shows it with its copies."
  []
  (let [contents (map-indexed
                  (fn [index [name make]]
                    (let [y (+ 120 (* 160 index))]
                      (cons (make-text name
                                       {:x 40 :y (- y 24) :width content-width :height 16}
                                       {:color muted :size "13"})
                            (make 40 y))))
                  [[(tr "tours.component-swap.scene.placeholder") make-placeholder]
                   [(tr "tours.component-swap.scene.photo") make-photo]
                   [(tr "tours.component-swap.scene.map") make-map]
                   [(tr "tours.component-swap.scene.hours") make-hours]])]
    (put-in-board
     (make-board (merge {:name (tr "tours.component-swap.scene.kit")
                         :x 0 :y 0 :width 656 :height 760
                         :tour/role :kit}
                        (make-corners 20)))
     (concat
      [(make-text (tr "tours.component-swap.scene.kit")
                  {:x 40 :y 32 :width 576 :height 36}
                  {:color ink :size "28" :bold true})
       (make-text (tr "tours.component-swap.scene.main-card")
                  {:x 344 :y 96 :width card-width :height 16}
                  {:color muted :size "13"})
       (make-text (tr "tours.component-swap.scene.main-note")
                  {:x 344 :y 324 :width card-width :height 40}
                  {:color muted :size "14"})]
      (make-card 344 120)
      (mapcat identity contents)))))

(defn- make-phone
  []
  (let [tabs (tr "tours.component-swap.scene.tabs")]
    (put-in-board
     (make-board (merge {:name (tr "tours.component-swap.scene.phone")
                         :x 704 :y 0 :width 320 :height 760
                         :tour/role :phone}
                        (make-corners 28)))
     (concat
      [(make-text (tr "tours.component-swap.scene.phone")
                  {:x 728 :y 32 :width card-width :height 34}
                  {:color ink :size "26" :bold true})
       (make-box tabs line 0 704 692 320 1)]
      (map-indexed (fn [index color]
                     (make-circle tabs color (+ 744 (* 74 index)) 716 20))
                   [teal line line line])
      (map-indexed (fn [index role]
                     (make-board {:name (tr "tours.component-swap.scene.card")
                                  :x 728 :y (+ 88 (* 200 index))
                                  :width card-width :height card-height
                                  :tour/role role}))
                   copy-roles)))))

(defn- make-scene
  []
  (into (make-kit) (make-phone)))

;; --- Components

(defn- make-main-changes
  "Turns the board `id` into the main of a component."
  [origin page-id id data]
  (let [objects       (:objects (ctpl/get-page data page-id))
        [_ _ changes] (cli/generate-add-component (pcb/empty-changes origin page-id)
                                                  [(get objects id)]
                                                  objects
                                                  page-id
                                                  (:id data)
                                                  nil)]
    changes))

(defn- make-copy-changes
  "Puts a copy of the main `main-id` in the place of the board `id`, with the
  id of the board."
  [origin page-id id main-id data]
  (let [{:keys [objects] :as page} (ctpl/get-page data page-id)

        {:keys [parent-id frame-id] :as board} (get objects id)

        file-id     (:id data)
        index       (d/index-of (dm/get-in objects [parent-id :shapes]) id)
        [_ changes] (-> (pcb/empty-changes origin page-id)
                        (pcb/with-page page)
                        (pcb/with-objects objects)
                        (pcb/remove-objects [id])
                        (cli/generate-instantiate-component objects
                                                            file-id
                                                            (dm/get-in objects [main-id :component-id])
                                                            (gpt/point (:x board) (:y board))
                                                            page
                                                            {file-id {:id file-id :data data}}
                                                            id
                                                            parent-id
                                                            frame-id
                                                            {id id}
                                                            {:index index}))]
    changes))

(defn- make-component-changes
  "The changes that make the components of the fresh scene and their copies.
  Each part is made on what the parts before it leave."
  [origin data page-id roles]
  (let [main (fn [role]
               (partial make-main-changes origin page-id (get roles role)))
        copy (fn [role main-role]
               (partial make-copy-changes origin page-id (get roles role) (get roles main-role)))]
    (->> (concat (map main content-roles)
                 [(copy :content :placeholder)
                  (main :card)]
                 (map #(copy % :card) copy-roles))
         (reduce (fn [[changes data] make]
                   (let [part (make data)]
                     [(pcb/concat-changes changes part)
                      (cfc/process-changes data (:redo-changes part) false)]))
                 [(pcb/empty-changes origin page-id) data])
         (first))))

(defn- add-components
  "Without an undo entry, as the scene itself: undoing it would leave the tour
  without components."
  [roles]
  (ptk/reify ::add-components
    ptk/WatchEvent
    (watch [it state _]
      (rx/of (-> (make-component-changes it
                                         (dsh/lookup-file-data state)
                                         (:current-page-id state)
                                         roles)
                 (pcb/set-save-undo? false)
                 (dch/commit-changes))))))

;; --- What the tour sees

(defn- get-content
  "What the copy `role` holds in the place of the placeholder. A swap keeps
  the reference to the shape of the main card that it stands for."
  [world role]
  (when-let [id (dm/get-in world [:roles :content])]
    (->> (:shapes (tw/get-shape world role))
         (map #(get (:objects world) %))
         (d/seek #(= id (:shape-ref %))))))

(defn- get-component-id
  [world role]
  (:component-id (tw/get-shape world role)))

(defn- get-look
  "The fills as the eye sees them, and the corners: a link to a library color
  or another spelling of the same color make no difference."
  [{:keys [fills] :as shape}]
  {:fills   (mapv (fn [{:keys [fill-color fill-opacity fill-color-gradient fill-image]}]
                    [(some-> fill-color str/lower)
                     (d/nilv fill-opacity 1)
                     fill-color-gradient
                     fill-image])
                  fills)
   :corners (mapv #(d/nilv (get shape %) 0) [:r1 :r2 :r3 :r4])})

(def ^:private first-look
  (get-look (assoc (make-corners card-radius) :fills (make-fills paper))))

;; --- Checks

(defn- opened?
  [world]
  (= :home (:place world)))

(defn- content-selected?
  [world role]
  (let [id       (:id (get-content world role))
        selected (:selected world)]
    (and (some? id)
         (= 1 (count selected))
         (contains? selected id))))

(defn- filled?
  "True when the reader swapped the placeholder of the copy for something
  else."
  [world role]
  (let [content (get-content world role)]
    (and (ctk/swapped? content)
         (not= (:component-id content) (get-component-id world :placeholder)))))

(defn- first-filled?
  [world]
  (filled? world :card-1))

(defn- all-filled?
  [world]
  (every? #(filled? world %) copy-roles))

(defn- photo?
  [world]
  (and (filled? world :card-1)
       (= (:component-id (get-content world :card-1))
          (get-component-id world :photo))))

(defn- changed?
  "True when the main card no longer looks as it did."
  [world]
  (let [card (tw/get-shape world :card)]
    (and (some? card)
         (not= first-look (get-look card)))))

(defn- followed?
  "True when each copy looks as the main card does now and still has its own
  content."
  [world]
  (let [look (get-look (tw/get-shape world :card))]
    (and (changed? world)
         (all-filled? world)
         (every? #(= look (get-look (tw/get-shape world %))) copy-roles))))

(defn- placeholder-back?
  [world role]
  (let [content (get-content world role)]
    (and (some? content)
         (not (ctk/swapped? content))
         (= (:component-id content) (get-component-id world :placeholder)))))

(defn- one-reset?
  [world]
  (and (= 1 (count (filter #(placeholder-back? world %) copy-roles)))
       (= 2 (count (filter #(filled? world %) copy-roles)))))

(defn- enough-filled?
  "Weaker than `all-filled?`: a reload after the reset must not take the
  result of the reader back."
  [world]
  (<= 2 (count (filter #(filled? world %) copy-roles))))

;; --- Events

(defn- open-file
  [world]
  (when-let [{:keys [team-id file-id page-id]} (dm/get-in world [:tour :places :home])]
    [(dcm/go-to-workspace :team-id team-id :file-id file-id :page-id page-id)]))

(defn- select-content
  [world]
  (when-let [id (:id (get-content world :card-1))]
    (when-not (content-selected? world :card-1)
      [(dws/select-shape id)])))

(defn- swap-content
  [world role content-role]
  (let [content (get-content world role)

        {:keys [component-id component-file]} (tw/get-shape world content-role)]
    (when (and (some? content) (some? component-id))
      (dwl/component-swap content component-file component-id false))))

(defn- fill
  "Gives each of the copies `roles` that has no content one of its own."
  [world roles]
  (into []
        (comp (remove #(filled? world %))
              (keep #(swap-content world % (case %
                                             :card-1 :photo
                                             :card-2 :map
                                             :card-3 :hours))))
        roles))

(defn- change-card
  [world]
  (when-let [id (:id (tw/get-shape world :card))]
    (cond-> []
      (not (tw/selected? world :card))
      (conj (dws/select-shape id))

      :always
      (conj (dc/change-fill [id] {:color changed-color :opacity 1} 0)))))

(defn- leave-one-empty
  "Resets the last copy, or fills all but one when the reader has emptied
  more."
  [world]
  (if (all-filled? world)
    [(dwl/reset-components [(:id (get-content world :card-3))])]
    (fill world (rest (remove #(filled? world %) copy-roles)))))

;; --- Views

(def ^:private card-inset
  "Pixels the card of the tour takes at one side of the view: its 352, and a
  gap of 28 at each side of it. At the end, its height is about the same."
  408)

(defn- show
  "Fits the shapes of `roles` in the part of the view that the card of the
  tour leaves free when it stands at `side`."
  [world roles side]
  (when-let [{:keys [width height]} (dm/get-in world [:local :vport])]
    (let [share (mth/min 0.6 (/ card-inset (if (= side :bottom) height width)))
          shift (/ share 2)]
      (camera/glide-to world roles
                       {:scale (- 1 share)
                        :dx    (case side :left (- shift) :right shift 0)
                        :dy    (if (= side :bottom) shift 0)}))))

(defn- open-design
  "The Design tab, without the list to swap from: it stays open after the
  selection it was opened for."
  []
  [(dwly/set-options-mode :design)
   (dwsp/clear-specialized-panel)])

(defn- start-afresh
  "Nothing selected, and the Design tab open."
  [world]
  (cond-> (open-design)
    (seq (:selected world))
    (conj (dws/deselect-all))))

(defn- enter-phone
  [world]
  (conj (start-afresh world) (show world [:phone] :right)))

(defn- enter-swap
  "The step goes on from the selection that the step before asks for."
  [world]
  (-> (open-design)
      (into (select-content world))
      (conj (show world [:phone] :right))))

;; --- Tour

(def ^:private needs
  {:first-filled  {:met? first-filled?
                   :make (fn [world] (fill world [:card-1]))}
   :all-filled    {:met? all-filled?
                   :make (fn [world] (fill world copy-roles))}
   :enough-filled {:met? enough-filled?
                   :make (fn [world] (fill world copy-roles))}})

(def tour
  {:id    :component-swap
   :scene make-scene
   ;; The first step ends as the file opens, with no `:enter` to set the view
   :setup (fn [world]
            [(show world [:kit :phone] :bottom)
             (add-components (:roles world))])
   :needs needs
   :steps
   [{:id        :open
     :place     :dashboard
     :title     (fn [] (tr "tours.component-swap.open.title"))
     :body      (fn [] (tr "tours.component-swap.open.body"))
     :hint      (fn [] (tr "tours.component-swap.open.hint"))
     :anchor    {:file :home}
     :clear     [:kit :phone]
     :placement :right
     :tasks     [{:id    :opened
                  :place :home
                  :label (fn [] (tr "tours.component-swap.open.task"))
                  :done? opened?}]
     :solve     open-file}

    {:id        :look
     :title     (fn [] (tr "tours.component-swap.look.title"))
     :body      (fn [] (tr "tours.component-swap.look.body"))
     :anchor    {:shape :kit}
     :placement :bottom
     :enter     (fn [world]
                  (conj (start-afresh world) (show world [:kit :phone] :bottom)))}

    {:id        :select
     :title     (fn [] (tr "tours.component-swap.select.title"))
     :body      (fn [] (tr "tours.component-swap.select.body"))
     :hint      (fn [] (tr "tours.component-swap.select.hint"))
     :anchor    {:shape :card-1}
     :placement :right
     :enter     enter-phone
     :tasks     [{:id    :selected
                  :label (fn [] (tr "tours.component-swap.select.task"))
                  :done? (fn [world] (content-selected? world :card-1))
                  :latch true}]
     :solve     select-content}

    {:id        :swap
     :title     (fn [] (tr "tours.component-swap.swap.title"))
     :body      (fn [] (tr "tours.component-swap.swap.body"))
     :hint      (fn [] (tr "tours.component-swap.swap.hint"))
     :anchor    {:element "component-pill"}
     :clear     [:card-1]
     :placement :left
     :enter     enter-swap
     :tasks     [{:id    :photo
                  :label (fn [] (tr "tours.component-swap.swap.task"))
                  :done? photo?}]
     :solve     (fn [world] [(swap-content world :card-1 :photo)])}

    {:id        :fill
     :needs     [:first-filled]
     :title     (fn [] (tr "tours.component-swap.fill.title"))
     :body      (fn [] (tr "tours.component-swap.fill.body"))
     :hint      (fn [] (tr "tours.component-swap.fill.hint"))
     :anchor    {:shape :card-2}
     :clear     [:card-3]
     :placement :right
     :enter     enter-phone
     :tasks     [{:id    :second
                  :label (fn [] (tr "tours.component-swap.fill.task-second"))
                  :done? (fn [world] (filled? world :card-2))}
                 {:id    :third
                  :label (fn [] (tr "tours.component-swap.fill.task-third"))
                  :done? (fn [world] (filled? world :card-3))}]
     :solve     (fn [world] (fill world [:card-2 :card-3]))}

    {:id        :change
     :needs     [:all-filled]
     :title     (fn [] (tr "tours.component-swap.change.title"))
     :body      (fn [] (tr "tours.component-swap.change.body"))
     :hint      (fn [] (tr "tours.component-swap.change.hint"))
     :anchor    {:shape :card}
     ;; What the step is about happens in the copies
     :clear     copy-roles
     :placement :left
     :enter     (fn [world]
                  (conj (start-afresh world) (show world [:card :phone] :left)))
     :tasks     [{:id    :changed
                  :label (fn [] (tr "tours.component-swap.change.task-main"))
                  :done? changed?}
                 {:id    :followed
                  :label (fn [] (tr "tours.component-swap.change.task-copies"))
                  :done? followed?}]
     :solve     change-card}

    {:id        :reset
     :needs     [:enough-filled]
     :title     (fn [] (tr "tours.component-swap.reset.title"))
     :body      (fn [] (tr "tours.component-swap.reset.body"))
     :hint      (fn [] (tr "tours.component-swap.reset.hint"))
     :anchor    {:shape :phone}
     :placement :right
     :enter     enter-phone
     :tasks     [{:id    :one-reset
                  :label (fn [] (tr "tours.component-swap.reset.task"))
                  :done? one-reset?}]
     :solve     leave-one-empty}]

   :recap
   {:body  (fn [] (tr "tours.component-swap.recap.body"))
    :enter (fn [world]
             (conj (start-afresh world) (show world [:kit :phone] :bottom)))}})
