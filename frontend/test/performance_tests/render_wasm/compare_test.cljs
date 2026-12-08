;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns performance-tests.render-wasm.compare-test
  (:require
   ["fs" :as fs]
   ["node:stream" :as stream]
   ["os" :as os]
   ["path" :as path]
   [app.common.transit :as transit]
   [benches.render-wasm.node.cli.execution :as execution]
   [benches.render-wasm.node.log :as log]
   [benches.render-wasm.node.report.compare :as compare]
   [benches.render-wasm.report.compare :as report-compare]
   [benches.render-wasm.result :as result]
   [cljs.test :as t :include-macros true]
   [clojure.string :as str]))

(def ^:private temporary-root (atom nil))

(t/use-fixtures :each
  {:before #(reset! temporary-root
                    (fs/mkdtempSync (path/join (os/tmpdir) "penpot-render-compare-")))
   :after #(fs/rmSync @temporary-root #js {:recursive true :force true})})

(defn- metric
  [value]
  {:command :fixture/work :metrics {:command/elapsed [value]}})

(defn- case-definition
  [case-id scene]
  {:id case-id
   :scene scene
   :scene-description "comparison scene"
   :scene-seed 7
   :params {:count 10}
   :view {:scale 1 :x 0 :y 0}
   :context :fresh
   :preparation {}})

(defn- make-run
  [run-id case-id value & {:keys [environment functional fingerprint scene case-settings graphics]
                           :or {environment {:node "v24" :browser "Fake"}
                                functional {:mode :release}
                                fingerprint (apply str (repeat 64 "a"))
                                scene :case}}]
  (let [preparation-id (str run-id "-preparation")
        run (result/create-run
             {:run-id run-id
              :started-at "2026-10-26T00:00:00.000Z"
              :plan {:cases [(merge (case-definition case-id scene) case-settings)]
                     :warmups 0
                     :repetitions 1
                     :timeout-policy {:case-ms 30000}}
              :metadata {:git {:sha run-id :dirty false}
                         :build {:functional functional}
                         :environment environment
                         :scored? true}})
        run (result/record-preparation
             run
             {:preparation-id preparation-id
              :case-id case-id :warmup? false
              :fingerprint {:algorithm :sha-256
                            :digest fingerprint}
              :effective-graphics (or graphics {:webgl2 true})
              :diagnostics {}
              :phases [{:phase :preparation :preparation-id preparation-id
                        :outcome :completed :events []}]})
        run (result/record-attempt
             run
             {:case-id case-id
              :preparation-id preparation-id
              :warmup? false
              :outcome :completed
              :phases [{:phase :main :preparation-id preparation-id
                        :outcome :completed :events [(metric value)]}]})]
    (-> run
        (result/record-case-outcome case-id {:outcome :completed})
        (result/finish-run "2026-10-26T00:01:00.000Z" {:reason :completed}))))

(defn- write-run
  [file run]
  (fs/writeFileSync file (result/encode run) "utf8")
  file)

(defn- failure
  [f]
  (try
    (f)
    nil
    (catch :default cause cause)))

(t/deftest compares-saved-records-from-the-caller-cwd
  (write-run (path/join @temporary-root "baseline.transit")
             (make-run "baseline" :case/load 10))
  (write-run (path/join @temporary-root "candidate.transit")
             (make-run "candidate" :case/load 12))
  (let [previous (.cwd js/process)]
    (try
      (.chdir js/process @temporary-root)
      (let [{:keys [comparison text]} (compare/execute "baseline.transit"
                                                       "candidate.transit" {})]
        (t/is (= :comparison (:type comparison)))
        (t/is (= {:allow-build-differences false
                  :allow-scene-differences false
                  :allow-all-differences false}
                 (:permissions comparison)))
        (t/is (empty? (get-in comparison [:pairs 0 :mismatches])))
        (t/is (= 2 (get-in comparison [:pairs 0 :metrics [:main :fixture/work :command/elapsed] :absolute :value])))
        (t/is (str/includes? text "Baseline"))
        (t/is (str/includes? text "Candidate"))
        (t/is (str/includes? text "case/load"))
        (t/is (str/includes? text "median change")))
      (finally
        (.chdir js/process previous)))))

(t/deftest cases-selects-one-explicit-baseline-candidate-pair
  (let [baseline  (write-run (path/join @temporary-root "baseline.transit")
                             (make-run "baseline" :a/pan 10))
        candidate (write-run (path/join @temporary-root "candidate.transit")
                             (make-run "candidate" :b/pan 12))
        {:keys [text]} (compare/execute baseline candidate
                                        {:case-pair ["a/pan" "b/pan"]})]
    (t/is (str/includes? text "Pair a/pan,b/pan"))))

(t/deftest cases-requires-scene-permission-for-different-scenes
  (let [baseline  (write-run (path/join @temporary-root "baseline.transit")
                             (make-run "baseline" :a/load 10))
        candidate (write-run (path/join @temporary-root "candidate.transit")
                             (make-run "candidate" :b/load 12 :scene :other
                                       :fingerprint (apply str (repeat 64 "b"))))
        selector  {:case-pair ["a/load" "b/load"]}]
    (t/is (= ::report-compare/incompatible
             (:type (ex-data (failure #(compare/execute baseline candidate selector))))))
    (t/is (= ::report-compare/incompatible
             (:type (ex-data (failure #(compare/execute baseline candidate
                                                        (assoc selector :allow-build-differences true)))))))
    (let [{:keys [comparison text]}
          (compare/execute baseline candidate (assoc selector :allow-scene-differences true))]
      (t/is (= {:allow-build-differences false
                :allow-scene-differences true
                :allow-all-differences false}
               (:permissions comparison)))
      (t/is (= #{:scene :fingerprint}
               (set (map :field (get-in comparison [:pairs 0 :mismatches])))))
      (t/is (every? #(and (:waived? %) (= :scene (:rule %)))
                    (get-in comparison [:pairs 0 :mismatches])))
      (t/is (str/includes? text "ACKNOWLEDGED DIFFERENCE"))
      (t/is (str/includes? text "Pair a/load,b/load")))))

(defn- font-run
  [id digests]
  (let [face {:family-id #uuid "852b51d2-8ea2-4719-8aa1-e75eb687c70b"
              :weight 400 :style :normal}
        run  (make-run id :case/load 10
                       :case-settings {:params {:font-fixtures [(assoc face :file "sample.ttf")
                                                                (assoc face :file "unused.ttf" :weight 700)]}})]
    (assoc-in run [:metadata :build :provenance :font-digests] digests)))

(t/deftest compares-declared-font-digests-for-the-selected-case
  (let [a        (apply str (repeat 64 "a"))
        b        (apply str (repeat 64 "b"))
        digests  {"sample.ttf" a "unused.ttf" a "other-case.ttf" a}
        baseline (font-run "baseline" digests)
        other    (font-run "candidate" (assoc digests "other-case.ttf" b))]
    (t/is (= [] (get-in (report-compare/compare-runs baseline other)
                        [:pairs 0 :mismatches])))
    (doseq [file ["sample.ttf" "unused.ttf"]]
      (let [candidate (font-run "candidate" (assoc digests file b))
            strict    (failure #(report-compare/compare-runs baseline candidate))
            allowed   (report-compare/compare-runs baseline candidate {:allow-scene-differences true})
            [diff]    (get-in allowed [:pairs 0 :mismatches])]
        (t/is (= ::report-compare/incompatible (:type (ex-data strict))))
        (t/is (= {:field :scene :rule :scene :waived? true}
                 (select-keys diff [:field :rule :waived?])))
        (t/is (= a (get-in diff [:baseline :font-digests file])))
        (t/is (= b (get-in diff [:candidate :font-digests file])))))))

(t/deftest missing-or-invalid-font-digests-are-incomplete-evidence
  (let [a        (apply str (repeat 64 "a"))
        b        (apply str (repeat 64 "b"))
        baseline (font-run "baseline" {"sample.ttf" a "unused.ttf" a})
        options  {:allow-scene-differences true}]
    (doseq [[digests changed] [[{"sample.ttf" a} false]
                               [{"sample.ttf" a "unused.ttf" "invalid"} false]
                               [{"sample.ttf" b} true]]]
      (let [candidate (font-run "candidate" digests)
            cause     (failure #(report-compare/compare-runs baseline candidate options))
            expected  (cond-> []
                        changed (conj {:field :scene :waived? true})
                        true (conj {:field [:font-digests :incomplete-evidence] :waived? false}))]
        (t/is (= ::report-compare/incompatible (:type (ex-data cause))))
        (t/is (= expected
                 (mapv #(select-keys % [:field :waived?]) (:mismatches (ex-data cause)))))))))

(t/deftest build-permission-allows-build-differences-only
  (let [baseline  (write-run (path/join @temporary-root "baseline.transit")
                             (make-run "baseline" :case/load 10))
        candidate (write-run (path/join @temporary-root "candidate.transit")
                             (make-run "candidate" :case/load 12
                                       :functional {:mode :debug :features ["fixture"]}))]
    (doseq [options [{} {:allow-scene-differences true}]]
      (t/is (= ::report-compare/incompatible
               (:type (ex-data (failure #(compare/execute baseline candidate options)))))))
    (let [{:keys [comparison text]}
          (compare/execute baseline candidate {:allow-build-differences true})]
      (t/is (= {:allow-build-differences true
                :allow-scene-differences false
                :allow-all-differences false}
               (:permissions comparison)))
      (t/is (= #{:functional-build :effective-features}
               (set (map :field (get-in comparison [:pairs 0 :mismatches])))))
      (t/is (every? #(and (:waived? %) (= :build (:rule %)))
                    (get-in comparison [:pairs 0 :mismatches])))
      (t/is (str/includes? text ":rule :build")))))

(t/deftest build-and-scene-permissions-combine
  (let [baseline  (write-run (path/join @temporary-root "baseline.transit")
                             (make-run "baseline" :case/load 10))
        candidate (write-run (path/join @temporary-root "candidate.transit")
                             (make-run "candidate" :case/load 12 :scene :other
                                       :functional {:mode :debug}))]
    (doseq [options [{:allow-build-differences true} {:allow-scene-differences true}]]
      (t/is (= ::report-compare/incompatible
               (:type (ex-data (failure #(compare/execute baseline candidate options)))))))
    (let [{:keys [comparison]}
          (compare/execute baseline candidate {:allow-build-differences true
                                               :allow-scene-differences true})]
      (t/is (= {:allow-build-differences true
                :allow-scene-differences true
                :allow-all-differences false}
               (:permissions comparison)))
      (t/is (= {:scene :scene :functional-build :build}
               (into {} (map (juxt :field :rule))
                     (get-in comparison [:pairs 0 :mismatches])))))))

(t/deftest comparison-failure-identifies-incompatible-fields
  (let [baseline  (write-run (path/join @temporary-root "baseline.transit")
                             (make-run "baseline" :case/load 10))
        candidate (write-run (path/join @temporary-root "candidate.transit")
                             (make-run "candidate" :case/load 12
                                       :environment {:node "v25" :browser "Fake"}))
        cause     (failure #(compare/execute baseline candidate {}))
        text      (atom "")
        stderr    (stream/Writable.
                   #js {:write (fn [chunk _encoding done]
                                 (swap! text str (.toString chunk))
                                 (done))})]
    (try
      (t/is (some? cause))
      (t/is (= 1 (execution/fail cause {:color :never} {:stderr stderr})))
      (t/is (str/includes? @text "incompatible saved runs"))
      (t/is (str/includes? @text ":environment"))
      (finally
        (log/configure {})))))

(t/deftest scoped-permissions-keep-view-and-runtime-checks-strict
  (let [baseline (write-run (path/join @temporary-root "baseline.transit")
                            (make-run "baseline" :case/load 10))]
    (doseq [[field settings]
            [[:execution {:case-settings {:view {:scale 2 :x 0 :y 0}}}]
             [:environment {:environment {:node "v25" :browser "Fake"}}]]]
      (let [candidate (write-run (path/join @temporary-root "candidate.transit")
                                 (apply make-run "candidate" :case/load 12 (mapcat identity settings)))
            cause     (failure #(compare/execute baseline candidate
                                                 {:allow-build-differences true
                                                  :allow-scene-differences true}))]
        (t/is (= ::report-compare/incompatible (:type (ex-data cause))))
        (t/is (= [field] (mapv :field (:mismatches (ex-data cause)))))
        (t/is (every? (comp not :waived?) (:mismatches (ex-data cause))))))))

(t/deftest cross-browser-comparison-requires-explicit-permission-and-matching-rendering-class
  (let [base-graphics {:webgl2 true :software false :drawing-buffer-width 3840
                       :vendor "GPU vendor" :renderer "ANGLE"}
        make-side     (fn [id engine graphics]
                        (make-run id :case/load 10
                                  :graphics graphics
                                  :environment {:node "v24" :browser-engine engine
                                                :browser (if (= :chromium engine) "151" "153")
                                                :launch {:headless true}}))
        baseline      (write-run (path/join @temporary-root "baseline.transit")
                                 (make-side "baseline" :chromium base-graphics))
        candidate     (path/join @temporary-root "candidate.transit")
        graphics      (assoc base-graphics :renderer "Firefox EGL")
        firefox       (make-side "candidate" :firefox graphics)
        permission    {:allow-browser-differences true}]
    (write-run candidate firefox)
    (t/is (some? (failure #(compare/execute baseline candidate {}))))
    (let [{:keys [comparison]} (compare/execute baseline candidate permission)
          mismatches (get-in comparison [:pairs 0 :mismatches])]
      (t/is (= #{:browser :graphics-stack} (set (map :field mismatches))))
      (t/is (every? #(= :browser (:rule %)) mismatches)))
    (doseq [changed [(make-side "candidate" :firefox (assoc graphics :software true))
                     (make-side "candidate" :firefox (assoc graphics :software nil))
                     (make-side "candidate" :firefox (assoc graphics :drawing-buffer-width 1920))
                     (assoc-in firefox [:metadata :environment :node] "v25")]]
      (write-run candidate changed)
      (t/is (some? (failure #(compare/execute baseline candidate permission)))))))

(t/deftest all-permission-allows-runtime-differences-and-displays-them
  (let [baseline  (write-run (path/join @temporary-root "baseline.transit")
                             (make-run "baseline" :case/load 10))
        candidate (write-run (path/join @temporary-root "candidate.transit")
                             (make-run "candidate" :case/load 12
                                       :environment {:node "v25" :browser "Fake"}))]
    (t/is (= ::report-compare/incompatible
             (:type (ex-data (failure #(compare/execute baseline candidate {}))))))
    (t/is (= ::report-compare/incompatible
             (:type (ex-data (failure #(compare/execute baseline candidate {:force true}))))))
    (let [{:keys [comparison text]}
          (compare/execute baseline candidate {:allow-all-differences true})]
      (t/is (= {:allow-build-differences false
                :allow-scene-differences false
                :allow-all-differences true}
               (:permissions comparison)))
      (t/is (= [{:field :environment
                 :baseline {:node "v24" :browser "Fake"}
                 :candidate {:node "v25" :browser "Fake"}
                 :waived? true :rule :all}]
               (get-in comparison [:pairs 0 :mismatches])))
      (t/is (str/starts-with? text "Permissions "))
      (t/is (str/includes? text "ACKNOWLEDGED DIFFERENCE"))
      (t/is (str/includes? text ":rule :all")))))

(t/deftest memory-setting-requires-the-allow-all-permission
  (let [baseline  (write-run (path/join @temporary-root "baseline.transit")
                             (make-run "baseline" :case/load 10))
        candidate (write-run (path/join @temporary-root "candidate.transit")
                             (assoc-in (make-run "candidate" :case/load 12) [:plan :memory] true))
        cause     (failure #(compare/execute baseline candidate {:allow-build-differences true}))
        accepted  (compare/execute baseline candidate {:allow-all-differences true})]
    (t/is (= ::report-compare/incompatible (:type (ex-data cause))))
    (t/is (= [{:field :memory :baseline false :candidate true :waived? true :rule :all}]
             (get-in accepted [:comparison :pairs 0 :mismatches])))))

(t/deftest unreadable-records-fail-at-the-boundary
  (let [baseline  (write-run (path/join @temporary-root "baseline.transit")
                             (make-run "baseline" :case/load 10))
        candidate (write-run (path/join @temporary-root "candidate.transit")
                             (make-run "candidate" :case/load 12))]
    (let [file   (path/join @temporary-root "comparison.transit")
          record (:comparison (compare/execute baseline candidate {}))]
      (fs/writeFileSync file (result/encode record))
      (t/is (thrown-with-msg? js/Error #"expected a saved run record"
                              (compare/execute baseline file {}))))
    (fs/writeFileSync (path/join @temporary-root "broken.transit") "not transit")
    (t/is (thrown? js/Error (compare/execute baseline
                                             (path/join @temporary-root "broken.transit")
                                             {})))
    (fs/writeFileSync (path/join @temporary-root "malformed.transit")
                      (transit/encode-str (dissoc (make-run "malformed" :case/load 12) :plan)))
    (doseq [options [{} {:allow-all-differences true}]]
      (t/is (= ::result/invalid-record
               (:type (ex-data (failure #(compare/execute baseline
                                                          (path/join @temporary-root "malformed.transit")
                                                          options)))))))
    (t/is (thrown? js/Error (compare/execute baseline
                                             (path/join @temporary-root "missing.transit")
                                             {})))))
