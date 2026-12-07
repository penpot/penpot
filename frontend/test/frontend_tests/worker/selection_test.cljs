;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.worker.selection-test
  (:require
   [app.common.files.builder :as fb]
   [app.common.geom.rect :as grc]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.worker.selection :as selection]
   [cljs.test :as t :include-macros true]))

(def ^:private shape-id (uuid/custom 1 1))
(def ^:private board-id (uuid/custom 1 2))
(def ^:private child-id (uuid/custom 1 3))
(def ^:private inner-id (uuid/custom 1 4))
(def ^:private group-id (uuid/custom 1 5))
(def ^:private mask-id (uuid/custom 1 6))

(defn- add-grid
  "Adds 100 rects of 10x10, 20 units apart, from 0,0 to 190,190: enough
  for the quadtree to split."
  [state]
  (reduce (fn [state i]
            (fb/add-shape state {:type :rect :x (* 20 (mod i 10)) :y (* 20 (quot i 10))
                                 :width 10 :height 10}))
          state
          (range 100)))

(defn- make-page
  "A page with the grid and the rect `shape-id` at 0,300. Its padded
  bounds go from -19,-31 to 209,341."
  []
  (-> (fb/create-state)
      (fb/add-file {:name "Test"})
      (fb/add-page {:name "Page"})
      (add-grid)
      (fb/add-shape {:id shape-id :type :rect :x 0 :y 300 :width 10 :height 10})
      (fb/get-current-page)))

(defn- make-board-page
  "A page with the grid and a board, at 0,300 and of 100x100, that clips
  its child, at 50,350 and of `child-width`x20."
  [child-width]
  (-> (fb/create-state)
      (fb/add-file {:name "Test"})
      (fb/add-page {:name "Page"})
      (add-grid)
      (fb/add-board {:id board-id :x 0 :y 300 :width 100 :height 100})
      (fb/add-shape {:id child-id :type :rect :x 50 :y 350 :width child-width :height 20})
      (fb/close-board)
      (fb/get-current-page)))

(defn- make-nested-board-page
  "A page with the grid and a board, at 0,300 and of 100x100, that holds
  a board of the same size, that holds a child at 50,350 and of 30x20."
  []
  (-> (fb/create-state)
      (fb/add-file {:name "Test"})
      (fb/add-page {:name "Page"})
      (add-grid)
      (fb/add-board {:id board-id :x 0 :y 300 :width 100 :height 100})
      (fb/add-board {:id inner-id :x 0 :y 300 :width 100 :height 100})
      (fb/add-shape {:id child-id :type :rect :x 50 :y 350 :width 30 :height 20})
      (fb/close-board)
      (fb/close-board)
      (fb/get-current-page)))

(defn- make-masked-group-page
  "A page with the grid and a masked group at 0,300: its mask is 30x30 and
  the other child, under it, 100x100."
  []
  (-> (fb/create-state)
      (fb/add-file {:name "Test"})
      (fb/add-page {:name "Page"})
      (add-grid)
      (fb/add-group {:id group-id :masked-group true})
      (fb/add-shape {:id mask-id :type :rect :x 0 :y 300 :width 30 :height 30})
      (fb/add-shape {:id child-id :type :rect :x 0 :y 300 :width 100 :height 100})
      (fb/close-group)
      (fb/get-current-page)))

(defn- set-geometry
  [page id x y width height]
  (update-in page [:objects id]
             #(cts/setup-shape (-> (into {} %)
                                   (dissoc :selrect :points :transform :transform-inverse)
                                   (assoc :x x :y y :width width :height height)))))

(defn- move-shape
  [page id x y]
  (set-geometry page id x y 10 10))

(defn- query
  [state page x y]
  (set (selection/query state {:page-id (:id page)
                               :rect (grc/make-rect x y 1 1)
                               :using-selrect? true})))

(defn- get-quadtree
  [state page]
  (get-in state [(:id page) :index]))

(t/deftest update-moves-the-hits-of-a-moved-shape
  (let [page     (make-page)
        new-page (move-shape page shape-id 100 300)
        state    (-> {}
                     (selection/add-page page)
                     (selection/update-page page new-page #{shape-id}))]
    (t/is (not (contains? (query state new-page 5 305) shape-id)))
    (t/is (contains? (query state new-page 105 305) shape-id))))

(t/deftest update-keeps-the-hits-of-the-other-shapes
  (let [page     (make-page)
        new-page (move-shape page shape-id 100 300)
        state    (-> {}
                     (selection/add-page page)
                     (selection/update-page page new-page #{shape-id}))
        ids      (set (selection/query state {:page-id (:id page)
                                              :rect (grc/make-rect -10 -10 300 400)
                                              :using-selrect? true}))]
    (t/is (= (set (keys (dissoc (:objects new-page) uuid/zero))) ids))))

(t/deftest update-forgets-a-deleted-shape
  (let [page     (make-page)
        new-page (-> page
                     (update :objects dissoc shape-id)
                     (update-in [:objects uuid/zero :shapes] #(filterv (partial not= shape-id) %)))
        state    (-> {}
                     (selection/add-page page)
                     (selection/update-page page new-page #{shape-id}))]
    (t/is (not (contains? (query state new-page 5 305) shape-id)))))

(t/deftest update-inside-the-bounds-edits-the-quadtree-in-place
  (let [page     (make-page)
        new-page (move-shape page shape-id 100 300)
        state    (selection/add-page {} page)
        quadtree (get-quadtree state page)]
    (t/is (identical? quadtree
                      (-> state
                          (selection/update-page page new-page #{shape-id})
                          (get-quadtree new-page))))))

(t/deftest update-out-of-the-bounds-creates-the-index-again
  (let [page     (make-page)
        new-page (move-shape page shape-id 5000 5000)
        state    (selection/add-page {} page)
        quadtree (get-quadtree state page)
        state    (selection/update-page state page new-page #{shape-id})]
    (t/is (not (identical? quadtree (get-quadtree state new-page))))
    (t/is (contains? (query state new-page 5005 5005) shape-id))
    (t/is (not (contains? (query state new-page 5 305) shape-id)))))

(t/deftest update-of-a-page-with-an-overflowing-child-edits-the-quadtree-in-place
  ;; The child overflows its board far beyond the root shapes. Moving a
  ;; rect of the grid must not create the whole index again because of it.
  (let [page     (make-board-page 2000)
        grid-id  (-> page :objects (get uuid/zero) :shapes first)
        new-page (move-shape page grid-id 2 2)
        state    (selection/add-page {} page)
        quadtree (get-quadtree state page)]
    (t/is (identical? quadtree
                      (-> state
                          (selection/update-page page new-page #{grid-id})
                          (get-quadtree new-page))))))

(t/deftest update-of-a-board-changes-the-hits-of-its-children
  ;; Only the board changes: once it shrinks, the child it clips is no
  ;; longer hit outside it.
  (let [page     (make-board-page 30)
        new-page (set-geometry page board-id 0 300 40 40)
        state    (selection/add-page {} page)]
    (t/is (contains? (query state page 55 355) child-id))
    (t/is (not (contains? (-> state
                              (selection/update-page page new-page #{board-id})
                              (query new-page 55 355))
                          child-id)))))

(t/deftest update-of-an-overflowing-child-edits-the-quadtree-in-place
  (let [page     (make-board-page 2000)
        new-page (set-geometry page child-id 60 350 2000 20)
        state    (selection/add-page {} page)
        quadtree (get-quadtree state page)
        state    (selection/update-page state page new-page #{child-id})]
    (t/is (identical? quadtree (get-quadtree state new-page)))
    (t/is (contains? (query state new-page 65 355) child-id))
    (t/is (not (contains? (query state new-page 55 355) child-id)))))

(t/deftest update-of-a-board-changes-the-hits-of-its-nested-children
  (let [page     (make-nested-board-page)
        new-page (set-geometry page board-id 0 300 40 40)
        state    (selection/add-page {} page)]
    (t/is (contains? (query state page 55 355) child-id))
    (t/is (not (contains? (-> state
                              (selection/update-page page new-page #{board-id})
                              (query new-page 55 355))
                          child-id)))))

(t/deftest update-of-the-clip-of-a-board-changes-the-hits-of-its-children
  (let [page     (make-board-page 2000)
        new-page (assoc-in page [:objects board-id :show-content] true)
        state    (selection/add-page {} page)]
    (t/is (not (contains? (query state page 500 355) child-id)))
    (t/is (contains? (-> state
                         (selection/update-page page new-page #{board-id})
                         (query new-page 500 355))
                     child-id))))

(t/deftest query-skips-what-a-mask-hides
  (let [page  (make-masked-group-page)
        state (selection/add-page {} page)]
    (t/is (contains? (query state page 15 315) child-id))
    (t/is (not (contains? (query state page 50 350) child-id)))))

(t/deftest query-finds-a-child-out-of-the-rect-of-the-quadtree
  ;; The rect of the quadtree holds the root shapes alone: the child, that
  ;; the board does not clip, reaches far beyond it.
  (let [page     (-> (make-board-page 2000)
                     (assoc-in [:objects board-id :show-content] true))
        new-page (set-geometry page child-id 100 350 2000 20)
        state    (selection/add-page {} page)
        quadtree (get-quadtree state page)]
    (t/is (contains? (query state page 2040 355) child-id))
    (t/is (not (contains? (query state page 2080 355) child-id)))
    (let [state (selection/update-page state page new-page #{child-id})]
      (t/is (identical? quadtree (get-quadtree state new-page)))
      (t/is (contains? (query state new-page 2080 355) child-id))
      (t/is (not (contains? (query state new-page 75 355) child-id))))))
