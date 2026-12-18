;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.worker.index-test
  (:require
   [app.common.files.builder :as fb]
   [app.common.files.changes :as ch]
   [app.common.geom.rect :as grc]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.worker.impl :as impl]
   [app.worker.index :as idx]
   [cljs.test :as t :include-macros true]
   [clojure.set :as set]))

(t/use-fixtures :each
  {:before #(reset! idx/state {:pages-index {}})})

(defn- make-page
  [name]
  (-> (fb/create-state)
      (fb/add-file {:name "Test"})
      (fb/add-page {:name name})
      (fb/add-shape {:type :rect :x 0 :y 0 :width 100 :height 100})
      (fb/get-current-page)))

(defn- initialize
  [page]
  (impl/handler {:cmd :index/initialize :page page}))

(defn- update-index
  [page-id changes]
  (impl/handler {:cmd :index/update :page-id page-id :changes changes}))

(defn- indexed-ids
  [state]
  {:pages     (set (keys (:pages-index state)))
   :selection (set (keys (::idx/selection state)))
   :snap      (set (keys (::idx/snap state)))})

(defn- add-rect-change
  [page-id shape-id]
  (let [shape (cts/setup-shape {:id shape-id :type :rect
                                :x 200 :y 200 :width 50 :height 50})]
    {:type :add-obj
     :id shape-id
     :page-id page-id
     :parent-id uuid/zero
     :frame-id uuid/zero
     :obj shape}))

(t/deftest finalize-drops-only-that-page
  (let [page-a (make-page "Page A")
        page-b (make-page "Page B")]
    (initialize page-a)
    (initialize page-b)
    (impl/handler {:cmd :index/finalize :page-id (:id page-a)})
    (t/is (= {:pages     #{(:id page-b)}
              :selection #{(:id page-b)}
              :snap      #{(:id page-b)}}
             (indexed-ids @idx/state)))))

(t/deftest finalize-unknown-page-is-noop
  (let [page (make-page "Page 1")]
    (initialize page)
    (let [before @idx/state]
      (impl/handler {:cmd :index/finalize :page-id (uuid/next)})
      (t/is (= before @idx/state)))))

(t/deftest update-ignores-pages-not-indexed
  (let [page    (make-page "Page 1")
        page-id (uuid/next)]
    (initialize page)
    (update-index page-id [(add-rect-change page-id (uuid/next))])
    (t/is (= {:pages     #{(:id page)}
              :selection #{(:id page)}
              :snap      #{(:id page)}}
             (indexed-ids @idx/state)))))

(t/deftest update-drops-indexes-of-deleted-page
  (let [page    (make-page "Page 1")
        page-id (:id page)]
    (initialize page)
    (update-index page-id [{:type :del-page :id page-id :page-id page-id}])
    (t/is (= {:pages #{} :selection #{} :snap #{}}
             (indexed-ids @idx/state)))))

(t/deftest update-indexes-new-shapes-of-indexed-page
  (let [page     (make-page "Page 1")
        page-id  (:id page)
        shape-id (uuid/next)]
    (initialize page)
    (update-index page-id [(add-rect-change page-id shape-id)])
    (t/is (contains? (get-in @idx/state [:pages-index page-id :objects]) shape-id))
    (t/is (contains? (set (impl/handler {:cmd :index/query-selection
                                         :page-id page-id
                                         :rect (grc/make-rect 190 190 70 70)}))
                     shape-id))))

(defn- get-stored-shape
  [page-id shape-id]
  (get-in @idx/state [:pages-index page-id :objects shape-id]))

(t/deftest initialize-stores-a-trimmed-page
  (let [page     (make-page "Page 1")
        shape-id (-> page :objects (dissoc uuid/zero) keys first)]
    (initialize page)
    (t/is (some? (get-stored-shape (:id page) shape-id)))
    (t/is (nil? (:name (get-stored-shape (:id page) shape-id))))))

(t/deftest update-stores-trimmed-fills
  (let [page     (make-page "Page 1")
        page-id  (:id page)
        shape-id (-> page :objects (dissoc uuid/zero) keys first)]
    (initialize page)
    (update-index page-id [{:type :mod-obj :id shape-id :page-id page-id
                            :operations [{:type :set :attr :fills
                                          :val [{:fill-color "#ff0000" :fill-opacity 1}]}]}])
    (t/is (= [{}] (:fills (get-stored-shape page-id shape-id))))))

(t/deftest update-renaming-a-shape-keeps-the-indexes
  (let [page     (make-page "Page 1")
        page-id  (:id page)
        shape-id (-> page :objects (dissoc uuid/zero) keys first)]
    (initialize page)
    (let [before @idx/state]
      (update-index page-id [{:type :mod-obj :id shape-id :page-id page-id
                              :operations [{:type :set :attr :name :val "renamed"}]}])
      (t/is (identical? (::idx/selection before) (::idx/selection @idx/state)))
      (t/is (identical? (::idx/snap before) (::idx/snap @idx/state))))))

(t/deftest update-skips-changes-the-indexes-do-not-read
  (let [page     (make-page "Page 1")
        page-id  (:id page)
        shape-id (-> page :objects (dissoc uuid/zero) keys first)]
    (initialize page)
    (let [before (get-in @idx/state [:pages-index page-id])]
      (update-index page-id [{:type :set-plugin-data :object-type :shape
                              :object-id shape-id :page-id page-id
                              :namespace "ns" :key "k" :value "v"}
                             {:type :mod-page :id page-id :page-id page-id :name "Renamed"}])
      (t/is (= before (get-in @idx/state [:pages-index page-id]))))))

(t/deftest every-change-type-is-replayed-or-skipped
  (let [known (set/union idx/index-change-types idx/skipped-change-types)]
    (t/is (= #{} (set/difference (into ch/resolved-types (keys (methods ch/process-change))) known))
          "Add the new change type to one set; replaying it may need attributes in `app.worker.trim`")
    (t/is (= #{} (set/intersection idx/index-change-types idx/skipped-change-types)))))

(t/deftest resolved-object-and-page-updates-match-reinitialization
  (let [page    (make-page "Resolved")
        page-id (:id page)
        id      (first (keys (dissoc (:objects page) uuid/zero)))
        guid    (uuid/next)
        guides  {guid {:id guid :axis :x :position 33}}
        changes [{:type :patch-entry :op :modify :id id :page-id page-id :set {:hidden true}}
                 {:type :patch-entry :section :pages-index :op :modify :id page-id
                  :set {:guides guides}}]]
    (initialize page)
    (update-index page-id changes)
    (let [indexed (get-in @idx/state [:pages-index page-id])]
      (initialize (-> page (assoc :guides guides) (assoc-in [:objects id :hidden] true)))
      (t/is (= (get-in @idx/state [:pages-index page-id]) indexed)))
    (update-index page-id [{:type :patch-entry :section :pages-index :id page-id :op :delete}])
    (t/is (= {:pages #{} :snap #{} :selection #{}} (indexed-ids @idx/state)))))

(t/deftest a-resolved-assignment-rebuilds-neither-page-index
  (let [page  (make-page "Current")
        other (make-page "Other")
        id    (first (keys (dissoc (:objects page) uuid/zero)))]
    (initialize page)
    (initialize other)
    (let [before @idx/state]
      (update-index (:id page) [{:type :patch-entry :op :modify :page-id (:id page)
                                 :id id :tokens {:set {:fill "Blue"}}}])
      (t/is (identical? (::idx/selection before) (::idx/selection @idx/state)))
      (t/is (identical? (::idx/snap before) (::idx/snap @idx/state)))
      (t/is (identical? (get-in before [:pages-index (:id other)])
                        (get-in @idx/state [:pages-index (:id other)]))))))

(t/deftest an-assignment-keeps-both-worker-indexes-across-five-large-pages
  (let [pages (mapv (fn [i]
                      (let [page (make-page (str "Page " i))
                            id   (:id page)
                            data {:pages [id] :pages-index {id page}}
                            adds (mapv #(add-rect-change id %) (repeatedly 199 uuid/next))]
                        (get-in (ch/process-changes data adds) [:pages-index id])))
                    (range 5))
        page  (first pages)
        id    (first (keys (dissoc (:objects page) uuid/zero)))]
    (run! initialize pages)
    (let [before @idx/state]
      (update-index (:id page) [{:type :patch-entry :op :modify :page-id (:id page)
                                 :id id :tokens {:set {:stroke-color "Border"}}}])
      (t/is (= 5 (count (::idx/selection before)) (count (::idx/snap before))))
      (t/is (identical? (::idx/selection before) (::idx/selection @idx/state)))
      (t/is (identical? (::idx/snap before) (::idx/snap @idx/state))))))

(t/deftest resolved-creation-and-deletion-update-selection
  (let [page    (make-page "Current")
        page-id (:id page)
        id      (uuid/next)
        obj     (:obj (add-rect-change page-id id))
        target  {:type :patch-entry :page-id page-id :id id}
        parent  (assoc target :op :modify :id uuid/zero)
        prior   (get-in page [:objects uuid/zero :shapes])
        hits    #(set (impl/handler {:cmd :index/query-selection :page-id page-id
                                     :rect (grc/make-rect 190 190 70 70)}))]
    (initialize page)
    (update-index page-id [(assoc target :op :create :value obj)
                           (assoc parent :set {:shapes (conj prior id)})])
    (t/is (contains? (hits) id))
    (update-index page-id [(assoc parent :set {:shapes prior}) (assoc target :op :delete)])
    (t/is (not (contains? (hits) id)))
    (let [updated (get-in @idx/state [:pages-index page-id])]
      (initialize page)
      (t/is (= (get-in @idx/state [:pages-index page-id]) updated)))))

(t/deftest update-skips-unknown-change-types
  (let [page     (make-page "Page 1")
        page-id  (:id page)
        shape-id (-> page :objects (dissoc uuid/zero) keys first)]
    (initialize page)
    (let [before (get-in @idx/state [:pages-index page-id])]
      (update-index page-id [{:type :unknown-change :id shape-id :page-id page-id}])
      (t/is (= before (get-in @idx/state [:pages-index page-id]))))))
