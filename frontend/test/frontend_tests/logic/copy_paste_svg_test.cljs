;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.logic.copy-paste-svg-test
  (:require
   [app.common.files.changes :as cpc]
   [app.common.geom.point :as gpt]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.shape :as cts]
   [app.main.data.changes :as-alias dch]
   [app.main.data.workspace :as dw]
   [app.main.streams :as ms]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.pages :as thp]
   [frontend-tests.helpers.state :as ths]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before thp/reset-idmap!})

(defn- setup-legacy-svg-file
  []
  (-> (cthf/sample-file :file1 :page-label :page-1)
      (cths/add-sample-shape
       :legacy-svg
       :type :svg-raw
       :name "Legacy SVG"
       :svg-attrs {:href "mailto:someone@example.com"
                   :fill "red"
                   :style {:fill "red"}}
       :svg-defs {"good" {:tag :linearGradient
                          :attrs {:id "good"}
                          :content []}
                  "evil" {:tag :script
                          :attrs {}
                          :content []}
                  "style" {:tag :style
                           :attrs {}
                           :content ["} body { color: red }"]}}
       :content {:tag :g
                 :attrs {:id "g" :on-click "alert(1)"}
                 :content [{:tag :script :attrs {} :content []}
                           {:tag :style
                            :attrs {}
                            :content ["} .evil { display: none }"]}
                           {:tag :path
                            :attrs {:d "M0 0 L10 10"}
                            :content []}]})))

(defn- collect-commit-changes
  [store]
  (let [commits (atom [])]
    (->> (ptk/input-stream store)
         (rx/filter #(= ::dch/commit-changes (ptk/type %)))
         (rx/tap #(swap! commits conj (.-params %)))
         (rx/subs! (fn [_] nil)))
    commits))

(defn- paste-changes
  [commits]
  (->> @commits
       (mapcat :redo-changes)
       (filter #(= :add-obj (:type %)))))

(defn- ^:async run-paste
  [file]
  (let [page    (cthf/current-page file)
        shape   (cths/get-shape file :legacy-svg)
        pdata   (thp/simulate-copy-shape #{(:id shape)}
                                         (:objects page)
                                         {(:id file) file}
                                         page file #{} 67)
        store   (ths/setup-store file)
        commits (collect-commit-changes store)]
    (rx/push! ms/mouse-position (gpt/point 100 100))
    (await (ths/run-store-promise store [(dw/paste-shapes pdata)]))
    (rx/push! ms/mouse-position nil)
    (let [changes (paste-changes commits)]
      (cpc/check-changes changes)
      (first changes))))

(t/deftest ^:async paste-sanitizes-legacy-svg-shape-data
  (let [obj (:obj (await (run-paste (setup-legacy-svg-file))))]
    (t/is (= :svg-raw (:type obj)))
    (t/is (= {:fill "red"
              :style {:fill "red"}}
             (:svg-attrs obj)))
    (t/is (= {"good" {:tag :linearGradient
                      :attrs {:id "good"}
                      :content []}}
             (:svg-defs obj)))
    (t/is (= {:tag :g
              :attrs {:id "g"}
              :content [{:tag :path
                         :attrs {:d "M0 0 L10 10"}
                         :content []}]}
             (:content obj)))
    (t/is (some? (cts/check-shape obj)))))
