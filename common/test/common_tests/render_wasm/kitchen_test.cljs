;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.render-wasm.kitchen-test
  (:require
   [app.common.kitchen.installed :as installed]
   [app.common.render-wasm.kitchen :as wkitchen]
   [app.common.render-wasm.wasm :as wasm]
   [clojure.test :as t]))

(defn- create-module
  "A module that records the Kitchen calls it gets in `calls`."
  [calls]
  #js {:_kitchen_set_active (fn [low high] (swap! calls conj [:active low high]))
       :_kitchen_set_variant (fn [index variant] (swap! calls conj [:variant index variant]))
       :_kitchen_clear_shape (fn [] (swap! calls conj [:clear]))})

(def ^:private experiments
  [{:id :one :variants [{:id :default}]}
   {:id :two :variants [{:id :first} {:id :second}]}])

;; ---- Active set

(t/deftest the-active-set-is-sent-once-per-change
  (let [calls  (atom [])
        module (create-module calls)]
    (with-redefs [wasm/internal-module module
                  installed/experiments experiments]
      (wkitchen/send-active-experiments {:two :second})
      (wkitchen/send-active-experiments {:two :second})
      (t/is (= [[:variant 1 1] [:active 2r10 0]] @calls))
      (wkitchen/send-active-experiments {})
      (t/is (= [:active 0 0] (last @calls))))))

(t/deftest a-renderer-without-kitchen-gets-no-calls
  (with-redefs [wasm/internal-module #js {}]
    (t/is (nil? (wkitchen/send-active-experiments {:one :default})))))

;; ---- Feeds

(defn- record-feed
  [calls attr]
  (fn [value shape] (swap! calls conj [:feed attr value (:name shape)])))

(t/deftest a-shape-with-a-fed-attribute-needs-the-tail
  (let [needs? (wkitchen/extend-needs-shape-tail (constantly false) [[:exp.one/a identity]])]
    (t/is (true? (needs? {:exp.one/a 1})))
    (t/is (false? (needs? {:name "x"})))))

(t/deftest core-still-decides-the-tail
  (let [needs? (wkitchen/extend-needs-shape-tail (constantly true) [[:exp.one/a identity]])]
    (t/is (true? (needs? {:name "x"})))))

(t/deftest the-tail-clears-the-shape-and-feeds-its-attributes
  (let [calls (atom [])
        write (wkitchen/extend-write-shape-tail #(swap! calls conj [:core %])
                                                [[:exp.one/a (record-feed calls :a)]
                                                 [:exp.one/b (record-feed calls :b)]])]
    (with-redefs [wasm/internal-module (create-module calls)]
      (write {:name "r" :exp.one/a 1})
      (t/is (= [[:core {:name "r" :exp.one/a 1}] [:clear] [:feed :a 1 "r"]] @calls)))))

(t/deftest a-changed-fed-attribute-goes-to-its-feed
  (let [calls (atom [])
        set-attr (wkitchen/extend-set-wasm-attr (fn [_ attr] [attr])
                                                [[:exp.one/a (record-feed calls :a)]])]
    (with-redefs [wasm/context-initialized? true]
      (t/is (nil? (set-attr {:name "r" :exp.one/a 2} :exp.one/a)))
      (t/is (nil? (set-attr {:name "r"} :exp.one/a)))
      (t/is (= [[:feed :a 2 "r"] [:feed :a nil "r"]] @calls))
      (t/is (= [:name] (set-attr {} :name))))))

(t/deftest a-renderer-not-ready-gets-no-feed
  (let [calls (atom [])
        set-attr (wkitchen/extend-set-wasm-attr (constantly nil)
                                                [[:exp.one/a (record-feed calls :a)]])]
    (with-redefs [wasm/context-initialized? false]
      (set-attr {:exp.one/a 2} :exp.one/a)
      (t/is (empty? @calls)))))
