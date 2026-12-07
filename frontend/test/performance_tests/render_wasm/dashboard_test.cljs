;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns performance-tests.render-wasm.dashboard-test
  (:require
   [app.common.transit :as transit]
   [benches.render-wasm.dashboard.loader :as loader]
   [benches.render-wasm.dashboard.measurements :as measurements]
   [benches.render-wasm.report.compare :as compare]
   [benches.render-wasm.result :as result]
   [cljs.test :as t :include-macros true]))

(defn- sample-run
  []
  (-> (result/create-run
       {:run-id "sample" :started-at "2026-12-04T12:00:00Z"
        :plan {:cases [{:id :saved/pan :context :reuse} {:id :saved/load}]
               :warmups 1}
        :metadata {:git {:sha nil :dirty nil}
                   :build {:functional {}}
                   :environment {} :scored? true}})
      (result/record-preparation
       {:case-id :saved/pan :preparation-id :prep :warmup? false
        :fingerprint {:algorithm :sha-256 :digest (apply str (repeat 64 "a"))}
        :effective-graphics {}
        :diagnostics {:module-init-ms 0}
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

(defn- get-attempt
  [warmup? events]
  {:case-id :saved/pan :preparation-id :prep :warmup? warmup?
   :outcome :completed
   :phases [{:phase :main :preparation-id :prep :outcome :completed :events events}]})

(defn- get-row
  [run id]
  (some #(when (= id (:id %)) %) (:rows (measurements/get-case run :saved/pan))))

(t/deftest pools-repeated-command-readings-with-their-saved-positions
  (let [events [{:command :test/pan :metrics {:command/elapsed [4] :renderer/call-elapsed [0 1]}}
                {:command :test/pan :metrics {:command/elapsed [4]}}
                {:command :test/pan :metrics {:command/elapsed [5] :renderer/call-elapsed [2]}}]
        run    (-> (sample-run)
                   (result/record-attempt (get-attempt true []))
                   (result/record-attempt (get-attempt false events))
                   (result/record-attempt (get-attempt false events)))
        row    (get-row run [:main :test/pan :renderer/call-elapsed])]
    (t/is (= [[1 1 1 0] [1 1 2 1] [1 3 1 2]
              [2 1 1 0] [2 1 2 1] [2 3 1 2]]
             (mapv (juxt :attempt-id :call :reading :value) (:readings row))))))

(t/deftest distinguishes-warmups-and-partial-failures-from-completed-evidence
  (let [events [{:command :test/pan :metrics {:command/elapsed [4]}}]
        failed (-> (get-attempt false events)
                   (assoc :outcome :failed)
                   (update :phases conj {:phase :reset :preparation-id :prep
                                         :outcome :failed :events []}))
        run    (-> (sample-run)
                   (result/record-attempt (get-attempt true events))
                   (result/record-attempt (get-attempt false events))
                   (result/record-attempt failed))
        main   (get-row run [:main :test/pan :command/elapsed])
        setup  (get-row run [:preparation nil :module-init-ms])]
    (t/is (= [:warmup :completed :failed] (mapv :status (:readings main))))
    (t/is (= [[:prep :completed 0]]
             (mapv (juxt :preparation-id :status :value) (:readings setup))))))

(t/deftest hiding-warmups-keeps-measured-and-reused-preparation-readings
  (let [run    (-> (sample-run)
                   (result/record-attempt (get-attempt true []))
                   (result/record-attempt
                    (get-attempt false [{:command :test/pan :metrics {:command/elapsed [8]}}])))
        view   (measurements/get-case run :saved/pan {:show-warmups false})
        by-id  (into {} (map (juxt :id identity)) (:rows view))
        setup  (get by-id [:preparation nil :module-init-ms])
        main   (get by-id [:main :test/pan :command/elapsed])]
    (t/is (= [0] (mapv :value (:readings setup))))
    (t/is (= [8] (mapv :value (:readings main))))
    (t/is (zero? (:missing main)))))

(t/deftest hiding-warmups-keeps-failed-warmup-evidence-available
  (let [failed (-> (get-attempt true [{:command :test/pan :metrics {:command/elapsed [7]}}])
                   (assoc :outcome :failed)
                   (assoc-in [:phases 0 :outcome] :failed))
        run    (result/record-attempt (sample-run) failed)
        view   (measurements/get-case run :saved/pan {:show-warmups false})
        row    (some #(when (= [:main :test/pan :command/elapsed] (:id %)) %) (:rows view))]
    (t/is (= [] (:readings row)))
    (t/is (= [7] (get-in view [:attempts 0 :phases 0 :events 0 :metrics :command/elapsed])))))

(t/deftest timing-views-preserve-command-order-and-readings
  (let [events [{:command :test/resize :metrics {:command/elapsed [12]}}
                {:command :test/pan :metrics {:command/elapsed [15] :renderer/call-elapsed [3 5]}}
                {:command :test/resize :metrics {:command/elapsed [17] :modifier/propagate-elapsed [1 2 3]}}]
        run    (-> (sample-run)
                   (result/record-attempt (get-attempt true []))
                   (result/record-attempt (get-attempt false events)))
        rows   (:rows (measurements/get-case run :saved/pan))
        values (fn [view]
                 (mapv (fn [{:keys [id readings]}] [id (mapv :value readings)])
                       (measurements/get-timing-rows rows view)))]
    (t/is (= [[[:preparation :test/prepare :command/elapsed] [6]]
              [[:main :test/resize :command/elapsed] [12 17]]
              [[:main :test/pan :command/elapsed] [15]]]
             (values :elapsed)))
    (t/is (= [[[:preparation :test/prepare :renderer/call-elapsed] [1 2]]
              [[:main :test/resize :modifier/propagate-elapsed] [1 2 3]]
              [[:main :test/pan :renderer/call-elapsed] [3 5]]]
             (values :internal)))
    (t/is (= [0] (get (into {} (values :all)) [:preparation nil :module-init-ms])))))

(t/deftest keeps-invalid-execution-readings-distinct-from-missing-ones
  (let [bad    [{:command :test/pan :metrics {:command/elapsed [4] :renderer/call-elapsed [0 -1]}}]
        run    (-> (sample-run)
                   (result/record-attempt (get-attempt true []))
                   (result/record-attempt (get-attempt false bad))
                   (result/record-attempt (get-attempt false [])))
        render (get-row run [:main :test/pan :renderer/call-elapsed])
        pan    (get-row run [:main :test/pan :command/elapsed])]
    (t/is (= 2 (:missing render)))
    (t/is (= [[0 :completed] [-1 :invalid]]
             (mapv (juxt :value :status) (:readings render))))
    (t/is (= [:completed] (mapv :status (:readings pan))))))

(t/deftest shows-setup-timings-retained-by-a-failed-preparation
  (let [run  (-> (sample-run)
                 (result/record-preparation
                  {:case-id :saved/load :preparation-id :failed-prep :warmup? false
                   :diagnostics {:module-ms 0 :graphics-ms 15 :upload-ms 4}
                   :phases []
                   :failure {:phase "preparation" :message "Setup render failed."}})
                 (result/encode)
                 (loader/decode-run))
        rows (:rows (measurements/get-case run :saved/load))]
    (t/is (= {:module-init-ms [[0 :failed]]
              :graphics-init-ms [[15 :failed]]
              :upload-ms [[4 :failed]]}
             (into {}
                   (map (fn [{:keys [id readings]}]
                          [(last id) (mapv (juxt :value :status) readings)]))
                   rows)))))
