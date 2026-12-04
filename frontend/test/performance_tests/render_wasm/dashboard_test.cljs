;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns performance-tests.render-wasm.dashboard-test
  (:require
   [app.common.transit :as transit]
   [benches.render-wasm.dashboard.loader :as loader]
   [benches.render-wasm.report.compare :as compare]
   [benches.render-wasm.result :as result]
   [cljs.test :as t :include-macros true]))

(defn- sample-run
  []
  (-> (result/create-run
       {:run-id "sample" :started-at "2026-12-04T12:00:00Z"
        :plan {:cases [{:id :saved/pan} {:id :saved/load}]}
        :metadata {:git {:sha nil :dirty nil}
                   :build {:functional {}}
                   :environment {} :scored? true}})
      (result/record-preparation
       {:case-id :saved/pan :preparation-id :prep :warmup? false
        :fingerprint {:algorithm :sha-256 :digest (apply str (repeat 64 "a"))}
        :effective-graphics {}
        :diagnostics {}
        :phases [{:phase :preparation :preparation-id :prep :outcome :completed
                  :events [{:command :test/prepare
                            :metrics {:command/elapsed [6] :renderer/call-elapsed [1 2]}}]}]})))

(t/deftest loads-saved-cases-and-raw-measurements
  (let [run (sample-run)]
    (t/is (= run (loader/decode-run (result/encode run))))))

(t/deftest rejects-a-saved-comparison
  (let [run        (sample-run)
        comparison (compare/compare-runs run run {:pairs [[:saved/pan :saved/pan]]
                                                  :allow-all-differences true})
        text       (result/encode comparison)]
    (t/is (thrown? js/Error (loader/decode-run text)))))

(t/deftest rejects-an-invalid-saved-run
  (let [text (transit/encode-str (dissoc (sample-run) :plan))]
    (t/is (thrown? js/Error (loader/decode-run text)))))

(t/deftest gets-run-homes-from-the-workspace-index
  (let [entries [{:type "directory" :name "run-a"}
                 {:type "file" :name "readme.txt"}
                 {:type "directory" :name "run-b"}]]
    (t/is (= ["run-a" "run-b"] (loader/get-run-homes entries)))))
