;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.worker-index-test
  (:require
   [app.common.files.changes :as cpc]
   [app.common.files.changes-builder :as pcb]
   [app.common.geom.rect :as grc]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.worker.impl :as impl]
   [app.worker.index :as index]
   [cljs.test :as t :include-macros true]))

(t/use-fixtures :each
  {:before cthi/reset-idmap!})

(t/deftest update-index-with-validate-shapes-changes
  ;; The index only holds pages, without the file id nor its components, so
  ;; a :validate-shapes change must not stop it from applying the others
  (let [;; ==== Setup
        file    (-> (cthf/sample-file :file1)
                    (ctho/add-simple-component :c01 :m01 :r01))
        page    (cthf/current-page file)
        main    (cths/get-shape file :m01)
        rect    (cts/setup-shape {:id (uuid/next) :type :rect :name "Rect"
                                  :x 0 :y 0 :width 10 :height 10})

        changes (-> (pcb/empty-changes nil (:id page))
                    (pcb/with-objects (:objects page))
                    (pcb/add-object rect)
                    (pcb/validate-shapes (:id page) [(:id main)] "test"))

        ;; ==== Action
        _       (impl/handler {:cmd :index/initialize :page page})
        _       (impl/handler {:cmd :index/update
                               :page-id (:id page)
                               :changes (:redo-changes changes)})]

    ;; ==== Check
    (t/is (some? (get-in @index/state [:pages-index (:id page) :objects (:id rect)])))))

(t/deftest update-index-with-a-page-shape-replacement
  (let [page    (cthf/current-page (cthf/sample-file :file1))
        page-id (:id page)
        id      (uuid/next)
        rect    (cts/setup-shape {:id id :type :rect :name "Rect"
                                  :parent-id uuid/zero :frame-id uuid/zero
                                  :x 0 :y 0 :width 10 :height 10})
        page    (-> page (assoc-in [:objects id] rect) (update-in [:objects uuid/zero :shapes] conj id))
        value   (assoc rect :hidden true :extension "not indexed")]
    (try
      (impl/handler {:cmd :index/initialize :page page})
      (impl/handler {:cmd :index/update :page-id page-id
                     :changes [{:type :patch-entry :page-id page-id :id id :op :replace :value value}]})
      (let [indexed (get-in @index/state [:pages-index page-id :objects id])]
        (t/is (true? (:hidden indexed)))
        (t/is (not (contains? indexed :extension))))
      (finally
        (impl/handler {:cmd :index/finalize :page-id page-id})))))

(defn- index-contents
  [page-id x]
  (let [bounds (grc/make-rect (- x 1) -1 12 12)]
    [(set (impl/handler {:cmd :index/query-selection :page-id page-id :rect bounds :using-selrect? true}))
     (into #{} (comp (mapcat second) (map :id))
           (impl/handler {:cmd :index/query-snap :page-id page-id :bounds bounds
                          :frame-id uuid/zero :axis :x :ranges [[x (+ x 10)]]}))]))

(t/deftest resync-indexes-a-created-shape-and-its-modified-and-replaced-versions
  (let [file    (cthf/sample-file :file1)
        page    (cthf/current-page file)
        page-id (:id page)
        id      (uuid/next)
        shape   (fn [x]
                  (cts/setup-shape {:id id :type :rect :name "Rect" :parent-id uuid/zero
                                    :frame-id uuid/zero :x x :y 0 :width 10 :height 10}))
        patch   {:type :patch-entry :page-id page-id :id id}
        created [{:type :patch-entry :page-id page-id :id uuid/zero :op :modify :set {:shapes [id]}}
                 (assoc patch :op :create :value (shape 0))]
        sync    (fn [f changes]
                  (let [f (cpc/process-file-changes f changes :exact)]
                    (impl/handler {:cmd :index/resync :page-id page-id
                                   :page (get-in f [:data :pages-index page-id])})
                    f))]
    (try
      (impl/handler {:cmd :index/initialize :page page})
      (let [created (sync file created)]
        (t/is (= [#{id} #{id}] (index-contents page-id 0)))
        (let [hidden (sync created [(assoc patch :op :modify :set {:hidden true})])]
          (t/is (= [#{} #{}] (index-contents page-id 0)))
          (sync hidden [(assoc patch :op :replace :value (shape 50))])
          (t/is (= [#{id} #{id}] (index-contents page-id 50)))
          (t/is (= [#{} #{}] (index-contents page-id 0)))))
      (finally
        (impl/handler {:cmd :index/finalize :page-id page-id})))))

(t/deftest resync-drops-both-indexes-of-a-deleted-page-and-ignores-an-unopened-page
  (let [file     (cthf/sample-file :file1)
        page     (cthf/current-page file)
        page-id  (:id page)
        other-id (uuid/next)
        changed  (cpc/process-file-changes file [{:type :patch-entry :section :pages-index
                                                  :id page-id :op :delete}] :exact)]
    (try
      (impl/handler {:cmd :index/initialize :page page})
      (impl/handler {:cmd :index/resync :page-id other-id :page (assoc page :id other-id)})
      (impl/handler {:cmd :index/resync :page-id page-id :page (get-in changed [:data :pages-index page-id])})
      (t/is (not (contains? (:pages-index @index/state) page-id)))
      (t/is (not (contains? (:pages-index @index/state) other-id)))
      (t/is (= [#{} #{}] (index-contents page-id 0)))
      (finally
        (impl/handler {:cmd :index/finalize :page-id page-id})))))
