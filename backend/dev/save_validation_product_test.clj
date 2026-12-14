;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-product-test
  (:require
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [backend-tests.helpers :as th]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :as t]
   [save-validation-product :as product])
  (:import
   java.io.StringWriter))

(t/deftest writer-mode-needs-no-exports
  (let [out (str (th/get-test-tmp-dir) "/" (uuid/next))]
    (t/is (= {:mode :writer :out out} (product/parse-options ["-" "-" out "writer"])))
    (t/is (thrown? Exception (product/parse-options ["-" "-" out "unknown"])))
    (t/is (thrown? Exception (product/parse-options ["-" "-" "." "writer"])))
    (t/is (thrown? Exception (product/parse-options ["input" "-" out "writer"])))))

(t/deftest only-the-writer-flag-differs
  (let [flags   (into cf/flags [:incremental-file-validation :file-page-encoding-v4
                                :soft-file-validation :soft-file-schema-validation
                                :auto-file-snapshot :file-catch-up :redis-cache])
        control (product/get-flags flags :control)]
    (t/is (every? control [:file-validation :file-schema-validation]))
    (t/is (not-any? control [:file-page-encoding-v4 :incremental-file-validation
                             :soft-file-validation :soft-file-schema-validation
                             :auto-file-snapshot :file-catch-up :redis-cache]))
    (t/is (= (conj control :file-page-encoding-v4) (product/get-flags flags :writer)))))

(defn- samples
  []
  (mapv (fn [position arm ms]
          (let [writer (= arm :writer)]
            {:position position :arm arm :size 32 :rpc-ms ms :verified true
             :writer-count (if writer 1 0) :page-ms (when writer 1.0)
             :apply-count 1 :libraries-count 1 :referential-count 1 :schema-count 1
             :apply-ms 1 :libraries-ms 0 :referential-ms 1 :schema-ms 1 :persist-ms 2
             :raw-bytes 1000 :page-bytes 500 :total-bytes 900
             :cpu-ms 4 :allocated-bytes nil :gc-count 0 :gc-ms 0}))
        (range) [:writer :control :control :writer] [9 10 20 18]))

(t/deftest writer-selection-and-inverted-pairs
  (t/is (= [32 1024 16384] product/sizes))
  (t/is (= [:writer :control :control :writer] product/order))
  (t/is (= [10.0 10.0] (product/rpc-gains 32 (samples))))
  (t/is (= [10.0 -5.0] (product/rpc-gains 32 (assoc-in (samples) [3 :rpc-ms] 21))))
  (t/is (< (second (product/rpc-gains 32 (assoc-in (samples) [3 :rpc-ms] 18.00001))) 10)))

(t/deftest a-missing-sample-cannot-be-scored
  (t/is (thrown? Exception (product/rpc-gains 32 (pop (samples))))))

(t/deftest a-duplicate-observation-cannot-replace-the-other-control
  (t/is (thrown? Exception (product/rpc-gains 32 (assoc (samples) 2 (second (samples)))))))

(t/deftest wrong-order-cannot-be-scored
  (t/is (thrown? Exception (product/rpc-gains 32 (assoc-in (samples) [0 :arm] :control)))))

(t/deftest wrong-size-cannot-be-scored
  (t/is (thrown? Exception (product/rpc-gains 1024 (samples)))))

(t/deftest wrong-route-cannot-be-scored
  (t/is (thrown? Exception (product/rpc-gains 32 (assoc-in (samples) [0 :writer-count] 0))))
  (t/is (thrown? Exception (product/rpc-gains 32 (assoc-in (samples) [0 :schema-count] 0))))
  (t/is (thrown? Exception (product/rpc-gains 32 (assoc-in (samples) [2 :referential-count] 2))))
  (t/is (thrown? Exception (product/rpc-gains 32 (assoc-in (samples) [1 :writer-count] 1)))))

(t/deftest missing-or-invalid-measurements-cannot-be-scored
  (t/is (thrown? Exception (product/rpc-gains 32 (update (samples) 1 dissoc :cpu-ms))))
  (t/is (thrown? Exception (product/rpc-gains 32 (assoc-in (samples) [1 :rpc-ms] 0))))
  (t/is (thrown? Exception (product/rpc-gains 32 (assoc-in (samples) [0 :rpc-ms] ##NaN))))
  (t/is (thrown? Exception (product/rpc-gains 32 (assoc-in (samples) [3 :rpc-ms] ##Inf)))))

(t/deftest incomplete-reset-or-different-payload-invalidates-the-case
  (t/is (thrown? Exception (product/rpc-gains 32 (assoc-in (samples) [1 :verified] false))))
  (t/is (thrown? Exception (product/rpc-gains 32 (assoc-in (samples) [2 :raw-bytes] 999)))))

(t/deftest synthetic-page-is-reproducible-and-includes-the-root
  (let [page    (product/make-page 257)
        objects (:objects page)]
    (t/is (= page (product/make-page 257)))
    (t/is (= 257 (count objects)))
    (t/is (contains? objects uuid/zero))
    (t/is (some #(re-find #"λ" (:name %)) (vals objects)))))

(t/deftest unexpected-editor-fields-stop-the-series-before-the-first-save
  (with-redefs [app.common.logic.shapes/generate-update-shapes
                (constantly {:redo-changes [{:type :mod-obj :operations [{:type :set :attr :name}]}]})]
    (t/is (thrown-with-msg? Exception #"Unexpected style edit" (product/run-case nil 19 nil)))))

(t/deftest registered-rpc-verifies-both-writers-and-the-ordinary-reset
  ;; Reuse the isolated system owned by exp/with-system, never open an export.
  (let [profile (th/create-profile* (uuid/next))
        rows    (product/run-case profile 19 nil)]
    (t/is (= [:writer :control] (mapv :arm rows)))
    (t/is (= [1.0 0.0] (mapv :writer-count rows)))
    (t/is (every? :verified rows))
    (t/is (not-any? :rpc-ms rows))))

(t/deftest measurement-preserves-the-method-result-and-reports-resource-availability
  (let [[result sample] (#'product/measure identity :result)]
    (t/is (= :result result))
    (t/is (number? (:rpc-ms sample)))
    (t/is (every? #(contains? sample %) [:cpu-ms :allocated-bytes :gc-count :gc-ms]))))

(t/deftest series-rejects-an-interrupted-reset-without-replacing-the-sample
  (let [out   (StringWriter.)
        calls (atom [])]
    (with-redefs [product/create-base (constantly {})
                  product/get-data (constantly {})
                  save-validation-experiment/ordinary-result (constantly {})
                  product/observe (fn [_ arm timed]
                                    (if-not timed
                                      {:raw-bytes 1000}
                                      (let [i (dec (count (swap! calls conj arm)))]
                                        (when (= 1 i) (throw (ex-info "Reset failed" {})))
                                        (nth (samples) i))))]
      (t/is (thrown-with-msg? Exception #"Reset failed" (product/run-case nil 32 out))))
    (t/is (= [:writer :control] @calls))
    (t/is (= [true false] (mapv (comp :verified edn/read-string) (str/split-lines (str out)))))))

(t/deftest manifest-identifies-the-code-and-runtime-not-the-fixture
  (let [manifest (#'product/get-manifest)]
    (t/is (= 1201 (:seed manifest)))
    (t/is (= #{:control :writer} (set (keys (:flags manifest)))))
    (t/is (every? manifest [:java :postgres :heap-limit :processors]))
    (t/is (contains? (:sources manifest) "app/features/save/page_writer.clj"))
    (t/is (every? #(re-matches #"[0-9a-f]{64}" %) (vals (:sources manifest))))))
