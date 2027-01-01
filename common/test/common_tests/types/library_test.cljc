;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.types.library-test
  (:require
   [app.common.json :as json]
   [app.common.schema :as sm]
   [app.common.types.grid :as ctg]
   [app.common.types.library :as ctl]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(def ^:private library-id (uuid/next))
(def ^:private color-id (uuid/next))

(def ^:private gradient
  {:type :linear :start-x 0 :start-y 0 :end-x 1 :end-y 1 :width 1
   :stops [{:color "#ff0000" :opacity 1 :offset 0}
           {:color "#00ff00" :opacity 1 :offset 1}]})

(defn- make-board
  [grid-color]
  (cts/setup-shape
   {:type :frame
    :name "Board"
    :x 0 :y 0 :width 100 :height 100
    :shadow [{:id (uuid/next) :style :drop-shadow :hidden false
              :offset-x 4 :offset-y 4 :blur 0 :spread 0
              :color {:color "#ff0000" :opacity 1
                      :ref-id color-id :ref-file library-id}}]
    :grids [{:type :square :display true
             :params {:size 16
                      :color (merge {:color "#ff0000" :opacity 1} grid-color)}}]}))

(defn- sync-board
  [board library-color]
  (ctl/sync-colors board library-id (when library-color {color-id library-color})))

(def ^:private valid-shape? (sm/validator cts/schema:shape))

(t/deftest sync-colors-updates-shadow-and-grid
  (doseq [grid-ref [{:ref-id color-id :ref-file library-id}
                    ;; the format of old grids
                    {:id color-id :file-id library-id}]]
    (let [board   (make-board grid-ref)
          library {color-id {:id color-id :color "#00ff00" :opacity 0.5}}
          synced  (ctl/sync-colors board library-id library)]
      (t/is (cts/uses-library-color? board library-id color-id))
      (t/is (= {:color "#00ff00" :opacity 0.5 :ref-id color-id :ref-file library-id}
               (get-in synced [:shadow 0 :color])))
      (t/is (= (merge {:color "#00ff00" :opacity 0.5} grid-ref)
               (get-in synced [:grids 0 :params :color])))
      (t/is (empty? (ctl/get-color-ids-to-sync synced library-id library)))
      (t/is (valid-shape? synced)))))

(t/deftest sync-colors-without-opacity-settles
  (let [library {color-id {:id color-id :color "#00ff00"}}
        synced  (ctl/sync-colors (make-board {:ref-id color-id :ref-file library-id})
                                 library-id library)]
    (t/is (= 1 (get-in synced [:grids 0 :params :color :opacity])))
    (t/is (empty? (ctl/get-color-ids-to-sync synced library-id library)))
    (t/is (valid-shape? synced))))

(t/deftest sync-colors-detaches-what-cannot-follow
  (doseq [library-color [nil {:id color-id :gradient gradient :opacity 1}]]
    (let [synced (sync-board (make-board {:ref-id color-id :ref-file library-id})
                             library-color)]
      (t/is (= {:color "#ff0000" :opacity 1} (get-in synced [:shadow 0 :color])))
      (t/is (= {:color "#ff0000" :opacity 1} (get-in synced [:grids 0 :params :color])))
      (t/is (valid-shape? synced)))))

(t/deftest grid-color-reference-survives-json
  (let [decode (sm/decoder ctg/schema:grid sm/json-transformer)
        valid? (sm/validator ctg/schema:grid)
        grid   (get-in (make-board {:ref-id color-id :ref-file library-id}) [:grids 0])]
    (t/is (= grid (-> grid json/encode (json/decode :key-fn json/read-kebab-key) decode)))
    (t/testing "a reference that an earlier import stored as a string stays valid"
      (t/is (valid? (update-in grid [:params :color] assoc
                               :ref-id (str color-id)
                               :ref-file (str library-id)))))))
