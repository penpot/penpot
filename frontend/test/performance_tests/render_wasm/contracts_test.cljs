;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns performance-tests.render-wasm.contracts-test
  (:require
   [app.common.schema :as sm]
   [app.common.transit :as transit]
   [app.common.types.text :as txt]
   [benches.render-wasm.cases :as cases]
   [benches.render-wasm.declarations :as decl]
   [benches.render-wasm.fingerprint :as fingerprint]
   [benches.render-wasm.snapshot :as snapshot]
   [cljs.test :as t :include-macros true]))

(defrecord Point [x y])

(def ^:private body-calls
  (atom []))

(t/deftest saved-text-case-builds-a-canonical-snapshot
  (let [[case]  (cases/collect-cases {:master-seed 42 :filter "texts/load"})
        build   (:build (decl/registered-scene (:scene case)))
        params  (assoc (:params case) :seed (:scene-seed case))
        scene   (build params)
        again   (build params)
        shape   (get (:objects scene) (snapshot/ref-id scene :sample))
        changed (update-in scene [:objects (:id shape) :content]
                           txt/replace-text-in-content "fox" "dog")]
    (t/is (= scene (snapshot/validate! scene)))
    (t/is (= :text (:type shape)))
    (t/is (= :fixed (:grow-type shape)))
    (t/is (= ["Saved text benchmark" "The quick brown fox jumps."]
             (mapv :text (txt/node-seq txt/is-text-node? (:content shape)))))
    (t/is (= scene again))
    (t/is (not= (fingerprint/fingerprint scene) (fingerprint/fingerprint changed)))))

(defn- touch!
  [rtx]
  (swap! body-calls conj :touched)
  rtx)

(decl/defscene :contracts-scene
  {:description "Synthetic scene for contract tests"
   :params-schema [:map {:closed true}]}
  [params]
  params)

(decl/defcase :contracts-scene/case
  {:description "Records one context transition."
   :params {}
   :view {:scale 1 :x 0 :y 0}
   :context :fresh}
  [ctx]
  (touch! ctx))

(defn- failure-data
  [f]
  (try
    (f)
    nil
    (catch :default cause
      (ex-data cause))))

(defn- rect-cases
  ([] (rect-cases 42 "rects/"))
  ([master-seed filter]
   (cases/collect-cases {:master-seed master-seed :filter filter})))

(defn- with-synthetic-scene
  "Registers a synthetic scene and case under `scene-id`, runs `f`, then
  unregisters both so the live registry survives."
  [scene-id case-params f]
  (decl/register-scene! {:id scene-id
                         :ns "contracts-test"
                         :description "synthetic"
                         :params-schema [:map {:closed true} [:count [:int {:min 1 :max 100000}]]]
                         :build (fn [params] params)})
  (decl/register-case! {:id (keyword (name scene-id) "case")
                        :scene scene-id
                        :ns "contracts-test"
                        :description "Defines a case with synthetic parameters."
                        :params case-params
                        :view {:scale 1 :x 0 :y 0}
                        :context :fresh})
  (try
    (f)
    (finally
      (decl/unregister-case! (keyword (name scene-id) "case"))
      (decl/unregister-scene! scene-id))))

(t/deftest defscene-registers-metadata-and-build
  (let [scene (decl/registered-scene :rects)]
    (t/is (= :rects (:id scene)))
    (t/is (= "benches.render-wasm.scenes.rects" (:ns scene)))
    (t/is (= "Seeded rectangles with translucent fills and centered strokes"
             (:description scene)))
    (t/is (vector? (:params-schema scene)))
    (t/is (fn? (:build scene)))))

(t/deftest rects-cases-are-collected-in-declaration-order
  (let [collected (rect-cases)]
    (t/is (= [:rects/load :rects/pan :rects/zoom :rects/blocking-full :rects/mixed-pans] (mapv :id collected)))))

(t/deftest collected-cases-survive-the-wire
  (doseq [scene-id [:rects :paths :plus :masks]]
    (let [collected (cases/collect-cases {:master-seed 42
                                          :filter (str (name scene-id) "/")})
          decoded   (transit/decode-str (transit/encode-str collected))]
      (t/is (= collected decoded))
      (doseq [case-desc decoded]
        (t/is (= case-desc (decl/check-collected-case case-desc)))
        (t/is (not-any? #(contains? case-desc %)
                        [:run! :ns])
              (str (:id case-desc)))))))

(t/deftest declared-preparation-survives-collection-and-wire
  (with-synthetic-scene :contracts-prepared {:count 3}
    (fn []
      (let [preparation {:render :none :settle-ms 25}
            registered  (decl/registered-case :contracts-prepared/case)]
        (decl/unregister-case! (:id registered))
        (decl/register-case! (assoc registered
                                    :preparation (assoc preparation :callback identity)
                                    :reset identity))
        (let [collected (cases/collect-cases {:master-seed 42 :filter "contracts-prepared/"})
              decoded   (transit/decode-str (transit/encode-str collected))]
          (t/is (= [:contracts-prepared/case] (mapv :id decoded)))
          (t/is (= collected decoded))
          (t/is (= preparation (:preparation (first decoded))))
          (t/is (= (first decoded) (decl/check-collected-case (first decoded)))))
        (decl/unregister-case! (:id registered))
        (decl/register-case! (assoc registered :preparation {:asset {:loader identity}}))
        (t/is (= ::cases/invalid-case
                 (:type (failure-data #(cases/collect-cases {:master-seed 42 :filter "contracts-prepared/"})))))))))

(t/deftest rects-cases-carry-declared-view-context-and-preparation
  (let [collected (rect-cases)]
    (t/is (= {:rects/load :fresh :rects/pan :reuse :rects/zoom :reuse
              :rects/blocking-full :fresh :rects/mixed-pans :reuse}
             (into {} (map (juxt :id :context)) collected)))
    (doseq [case-desc collected]
      (t/is (= {:count 1000 :width 1920 :height 1080 :min-size 20 :max-size 100}
               (:params case-desc))
            (str (:id case-desc)))
      (t/is (= {:scale 1 :x 0 :y 0} (:view case-desc)) (str (:id case-desc)))
      (t/is (= (if (#{:rects/load :rects/blocking-full} (:id case-desc)) {:render :none} {})
               (:preparation case-desc)) (str (:id case-desc))))))

(t/deftest rects-cases-carry-scene-metadata-and-seed
  (let [collected (rect-cases)]
    (doseq [case-desc collected]
      (t/is (= :rects (:scene case-desc)))
      (t/is (= "Seeded rectangles with translucent fills and centered strokes"
               (:scene-description case-desc)))
      (t/is (= 2602546180 (:scene-seed case-desc)) (str (:id case-desc)))))
  (let [collected (rect-cases 43 "rects/")]
    (t/is (every? #(= 2993218129 (:scene-seed %)) collected))))

(t/deftest derive-seed-depends-on-scene-and-params-only
  (let [params {:count 1000 :width 1920 :height 1080 :min-size 20 :max-size 100}
        base   (decl/derive-seed 42 :rects params)]
    (t/is (= 2602546180 base))
    (t/is (= base (decl/derive-seed 42 :rects (into {} (reverse (seq params))))))
    (t/is (= 2993218129 (decl/derive-seed 43 :rects params)))
    (t/is (not= base (decl/derive-seed 42 :rects (assoc params :count 10))))
    (t/is (not= base (decl/derive-seed 42 :paths params)))))

(t/deftest derive-seed-rejects-keys-it-cannot-tell-apart
  (t/is (= ::decl/invalid-params
           (:type (failure-data #(decl/derive-seed 42 :rects {"count" 1})))))
  (t/is (= ::decl/invalid-params
           (:type (failure-data #(decl/derive-seed 42 :rects {:rects/count 1})))))
  (t/is (= :rects (:scene (failure-data #(decl/derive-seed 42 :rects {"count" 1}))))))

(t/deftest unknown-params-are-rejected
  (with-synthetic-scene :contracts-unknown-params {:count 1 :bogus 2}
    (fn []
      (let [data (failure-data
                  #(cases/collect-cases {:master-seed 42
                                         :filter "contracts-unknown-params/"}))]
        (t/is (= ::cases/invalid-case (:type data)))
        (t/is (some? (::sm/explain data)))))))

(t/deftest out-of-range-count-is-rejected
  (with-synthetic-scene :contracts-bad-count {:count 0}
    (fn []
      (let [data (failure-data
                  #(cases/collect-cases {:master-seed 42
                                         :filter "contracts-bad-count/"}))]
        (t/is (= ::cases/invalid-case (:type data)))
        (t/is (some? (::sm/explain data)))))))

(t/deftest rects-workload-ranges-are-rejected
  (let [schema (:params-schema (decl/registered-scene :rects))
        good   {:count 1000 :width 1920 :height 1080 :min-size 20 :max-size 100}]
    (t/is (true? (sm/validate schema good)))
    (t/testing "reversed size range"
      (t/is (false? (sm/validate schema (assoc good :min-size 100 :max-size 20)))))
    (t/testing "non-finite sizes"
      (doseq [bad [(assoc good :width js/Infinity)
                   (assoc good :height js/NaN)
                   (assoc good :min-size js/Infinity)
                   (assoc good :max-size js/NaN)]]
        (t/is (false? (sm/validate schema bad)) (pr-str bad))))))

(t/deftest view-coordinates-are-finite
  (let [good {:scale 1 :x 0 :y 0}]
    (t/is (true? (sm/validate decl/schema:view good)))
    (doseq [bad [(assoc good :scale js/Infinity)
                 (assoc good :x js/NaN)
                 (assoc good :y js/Infinity)
                 (assoc good :viewport {:width js/NaN})]]
      (t/is (false? (sm/validate decl/schema:view bad)) (pr-str bad)))))

(t/deftest transit-rejects-unencodable-values
  (t/is (false? (decl/transit-round-trips? {:v (fn [] 1)})))
  (t/is (false? (decl/transit-round-trips? {:point (->Point 1 2)}))))

(t/deftest transit-wire-preserves-json-lossy-shapes
  (doseq [value [{:foo 1 "foo" 2}
                 {:a/b 1 :c/b 2}
                 {:id :rects/load :scene :rects}
                 {:tags [:fresh :rects/load]}
                 {:v js/Infinity}
                 {:v js/-Infinity}]]
    (t/is (= value (-> value transit/encode-str transit/decode-str))
          (pr-str value))))

(t/deftest transit-wire-preserves-non-finite-numbers
  (let [value   {:nan js/NaN :positive js/Infinity :negative js/-Infinity}
        decoded (-> value transit/encode-str transit/decode-str)
        case-desc (assoc (first (rect-cases)) :params value)]
    (t/is (number? (:nan decoded)))
    (t/is (js/Number.isNaN (:nan decoded)))
    (t/is (= js/Infinity (:positive decoded)))
    (t/is (= js/-Infinity (:negative decoded)))
    (t/is (decl/transit-round-trips? value))
    (t/is (nil? (failure-data #(decl/check-collected-case case-desc))))))

(t/deftest unencodable-collected-values-are-rejected
  (let [good (first (rect-cases))]
    (doseq [bad [(assoc good :params {:run (fn [] 1)})
                 (assoc good :params {:point (->Point 1 2)})]]
      (t/is (= ::decl/non-serializable-case
               (:type (failure-data #(decl/check-collected-case bad))))
            (pr-str bad)))))

(t/deftest duplicate-scene-id-from-another-namespace-fails-collection
  (let [scene {:id :contracts-duplicate-scene
               :description "A scene with no cases"
               :params-schema [:map {:closed true}]
               :build identity}]
    (try
      (decl/register-scene! (assoc scene :ns "first-scene-namespace"))
      (decl/register-scene! (assoc scene :ns "second-scene-namespace"))
      (let [data (failure-data #(cases/collect-catalog {:master-seed 42}))]
        (t/is (= ::decl/duplicate-scene (:type data)))
        (t/is (= ["first-scene-namespace" "second-scene-namespace"] (:locations data))))
      (finally
        (decl/unregister-scene! :contracts-duplicate-scene)))))

(t/deftest duplicate-case-id-from-the-same-namespace-fails-collection
  (try
    (decl/defscene :contracts-duplicate
      {:description "One scene with repeated case declarations"
       :params-schema [:map {:closed true}]}
      [params]
      params)
    (let [opts {:description "Exercises a duplicate declaration."
                :params {} :view {:scale 1 :x 0 :y 0} :context :fresh}]
      (decl/defcase :contracts-duplicate/case opts)
      (decl/defcase :contracts-duplicate/case opts))
    (let [data (failure-data #(cases/collect-cases {:master-seed 42 :filter "rects"}))]
      (t/is (= ::decl/duplicate-case (:type data)))
      (t/is (= :contracts-duplicate/case (:id data)))
      (t/is (= 2 (count (set (:locations data)))))
      (t/is (every? #(re-find #"contracts_test\.cljs:[0-9]+:[0-9]+$" %) (:locations data))))
    (finally
      (decl/unregister-case! :contracts-duplicate/case)
      (decl/unregister-scene! :contracts-duplicate))))

(t/deftest invalid-case-description-fails-collection
  (with-synthetic-scene :contracts-description {:count 1}
    (fn []
      (let [id         :contracts-description/case
            registered (decl/registered-case id)]
        (doseq [description [nil "  "]]
          (decl/unregister-case! id)
          (decl/register-case! (cond-> (dissoc registered :description)
                                 description (assoc :description description)))
          (let [data (failure-data #(cases/collect-catalog {:master-seed 42}))]
            (t/is (= id (:id data)))
            (t/is (some? (:description (sm/simplify (::sm/explain data)))))))))))

(t/deftest listing-includes-scenes-without-cases
  (try
    (decl/defscene :contracts-empty-scene
      {:description "An empty scene"
       :params-schema [:map {:closed true}]}
      [params]
      params)
    (let [scenes (cases/collect-catalog {:master-seed 42})]
      (t/is (= {:id :contracts-empty-scene :description "An empty scene" :cases []}
               (some #(when (= :contracts-empty-scene (:id %)) %) scenes))))
    (finally
      (decl/unregister-scene! :contracts-empty-scene))))

(t/deftest unknown-scene-reference-is-rejected
  (try
    (decl/register-case! {:id :contracts-missing/case
                          :scene :contracts-missing
                          :ns "contracts-test"
                          :description "Exercises case validation."
                          :params {}
                          :view {:scale 1 :x 0 :y 0}
                          :context :fresh})
    (t/is (= ::cases/unknown-scene
             (:type (failure-data
                     #(cases/collect-cases {:master-seed 42
                                            :filter "contracts-missing/"})))))
    (finally
      (decl/unregister-case! :contracts-missing/case))))

(t/deftest case-id-must-be-namespaced-by-its-scene
  (try
    (decl/register-scene! {:id :contracts-other
                           :ns "contracts-test"
                           :description "x"
                           :params-schema [:map]
                           :build (fn [params] params)})
    (decl/register-case! {:id :contracts-other/case
                          :scene :rects
                          :ns "contracts-test"
                          :description "Exercises case validation."
                          :params {}
                          :view {:scale 1 :x 0 :y 0}
                          :context :fresh})
    (t/is (= ::cases/invalid-case
             (:type (failure-data
                     #(cases/collect-cases {:master-seed 42
                                            :filter "contracts-other/"})))))
    (finally
      (decl/unregister-case! :contracts-other/case)
      (decl/unregister-scene! :contracts-other))))

(t/deftest scene-without-params-schema-is-rejected
  (try
    (decl/register-scene! {:id :contracts-noschema
                           :ns "contracts-test"
                           :description "x"
                           :build (fn [params] params)})
    (t/is (= ::decl/invalid-scene
             (:type (failure-data #(cases/collect-cases {:master-seed 42})))))
    (finally
      (decl/unregister-scene! :contracts-noschema))))

(t/deftest malformed-params-schema-is-rejected
  (try
    (decl/register-scene! {:id :contracts-badschema
                           :ns "contracts-test"
                           :description "x"
                           :params-schema [:map [:count]]
                           :build (fn [params] params)})
    (let [data (failure-data #(cases/collect-cases {:master-seed 42}))]
      (t/is (= ::decl/invalid-scene (:type data)))
      (t/is (= :contracts-badschema (:id data))))
    (finally
      (decl/unregister-scene! :contracts-badschema))))

(t/deftest qualified-scene-id-is-rejected
  (try
    (decl/register-scene! {:id :contracts-ns/scene
                           :ns "contracts-test"
                           :description "x"
                           :params-schema [:map]
                           :build (fn [params] params)})
    (t/is (= ::decl/invalid-scene
             (:type (failure-data #(cases/collect-cases {:master-seed 42})))))
    (finally
      (decl/unregister-scene! :contracts-ns/scene))))

(t/deftest invalid-declarations-fail-outside-the-filter
  (with-synthetic-scene :contracts-global {:count 1 :bogus 2}
    (fn []
      (t/is (= ::cases/invalid-case
               (:type (failure-data #(cases/collect-cases {:master-seed 42
                                                           :filter "rects/"}))))))))

(t/deftest incomplete-case-declaration-is-rejected
  (try
    (decl/register-scene! {:id :contracts-incomplete
                           :ns "contracts-test"
                           :description "x"
                           :params-schema [:map]
                           :build (fn [params] params)})
    (decl/register-case! {:id :contracts-incomplete/case
                          :scene :contracts-incomplete
                          :ns "contracts-test"
                          :description "Exercises case validation."
                          :params {}
                          :context :fresh})
    (t/is (= ::cases/invalid-case
             (:type (failure-data #(cases/collect-cases {:master-seed 42
                                                         :filter "contracts-incomplete/"})))))
    (finally
      (decl/unregister-case! :contracts-incomplete/case)
      (decl/unregister-scene! :contracts-incomplete))))

(t/deftest records-do-not-survive-the-wire
  (let [point (->Point 1 2)]
    (t/is (false? (decl/transit-round-trips? point)))
    (t/is (false? (decl/transit-round-trips? {:point point})))))

(t/deftest invalid-master-seed-is-rejected
  (doseq [seed [-1 4294967296 "42" nil 0.5 js/NaN js/Infinity js/-Infinity]]
    (t/is (= ::cases/invalid-master-seed
             (:type (failure-data #(cases/collect-cases {:master-seed seed}))))
          (str seed))))

(t/deftest filter-matches-case-ids
  (t/is (= [:rects/pan]
           (mapv :id (cases/collect-cases {:master-seed 42 :filter "rects/pan"}))))
  (t/is (= 5 (count (cases/collect-cases {:master-seed 42 :filter "rects/"})))))

(t/deftest exact-selection-rejects-an-unknown-id-alongside-a-known-case
  (let [selection {:master-seed 42 :case-ids ["rects/pan" "rects/missing"]}
        failure   (failure-data #(cases/collect-cases selection))]
    (t/is (= ::cases/unknown-case (:type failure)))
    (t/is (= "rects/missing" (:case-id failure)))))

(t/deftest empty-selection-is-rejected
  (t/is (= ::cases/no-cases
           (:type (failure-data #(cases/collect-cases {:master-seed 42
                                                       :filter "missing"}))))))

(t/deftest defcase-registers-function-without-sending-it
  (reset! body-calls [])
  (let [collected (cases/collect-cases {:master-seed 42 :filter "contracts-scene/"})]
    (t/is (= [:contracts-scene/case] (mapv :id collected)))
    (t/is (not (contains? (first collected) :run!)))
    (t/is (decl/transit-round-trips? (first collected))))
  (t/is (empty? @body-calls))
  (let [entry (decl/registered-case :contracts-scene/case)]
    (t/is (= "performance-tests.render-wasm.contracts-test" (:ns entry)))
    (t/is (fn? (:run! entry)))
    (t/is (= :runtime ((:run! entry) :runtime)))
    (t/is (= [:touched] @body-calls))))

(t/deftest defcase-rejects-run-function-in-options
  (t/is (= :benches.render-wasm.declarations/invalid-run-function
           (:type (failure-data
                   #(decl/defcase :contracts-scene/unchecked
                      {:run! (fn [x y] [x y])})))))
  (t/is (nil? (decl/registered-case :contracts-scene/unchecked))))

(t/deftest defcase-rejects-unqualified-id
  (t/is (= :benches.render-wasm.declarations/invalid-run-function
           (:type (failure-data
                   #(decl/defcase :bare
                      {:params {}
                       :view {:scale 1 :x 0 :y 0}
                       :context :fresh}))))))
