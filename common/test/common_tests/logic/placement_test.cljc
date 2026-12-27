;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.logic.placement-test
  (:require
   [app.common.files.helpers :as cfh]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.modifiers :as gm]
   [app.common.geom.point :as gpt]
   [app.common.logic.placement :as clp]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.types.component :as ctk]
   [app.common.types.modifiers :as ctm]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(defn- setup
  []
  (let [file (-> (thf/sample-file :file1)
                 (tho/add-frame :board)
                 (tho/add-nested-component-with-copy :component1 :main1-root :main1-child
                                                     :component2 :main2-root :nested-head
                                                     :copy2-root
                                                     :copy2-root-params {:parent-label :board}))]
    (:objects (thf/current-page file))))

(defn- matrix
  "The matrix of `op`: `[:move x y]`, `[:scale x y]` from the origin, or
   `[:none]`."
  [[type x y]]
  (case type
    :move  (gmt/translate-matrix (gpt/point x y))
    :scale (gmt/scale-matrix (gpt/point x y))
    :none  (gmt/matrix)))

(defn- modifiers
  "The modifiers of `op` (see `matrix`)."
  [[type x y]]
  (case type
    :move  (ctm/move-modifiers x y)
    :scale (ctm/resize-modifiers (gpt/point x y) (gpt/point 0 0))
    :none  (ctm/empty)))

(defn- ignore-trees
  "The ignore tree of `ops`, a map of shape ids to operations (see
   `matrix`), from the matrices of the WASM renderer and from the
   modifiers of the SVG renderer."
  [objects ops]
  {:matrices  (clp/calculate-ignore-tree objects (keys ops)
                                         (clp/matrices-transform (update-vals ops matrix) nil))
   :modifiers (clp/calculate-ignore-tree objects (keys ops)
                                         (clp/modifiers-transform
                                          (update-vals ops (fn [op] {:modifiers (modifiers op)}))))})

(defn- moved
  "`ids` moved together."
  [ids]
  (zipmap ids (repeat [:move 10 20])))

(defn- copy-ids
  [objects]
  (->> (cfh/get-children-ids-with-self objects (thi/id :copy2-root))
       (filter #(ctk/in-component-copy? (get objects %)))))

(t/deftest moving-a-board-keeps-its-copies-untouched
  (let [objects (setup)]
    (t/is (seq (copy-ids objects)))
    (doseq [[impl tree] (ignore-trees objects (moved (cfh/get-children-ids-with-self objects (thi/id :board))))]
      (t/testing (name impl)
        (t/is (every? #(true? (get tree %)) (copy-ids objects)))))))

(t/deftest moving-a-copy-keeps-its-children-untouched
  (let [objects (setup)]
    (doseq [[impl tree] (ignore-trees objects (moved (cfh/get-children-ids-with-self objects (thi/id :copy2-root))))]
      (t/testing (name impl)
        (t/is (every? #(true? (get tree %)) (copy-ids objects)))))))

(t/deftest moving-a-shape-inside-a-copy-touches-it
  (let [objects (setup)
        rect-id (last (copy-ids objects))]
    (doseq [[impl tree] (ignore-trees objects (moved [rect-id]))]
      (t/testing (name impl)
        (t/is (false? (get tree rect-id)))))))

(defn- objects
  [file]
  (:objects (thf/current-page file)))

(t/deftest a-copy-moved-as-a-whole-is-not-touched
  (let [file     (tho/add-simple-component-with-copy (thf/sample-file :file1)
                                                     :component1 :main-root :main-child :copy-root)
        objects  (objects file)
        root-id  (thi/id :copy-root)
        child-id (first (:shapes (get objects root-id)))]
    (doseq [[impl tree] (ignore-trees objects {root-id [:move 10 0] child-id [:move 10 0]})]
      (t/testing (name impl)
        (t/is (true? (get tree root-id)))
        (t/is (true? (get tree child-id)))))))

(t/deftest a-copy-child-moved-alone-is-touched
  (let [file     (tho/add-simple-component-with-copy (thf/sample-file :file1)
                                                     :component1 :main-root :main-child :copy-root)
        objects  (objects file)
        child-id (first (:shapes (get objects (thi/id :copy-root))))]
    (doseq [[impl tree] (ignore-trees objects {child-id [:move 10 0]})]
      (t/testing (name impl)
        (t/is (false? (get tree child-id)))))))

(t/deftest the-shapes-out-of-copies-are-left-out
  (let [file    (tho/add-simple-component-with-copy (thf/sample-file :file1)
                                                    :component1 :main-root :main-child :copy-root)
        objects (objects file)]
    (doseq [[impl tree] (ignore-trees objects {(thi/id :main-root) [:move 10 0]})]
      (t/testing (name impl)
        (t/is (empty? tree))))))

(t/deftest a-copy-in-a-main-is-compared-with-its-own-root
  ;; The main is resized and the copy inside it stays where it is: its
  ;; shapes keep their place in the copy, though not in the main.
  (let [file     (tho/add-nested-component (thf/sample-file :file1)
                                           :component1 :main1-root :main1-child
                                           :component2 :main2-root :nested-head)
        objects  (objects file)
        head-id  (thi/id :nested-head)
        child-id (first (:shapes (get objects head-id)))]
    (doseq [[impl tree] (ignore-trees objects {(thi/id :main2-root) [:scale 2 1]
                                               head-id              [:none]
                                               child-id             [:none]})]
      (t/testing (name impl)
        (t/is (true? (get tree head-id)))
        (t/is (true? (get tree child-id)))))))

(t/deftest rotating-a-copy-with-modifiers-keeps-its-children-untouched
  (let [file       (-> (thf/sample-file :file1)
                       (tho/add-simple-component-with-copy :component1 :main-root :main-child :copy-root
                                                           :main-root-params {:width 100 :height 100}
                                                           :main-child-params {:x 10 :y 10 :width 20 :height 20}))
        objects    (:objects (thf/current-page file))
        root       (get objects (thi/id :copy-root))
        child-id   (first (:shapes root))
        modif-tree (gm/set-objects-modifiers
                    {(:id root) {:modifiers (ctm/rotation-modifiers root (gpt/point 50 50) 30)}}
                    objects)
        tree       (clp/calculate-ignore-tree objects (keys modif-tree) (clp/modifiers-transform modif-tree))]
    (t/testing "the root's rotation is an override"
      (t/is (false? (get tree (:id root)))))
    (t/testing "its child keeps its geometry relative to it"
      (t/is (true? (get tree child-id))))))
