;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.logic.copying-and-duplicating-test
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.geom.point :as gpt]
   [app.common.logic.duplicate :as cld]
   [app.common.logic.libraries :as cll]
   [app.common.logic.shapes :as cls]
   [app.common.math :as mth]
   [app.common.pprint :as pp]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.composable.comp.nodes :as n]
   [app.common.test-helpers.composable.comp.runner :as r]
   [app.common.test-helpers.composable.core :as tm]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(t/deftest duplicating-existing-component-nesting-does-not-open-an-expanding-branch
  (let [file     (-> (thf/sample-file :file)
                     (tho/add-simple-component :a :main-a :rect-a)
                     (tho/add-simple-component :other :main-other :rect-other)
                     (tho/add-frame :main-b)
                     (thc/instantiate-component :a :nested-a :parent-label :main-b)
                     (thc/make-component :b :main-b)
                     (thc/instantiate-component :b :copy-b :children-labels [:copy-a])
                     (tho/add-rect :safe))
        nested   (-> (tm/make-situation file)
                     (r/step (n/swap-shape :copy-a :other)) r/settle
                     (r/step (n/nest-copy :copy-b :main-a)) r/settle)
        file     (tm/file nested)
        page     (thf/current-page file)
        objects  (:objects page)
        id       (thi/id :nested-a)
        generate (fn [ids & options]
                   (apply cld/generate-duplicate-changes (pcb/empty-changes)
                          objects page ids (gpt/point 0 0) {(:id file) file}
                          (:data file) (:id file) options))
        refused  (generate #{id})
        mixed    (generate #{id (thi/id :safe)})
        added    (filter #(= :add-obj (:type %)) (:redo-changes mixed))
        outside  (generate #{id} :alt-duplication? true)
        root     (first (filter #(and (= :add-obj (:type %)) (= id (:old-id %)))
                                (:redo-changes outside)))]
    (t/is (empty? (:redo-changes refused)))
    (t/is (= (:data file) (:data (thf/apply-changes file refused))))
    (t/is (not-any? #(= id (:old-id %)) added))
    (t/is (some #(= (thi/id :safe) (:old-id %)) added))
    (t/is (= uuid/zero (get-in root [:obj :parent-id])))))

(defn- setup []
  (-> (thf/sample-file :file1)
      (tho/add-simple-component :simple-1 :frame-simple-1 :rect-simple-1
                                :child-params {:type :rect :fills (ths/sample-fills-color :fill-color "#2152e5") :name "rect-simple-1"})

      (tho/add-frame :frame-composed-1 :name "frame-composed-1")
      (thc/instantiate-component :simple-1 :copy-simple-1 :parent-label :frame-composed-1 :children-labels [:composed-1-simple-1])
      (ths/add-sample-shape :rect-composed-1 :parent-label :frame-composed-1 :fills (ths/sample-fills-color :fill-color "#B1B2B5"))
      (thc/make-component :composed-1 :frame-composed-1)

      (tho/add-frame :frame-composed-2 :name "frame-composed-2")
      (thc/instantiate-component :composed-1 :copy-composed-1-composed-2 :parent-label :frame-composed-2 :children-labels [:composed-1-composed-2])
      (thc/make-component :composed-2 :frame-composed-2)

      (thc/instantiate-component :composed-2 :copy-composed-2)

      (tho/add-frame :frame-composed-3 :name "frame-composed-3")
      (tho/add-group :group-3 :parent-label :frame-composed-3)
      (thc/instantiate-component :composed-2 :copy-composed-1-composed-3 :parent-label :group-3 :children-labels [:composed-1-composed-2])
      (ths/add-sample-shape :circle-composed-3 :parent-label :group-3 :fills (ths/sample-fills-color :fill-color "#B1B2B5"))
      (thc/make-component :composed-3 :frame-composed-3)

      (thc/instantiate-component :composed-3 :copy-composed-3 :children-labels [:composed-2-composed-3])))

(defn- propagate-all-component-changes [file]
  (-> file
      (tho/propagate-component-changes :simple-1)
      (tho/propagate-component-changes :composed-1)
      (tho/propagate-component-changes :composed-2)
      (tho/propagate-component-changes :composed-3)))

(defn- count-shapes [file name color]
  (let [page (thf/current-page file)]
    (->> (vals (:objects page))
         (filter #(and
                   (= (:name %) name)
                   (-> (ths/get-shape-by-id file (:id %))
                       :fills
                       first
                       :fill-color
                       (= color))))
         (count))))

(defn- validate [file validator]
  (validator file)
  file)

;; Related .penpot file: common/test/cases/copying-and-duplicating.penpot
(t/deftest main-and-first-level-copy
  (-> (setup)
      ;; For each main and first level copy:
      ;; - Duplicate it two times.
      (tho/duplicate-shape :frame-simple-1)
      (tho/duplicate-shape :frame-simple-1)
      (tho/duplicate-shape :frame-composed-1)
      (tho/duplicate-shape :frame-composed-1)
      (tho/duplicate-shape :frame-composed-2)
      (tho/duplicate-shape :frame-composed-2)
      (tho/duplicate-shape :frame-composed-3)
      (tho/duplicate-shape :frame-composed-3)
      (tho/duplicate-shape :copy-composed-2)
      (tho/duplicate-shape :copy-composed-2)
      (tho/duplicate-shape :copy-composed-3)
      (tho/duplicate-shape :copy-composed-3)

      ;; - Change color of Simple1 and check propagation to all copies.
      (tho/update-bottom-color :frame-simple-1 "#111111" :propagate-fn propagate-all-component-changes)
      (validate #(t/is (= (count-shapes % "rect-simple-1" "#111111") 18)))
      ;; - Change color of the nearest main and check propagation to duplicated.
      (tho/update-bottom-color :frame-composed-1 "#222222" :propagate-fn propagate-all-component-changes)
      (validate #(t/is (= (count-shapes % "rect-simple-1" "#222222") 15)))
      (tho/update-bottom-color :frame-composed-2 "#333333" :propagate-fn propagate-all-component-changes)
      (validate #(t/is (= (count-shapes % "rect-simple-1" "#333333") 12)))
      (tho/update-bottom-color :frame-composed-3 "#444444" :propagate-fn propagate-all-component-changes)
      (validate #(t/is (= (count-shapes % "rect-simple-1" "#444444") 6)))))

(t/deftest copy-nested-in-main
  (-> (setup)
      ;; For each copy of Simple1 nested in a main, and the group inside Composed3 main:
      ;; - Duplicate it two times, keeping the duplicated inside the same main.    
      (tho/duplicate-shape :copy-simple-1)
      (tho/duplicate-shape :copy-simple-1)
      (tho/duplicate-shape :group-3)
      (tho/duplicate-shape :group-3)

      ;; - Change color of Simple1 and check propagation to all copies.
      (tho/update-bottom-color :frame-simple-1 "#111111" :propagate-fn propagate-all-component-changes)
      (validate #(t/is (= (count-shapes % "rect-simple-1" "#111111") 28)))

      ;; - Change color of the nearest main and check propagation to duplicated.
      (tho/update-bottom-color :frame-composed-1 "#222222" :propagate-fn propagate-all-component-changes)
      (validate #(t/is (= (count-shapes % "rect-simple-1" "#222222") 9)))

      ;; - Change color of the copy you duplicated from, and check that it's NOT PROPAGATED.
      (tho/update-bottom-color :group-3 "#333333" :propagate-fn propagate-all-component-changes)
      (validate #(t/is (= (count-shapes % "rect-simple-1" "#333333") 2)))))

;; ---------------------------------------------------------------------------
;; Flows are duplicated with their frames, but a flow cannot exist without a
;; starting frame. When the copy id is unknown, the flow is omitted.
;; ---------------------------------------------------------------------------

(t/deftest duplicate-frame-with-flow-starts-the-new-flow-at-the-copy
  (let [file     (-> (thf/sample-file :file1)
                     (tho/add-frame :frame1 :name "Frame 1"))
        page     (thf/current-page file)
        frame    (ths/get-shape file :frame1)
        flow-id  (uuid/next)
        file     (assoc-in file
                           [:data :pages-index (:id page) :flows flow-id]
                           {:id flow-id
                            :name "Flow 1"
                            :starting-frame (:id frame)})
        file'    (tho/duplicate-shape file :frame1)
        page'    (thf/current-page file')
        flows    (vals (:flows page'))
        new-flow (first (remove #(= flow-id (:id %)) flows))
        copy-id  (:starting-frame new-flow)]
    (t/is (= 2 (count flows)))
    (t/is (= (:id frame) (:starting-frame (get (:flows page') flow-id))))
    (t/is (contains? (:objects page') copy-id))
    (t/is (not= (:id frame) copy-id))
    (t/is (= :frame (get-in page' [:objects copy-id :type])))))

(t/deftest generate-duplicate-flows-skips-frames-missing-from-the-ids-map
  (let [file    (-> (thf/sample-file :file1)
                    (tho/add-frame :frame1 :name "Frame 1"))
        page    (thf/current-page file)
        frame   (ths/get-shape file :frame1)
        flow-id (uuid/next)
        page    (assoc-in page [:flows flow-id]
                          {:id flow-id
                           :name "Flow 1"
                           :starting-frame (:id frame)})
        changes (cld/generate-duplicate-flows (pcb/empty-changes nil) [frame] page {})]
    (t/is (empty? (:redo-changes changes)))
    (t/is (empty? (:undo-changes changes)))))

;; ---------------------------------------------------------------------------
;; A duplicated main becomes a copy. Its :component-root flag must follow the
;; real parent, whatever main lies under the drop position.
;; ---------------------------------------------------------------------------

(defn- setup-mains-with-nested-board
  "Main A at the page root, and main B holding a child board."
  [file]
  (-> file
      (tho/add-frame :frame-a :x 0 :y 0 :width 100 :height 100)
      (thc/make-component :comp-a :frame-a)

      (tho/add-frame :frame-b :x 500 :y 0 :width 400 :height 400)
      (tho/add-frame :frame-b-child :parent-label :frame-b
                     :x 520 :y 20 :width 300 :height 300)
      (thc/make-component :comp-b :frame-b)))

(defn- duplicate-with-delta
  [file shape-tag delta]
  (let [page    (thf/current-page file)
        shape   (ths/get-shape file shape-tag)
        changes (-> (pcb/empty-changes nil)
                    (cld/generate-duplicate-changes (:objects page)
                                                    page
                                                    #{(:id shape)}
                                                    delta
                                                    {(:id file) file}
                                                    (:data file)
                                                    (:id file))
                    (cld/generate-duplicate-changes-update-indices (:objects page)
                                                                   #{(:id shape)}))]
    (thf/apply-changes file changes :validate? true)))

(defn- find-new-copy
  [file component-tag]
  (let [component-id (thi/id component-tag)]
    (->> (vals (:objects (thf/current-page file)))
         (filter #(and (= component-id (:component-id %))
                       (some? (:shape-ref %))))
         first)))

(t/deftest duplicate-main-over-empty-canvas-gives-root-copy
  (let [file  (-> (thf/sample-file :file1)
                  (setup-mains-with-nested-board)
                  (duplicate-with-delta :frame-a (gpt/point 0 1000)))
        copy  (find-new-copy file :comp-a)]
    (t/is (some? copy))
    (t/is (true? (:component-root copy)))))

(t/deftest duplicate-main-over-child-board-of-other-main-gives-root-copy
  (let [file  (-> (thf/sample-file :file1)
                  (setup-mains-with-nested-board)
                  (duplicate-with-delta :frame-a (gpt/point 540 40)))
        copy  (find-new-copy file :comp-a)]
    (t/is (some? copy))
    (t/is (= uuid/zero (:parent-id copy)))
    (t/is (true? (:component-root copy)))))

(t/deftest duplicate-board-with-main-over-child-board-of-other-main-gives-root-copy
  (let [file  (-> (thf/sample-file :file1)
                  (setup-mains-with-nested-board)
                  (tho/add-frame :board :x 0 :y 200 :width 200 :height 200)
                  (tho/add-frame :frame-c :parent-label :board
                                 :x 10 :y 210 :width 100 :height 100)
                  (thc/make-component :comp-c :frame-c)
                  (duplicate-with-delta :board (gpt/point 530 -170)))
        copy  (find-new-copy file :comp-c)]
    (t/is (some? copy))
    (t/is (not= uuid/zero (:parent-id copy)))
    (t/is (true? (:component-root copy)))))

(t/deftest a-pasted-nested-copy-takes-only-the-overrides-of-the-references-it-skips
  ;; the nested copy of :c2 that a copy of :c3 holds, pasted out of it, refers
  ;; to the main of :c2, whose nested rect overrides its fill; the pasted rect
  ;; shows that fill without overriding it, and keeps no touched set
  (let [file    (-> (thf/sample-file :file1)
                    (tho/add-two-levels-nested-component-with-copy
                     :c1 :main1-root :main1-child
                     :c2 :main2-root :nested-head1
                     :c3 :main3-root :nested-head2 :nested-subhead2
                     :copy3
                     :nested-head1-params {:children-labels [:nested-rect1]}
                     :copy2-root-params {:children-labels [:copy-head2 :copy-subhead2 :copy-rect]})
                    (tho/update-color :nested-rect1 "#111111"))
        page    (thf/current-page file)
        objects (:objects page)
        ids     (cfh/get-children-ids-with-self objects (thi/id :copy-head2))
        copied  (cld/advance-copied-objects file page {(:id file) file}
                                            (select-keys objects ids) [(thi/id :copy-head2)])
        rect    (get copied (thi/id :copy-rect))]
    (t/is (= #{:fill-group} (:touched (get objects (thi/id :nested-rect1)))))
    (t/is (= (thi/id :nested-rect1) (:shape-ref rect)))
    (t/is (not (contains? rect :touched)) (pr-str (:touched rect)))))

;; :copy, moved into the main of :card, holds the constraints that its new
;; parent gives by default, which it overrides none of.
(defn- setup-moved-copy
  [root-params]
  (-> (thf/sample-file :file1)
      (tho/add-simple-component :star :star-main :star-rect :root-params root-params)
      (tho/add-simple-component :card :card-main :card-rect)
      (thc/instantiate-component :star :copy)
      (tm/make-situation)
      (r/step (n/nest-copy :copy :card-main))
      (r/settle)))

(defn- paste-moved-copy
  [situation]
  (let [node   (n/paste-to-root :copy)
        pasted (r/step situation node)]
    (tm/shape-by-id pasted (:new-head (n/applied-result node (tm/file situation) (tm/file pasted))))))

(t/deftest a-copy-pasted-on-the-page-takes-the-constraints-of-its-main
  (let [situation (setup-moved-copy {})
        nested    (tm/resolve-shape situation :copy)
        pasted    (paste-moved-copy situation)]
    (t/is (= [:left :top] ((juxt :constraints-h :constraints-v) nested)))
    (t/is (= uuid/zero (:parent-id pasted)))
    (t/is (= [nil nil] ((juxt :constraints-h :constraints-v) pasted)))
    (t/is (empty? (:touched pasted)))))

(t/deftest a-copy-pasted-on-the-page-keeps-the-constraints-it-overrides
  (let [situation (-> (setup-moved-copy {})
                      (r/step (n/change-property :copy :constraints-h :right))
                      (r/settle))
        pasted    (paste-moved-copy situation)]
    (t/is (= [:right :top] ((juxt :constraints-h :constraints-v) pasted)))
    (t/is (= #{:constraints-group} (:touched pasted)))))

(t/deftest a-resized-copy-pasted-out-of-a-flipped-main-keeps-the-flip-it-showed
  ;; :copy authors its size in the main of :card, and shows the flip of that
  ;; main; pasted on the page nothing around it gives that flip, so it
  ;; becomes its own, and a sync of :star keeps it
  (let [node      (n/paste-to-root :copy)
        situation (-> (setup-moved-copy {})
                      (r/step (n/transform-shape :copy :width 50))
                      (r/settle)
                      (r/step (n/transform-shape :card-main :flip-x nil))
                      (r/settle))
        nested    (tm/resolve-shape situation :copy)
        pasted    (r/step situation node)
        new-head  (:new-head (n/applied-result node (tm/file situation) (tm/file pasted)))
        synced    (-> pasted
                      (r/step (n/change-property :star-main :opacity 0.5))
                      (r/settle)
                      (tm/shape-by-id new-head))]
    (t/is (true? (:flip-x nested)))
    (t/is (= #{:geometry-group} (:touched nested)))
    (t/is (= #{:geometry-group :flip-group} (:touched (tm/shape-by-id pasted new-head))))
    (t/is (= 0.5 (:opacity synced)))
    (t/is (true? (:flip-x synced)))
    (t/is (mth/close? 50 (:width synced)))))
