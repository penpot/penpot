;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.shapes.text.viewport-texts-html
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.helpers :as cfh]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes :as gsh]
   [app.common.geom.shapes.text :as gsht]
   [app.common.logging :as log]
   [app.common.math :as mth]
   [app.common.types.component :as ctk]
   [app.common.types.modifiers :as ctm]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.workspace.reflow :as wrf]
   [app.main.data.workspace.texts :as dwt]
   [app.main.fonts :as fonts]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.hooks :as hooks]
   [app.main.ui.shapes.text.html-text :as html]
   [app.util.dom :as dom]
   [app.util.object :as obj]
   [app.util.text-editor :as ted]
   [app.util.text-svg-position :as tsp]
   [promesa.core :as p]
   [rumext.v2 :as mf]))

(defn fix-position
  [shape]
  (if-let [modifiers (:modifiers shape)]
    (let [shape' (gsh/transform-shape shape modifiers)

          old-sr (ctm/safe-size-rect shape)
          new-sr (ctm/safe-size-rect shape')

          ;; We need to remove the movement because the dynamic modifiers will have move it
          deltav (gpt/to-vec (gpt/point new-sr)
                             (gpt/point old-sr))]
      (-> shape
          (gsh/transform-shape (ctm/move modifiers deltav))
          (dissoc :modifiers)))
    shape))

(defn- update-shape-with-content
  [shape content editor-content]
  (cond-> shape
    (and (some? shape) (some? editor-content))
    (assoc :content (d/txt-merge content editor-content))))

(defn- update-with-editor-state
  "Updates the shape with the current state in the editor"
  [shape editor-state]
  (let [content (:content shape)
        editor-content
        (when editor-state
          (-> editor-state
              (ted/get-editor-current-content)
              (ted/export-content)))]

    (update-shape-with-content shape content editor-content)))

(defn- measured-auto-size
  "Measured [width height] of an auto-grow text, or nil when there is nothing
  to resize."
  [{:keys [grow-type migrate]} node]
  (when (contains? #{:auto-height :auto-width} grow-type)
    (let [{:keys [width height]}
          (-> (dom/query node ".paragraph-set")
              (dom/get-bounding-rect))

          width  (mth/ceil width)
          height (mth/ceil height)]
      (when (and (not (mth/almost-zero? width))
                 (not (mth/almost-zero? height))
                 (not migrate))
        [width height]))))

(defn- text-heal
  "How to commit a measured auto-grow text in heal `phase`: nil commits
  nothing, otherwise a map with the commit `:opts`, whether to `:resize?`
  the text and the `:next` heal phase, if any.
  The `:check` phase runs when the page opens. It resizes the text when the
  size drifted, so rounding differences between renderers or browsers are
  not written back on every open. A text with no position-data that did not
  drift gets its position-data only. A heal records no undo step. A resize
  makes the text be measured again at its new box, in the `:settle` phase,
  which is part of the heal too. The `:position` phase commits only the
  position-data, which the renderer needs to draw a text changed by a peer:
  its size is the one its author measures. Without a phase the text is
  committed as usual.
  Known limit: the WebGL and SVG renderers can measure the same text
  differently. When they differ by more than 1px, each page open by a user
  of the other renderer writes the size back. Two browsers on the SVG
  renderer can do the same: a long auto-width line can differ by more than
  1px, and an auto-height text can wrap a line differently."
  [phase shape size]
  (case phase
    :check  (let [drifted? (when-let [[width height] size]
                             (gsht/text-size-drifted? shape width height 1))]
              (when (or drifted? (nil? (:position-data shape)))
                (cond-> {:opts {:save-undo? false}}
                  drifted? (assoc :resize? true :next :settle))))
    :settle {:opts {:save-undo? false} :resize? true}
    :position {:opts {:save-undo? false}}
    {:resize? true}))

(defn- update-text-shape
  "Measure the text and commit its position-data and auto-grow size as
  `text-heal` decides for `phase`. Resolves to the next heal phase, if any."
  [{:keys [id] :as shape} node phase]
  (->> (tsp/calc-position-data node)
       (p/fmap (fn [position-data]
                 (let [;; A page-open check never writes a size laid out
                       ;; with a fallback font
                       size (when-not (and (= :check phase)
                                           (tsp/font-failed? position-data))
                              (measured-auto-size shape node))
                       heal (text-heal phase shape size)
                       opts (:opts heal)]
                   (when (some? heal)
                     ;; At least one paragraph needs to be inside the bounding box
                     (when (gsht/overlaps-position-data? shape position-data)
                       (st/emit! (dwt/update-position-data id position-data opts)))

                     (when-let [[width height] (and (:resize? heal) size)]
                       (st/emit! (dwt/resize-text id width height opts))))

                   (st/emit! (dwt/clean-text-modifier id))
                   (:next heal))))
       ;; Log measurement errors and resolve to nil. The returned promise
       ;; stays pending until the measurement settles, so callers keep the
       ;; text mounted while it is measured.
       (p/merr (fn [cause]
                 (log/error :hint "Could not measure text shape"
                            :shape-id id
                            :cause cause)
                 (p/resolved nil)))))

(defn- update-text-modifier
  [{:keys [grow-type id] :as shape} node]
  (->> (tsp/calc-position-data node)
       (p/fmap (fn [position-data]
                 (let [props {:position-data position-data}]
                   (if (contains? #{:auto-height :auto-width} grow-type)
                     (let [{:keys [width height]} (-> (dom/query node ".paragraph-set") (dom/get-client-size))
                           width (mth/ceil width)
                           height (mth/ceil height)]
                       (if (and (not (mth/almost-zero? width)) (not (mth/almost-zero? height)))
                         (cond-> props
                           (= grow-type :auto-width)
                           (assoc :width width)

                           (or (= grow-type :auto-height) (= grow-type :auto-width))
                           (assoc :height height))
                         props))
                     props))))
       (p/fmap #(st/emit! (dwt/update-text-modifier id %)))))

(mf/defc text-container
  {::mf/wrap-props false
   ::mf/wrap [mf/memo]}
  [props]
  (let [shape       (obj/get props "shape")
        on-update   (obj/get props "on-update")
        phase       (obj/get props "phase")

        ;; `phase` is left out of the deps on purpose: a shape change already
        ;; rebuilds the callback with the current value, and a phase change
        ;; after a measurement must not measure the text again.
        handle-update
        (mf/use-callback
         (mf/deps shape on-update)
         (fn [node]
           (when (some? node)
             (if (some? phase)
               (on-update shape node phase)
               (on-update shape node)))))]

    [:> html/text-shape* {:key (str "shape-" (:id shape))
                          :ref handle-update
                          :shape shape
                          :grow-type (:grow-type shape)}]))

(defn text-properties-equal?
  [shape other]
  (or (identical? shape other)
      (and (= (:grow-type shape) (:grow-type other))
           (= (:content shape) (:content other))
           ;; Check if the position and size is close. If any of these changes the shape has changed
           ;; and if not there is no geometry relevant change
           (mth/close? (dm/get-prop shape :x) (dm/get-prop other :x))
           (mth/close? (dm/get-prop shape :y) (dm/get-prop other :y))
           (mth/close? (dm/get-prop shape :width) (dm/get-prop other :width))
           (mth/close? (dm/get-prop shape :height) (dm/get-prop other :height)))))

(defn- unmeasured-by-peer?
  "True when `new-shape`, a text changed by a peer, came without its
  measurement: it has no position-data, or new content or geometry with the
  old one. This browser may also have put back its own, not saved yet."
  [old-shape new-shape]
  (or (nil? (:position-data new-shape))
      (and (not (text-properties-equal? old-shape new-shape))
           (= (:position-data old-shape) (:position-data new-shape)))))

(defn- measured-by-peer?
  "True when the size of `new-shape` is up to the peer who changed it, whose
  browser sends it now or soon. It is not when the text has no position-data
  because the peer cleared it, as for the texts of a page they do not have
  open, or because it was already missing when this page opened."
  [old-shape new-shape]
  (and (dch/remote-text? new-shape)
       (or (some? (:position-data new-shape))
           (not (or (identical? old-shape new-shape)
                    (some? (:position-data old-shape)))))))

(defn text-changed?
  "True when `new-shape` must be measured, given its previous version and its
  heal `phase`.
  A change that arrives already measured by its author is not measured again:
  two browsers can measure the same text differently, and each would overwrite
  the size of the other."
  [old-shape new-shape phase]
  (or (= :check phase)
      (if (dch/remote-text? new-shape)
        (unmeasured-by-peer? old-shape new-shape)
        (or (not (text-properties-equal? old-shape new-shape))
            ;; When the position data is nil we force to recalculate
            (nil? (:position-data new-shape))))))

(defn copy-heal-phases
  "Auto-grow texts inside a component copy, each in the `:check` heal phase:
  a component sync, also one through a nested main, can give them a stale
  size, so they are measured again when the page opens. Texts of a main are
  never synced. The check runs on every mount of `viewport-texts`: a page
  open, a version change, and the end of read-only mode (Inspect, save-lock
  release), which unmounts it."
  [text-shapes]
  (into {}
        (comp (map val)
              (filter (comp #{:auto-width :auto-height} :grow-type))
              (filter ctk/in-component-copy?)
              (map (fn [{:keys [id]}] [id :check])))
        text-shapes))

(mf/defc text-changes-renderer
  {::mf/wrap-props false}
  [props]
  (let [text-shapes      (unchecked-get props "text-shapes")

        prev-text-shapes (hooks/use-previous text-shapes)

        ;; We store in the state the texts still pending to be calculated so we can
        ;; get its position
        pending-update* (mf/use-state {})
        pending-update  (deref pending-update*)

        ;; Heal phase per text id. Auto-grow texts in copies start in
        ;; `:check` and are measured on page open: a sync while their page was
        ;; closed can give them a stale size. A text in `:settle` waits for
        ;; its heal resize to change the shape, which measures it again.
        phases*         (mf/use-state #(copy-heal-phases text-shapes))
        phases          (deref phases*)

        text-change?
        (fn [id]
          (text-changed? (get prev-text-shapes id)
                         (get text-shapes id)
                         (get phases id)))

        changed-texts
        (mf/with-memo [text-shapes pending-update phases]
          (let [pending-shapes (into #{} (vals pending-update))]
            (->> (keys text-shapes)
                 (filter (fn [id]
                           (or (contains? pending-shapes id)
                               (text-change? id))))
                 (map (d/getf text-shapes)))))

        handle-update-shape
        (mf/use-fn
         (fn [shape node phase]
           ;; Unique to indentify the pending state
           (let [uid (uuid/next)
                 id  (:id shape)]
             (swap! pending-update* assoc uid id)
             ;; Callback refs run at the DOM commit boundary. Track the exact
             ;; measurement promise from that acknowledgement; any resize it
             ;; schedules owns the following task in the chain.
             (wrf/run-pending!
              :text-measure
              [id]
              #(-> (update-text-shape shape node phase)
                   (p/then (fn [next-phase]
                             (swap! phases* (fn [phases]
                                              (if next-phase
                                                (assoc phases id next-phase)
                                                (dissoc phases id))))))
                   (p/finally (fn []
                                (swap! pending-update* dissoc uid))))))))]

    [:.text-changes-renderer
     (for [{:keys [id] :as shape} changed-texts]
       [:& text-container {:key (dm/str "text-container-" id)
                           :shape shape
                           :phase (or (get phases id)
                                      (when (measured-by-peer? (get prev-text-shapes id) shape)
                                        :position))
                           :on-update handle-update-shape}])]))

(mf/defc text-modifiers-renderer
  {::mf/wrap-props false}
  [props]
  (let [text-shapes (-> (obj/get props "text-shapes")
                        (update-vals fix-position))

        prev-text-shapes (hooks/use-previous text-shapes)

        text-change?
        (fn [id]
          (let [new-shape (get text-shapes id)
                old-shape (get prev-text-shapes id)]
            (and
             (some? new-shape)
             (some? old-shape)
             (not (text-properties-equal? old-shape new-shape)))))

        changed-texts
        (mf/use-memo
         (mf/deps text-shapes)
         #(->> (keys text-shapes)
               (filter text-change?)
               (map (d/getf text-shapes))))

        handle-update-shape (mf/use-callback update-text-modifier)]

    [:.text-changes-renderer
     (for [{:keys [id] :as shape} changed-texts]
       [:& text-container {:key (dm/str "text-container-" id)
                           :shape shape
                           :on-update handle-update-shape}])]))

(mf/defc viewport-text-editing
  {::mf/wrap-props false
   ::mf/wrap [mf/memo]}
  [props]
  (let [shape   (obj/get props "shape")
        shape-id (:id shape)

        workspace-editor-state (mf/deref refs/workspace-editor-state)

        editor-state (get workspace-editor-state shape-id)

        text-modifier-ref
        (mf/use-memo (mf/deps shape-id) #(refs/workspace-text-modifier-by-id shape-id))

        text-modifier
        (mf/deref text-modifier-ref)

        shape (cond-> shape
                (some? editor-state)
                (update-with-editor-state editor-state))

        ;; When we have a text with grow-type :auto-height or :auto-height we need to check the correct height
        ;; otherwise the center alignment will break
        shape
        (if (some? text-modifier)
          (let [{:keys [width height]} (dwt/apply-text-modifier shape text-modifier)]
            (assoc shape :width width :height height))
          shape)

        shape (hooks/use-equal-memo shape)

        handle-update-shape (mf/use-callback update-text-modifier)]

    (mf/use-effect
     (mf/deps (:id shape))
     (fn []
       #(st/emit! (dwt/remove-text-modifier (:id shape)))))

    [:& text-container {:shape shape
                        :on-update handle-update-shape}]))

(defn check-props
  [new-props old-props]
  (and (identical? (unchecked-get new-props "objects")
                   (unchecked-get old-props "objects"))
       (identical? (unchecked-get new-props "modifiers")
                   (unchecked-get old-props "modifiers"))
       (= (unchecked-get new-props "edition")
          (unchecked-get old-props "edition"))))

(mf/defc viewport-texts
  {::mf/wrap-props false
   ::mf/wrap [#(mf/memo' % check-props)]}
  [props]
  (let [objects   (obj/get props "objects")
        edition   (obj/get props "edition")
        modifiers (obj/get props "modifiers")

        text-shapes
        (mf/use-memo
         (mf/deps objects)
         (fn []
           (into {} (filter (comp cfh/text-shape? second)) objects)))

        text-shapes
        (hooks/use-equal-memo text-shapes)

        editing-shape (mf/use-memo
                       (mf/deps text-shapes edition)
                       #(get text-shapes edition))

        editing-shape
        (hooks/use-equal-memo editing-shape)

        text-shapes-changes
        (mf/use-memo
         (mf/deps text-shapes edition)
         (fn []
           (-> text-shapes
               (dissoc edition))))

        text-shapes-modifiers
        (mf/use-memo
         (mf/deps modifiers text-shapes)
         (fn []
           (into {}
                 (keep (fn [[id modifiers]]
                         (when-let [shape (get text-shapes id)]
                           (vector id (d/patch-object shape modifiers)))))
                 modifiers)))]

    ;; We only need the effect to run on "mount" because the next fonts will be changed when the texts are
    ;; edited
    (mf/use-effect
     (fn []
       (let [text-nodes (->> text-shapes (vals) (mapcat #(txt/node-seq txt/is-text-node? (:content %))))
             fonts (into #{} (keep :font-id) text-nodes)]
         (run! fonts/ensure-loaded! fonts))))

    [:*
     (when editing-shape
       [:& viewport-text-editing {:shape editing-shape}])

     [:& text-modifiers-renderer {:text-shapes text-shapes-modifiers}]
     [:& text-changes-renderer {:text-shapes text-shapes-changes}]]))
