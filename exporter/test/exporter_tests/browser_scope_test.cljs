;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns exporter-tests.browser-scope-test
  "The browser batch, against a stub pool with stub pages."
  (:require
   ["generic-pool" :as gp]
   ["node:os" :as os]
   [app.common.uuid :as uuid]
   [cljs.test :as t :include-macros true]
   [exporter.browser.scope :as scope]
   [exporter.config :as cf]
   [exporter.renderer.browser :as driver]))

(defn- stub-locator
  []
  #js {:waitFor    (fn [_opts] (js/Promise.resolve nil))
       :screenshot (fn [_opts] (js/Promise.resolve nil))})

(defn- stub-page
  [calls]
  #js {:goto            (fn [url _opts]
                          (swap! calls conj [:goto (str url)])
                          (js/Promise.resolve nil))
       :waitForTimeout  (fn [ms] (swap! calls conj [:sleep ms]) (js/Promise.resolve nil))
       :waitForFunction (fn [_src _arg _opts] (js/Promise.resolve nil))
       :locator         (fn [sel] (swap! calls conj [:select sel]) (stub-locator))
       :$$              (fn [sel]
                          (swap! calls conj [:select-all sel])
                          (js/Promise.resolve #js []))
       :evaluate        (fn [_f & _args] (js/Promise.resolve nil))})

(defn- stub-context
  [page]
  #js {:newPage (fn [] (js/Promise.resolve page))
       :close   (fn [] (js/Promise.resolve nil))})

(defn- stub-browser
  [page]
  #js {:newContext  (fn [_opts] (js/Promise.resolve (stub-context page)))
       :isConnected (fn [] true)
       :close       (fn [] (js/Promise.resolve nil))})

(defn- stub-pool
  [calls]
  (let [page (stub-page calls)]
    (gp/createPool #js {:create   (fn [] (js/Promise.resolve (stub-browser page)))
                        :destroy  (fn [browser] (.close ^js browser))
                        :validate (fn [_] true)}
                   #js {:max 2 :min 0})))

(defn- test-cfg
  [calls]
  {:exporter.browser/pool (stub-pool calls)
   :exporter/tmpdir       (os/tmpdir)
   :base-uri              (cf/get-internal-uri)
   :public-uri            (cf/get :public-uri)
   :svgo?                 false})

(defn- test-params
  [id]
  {:file-id (uuid/next)
   :page-id (uuid/next)
   :token   "token"
   :scale   1
   :type    :png
   :objects [{:id id :name id :suffix ".png" :filename (str id ".png")}]})

(t/deftest ^:async run-fires-every-export-through-its-own-checkout
  (try
    (let [calls (atom [])
          seen  (atom [])]
      (await (scope/run (assoc (test-cfg calls)
                               :exporter.renderer/on-object (fn [object] (swap! seen conj object) nil)
                               :exporter.renderer/check-cancelled (fn [] nil))
                        [(test-params "a") (test-params "b")]))
      (t/is (= ["a" "b"] (mapv :id @seen)))
      (t/is (= 2 (count (filter #(and (vector? %) (= :goto (first %))) @calls)))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async run-rejects-on-the-first-failure
  (try
    (let [calls (atom [])]
      (try
        (await (scope/run (assoc (test-cfg calls)
                                 :exporter.renderer/on-object (fn [_] (throw (ex-info "on-object broke" {})))
                                 :exporter.renderer/check-cancelled (fn [] nil))
                          [(test-params "a")]))
        (t/is false "run should have rejected a failing on-object")
        (catch :default cause
          (t/is (= "on-object broke" (ex-message cause))))))
    (catch :default cause
      (t/is false (str "unexpected failure: " (ex-message cause))))))

(t/deftest ^:async jobs-serialize-partitions-but-progress-concurrently
  (let [started (atom [])
        release (atom {})
        render  (fn [_ params _ _]
                  (let [id (:id params)]
                    (swap! started conj id)
                    (if (#{"a1" "b1"} id)
                      (js/Promise. (fn [resolve] (swap! release assoc id resolve)))
                      (js/Promise.resolve nil))))]
    (with-redefs [driver/render render]
      (let [a (scope/run {} [{:id "a1"} {:id "a2"} {:id "a3"}])
            b (scope/run {} [{:id "b1"} {:id "b2"}])]
        (t/is (= ["a1" "b1"] @started))
        ((get @release "a1") nil)
        (await a)
        (t/is (= ["a1" "b1" "a2" "a3"] @started))
        ((get @release "b1") nil)
        (await b)
        (t/is (= ["a1" "b1" "a2" "a3" "b2"] @started))))))

(t/deftest ^:async jobs-share-the-pool-without-queuing-their-own-partitions
  (let [calls    (atom [])
        started  (atom [])
        releases (atom [])
        ready    (atom nil)
        barrier  (js/Promise. (fn [resolve] (reset! ready resolve)))
        page     (stub-page calls)
        _        (aset page "locator"
                       (fn [selector]
                         #js {:waitFor (fn [_] (js/Promise.resolve nil))
                              :screenshot
                              (fn [_]
                                (swap! started conj selector)
                                (if (<= (count @started) 2)
                                  (js/Promise.
                                   (fn [resolve]
                                     (swap! releases conj resolve)
                                     (when (= 2 (count @releases))
                                       (@ready nil))))
                                  (js/Promise.resolve nil)))}))
        pool     (gp/createPool #js {:create (fn [] (js/Promise.resolve (stub-browser page)))
                                     :destroy (fn [browser] (.close ^js browser))}
                                #js {:max 2 :min 0 :acquireTimeoutMillis 10000})
        cfg      (assoc (test-cfg calls)
                        :exporter.browser/pool pool
                        :exporter.renderer/on-object (fn [_] nil)
                        :exporter.renderer/check-cancelled (fn [] nil))
        a        (scope/run cfg (mapv test-params ["a1" "a2" "a3"]))
        b        (scope/run cfg (mapv test-params ["b1" "b2" "b3"]))]
    (try
      (await barrier)
      (t/is (= #{"#screenshot-a1" "#screenshot-b1"} (set @started)))
      (t/is (= 0 (.-pending ^js pool)))
      (doseq [resolve @releases] (resolve nil))
      (await (js/Promise.all #js [a b]))
      (t/is (= 6 (count @started)))
      (finally
        (doseq [resolve @releases] (resolve nil))
        (await (.drain ^js pool))
        (await (.clear ^js pool))))))

(t/deftest ^:async failure-stops-subsequent-partitions
  (let [started (atom [])
        failure (js/Error. "render failed")]
    (with-redefs [driver/render (fn [_ params _ _]
                                  (swap! started conj (:id params))
                                  (js/Promise.reject failure))]
      (try
        (await (scope/run {} [{:id "a"} {:id "b"}]))
        (t/is false "run should reject")
        (catch :default cause
          (t/is (identical? failure cause))
          (t/is (= ["a"] @started)))))))
