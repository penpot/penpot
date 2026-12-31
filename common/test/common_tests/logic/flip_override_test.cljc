;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC

(ns common-tests.logic.flip-override-test
  "A copy's flip is an override of its own (`:flip-group`), apart from its
   geometry: a turned copy takes its main's flip, a flipped copy its main's
   turn, and a child's own flip counts relative to its root."
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.files.comp-processors :as cfcp]
   [app.common.files.migrations :as fmg]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes :as gsh]
   [app.common.logic.libraries :as cll]
   [app.common.math :as mth]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.composable.comp.nodes :as n]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.types.component :as ctk]
   [app.common.types.container :as ctn]
   [app.common.types.file :as ctf]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(defn- setup
  "A board `:main-root` (200x100) with `:main-child` (20x20) near its left
   edge, made a component, and its copy `:copy-root` far from it, with
   `:copy-child`."
  []
  (-> (thf/sample-file :file1)
      (tho/add-frame :main-root :x 0 :y 0 :width 200 :height 100)
      (tho/add-rect :main-child :parent-label :main-root :x 10 :y 40 :width 20 :height 20)
      (thc/make-component :component1 :main-root)
      (thc/instantiate-component :component1 :copy-root
                                 :children-labels [:copy-child]
                                 :x 500 :y 500)))

(defn- transform
  "`file` with the shape `label` and its subtree transformed by `action`
   (`:rotate`, `:flip-x` or `:flip-y`), as the editor does."
  ([file label action] (transform file label action nil))
  ([file label action value]
   (let [page    (thf/current-page file)
         shape   (ths/get-shape file label)
         changes (n/transform-changes page shape (n/geometry-modifiers shape action value)
                                      {:file file :libraries {(:id file) file}})]
     (thf/apply-changes file changes))))

(defn- sync-file
  [file]
  (thf/apply-changes file (cll/generate-sync-file-changes (pcb/empty-changes) nil :components (:id file)
                                                          (thi/id :component1) (:id file)
                                                          {(:id file) file} (:id file))))

(defn- axes
  "The unit directions of the axes of `shape`, as [a b c d]."
  [shape]
  (let [{:keys [a b c d]} (ctk/axes-matrix shape)]
    [a b c d]))

(defn- turned-flipped
  "The axes [a b c d] of a shape turned `angle` degrees after its flips."
  [angle flip-x? flip-y?]
  (let [{:keys [a b c d]} (gmt/multiply (gmt/rotate-matrix angle)
                                        (gmt/scale-matrix (gpt/point (if flip-x? -1 1) (if flip-y? -1 1))))]
    [a b c d]))

(defn- close-axes?
  [a b]
  (every? true? (map #(mth/close? %1 %2 1e-6) a b)))

(defn- close-corners?
  "Whether the corners of `a` and `b` are the same points, in any order."
  [a b]
  (let [pa (:points a) pb (:points b)]
    (and (= (count pa) (count pb))
         (every? (fn [p] (some #(gpt/close? p %) pb)) pa))))

(defn- offset
  "Where the center of `child` sits from the center of `root`."
  [root child]
  (gpt/subtract (gsh/shape->center child) (gsh/shape->center root)))

(defn- mirrored-offset
  "`delta` mirrored across the vertical axis of `root` (along its x axis
   with `x?`, else its y axis)."
  [root delta x?]
  (let [[a b c d] (axes root)
        u (if x? (gpt/point a b) (gpt/point c d))
        k (* 2 (+ (* (:x u) (:x delta)) (* (:y u) (:y delta))))]
    (gpt/subtract delta (gpt/point (* k (:x u)) (* k (:y u))))))

(t/deftest flipping-a-copy-in-place-touches-only-its-flip
  (let [file (transform (setup) :copy-root :flip-x)]
    (t/is (= #{:flip-group} (:touched (ths/get-shape file :copy-root))))
    (t/is (empty? (:touched (ths/get-shape file :copy-child))))))

(t/deftest flipping-a-turned-copy-on-the-canvas-touches-its-geometry-too
  ;; a turned shape flipped on the canvas axes turns the other way
  (let [file (-> (setup)
                 (transform :copy-root :rotate 30)
                 (transform :copy-root :flip-x))]
    (t/is (= #{:geometry-group :flip-group} (:touched (ths/get-shape file :copy-root))))))

(t/deftest turned-copy-takes-the-main-flip
  (let [file   (transform (setup) :copy-root :rotate 15)
        before (ths/get-shape file :copy-root)
        child  (offset before (ths/get-shape file :copy-child))
        file   (-> file (transform :main-root :flip-x) (sync-file))
        root   (ths/get-shape file :copy-root)]
    (t/is (= #{:geometry-group} (:touched root)))
    ;; mirrored on its own axes: the same corners, still turned 15
    (t/is (close-corners? before root))
    (t/is (close-axes? (turned-flipped 15 true false) (axes root)))
    ;; the turn it stores is the one its axes show after its flips
    (t/is (mth/close? 15 (:rotation root)))
    (t/is (mth/close? 15 (:rotation (ths/get-shape file :copy-child))))
    ;; the child mirrors with it
    (t/is (gpt/close? (mirrored-offset before child true)
                      (offset root (ths/get-shape file :copy-child))))))

(t/deftest turned-copy-takes-the-main-vertical-flip
  (let [file   (transform (setup) :copy-root :rotate 15)
        before (ths/get-shape file :copy-root)
        file   (-> file (transform :main-root :flip-y) (sync-file))
        root   (ths/get-shape file :copy-root)]
    (t/is (= #{:geometry-group} (:touched root)))
    (t/is (close-corners? before root))
    (t/is (close-axes? (turned-flipped 15 false true) (axes root)))
    (t/is (mth/close? 15 (:rotation root)))))

(t/deftest flipped-copy-takes-the-main-turn
  (let [file (-> (setup)
                 (transform :copy-root :flip-x)
                 (transform :main-root :rotate 15)
                 (sync-file))
        root (ths/get-shape file :copy-root)
        main (ths/get-shape file :main-root)]
    (t/is (= #{:flip-group} (:touched root)))
    (t/is (close-axes? (turned-flipped 15 true false) (axes root)))
    (t/is (mth/close? (:width main) (:width root)))
    (t/is (mth/close? (:height main) (:height root)))
    ;; the child sits as in the main, mirrored across the turned root
    (t/is (gpt/close? (mirrored-offset main (offset main (ths/get-shape file :main-child)) true)
                      (offset root (ths/get-shape file :copy-child))))))

(t/deftest flipped-and-turned-copy-keeps-its-orientation
  (let [file   (-> (setup)
                   (transform :copy-root :flip-x)
                   (transform :copy-root :rotate 15))
        before (ths/get-shape file :copy-root)
        file   (-> file
                   (transform :main-root :flip-y)
                   (transform :main-root :rotate 30)
                   (sync-file))]
    (t/is (close-axes? (axes before) (axes (ths/get-shape file :copy-root))))
    (t/is (close-corners? before (ths/get-shape file :copy-root)))))

(t/deftest a-child-flip-stays-relative-to-its-root
  ;; the icon the copy flips keeps pointing away from the rest when the
  ;; main flips the whole card: on the canvas it flips twice
  (let [file  (-> (setup)
                  (transform :copy-child :flip-x)
                  (transform :main-root :flip-x)
                  (sync-file))
        root  (ths/get-shape file :copy-root)
        child (ths/get-shape file :copy-child)
        main  (ths/get-shape file :main-root)]
    (t/is (= #{:flip-group} (:touched child)))
    (t/is (empty? (:touched root)))
    (t/is (close-axes? (turned-flipped 0 true false) (axes root)))
    (t/is (close-axes? (turned-flipped 0 false false) (axes child)))
    ;; it sits where the main's child does: on the right
    (t/is (gpt/close? (gpt/subtract (gsh/shape->center (ths/get-shape file :main-child)) (gsh/shape->center main))
                      (gpt/subtract (gsh/shape->center child) (gsh/shape->center root))))))

(t/deftest a-copy-flipped-back-keeps-its-own-flip
  ;; flipping twice in place leaves the flip authored, equal to the main's
  (let [file (-> (setup)
                 (transform :copy-root :flip-x)
                 (transform :copy-root :flip-x)
                 (transform :main-root :flip-x)
                 (sync-file))]
    (t/is (close-axes? (turned-flipped 0 false false) (axes (ths/get-shape file :copy-root))))))

;; ---- Files from before the flip override

(defn- update-main
  "`file` with the overrides of the copy `label` pushed to its main."
  [file label]
  (let [container (ctn/make-container (thf/current-page file) :page)]
    (thf/apply-changes file
                       (-> (pcb/empty-changes)
                           (pcb/with-container container)
                           (cll/generate-sync-shape-inverse {(:id file) file} container
                                                            (:id (ths/get-shape file label)))))))

(t/deftest update-main-pushes-the-flip-of-a-copy-child
  (let [file (-> (setup)
                 (transform :copy-child :flip-x)
                 (update-main :copy-root)
                 (sync-file))]
    (t/is (true? (:flip-x (ths/get-shape file :main-child))))
    (t/is (true? (:flip-x (ths/get-shape file :copy-child))))
    (t/is (empty? (:touched (ths/get-shape file :copy-child))))))

(t/deftest update-main-pushes-the-flip-of-a-copy-root
  (let [file (-> (setup)
                 (transform :copy-root :flip-x)
                 (update-main :copy-root)
                 (sync-file))
        root (ths/get-shape file :copy-root)]
    ;; the main mirrors in place, and the copy keeps its flip
    (t/is (true? (:flip-x (ths/get-shape file :main-root))))
    (t/is (mth/close? 170 (:x (ths/get-shape file :main-child))))
    (t/is (true? (:flip-x root)))
    (t/is (empty? (:touched root)))
    (t/is (mth/close? (+ (:x root) 170) (:x (ths/get-shape file :copy-child))))))

(defn- before-flip-override
  "`file` as an older version stores it: the copy shapes whose flips are
   overridden hold `:geometry-group` instead."
  [file]
  (-> file
      (update :data (fn [data]
                      (reduce (fn [data label]
                                (let [page-id (:id (thf/current-page file))]
                                  (update-in data [:pages-index page-id :objects (thi/id label) :touched]
                                             #(-> (disj % :flip-group) (conj :geometry-group)))))
                              data
                              [:copy-root])))
      (assoc :migrations (disj fmg/available-migrations "0045-convert-component-overrides"))))

(t/deftest migration-keeps-a-flip-the-copy-authored
  (let [file (-> (setup) (transform :copy-root :flip-x) (before-flip-override)
                 (fmg/migrate-file (delay {})))]
    (t/is (= #{:geometry-group :flip-group} (:touched (ths/get-shape file :copy-root))))))

(t/deftest migration-lets-a-turned-copy-take-the-main-flip
  (let [file (-> (setup) (transform :copy-root :rotate 15) (before-flip-override)
                 (fmg/migrate-file (delay {})))]
    (t/is (= #{:geometry-group} (:touched (ths/get-shape file :copy-root))))))

(t/deftest migration-keeps-the-flip-of-a-child-against-its-root
  ;; the child flipped with its root shows the main's flips against it
  (let [file (-> (setup)
                 (transform :copy-root :flip-x)
                 (transform :copy-child :rotate 15)
                 (before-flip-override))
        data (cfcp/add-flip-overrides (:data file) {})]
    (t/is (= #{:geometry-group} (:touched (get-in data [:pages-index (:id (thf/current-page file)) :objects
                                                        (thi/id :copy-child)]))))))

(defn- add-flip-overrides
  [file libraries]
  (ctf/update-file-data file #(cfcp/add-flip-overrides % libraries)))

(defn- library-copy
  "[library file]: `file` holds the copies `:turned` and `:flipped` of a
   component of `library`, as stored before the flip override."
  []
  (let [library   (setup)
        libraries {(:id library) library}
        file      (-> (thf/sample-file :file2)
                      (thc/instantiate-component :component1 :turned :library library)
                      (thc/instantiate-component :component1 :flipped :library library))
        touch     (fn [file label action value]
                    (let [page  (thf/current-page file)
                          shape (ths/get-shape file label)]
                      (thf/apply-changes
                       file
                       (n/transform-changes page shape (n/geometry-modifiers shape action value)
                                            {:file file
                                             :libraries (assoc libraries (:id file) file)}))))]
    [library (-> file
                 (touch :turned :rotate 15)
                 (touch :flipped :flip-x nil)
                 (ths/update-shape :flipped :touched #{:geometry-group}))]))

;; Scenario: copies of a library's component, one turned and one flipped,
;; are converted while the library is not loaded. Proves: neither takes a
;; flip override until a later pass with the library tells which flips.
(t/deftest flips-against-an-unreachable-main-can-be-left-for-later
  (let [[library old] (library-copy)
        file          (binding [cfcp/*defer-unreachable* true]
                        (add-flip-overrides old {}))
        file'         (add-flip-overrides file {(:id library) library})
        touched       #(:touched (ths/get-shape %1 %2))]
    (t/is (= #{:geometry-group} (touched file :turned)))
    (t/is (= #{:geometry-group} (touched file :flipped)))
    (t/is (cfcp/deferred? (:data file)))
    (t/is (= #{:geometry-group} (touched file' :turned)))
    (t/is (= #{:geometry-group :flip-group} (touched file' :flipped)))))

;; Scenario: a head swapped to a component of the file, inside a copy of a
;; component of a library that is not loaded, still refers to its own main.
;; Proves: its flips are not compared with that main, which is not the one
;; it will take them from.
(t/deftest flips-of-a-swap-not-paired-yet-can-be-left-for-later
  (let [library (-> (thf/sample-file :library)
                    (tho/add-simple-component :star :star-main :star-rect)
                    (tho/add-frame :card-main)
                    (thc/instantiate-component :star :card-star :parent-label :card-main)
                    (thc/make-component :card :card-main))
        old     (-> (thf/sample-file :file2)
                    (tho/add-simple-component :moon :moon-main :moon-rect)
                    (thc/instantiate-component :card :copy
                                               :library library
                                               :children-labels [:copy-star])
                    (tho/swap-component-in-shape :copy-star :moon :as-slot? true)
                    (ths/update-shape :moon-main :flip-x true)
                    (ths/update-shape :copy-star :touched #{:geometry-group}))
        file    (binding [cfcp/*defer-unreachable* true]
                  (add-flip-overrides old {}))]
    (t/is (= #{:geometry-group} (:touched (ths/get-shape file :copy-star))))
    (t/is (cfcp/deferred? (:data file)))))

(t/deftest update-main-from-a-mirrored-copy-keeps-the-radius-tokens-on-their-corners
  ;; the board around the copy mirrors it, so it shows the corner of the token
  ;; on its other side: updating the main leaves the token on its corner
  (let [file  (-> (thf/sample-file :file1)
                  (tho/add-frame :main-root :width 100 :height 100
                                 :r1 0 :r2 8 :r3 0 :r4 0 :applied-tokens {:r2 "radius.s"})
                  (thc/make-component :component1 :main-root)
                  (tho/add-frame :board :x 500 :y 0 :width 300 :height 300)
                  (thc/instantiate-component :component1 :copy-root :parent-label :board)
                  (transform :board :flip-x))
        shown (ths/get-shape file :copy-root)
        main  (-> file
                  (ths/update-shape :copy-root :opacity 0.5)
                  (update-main :copy-root)
                  (ths/get-shape :main-root))]
    (t/is (true? (:flip-x shown)))
    (t/is (= {:r1 "radius.s"} (:applied-tokens shown)))
    (t/is (= 0.5 (:opacity main)))
    (t/is (not (:flip-x main)))
    (t/is (= [0 8 0 0] (mapv #(get main %) [:r1 :r2 :r3 :r4])))
    (t/is (= {:r2 "radius.s"} (:applied-tokens main)))))

(t/deftest a-flip-in-place-in-a-laid-out-copy-group-marks-only-the-flip
  ;; a flex layout places the group; a flip in place moves none of its
  ;; shapes, so the arrangement of the copy stays that of its main
  (let [file    (-> (thf/sample-file :file1)
                    (tho/add-frame :main-root :width 200 :height 100
                                   :layout :flex :layout-flex-dir :row)
                    (tho/add-group :main-group :parent-label :main-root)
                    (tho/add-rect :main-a :parent-label :main-group :x 0 :y 0 :width 50 :height 50)
                    (tho/add-rect :main-b :parent-label :main-group :x 60 :y 0 :width 60 :height 30)
                    (thc/make-component :component1 :main-root)
                    (thc/instantiate-component :component1 :copy-root
                                               :children-labels [:copy-group :copy-a :copy-b]))
        flipped (transform file :copy-a :flip-x)
        moved   (transform file :copy-a :move [10 0])
        touched (fn [file label] (:touched (ths/get-shape file label)))]
    (t/is (true? (:flip-x (ths/get-shape flipped :copy-a))))
    (t/is (= #{:flip-group} (touched flipped :copy-a)))
    (t/is (empty? (touched flipped :copy-b)))
    ;; a move changes the arrangement, which every shape then keeps
    (t/is (= #{:geometry-group} (touched moved :copy-a)))
    (t/is (= #{:geometry-group} (touched moved :copy-b)))))

(t/deftest a-flip-of-a-copy-carries-the-shape-in-the-middle-of-its-laid-out-group
  ;; :main-b sits in the middle of its group, so a flip of the copy leaves its
  ;; corners where they are and moves the others: the arrangement is the same
  (let [file    (-> (thf/sample-file :file1)
                    (tho/add-frame :main-root :width 200 :height 100
                                   :layout :flex :layout-flex-dir :row)
                    (tho/add-group :main-group :parent-label :main-root)
                    (tho/add-rect :main-a :parent-label :main-group :x 0 :y 0 :width 40 :height 50)
                    (tho/add-rect :main-b :parent-label :main-group :x 80 :y 0 :width 40 :height 50)
                    (tho/add-rect :main-c :parent-label :main-group :x 160 :y 0 :width 40 :height 50)
                    (thc/make-component :component1 :main-root)
                    (thc/instantiate-component :component1 :copy-root
                                               :children-labels [:copy-group :copy-a :copy-b :copy-c]))
        flipped (transform file :copy-root :flip-x)
        corners (fn [file label] (set (map (juxt :x :y) (:points (ths/get-shape file label)))))]
    (t/is (= (corners file :copy-b) (corners flipped :copy-b)))
    (t/is (= (corners file :copy-a) (corners flipped :copy-c)))
    (t/is (= #{:flip-group} (:touched (ths/get-shape flipped :copy-root))))
    (doseq [label [:copy-a :copy-b :copy-c]]
      (t/is (empty? (:touched (ths/get-shape flipped label)))))))

(defn- setup-kept-child
  "A board `:main-root` with `:main-board` in it, which holds `:main-child`
   and `:main-other`, made a component, and its copy, where the shape `label`
   authors a constraint: a sync keeps the size it shows."
  [label]
  (-> (thf/sample-file :file1)
      (tho/add-frame :main-root :width 200 :height 100)
      (tho/add-frame :main-board :parent-label :main-root :x 20 :y 20 :width 100 :height 50)
      (tho/add-rect :main-child :parent-label :main-board :x 30 :y 30 :width 20 :height 20)
      (tho/add-rect :main-other :parent-label :main-board :x 90 :y 30 :width 20 :height 20)
      (thc/make-component :component1 :main-root)
      (thc/instantiate-component :component1 :copy-root
                                 :children-labels [:copy-board :copy-child :copy-other])
      (ths/update-shape label :constraints-h :scale)))

(t/deftest update-main-takes-a-shape-its-constraint-keeps-to-its-place-in-the-copy
  ;; the main keeps the size of such a shape, but the shape goes where its
  ;; pushed parent takes it, with the flip it authors
  (doseq [[kept target action value flipped]
          [[:copy-child :copy-child :flip-x nil #{:main-child}]
           [:copy-board :copy-board :flip-x nil #{:main-board :main-child :main-other}]
           [:copy-board :copy-child :flip-x nil #{:main-child}]
           [:copy-child :copy-board :flip-x nil #{:main-board :main-child :main-other}]
           [:copy-child :copy-root :flip-x nil #{:main-root :main-board :main-child :main-other}]
           [:copy-child :copy-board :move [10 0] #{}]
           [:copy-child :copy-board :rotate 90 #{}]
           [:copy-child :copy-board :width 150 #{}]]]
    (t/testing (str kept " kept, " action " of " target)
      (let [file    (transform (setup-kept-child kept) target action value)
            updated (update-main file :copy-root)
            pairs   {:main-board :copy-board :main-child :copy-child :main-other :copy-other}
            shape   #(ths/get-shape updated %)]
        (doseq [label [:main-root :main-board :main-child :main-other]]
          (t/is (= (contains? flipped label) (boolean (:flip-x (shape label)))) (str label " flip")))
        ;; the main shows what the copy shows
        (doseq [[main copy] pairs]
          (t/is (gpt/close? (offset (shape :main-root) (shape main))
                            (offset (ths/get-shape file :copy-root) (ths/get-shape file copy)))
                (str main " place"))
          (t/is (close-axes? (axes (shape main)) (axes (ths/get-shape file copy))) (str main " axes")))
        (t/is (= :scale (:constraints-h (shape (get {:copy-child :main-child :copy-board :main-board} kept)))))))))
