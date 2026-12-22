;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.types.page-test
  (:require
   [app.common.files.helpers :as cfh]
   [app.common.types.page :as ctp]
   [app.common.uuid :as uuid]
   [clojure.test :as t]
   [cuerdas.core :as str]))

(defn- top-level
  [id]
  {:id id :type :frame :parent-id uuid/zero :frame-id uuid/zero})

(defn- flow-fixture
  []
  (let [board-a (uuid/next)
        board-b (uuid/next)
        first-flow {:id (uuid/next) :name "Login" :starting-frame board-a}
        next-flow  {:id (uuid/next) :name "Home" :starting-frame board-b}
        page {:id (uuid/next)
              :objects {board-a (top-level board-a)
                        board-b (assoc (top-level board-b) :hide-in-viewer true)
                        uuid/zero (ctp/make-root-shape {})}}]
    [page first-flow next-flow]))

(defn- error-data
  [f]
  (try
    (f)
    nil
    (catch #?(:clj Exception :cljs :default) error
      (ex-data error))))

(t/deftest orders-flow-entries-by-name-and-map-key
  (let [names ["😀" "\uE000" "é" "a" "Flow 2" "Flow 10" "Flow"
               "Flow" "A" "" nil "𝄞"]
        ids   (mapv #(uuid/custom 1 %) (range 1 13))
        flows (into {} (reverse (mapv (fn [id name] [id {:id uuid/zero :name name}])
                                      ids names)))
        order [10 11 9 7 8 5 6 4 3 12 1 2]]
    (t/is (= (mapv #(nth ids (dec %)) order)
             (mapv first (ctp/get-ordered-flows flows))))
    (t/is (= flows (into {} (ctp/get-ordered-flows flows))))))

(t/deftest orders-flow-entries-with-large-numeric-segments
  (let [names ["Flow 999999999999999999999999"
               "Flow 10" "Flow 002" "Flow 2" "Flow 000"
               "Flow 0" "Flow 9007199254740993" "Flow 9007199254740992"]
        ids   (mapv #(uuid/custom 1 %) (range 1 9))
        flows (into {} (map (fn [id name] [id {:id id :name name}]) ids names))]
    (t/is (= ["Flow 000" "Flow 0" "Flow 002" "Flow 2" "Flow 10"
              "Flow 9007199254740992" "Flow 9007199254740993"
              "Flow 999999999999999999999999"]
             (mapv (comp :name val) (ctp/get-ordered-flows flows))))))

(t/deftest orders-empty-and-absent-flows
  (t/is (empty? (ctp/get-ordered-flows {})))
  (t/is (empty? (ctp/get-ordered-flows nil))))

(t/deftest check-object-identities-accepts-a-page-with-a-canonical-root
  (let [id   (uuid/next)
        page (-> (ctp/make-empty-page {})
                 (assoc-in [:objects id] (top-level id))
                 (assoc-in [:objects uuid/zero :shapes] [id]))]
    (t/is (identical? page (ctp/check-object-identities page)))))

(t/deftest check-object-identities-rejects-a-non-uuid-key
  (let [id      (uuid/next)
        page    (assoc-in (ctp/make-empty-page {}) [:objects (str id)] (top-level id))
        file-id (uuid/next)
        error   (error-data #(ctp/check-object-identities page :file-id file-id))]
    (t/is (= {:type :validation
              :code :binfile-invalid-shape-identity
              :hint "Corrupt file: invalid page shape entry ID."
              :reason :invalid-entry-id
              :page-id (:id page)
              :file-id file-id}
             error))))

(t/deftest check-object-identities-rejects-a-nil-key-and-id
  (let [page  (assoc-in (ctp/make-empty-page {}) [:objects nil] {:type :rect :id nil})
        error (error-data #(ctp/check-object-identities page))]
    (t/is (= :invalid-entry-id (:reason error)))
    (t/is (= (:id page) (:page-id error)))
    (t/is (not (contains? error :file-id)))))

(t/deftest check-object-identities-rejects-a-non-uuid-id
  (let [id    (uuid/next)
        page  (assoc-in (ctp/make-empty-page {}) [:objects id] (top-level (str id)))
        error (error-data #(ctp/check-object-identities page))]
    (t/is (= :invalid-shape-id (:reason error)))))

(t/deftest check-object-identities-rejects-a-missing-id
  (let [id    (uuid/next)
        page  {:objects {id {:type :rect}}}
        error (error-data #(ctp/check-object-identities page))]
    (t/is (= :invalid-shape-id (:reason error)))
    (t/is (not (contains? error :page-id)))))

(t/deftest check-object-identities-rejects-a-mismatched-id
  (let [id    (uuid/next)
        page  (assoc-in (ctp/make-empty-page {}) [:objects id] (top-level (uuid/next)))
        error (error-data #(ctp/check-object-identities page))]
    (t/is (= :shape-id-mismatch (:reason error)))))

(t/deftest normalizes-legacy-flow-list-in-order
  (let [boards   (repeatedly 9 uuid/next)
        ids      (repeatedly 9 uuid/next)
        objects  (into {} (map (juxt identity top-level)) boards)
        expected (mapv #(hash-map :id %1 :name "Start" :starting-frame %2 :extra "kept") ids boards)
        raw      (mapv #(-> %
                            (update :id (comp str/upper str))
                            (update :starting-frame (comp str/upper str)))
                       expected)
        page     {:flows raw :objects objects}
        result   (ctp/normalize-page-flows page)]
    (t/is (= expected (vec (vals (:flows result)))))
    (t/is (identical? objects (:objects result)))
    (t/is (identical? result (ctp/normalize-page-flows result)))))

(t/deftest normalizes-empty-flow-list
  (t/is (= {:flows {}} (ctp/normalize-page-flows {:flows []}))))

(t/deftest recovery-assigns-stable-ids-without-overwriting-originals
  (let [page-id   (uuid/parse "11111111-1111-4111-8111-111111111111")
        original  (uuid/parse "22222222-2222-4222-8222-222222222222")
        reserved  (uuid/parse "11111111-1111-4111-8111-111100000001")
        generated (uuid/parse "11111111-1111-4111-8111-111100000002")
        board-id  (uuid/next)
        page      {:id page-id
                   :objects {board-id (top-level board-id)}
                   :flows [{:id original :name "First" :starting-frame board-id}
                           {:id original :name "Second" :starting-frame board-id}
                           {:id reserved :name "Third" :starting-frame board-id}]}
        recovered (ctp/recover-page-flows page)]
    (t/is (= [original generated reserved] (vec (keys (:flows recovered)))))
    (t/is (= ["First" "Second" "Third"] (mapv :name (vals (:flows recovered)))))
    (t/is (= recovered (ctp/recover-page-flows page)))
    (t/is (identical? recovered (ctp/recover-page-flows recovered)))))

(t/deftest recovery-resolves-map-key-aliases-deterministically
  (let [page-id  (uuid/parse "11111111-1111-4111-8111-111111111111")
        flow-id  (uuid/parse "abcdefab-cdef-4abc-8def-abcdefabcdef")
        board-id (uuid/next)
        upper    (str/upper (str flow-id))
        lower    (str flow-id)
        entries  [[lower {:id flow-id :name "Lower" :starting-frame board-id}]
                  [upper {:id flow-id :name "Upper" :starting-frame board-id}]]
        page     {:id page-id :objects {board-id (top-level board-id)}}
        left     (ctp/recover-page-flows (assoc page :flows (into {} entries)))
        right    (ctp/recover-page-flows (assoc page :flows (into {} (reverse entries))))]
    (t/is (= left right))
    (t/is (= 2 (count (:flows left))))
    (t/is (= "Upper" (get-in left [:flows flow-id :name])))
    (t/is (every? (fn [[id flow]] (= id (:id flow))) (:flows left)))))

(t/deftest removes-deprecated-flows-only-after-selecting-source
  (let [[page legacy canonical] (flow-fixture)
        input  (assoc page :options {:flows [legacy] :unrelated 1})]
    (t/is (= (assoc page :flows {(:id legacy) legacy} :options {:unrelated 1})
             (ctp/normalize-page-flows input true)))
    (t/is (identical? input (ctp/normalize-page-flows input)))
    (t/is (= (assoc page :flows {(:id canonical) canonical} :options {:unrelated 1})
             (ctp/normalize-page-flows (assoc input :flows [canonical]))))
    (t/is (= (assoc page :flows {(:id canonical) canonical})
             (ctp/normalize-page-flows (assoc page :options {:flows [legacy]}
                                              :flows {(:id canonical) canonical}))))
    (t/is (identical? page (ctp/normalize-page-flows page)))))

(t/deftest canonical-null-does-not-fall-back-to-deprecated-flows
  (let [[page legacy] (flow-fixture)
        page (assoc page :flows nil :options {:flows [legacy]})]
    (t/is (= :data-validation (:code (error-data #(ctp/normalize-page-flows page true)))))))

(t/deftest rejects-non-vector-legacy-flows
  (let [page {:options {:flows {}}}]
    (t/is (= :data-validation (:code (error-data #(ctp/normalize-page-flows page true)))))))

(t/deftest rejects-malformed-flow-entries
  (let [[page flow] (flow-fixture)
        normalize (fn [entry] (error-data #(ctp/normalize-page-flows (assoc page :flows [entry]))))]
    (t/is (= :data-validation (:code (normalize nil))))
    (t/is (= :data-validation (:code (normalize (dissoc flow :name)))))
    (t/is (= :data-validation (:code (normalize (assoc flow :id "bad-id")))))))

(t/deftest rejects-duplicate-flow-ids-after-normalizing-uuid
  (let [[page first-flow next-flow] (flow-fixture)
        next-flow (assoc next-flow :id (str/upper (str (:id first-flow))))
        page      (assoc page :flows [first-flow next-flow])]
    (t/is (= :data-validation (:code (error-data #(ctp/normalize-page-flows page)))))))

(t/deftest rejects-invalid-and-repeated-starting-frames
  (let [[page first-flow next-flow] (flow-fixture)
        rect-id (uuid/next)
        page    (assoc-in page [:objects rect-id] {:id rect-id :type :rect})
        normalize (fn [flows] (error-data #(ctp/normalize-page-flows (assoc page :flows flows))))]
    (t/is (= :data-validation (:code (normalize [(assoc first-flow :starting-frame (uuid/next))]))))
    (t/is (= :data-validation (:code (normalize [(assoc first-flow :starting-frame uuid/zero)]))))
    (t/is (= :data-validation (:code (normalize [(assoc first-flow :starting-frame rect-id)]))))
    (t/is (= :data-validation (:code (normalize [first-flow (assoc next-flow :starting-frame (:starting-frame first-flow))]))))))

(t/deftest flow-map-keys-must-match-decode-ids-without-collisions
  (let [[_ first-flow next-flow] (flow-fixture)
        id (:id first-flow)
        upper-id (str/upper (str id))
        next-flow (assoc next-flow :id id)]
    (t/is (= {id first-flow} (ctp/decode-flow-map [[upper-id first-flow]])))
    (t/is (= :data-validation
             (:code (error-data #(ctp/decode-flow-map [[(uuid/next) first-flow]])))))
    (t/is (= :data-validation
             (:code (error-data #(ctp/decode-flow-map [[(str id) first-flow]
                                                       [upper-id next-flow]])))))))

(t/deftest rejects-distinct-flow-keys-with-the-same-json-name
  (t/is (nil? (ctp/check-flow-keys ["id" "name" "starting-frame"])))
  (t/is (= :data-validation
           (:code (error-data #(ctp/check-flow-keys ["id" "startingFrame" "starting-frame"]))))))

(t/deftest make-root-shape-test
  (t/testing "nil objects give a root without children"
    (let [root (ctp/make-root-shape nil)]
      (t/is (cfh/root? root))
      (t/is (= [] (:shapes root)))))

  (t/testing "unlisted top-level shapes come first, then the stub children"
    (let [a       (uuid/next)
          b       (uuid/next)
          c       (uuid/next)
          objects (array-map a (top-level a)
                             b (top-level b)
                             c (top-level c)
                             uuid/zero {:shapes [c]})
          root    (ctp/make-root-shape objects)]
      (t/is (cfh/root? root))
      (t/is (= [a b c] (:shapes root)))))

  (t/testing "the stub order is kept after the unlisted shapes"
    (let [a       (uuid/next)
          b       (uuid/next)
          c       (uuid/next)
          objects (array-map a (top-level a)
                             b (top-level b)
                             c (top-level c)
                             uuid/zero {:shapes [b a]})
          root    (ctp/make-root-shape objects)]
      (t/is (= [c b a] (:shapes root)))))

  (t/testing "stub ids that are not existing top-level shapes are dropped"
    (let [a       (uuid/next)
          nested  (uuid/next)
          missing (uuid/next)
          objects (array-map a (top-level a)
                             nested {:id nested :type :rect :parent-id a :frame-id a}
                             uuid/zero {:shapes [missing nested uuid/zero a a]})
          root    (ctp/make-root-shape objects)]
      (t/is (= [a] (:shapes root))))))

(t/deftest make-empty-page-test
  (t/testing "the empty page has a valid root without children"
    (let [page (ctp/make-empty-page {:name "Page"})
          root (get-in page [:objects uuid/zero])]
      (t/is (cfh/root? root))
      (t/is (= [] (:shapes root)))
      (t/is (= 1 (count (:objects page)))))))
