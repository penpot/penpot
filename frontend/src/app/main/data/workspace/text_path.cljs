;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC

(ns app.main.data.workspace.text-path
  "Lay a text on a curve, edit the curve and take the text off again."
  (:require
   [app.common.data :as d]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.shapes :as gsh]
   [app.common.logic.shapes :as cls]
   [app.common.types.container :as ctn]
   [app.common.types.path :as path]
   [app.common.types.shape :as cts]
   [app.common.types.text-path :as ctxp]
   [app.main.data.changes :as dch]
   [app.main.data.helpers :as dsh]
   [app.main.data.workspace.edition :as dwe]
   [app.main.data.workspace.path :as dwdp]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.undo :as dwu]
   [app.main.data.workspace.wasm-text :as dwwt]
   [app.render-wasm.api :as wasm.api]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

(defn- with-fit
  "Stream of `event` and the box fit of the texts `ids`, as one undo
  step."
  [ids event]
  (let [undo-id (js/Symbol)]
    (rx/concat
     (rx/of (dwu/start-undo-transaction undo-id)
            event)
     (rx/from (map dwwt/fit-text-path-box ids))
     (rx/of (dwu/commit-undo-transaction undo-id)))))

(defn get-attach-pair
  "The text and the shape giving the curve when `shapes` are exactly one
  text and one other non-frame shape, outside component copies."
  [objects shapes]
  (when (= 2 (count shapes))
    (let [text   (d/seek cfh/text-shape? shapes)
          target (d/seek (complement cfh/text-shape?) shapes)]
      (when (and (some? text)
                 (some? target)
                 (not (cfh/frame-shape? target))
                 (not (cfh/group-shape? target))
                 (not (ctxp/has-text-path? text))
                 (not-any? #(ctn/has-any-copy-parent? objects %) shapes))
        [text target]))))

(defn- curve-shape?
  [shape]
  (or (cfh/path-shape? shape) (cfh/bool-shape? shape)))

(defn- get-curve
  [target]
  (if (curve-shape? target)
    (:content target)
    (wasm.api/shape-to-path (:id target))))

(defn can-fill-with-text?
  "Whether text can fill `target`: its outline gives the edges of an
  envelope. Only a path or a bool can have an open outline."
  [target]
  (or (not (curve-shape? target))
      (ctxp/envelope-curve? (:content target))))

(defn attach-text-to-path
  "Lay the selected text on the curve of the other selected shape, or with
  `:envelope` fill that shape with it. The shape is removed: its outline
  now lives in the text."
  ([]
   (attach-text-to-path :follow))
  ([mode]
   (ptk/reify ::attach-text-to-path
     ptk/WatchEvent
     (watch [it state _]
       (let [fdata   (dsh/lookup-file-data state)
             page    (dsh/get-page fdata (:current-page-id state))
             objects (:objects page)
             shapes  (->> (dsh/lookup-selected state) (map objects))]
         (when-let [[text target] (get-attach-pair objects shapes)]
           (when (or (not= mode :envelope) (can-fill-with-text? target))
             (let [curve       (get-curve target)
                   [_ changes] (-> (pcb/empty-changes it (:id page))
                                   (pcb/with-objects objects)
                                   (pcb/update-shapes [(:id text)] #(ctxp/attach % curve mode))
                                   (cls/generate-delete-shapes fdata page objects #{(:id target)} {}))]
               (rx/concat
                (with-fit [(:id text)] (dch/commit-changes changes))
                (rx/of (dws/select-shapes (d/ordered-set (:id text)))))))))))))

(defn generate-detach-changes
  "Changes that lay text `id` flat again and give its curve back as a
  path layer right above it."
  [changes objects id]
  (let [text   (get objects id)
        parent (get objects (:parent-id text))
        index  (inc (d/index-of (:shapes parent) id))
        path   (cts/setup-shape {:type :path
                                 :content (get-in text [:text-path :content])
                                 :parent-id (:parent-id text)
                                 :frame-id (:frame-id text)})]
    (-> changes
        (pcb/with-objects objects)
        (pcb/update-shapes [id] ctxp/detach)
        (pcb/add-object path {:index index}))))

(defn detach-text-from-path
  "Lay text `id` flat again and give its curve back as a path layer
  above it."
  [id]
  (ptk/reify ::detach-text-from-path
    ptk/WatchEvent
    (watch [it state _]
      (let [page-id (:current-page-id state)
            objects (dsh/lookup-page-objects state)]
        (when (ctxp/has-text-path? (get objects id))
          (rx/of (dch/commit-changes
                  (generate-detach-changes (pcb/empty-changes it page-id) objects id))))))))

(defn edit-text-path
  "Open the curve of text `id` in the path editor."
  [id]
  (ptk/reify ::edit-text-path
    ptk/WatchEvent
    (watch [_ state _]
      (when (ctxp/has-text-path? (get (dsh/lookup-page-objects state) id))
        (rx/of (dwe/start-edition-mode id)
               (dwdp/start-path-edit id))))))

(defn toggle-text-path-guide
  "Show or hide the curve of text `id` on the canvas. A view aid: it is
  not saved."
  [id]
  (ptk/reify ::toggle-text-path-guide
    ptk/UpdateEvent
    (update [_ state]
      (update-in state [:workspace-local :visible-text-paths]
                 (fn [ids]
                   (let [ids (or ids #{})]
                     (if (contains? ids id) (disj ids id) (conj ids id))))))))

(defn update-text-path
  "Merge `attrs` (`:start-offset`, `:flip`) into the curve of `ids`."
  [ids attrs]
  (ptk/reify ::update-text-path
    ptk/WatchEvent
    (watch [_ _ _]
      (with-fit ids
        (dwsh/update-shapes ids
                            (fn [shape]
                              (cond-> shape
                                (ctxp/has-text-path? shape)
                                (update :text-path merge attrs))))))))

(defn set-text-path
  "Lay text `id` on the curve of `attrs` (see `ctxp/set-curve`), or lay it
  flat again when `attrs` is nil. Unlike `detach-text-from-path`, the
  curve is not given back as a path layer."
  [id attrs]
  (ptk/reify ::set-text-path
    ptk/WatchEvent
    (watch [_ _ _]
      (if (some? attrs)
        (with-fit [id] (dwsh/update-shapes [id] #(ctxp/set-curve % attrs)))
        (rx/of (dwsh/update-shapes [id] ctxp/detach))))))

(def ^:private arc-rise
  "Height of a new arc, as a share of its width."
  0.2)

(defn- first-line-arc
  "An arc over the first line of text `shape`: it starts and ends at the
  bottom of that line and rises in the middle."
  [{:keys [selrect position-data transform] :as shape}]
  (let [{:keys [x y width height]} selrect
        bottom  (if-let [line (first position-data)]
                  (:y line)
                  (+ y height))
        ;; The middle of a cubic sits at 3/4 of its control points' height.
        lift    (/ (* width arc-rise) 0.75)
        content (path/content
                 [{:command :move-to :params {:x x :y bottom}}
                  {:command :curve-to :params {:c1x x :c1y (- bottom lift)
                                               :c2x (+ x width) :c2y (- bottom lift)
                                               :x (+ x width) :y bottom}}])]
    (if (or (nil? transform) (gmt/unit? transform))
      content
      (path/transform-content content (gmt/transform-in (gsh/shape->center shape) transform)))))

(defn can-put-on-line?
  [objects shape]
  (and (cfh/text-shape? shape)
       (not (ctxp/has-text-path? shape))
       (not (ctn/has-any-copy-parent? objects shape))))

(defn put-text-on-line
  "Lay text `id` on an arc over its first line and open the curve in the
  path editor."
  [id]
  (ptk/reify ::put-text-on-line
    ptk/WatchEvent
    (watch [it state _]
      (let [page-id (:current-page-id state)
            objects (dsh/lookup-page-objects state)
            shape   (get objects id)]
        (when (can-put-on-line? objects shape)
          (let [changes (-> (pcb/empty-changes it page-id)
                            (pcb/with-objects objects)
                            (pcb/update-shapes [id] #(ctxp/attach % (first-line-arc shape))))]
            (rx/concat
             (with-fit [id] (dch/commit-changes changes))
             (rx/of (edit-text-path id)))))))))

(defn- box-edges
  "The top and the bottom edge of the box of text `shape`, both from left
  to right, as one curve."
  [{:keys [selrect transform] :as shape}]
  (let [{:keys [x y width height]} selrect
        right   (+ x width)
        bottom  (+ y height)
        content (path/content
                 [{:command :move-to :params {:x x :y y}}
                  {:command :line-to :params {:x right :y y}}
                  {:command :move-to :params {:x x :y bottom}}
                  {:command :line-to :params {:x right :y bottom}}])]
    (if (or (nil? transform) (gmt/unit? transform))
      content
      (path/transform-content content (gmt/transform-in (gsh/shape->center shape) transform)))))

(defn distort-text
  "Stretch text `id` between the top and bottom edges of its box and open
  them in the path editor: moving their ends distorts the text in
  perspective."
  [id]
  (ptk/reify ::distort-text
    ptk/WatchEvent
    (watch [it state _]
      (let [page-id (:current-page-id state)
            objects (dsh/lookup-page-objects state)
            shape   (get objects id)]
        (when (can-put-on-line? objects shape)
          (let [changes (-> (pcb/empty-changes it page-id)
                            (pcb/with-objects objects)
                            (pcb/update-shapes [id] #(ctxp/attach % (box-edges shape) :envelope)))]
            (rx/concat
             (with-fit [id] (dch/commit-changes changes))
             (rx/of (edit-text-path id)))))))))
