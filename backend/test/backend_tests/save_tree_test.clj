;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.save-tree-test
  (:require
   [app.common.files.validate :as val]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.variants :as thv]
   [app.common.transit :as transit]
   [app.common.types.objects-map :as omap]
   [app.common.uuid :as uuid]
   [app.features.fdata :as fdata]
   [app.features.save.tree :as tree]
   [app.util.pointer-map :as pmap]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(defn- sample
  []
  (-> (thf/sample-file :file :page-label :page)
      (tho/add-frame-with-child :frame :rect)))

(defn- path
  []
  [:data :pages-index (thi/id :page) :objects])

(defn- prepare
  [file]
  (-> file fdata/enable-objects-map fdata/enable-pointer-map))

(defn- selection
  []
  {:pages #{(thi/id :page)} :schema #{(thi/id :page)} :components #{}})

(defn- facts
  [file]
  (tree/get-facts (prepare file) (selection)))

(t/deftest schema-only-pages-are-not-certified
  (let [file    (-> (sample)
                    (thf/add-sample-page :other)
                    (thv/add-variant :board :a :main :b :second)
                    prepare)
        changes [{:type :mod-page :id (thi/id :page) :name "Page"}
                 {:type :set-plugin-data :object-id (thi/id :other) :object-type :page
                  :namespace :test :key "key" :value "value"}]
        scope   (val/get-affected-scope changes)]
    (val/validate-file-affected! file {(:id file) file} changes)
    (val/validate-file-schema-affected! file changes)
    (t/is (= #{(thi/id :page) (thi/id :other)} (:schema scope)))
    (t/is (= {:tree #{(thi/id :page)} :variants false} (tree/get-facts file scope)))))

(t/deftest variant-presence-covers-the-whole-pass
  (let [file (-> (sample)
                 (thf/add-sample-page :other)
                 (thv/add-variant :board :a :main :b :second)
                 prepare)
        ids  #{(thi/id :page) (thi/id :other)}]
    (t/is (= {:tree ids :variants true} (tree/get-facts file {:pages ids :schema ids})))))

(t/deftest acquisition-does-not-load-other-pages
  (let [file (prepare (sample))
        cold (pmap/create (uuid/next) {:file-id (:id file)})
        file (assoc-in file [:data :pages-index (uuid/next)] cold)]
    (t/is (= {:tree #{(thi/id :page)} :variants false} (tree/get-facts file (selection))))
    (t/is (not (pmap/loaded? cold)))))

(t/deftest a-cold-selected-page-does-not-supply-facts
  (let [file (prepare (sample))
        cold (pmap/create (uuid/next) {:file-id (:id file)})]
    (t/is (nil? (tree/get-facts (assoc-in file [:data :pages-index (thi/id :page)] cold) (selection))))
    (t/is (not (pmap/loaded? cold)))))

(t/deftest a-cold-component-index-cannot-prove-lookup-roots
  (let [file (prepare (sample))
        cold (pmap/create (uuid/next) {:file-id (:id file)})]
    (t/is (nil? (tree/get-facts (assoc-in file [:data :components] cold) (selection))))
    (t/is (not (pmap/loaded? cold)))))

(t/deftest an-unexpected-component-pointer-cannot-trigger-a-load
  (let [file (prepare (sample))
        cold (pmap/create (uuid/next) {:file-id (:id file)})
        file (assoc-in file [:data :components (uuid/next)] cold)]
    (t/is (nil? (tree/get-facts file (selection))))
    (t/is (not (pmap/loaded? cold)))))

(t/deftest the-component-scan-shares-the-acquisition-budget
  (let [file       (prepare (sample))
        components (into {} (map (fn [i] [(uuid/custom 47 i) {:deleted true}])) (range 100000))]
    (t/is (nil? (tree/get-facts (assoc-in file [:data :components] components) (selection))))))

(t/deftest cached-misses-cannot-replace-an-unread-entry
  (let [file    (update-in (prepare (sample)) (path) omap/create)
        objects (get-in file (path))]
    (get objects uuid/zero)
    (get objects (thi/id :frame))
    (get objects (uuid/next))
    (t/is (nil? (tree/get-facts file (selection))))
    (get objects (thi/id :rect))
    (t/is (= #{(thi/id :page)} (:tree (tree/get-facts file (selection)))))))

(t/deftest a-disconnected-cycle-cannot-supply-a-tree-proof
  (let [file  (sample)
        frame (thi/id :frame)
        rect  (thi/id :rect)]
    (t/is (nil? (facts (-> file
                           (assoc-in (conj (path) uuid/zero :shapes) [])
                           (assoc-in (conj (path) frame :parent-id) rect)
                           (assoc-in (conj (path) rect :shapes) [frame])))))))

(t/deftest repeated-visits-cannot-hide-an-orphan
  (let [file (-> (sample) (tho/add-rect :orphan))]
    (t/is (nil? (facts (assoc-in file (conj (path) uuid/zero :shapes)
                                 [(thi/id :frame) (thi/id :frame)]))))))

(t/deftest an-inconsistent-backlink-does-not-certify
  (let [file (sample)]
    (t/is (nil? (facts (assoc-in file (conj (path) (thi/id :rect) :parent-id) uuid/zero))))))

(t/deftest the-root-must-be-its-own-parent
  (let [file (sample)]
    (t/is (nil? (facts (assoc-in file (conj (path) uuid/zero :parent-id) (thi/id :frame)))))))

(t/deftest a-component-must-not-search-an-ordinary-subtree
  (let [file (-> (sample) (tho/add-minimal-component :component :main))]
    (t/is (some? (facts file)))
    (t/is (nil? (facts (assoc-in file [:data :components (thi/id :component) :main-instance-id]
                                 (thi/id :frame)))))))

(defn- wide-page
  [n]
  (let [file (sample)
        rect (get-in file (conj (path) (thi/id :rect)))
        ids  (mapv #(uuid/custom 88 %) (range n))]
    (-> file
        (update-in (path) dissoc (:id rect))
        (update-in (path) into (map (fn [id] [id (assoc rect :id id)]) ids))
        (assoc-in (conj (path) (thi/id :frame) :shapes) ids))))

(t/deftest acquisition-is-not-limited-to-1024-shapes
  (t/is (some? (facts (wide-page 4096)))))

(t/deftest overwide-child-vectors-cannot-supply-facts
  (t/is (nil? (facts (wide-page 4097)))))

(defn- chain
  [n]
  (let [ids (into [uuid/zero] (map #(uuid/custom 37 %)) (range 1 n))]
    (reduce-kv (fn [objects i id]
                 (assoc objects id {:id id :type (if (zero? i) :frame :group)
                                    :parent-id (get ids (dec i) uuid/zero)
                                    :frame-id uuid/zero
                                    :shapes (if-let [child (get ids (inc i))] [child] [])}))
               {} ids)))

(defn- extend-path?
  [n]
  (tree/valid-changes? (volatile! 100000) (volatile! 1024) (chain (dec n)) (chain n)
                       #{(uuid/custom 37 (- n 2)) (uuid/custom 37 (dec n))} false))

(t/deftest the-root-counts-toward-the-new-path-limit
  (t/is (extend-path? 64))
  (t/is (not (extend-path? 65))))

(t/deftest the-old-path-is-bounded-on-removal
  (t/is (not (tree/valid-changes? (volatile! 100000) (volatile! 1024) (chain 65) (chain 64)
                                  #{(uuid/custom 37 63) (uuid/custom 37 64)} false))))

(t/deftest the-node-limit-includes-ancestors-and-is-shared-across-pages
  (let [budget    (volatile! 100000)
        remaining (volatile! 1024)
        extend    #(tree/valid-changes? budget remaining (chain 63) (chain 64)
                                        #{(uuid/custom 37 62) (uuid/custom 37 63)} false)]
    ;; Reusing ids on another page still consumes that page's whole path.
    (t/is (every? true? (repeatedly 16 extend)))
    (t/is (not (extend)))))

(t/deftest a-wide-reorder-does-not-open-the-siblings
  (let [before  (wide-page 4096)
        objects (-> (get-in before (path)) omap/wrap omap/create)
        frame   (thi/id :frame)
        after   (update-in objects [frame :shapes] #(vec (reverse %)))
        decode  transit/decode-str]
    (with-redefs [transit/decode-str (fn [& args]
                                       (let [shape (apply decode args)]
                                         (t/is (= uuid/zero (:id shape)))
                                         shape))]
      (t/is (tree/valid-changes? (volatile! 100000) (volatile! 2) objects after #{frame} false)))
    (t/is (not (tree/valid-changes? (volatile! 8191) (volatile! 2) objects after #{frame} false)))))

(t/deftest a-frame-check-cannot-open-a-node-outside-the-proven-paths
  (let [file    (sample)
        objects (get-in file (path))
        rect    (thi/id :rect)
        after   (assoc-in objects [rect :frame-id] (uuid/next))]
    (t/is (not (tree/valid-changes? (volatile! 100000) (volatile! 3) objects after #{rect} false)))))

(t/deftest an-oversized-final-child-list-delegates
  (let [before  (wide-page 4096)
        objects (get-in before (path))
        id      (uuid/next)
        frame   (thi/id :frame)
        after   (-> objects
                    (update-in [frame :shapes] conj id)
                    (assoc id {:id id :parent-id frame :frame-id frame}))]
    (t/is (not (tree/valid-changes? (volatile! 100000) (volatile! 1024) objects after #{frame id} false)))))

(t/deftest an-invalid-child-container-cannot-be-treated-as-a-variant-leaf
  (let [old   (chain 1)
        id    (uuid/next)
        after (-> old
                  (assoc-in [uuid/zero :shapes] [id])
                  (assoc id {:id id :parent-id uuid/zero :frame-id uuid/zero :shapes :invalid}))]
    (t/is (not (tree/valid-changes? (volatile! 100000) (volatile! 1024) old after #{uuid/zero id} true)))))
