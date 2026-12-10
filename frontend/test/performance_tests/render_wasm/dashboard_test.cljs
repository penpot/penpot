;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns performance-tests.render-wasm.dashboard-test
  (:require
   ["jsdom" :refer [JSDOM]]
   ["node:fs" :as fs]
   [app.common.transit :as transit]
   [benches.render-wasm.dashboard.download :as download]
   [benches.render-wasm.dashboard.loader :as loader]
   [benches.render-wasm.dashboard.main :as dashboard]
   [benches.render-wasm.dashboard.measurements :as measurements]
   [benches.render-wasm.report.compare :as compare]
   [benches.render-wasm.report.evidence :as evidence]
   [benches.render-wasm.result :as result]
   [cljs.test :as t :include-macros true]
   [clojure.string :as str]))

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

(defn- get-chart
  [run case-id options]
  (measurements/get-case-rows (evidence/get-case run case-id) options))

(defn- get-row
  [run id]
  (some #(when (= id (:id %)) %)
        (measurements/get-timing-rows (get-chart run :saved/pan {}) :all)))

(t/deftest pools-repeated-command-readings-with-their-saved-positions
  (let [events [{:command :test/pan :metrics {:command/elapsed [4] :renderer/call-elapsed [0 1]}}
                {:command :test/pan :metrics {:command/elapsed [4]}}
                {:command :test/pan :metrics {:command/elapsed [5] :renderer/call-elapsed [2]}}]
        run    (-> (sample-run)
                   (result/record-attempt (get-attempt true []))
                   (result/record-attempt (get-attempt false events))
                   (result/record-attempt (get-attempt false events)))
        row    (get-row run [:main :test/pan :renderer/call-elapsed])]
    (t/is (= [[1 1 1 2 0] [1 1 2 2 1] [1 3 1 1 2]
              [2 1 1 2 0] [2 1 2 2 1] [2 3 1 1 2]]
             (mapv (juxt :attempt-id :call :reading :length :value) (:readings row))))))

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
                   (assoc-in [:preparations 0 :warmup?] true)
                   (result/record-attempt (get-attempt true []))
                   (result/record-attempt
                    (get-attempt false [{:command :test/pan :metrics {:command/elapsed [8]}}])))
        chart  (get-chart run :saved/pan {:show-warmups false})
        by-id  (into {} (map (juxt :id identity)) (measurements/get-timing-rows chart :all))
        setup  (get by-id [:preparation nil :module-init-ms])
        main   (get by-id [:main :test/pan :command/elapsed])]
    (t/is (= [[0 :completed]] (mapv (juxt :value :status) (:readings setup))))
    (t/is (= [8] (mapv :value (:readings main))))
    (t/is (zero? (:missing main)))))

(t/deftest hiding-warmups-keeps-rows-for-metrics-recorded-only-during-warmups
  (let [failed (-> (get-attempt true [{:command :test/pan :metrics {:command/elapsed [7]}}])
                   (assoc :outcome :failed)
                   (assoc-in [:phases 0 :outcome] :failed))
        run    (result/record-attempt (sample-run) failed)
        chart  (get-chart run :saved/pan {:show-warmups false})
        row    (first (filter #(= [:main :test/pan :command/elapsed] (:id %))
                              (measurements/get-timing-rows chart :elapsed)))]
    (t/is (= {:readings [] :missing 0}
             (select-keys row [:readings :missing])))))

(t/deftest case-download-keeps-saved-readings-and-original-identities
  (let [start         (sample-run)
        other-prep    {:case-id :saved/load :preparation-id :other :warmup? true
                       :fingerprint (get-in start [:preparations 0 :fingerprint])
                       :effective-graphics {}
                       :diagnostics {}
                       :phases [{:phase :preparation :preparation-id :other :outcome :completed :events []}]}
        other-attempt (-> (get-attempt true [])
                          (assoc :case-id :saved/load :preparation-id :other)
                          (assoc-in [:phases 0 :preparation-id] :other))
        trace         {:slices [{:duration-ms 0}]}
        warmup        (-> (get-attempt true [{:command :test/pan :trace trace
                                              :metrics {:command/elapsed [3] :renderer/call-elapsed [0 js/NaN]}}])
                          (assoc-in [:phases 0 :elapsed-ms] 12))
        failure       {:phase "main" :message "Draw failed."}
        failed       (-> (get-attempt false [])
                         (assoc :outcome :failed :failure failure)
                         (assoc-in [:phases 0 :outcome] :failed))
        selected     (assoc failure :case-id :saved/pan)
        run          (-> start
                         (result/record-preparation other-prep)
                         (result/record-attempt other-attempt)
                         (result/record-attempt warmup)
                         (result/record-attempt failed)
                         (result/record-case-outcome :saved/pan {:outcome :failed :failure failure})
                         (assoc-in [:metadata :diagnostics :failures] [(assoc failure :case-id :saved/load) selected])
                         (result/encode)
                         (loader/decode-run))
        case-data    (evidence/get-case run :saved/pan)
        {:keys [filename text]} (download/get-case-file run case-data)
        evidence     (transit/decode-str text)
        warmup-event (get-in evidence [:attempts 0 :phases 0 :events 0])]
    (t/is (= "case-saved-pan.transit" filename))
    (t/is (= [:case-evidence "sample" :saved/pan]
             ((juxt :type :run-id (comp :id :case)) evidence)))
    (t/is (= [:prep] (mapv :preparation-id (:preparations evidence))))
    (t/is (= [[:saved/pan 1 :completed] [:saved/pan 2 :failed]]
             (mapv (juxt :case-id :attempt-id :outcome) (:attempts evidence))))
    (t/is (get-in evidence [:attempts 0 :warmup?]))
    (t/is (= trace (:trace warmup-event)))
    (t/is (= 12 (get-in evidence [:attempts 0 :phases 0 :elapsed-ms])))
    (t/is (js/Number.isNaN (get-in warmup-event [:metrics :renderer/call-elapsed 1])))
    (t/is (= (get-in run [:case-outcomes :saved/pan]) (:outcome evidence)))
    (t/is (= (get-in run [:remaining :saved/pan]) (:remaining evidence)))
    (t/is (= failure (get-in evidence [:attempts 1 :failure])))
    (t/is (= [selected] (:failures evidence)))))

(t/deftest timing-views-preserve-command-order-and-readings
  (let [events    [{:command :test/resize :metrics {:command/elapsed [12]}}
                   {:command :test/pan :metrics {:command/elapsed [15] :renderer/call-elapsed [3 5]}}
                   {:command :test/resize :metrics {:command/elapsed [17] :modifier/propagate-elapsed [1 2 3]}}]
        run       (-> (sample-run)
                      (result/record-attempt (get-attempt true []))
                      (result/record-attempt (get-attempt false events)))
        timed     (assoc-in run [:preparations 0 :phases 0 :elapsed-ms] 50)
        chart     (get-chart timed :saved/pan {})
        values    (fn [view]
                    (mapv (fn [{:keys [id readings]}] [id (mapv :value readings)])
                          (measurements/get-timing-rows chart view)))]
    (t/is (= [[[:preparation :test/prepare :command/elapsed] [6]]
              [[:main :test/resize :command/elapsed] [12 17]]
              [[:main :test/pan :command/elapsed] [15]]]
             (values :elapsed)))
    (t/is (= [[[:preparation :test/prepare :renderer/call-elapsed] [1 2]]
              [[:main :test/resize :modifier/propagate-elapsed] [1 2 3]]
              [[:main :test/pan :renderer/call-elapsed] [3 5]]]
             (values :internal)))
    (t/is (= [[[:preparation nil :module-init-ms] [0]]
              [[:preparation nil :graphics-init-ms] []]
              [[:preparation nil :upload-ms] []]
              [[:preparation :test/prepare :command/elapsed] [6]]
              [[:preparation :test/prepare :renderer/call-elapsed] [1 2]]
              [[:main :test/resize :command/elapsed] [12 17]]
              [[:main :test/resize :modifier/propagate-elapsed] [1 2 3]]
              [[:main :test/pan :command/elapsed] [15]]
              [[:main :test/pan :renderer/call-elapsed] [3 5]]]
             (values :all)))
    (t/is (= (measurements/get-timing-rows (get-chart run :saved/pan {}) :all)
             (measurements/get-timing-rows chart :all)))))

(t/deftest phase-view-shows-recorded-durations-and-their-executions
  (let [reset-block {:phase :reset :preparation-id :prep :outcome :completed :elapsed-ms 9 :events []}
        warmup      (-> (get-attempt true [])
                        (assoc-in [:phases 0 :elapsed-ms] 70)
                        (update :phases conj (assoc reset-block :elapsed-ms 50)))
        measured    (-> (get-attempt false [])
                        (assoc-in [:phases 0 :elapsed-ms] 0)
                        (update :phases conj reset-block))
        failed      (-> (get-attempt false [])
                        (assoc :outcome :failed :failure {:phase "reset" :message "Draw failed."})
                        (assoc-in [:phases 0 :elapsed-ms] 20)
                        (update :phases conj (-> reset-block (dissoc :elapsed-ms) (assoc :outcome :failed))))
        run         (-> (sample-run)
                        (assoc-in [:preparations 0 :warmup?] true)
                        (assoc-in [:preparations 0 :phases 0 :elapsed-ms] 40)
                        (result/record-attempt warmup)
                        (result/record-attempt measured)
                        (result/record-attempt failed)
                        (result/encode)
                        (loader/decode-run))
        get-rows    (fn [show-warmups]
                      (let [chart (get-chart run :saved/pan {:show-warmups show-warmups})]
                        (measurements/get-timing-rows chart :phase)))
        shown       (get-rows true)
        get-samples (fn [row] (mapv (juxt :attempt-id :value :status) (:readings row)))]
    (let [[prep main reset] shown]
      (t/is (= [:preparation :main :reset] (mapv (comp first :id) shown)))
      (t/is (= [[:prep 40 :completed]]
               (mapv (juxt :preparation-id :value :status) (:readings prep))))
      (t/is (= [[0 70 :warmup] [1 0 :completed] [2 20 :failed]] (get-samples main)))
      (t/is (= [[0 50 :warmup] [1 9 :completed]] (get-samples reset)))
      (t/is (= 1 (:missing reset))))
    (t/is (= [[[nil 40 :completed]] [[1 0 :completed] [2 20 :failed]] [[1 9 :completed]]]
             (mapv get-samples (get-rows false))))))

(t/deftest untimed-executions-are-missing-and-zero-is-a-reading
  (let [run       (-> (sample-run)
                      (result/record-attempt (get-attempt true []))
                      (result/record-attempt
                       (assoc-in (get-attempt false []) [:phases 0 :elapsed-ms] 0))
                      (result/encode)
                      (loader/decode-run))
        chart     (get-chart run :saved/pan {})
        phases    (measurements/get-timing-rows chart :phase)
        phase     (first phases)]
    (t/is (= [:main] (mapv (comp first :id) phases)))
    (t/is (= 1 (:missing phase)))
    (t/is (= [[1 0]] (mapv (juxt :attempt-id :value) (:readings phase))))))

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
        rows (measurements/get-timing-rows (get-chart run :saved/load {}) :all)]
    (t/is (= {:module-init-ms [[0 :failed]]
              :graphics-init-ms [[15 :failed]]
              :upload-ms [[4 :failed]]}
             (into {}
                   (map (fn [{:keys [id readings]}]
                          [(last id) (mapv (juxt :value :status) readings)]))
                   rows)))))

(defn- ^:async with-dashboard
  [fetch test]
  (let [^js window (.-window (JSDOM. (fs/readFileSync "performance/benches/render_wasm/dashboard/index.html" "utf8")))
        document   (.-document window)
        globals    {"document" document "window" window "Option" (.-Option window) "fetch" fetch}
        original   (into {} (map (fn [key] [key (js/Object.getOwnPropertyDescriptor js/globalThis key)]))
                         (keys globals))]
    (try
      (doseq [[key value] globals]
        (js/Reflect.set js/globalThis key value))
      (dashboard/init)
      (await (test document))
      (finally
        (.close window)
        (doseq [[key descriptor] original]
          (if descriptor
            (js/Object.defineProperty js/globalThis key descriptor)
            (js/Reflect.deleteProperty js/globalThis key)))))))

(defn- get-controls
  [^js document label]
  (into []
        (filter (fn [^js control]
                  (and (not (.closest control "[hidden]"))
                       (= label
                          (or (.getAttribute control "aria-label")
                              (some-> (.-labels control) (.item 0) .-textContent str/trim)
                              (when (= "BUTTON" (.-tagName control))
                                (str/trim (.-textContent control))))))))
        (array-seq (.querySelectorAll document "select, button, input"))))

(defn- get-statuses
  [^js document]
  (mapv #(.-textContent ^js %) (array-seq (.querySelectorAll document "[role='status']"))))

(defn- dispatch-change
  [^js control]
  (let [Event (.. control -ownerDocument -defaultView -Event)]
    (.dispatchEvent control (new Event "change"))))

(defn- choose-option
  [^js select value]
  (when (not= value (.-value select))
    (set! (.-value select) value)
    (dispatch-change select)))

(defn- open-file-picker
  [^js document]
  (let [^js button (last (get-controls document "or choose file"))
        selected   (volatile! nil)
        capture    (fn [^js event]
                     (let [^js input (.-target event)]
                       (when (= "file" (.-type input))
                         (vreset! selected input))))]
    (.addEventListener document "click" capture)
    (try
      (.click button)
      @selected
      (finally
        (.removeEventListener document "click" capture)))))

(defn- choose-file
  [^js input text]
  (let [File (.. input -ownerDocument -defaultView -File)
        file (new File #js [text] "run.transit")]
    (js/Object.defineProperty input "files" #js {:value #js {:item (constantly file)}})
    (dispatch-change input)))

(defn- get-saved-text
  [id]
  (-> (sample-run)
      (assoc :run-id id)
      (result/record-attempt
       (get-attempt true [{:command :test/pan :metrics {:command/elapsed [30]}}]))
      (result/encode)))

(defn- workspace-fetch
  [runs discovery-count]
  (fn [url ^js opts]
    (cond
      (= url "./runs/")
      (do
        (swap! discovery-count inc)
        (js/Promise.resolve
         (js/Response.json
          (clj->js (mapv (fn [home] {:name home :type "directory"}) (keys runs))))))

      (= "HEAD" (some-> opts .-method))
      (js/Promise.resolve (js/Response.))

      :else
      (-> (js/Promise.resolve ((get runs (nth (str/split url #"/") 2))))
          (.then #(js/Response. %))))))

(defn- settle-dashboard
  []
  (js/Promise. (fn [resolve _] (js/setImmediate resolve))))

(defn- memory-sample
  [phase in-use capacity]
  {:phase phase :source :case :tag :checkpoint
   :values {:allocator-in-use-bytes in-use
            :allocator-free-bytes 2048
            :linear-memory-bytes capacity}})

(defn- get-memory-axis-labels
  [^js document axis]
  (mapv #(.-textContent ^js %)
        (array-seq (.querySelectorAll document
                                      (str "[aria-label='Memory snapshots'] "
                                           "[aria-label='" (name axis) "-axis tick label'] text")))))

(t/deftest ^:async plots-saved-memory-for-the-selected-case
  (let [main    (memory-sample :main 1000100 4194304)
        warmup  (assoc (get-attempt true [])
                       :memory-samples [(memory-sample :main 1234567 2097152)])
        failure (-> (get-attempt false [])
                    (assoc :outcome :failed
                           :memory-samples [main (assoc main :tag :another-checkpoint) main
                                            (memory-sample :main 8388608 8388608)
                                            (memory-sample :reset 102400 4194304)])
                    (update :phases conj {:phase :reset :preparation-id :prep
                                          :outcome :failed :events []}))
        run     (-> (sample-run)
                    (assoc-in [:plan :memory] true)
                    (assoc-in [:preparations 0 :warmup?] true)
                    (assoc-in [:preparations 0 :diagnostics :linear-memory-limit-bytes] 8388608)
                    (assoc-in [:preparations 0 :memory-samples]
                              [(memory-sample :preparation 1000001 2097152)])
                    (result/record-attempt warmup)
                    (result/record-attempt failure))
        fetch   (workspace-fetch {"memory" #(result/encode run)} (atom 0))]
    (await
     (with-dashboard
       fetch
       (^:async fn [^js document]
         (await (settle-dashboard))
         (choose-option (first (get-controls document "Choose a run")) "memory")
         (await (settle-dashboard))
         (let [get-chart-text (fn []
                                (or (some-> (.querySelector document "[aria-label='Memory snapshots']:not([hidden])")
                                            .-textContent)
                                    ""))
               get-ticks      #(get-memory-axis-labels document :x)
               memory-view    (first (get-controls document "Memory view"))
               ^js warmups    (first (get-controls document "Show warmups"))]
           (t/is (str/includes? (get-chart-text) "Allocator in use (MiB)"))
           (t/is (= ["checkpoint" "checkpoint" "checkpoint" "another-checkpoint"
                     "checkpoint" "checkpoint" "checkpoint"]
                    (get-ticks)))

           (set! (.-checked warmups) false)
           (dispatch-change warmups)
           (t/is (= ["checkpoint" "checkpoint" "another-checkpoint" "checkpoint"
                     "checkpoint" "checkpoint"]
                    (get-ticks)))
           (set! (.-checked warmups) true)
           (dispatch-change warmups)

           (choose-option memory-view "checkpoint")
           (let [chart (get-chart-text)]
             (t/is (str/includes? chart "Linear capacity (plotted snapshots): 2 MiB (2,097,152 B) to 4 MiB (4,194,304 B)"))
             (t/is (str/includes? chart "Configured limit: 8 MiB (8,388,608 B)"))
             (t/is (str/includes? chart "Size (MiB)"))
             (t/is (< 0 (reduce max 0 (map #(js/Number %) (get-ticks))) 2))
             (let [labels   (array-seq (.querySelectorAll document "[aria-label='Memory snapshots'] svg text"))
                   headings (into []
                                  (comp (map #(.-textContent ^js %))
                                        (filter #{"checkpoint" "another-checkpoint"}))
                                  labels)]
               (t/is (= ["checkpoint" "checkpoint" "another-checkpoint" "checkpoint"] headings)))
             (t/is (str/includes? chart "Allocator in use"))
             (t/is (str/includes? chart "Allocator free chunks"))
             (t/is (str/includes? chart "4 readings · 1 invalid"))
             (t/is (str/includes? chart "1 attempt · 100 KiB")))

           (set! (.-checked warmups) false)
           (dispatch-change warmups)
           (let [chart (get-chart-text)]
             (t/is (str/includes? chart "1 preparation · 976.56 KiB"))
             (t/is (str/includes? chart "Size (KiB)"))
             (t/is (str/includes? chart "3 readings · 1 invalid")))

           (let [^js log-scale (first (get-controls document "Log scale"))]
             (set! (.-checked log-scale) true)
             (dispatch-change log-scale)
             (let [ticks (get-ticks)]
               (t/is (some #{"0 B"} ticks))
               (t/is (some #(str/ends-with? % " KiB") ticks))))

           (choose-option (first (get-controls document "Case")) "saved/load")
           (t/is (= "" (get-chart-text)))))))))

(t/deftest ^:async traces-fresh-renderers-separately
  (let [initial (assoc-in (sample-run) [:plan :memory] true)
        setup   (assoc-in (first (:preparations initial))
                          [:diagnostics :linear-memory-limit-bytes] 65536)
        run     (reduce (fn [run [id warmup]]
                          (let [phase (fn [phase]
                                        {:phase phase :preparation-id id :outcome :completed :events []})]
                            (-> run
                                (result/record-preparation
                                 (assoc setup :case-id :saved/load :preparation-id id
                                        :warmup? warmup :phases [(phase :preparation)]
                                        :memory-samples [(assoc (memory-sample :preparation 0 32768)
                                                                :source :automatic :tag :after-preparation)]))
                                (result/record-attempt
                                 {:case-id :saved/load :preparation-id id :warmup? warmup
                                  :outcome :completed :phases [(phase :main)]
                                  :memory-samples [(assoc (memory-sample :main 2048 32768)
                                                          :tag :before-draw)
                                                   (assoc (memory-sample :main 6144 32768)
                                                          :source :automatic :tag :after-main)]}))))
                        initial
                        [[:warmup true] [:measured false]])
        fetch   (workspace-fetch {"memory" #(result/encode run)} (atom 0))]
    (await
     (with-dashboard
       fetch
       (^:async fn [^js document]
         (await (settle-dashboard))
         (choose-option (first (get-controls document "Choose a run")) "memory")
         (await (settle-dashboard))
         (choose-option (first (get-controls document "Case")) "saved/load")
         (let [get-renderers (fn []
                               (into []
                                     (comp (map #(.-textContent ^js %))
                                           (filter #(str/starts-with? % "Renderer ")))
                                     (array-seq (.querySelectorAll document "[aria-label='Memory snapshots'] svg text"))))
               ^js warmups   (first (get-controls document "Show warmups"))]
           (t/is (= ["Renderer 1" "Renderer 2"] (get-renderers)))
           (t/is (= ["after-preparation" "before-draw" "after-main"
                     "after-preparation" "before-draw" "after-main"]
                    (get-memory-axis-labels document :x)))

           (set! (.-checked warmups) false)
           (dispatch-change warmups)
           (t/is (= ["Renderer 2"] (get-renderers)))
           (t/is (= ["after-preparation" "before-draw" "after-main"]
                    (get-memory-axis-labels document :x)))

           (let [^js log-scale (first (get-controls document "Log scale"))]
             (set! (.-checked log-scale) true)
             (dispatch-change log-scale)
             (let [labels (get-memory-axis-labels document :y)]
               (t/is (some #{"0 B"} labels))
               (t/is (some #(str/ends-with? % " KiB") labels))))))))))

(t/deftest ^:async opens-successive-runs-with-independent-case-controls
  (let [discoveries (atom 0)
        ^js pending (js/Promise.withResolvers)
        fetch       (workspace-fetch {"first" #(get-saved-text "first")
                                      "third" #(.-promise pending)}
                                     discoveries)]
    (await
     (with-dashboard
       fetch
       (^:async fn [^js document]
         (await (settle-dashboard))
         (let [[^js picker :as pickers] (get-controls document "Choose a run")]
           (t/is (= 1 (count pickers)))
           (.focus picker)
           (choose-option picker "first"))
         (await (settle-dashboard))
         (t/is (= (first (get-controls document "Choose a run")) (.-activeElement document)))

         (choose-option (last (get-controls document "Choose a run")) "third")
         (let [input (open-file-picker document)]
           (.resolve pending (get-saved-text "third"))
           (await (settle-dashboard))
           (choose-file input (get-saved-text "second")))
         (await (settle-dashboard))
         (t/is (= "Run second"
                  (some-> (second (get-controls document "Choose a run"))
                          .-selectedOptions (.item 0) .-label)))

         (let [[_ second-case]   (get-controls document "Case")
               [_ ^js warmups]  (get-controls document "Show warmups")
               get-warmups      (fn []
                                  (mapv #(str/includes? (.-textContent ^js %) "1 attempt")
                                        (array-seq (.querySelectorAll document "[aria-label='Benchmark readings in ms']"))))]
           (t/is (= [true true] (get-warmups)))
           (set! (.-checked warmups) false)
           (dispatch-change warmups)
           (t/is (= [true false] (get-warmups)))
           (choose-option second-case "saved/load")
           (t/is (= [true] (get-warmups))))

         (choose-option (last (get-controls document "Choose a run")) "third")
         (await (settle-dashboard))

         (t/is (= ["saved/pan" "saved/load" "saved/pan"]
                  (mapv #(.-value ^js %) (get-controls document "Case"))))
         (t/is (= 4 (count (get-controls document "Choose a run"))))
         (t/is (= 4 (count (get-controls document "or choose file"))))
         (t/is (= 1 @discoveries)))))))

(t/deftest ^:async replaces-the-run-in-the-same-card
  (let [^js slow (js/Promise.withResolvers)
        reads    (atom 0)
        fetch    (workspace-fetch {"first" #(get-saved-text "first")
                                   "slow" #(.-promise slow)
                                   "next" #(if (= 1 (swap! reads inc))
                                             "invalid Transit"
                                             (-> (get-saved-text "replacement-run")
                                                 result/decode
                                                 (assoc-in [:metadata :environment :browser-engine] :firefox)
                                                 result/encode))}
                                  (atom 0))]
    (await
     (with-dashboard
       fetch
       (^:async fn [^js document]
         (await (settle-dashboard))
         (choose-option (first (get-controls document "Choose a run")) "first")
         (await (settle-dashboard))
         (let [card     (.querySelector document "article")
               ^js run  (first (get-controls card "Choose a run"))
               ^js case (first (get-controls card "Case"))]
           (t/is (some? run))
           (when run
             (choose-option case "saved/load")
             (choose-option run "slow")
             (t/is (= "first" (.-value run)))
             (t/is (= "saved/load" (.-value case)))
             (choose-option run "next")
             (await (settle-dashboard))
             (t/is (= "" (.-value run)))
             (t/is (some #{"Invalid run data."} (get-statuses card)))
             (t/is (empty? (get-controls card "Case")))
             (t/is (empty? (get-controls card "Download run")))
             (choose-option run "first")
             (await (settle-dashboard))
             (choose-option case "saved/load")
             (choose-option run "next")
             (await (settle-dashboard))
             (.resolve slow (get-saved-text "slow"))
             (await (settle-dashboard))
             (t/is (= "next" (.-value run)))
             (t/is (str/includes? (.. run -selectedOptions (item 0) -label) "replacement-run"))
             (t/is (str/includes? (.-textContent ^js card) "· firefox"))
             (t/is (= "saved/load" (.-value case)))
             (t/is (= 2 (count (get-controls document "Choose a run"))))
             (t/is (= 1 (count (get-controls document "Download run")))))))))))

(t/deftest ^:async retries-a-failed-initial-read
  (let [reads (atom 0)
        fetch (workspace-fetch {"retry" #(if (= 1 (swap! reads inc))
                                           (js/Promise.reject (js/Error. "Could not read the file"))
                                           (get-saved-text "retry"))}
                               (atom 0))]
    (await
     (with-dashboard
       fetch
       (^:async fn [^js document]
         (await (settle-dashboard))
         (choose-option (first (get-controls document "Choose a run")) "retry")
         (await (settle-dashboard))

         (t/is (some #{"Could not load this renderer benchmark run."} (get-statuses document)))
         (t/is (= 1 (count (get-controls document "Choose a run"))))
         (choose-option (first (get-controls document "Choose a run")) "retry")
         (await (settle-dashboard))

         (t/is (= ["retry" ""] (mapv #(.-value ^js %) (get-controls document "Choose a run"))))
         (t/is (= ["saved/pan"] (mapv #(.-value ^js %) (get-controls document "Case")))))))))
