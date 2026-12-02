;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.render-wasm.memory-flight-recorder-test
  (:require
   [app.render-wasm.memory-flight-recorder :as flight]
   [cljs.test :as t :include-macros true]))

(t/deftest append-sample-keeps-ring-buffer-tail
  (let [samples (reduce (fn [acc n]
                          (flight/append-sample acc {:at n :js-used n} 3))
                        []
                        (range 5))]
    (t/is (= [{:at 2 :js-used 2}
              {:at 3 :js-used 3}
              {:at 4 :js-used 4}]
             samples))))

(t/deftest compact-memory-sample-keeps-triage-fields
  (let [sample (flight/compact-memory-sample
                {:js-heap {:used 100 :limit 1000}
                 :wasm-heap-bytes 50
                 :ceiling-bytes 2000
                 :accounted {:accounted-bytes 80
                             :pools-heap-bytes 10
                             :image-bytes 20
                             :image-count 2
                             :atlas-bytes 30
                             :scratch-bytes 40
                             :retained-shapes 9}
                 :retained-count 3
                 :active-page-id #uuid "00000000-0000-0000-0000-000000000001"
                 :stop-reason :wasm-soft
                 :over-budget true
                 :lru [:a :b]
                 :pages {:a {}}
                 :evictions []})]
    (t/is (= 100 (:js-used sample)))
    (t/is (= 90 (:gpu sample)))
    (t/is (= 190 (:tm-est sample)))
    (t/is (= 2 (:lru-count sample)))
    (t/is (= 3 (:pages sample)))
    (t/is (= "00000000-0000-0000-0000-000000000001" (:active-page-id sample)))
    (t/is (nil? (:evictions sample)))))

(t/deftest summarize-flight-reports-peaks
  (let [summary (flight/summarize-flight
                 {:session-id "s1"
                  :graceful-shutdown false
                  :samples [{:at 1 :js-used 10 :tm-est 20 :accounted 5 :images 1}
                            {:at 2 :js-used 30 :tm-est 50 :accounted 8 :images 4}
                            {:at 3 :js-used 20 :tm-est 40 :accounted 9 :images 2}]})]
    (t/is (= false (:graceful? summary)))
    (t/is (= 3 (:sample-count summary)))
    (t/is (= 30 (:js-used (:peak-js summary))))
    (t/is (= 50 (:tm-est (:peak-tm summary))))
    (t/is (= 9 (:accounted (:peak-accounted summary))))
    (t/is (= 4 (:images (:peak-images summary))))
    (t/is (= 3 (:at (:last summary))))))
