;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-c-test
  (:require
   [app.common.files.helpers :as cfh]
   [app.common.files.validate :as val]
   [app.common.transit :as transit]
   [app.common.types.file :as ctf]
   [app.common.types.objects-map :as omap]
   [app.common.uuid :as uuid]
   [clojure.test :refer [deftest is]]
   [save-validation-c :as c]))

(def ^:private tree
  {:root {:id :root :shapes [:a :b]}
   :a {:id :a :parent-id :root}
   :b {:id :b :parent-id :root :shapes [:c]}
   :c {:id :c :parent-id :b}
   :other {:id :other :shapes [:d]}
   :d {:id :d :parent-id :other}})

(defn- check-child
  [objects target expected reason]
  (let [work   (volatile! {})
        actual (c/lookup-child objects :root target work)]
    (is (= expected (:id actual)))
    (is (= (cfh/get-child objects :root target) actual))
    (is (= (if reason {reason 1} {}) (:ascent-fallbacks @work {})))
    (is (= (if reason 0 1) (:ascents @work 0)))))

(deftest component-root-is-its-own-member
  (check-child tree :root :root nil))

(deftest first-child-is-a-member
  (check-child tree :a :a nil))

(deftest last-child-under-another-head-on-the-page-is-not-a-member
  (check-child tree :d nil :outside))

(deftest last-child-after-a-leaf-can-be-proved
  (check-child tree :c :c nil))

(deftest cold-objects-use-descent-before-a-warm-ascent
  (let [obj (omap/from-data (update-vals tree transit/encode-str))]
    (check-child obj :c :c :unavailable)
    (check-child obj :c :c nil)))

(deftest missing-target-uses-the-original-search
  (check-child tree :missing nil :unavailable))

(deftest missing-ancestor-does-not-hide-a-descending-match
  (check-child (assoc-in tree [:c :parent-id] :missing) :c :c :unavailable))

(deftest actual-parent-lists-child-but-declared-parent-does-not
  (check-child (assoc-in tree [:c :parent-id] :a) :c :c :unlisted))

(deftest unlisted-child-cannot-enter-component-via-parent-id-alone
  (check-child (assoc-in tree [:d :parent-id] :root) :d nil :unlisted))

(deftest mismatched-internal-id-preserves-the-map-key-lookup
  (check-child (assoc-in tree [:c :id] :different) :c :different :identity))

(deftest wide-parent-with-last-target
  (let [ids  (vec (range 723))
        obj  (into {:root {:id :root :shapes ids}} (map #(vector % {:id % :parent-id :root})) ids)
        work (volatile! {})]
    (check-child obj 722 722 nil)
    (c/lookup-child obj :root 722 work)
    (is (= 723 (:sibling-comparisons @work)))
    (is (= 724 (:ascent-reads @work)))))

(deftest deep-path-has-a-bounded-ascent
  (let [obj (into {:root {:id :root :shapes [0]}}
                  (for [i (range 140)]
                    [i {:id i :parent-id (if (zero? i) :root (dec i)) :shapes [(inc i)]}]))]
    (check-child obj 139 139 :depth)))

(deftest cycle-outside-the-component-stops-before-revisiting
  (check-child (-> tree (assoc-in [:other :parent-id] :d) (assoc-in [:d :shapes] [:other]))
               :d nil :cycle))

(deftest earlier-malformed-branch-must-still-fail
  (let [obj (assoc-in tree [:a :shapes] 42)]
    (is (thrown? IllegalArgumentException (cfh/get-child obj :root :c)))
    (is (thrown? IllegalArgumentException (c/lookup-child obj :root :c nil)))))

(defn- damaged
  [id]
  (omap/from-data (assoc (update-vals tree transit/encode-str) id "not valid Transit")))

(deftest earlier-unreadable-sibling-is-not-skipped-even-for-a-warm-target
  (let [obj (damaged :a)]
    (is (= :c (:id (:c obj))))
    (is (= :b (:id (:b obj))))
    (is (= :root (:id (:root obj))))
    (is (thrown? Exception (cfh/get-child obj :root :c)))
    (is (thrown? Exception (c/lookup-child obj :root :c nil)))))

(deftest corrupt-target-outside-the-component-must-not-be-decoded
  (let [obj (damaged :d)]
    (check-child obj :d nil :unavailable)
    (is (thrown? Exception (get obj :d)))))

(deftest previous-branch-can-contain-an-unreadable-grandchild
  (let [obj (assoc (damaged :d) :a {:id :a :shapes [:d]})]
    (run! #(get obj %) [:root :c :b])
    (is (thrown? Exception (cfh/get-child obj :root :c)))
    (is (thrown? Exception (c/lookup-child obj :root :c nil)))))

(deftest missing-fragment-remains-an-infrastructure-failure
  (let [fault (ex-info "No fragment" {:code :fragment-not-found})
        hooks (c/hooks {#'val/find-ref-shape*
                        (fn [_ _ _ _] (ctf/get-component-shape {} {} :c))} nil)]
    (with-redefs [ctf/get-component-page (fn [_ _] (throw fault))]
      (with-redefs-fn hooks
        #(is (identical? fault (try (#'val/find-ref-shape* {} {} {} {})
                                    (catch Exception e e))))))))

(deftest lookup-keeps-library-and-page-metadata-after-first-library-misses
  (let [id1       (uuid/next)
        id2       (uuid/next)
        page-id   (uuid/next)
        component (uuid/next)
        library   (fn [id root]
                    {:id id :data {:id id :pages-index {page-id {:id page-id :objects tree}}
                                   :components {component {:id component :main-instance-page page-id
                                                           :main-instance-id root}}}})
        libs      {id1 (library id1 :other) id2 (library id2 :root)}
        shape     {:id :sub :component-file id2 :component-id component :parent-id :head :shape-ref :c}
        page      {:objects {:head {:id :head :component-id component :component-file id1}
                             :sub shape}}
        lookup    (fn [f p l s] (ctf/find-ref-shape f p l s :with-context? true))
        work      (volatile! {})
        hooks     (c/hooks {#'val/find-ref-shape* lookup} work)
        expected  (lookup {} page libs shape)
        actual    (with-redefs-fn hooks #(#'val/find-ref-shape* {} page libs shape))]
    (is (= :c (:id actual)))
    (is (= id2 (get-in (meta actual) [:file :id])))
    (is (= (meta expected) (meta actual)))
    (is (= 1 (:ascents @work)))
    (is (= {:outside 1} (:ascent-fallbacks @work)))))
