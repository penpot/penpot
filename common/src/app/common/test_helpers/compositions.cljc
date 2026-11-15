;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.test-helpers.compositions
  (:require
   [app.common.data :as d]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes :as gsh]
   [app.common.logic.duplicate :as cld]
   [app.common.logic.libraries :as cll]
   [app.common.logic.shapes :as cls]
   [app.common.logic.swap :as clsw]
   [app.common.logic.variants :as clv]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.types.component :as ctk]
   [app.common.types.container :as ctn]
   [app.common.types.shape :as cts]
   [app.common.types.shape.layout :as ctl]
   [app.common.types.text :as txt]))

;; ----- File building

(defn add-rect
  [file rect-label & {:keys [] :as params}]
  ;; Generated shape tree:
  ;; :rect-label [:type :rect :name Rect1]
  (ths/add-sample-shape file rect-label
                        (merge {:type :rect
                                :name "Rect1"}
                               params)))

(defn add-text
  [file text-label content & {:keys [text-params] :as text}]
  (let [shape (-> (cts/setup-shape {:type :text :x 0 :y 0})
                  (update :content txt/change-text content))]
    (ths/add-sample-shape file text-label
                          (merge shape
                                 text-params))))

(defn add-frame
  [file frame-label & {:keys [] :as params}]
  ;; Generated shape tree:
  ;; :frame-label [:type :frame :name Frame1]
  (ths/add-sample-shape file frame-label
                        (merge {:type :frame
                                :name "Frame1"}
                               params)))

(defn add-group
  [file group-label & {:keys [] :as params}]
  ;; Generated shape tree:
  ;; :group-label [:type :group :name Group1]
  (ths/add-sample-shape file group-label
                        (merge {:type :group
                                :name "Group1"}
                               params)))

(defn fit-group
  "Fit the group `group-label` to its children, as the editor does once
  they are in it."
  [file group-label]
  (thf/apply-changes file {:redo-changes [{:type    :reg-objects
                                           :page-id (:id (thf/current-page file))
                                           :shapes  [(thi/id group-label)]}]}))

(defn add-frame-with-child
  [file frame-label child-label & {:keys [frame-params child-params]}]
  ;; Generated shape tree:
  ;; :frame-label [:name Frame1]
  ;;     :child-label [:name Rect1]
  (-> file
      (add-frame frame-label frame-params)
      (ths/add-sample-shape child-label
                            (merge {:type :rect
                                    :name "Rect1"
                                    :parent-label frame-label}
                                   child-params))))

(defn add-frame-with-text
  [file frame-label child-label text & {:keys [frame-params child-params]}]
  (let [;; the geometry `child-params` gives goes into the setup, which derives
        ;; the shape's corners from it
        shape (-> (cts/setup-shape (merge {:type :text :x 0 :y 0 :grow-type :auto-width}
                                          (select-keys child-params [:x :y :width :height])))
                  (update :content txt/change-text text)
                  (assoc :position-data nil
                         :parent-label frame-label))]
    (-> file
        (add-frame frame-label frame-params)
        (ths/add-sample-shape child-label
                              (merge shape
                                     child-params)))))

(defn add-grid-frame
  [file frame-label & {:keys [] :as params}]
  ;; Generated shape tree:
  ;; :frame-label [:name Frame1 :layout :grid], with no rows, columns or cells
  (add-frame file frame-label (merge {:layout :grid
                                      :layout-grid-dir :row
                                      :layout-grid-rows []
                                      :layout-grid-columns []
                                      :layout-grid-cells {}}
                                     params)))

(defn place-in-grid-columns
  "Give the grid frame `frame-label` one row and `columns` flex columns, and
   put each child of it in `labels-by-column` (1-based column -> label) in
   the cell of that column."
  [file frame-label columns labels-by-column]
  (let [frame (reduce (fn [frame _] (ctl/add-grid-column frame {:type :flex :value 1}))
                      (ctl/add-grid-row (ths/get-shape file frame-label) {:type :flex :value 1})
                      (range columns))
        cells (reduce-kv (fn [cells column label]
                           (let [[id _] (d/seek #(= column (:column (val %))) cells)]
                             (assoc-in cells [id :shapes] [(thi/id label)])))
                         (:layout-grid-cells frame)
                         labels-by-column)]
    (-> file
        (ths/update-shape frame-label :layout-grid-rows (:layout-grid-rows frame))
        (ths/update-shape frame-label :layout-grid-columns (:layout-grid-columns frame))
        (ths/update-shape frame-label :layout-grid-cells cells))))

(defn add-minimal-component
  [file component-label root-label
   & {:keys [component-params root-params]}]
  ;; Generated shape tree:
  ;; {:root-label} [:name Frame1]    # [Component :component-label]
  (-> file
      (add-frame root-label root-params)
      (thc/make-component component-label root-label component-params)))

(defn add-minimal-component-with-copy
  [file component-label main-root-label copy-root-label
   & {:keys [component-params main-root-params copy-root-params]}]
  ;; Generated shape tree:
  ;; {:main-root-label} [:name Frame1]    # [Component :component-label]
  ;; :copy-root-label [:name Frame1] #--> [Component :component-label] :main-root-label
  (-> file
      (add-minimal-component component-label
                             main-root-label
                             :component-params component-params
                             :root-params main-root-params)
      (thc/instantiate-component component-label copy-root-label copy-root-params)))

(defn add-simple-component
  [file component-label root-label child-label
   & {:keys [component-params root-params child-params]}]
  ;; Generated shape tree:
  ;; {:root-label} [:name Frame1]    # [Component :component-label]
  ;;     :child-label [:name Rect1]
  (-> file
      (add-frame-with-child root-label child-label :frame-params root-params :child-params child-params)
      (thc/make-component component-label root-label component-params)))

(defn add-simple-component-with-copy
  [file component-label main-root-label main-child-label copy-root-label
   & {:keys [component-params main-root-params main-child-params copy-root-params]}]
  ;; Generated shape tree:
  ;; {:main-root-label} [:name Frame1]       # [Component :component-label]
  ;;     :main-child-label [:name Rect1]
  ;;
  ;; :copy-root-label [:name Frame1]         #--> [Component :component-label] :main-root-label
  ;;     <no-label> [:name Rect1]            ---> :main-child-label
  (-> file
      (add-simple-component component-label
                            main-root-label
                            main-child-label
                            :component-params component-params
                            :root-params main-root-params
                            :child-params main-child-params)
      (thc/instantiate-component component-label copy-root-label copy-root-params)))

(defn add-component-with-many-children
  [file component-label root-label child-labels
   & {:keys [component-params root-params child-params-list]}]
  ;; Generated shape tree:
  ;; {:root-label} [:name Frame1]            # [Component :component-label]
  ;;     :child1-label [:name Rect1]
  ;;     :child2-label [:name Rect2]
  ;;     :child3-label [:name Rect3]
  (as-> file $
    (add-frame $ root-label root-params)
    (reduce (fn [file [index [label params]]]
              (ths/add-sample-shape file
                                    label
                                    (merge {:type :rect
                                            :name (str "Rect" (inc index))
                                            :parent-label root-label}
                                           params)))
            $
            (d/enumerate (d/zip-all child-labels child-params-list)))
    (thc/make-component $ component-label root-label component-params)))

(defn add-component-with-many-children-and-copy
  [file component-label main-root-label main-child-labels copy-root-label
   & {:keys [component-params main-root-params main-child-params-list copy-root-params]}]
  ;; Generated shape tree:
  ;;  {:root-label} [:name Frame1]            # [Component :component-label]
  ;;      :child1-label [:name Rect1]
  ;;      :child2-label [:name Rect2]
  ;;      :child3-label [:name Rect3]
  ;;
  ;;  :copy-root-label [:name Frame1]         #--> [Component :component-label] :root-label
  ;;      <no-label> [:name Rect1]            ---> :child1-label
  ;;      <no-label> [:name Rect2]            ---> :child2-label
  ;;      <no-label> [:name Rect3]            ---> :child3-label
  (-> file
      (add-component-with-many-children component-label
                                        main-root-label
                                        main-child-labels
                                        :component-params component-params
                                        :root-params main-root-params
                                        :child-params-list main-child-params-list)
      (thc/instantiate-component component-label copy-root-label copy-root-params)))

(defn add-nested-component
  [file
   component1-label main1-root-label main1-child-label
   component2-label main2-root-label nested-head-label
   & {:keys [component1-params root1-params main1-child-params
             component2-params main2-root-params nested-head-params]}]
  ;; Generated shape tree:
  ;; {:main1-root-label} [:name Frame1]      # [Component :component1-label]
  ;;     :main1-child-label [:name Rect1]
  ;;
  ;; {:main2-root-label} [:name Frame2]      # [Component :component2-label]
  ;;     :nested-head-label [:name Frame1]   @--> [Component :component1-label] :main1-root-label
  ;;         <no-label> [:name Rect1]        ---> :main1-child-label
  (-> file
      (add-simple-component component1-label
                            main1-root-label
                            main1-child-label
                            :component-params component1-params
                            :root-params root1-params
                            :child-params main1-child-params)
      (add-frame main2-root-label (merge {:name "Frame2"}
                                         main2-root-params))
      (thc/instantiate-component component1-label
                                 nested-head-label
                                 (assoc nested-head-params
                                        :parent-label main2-root-label))
      (thc/make-component component2-label
                          main2-root-label
                          component2-params)))

(defn add-nested-component-with-copy
  [file
   component1-label main1-root-label main1-child-label
   component2-label main2-root-label nested-head-label
   copy2-root-label
   & {:keys [component1-params root1-params main1-child-params
             component2-params main2-root-params nested-head-params
             copy2-root-params]}]
  ;; Generated shape tree:
  ;; {:main1-root-label} [:name Frame1]      # [Component :component1-label]
  ;;     :main1-child-label [:name Rect1]
  ;;
  ;; {:main2-root-label} [:name Frame2]      # [Component :component2-label]
  ;;     :nested-head-label [:name Frame1]   @--> [Component :component1-label] :main1-root-label
  ;;         <no-label> [:name Rect1]        ---> :main1-child-label
  ;;
  ;; :copy2-label [:name Frame2]             #--> [Component :component2-label] :main2-root-label
  ;;     <no-label> [:name Frame1]           @--> [Component :component1-label] :nested-head-label
  ;;         <no-label> [:name Rect1]        ---> <no-label>
  (-> file
      (add-nested-component component1-label
                            main1-root-label
                            main1-child-label
                            component2-label
                            main2-root-label
                            nested-head-label
                            :component1-params component1-params
                            :root1-params root1-params
                            :main1-child-params main1-child-params
                            :component2-params component2-params
                            :main2-root-params main2-root-params
                            :nested-head-params nested-head-params)
      (thc/instantiate-component component2-label copy2-root-label copy2-root-params)))

(defn add-two-levels-nested-component
  [file
   component1-label main1-root-label main1-child-label
   component2-label main2-root-label nested-head1-label
   component3-label main3-root-label nested-head2-label nested-subhead2-label
   & {:keys [component1-params root1-params main1-child-params
             component2-params main2-root-params nested-head1-params
             component3-params main3-root-params nested-head2-params]}]
  ;; Generated shape tree:
  ;; {:main1-root-label} [:name Frame1]            # [Component :component1-label]
  ;;     :main1-child-label [:name Rect1]
  ;;
  ;; {:main2-root-label} [:name Frame2]            # [Component :component2-label]
  ;;     :nested-head1-label [:name Frame1]        @--> [Component :component1-label] :main1-root-label
  ;;         <no-label> [:name Rect1]              ---> :main1-child-label
  ;;
  ;; {:main3-root-label} [:name Frame3]            # [Component :component3-label]
  ;;     :nested-head2-label [:name Frame2]        @--> [Component :component2-label] :main2-root-label
  ;;         :nested-subhead2-label [:name Frame1] @--> [Component :component1-label] :main1-root-label
  ;;             <no-label> [:name Rect1]          ---> :main1-child-label
  (-> file
      (add-simple-component component1-label
                            main1-root-label
                            main1-child-label
                            :component-params component1-params
                            :root-params root1-params
                            :child-params main1-child-params)
      (add-frame main2-root-label (merge {:name "Frame2"}
                                         main2-root-params))
      (thc/instantiate-component component1-label
                                 nested-head1-label
                                 (assoc nested-head1-params
                                        :parent-label main2-root-label))
      (thc/make-component component2-label
                          main2-root-label
                          component2-params)
      (add-frame main3-root-label (merge {:name "Frame3"}
                                         main3-root-params))
      (thc/instantiate-component component2-label
                                 nested-head2-label
                                 (assoc nested-head2-params
                                        :parent-label main3-root-label
                                        :children-labels [nested-subhead2-label]))
      (thc/make-component component3-label
                          main3-root-label
                          component3-params)))

(defn add-two-levels-nested-component-with-copy
  [file
   component1-label main1-root-label main1-child-label
   component2-label main2-root-label nested-head1-label
   component3-label main3-root-label nested-head2-label nested-subhead2-label
   copy2-root-label
   & {:keys [component1-params root1-params main1-child-params
             component2-params main2-root-params nested-head1-params
             component3-params main3-root-params nested-head2-params
             copy2-root-params]}]
  ;; Generated shape tree:
  ;; {:main1-root-label} [:name Frame1]            # [Component :component1-label]
  ;;     :main1-child-label [:name Rect1]
  ;;
  ;; {:main2-root-label} [:name Frame2]            # [Component :component2-label]
  ;;     :nested-head1-label [:name Frame1]        @--> [Component :component1-label] :main1-root-label
  ;;         <no-label> [:name Rect1]              ---> :main1-child-label
  ;;
  ;; {:main3-root-label} [:name Frame3]            # [Component :component3-label]
  ;;     :nested-head2-label [:name Frame2]        @--> [Component :component2-label] :main2-root-label
  ;;         :nested-subhead2-label [:name Frame1] @--> [Component :component1-label] :main1-root-label
  ;;             <no-label> [:name Rect1]          ---> :main1-child-label
  ;;
  ;; :copy2-label [:name Frame3]                   #--> [Component :component3-label] :main3-root-label
  ;;     <no-label> [:name Frame2]                 @--> [Component :component2-label] :nested-head2-label
  ;;         <no-label> [:name Frame1]             @--> [Component :component1-label] :nested-subhead2-label
  ;;             <no-label> [:name Rect1]          ---> <no-label>
  (-> file
      (add-two-levels-nested-component component1-label
                                       main1-root-label
                                       main1-child-label
                                       component2-label
                                       main2-root-label
                                       nested-head1-label
                                       component3-label
                                       main3-root-label
                                       nested-head2-label
                                       nested-subhead2-label
                                       :component1-params component1-params
                                       :root1-params root1-params
                                       :main1-child-params main1-child-params
                                       :component2-params component2-params
                                       :main2-root-params main2-root-params
                                       :nested-head1-params nested-head1-params
                                       :component3-params component3-params
                                       :main3-root-params main3-root-params
                                       :nested-head2-params nested-head2-params)
      (thc/instantiate-component component3-label copy2-root-label copy2-root-params)))

;; ----- Getters

(defn bottom-shape-by-id
  "Get the deepest descendant of a shape by id"
  [file id & {:keys [page-label]}]
  (let [shape (ths/get-shape-by-id file id :page-label page-label)]
    (if (some? (:shapes shape))
      (let [child-id (-> (:shapes shape)
                         first)]
        (bottom-shape-by-id file child-id :page-label page-label))
      shape)))

(defn bottom-shape
  "Get the deepest descendant of a shape by tag"
  [file tag & {:keys [page-label]}]
  (let [shape (ths/get-shape file tag :page-label page-label)]
    (bottom-shape-by-id file (:id shape) :page-label page-label)))

(defn bottom-fill-color
  "Get the first fill color of the deepest descendant of a shape by tag"
  [file tag & {:keys [page-label]}]
  (-> (bottom-shape file tag :page-label page-label)
      :fills
      first
      :fill-color))

;; ----- File modifiers

(defn propagate-component-changes
  "Propagates the component changes for component specified by component-tag"
  [file component-tag]
  (let [file-id (:id file)

        changes (-> (pcb/empty-changes)
                    (cll/generate-sync-file-changes
                     nil
                     :components
                     file-id
                     (:id (thc/get-component  file component-tag))
                     file-id
                     {file-id file}
                     file-id))]
    (thf/apply-changes file changes :validate? false)))

(defn swap-component-
  "Swap the specified shape by the component specified by component-tag. With
  `as-slot?`, store the swap the way files older than the feature
  components/swap-group do."
  [file shape component-tag & {:keys [page-label propagate-fn keep-touched? new-shape-label library as-slot?]}]
  (let [page    (if page-label
                  (thf/get-page file page-label)
                  (thf/current-page file))
        libraries (cond-> {(:id file) file}
                    (some? library)
                    (assoc (:id library) library))
        library   (or library file)
        slot      (when as-slot? (thc/swap-slot-of file libraries shape))

        orig-shapes (when keep-touched? (cfh/get-children-with-self (:objects page) (:id shape)))

        keep-props-values (select-keys shape ctk/swap-keep-attrs)

        [new-shape _all-parents changes]
        (clsw/generate-component-swap (pcb/empty-changes)
                                      (:objects page)
                                      shape
                                      (:data library)
                                      page
                                      libraries
                                      (->  (thc/get-component library component-tag)
                                           :id)
                                      0
                                      nil
                                      keep-props-values
                                      (true? keep-touched?))

        [changes _] (if keep-touched?
                      (clv/generate-keep-touched changes new-shape shape orig-shapes page libraries (:data file))
                      [changes nil])

        changes (cll/generate-main-propagation changes (:id file) libraries)

        ;; the old form does not validate any more
        file' (cond-> (thf/apply-changes file changes :validate? (not as-slot?))
                as-slot?
                (thc/store-swap-as-slot libraries (:id new-shape) slot))]
    (when new-shape-label
      (thi/rm-id! (:id new-shape))
      (thi/set-id! new-shape-label (:id new-shape)))
    (if propagate-fn
      (cond-> (propagate-fn file')
        (not as-slot?) (thf/validate-file!))
      file')))

(defn swap-component-in-shape
  [file shape-tag component-tag & {:keys [page-label propagate-fn keep-touched? new-shape-label library as-slot?]}]
  (swap-component- file (ths/get-shape file shape-tag :page-label page-label)
                   component-tag
                   :page-label page-label
                   :propagate-fn propagate-fn
                   :keep-touched? keep-touched?
                   :new-shape-label new-shape-label
                   :library library
                   :as-slot? as-slot?))

(defn swap-component-in-first-child
  [file shape-tag component-tag & {:keys [page-label propagate-fn library as-slot?]}]
  (let [first-child-id (->> (ths/get-shape file shape-tag :page-label page-label)
                            :shapes
                            first)]
    (swap-component- file
                     (ths/get-shape-by-id file first-child-id :page-label page-label)
                     component-tag
                     :page-label page-label
                     :propagate-fn propagate-fn
                     :library library
                     :as-slot? as-slot?)))

(defn change-shape
  "Applies `update-fn` to the shape identified by shape-tag. With
  `ignore-touched` the change is not an override, as when a layout changes it."
  [file shape-tag update-fn & {:keys [ignore-touched]}]
  (let [page (thf/current-page file)]
    (thf/apply-changes
     file
     (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                 #{(thi/id shape-tag)}
                                 update-fn
                                 (:objects page)
                                 {:ignore-touched ignore-touched}))))

(defn move-shape-tree
  "Moves the shape identified by shape-tag and its children by `delta`. With
  `ignore-touched` the move is not an override, as when a layout moves it."
  [file shape-tag delta & {:keys [ignore-touched]}]
  (let [page    (thf/current-page file)
        objects (:objects page)]
    (thf/apply-changes
     file
     (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                 (cfh/get-children-ids-with-self objects (thi/id shape-tag))
                                 #(gsh/move % delta)
                                 objects
                                 {:ignore-touched ignore-touched}))))

(defn update-color
  "Update the first fill color for the shape identified by shape-tag"
  [file shape-tag color & {:keys [page-label propagate-fn]}]
  (let [page (if page-label
               (thf/get-page file page-label)
               (thf/current-page file))
        changes
        (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                    #{(:id (ths/get-shape file shape-tag :page-label page-label))}
                                    (fn [shape]
                                      (assoc shape :fills (ths/sample-fills-color :fill-color color)))
                                    (:objects page)
                                    {})
        file' (thf/apply-changes file changes :validate? (not propagate-fn))]
    (if propagate-fn
      (-> (propagate-fn file')
          (thf/validate-file!))
      file')))

(defn update-bottom-color
  "Update the first fill color of the deepest descendant for the shape identified by shape-tag"
  [file shape-tag color & {:keys [page-label propagate-fn]}]
  (let [page (if page-label
               (thf/get-page file page-label)
               (thf/current-page file))
        changes
        (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                    #{(:id (bottom-shape file shape-tag :page-label page-label))}
                                    (fn [shape]
                                      (assoc shape :fills (ths/sample-fills-color :fill-color color)))
                                    (:objects page)
                                    {})
        file' (thf/apply-changes file changes :validate? (not propagate-fn))]
    (if propagate-fn
      (-> (propagate-fn file')
          (thf/validate-file!))
      file')))

(defn reset-overrides [file shape & {:keys [page-label propagate-fn]}]
  (let [page (if page-label
               (thf/get-page file page-label)
               (thf/current-page file))
        container (ctn/make-container page :page)
        file-id   (:id file)
        changes   (-> (pcb/empty-changes)
                      (cll/generate-reset-component
                       file
                       {file-id file}
                       (ctn/make-container container :page)
                       (:id shape)))
        file' (thf/apply-changes file changes :validate? (not propagate-fn))]
    (if propagate-fn
      (-> (propagate-fn file')
          (thf/validate-file!))
      file')))

(defn reset-overrides-in-first-child [file shape-tag & {:keys [page-label propagate-fn]}]
  (let [first-child-id (->>
                        (ths/get-shape file shape-tag :page-label page-label)
                        :shapes
                        first)
        shape (ths/get-shape-by-id file first-child-id :page-label page-label)]
    (reset-overrides file shape :page-label page-label :propagate-fn propagate-fn)))

(defn delete-shape [file shape-tag & {:keys [page-label propagate-fn]}]
  (let [page (if page-label
               (thf/get-page file page-label)
               (thf/current-page file))
        [_ changes] (cls/generate-delete-shapes (pcb/empty-changes nil (:id page))
                                                file
                                                page
                                                (:objects page)
                                                #{(-> (ths/get-shape file shape-tag :page-label page-label)
                                                      :id)}
                                                {})
        file' (thf/apply-changes file changes :validate? (not propagate-fn))]
    (if propagate-fn
      (-> (propagate-fn file')
          (thf/validate-file!))
      file')))

(defn duplicate-shape [file shape-tag & {:keys [page-label propagate-fn]}]
  (let [page (if page-label
               (thf/get-page file page-label)
               (thf/current-page file))
        shape (ths/get-shape file shape-tag :page-label page-label)
        changes
        (-> (pcb/empty-changes nil)
            (cld/generate-duplicate-changes (:objects page)         ;; objects
                                            page                    ;; page
                                            #{(:id shape)}          ;; ids
                                            (gpt/point 0 0)         ;; delta
                                            {(:id  file) file}      ;; libraries
                                            (:data file)            ;; library-data
                                            (:id file))             ;; file-id
            (cld/generate-duplicate-changes-update-indices (:objects page)  ;; objects
                                                           #{(:id shape)}))
        file' (thf/apply-changes file changes :validate? (not propagate-fn))]
    (if propagate-fn
      (-> (propagate-fn file')
          (thf/validate-file!))
      file')))

