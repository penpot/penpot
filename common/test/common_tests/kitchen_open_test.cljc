;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.kitchen-open-test
  (:require
   [app.common.kitchen.open :as open]
   [app.common.kitchen.runtime :as runtime]
   [app.common.schema :as sm]
   [clojure.test :as t]))

(def ^:private contributions
  [{:experiment :notes
    :data {:shape-attrs {:exp.notes/note {:schema :string :sync-group :exp.notes/note-group}
                         :exp.notes/color {:schema :string}
                         :exp.notes/pin {:schema :any :geometry true}
                         :exp.other/stolen {:schema :string}
                         :name {:schema :string :sync-group :hijacked}}
           :fill-attrs {:exp.notes/faded {:schema :boolean :fill-bit 2}
                        :exp.notes/plain {:schema :string}
                        :exp.other/stolen {:schema :any :fill-bit 3}}
           :text-attrs {:exp.notes/role {:level :span :kind :style :schema :string}
                        :exp.notes/reading {:level :span :kind :content :schema :string}
                        :exp.notes/direction {:level :paragraph :kind :style :schema :string}}
           :change-types {:exp.notes/add-note
                          {:schema [:map [:type [:= :exp.notes/add-note]] [:text :string]]
                           :process (fn [data {:keys [text]}]
                                      (update data :exp.notes/notes (fnil conj []) text))}}
           :shape-types {:exp.notes/sticker {:schema [:map [:exp.notes/corners :int]]}
                         :exp.other/stolen {:schema :any}}
           :file-attrs {:exp.notes/settings {:schema [:map [:mode :keyword]]}
                        :exp.other/stolen {:schema :any}}
           :asset-types {:exp.notes/styles {:schema [:map-of :uuid :any]
                                            :ref :exp.notes/style
                                            :sync (fn [shape _] shape)}}}}
   {:experiment :bookmarks
    :data {:change-types {:exp.bookmarks/clear
                          {:schema [:map [:type [:= :exp.bookmarks/clear]]]
                           :process (fn [data _] (dissoc data :exp.bookmarks/list))}}}}])

(def ^:private core-schema
  [:multi {:dispatch :type}
   [:add-obj [:map [:type [:= :add-obj]]]]])

;; ---- Contributions

(t/deftest contributions-drop-keys-outside-the-experiment-namespace
  (t/is (= #{:exp.notes/note :exp.notes/color :exp.notes/pin}
           (set (keys (open/get-shape-attrs (open/get-contributions contributions)))))))

(t/deftest file-attrs-are-the-experiments-own-with-their-asset-types
  (t/is (= {:exp.notes/settings {:schema [:map [:mode :keyword]]}
            :exp.notes/styles {:schema [:map-of :uuid :any]}}
           (open/get-file-attrs (open/get-contributions contributions)))))

(t/deftest core-ships-no-contributions
  (t/is (= [] (open/get-contributions))))

;; ---- Fill attributes

(def ^:private core-fill-schema
  [:map {:closed true}
   [:fill-color {:optional true} :string]])

;; Scenario: an experiment adds a fill attribute, and so does a key
;; outside its namespace.
;; Proves: core's closed fill schema accepts the experiment's attribute
;; only, and a fill without it stays valid.
(t/deftest fill-schema-gains-the-experiment-fill-attributes
  (let [schema (open/extend-fill-schema core-fill-schema (open/get-contributions contributions))]
    (t/is (sm/validate schema {:fill-color "#fff" :exp.notes/faded true}))
    (t/is (sm/validate schema {:fill-color "#fff"}))
    (t/is (not (sm/validate schema {:fill-color "#fff" :exp.notes/faded "yes"})))
    (t/is (not (sm/validate schema {:fill-color "#fff" :exp.other/stolen 1})))))

(defn- core-assoc-shape-fill
  [shape position fill]
  (assoc-in shape [:fills position] fill))

;; Scenario: a new color replaces a fill that carries an experiment's
;; fill attribute.
;; Proves: the new fill keeps the attribute, and nothing else of the
;; old fill.
(t/deftest a-replaced-fill-keeps-the-experiment-fill-attributes
  (let [assoc-fill (open/extend-assoc-shape-fill core-assoc-shape-fill
                                                 (open/get-contributions contributions))
        shape      {:fills [{:fill-color "#000" :fill-opacity 0.5 :exp.notes/faded true}]}]
    (t/is (= {:fills [{:fill-color "#fff" :exp.notes/faded true}]}
             (assoc-fill shape 0 {:fill-color "#fff"})))))

;; Scenario: a fill is added at a position past the last one.
;; Proves: there is nothing to keep, and the fill goes in as core puts it.
(t/deftest a-new-fill-keeps-nothing
  (let [assoc-fill (open/extend-assoc-shape-fill core-assoc-shape-fill
                                                 (open/get-contributions contributions))]
    (t/is (= {:fills [{:fill-color "#fff"}]}
             (assoc-fill {:fills []} 0 {:fill-color "#fff"})))))

;; Scenario: no experiment adds fill attributes.
;; Proves: core's function is used as it is.
(t/deftest assoc-shape-fill-stays-core-without-fill-attributes
  (t/is (identical? core-assoc-shape-fill
                    (open/extend-assoc-shape-fill core-assoc-shape-fill []))))

;; Scenario: experiments add fill attributes with and without a bit,
;; one of them taking a bit another already holds, and one out of range.
;; Proves: each valid bit goes to the first in registry order; the rest
;; are left out.
(t/deftest fill-flag-attrs-gain-the-attributes-with-a-bit
  (let [contributions (into contributions
                            [{:experiment :late
                              :data {:fill-attrs {:exp.late/taken {:schema :boolean :fill-bit 2}
                                                  :exp.late/wide {:schema :boolean :fill-bit 8}
                                                  :exp.late/free {:schema :boolean :fill-bit 5}}}}])]
    (t/is (= {:exp.notes/faded 2 :exp.late/free 5}
             (open/extend-fill-flag-attrs {} (open/get-contributions contributions))))))

;; ---- Change types

(t/deftest change-schema-accepts-experiment-change-types
  (let [schema (open/extend-change-schema core-schema (open/get-contributions contributions))]
    (t/is (sm/validate schema {:type :add-obj}))
    (t/is (sm/validate schema {:type :exp.notes/add-note :text "hi"}))
    (t/is (sm/validate schema {:type :exp.bookmarks/clear}))
    (t/is (not (sm/validate schema {:type :exp.notes/add-note})))
    (t/is (not (sm/validate schema {:type :exp.unknown/change})))))

(t/deftest shape-types-gain-the-experiment-types
  (t/is (= #{:rect :exp.notes/sticker}
           (open/extend-shape-types #{:rect} (open/get-contributions contributions)))))

(def ^:private core-shape-schema
  [:multi {:dispatch :type}
   [:rect [:map [:type [:= :rect]]]]])

(t/deftest shape-schema-gains-a-branch-per-experiment-type
  (let [schema (open/extend-shape-schema core-shape-schema
                                         [[:map [:id :int]]]
                                         (open/get-contributions contributions))]
    (t/is (sm/validate schema {:type :rect}))
    (t/is (sm/validate schema {:type :exp.notes/sticker :id 1 :exp.notes/corners 4}))
    (t/is (not (sm/validate schema {:type :exp.notes/sticker :exp.notes/corners 4})))
    (t/is (not (sm/validate schema {:type :exp.notes/sticker :id 1})))
    (t/is (not (sm/validate schema {:type :exp.other/stolen :id 1})))))

(t/deftest type-attrs-gain-the-experiment-schemas
  (let [attrs (open/extend-type-attrs {:rect [:map [:r1 :int]]}
                                      (open/get-contributions contributions))]
    (t/is (= #{:rect :exp.notes/sticker} (set (keys attrs))))
    (t/is (sm/validate (:exp.notes/sticker attrs) {:exp.notes/corners 4}))))

(t/deftest type-tables-gain-the-rows-experiments-give
  (let [contributions (open/get-contributions
                       [{:experiment :notes
                         :data {:shape-types {:exp.notes/sticker {:editable-attrs #{:x}
                                                                  :read-mode (fn [core] (:rect core))}
                                              :exp.notes/plain {}}}}])]
    (t/is (= {:rect #{:x :r1} :exp.notes/sticker #{:x}}
             (open/extend-type-table {:rect #{:x :r1}} :editable-attrs contributions)))
    (t/is (= {:rect {:fill :shape} :exp.notes/sticker {:fill :shape}}
             (open/extend-type-table {:rect {:fill :shape}} :read-mode contributions)))))

(t/deftest process-change-runs-the-experiment-process
  (t/is (= {:exp.notes/notes ["hi"]}
           (open/process-change {} {:type :exp.notes/add-note :text "hi"}
                                (open/get-contributions contributions)))))

(t/deftest process-change-raises-for-a-type-nobody-adds
  (t/is (thrown? #?(:clj Exception :cljs :default)
                 (open/process-change {} {:type :exp.unknown/change}
                                      (open/get-contributions contributions)))))

;; ---- Marks

(def ^:private marked
  (open/get-contributions (open/get-mark-contributions [{:id :notes} {:id :joins :marker true}])))

(t/deftest a-marker-experiment-has-a-mark-change-type
  (let [schema (open/extend-change-schema core-schema marked)]
    (t/is (sm/validate schema {:type :exp.joins/mark}))
    (t/is (not (sm/validate schema {:type :exp.notes/mark})))))

(t/deftest a-mark-leaves-the-file-data-as-it-is
  (t/is (= {:pages []} (open/process-change {:pages []} {:type :exp.joins/mark} marked))))

;; ---- Sync attributes and tokens

(t/deftest sync-attrs-gain-attributes-with-a-sync-group
  (t/is (= {:name :name-group :exp.notes/note :exp.notes/note-group}
           (open/extend-sync-attrs {:name :name-group} (open/get-contributions contributions)))))

(t/deftest token-kept-attrs-gain-every-experiment-shape-attribute
  (t/is (= #{:name :exp.notes/note :exp.notes/color :exp.notes/pin}
           (open/extend-token-kept-attrs #{:name} (open/get-contributions contributions)))))

;; ---- Text attributes

(t/deftest geometry-attrs-gain-the-geometry-attributes
  (let [contributions (open/get-contributions contributions)]
    (t/is (= #{:selrect :exp.notes/pin} (open/extend-geometry-attrs #{:selrect} contributions)))
    (t/is (= [:x :exp.notes/pin] (open/extend-geometry-attrs [:x] contributions)))))

(t/deftest span-style-attrs-gain-style-attributes-only
  (t/is (= [:font-id :exp.notes/role]
           (open/extend-text-attrs :span [:font-id] (open/get-contributions contributions)))))

(t/deftest paragraph-style-attrs-gain-their-level-only
  (t/is (= [:text-align :exp.notes/direction]
           (open/extend-text-attrs :paragraph [:text-align] (open/get-contributions contributions)))))

(t/deftest root-style-attrs-stay-as-core-without-root-attributes
  (t/is (= [:vertical-align]
           (open/extend-text-attrs :root [:vertical-align] (open/get-contributions contributions)))))

;; ---- Function overrides

(defn- core-greet
  [name]
  (str "hello " name))

(defn- loud-greet
  [{:keys [next variant]} name]
  (str (next name) (if (= :loud variant) "!!" "!")))

(defn- polite-greet
  [{:keys [next]} name]
  (str "dear " (next name)))

(def ^:private greet-overrides
  [[:loud loud-greet]
   [:polite polite-greet]])

(t/deftest call-override-calls-core-with-no-experiment-on
  (binding [runtime/*active* nil]
    (t/is (= "hello ana" (runtime/call-override greet-overrides core-greet ["ana"])))))

(t/deftest call-override-calls-the-active-experiment
  (binding [runtime/*active* {:loud :loud}]
    (t/is (= "hello ana!!" (runtime/call-override greet-overrides core-greet ["ana"])))))

(t/deftest call-override-chains-active-experiments-in-registry-order
  (binding [runtime/*active* {:loud :default :polite :default}]
    (t/is (= "dear hello ana!" (runtime/call-override greet-overrides core-greet ["ana"])))))
