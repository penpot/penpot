;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files-change-properties-test
  (:require
   [app.common.files.change-patches :as patches]
   [app.common.files.changes :as changes]
   [app.common.files.migrations :as migrations]
   [app.common.files.revision-replay :as replay]
   [app.common.files.tokens :as ft]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.types.stroke :as stroke]
   [app.common.types.tokens-lib :as tokens]
   [app.common.uuid :as uuid]
   [clojure.test :as t]
   [clojure.test.check.generators :as gen]
   [common-tests.helpers.change-generators :as cg]))

(t/use-fixtures :each thi/test-fixture)

(defn- apply-edits
  [file edits]
  (thf/apply-changes file {:redo-changes (mapv cg/change edits)}))

(defn- resolve-edits
  [file edits]
  (replay/derive-resolved file (apply-edits file edits)))

(t/deftest exact-replay-of-three-edits
  (let [file (cg/make-file)]
    (cg/check cg/edits
              (fn [edits]
                (let [expected (reduce cg/expected-edit file edits)
                      items    (resolve-edits file edits)]
                  (= expected (changes/process-file-changes file items :exact)))))))

(t/deftest resolved-values-are-independent-of-the-replay-clock
  (let [file (cg/make-file)]
    (cg/check cg/timestamp
              (fn [ms]
                (let [{:keys [base expected items]} (cg/transit-case file ms)]
                  (with-redefs [ct/now (constantly (ct/inst (+ ms 90000)))]
                    (and (= items (replay/derive-resolved base expected))
                         (= (cg/logical-value expected)
                            (cg/logical-value (changes/process-file-changes base items :exact))))))))))

(t/deftest repeated-assignments-and-resolved-edits-are-idempotent
  (let [file (cg/make-file)]
    (cg/check cg/edits
              (fn [edits]
                (let [after (apply-edits file edits)
                      items (replay/derive-resolved file after)
                      once  (changes/process-file-changes file items :exact)]
                  (= after once
                     (changes/process-file-changes once items :exact)
                     (changes/process-file-changes once (mapv cg/change edits))))))))

(t/deftest independent-token-keys-commute
  (let [file (cg/make-file)]
    (cg/check cg/independent-assignments
              (fn [[left right]]
                (let [items (resolve-edits file [right])]
                  (= (reduce cg/expected-edit file [left right])
                     (changes/process-file-changes (apply-edits file [left]) items)
                     (apply-edits (changes/process-file-changes file items) [left])))))))

(t/deftest resolved-rename-preserves-concurrent-assignments
  (let [file (cg/make-file)]
    (cg/check cg/token-name
              (fn [value]
                (let [rename [:name "Renamed"]
                      peer   (apply-edits file [[:fill value] [:r1 "Radius"]])
                      items  (resolve-edits file [rename])]
                  (= (cg/expected-edit peer rename)
                     (changes/process-file-changes peer items)))))))

(t/deftest deletion-requires-explicit-creation-before-modification
  (let [file    (cg/make-file)
        removal {:type :del-obj :id (thi/id :rect) :page-id (thi/id :page)}
        removed (thf/apply-changes file {:redo-changes [removal]})
        create  (replay/derive-resolved removed file)
        delete  (replay/derive-resolved file removed)]
    (cg/check cg/token-name
              (fn [name]
                (let [edit   [:name name]
                      modify (resolve-edits file [edit])]
                  (and (= removed
                          (changes/process-file-changes removed modify)
                          (changes/process-file-changes (apply-edits file [edit]) delete))
                       (= (cg/expected-edit file edit)
                          (changes/process-file-changes removed (into create modify) :exact))))))))

(t/deftest selective-undo-preserves-a-peer-assignment
  (let [file (cg/make-file)]
    (cg/check cg/independent-assignments
              (fn [[local peer]]
                (let [undo (cg/edit :rect {:type :patch-applied-tokens :remove [(first local)]
                                           :restore-touched #{}})]
                  (and (changes/valid-editor-change? undo)
                       (= (cg/expected-edit file peer)
                          (changes/process-file-changes file [(cg/change local)
                                                              (cg/change peer) undo]))))))))

(t/deftest same-key-writes-follow-confirmed-order
  (let [file (cg/make-file)]
    (cg/check (gen/tuple (gen/elements [:fill :r1 :stroke-width-top]) cg/token-name)
              (fn [[k name]]
                (let [a [k "First"]
                      b [k name]
                      x (resolve-edits file [a])
                      y (resolve-edits file [b])]
                  (and (= (cg/expected-edit file b) (changes/process-file-changes file (into x y)))
                       (= (cg/expected-edit file a) (changes/process-file-changes file (into y x)))))))))

(t/deftest typography-exclusion-follows-confirmed-order
  (let [file (-> (cg/make-file)
                 (ths/add-sample-shape :text :type :text)
                 (thf/validate-file!))]
    (cg/check (gen/tuple (gen/elements [:font-size :font-family :font-weight]) cg/token-name)
              (fn [[k name]]
                (let [atomic   (cg/edit :text (cg/assign-token k name))
                      compound (cg/edit :text (cg/assign-token :typography "Heading"))
                      path     (conj (cg/shape-path :text) :applied-tokens)]
                  (and (= {k name} (get-in (changes/process-file-changes file [compound atomic]) path))
                       (= {:typography "Heading"} (get-in (changes/process-file-changes file [atomic compound]) path))))))))

(defn- tree-file
  []
  (with-redefs [uuid/next thi/next-uuid]
    (-> (cg/make-file)
        (ths/add-sample-shape :left :type :frame)
        (ths/add-sample-shape :right :type :frame)
        (ths/add-sample-shape :parent :type :frame)
        (ths/add-sample-shape :a :parent-label :parent)
        (ths/add-sample-shape :b :parent-label :parent)
        (ths/add-sample-shape :c :parent-label :parent)
        (thf/validate-file!))))

(defn- replay-confirmed
  "Each structural change must be derived from its own confirmed base."
  [file first-change last-change]
  (let [base  (thf/apply-changes file {:redo-changes [first-change]})
        after (thf/apply-changes base {:redo-changes [last-change]})]
    (-> file
        (changes/process-file-changes (replay/derive-resolved file base) :exact)
        (changes/process-file-changes (replay/derive-resolved base after) :exact)
        (thf/validate-file!))))

(defn- move-ancestor
  [label]
  {:type :mov-objects :page-id (thi/id :page)
   :parent-id (thi/id label) :shapes [(thi/id :parent)]})

(t/deftest moving-an-ancestor-updates-both-parents
  (let [file (tree-file)]
    (cg/check (gen/shuffle [:left :right])
              (fn [[from to]]
                (let [result (replay-confirmed file (move-ancestor from) (move-ancestor to))]
                  (and (= (thi/id to) (:parent-id (ths/get-shape result :parent)))
                       (= [(thi/id :parent)] (:shapes (ths/get-shape result to)))
                       (empty? (:shapes (ths/get-shape result from)))
                       (= (thi/id :parent) (:frame-id (ths/get-shape result :a)))))))))

(defn- revision-error
  [file items]
  (try
    (changes/process-file-changes file items :exact)
    nil
    (catch #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core.ExceptionInfo) e
      (:code (ex-data e)))))

(t/deftest exact-move-rejects-a-different-source-parent
  (let [base  (tree-file)
        left  (thf/apply-changes base {:redo-changes [(move-ancestor :left)]})
        right (thf/apply-changes base {:redo-changes [(move-ancestor :right)]})
        items (-> (replay/derive-resolved base right) transit/encode-str transit/decode-str)]
    (t/is (= :invalid-revision (revision-error left items)))
    (t/is (= right (changes/process-file-changes base items :exact)))
    (t/is (= right (changes/process-file-changes right items :exact)))))

(t/deftest exact-move-does-not-load-another-page
  (let [base     (tree-file)
        right    (thf/apply-changes base {:redo-changes [(move-ancestor :right)]})
        items    (replay/derive-resolved base right)
        other-id (uuid/next)
        fail     #(throw (ex-info "unexpected page read" {:page-id other-id}))
        unloaded #?(:clj (reify clojure.lang.ILookup
                           (valAt [_ _] (fail))
                           (valAt [_ _ _] (fail)))
                    :cljs (reify ILookup
                            (-lookup [_ _] (fail))
                            (-lookup [_ _ _] (fail))))
        file     (-> base
                     (update-in [:data :pages] conj other-id)
                     (assoc-in [:data :pages-index other-id] unloaded))
        result   (changes/process-file-changes file items :exact)]
    (t/is (= (thf/current-page right) (thf/current-page result)))
    (t/is (identical? unloaded (get-in result [:data :pages-index other-id])))))

(t/deftest exact-move-requires-both-ends-before-the-next-editor-batch
  (let [base    (tree-file)
        right   (thf/apply-changes base {:redo-changes [(move-ancestor :right)]})
        items   (replay/derive-resolved base right)
        partial (filterv #(not= (thi/id :right) (:id %)) items)]
    (t/is (= :invalid-revision (revision-error base partial)))
    (t/is (= :invalid-revision (revision-error base (conj partial (move-ancestor :right)))))))

(t/deftest exact-reorder-cannot-drop-an-unexpected-child
  (let [base    (tree-file)
        reorder {:type :reorder-children :page-id (thi/id :page)
                 :parent-id (thi/id :parent) :shapes (mapv thi/id [:b :c :a])}
        after   (thf/apply-changes base {:redo-changes [reorder]})
        peer    (ths/add-sample-shape base :extra :parent-label :parent)]
    (t/is (= :invalid-revision (revision-error peer (replay/derive-resolved base after))))))

(t/deftest exact-replay-checks-parent-only-repairs-without-validating-unrelated-links
  (let [file     (tree-file)
        children (conj (cg/shape-path :parent) :shapes)
        missing  (uuid/next)
        before   (assoc-in file children [(thi/id :a) (thi/id :b) missing])
        repaired (update before :data migrations/migrate-data "0032-fix-children-not-in-parent")
        items    (replay/derive-resolved before repaired)
        cleaned  (update repaired :data migrations/migrate-data "0035-fix-dangling-children")]
    (t/is (= [(thi/id :parent)] (mapv :id items)))
    (t/is (= repaired (changes/process-file-changes before items :exact)))
    (t/is (= repaired (changes/process-file-changes repaired items :exact)))
    (t/is (= cleaned (changes/process-file-changes repaired (replay/derive-resolved repaired cleaned) :exact)))))

(t/deftest exact-replay-rejects-a-parent-only-repair-after-the-child-moved
  (let [file     (tree-file)
        before   (assoc-in file (conj (cg/shape-path :parent) :shapes) [(thi/id :a) (thi/id :b)])
        repaired (update before :data migrations/migrate-data "0032-fix-children-not-in-parent")
        move     {:type :mov-objects :page-id (thi/id :page)
                  :parent-id (thi/id :left) :shapes [(thi/id :c)]}
        peer     (thf/apply-changes file {:redo-changes [move]})]
    (t/is (= :invalid-revision (revision-error peer (replay/derive-resolved before repaired))))))

(t/deftest exact-replay-rejects-a-duplicate-child-but-allows-cleanup
  (let [file      (tree-file)
        duplicate (update-in file (conj (cg/shape-path :parent) :shapes) conj (thi/id :a))
        items     (patches/derive-objects {:page-id (thi/id :page)}
                                          (:objects (thf/current-page file))
                                          (:objects (thf/current-page duplicate)))
        repaired  (update duplicate :data migrations/migrate-data "0033-normalize-main-instance-names-v2")]
    (t/is (= :invalid-revision (revision-error file items)))
    (t/is (= file (changes/process-file-changes duplicate (replay/derive-resolved duplicate repaired) :exact)))))

(t/deftest exact-replay-preserves-the-external-parent-of-a-deleted-component
  (let [base   (-> (tree-file)
                   (thc/make-component :component :parent)
                   (thf/validate-file!))
        remove [{:type :del-component :id (thi/id :component)}
                {:type :del-obj :page-id (thi/id :page) :id (thi/id :parent)}]
        after  (thf/apply-changes base {:redo-changes remove})
        items  (replay/derive-resolved base after)]
    (t/is (= after (changes/process-file-changes base items :exact)))
    (t/is (= after (changes/process-file-changes after items :exact)))))

(t/deftest competing-reorders-install-the-last-complete-order
  (let [file    (tree-file)
        reorder (fn [ids]
                  {:type :reorder-children :page-id (thi/id :page)
                   :parent-id (thi/id :parent) :shapes ids})]
    (cg/check (gen/shuffle [:a :b :c])
              (fn [labels]
                (let [order  (mapv thi/id labels)
                      result (replay-confirmed file (reorder (vec (reverse order))) (reorder order))]
                  (= order (:shapes (ths/get-shape result :parent))))))))

(t/deftest concrete-stroke-widths-conflict-as-a-single-vector
  (let [file   (cg/make-file)
        top    [(stroke/set-width-to-single-side stroke/default-stroke :stroke-width-top 8)]
        left   [(stroke/set-width-to-single-side stroke/default-stroke :stroke-width-left 5)]
        change #(cg/edit :rect {:type :set :attr :strokes :val %})
        result (replay-confirmed file (change top) (change left))]
    (t/is (= left (:strokes (ths/get-shape result :rect))))))

(t/deftest stroke-repair-preserves-peer-rename-and-side-override
  (let [file   (cg/make-file)
        path   (cg/shape-path :rect)
        before (assoc-in file (conj path :applied-tokens) {:stroke-width "Old" :stroke-width-top "Custom"})
        after  (update before :data migrations/migrate-data "0031-migrate-stroke-width-token-attr")
        id     (thi/id :rect)
        items  (patches/derive-objects {:page-id (thi/id :page)}
                                       {id (get-in before path)} {id (get-in after path)})
        peers  [(cg/change [:name "Peer"]) (cg/change [:fill "Paint"])]
        result (changes/process-file-changes before (into peers items))]
    (t/is (= "Peer" (get-in result (conj path :name))))
    (t/is (= {:fill "Paint" :stroke-width-top "Custom" :stroke-width-bottom "Old"
              :stroke-width-left "Old" :stroke-width-right "Old"}
             (get-in result (conj path :applied-tokens))))))

(t/deftest transit-preserves-the-complete-logical-result
  (let [file (cg/make-file)]
    (cg/check cg/timestamp
              (fn [ms]
                (let [{:keys [base items expected]} (cg/transit-case file ms)
                      [base items]                  (-> [base items] transit/encode-str transit/decode-str)
                      result                        (changes/process-file-changes base items :exact)]
                  (= (cg/logical-value expected) (cg/logical-value result)))))))

(defn- active-paint
  [{:keys [data]}]
  (get (ft/get-tokens-in-active-sets (:tokens-status data) (:tokens-lib data)) "Paint"))

(t/deftest jvm-transit-preserves-token-precedence-dates-and-migration-order
  (let [{:keys [base items expected]} (cg/read-jvm-fixture)
        result                        (changes/process-file-changes base items :exact)]
    (t/is (vector? items))
    (t/is (= (cg/logical-value expected) (cg/logical-value result)))
    (t/is (= [] (replay/derive-resolved expected result)))
    (t/is (= (:migrations base) (:migrations result)))
    (t/is (= (reverse (:migrations base)) (seq (:migrations result))))
    (t/is (= ["Dark" "Light"] (tokens/get-set-names (get-in result [:data :tokens-lib]))))
    (t/is (= "#000000" (:value (active-paint base))))
    (t/is (= "#ffffff" (:value (active-paint result))))
    (t/is (= 1730000000124 (inst-ms (:modified-at (active-paint base)))))
    (t/is (= 1730000000123 (inst-ms (:modified-at (active-paint result)))))))

(t/deftest transit-preserves-both-activation-statuses-by-value
  (let [{:keys [base]} (cg/read-jvm-fixture)
        own            {:type :set-own-tokens-status :set-ids #{(uuid/custom 10)} :theme-ids #{}}
        file           (thf/apply-changes base {:redo-changes [own]})
        decoded        (-> file transit/encode-str transit/decode-str)
        changed        (thf/apply-changes decoded {:redo-changes [(assoc own :set-ids #{})]})
        items          (replay/derive-resolved file changed)]
    (t/is (= [] (replay/derive-resolved file decoded)))
    (t/is (= [[:own-tokens-status]] (mapv (comp vec keys :set) items)))
    (t/is (= (cg/logical-value changed)
             (cg/logical-value (changes/process-file-changes file items :exact))))))

(t/deftest exact-theme-replay-uses-only-values-from-the-v2-writer
  ;; Captured from rpc-file-catch-up-test/theme-creation-preserves-generated-and-supplied-external-ids.
  ;; Only the base and the independent PostgreSQL read are narrowed to token fields.
  (let [{:keys [base items expected]} (cg/read-jvm-fixture "common_tests/helpers/token-edit-v2.transit")
        unexpected (fn [] (throw (ex-info "Unexpected value generation during replay" {})))
        result     (with-redefs [ct/now unexpected uuid/next unexpected]
                     (changes/process-file-changes base items :exact))
        lib        (get-in result [:data :tokens-lib])]
    (t/is (= (cg/logical-value expected) (cg/logical-value result)))
    (t/is (= ["Brand" "Other"] (tokens/get-set-names lib)))
    (t/is (= ["Light" "Dark"] (mapv :name (tokens/get-themes-no-hidden lib))))
    (t/is (= ["6316048d-d84a-8081-8009-16270f83c103" "external"]
             (mapv :external-id (tokens/get-themes-no-hidden lib))))))

(t/deftest transit-requirement-covers-the-whole-row
  (let [file     (cg/make-file)
        rename   {:type :set :attr :name :val "New"}
        legacy   (cg/edit :rect rename {:type :assign :value {:applied-tokens {:fill "Old"}}}
                          {:type :set-token-values :values {:r1 5}})
        nested   (cg/edit :rect rename (cg/assign-token :fill "New"))
        resolved (resolve-edits file [[:name "New"]])]
    (t/is (false? (changes/requires-transit? [])))
    (t/is (false? (changes/requires-transit? [legacy])))
    (t/is (true? (changes/requires-transit? [legacy nested legacy])))
    (t/is (true? (changes/requires-transit? (into [legacy] resolved))))
    (t/is (true? (changes/requires-transit? (into [nested legacy] resolved))))))
