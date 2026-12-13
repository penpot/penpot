;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-relations-test
  (:require
   [app.common.files.changes :as cpc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.transit :as transit]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.rpc.commands.files-update :as save]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [save-validation-equivalence :as eq]
   [save-validation-incremental :as incv]
   [save-validation-incremental-test :as it]))

(t/use-fixtures :each thi/test-fixture)

(def ^:private page @#'eq/page-id)
(def ^:private leaf @#'eq/rect-b)
(def ^:private frame (th/mk-uuid "frame"))
(def ^:private source (th/mk-uuid "source"))
(def ^:private target (th/mk-uuid "target"))
(def ^:private objects-path [:pages-index page :objects])
(def ^:private move {:type :mov-objects :page-id page :parent-id target :shapes [leaf]})

(defn- add
  [type id parent-id]
  (let [frame-id (if (= uuid/zero parent-id) uuid/zero frame)
        shape    (cts/setup-shape {:id id :type type :name (name type)
                                   :x 0 :y 0 :width 10 :height 10
                                   :parent-id parent-id :frame-id frame-id})]
    {:type :add-obj :page-id page :id id :parent-id parent-id :frame-id frame-id :obj shape}))

(defn- prepare
  [data width depth]
  (let [ancestors (mapv #(uuid/custom 10 %) (range depth))
        parent    (or (peek ancestors) frame)
        changes   (concat [(add :frame frame uuid/zero)]
                          (map #(add :group %1 %2) ancestors (cons frame ancestors))
                          [(add :group source parent) (add :group target parent)]
                          (map #(add :rect (uuid/custom 11 %) source) (range width))
                          (map #(add :rect (uuid/custom 12 %) target) (range width))
                          [(assoc move :parent-id source)])]
    (cpc/process-changes data (vec changes))))

(defn- setup
  [prepare change]
  (let [[params proof] (#'it/setup prepare)]
    [(#'it/with-changes params [change]) proof]))

(defn- check-move
  [mode change]
  (let [seed           #(prepare % 3 2)
        [params proof] (setup seed change)
        [control]      (setup seed change)
        stored         #(:stored (#'eq/get-state (:id %)))
        expected       (-> (stored params)
                           (update :revn inc)
                           (update :data cpc/process-changes [change]))
        ordinary       (th/command! control)
        hit            (#'it/attempt params proof :mode mode)
        after          (stored params)]
    (t/is (= mode (:path hit)))
    (t/is (= (if (= mode :ref) [:schema] []) (#'it/checks hit)))
    (t/is (not-any? #{:index :orphans :component :reference :whole-file :preload} (:events hit)))
    (t/is (= 2 (get-in ordinary [:result :saved-revn]) (get-in hit [:result :saved-revn])
             (get-in hit [:proof :revn])))
    (t/is (= expected after))
    (t/is (= (get-in (:data after) objects-path) (get-in (:data (stored control)) objects-path)))
    (t/is (= [change] (:changes (first (filter #(= 2 (:revn %)) (#'eq/get-history (:id params)))))))
    (when (= :both mode)
      (t/is (= 3 (count (filter #{:shape} (:events hit))))))))

(t/deftest append-keeps-the-ordinary-schema
  (check-move :ref move))

(t/deftest indexed-insertion-checks-all-three-final-shapes
  (check-move :both (assoc move :index 1)))

(t/deftest both-branches-of-the-frame-stay-linked-across-two-moves
  (let [branch         (th/mk-uuid "branch")
        seed           #(cpc/process-changes (prepare % 2 1)
                                             [(add :group branch frame)
                                              (assoc move :parent-id branch :shapes [target])])
        [params proof] (setup seed move)
        initial        (get-in (#'eq/get-state (:id params)) (into [:stored :data] objects-path))
        first          (#'it/attempt params proof :mode :both)
        back           (assoc params :revn 2 :commits [(th/editor-commit [(assoc move :parent-id source)] 2)])
        second         (#'it/attempt back (:proof first) :mode :both)]
    (t/is (= :both (:path first) (:path second)))
    (t/is (= 3 (get-in second [:result :saved-revn])))
    (t/is (= initial (get-in (#'eq/get-state (:id params)) (into [:stored :data] objects-path))))))

(t/deftest a-second-parent-with-the-same-internal-id-can-hide-an-inbound-link
  ;; Both entries list the leaf. Before the move its backlink agrees with
  ;; both internal IDs, so even strict validation accepts this base.
  (let [alias          (th/mk-uuid "alias")
        seed           #(-> (prepare % 0 0)
                            (cpc/process-changes [(add :group alias frame)])
                            (update-in (conj objects-path alias) assoc :id source :shapes [leaf]))
        [params proof] (setup seed move)
        outcome        (#'it/attempt params proof :mode :both)]
    (t/is (not (true? (:ordinary-page proof))))
    (t/is (some #{:index} (:events outcome)))
    (t/is (some #(= :invalid-parent (:code %)) (get-in outcome [:result :rejected :error :details])))
    (t/is (empty? (get-in outcome [:result :written])))))

(defn- check-delegation
  [change & [seed]]
  (let [[params proof] (setup (or seed #(prepare % 2 0)) change)
        outcome        (#'it/attempt params proof :mode :both)]
    (#'it/check-full outcome)
    (t/is (nil? (:proof outcome)))
    (t/is (= 2 (get-in outcome [:result :saved-revn])))
    (get-in (#'eq/get-state (:id params)) (into [:stored :data] objects-path))))

(t/deftest the-processor-ignores-a-missing-destination
  (t/is (= source (get-in (check-delegation (assoc move :parent-id (uuid/next))) [leaf :parent-id]))))

(t/deftest the-processor-ignores-a-move-into-self
  (t/is (= source (get-in (check-delegation (assoc move :parent-id leaf)) [leaf :parent-id]))))

(t/deftest a-root-destination-is-not-an-ordinary-group
  (t/is (= uuid/zero (get-in (check-delegation (assoc move :parent-id uuid/zero)) [leaf :parent-id]))))

(t/deftest moving-to-a-group-in-another-frame-rewrites-the-frame
  (let [other (th/mk-uuid "other")
        seed  #(cpc/process-changes (prepare % 2 0)
                                    [(add :frame other uuid/zero)
                                     (assoc move :parent-id other :shapes [target])])]
    (t/is (= other (get-in (check-delegation move seed) [leaf :frame-id])))))

(t/deftest moving-a-group-with-descendants-is-not-a-leaf-move
  (t/is (= target (get-in (check-delegation (assoc move :shapes [source])) [source :parent-id]))))

(t/deftest reordering-within-the-parent-is-not-a-transfer
  (t/is (= leaf (first (get-in (check-delegation (assoc move :parent-id source :index 0))
                               [source :shapes])))))

(t/deftest a-token-reset-is-an-additional-write
  (let [objects (check-delegation move #(#'it/with-tokens (prepare % 2 0)))]
    (t/is (= {} (get-in objects [leaf :token-values])))))

(t/deftest a-destination-with-media-needs-ordinary-validation
  (let [image (#'eq/create-image (#'eq/create-profile))
        fill  (assoc (#'eq/fill image) :id target)]
    (check-delegation move #(cpc/process-changes (prepare % 2 0) [fill]))))

(defn- with-copy
  [data]
  (let [file (with-meta {:id (:id data) :data (prepare data 2 0)} {:current-page-id page})]
    (:data (tho/add-simple-component-with-copy file :component :main :child :copy))))

(t/deftest a-copy-parent-blocks-the-move
  (let [[params proof] (setup with-copy move)
        params         (assoc-in params [:commits 0 :changes 0 :parent-id] (thi/id :copy))
        outcome        (#'it/attempt params proof :mode :both)]
    (#'it/check-full outcome)
    (t/is (= source (get-in (#'eq/get-state (:id params))
                            [:stored :data :pages-index page :objects leaf :parent-id])))))

(t/deftest an-ordinary-transfer-on-a-page-with-copies-cannot-use-the-relation-proof
  (t/is (= target (get-in (check-delegation move with-copy) [leaf :parent-id]))))

(t/deftest deleting-a-main-child-keeps-the-ordinary-non-head-reference-behavior
  (let [[params proof] (setup with-copy move)
        params         (#'it/with-changes params [{:type :del-obj :page-id page :id (thi/id :child)}])
        outcome        (#'it/attempt params proof :mode :both)
        objects        (get-in (#'eq/get-state (:id params)) (into [:stored :data] objects-path))
        copy-child     (first (get-in objects [(thi/id :copy) :shapes]))]
    (#'it/check-full outcome)
    (t/is (= 2 (get-in outcome [:result :saved-revn])))
    (t/is (not (contains? objects (thi/id :child))))
    (t/is (nil? (get-in objects [copy-child :component-file])))
    (t/is (= (thi/id :child) (get-in objects [copy-child :shape-ref])))))

(t/deftest deleting-a-main-with-an-incoming-copy-head-reference-still-fails
  (let [[params proof] (setup with-copy move)
        params         (#'it/with-changes params [{:type :del-obj :page-id page :id (thi/id :main)}])
        outcome        (#'it/attempt params proof :mode :both)]
    (t/is (some #{:index} (:events outcome)))
    (t/is (some #(= :ref-shape-not-found (:code %)) (get-in outcome [:result :rejected :error :details])))
    (t/is (empty? (get-in outcome [:result :written])))))

(defn- check-altered
  [alter]
  (let [[params proof] (setup #(prepare % 2 0) move)
        apply-redo     @#'save/apply-redo-changes
        altered        (fn [cfg file changes]
                         (update-in (apply-redo cfg file changes) (into [:data] objects-path) alter))
        outcome        (#'it/attempt params proof :mode :both :bindings {#'save/apply-redo-changes altered})]
    (t/is (some #{:index} (:events outcome)))
    (t/is (nil? (:proof outcome)))
    outcome))

(t/deftest duplicated-insertion-keeps-the-ordinary-diagnostic
  (let [outcome (check-altered #(update-in % [target :shapes] conj leaf))]
    (t/is (some #(= :duplicated-children (:code %)) (get-in outcome [:result :rejected :error :details])))))

(t/deftest a-missing-backlink-cannot-pass-as-a-move
  (let [outcome (check-altered #(assoc-in % [leaf :parent-id] source))]
    (t/is (some #(= :invalid-parent (:code %)) (get-in outcome [:result :rejected :error :details])))))

(t/deftest a-wrong-internal-id-on-the-moved-leaf-needs-ordinary-validation
  (let [outcome (check-altered #(assoc-in % [leaf :id] (th/mk-uuid "wrong")))]
    (t/is (some #(= :child-not-in-parent (:code %)) (get-in outcome [:result :rejected :error :details])))))

(t/deftest removing-the-insertion-still-reports-an-orphan
  (let [outcome (check-altered #(update-in % [target :shapes] pop))]
    (t/is (some #(= :child-not-in-parent (:code %)) (get-in outcome [:result :rejected :error :details])))))

(t/deftest changing-an-untouched-sibling-is-not-a-move
  (#'it/check-full (check-altered #(assoc-in % [(uuid/custom 12 0) :name] "Unexpected"))))

(t/deftest changing-the-order-of-the-remaining-children-is-not-a-move
  (#'it/check-full (check-altered #(update-in % [source :shapes] (comp vec reverse)))))

(t/deftest a-valid-insertion-at-an-unrequested-index-is-not-the-same-effect
  (#'it/check-full (check-altered #(update-in % [target :shapes] (fn [ids] (into [leaf] (pop ids)))))))

(t/deftest a-move-needs-current-evidence
  (let [[params proof] (setup #(prepare % 2 0) move)
        outcome        (#'it/attempt params (assoc proof :rules :incremental-leaf-v2) :mode :both)]
    (#'it/check-full outcome)
    (t/is (= :stale (:path outcome)))))

(t/deftest a-first-move-can-certify-the-return-trip
  (let [[params] (setup #(prepare % 2 0) move)
        first    (#'it/attempt params nil :mode :both)
        back     (assoc params :revn 2 :commits [(th/editor-commit [(assoc move :parent-id source)] 2)])
        second   (#'it/attempt back (:proof first) :mode :both)]
    (#'it/check-full first)
    (t/is (= :new (:path first)))
    (t/is (= :both (:path second)))
    (t/is (= 3 (get-in second [:proof :revn])))))

(t/deftest the-history-comparison-pairs-move-payloads-by-id-not-query-order
  (let [[params proof] (setup #(prepare % 2 0) move)
        outcome        (#'it/attempt params proof :mode :both)
        query          th/db-query
        opposite-order (fn [table & args]
                         (let [rows (sort-by :id (apply query table args))]
                           (if (= :file-data table) (reverse rows) rows)))
        history        (with-redefs [th/db-query opposite-order]
                         (#'eq/get-history (:id params)))]
    (t/is (= :both (:path outcome)))
    (t/is (= [1 2] (mapv :revn history)))
    (t/is (= [move] (get-in history [1 :payload :commits 0 :redo-changes])))))

(t/deftest a-closed-parent-cycle-stops-at-the-selector
  ;; Do not send a child cycle through the recursive processor or control.
  (let [objects {source {:id source :type :group :parent-id target :frame-id frame :shapes [target]}
                 target {:id target :type :group :parent-id source :frame-id frame :shapes [source]}}]
    (t/is (not (#'incv/ordinary-path? objects source)))))

(t/deftest too-many-ancestors-delegate
  (check-delegation move #(prepare % 1 64)))

(t/deftest an-oversized-child-list-cannot-certify-an-insertion
  (let [ids (mapv #(uuid/custom 12 %) (range 4096))]
    (t/is (not (#'incv/insertion? ids (conj ids leaf) leaf 4096)))))

(defn- check-work
  [width depth]
  (let [[params proof] (setup #(prepare % width depth) move)
        reads          (volatile! 0)
        decoded        (volatile! [])
        decode         transit/decode-str
        record         (fn [s & [opts]]
                         (let [value (decode s opts)]
                           (when (cts/shape? value) (vswap! decoded conj (:id value)))
                           value))
        inspect        (fn [ids i] (vswap! reads inc) (nth ids i))
        outcome        (with-redefs [transit/decode-str record incv/get-child-id inspect]
                         (#'it/attempt params proof :mode :both))]
    (t/is (= :both (:path outcome)))
    (t/is (true? (get-in outcome [:proof :ordinary-page])))
    (t/is (= (into #{uuid/zero frame source target leaf} (map #(uuid/custom 10 %) (range depth)))
             (set @decoded)))
    ;; The four parent lists plus two walks through the common ancestors.
    (t/is (= (+ (* 4 width) 2 (* 2 (+ 4 depth))) @reads))
    (t/is (= (+ 5 depth) (count @decoded)))
    (count @decoded)))

(t/deftest wider-parents-cost-more-id-inspections-but-no-sibling-decodes
  (t/is (= (check-work 128 0) (check-work 256 0))))

(t/deftest a-deep-move-only-opens-the-ancestry-and-the-three-edited-shapes
  (check-work 2 32))
