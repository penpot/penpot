;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns common-tests.files-branch-merge-page-ids-test
  "Conflicts on entities that live inside a page (default grids, page
  plugin data, guides, flows) resolve per page: the same id on two pages
  names two entities, and one resolution must not answer for both.
  Shape conflicts keep the bare shape id the compare panel reads."
  (:require
   [app.common.files.branch-merge :as bm]
   [app.common.files.changes :as cfc]
   [app.common.types.page :as ctp]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctst]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(def ^:private p1 (uuid/custom 9 1))
(def ^:private p2 (uuid/custom 9 2))

(defn- two-pages
  "File data with pages `p1` and `p2`, both carrying `attrs`, the way a
  duplicated page carries the ids of the page it copies."
  [attrs]
  {:pages-index {p1 (merge {:id p1 :name "Page 1" :objects {}} attrs)
                 p2 (merge {:id p2 :name "Page 2" :objects {}} attrs)}
   :pages [p1 p2]
   :colors {} :typographies {} :media {} :components {}})

(defn- kind-conflicts
  "The summary's conflicts of `kind`, by page."
  [summary kind]
  (into {}
        (comp (filter #(= kind (:kind %)))
              (map (juxt :page-id identity)))
        (:conflicts summary)))

(defn- resolutions
  "Resolution map from `id side` pairs, a later pair overriding an
  earlier one on the same id."
  [& pairs]
  (into {} (map vec) (partition 2 pairs)))

(defn- merged
  "The source after merging `branch` into it under `resolutions`, through
  the production change pipeline."
  [base source branch resolutions]
  (let [summary (bm/compute-merge base source branch :branch->source)
        {:keys [changes unsupported]} (bm/compute-changes base source branch resolutions summary)]
    (t/is (empty? unsupported))
    (cfc/process-changes source changes)))

;; --- default grids ---

(defn- grid [size] {:size size :color {:color "#cccccc" :opacity 0.5}})

(defn- grids-case
  []
  {:base   (two-pages {:default-grids {:square (grid 8)}})
   :source (two-pages {:default-grids {:square (grid 16)}})
   :branch (two-pages {:default-grids {:square (grid 32)}})})

(defn- square-of [data pid] (get-in data [:pages-index pid :default-grids :square]))

(t/deftest grid-conflicts-on-two-pages-have-distinct-ids
  (let [{:keys [base source branch]} (grids-case)
        conflicts (kind-conflicts (bm/compute-merge base source branch :branch->source) :page-grid)]
    (t/is (= #{p1 p2} (set (keys conflicts))))
    (t/is (not= (:id (get conflicts p1)) (:id (get conflicts p2))))
    (t/is (not= (:key (get conflicts p1)) (:key (get conflicts p2))))))

(t/deftest grid-resolutions-apply-per-page
  (let [{:keys [base source branch]} (grids-case)
        conflicts (kind-conflicts (bm/compute-merge base source branch :branch->source) :page-grid)
        id-on     (fn [pid] (:id (get conflicts pid)))]
    (t/testing "a resolution per page takes its own side on each page"
      (let [data (merged base source branch (resolutions (id-on p1) :branch (id-on p2) :source))]
        (t/is (= (grid 32) (square-of data p1)))
        (t/is (= (grid 16) (square-of data p2)))))
    (t/testing "an unscoped resolution still answers for every page"
      (let [data (merged base source branch {:square :branch})]
        (t/is (= (grid 32) (square-of data p1)))
        (t/is (= (grid 32) (square-of data p2)))))
    (t/testing "a page's own resolution wins over the unscoped one"
      (let [data (merged base source branch (resolutions :square :branch (id-on p2) :source))]
        (t/is (= (grid 32) (square-of data p1)))
        (t/is (= (grid 16) (square-of data p2)))))))

;; --- page plugin data ---

(defn- plugin-case
  []
  {:base   (two-pages {:plugin-data {:my-plugin {"foo" "a"}}})
   :source (two-pages {:plugin-data {:my-plugin {"foo" "s"}}})
   :branch (two-pages {:plugin-data {:my-plugin {"foo" "b"}}})})

(defn- foo-of [data pid] (get-in data [:pages-index pid :plugin-data :my-plugin "foo"]))

(t/deftest plugin-conflicts-on-two-pages-have-distinct-ids
  (let [{:keys [base source branch]} (plugin-case)
        conflicts (kind-conflicts (bm/compute-merge base source branch :branch->source) :page-plugin)]
    (t/is (= #{p1 p2} (set (keys conflicts))))
    (t/is (not= (:id (get conflicts p1)) (:id (get conflicts p2))))
    (t/is (not= (:key (get conflicts p1)) (:key (get conflicts p2))))))

(t/deftest plugin-resolutions-apply-per-page
  (let [{:keys [base source branch]} (plugin-case)
        conflicts (kind-conflicts (bm/compute-merge base source branch :branch->source) :page-plugin)
        id-on     (fn [pid] (:id (get conflicts pid)))]
    (t/testing "a resolution per page takes its own side on each page"
      (let [data (merged base source branch (resolutions (id-on p1) :branch (id-on p2) :source))]
        (t/is (= "b" (foo-of data p1)))
        (t/is (= "s" (foo-of data p2)))))
    (t/testing "an unscoped resolution still answers for every page"
      (let [data (merged base source branch {[:my-plugin "foo"] :branch})]
        (t/is (= "b" (foo-of data p1)))
        (t/is (= "b" (foo-of data p2)))))
    (t/testing "a page's own resolution wins over the unscoped one"
      (let [data (merged base source branch (resolutions [:my-plugin "foo"] :branch (id-on p2) :source))]
        (t/is (= "b" (foo-of data p1)))
        (t/is (= "s" (foo-of data p2)))))))

;; --- guides, which a duplicated page copies with their ids ---

(def ^:private guide-id (uuid/custom 9 10))

(defn- guide-at [position] {:id guide-id :axis :x :position position})

(t/deftest guide-resolutions-apply-per-page
  (let [base      (two-pages {:guides {guide-id (guide-at 10)}})
        source    (two-pages {:guides {guide-id (guide-at 20)}})
        branch    (two-pages {:guides {guide-id (guide-at 30)}})
        conflicts (kind-conflicts (bm/compute-merge base source branch :branch->source) :page-guide)
        id-on     (fn [pid] (:id (get conflicts pid)))
        pos-of    (fn [data pid] (get-in data [:pages-index pid :guides guide-id :position]))]
    (t/is (not= (id-on p1) (id-on p2)))
    (let [data (merged base source branch (resolutions (id-on p1) :branch (id-on p2) :source))]
      (t/is (= 30 (pos-of data p1)))
      (t/is (= 20 (pos-of data p2))))
    (let [data (merged base source branch {guide-id :branch})]
      (t/is (= 30 (pos-of data p1)))
      (t/is (= 30 (pos-of data p2))))))

;; --- shapes, which a duplicated page copies with their ids ---

(def ^:private shape-id (uuid/custom 9 20))

(defn- page-with-rect
  [pid name rect-name]
  (let [shape (cts/setup-shape {:id shape-id :type :rect :name rect-name
                                :x 0 :y 0 :width 10 :height 10})]
    (ctst/add-shape shape-id shape (ctp/make-empty-page {:id pid :name name})
                    uuid/zero uuid/zero nil true)))

(defn- rect-pages
  [rect-name]
  {:pages-index {p1 (page-with-rect p1 "Page 1" rect-name)
                 p2 (page-with-rect p2 "Page 2" rect-name)}
   :pages [p1 p2]
   :colors {} :typographies {} :media {} :components {}})

(defn- rect-name-of [data pid] (get-in data [:pages-index pid :objects shape-id :name]))

(t/deftest shape-conflicts-keep-the-bare-shape-id
  ;; the compare panel reads a shape conflict's id as the shape's id, so
  ;; the summary keeps it bare and a resolution keyed by it answers for
  ;; every page that holds the shape
  (let [base      (rect-pages "base")
        source    (rect-pages "source")
        branch    (rect-pages "branch")
        conflicts (kind-conflicts (bm/compute-merge base source branch :branch->source) :shape)]
    (t/is (= #{p1 p2} (set (keys conflicts))))
    (t/is (= shape-id (:id (get conflicts p1)) (:id (get conflicts p2))))
    (t/is (not= (:key (get conflicts p1)) (:key (get conflicts p2))))
    (let [data (merged base source branch {shape-id :branch})]
      (t/is (= "branch" (rect-name-of data p1)))
      (t/is (= "branch" (rect-name-of data p2))))))
