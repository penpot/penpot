;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files-migration-catalog-test
  (:require
   #?(:clj [clojure.java.io :as io])
   #?(:cljs ["node:fs" :as fs])
   [app.common.data :as d]
   [app.common.files.changes :as cpc]
   [app.common.files.comp-processors :as cfcp]
   [app.common.files.migrations :as cfm]
   [app.common.files.revision-replay :as replay]
   [app.common.files.swap-slots :as cfss]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.types.file :as ctf]
   [app.common.types.path :as path]
   [app.common.types.shape :as cts]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [clojure.datafy :refer [datafy]]
   [clojure.string :as str]
   [clojure.test :as t]))

(def ^:private emit-original cfm/emit-migration)

(defmulti ^:private emit-over-wire (fn [_ id] id))

(defmethod emit-over-wire :default
  [data id]
  (let [redo (emit-original data id)]
    (when (contains? cfm/available-migrations id)
      (t/is (every? #{:patch-entry :patch-data} (map :type redo)) id))
    (-> redo transit/encode-str transit/decode-str)))

(defn with-wire-redo
  "Exercise a serialized migration effect without executing its producer twice."
  [run]
  (with-redefs [cfm/emit-migration emit-over-wire]
    (run)))

(t/use-fixtures :each thi/test-fixture with-wire-redo)

(def ^:private implemented-migrations
  (set (keys (methods cfm/emit-migration))))

(t/deftest migration-matrix-matches-the-ordered-registry
  (let [resource "common_tests/file_migration_matrix.md"
        markdown #?(:clj (slurp (io/resource resource))
                    :cljs (.readFileSync fs (str "test/" resource) "utf8"))
        entries  (keep #(re-find #"^\| (\d+) \| `([^`]+)` \|" %)
                       (str/split-lines markdown))
        ids      (mapv #(nth % 2) entries)]
    (t/is (= (mapv str (range 1 (inc (count ids)))) (mapv second entries)))
    (t/is (= (vec cfm/available-migrations) ids))
    (t/is (every? implemented-migrations ids))))

(defn- migrate-with-pending
  [file libraries & pending]
  (-> file
      (assoc :migrations (apply disj cfm/available-migrations pending))
      (cfm/migrate-file libraries)))

(defn- migrate-shape
  [shape migration-id]
  (let [page-id  (uuid/next)
        shape-id (:id shape)
        location [:pages-index page-id :objects shape-id]
        data     (assoc-in {} location shape)]
    (get-in (cfm/migrate-data data migration-id) location)))

(defn- add-shape-at-root
  [file shape]
  (let [page-id (first (get-in file [:data :pages]))]
    (-> file
        (assoc-in [:data :pages-index page-id :objects (:id shape)] shape)
        (update-in [:data :pages-index page-id :objects uuid/zero :shapes] conj (:id shape)))))

(defn- get-test-shape
  [file id]
  (let [page-id (first (get-in file [:data :pages]))]
    (get-in file [:data :pages-index page-id :objects id])))

(def ^:private legacy-path-content
  [{:command :move-to :params {:x 10 :y 20}}
   {:command :line-to :params {:x 110 :y 70}}])

(t/deftest numeric-version-without-registry-repairs-geometry-and-converts-path-content
  (let [shape-id (uuid/next)
        shape    (-> (cts/setup-shape {:id shape-id :name "Historical path" :type :path
                                       :content legacy-path-content})
                     (assoc :content legacy-path-content :points []))
        file     (-> (ctf/make-file {:name "Version 5" :version 5})
                     (add-shape-at-root shape))
        result   (cfm/migrate-file file (delay {}))
        redo     (cfm/get-emitted-changes result)
        payload  (-> {:commits [{:redo-changes (:redo-changes (replay/complete-migration file result redo))}]}
                     transit/encode-str transit/decode-str)
        replayed (with-redefs [cfm/emit-migration (fn [& _] (throw (ex-info "migration ran during replay" {})))
                               replay/derive-changes (fn [& _] (throw (ex-info "unexpected file diff" {})))
                               replay/derive-resolved (fn [& _] (throw (ex-info "unexpected file diff" {})))]
                   (replay/apply-revision file payload))
        shape'   (get-test-shape result shape-id)
        decoded  (-> shape' transit/encode-str transit/decode-str)
        applied  ["legacy-2" "legacy-3" "legacy-5"]]
    (t/is (= applied (vec (cfm/generate-migrations-from-version 5))))
    (t/is (= (into (vec (drop 3 cfm/available-migrations)) applied)
             (vec (:migrations result)))
          "With most steps pending, the applied registry has the pending IDs first")
    (t/is (= (vec (:migrations result)) (vec (::cfm/migrated (meta result))))
          "A file with no registry must report every ID for storage")
    (t/is (= (:data result) (:data replayed)))
    (t/is (= (seq (:migrations result)) (seq (:migrations replayed))))
    (t/is (= cfm/version (:version result)))
    (t/is (contains? (:features result) "fdata/path-data"))
    (t/is (not (contains? (:data result) :libs)))
    (t/is (cts/shape? decoded))
    (t/is (gmt/matrix? (:transform decoded)))
    (t/is (grc/rect? (:selrect decoded)))
    (t/is (= (grc/make-rect 10.0 20.0 100.0 50.0) (:selrect decoded)))
    (t/is (= [(gpt/point 10.0 20.0) (gpt/point 110.0 20.0)
              (gpt/point 110.0 70.0) (gpt/point 10.0 70.0)]
             (:points decoded)))
    (t/is (path/content? (:content decoded)))
    (let [segments (vec (:content decoded))]
      (t/is (= [:move-to :line-to] (mapv :command segments)))
      (t/is (= [[10.0 20.0] [110.0 70.0]]
               (mapv (fn [{:keys [params]}]
                       [(double (:x params)) (double (:y params))])
                     segments))))))

(t/deftest numeric-data-version-with-empty-registry-replaces-missing-matrices
  (let [shape-id (uuid/next)
        shape    (-> (cts/setup-shape {:id shape-id :name "Historical rectangle" :type :rect})
                     (assoc :transform-inverse nil :touched ["fill-group"]))
        file     (-> (ctf/make-file {:name "Version 52" :migrations (d/ordered-set)
                                     :features #{"storage/objects-map"}})
                     (add-shape-at-root shape)
                     (dissoc :version)
                     (assoc-in [:data :version] 52))
        result   (cfm/migrate-file file (delay {}))]
    (t/is (= (gmt/matrix) (:transform-inverse (get-test-shape result shape-id))))
    (t/is (= #{:fill-group} (:touched (get-test-shape result shape-id))))
    (t/is (= cfm/version (:version result)))
    (t/is (not (contains? (:data result) :version)))
    (t/is (contains? (:features result) "fdata/objects-map"))
    (t/is (not (contains? (:features result) "storage/objects-map")))
    (t/is (= (set cfm/available-migrations) (set (::cfm/migrated (meta result)))))))

(t/deftest legacy-25-creates-a-shape-and-rect-from-plain-maps
  (let [shape-id (uuid/next)
        shape    {:id shape-id :type :rect :name "Historical rectangle"
                  :selrect {:x 10 :y 20 :width 30 :height 40}}
        result   (migrate-shape shape "legacy-25")
        decoded  (-> result transit/encode-str transit/decode-str)]
    (t/is (not (cts/shape? shape)))
    (t/is (cts/shape? result))
    (t/is (cts/shape? decoded))
    (t/is (grc/rect? (:selrect decoded)))
    (t/is (= (grc/make-rect 10 20 30 40) (:selrect decoded)))
    (t/is (= (:name shape) (:name decoded)))))

(t/deftest legacy-26-supplies-only-missing-matrices
  (let [shape  {:id (uuid/next) :type :rect :name "Historical rectangle"
                :transform (gmt/matrix 1 0 0 1 9 10)}
        result (migrate-shape shape "legacy-26")]
    (t/is (= (:transform shape) (:transform result)))
    (t/is (gmt/matrix? (:transform-inverse result)))
    (t/is (= (gmt/matrix) (:transform-inverse result)))
    (t/is (= result (migrate-shape result "legacy-26")))))

(t/deftest legacy-shape-records-gain-matrices-after-conversion
  (let [id      (uuid/next)
        shape   (-> (into {} (cts/setup-shape {:id id :type :rect :name "Historical rectangle"
                                               :x 2 :y 4 :width 20 :height 30}))
                    (dissoc :transform :transform-inverse)
                    (update :selrect #(into {} %)))
        file    (add-shape-at-root (ctf/make-file {:name "Old shape data"}) shape)
        records "legacy-25"
        matrix  "legacy-26"
        result  (migrate-with-pending file (delay {}) matrix records)
        shape'  (get-test-shape result id)]
    (t/is (= [records matrix] (vec (::cfm/migrated (meta result)))))
    (t/is (contains? (:features result) "fdata/shape-data-type"))
    (t/is (cts/shape? shape'))
    (t/is (grc/rect? (:selrect shape')))
    (t/is (= (gmt/matrix) (:transform shape')))
    (t/is (= (gmt/matrix) (:transform-inverse shape')))))

(t/deftest legacy-53-also-supplies-missing-matrices
  (let [shape  {:id (uuid/next) :type :rect :name "Historical rectangle"
                :transform-inverse (gmt/matrix 1 0 0 1 -9 -10)}
        result (migrate-shape shape "legacy-53")]
    (t/is (= (:transform-inverse shape) (:transform-inverse result)))
    (t/is (gmt/matrix? (:transform result)))
    (t/is (= (gmt/matrix) (:transform result)))
    (t/is (= result (migrate-shape result "legacy-53")))))

(t/deftest legacy-37-removes-only-top-level-nil-values
  (let [data   {:pages [] :pages-index {} :removed-legacy-field nil nil nil
                :plugin-data {"plugin" {:value nil}}
                :legacy-boolean false}
        redo   (cfm/emit-migration data "legacy-37")
        result (cfm/migrate-data data "legacy-37")]
    (t/is (= [{:type :patch-data :remove-nil #{:removed-legacy-field nil}}]
             (mapv #(update % :remove-nil set) redo)))
    (t/is (= (dissoc data :removed-legacy-field nil) result))
    (t/is (= result (cfm/migrate-data result "legacy-37")))))

(defn- make-shadow
  [color]
  {:id (uuid/next) :style :drop-shadow :offset-x 1 :offset-y 2 :blur 3
   :spread 0 :hidden false :color color})

(t/deftest legacy-67-reverses-shadow-stacking
  (let [shadows [(make-shadow {:color "#112233" :opacity 1})
                 (make-shadow {:color "#445566" :opacity 1})]
        shape   {:id (uuid/next) :type :rect :shadow shadows}
        result  (migrate-shape shape "legacy-67")]
    (t/is (vector? (:shadow result)))
    (t/is (= [(second shadows) (first shadows)] (:shadow result)))
    (t/is (= shape (migrate-shape result "legacy-67"))
          "Running this historical transform twice would undo it")))

(t/deftest partial-registry-skips-recorded-shadow-reversal-and-keeps-withdrawn-id
  (let [frame-id  (uuid/next)
        child-id  (uuid/next)
        old-id    "0033-normalize-main-instance-names"
        new-id    "0033-normalize-main-instance-names-v3"
        shadows   [(make-shadow {:color "#112233" :opacity 1})
                   (make-shadow {:color "#445566" :opacity 1})]
        parent    (cts/setup-shape {:id frame-id :type :frame :name "Board"
                                    :shapes [(str child-id) nil]})
        child     (cts/setup-shape {:id child-id :type :rect :name "Rectangle"
                                    :parent-id frame-id :frame-id frame-id :shadow shadows})
        page-id   (uuid/next)
        file      (-> (ctf/make-file {:name "Partially migrated" :migrations
                                      (conj (disj cfm/available-migrations new-id) old-id)}
                                     :page-id page-id)
                      (add-shape-at-root parent)
                      (assoc-in [:data :pages-index page-id :objects child-id] child))
        result    (cfm/migrate-file file (delay {}))
        result'   (cfm/migrate-file result (delay {}))]
    (t/is (= [new-id] (vec (::cfm/migrated (meta result)))))
    (t/is (= (conj (vec (:migrations file)) new-id) (vec (:migrations result))))
    (t/is (= [child-id] (:shapes (get-test-shape result frame-id))))
    (t/is (= shadows (:shadow (get-test-shape result child-id))))
    (t/is (not (cfm/migrated? result')))
    (t/is (= (:data result) (:data result')))))

(t/deftest missing-children-are-appended-before-string-ids-are-deduplicated
  (let [frame-id (uuid/next)
        first-id (uuid/next)
        added-id (uuid/next)
        page-id  (uuid/next)
        frame    (cts/setup-shape {:id frame-id :type :frame :name "Board"
                                   :shapes [(str first-id) nil (uuid/next)]})
        child    (fn [id] (cts/setup-shape {:id id :type :rect :name "Rectangle"
                                            :parent-id frame-id :frame-id frame-id}))
        file     (-> (ctf/make-file {:name "Damaged children"} :page-id page-id)
                     (add-shape-at-root frame)
                     (assoc-in [:data :pages-index page-id :objects first-id] (child first-id))
                     (assoc-in [:data :pages-index page-id :objects added-id] (child added-id)))
        append   "0032-fix-children-not-in-parent"
        coerce   "0033-normalize-main-instance-names-v3"
        clear    "0035-fix-dangling-children"
        result   (migrate-with-pending file (delay {}) clear coerce append)
        data'    (cfm/migrate-data (:data file) append)
        shapes'  (get-in data' [:pages-index page-id :objects frame-id :shapes])]
    (t/is (= #{first-id added-id} (set (drop 3 shapes'))))
    (t/is (= (subvec shapes' 0 3) (:shapes frame)))
    (t/is (= [append coerce clear] (vec (::cfm/migrated (meta result)))))
    (t/is (= [first-id added-id] (:shapes (get-test-shape result frame-id))))
    (t/is (= (child first-id) (get-test-shape result first-id)))
    (t/is (= (child added-id) (get-test-shape result added-id)))))

(t/deftest files-with-the-child-coercion-recorded-still-drop-dangling-and-nil-keys
  (let [frame-id (uuid/next)
        page-id  (uuid/next)
        frame    (cts/setup-shape {:id frame-id :type :frame :name "Board"
                                   :shapes [(uuid/next)]})
        file     (-> (ctf/make-file {:name "Damaged objects"} :page-id page-id)
                     (add-shape-at-root frame)
                     (assoc-in [:data :pages-index page-id :objects nil] {:name "Missing ID"}))
        dangling "0035-fix-dangling-children"
        nil-key  "0036-clear-nil-keys-in-objects"
        result   (migrate-with-pending file (delay {}) nil-key dangling)]
    (t/is (= [dangling nil-key] (vec (::cfm/migrated (meta result)))))
    (t/is (= [] (:shapes (get-test-shape result frame-id))))
    (t/is (not (contains? (get-in result [:data :pages-index page-id :objects]) nil)))))

(t/deftest repairs-dangling-children-on-nil-objects-before-deleting-them
  (let [dangling     "0035-fix-dangling-children"
        nil-key      "0036-clear-nil-keys-in-objects"
        coerce       "0033-normalize-main-instance-names-v3"
        file         (ctf/make-file {:name "Historical nil objects"})
        page-id      (first (get-in file [:data :pages]))
        component-id (uuid/next)
        frame-id     (uuid/next)
        child-id     (uuid/next)
        missing-id   (uuid/next)
        page         [:data :pages-index page-id :objects]
        stored       [:data :components component-id :objects]
        frame        (cts/setup-shape {:id frame-id :type :frame :name "Board"
                                       :parent-id uuid/zero :frame-id uuid/zero :shapes [child-id]})
        child        (cts/setup-shape {:id child-id :type :rect :name "Rectangle"
                                       :parent-id frame-id :frame-id frame-id})
        healthy      (-> file
                         (add-shape-at-root frame)
                         (assoc-in (conj page child-id) child)
                         (assoc-in (pop stored) {:id component-id :name "Stored" :path ""
                                                 :deleted true :main-instance-id frame-id
                                                 :main-instance-page page-id
                                                 :objects {frame-id frame child-id child}}))
        invalid      (assoc frame :id nil :shapes [missing-id])
        before       (-> healthy
                         (assoc :migrations (disj cfm/available-migrations dangling nil-key))
                         (assoc-in (conj page nil) invalid)
                         (assoc-in (conj stored nil) invalid))
        interim      (assoc before :data (cfm/migrate-data (:data before) dangling))
        after        (migrate-with-pending before (delay {}) dangling nil-key)
        redo         (cfm/get-emitted-changes after)
        payload      (-> {:commits [{:redo-changes redo}]} transit/encode-str transit/decode-str)
        replayed     (replay/apply-revision before payload)]
    (t/is (contains? (:migrations before) coerce))
    (t/is (= [dangling nil-key] (vec (::cfm/migrated (meta after)))))
    (t/is (= [] (get-in interim (conj page nil :shapes))))
    (t/is (= [] (get-in interim (conj stored nil :shapes))))
    (t/is (= (:data healthy) (:data after) (:data replayed)))
    (t/is (= [{:type :patch-entry :op :modify :page-id page-id :id nil :set {:shapes []}}
              {:type :patch-entry :op :modify :component-id component-id :id nil :set {:shapes []}}
              {:type :patch-entry :op :delete :page-id page-id :id nil}
              {:type :patch-entry :op :delete :component-id component-id :id nil}]
             redo))
    (t/is (replay/valid-resolved-projection? redo))
    (t/is (not-any? cpc/valid-editor-change? redo))))

(t/deftest cleans-group-tokens-on-a-nil-object-before-deleting-it
  (let [clean   "0001-remove-tokens-from-groups"
        nil-key "0036-clear-nil-keys-in-objects"
        file    (ctf/make-file {:name "Historical nil group"})
        page-id (first (get-in file [:data :pages]))
        path    [:data :pages-index page-id :objects nil]
        group   {:type :group :applied-tokens {:fill "color.main"} :fills [{:fill-color "#123456"}]}
        before  (assoc-in file path group)
        interim (update before :data cfm/migrate-data clean)
        after   (migrate-with-pending before (delay {}) clean nil-key)
        payload (-> {:commits [{:redo-changes (cfm/get-emitted-changes after)}]}
                    transit/encode-str transit/decode-str)]
    (t/is (= [clean nil-key] (vec (::cfm/migrated (meta after)))))
    (t/is (= {:type :group :fills []} (get-in interim path)))
    (t/is (= (:data file) (:data after) (:data (replay/apply-revision before payload))))))

(t/deftest repairs-typed-root-geometry-on-a-nil-object-before-deleting-it
  (let [repair  "0003-fix-root-shape"
        nil-key "0036-clear-nil-keys-in-objects"
        file    (ctf/make-file {:name "Historical duplicate root"})
        page-id (first (get-in file [:data :pages]))
        path    [:data :pages-index page-id :objects]
        root    (get-in file (conj path uuid/zero))
        before  (assoc-in file (conj path nil) (assoc root :parent-id nil :selrect nil :points []))
        interim (update before :data cfm/migrate-data repair)
        after   (migrate-with-pending before (delay {}) repair nil-key)
        payload (-> {:commits [{:redo-changes (cfm/get-emitted-changes after)}]}
                    transit/encode-str transit/decode-str)]
    (t/is (= [repair nil-key] (vec (::cfm/migrated (meta after)))))
    (t/is (cts/shape? (get-in interim (conj path nil))))
    (t/is (= root (get-in interim (conj path nil))))
    (t/is (= (:data file) (:data after) (:data (replay/apply-revision before payload))))))

(defn- make-linked-components
  []
  (let [library (-> (thf/sample-file :library)
                    (tho/add-nested-component :inner :inner-main :inner-child
                                              :outer :outer-main :inner-head))
        other   (-> (thf/sample-file :other)
                    (tho/add-simple-component :alternative :alternative-main :alternative-child))
        file    (-> (thf/sample-file :file)
                    (thc/instantiate-component :outer :plain-copy :library library
                                               :children-labels [:plain-head])
                    (thc/instantiate-component :outer :swapped-copy :library library
                                               :children-labels [:swapped-head])
                    (tho/swap-component-in-first-child :swapped-copy :alternative :library other :as-slot? true)
                    (ths/update-shape :swapped-head :touched nil)
                    (ths/update-shape :plain-head :component-id (uuid/next)))]
    {:file file :libraries {(:id library) library (:id other) other}}))

(t/deftest migration-0019-restores-a-missing-swap-slot-from-a-linked-library
  (let [{:keys [file libraries]} (make-linked-components)
        result (-> file
                   (assoc-in [:data :libs] (delay libraries))
                   (ctf/update-file-data #(cfm/migrate-data % "0019-fix-missing-swap-slots")))]
    (t/is (= (thi/id :inner-head) (cfss/get-swap-slot (ths/get-shape result :swapped-head))))
    (t/is (= (thi/id :alternative) (:component-id (ths/get-shape result :swapped-head))))
    (t/is (= (ths/get-shape file :plain-head) (ths/get-shape result :plain-head)))))

(t/deftest migration-0020-restores-a-stale-component-id-from-a-linked-library
  (let [{:keys [file libraries]} (make-linked-components)
        file   (ths/update-shape file :swapped-head :touched
                                 #{(cfss/build-swap-slot-group (str (thi/id :inner-head)))})
        result (-> file
                   (assoc-in [:data :libs] (delay libraries))
                   (ctf/update-file-data #(cfm/migrate-data % "0020-sync-component-id-with-near-main")))]
    (t/is (= (thi/id :inner) (:component-id (ths/get-shape result :plain-head))))
    (t/is (= (ths/get-shape file :swapped-head) (ths/get-shape result :swapped-head)))))

(defn- add-false-root-copy
  [file libraries]
  (-> file
      (thc/instantiate-component :outer :false-root-copy :library (get libraries (thi/id :library))
                                 :children-labels [:false-root-head])
      (ths/update-shape :false-root-head :component-id (uuid/next))
      (ths/update-shape :false-root-head :component-root false)))

(t/deftest migration-0022-normalizes-false-roots-and-needs-the-library-for-resync
  (let [{:keys [file libraries]} (make-linked-components)
        file     (add-false-root-copy file libraries)
        id       "0022-normalize-component-root-and-resync"
        result   (migrate-with-pending file (delay libraries) id)
        absent   (migrate-with-pending file (delay {}) id)
        stale    (ths/get-shape file :false-root-head)
        resynced (ths/get-shape result :false-root-head)
        skipped  (ths/get-shape absent :false-root-head)]
    (t/is (not (contains? resynced :component-root)))
    (t/is (= (thi/id :inner) (:component-id resynced)))
    (t/is (not (contains? skipped :component-root)))
    (t/is (= (:component-id stale) (:component-id skipped)))))

(t/deftest linked-component-chain-repairs-nil-roots-and-resyncs-explicit-false-roots
  (let [{:keys [file libraries]} (make-linked-components)
        file        (add-false-root-copy file libraries)
        slots       "0019-fix-missing-swap-slots"
        sync        "0020-sync-component-id-with-near-main"
        resync      "0022-normalize-component-root-and-resync"
        base        (assoc file :migrations (disj cfm/available-migrations slots sync resync))
        partial     (migrate-with-pending file (delay libraries) sync slots)
        result      (cfm/migrate-file base (delay libraries))
        changes     (cfm/get-emitted-changes result)
        unavailable (fn [& _] (throw (ex-info "Component repair must not run during replay" {})))
        replayed    (with-redefs [cfm/emit-migration unavailable
                                  cfcp/normalize-component-root unavailable
                                  cfcp/fix-missing-swap-slots unavailable
                                  cfcp/sync-component-id-with-ref-shape unavailable
                                  ctf/find-ref-shape unavailable]
                      (let [{:keys [redo-changes]} (replay/complete-migration base result changes)
                            payload (-> {:commits [{:redo-changes redo-changes}]} transit/encode-str transit/decode-str)]
                        (replay/apply-revision base payload)))
        false-head  (ths/get-shape result :false-root-head)]
    (t/is (= [slots sync resync] (vec (::cfm/migrated (meta result)))))
    (t/is (= (:data result) (:data replayed)))
    (t/is (= (vec (:migrations result)) (vec (:migrations replayed))))
    (t/is (= [{:remove [:component-root]} {:set {:component-id (thi/id :inner)}}]
             (into []
                   (comp (filter #(= (:id false-head) (:id %)))
                         (map #(select-keys % [:set :remove])))
                   changes)))
    (t/is (= (thi/id :inner-head) (cfss/get-swap-slot (ths/get-shape partial :swapped-head))))
    (t/is (= (thi/id :alternative) (:component-id (ths/get-shape partial :swapped-head))))
    (t/is (= (thi/id :inner) (:component-id (ths/get-shape partial :plain-head))))
    (t/is (= (ths/get-shape file :false-root-head) (ths/get-shape partial :false-root-head)))
    (t/is (not (contains? false-head :component-root)))
    (t/is (= (thi/id :inner) (:component-id false-head)))
    (t/is (= (ths/get-shape partial :swapped-head) (ths/get-shape result :swapped-head)))
    (t/is (not (contains? (:data result) :libs)))))

(t/deftest component-repair-does-not-capture-updates-from-a-failed-traversal
  (let [file  (thf/sample-file :broken)
        root  (cts/setup-shape {:id (uuid/next) :type :frame :name "Damaged component"
                                :parent-id uuid/zero :frame-id uuid/zero
                                :shapes [(uuid/next)] :component-root false})
        file  (add-shape-at-root file root)
        data  (:data file)
        [candidate changes] (cfcp/normalize-component-root data true)]
    (t/is (= [data []] [candidate changes]))
    (t/is (false? (:component-root (get-test-shape (assoc file :data candidate) (:id root)))))
    (t/is (= [] (cfm/emit-migration data "0022-normalize-component-root-and-resync")))))

(t/deftest component-root-repair-targets-the-deleted-component-container
  (let [file         (thf/sample-file :stored)
        component-id (uuid/next)
        id           (uuid/next)
        shape        (cts/setup-shape {:id id :type :frame :name "Stored root" :component-root false})
        path         [:data :components component-id]
        file         (assoc-in file path {:id component-id :name "Deleted" :deleted true :type :component
                                          :main-instance-id id :objects {id shape}})
        changes      (cfm/emit-migration (:data file) "0022-normalize-component-root-and-resync")
        payload      (-> {:commits [{:redo-changes changes}]} transit/encode-str transit/decode-str)
        result       (replay/apply-revision file payload)]
    (t/is (= [{:type :patch-entry :op :modify :component-id component-id :id id :remove [:component-root]}
              {:type :patch-entry :op :modify :section :components :id component-id :remove [:type]}]
             changes))
    (t/is (= (dissoc shape :component-root) (get-in result (conj path :objects id))))
    (t/is (not (contains? (get-in result path) :type)))))

(t/deftest component-repair-replaces-a-nil-record-and-retains-page-section-presence
  (let [id        (uuid/next)
        data      {:components {id nil}}
        [candidate redo] (cfcp/normalize-component-root data true)
        replayed  (:data (replay/apply-changes {:data data} redo))]
    (t/is (= [{:type :patch-entry :section :components :id id :op :replace :value {}}
              {:type :patch-data :sections {:pages-index :nil}}]
             redo))
    (t/is (= candidate replayed {:components {id {}} :pages-index nil}))))

(t/deftest component-id-repair-retains-the-effects-of-successive-iterations
  (let [id           "0020-sync-component-id-with-near-main"
        {:keys [file]} (make-linked-components)
        shape        (ths/get-shape file :plain-head)
        intermediate (uuid/next)
        final        (thi/id :inner)
        find-ref     (fn [_ _ _ candidate & _]
                       (when (= (:id shape) (:id candidate))
                         (let [initial? (= (:component-id shape) (:component-id candidate))]
                           {:component-id (if initial? intermediate final)
                            :component-file (:component-file shape)})))
        changes      (with-redefs [ctf/find-ref-shape find-ref]
                       (cfm/emit-migration (:data file) id))
        result       (replay/apply-revision file {:commits [{:redo-changes changes}]})]
    (t/is (= [(:id shape) (:id shape)] (mapv :id changes)))
    (t/is (= [{:component-id intermediate} {:component-id final}] (mapv :set changes)))
    (t/is (= final (:component-id (ths/get-shape result :plain-head))))))

(defn- make-old-tokens-lib
  [first-id second-id theme-id]
  (let [date    (ct/inst 1000)
        library (-> (ctob/make-tokens-lib)
                    (ctob/add-set (ctob/make-token-set :id first-id :name "base" :modified-at date))
                    (ctob/add-set (ctob/make-token-set :id second-id :name "group/override" :modified-at date))
                    (ctob/add-theme (ctob/make-token-theme :id theme-id :name "product" :modified-at date
                                                           :sets #{"base" "group/override" "removed"})))]
    (ctob/map->tokens-lib (assoc (datafy library) :active-themes #{"/product"}))))

(t/deftest migration-0014-replaces-only-the-duplicate-token-set-id
  (let [first-id (uuid/next)
        new-id   (uuid/next)
        theme-id (uuid/next)
        library  (make-old-tokens-lib first-id first-id theme-id)
        result   (with-redefs [uuid/next (constantly new-id)]
                   (cfm/migrate-data {:tokens-lib library} "0014-fix-tokens-lib-duplicate-ids"))
        library' (:tokens-lib result)]
    (t/is (= ["base" "group/override"] (ctob/get-set-names library')))
    (t/is (= [first-id new-id] (mapv ctob/get-id (ctob/get-sets library'))))
    (t/is (= (ctob/get-theme library theme-id) (ctob/get-theme library' theme-id)))))

(t/deftest migration-0023-removes-broken-theme-membership
  (let [theme-id (uuid/next)
        library  (make-old-tokens-lib (uuid/next) (uuid/next) theme-id)
        result   (cfm/migrate-data {:tokens-lib library} "0023-repair-token-themes-with-inexistent-sets-v2")
        library' (:tokens-lib result)]
    (t/is (= #{"base" "group/override"} (:sets (ctob/get-theme library' theme-id))))
    (t/is (= (mapv datafy (ctob/get-sets library)) (mapv datafy (ctob/get-sets library'))))))

(t/deftest migration-0027-creates-status-from-legacy-active-theme-paths
  (let [first-id (uuid/next)
        other-id (uuid/next)
        theme-id (uuid/next)
        library  (make-old-tokens-lib first-id other-id theme-id)
        result   (cfm/migrate-data {:tokens-lib library} "0027-separate-tokens-status")
        status   (:tokens-status result)]
    (t/is (ctos/tokens-status? status))
    (t/is (= #{theme-id} (ctos/get-active-theme-ids status)))
    (t/is (= #{first-id other-id} (ctos/get-active-set-ids status)))
    (t/is (= library (:tokens-lib result)))))

(t/deftest token-migration-chain-uses-repaired-ids-in-active-status
  (let [first-id (uuid/next)
        new-id   (uuid/next)
        theme-id (uuid/next)
        library  (make-old-tokens-lib first-id first-id theme-id)
        file     (assoc-in (ctf/make-file {:name "Legacy tokens"}) [:data :tokens-lib] library)
        dedup    "0014-fix-tokens-lib-duplicate-ids"
        prune    "0023-repair-token-themes-with-inexistent-sets-v2"
        split    "0027-separate-tokens-status"
        result   (with-redefs [uuid/next (constantly new-id)]
                   (migrate-with-pending file (delay {}) split dedup prune))
        decoded  (-> (:data result) transit/encode-str transit/decode-str)
        library' (:tokens-lib decoded)
        status   (:tokens-status decoded)]
    (t/is (= [dedup prune split] (vec (::cfm/migrated (meta result)))))
    (t/is (= ["base" "group/override"] (ctob/get-set-names library')))
    (t/is (= [first-id new-id] (mapv ctob/get-id (ctob/get-sets library'))))
    (t/is (= #{"base" "group/override"} (:sets (ctob/get-theme library' theme-id))))
    (t/is (ctos/tokens-status? status))
    (t/is (= #{theme-id} (ctos/get-active-theme-ids status)))
    (t/is (= #{first-id new-id} (ctos/get-active-set-ids status)))))

(t/deftest legacy-2-materializes-lazy-children-in-order
  (let [children [(uuid/next) (uuid/next)]
        shape    {:id (uuid/next) :type :group :shapes (map identity children)}
        result   (migrate-shape shape "legacy-2")]
    (t/is (vector? (:shapes result)))
    (t/is (= children (:shapes result)))
    (t/is (= result (migrate-shape result "legacy-2")))))

(t/deftest legacy-5-links-a-local-component-instance-to-its-file
  (let [file-id      (uuid/next)
        other        (uuid/next)
        component-id (uuid/next)
        page-id      (uuid/next)
        local-id     (uuid/next)
        external-id  (uuid/next)
        external     {:id external-id :component-id component-id :component-file other}
        location     [:pages-index page-id :objects]
        data         (assoc-in {:id file-id} location
                               {local-id {:id local-id :component-id component-id}
                                external-id external})
        result       (cfm/migrate-data data "legacy-5")]
    (t/is (= file-id (get-in result (conj location local-id :component-file))))
    (t/is (= external (get-in result (conj location external-id))))))

(t/deftest legacy-7-drops-interactions-to-deleted-destinations
  (let [source-id (uuid/next)
        target-id (uuid/next)
        page-id   (uuid/next)
        location  [:pages-index page-id :objects]
        link      {:event-type :click :action-type :navigate :destination target-id}
        removed   (assoc link :destination (uuid/next))
        data      (assoc-in {} location
                            {source-id {:id source-id :type :rect :interactions [removed link]}
                             target-id {:id target-id :type :frame}})
        result    (cfm/migrate-data data "legacy-7")]
    (t/is (= [link] (get-in result (conj location source-id :interactions))))
    (t/is (= result (cfm/migrate-data result "legacy-7")))))

(t/deftest legacy-10-removes-root-geometry-without-removing-the-root
  (let [root   {:id uuid/zero :name "Root Frame" :type :frame :shapes [(uuid/next)]
                :selrect (grc/make-rect 0 0 20 30) :points [(gpt/point 0 0)]}
        result (migrate-shape root "legacy-10")]
    (t/is (= (dissoc root :points :selrect) result))
    (t/is (= result (migrate-shape result "legacy-10")))))

(t/deftest legacy-12-replaces-auto-saved-grid-size-with-nil
  (let [page-id  (uuid/next)
        location [:pages-index page-id :options :saved-grids]
        grids    {:column {:size :auto :gutter 8} :square {:size 10}}
        data     (assoc-in {} location grids)
        result   (cfm/migrate-data data "legacy-12")]
    (t/is (= {:column {:size nil :gutter 8} :square {:size 10}}
             (get-in result location)))
    (t/is (= result (cfm/migrate-data result "legacy-12")))))

(t/deftest legacy-13-defaults-image-radii-without-overwriting-a-corner
  (let [image   {:id (uuid/next) :type :image}
        rounded (assoc image :r1 8)]
    (t/is (= (assoc image :rx 0 :ry 0) (migrate-shape image "legacy-13")))
    (t/is (= rounded (migrate-shape rounded "legacy-13")))))

(t/deftest legacy-16-wraps-flat-fills-and-strokes-without-overwriting-a-vector
  (let [shape {:id (uuid/next) :type :rect :fill-color "#112233" :fill-opacity 1
               :stroke-color "#445566" :stroke-width 2}
        fill  {:fill-color "#112233" :fill-opacity 1}
        line  {:stroke-color "#445566" :stroke-width 2}]
    (t/is (= (assoc shape :fills [fill] :strokes [line]) (migrate-shape shape "legacy-16")))
    (t/is (= [] (:fills (migrate-shape (assoc shape :fills []) "legacy-16"))))))

(t/deftest legacy-27-carries-false-component-flags-to-their-new-names
  (let [shape {:id (uuid/next) :type :frame :component-root? false :main-instance? true
               :remote-synced? true :saved-component-root? false :masked-group? false}
        expected (-> shape
                     (dissoc :component-root? :main-instance? :remote-synced?
                             :saved-component-root? :masked-group?)
                     (assoc :component-root false :main-instance true :remote-synced true
                            :saved-component-root false :masked-group false))]
    (t/is (= expected (migrate-shape shape "legacy-27")))
    (t/is (= expected (migrate-shape expected "legacy-27")))))

(t/deftest legacy-31-renames-a-thumbnail-flag-even-when-false
  (let [shape    {:id (uuid/next) :type :frame :use-for-thumbnail? false}
        expected {:id (:id shape) :type :frame :use-for-thumbnail false}]
    (t/is (= expected (migrate-shape shape "legacy-31")))
    (t/is (= expected (migrate-shape expected "legacy-31")))))

(t/deftest legacy-34-removes-scalar-geometry-only-from-paths-and-bools
  (let [geometry {:x 10 :y 20 :width 30 :height 40 :selrect (grc/make-rect 10 20 30 40)}
        shape    (assoc geometry :id (uuid/next) :type :path :content legacy-path-content)
        bool     (assoc shape :type :bool)
        rect     (assoc shape :type :rect)]
    (t/is (= (dissoc shape :x :y :width :height) (migrate-shape shape "legacy-34")))
    (t/is (= (dissoc bool :x :y :width :height) (migrate-shape bool "legacy-34")))
    (t/is (= rect (migrate-shape rect "legacy-34")))))

(t/deftest legacy-42-adds-empty-children-only-to-containers
  (let [frame {:id (uuid/next) :type :frame}
        group (assoc frame :type :group :shapes nil)
        rect  (assoc frame :type :rect)]
    (t/is (= (assoc frame :shapes []) (migrate-shape frame "legacy-42")))
    (t/is (= (assoc group :shapes []) (migrate-shape group "legacy-42")))
    (t/is (= rect (migrate-shape rect "legacy-42")))))

(t/deftest legacy-45-defaults-the-parent-to-the-shapes-frame
  (let [frame-id (uuid/next)
        shape    {:id (uuid/next) :type :rect :frame-id frame-id}
        unframed (dissoc shape :frame-id)]
    (t/is (= (assoc shape :parent-id frame-id) (migrate-shape shape "legacy-45")))
    (t/is (= (assoc shape :frame-id uuid/zero :parent-id uuid/zero)
             (migrate-shape unframed "legacy-45")))))

(t/deftest legacy-46-drops-the-stored-thumbnail-attribute
  (let [shape    {:id (uuid/next) :type :frame :thumbnail "stale" :use-for-thumbnail true}
        expected (dissoc shape :thumbnail)]
    (t/is (= expected (migrate-shape shape "legacy-46")))
    (t/is (= expected (migrate-shape expected "legacy-46")))))

(t/deftest legacy-49-reveals-interaction-origins-and-destinations
  (let [source-id (uuid/next)
        target-id (uuid/next)
        other-id  (uuid/next)
        page-id   (uuid/next)
        location  [:pages-index page-id :objects]
        source    {:id source-id :type :rect :hide-in-viewer true
                   :interactions [{:event-type :click :action-type :navigate :destination target-id}]}
        target    {:id target-id :type :frame :hide-in-viewer true}
        other     (assoc target :id other-id)
        data      (assoc-in {} location {source-id source target-id target other-id other})
        result    (cfm/migrate-data data "legacy-49")]
    (t/is (= {source-id (dissoc source :hide-in-viewer)
              target-id (dissoc target :hide-in-viewer)
              other-id other}
             (get-in result location)))
    (t/is (= result (cfm/migrate-data result "legacy-49")))))

(t/deftest legacy-50-rebuilds-missing-handles-and-normalizes-point-records
  (let [shape   {:id (uuid/next) :type :path
                 :content [{:command :move-to :params (gpt/point 10 20)}
                           {:command :curve-to :params {:x 30 :y 40 :c1x 14}}]}
        result  (migrate-shape shape "legacy-50")
        [move curve] (:content result)]
    (t/is (not (gpt/point? (:params move))))
    (t/is (= {:x 10 :y 20} (:params move)))
    (t/is (= {:x 30 :y 40 :c1x 14 :c1y 40 :c2x 30 :c2y 40} (:params curve)))
    (t/is (= result (migrate-shape result "legacy-50")))))

(t/deftest legacy-52-normalizes-the-layout-wrap-keyword
  (let [shape    {:id (uuid/next) :type :frame :layout :flex :layout-wrap-type :no-wrap}
        expected (assoc shape :layout-wrap-type :nowrap)]
    (t/is (= expected (migrate-shape shape "legacy-52")))
    (t/is (= expected (migrate-shape expected "legacy-52")))))

(t/deftest legacy-55-promotes-page-options-but-leaves-flows-for-0043
  (let [page-id  (uuid/next)
        flow     {:id (uuid/next) :name "Historical flow"}
        options  {:saved-grids {:square {:size 8}} :background "#ffffff" :flows [flow]}
        data     {:pages-index {page-id {:options options :background "#112233"}}}
        page     (get-in (cfm/migrate-data data "legacy-55") [:pages-index page-id])]
    (t/is (= {:square {:size 8}} (:default-grids page)))
    (t/is (= "#112233" (:background page)))
    (t/is (not (contains? page :flows)))
    (t/is (= options (:options page)))))

(t/deftest legacy-57-clears-nil-page-ids-and-repairs-comment-points
  (let [page-id  (uuid/next)
        first-id (uuid/next)
        other-id (uuid/next)
        corrupt  {first-id {:position {:x 12 :y 34}} other-id {:position {:x "bad" :y 34}}}
        data     {:pages [nil page-id]
                  :pages-index {nil {:name "Broken page"}
                                page-id {:comment-thread-positions corrupt}}}
        result   (cfm/migrate-data data "legacy-57")
        points   (get-in result [:pages-index page-id :comment-thread-positions])]
    (t/is (= [page-id] (:pages result)))
    (t/is (= #{page-id} (set (keys (:pages-index result)))))
    (t/is (= (gpt/point 12 34) (get-in points [first-id :position])))
    (t/is (= (gpt/point 0 0) (get-in points [other-id :position])))
    (t/is (= result (cfm/migrate-data result "legacy-57")))))

(t/deftest legacy-59-converts-touched-groups-to-a-keyword-set
  (let [shape    {:id (uuid/next) :type :rect :touched ["geometry-group" :fill-group "fill-group"]}
        expected (assoc shape :touched #{:geometry-group :fill-group})]
    (t/is (= expected (migrate-shape shape "legacy-59")))
    (t/is (= expected (migrate-shape expected "legacy-59")))))

(t/deftest legacy-66-populates-individual-corners-from-the-horizontal-radius
  (let [shape    {:id (uuid/next) :type :rect :rx 6 :ry 4}
        expected (assoc shape :r1 6 :r2 6 :r3 6 :r4 6)]
    (t/is (= expected (migrate-shape shape "legacy-66")))
    (t/is (= expected (migrate-shape expected "legacy-66")))))

(t/deftest legacy-44-normalizes-a-shadow-color-string-and-drops-invalid-shadows
  (let [shadow   (make-shadow "#112233")
        shape    {:id (uuid/next) :type :rect
                  :shadow [shadow (make-shadow "not a color")]}
        expected (assoc shape :shadow [(assoc shadow :color {:color "#112233" :opacity 1})])]
    (t/is (= expected (migrate-shape shape "legacy-44")))
    (t/is (= expected (migrate-shape expected "legacy-44")))))

(t/deftest legacy-54-removes-nil-shadow-color-refs-before-validation
  (let [color    {:color "#112233" :opacity 0.5}
        dirty    (make-shadow (assoc color :ref-id nil))
        shape    {:id (uuid/next) :type :rect
                  :shadow [dirty (make-shadow {:opacity 0.5})]}
        expected (assoc shape :shadow [(assoc dirty :color color)])]
    (t/is (= expected (migrate-shape shape "legacy-54")))
    (t/is (= expected (migrate-shape expected "legacy-54")))))

(t/deftest shadow-colors-are-repaired-before-reversing-the-stack
  (let [shape-id  (uuid/next)
        old-color (make-shadow "#112233")
        old-ref   (make-shadow {:color "#445566" :opacity 0.5 :ref-id nil})
        shape     (cts/setup-shape {:id shape-id :type :rect :name "Rectangle"
                                    :shadow [old-color (make-shadow "invalid") old-ref]})
        file      (add-shape-at-root (ctf/make-file {:name "Old shadows"}) shape)
        normalize "legacy-44"
        reverse   "legacy-67"
        cleared   (migrate-with-pending file (delay {}) normalize)
        result    (migrate-with-pending file (delay {}) reverse normalize)
        expected  [(assoc old-color :color {:color "#112233" :opacity 1})
                   (assoc old-ref :color {:color "#445566" :opacity 0.5})]]
    (t/is (= expected (:shadow (get-test-shape cleared shape-id))))
    (t/is (= [normalize reverse] (vec (::cfm/migrated (meta result)))))
    (t/is (= [(second expected) (first expected)] (:shadow (get-test-shape result shape-id))))))

(t/deftest curve-handle-repair-keeps-the-curve-through-binary-conversion
  (let [shape-id (uuid/next)
        path     [{:command :move-to :params {:x 5 :y 10}}
                  {:command :curve-to :params {:x 15 :y 20 :c1x 10 :c1y 15 :c2x 15 :c2y 20}}]
        shape    (-> (cts/setup-shape {:id shape-id :type :path :name "Old curve" :content path})
                     (assoc :content (update-in path [1 :params] dissoc :c2x :c2y)))
        file     (add-shape-at-root (ctf/make-file {:name "Historical curve"}) shape)
        handles  "legacy-50"
        convert  "0003-convert-path-content-v2"
        result   (migrate-with-pending file (delay {}) convert handles)
        content  (:content (get-test-shape result shape-id))
        [move curve] (vec content)]
    (t/is (= [handles convert] (vec (::cfm/migrated (meta result)))))
    (t/is (path/content? content))
    (t/is (= :move-to (:command move)))
    (t/is (= :curve-to (:command curve)))
    (t/is (== 10 (get-in curve [:params :c1x])))
    (t/is (== 15 (get-in curve [:params :c1y])))
    (t/is (== 15 (get-in curve [:params :c2x])))
    (t/is (== 20 (get-in curve [:params :c2y])))))

(t/deftest comment-positions-are-promoted-before-point-repair
  (let [page-id  (uuid/next)
        first-id (uuid/next)
        next-id  (uuid/next)
        options  {:comment-threads-position {first-id {:frame-id uuid/zero :position {:x 12 :y 34}}
                                             next-id {:frame-id uuid/zero :position {:x "bad" :y 34}}}}
        file     (-> (ctf/make-file {:name "Comments in page options"} :page-id page-id)
                     (assoc-in [:data :pages-index page-id :options] options))
        promote  "legacy-55"
        repair   "legacy-57"
        result   (migrate-with-pending file (delay {}) repair promote)
        page     (get-in result [:data :pages-index page-id])]
    (t/is (= [promote repair] (vec (::cfm/migrated (meta result)))))
    (t/is (= options (:options page)))
    (t/is (= {first-id {:frame-id uuid/zero :position (gpt/point 12 34)}
              next-id {:frame-id uuid/zero :position (gpt/point 0 0)}}
             (:comment-thread-positions page)))))

(t/deftest migration-0008-recovers-colors-with-nil-opacity
  (let [id     (uuid/next)
        color  {:id id :name "Historical color" :color "#112233" :opacity nil :legacy false}
        result (cfm/migrate-data {:colors {id color}} "0008-fix-library-colors-v4")]
    (t/is (= {:id id :name "Historical color" :color "#112233" :opacity 1}
             (get-in result [:colors id])))))

(t/deftest migration-0009-removes-invalid-colors-without-editing-valid-entries
  (let [id     (uuid/next)
        bad    (uuid/next)
        color  {:id id :name "Black" :color "#000000" :opacity 0.5}
        result (cfm/migrate-data {:colors {id color bad (assoc color :id bad :color "invalid")}}
                                 "0009-clean-library-colors")]
    (t/is (= {id color} (:colors result)))))

(t/deftest recoverable-library-colors-are-normalized-before-invalid-ones-are-removed
  (let [keep-id   (uuid/next)
        remove-id (uuid/next)
        old-color {:id keep-id :name "Historical color" :color "#112233" :opacity nil :legacy false}
        bad-color {:id remove-id :name "Damaged color" :color "invalid" :opacity nil}
        file      (assoc-in (ctf/make-file {:name "Historical colors"}) [:data :colors]
                            {keep-id old-color remove-id bad-color})
        normalize "0008-fix-library-colors-v4"
        clean     "0009-clean-library-colors"
        result    (migrate-with-pending file (delay {}) clean normalize)]
    (t/is (= [normalize clean] (vec (::cfm/migrated (meta result)))))
    (t/is (= {keep-id {:id keep-id :name "Historical color" :color "#112233" :opacity 1}}
             (get-in result [:data :colors])))))
