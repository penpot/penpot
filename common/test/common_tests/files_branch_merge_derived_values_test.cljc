;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns common-tests.files-branch-merge-derived-values-test
  "A merge writes the attributes each side authored, and some shape
  attributes derive from others: a text's `:position-data` from its
  `:content` and geometry, a shape's `:selrect`, `:points`, and
  `:proportion` from its position and size, a group's bounds from its
  children, and a layout's child positions from the layout. These
  tests hold the merged document to values that agree with what it
  authored, or to a report naming what the merge left stale."
  (:require
   [app.common.files.branch-merge :as bm]
   [app.common.files.changes :as cfc]
   [app.common.types.page :as ctp]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctst]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(def ^:private page-id (uuid/custom 7 3))

(defn- objects [data] (get-in data [:pages-index page-id :objects]))

(defn- add-shape
  "`data` with the shape built from `props` added under `parent`."
  [data parent props]
  (let [parent   (or parent uuid/zero)
        page     (get-in data [:pages-index page-id])
        pobj     (get-in page [:objects parent])
        frame-id (if (= :frame (:type pobj)) parent (:frame-id pobj))
        shape    (cts/setup-shape props)]
    (assoc-in data [:pages-index page-id]
              (ctst/add-shape (:id shape) shape page frame-id parent nil true))))

(defn- empty-data
  []
  {:pages [page-id]
   :pages-index {page-id (ctp/make-empty-page {:id page-id :name "Page 1"})}
   :colors {} :typographies {} :components {} :media {}})

(defn- set-attrs
  "`data` with the attrs of `attrs` set on shape `id`, through the
  production change pipeline, followed by the `:reg-objects` the editor
  emits so the groups above it keep their bounds."
  [data id attrs]
  (cfc/process-changes data [{:type :mod-obj :page-id page-id :id id
                              :operations (mapv (fn [[k v]] {:type :set :attr k :val v}) attrs)}
                             {:type :reg-objects :page-id page-id :shapes [id]}]))

(defn- reshape
  "`data` with shape `id` given the position and size of `geom`, and the
  geometry caches the editor writes along."
  [data id geom]
  (let [shape (merge (get (objects data) id) geom)
        fresh (cts/setup-shape (-> (into {} shape) (dissoc :selrect :points :proportion)))]
    (set-attrs data id (select-keys fresh (into [:selrect :points :proportion] (keys geom))))))

(defn- merged
  "The source with the branch merged into it under `resolutions`,
  leaving out the changes `excluded` names."
  ([base source branch resolutions]
   (merged base source branch resolutions nil))
  ([base source branch resolutions excluded]
   (let [summary (bm/compute-merge base source branch :branch->source)
         result  (bm/compute-changes base source branch resolutions summary excluded)]
     (assoc result :data (cfc/process-changes source (:changes result))))))

(defn- content
  [text]
  {:type "root"
   :children [{:type "paragraph-set"
               :children [{:type "paragraph"
                           :children [{:text text :font-size "14"}]}]}]})

(defn- position-data
  [text x y]
  [{:x x :y y :width (* 7 (count text)) :height 17 :text text :fills []}])

(def ^:private text-id (uuid/custom 7 31))
(def ^:private rect-id (uuid/custom 7 32))

(defn- text-base
  []
  (add-shape (empty-data) nil {:id text-id :type :text :name "T"
                               :x 0 :y 0 :width 100 :height 20
                               :content (content "Hello")
                               :position-data (position-data "Hello" 0 0)}))

;; --- A resolution keeps a derived attribute with its source

(t/deftest a-text-takes-its-position-data-from-the-side-of-its-content
  (let [base   (text-base)
        source (set-attrs base text-id {:content (content "Hello world")
                                        :position-data (position-data "Hello world" 0 0)})
        branch (set-attrs base text-id {:content (content "World")
                                        :position-data (position-data "World" 0 0)})]
    (t/testing "content from the source, layout picked from the branch"
      (let [text (get (objects (:data (merged base source branch
                                              {text-id {:content :source :position-data :branch}})))
                      text-id)]
        (t/is (= (content "Hello world") (:content text)))
        (t/is (= (position-data "Hello world" 0 0) (:position-data text)))))
    (t/testing "content from the branch, layout picked from the source"
      (let [text (get (objects (:data (merged base source branch
                                              {text-id {:content :branch :position-data :source}})))
                      text-id)]
        (t/is (= (content "World") (:content text)))
        (t/is (= (position-data "World" 0 0) (:position-data text)))))))

(t/deftest a-moved-text-carries-the-other-side-s-words-where-it-moved
  ;; the source rewrites the text, the branch moves it: the merged text
  ;; shows the source's words at the branch's place
  (let [base   (text-base)
        source (set-attrs base text-id {:content (content "Hello world")
                                        :position-data (position-data "Hello world" 0 0)})
        branch (-> (reshape base text-id {:x 50 :y 20})
                   (set-attrs text-id {:position-data (position-data "Hello" 50 20)}))
        text   (get (objects (:data (merged base source branch
                                            {text-id {:content :source :x :branch :y :branch
                                                      :position-data :branch}})))
                    text-id)]
    (t/is (= (content "Hello world") (:content text)))
    (t/is (= [50 20] [(:x text) (:y text)]))
    (t/is (= (position-data "Hello world" 50 20) (:position-data text)))))

(defn- geometry
  [shape]
  (select-keys shape [:x :y :width :height :selrect :points :proportion :transform]))

(t/deftest a-shape-takes-its-geometry-from-one-side
  ;; the source widens the rect, the branch moves it, and the resolution
  ;; picks a geometry attribute from each: the merged rect takes every
  ;; geometry attribute and cache from the side a geometry attribute
  ;; was taken from the branch, the incoming one
  (let [base   (add-shape (empty-data) nil {:id rect-id :type :rect :name "R"
                                            :x 0 :y 0 :width 10 :height 10})
        source (reshape base rect-id {:width 30})
        branch (reshape base rect-id {:x 100})]
    (doseq [res [{:x :branch :width :source :proportion :source}
                 {:x :source :width :branch :proportion :source}]]
      (t/testing (pr-str res)
        (let [rect (get (objects (:data (merged base source branch {rect-id res}))) rect-id)]
          (t/is (= (geometry (get (objects branch) rect-id)) (geometry rect))))))
    (t/testing "every geometry attribute from the source"
      (let [rect (get (objects (:data (merged base source branch
                                              {rect-id {:x :source :width :source :proportion :source}})))
                      rect-id)]
        (t/is (= (geometry (get (objects source) rect-id)) (geometry rect)))))))

;; --- A merged document carries current derived values

(def ^:private group-id (uuid/custom 7 41))
(def ^:private child-a (uuid/custom 7 42))
(def ^:private child-b (uuid/custom 7 43))

(defn- group-base
  []
  (-> (empty-data)
      (add-shape nil {:id group-id :type :group :name "G" :x 0 :y 0 :width 30 :height 10})
      (add-shape group-id {:id child-a :type :rect :name "A" :x 0 :y 0 :width 10 :height 10})
      (add-shape group-id {:id child-b :type :rect :name "B" :x 20 :y 0 :width 10 :height 10})
      (cfc/process-changes [{:type :reg-objects :page-id page-id :shapes [child-a]}])))

(defn- rederived
  "Shape `id` of `data` with its group bounds derived again from its
  children."
  [data id]
  (get (objects (cfc/process-changes data [{:type :reg-objects :page-id page-id :shapes [id]}])) id))

(t/deftest a-group-takes-the-bounds-of-its-merged-children
  ;; each side moves one child out of the group's old bounds, so the
  ;; group's bounds conflict and neither side's describes both children
  (let [base   (group-base)
        source (reshape base child-a {:x -30})
        branch (reshape base child-b {:x 60})]
    (doseq [res [:source :branch]]
      (t/testing (str "group conflict resolved to " res)
        (let [data  (:data (merged base source branch {group-id res}))
              group (get (objects data) group-id)]
          (t/is (= [-30 60] [(:x (get (objects data) child-a)) (:x (get (objects data) child-b))]))
          (t/is (= (geometry (rederived data group-id)) (geometry group)))
          (t/is (== -30 (:x group)))
          (t/is (== 100 (:width group))))))))

(def ^:private flex-id (uuid/custom 7 51))
(def ^:private flex-child (uuid/custom 7 52))
(def ^:private source-child (uuid/custom 7 53))
(def ^:private branch-child (uuid/custom 7 54))

(defn- flex-base
  []
  (-> (empty-data)
      (add-shape nil {:id flex-id :type :frame :name "F" :x 0 :y 0 :width 200 :height 50
                      :layout :flex :layout-flex-dir :row
                      :layout-gap {:row-gap 0 :column-gap 10}})
      (add-shape flex-id {:id flex-child :type :rect :name "C1" :x 0 :y 0 :width 30 :height 30})))

(t/deftest a-merge-names-the-layouts-it-leaves-stale
  ;; each side adds a child to the same flex frame and lays it out after
  ;; the existing one: the merged frame holds both at the same place
  (let [base   (flex-base)
        source (add-shape base flex-id {:id source-child :type :rect :name "S"
                                        :x 40 :y 0 :width 30 :height 30})
        branch (add-shape base flex-id {:id branch-child :type :rect :name "B"
                                        :x 40 :y 0 :width 30 :height 30})]
    (t/testing "children both sides added"
      (t/is (= {page-id [flex-id]} (:stale-layouts (merged base source branch {})))))
    (t/testing "only the branch changed the layout's children"
      (t/is (empty? (:stale-layouts (merged base base branch {})))))
    (t/testing "the branch adds two children and the merge leaves one out"
      (let [branch (add-shape branch flex-id {:id source-child :type :rect :name "S"
                                              :x 80 :y 0 :width 30 :height 30})
            left   (bm/change-key {:kind :shape :page-id page-id :id branch-child})]
        (t/is (= {page-id [flex-id]} (:stale-layouts (merged base base branch {} #{left}))))))))

(t/deftest a-merge-names-the-texts-it-leaves-stale
  ;; the source rewrites the text and the resolution takes the words
  ;; from the source and the geometry from the branch: the words were
  ;; measured for the source's box, so unless the branch only moved the
  ;; text, the merged text needs measuring again
  (let [base   (text-base)
        source (set-attrs base text-id {:content (content "Hello world")
                                        :position-data (position-data "Hello world" 0 0)})
        split  {text-id {:content :source :x :branch :y :branch :width :branch :height :branch
                         :rotation :branch :transform :branch :transform-inverse :branch}}]
    (t/testing "the branch resizes the text"
      (let [branch (-> (reshape base text-id {:width 40})
                       (set-attrs text-id {:position-data (position-data "Hello" 0 0)}))]
        (t/is (= {page-id [text-id]} (:stale-texts (merged base source branch split))))))
    (t/testing "the branch rotates the text"
      (let [branch (-> (reshape base text-id {:rotation 30})
                       (set-attrs text-id {:position-data (position-data "Hello" 0 0)}))]
        (t/is (= {page-id [text-id]} (:stale-texts (merged base source branch split))))))
    (t/testing "an auto-height text grows with the words from the other side"
      (let [base   (set-attrs base text-id {:grow-type :auto-height})
            source (-> (set-attrs base text-id {:content (content "Hello world")
                                                :position-data (position-data "Hello world" 0 0)})
                       (reshape text-id {:height 40}))
            branch (-> (reshape base text-id {:x 50 :y 20})
                       (set-attrs text-id {:position-data (position-data "Hello" 50 20)}))]
        (t/is (= {page-id [text-id]} (:stale-texts (merged base source branch split))))))
    (t/testing "the branch only moves the text"
      (let [branch (-> (reshape base text-id {:x 50 :y 20})
                       (set-attrs text-id {:position-data (position-data "Hello" 50 20)}))]
        (t/is (empty? (:stale-texts (merged base source branch split))))))
    (t/testing "the words and the geometry come from the same side"
      (let [branch (-> (reshape base text-id {:width 40})
                       (set-attrs text-id {:position-data (position-data "Hello" 0 0)}))]
        (t/is (empty? (:stale-texts (merged base source branch {text-id :source}))))
        (t/is (empty? (:stale-texts (merged base source branch {text-id :branch}))))))))
