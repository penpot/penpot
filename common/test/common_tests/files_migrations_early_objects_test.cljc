;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files-migrations-early-objects-test
  (:require
   [app.common.data :as d]
   [app.common.files.change-patches :as patches]
   [app.common.files.migrations :as cfm]
   [app.common.files.revision-replay :as replay]
   [app.common.transit :as transit]
   [app.common.types.file :as ctf]
   [app.common.types.path :as path]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(defn- make-data
  [page-shapes component-shapes]
  {:pages-index {uuid/zero {:objects (d/index-by :id page-shapes)}}
   :components {uuid/zero {:objects (d/index-by :id component-shapes)}}})

(defn- replay-data
  [data changes]
  (let [payload (-> {:commits [{:redo-changes changes}]}
                    (transit/encode-str)
                    (transit/decode-str))]
    (:data (replay/apply-revision {:data data} payload))))

(defn- assert-emitted-result
  [migration before expected targets]
  (let [changes (cfm/emit-migration before migration)
        result  (replay-data before changes)]
    (t/is (vector? changes))
    (t/is (= targets (into #{} (map (juxt :id :page-id :component-id)) changes)))
    (t/is (= (count targets) (count changes)))
    (t/is (= expected (cfm/migrate-data before migration) result))
    (t/is (= [] (cfm/emit-migration result migration)))
    (t/is (= expected (replay-data result changes)))))

(t/deftest removes-page-group-tokens-but-only-clears-fills-when-the-fill-key-exists
  (let [migration "0001-remove-tokens-from-groups"
        fill      {:fill-color "#123456"}
        group     {:id (uuid/next) :type :group :name "Tokenized group"
                   :fills [fill] :applied-tokens {:fill nil :opacity "opacity.level"}}
        other     {:id (uuid/next) :type :group :name "Other tokens"
                   :fills [fill] :applied-tokens {:opacity "opacity.level"}}
        empty     {:id (uuid/next) :type :group :applied-tokens {}}
        nil-value {:id (uuid/next) :type :group :applied-tokens nil}
        rect      {:id (uuid/next) :type :rect :fills [fill] :applied-tokens {:fill "color.main"}}
        before    (make-data [group other empty nil-value rect] [group])
        expected  (make-data [(-> group (dissoc :applied-tokens) (assoc :fills []))
                              (dissoc other :applied-tokens)
                              (dissoc empty :applied-tokens)
                              (dissoc nil-value :applied-tokens)
                              rect]
                             [group])]
    (assert-emitted-result migration before expected
                           #{[(:id group) uuid/zero nil]
                             [(:id other) uuid/zero nil]
                             [(:id empty) uuid/zero nil]
                             [(:id nil-value) uuid/zero nil]})))

(t/deftest preserves-cleanup-of-a-page-group-with-a-non-keyword-token-key
  (let [migration "0001-remove-tokens-from-groups"
        shape     {:id (uuid/next) :type :group :name "Historical token keys"
                   :applied-tokens {"fill" "color.main" :opacity "opacity.level"}
                   :fills [{:fill-color "#123456"}]}
        before    (make-data [shape] [])
        expected  (make-data [(dissoc shape :applied-tokens)] [])
        changes   (cfm/emit-migration before migration)]
    (t/is (= [{:type :revision/patch-container :section :pages-index :id uuid/zero
               :put {(:id shape) (dissoc shape :applied-tokens)} :remove []}]
             changes))
    (t/is (= expected (cfm/migrate-data before migration) (replay-data before changes)))
    (t/is (= expected (replay-data expected changes)))
    (t/is (= [] (cfm/emit-migration expected migration)))))

(t/deftest normalizes-legacy-boolean-content-with-key-presence-precedence
  (let [migration   "0002-normalize-bool-content-v2"
        old-content [{:command :move-to :params {:x 1 :y 2}}]
        new-content [{:command :move-to :params {:x 3 :y 4}}]
        legacy      {:id (uuid/next) :type :bool :bool-type :union
                     :bool-content old-content :name "Legacy"}
        current     {:id (uuid/next) :type :bool :bool-type :union
                     :bool-content old-content :content new-content}
        nil-current {:id (uuid/next) :type :bool :bool-content old-content :content nil}
        no-content  {:id (uuid/next) :type :bool}
        non-bool    {:id (uuid/next) :type :rect :bool-type nil :bool-content old-content}
        before      (make-data [legacy current nil-current no-content] [non-bool legacy])
        expected    (make-data [(-> legacy (dissoc :bool-content) (assoc :content old-content))
                                (dissoc current :bool-content)
                                (dissoc nil-current :bool-content)
                                (assoc no-content :content nil)]
                               [(dissoc non-bool :bool-content :bool-type)
                                (-> legacy (dissoc :bool-content) (assoc :content old-content))])]
    (assert-emitted-result migration before expected
                           #{[(:id legacy) uuid/zero nil]
                             [(:id current) uuid/zero nil]
                             [(:id nil-current) uuid/zero nil]
                             [(:id no-content) uuid/zero nil]
                             [(:id legacy) nil uuid/zero]
                             [(:id non-bool) nil uuid/zero]})))

(t/deftest migrated-boolean-content-feeds-the-path-data-conversion
  (let [bool-step "0002-normalize-bool-content-v2"
        path-step "0003-convert-path-content-v2"
        segments  [{:command :move-to :params {:x 12 :y 34}}]
        shape     {:id (uuid/next) :type :bool :bool-type :union :bool-content segments}
        before    (make-data [shape] [])
        changes   (cfm/emit-migration before bool-step)
        renamed   (replay-data before changes)
        after     (cfm/migrate-data renamed path-step)
        migrated  (get-in after [:pages-index uuid/zero :objects (:id shape) :content])]
    (t/is (path/content? migrated))
    (t/is (= (path/content segments) migrated))
    (t/is (= [] (cfm/emit-migration after bool-step)))))

(t/deftest deprecates-image-shapes-without-losing-media-or-existing-fills
  (let [migration "0005-deprecate-image-type"
        image-id  (uuid/next)
        metadata  {:id image-id :width 8 :height 4 :name "Asset" :keep-aspect-ratio true}
        fill      {:fill-color "#123456"}
        image     (cts/setup-shape {:id (uuid/next) :type :image :metadata metadata :fills [fill]
                                    :name "Legacy image" :touched #{:name-group}})
        damaged   {:id (uuid/next) :type :image :name "Missing metadata"}
        rect      {:id (uuid/next) :type :rect :fills [fill]}
        before    (make-data [image rect] [damaged])
        expected  (make-data [(-> image
                                  (dissoc :metadata)
                                  (assoc :type :rect
                                         :fills [{:fill-image (assoc metadata :keep-aspect-ratio false)
                                                  :opacity 1}
                                                 fill]))
                              rect]
                             [(assoc damaged :type :rect
                                     :fills [{:fill-image {:keep-aspect-ratio false}
                                              :opacity 1}])])]
    (assert-emitted-result migration before expected
                           #{[(:id image) uuid/zero nil] [(:id damaged) nil uuid/zero]})))

(t/deftest adds-the-aggregate-touched-group-on-pages-without-dropping-swap-slots
  (let [migration "0011-fix-invalid-text-touched-flags"
        swap-slot (keyword (str "swap-slot-" (uuid/next)))
        text      {:id (uuid/next) :type :text :touched #{:text-content-text :name-group swap-slot}}
        rect      {:id (uuid/next) :type :rect :touched #{:text-content-attribute}}
        structure {:id (uuid/next) :type :text :touched #{:text-content-structure}}
        complete  {:id (uuid/next) :type :text :touched #{:text-content-text :content-group}}
        untouched {:id (uuid/next) :type :text :touched #{:name-group}}
        before    (make-data [text rect structure complete untouched] [text])
        expected  (make-data [(update text :touched conj :content-group)
                              (update rect :touched conj :content-group)
                              (update structure :touched conj :content-group)
                              complete untouched]
                             [text])]
    (assert-emitted-result migration before expected
                           #{[(:id text) uuid/zero nil]
                             [(:id rect) uuid/zero nil]
                             [(:id structure) uuid/zero nil]})))

(def ^:private clear-paints "0013-clear-invalid-strokes-and-fills")

(def ^:private fill {:fill-color "#224466"})
(def ^:private stroke {:stroke-color "#113355" :stroke-style :solid :stroke-width 2})

(defn- assert-vectorized-by-runner
  [type attrs path expected]
  (let [file       (ctf/make-file {:name "Historical paints"
                                   :migrations (disj cfm/available-migrations clear-paints)})
        page-id    (first (get-in file [:data :pages]))
        shape-id   (uuid/next)
        objects    [:pages-index page-id :objects]
        shape-path (conj objects shape-id)
        shape      (into (cts/setup-shape {:id shape-id :type type
                                           :parent-id uuid/zero :frame-id uuid/zero})
                         attrs)
        before     (update file :data
                           #(-> %
                                (update-in (conj objects uuid/zero :shapes) conj shape-id)
                                (assoc-in shape-path shape)))
        after      (cfm/migrate-file before nil)
        redo       (cfm/get-emitted-changes after)
        replayed   (replay-data (:data before) redo)
        value-path (into shape-path path)
        migrated   (get-in (:data after) value-path)
        replayed-v (get-in replayed value-path)]
    (t/is (list? (get-in (:data before) value-path)))
    (t/is (= [clear-paints] (vec (::cfm/migrated (meta after)))))
    (t/is (= [shape-id] (mapv :id redo)))
    (t/is (= #{(first path)} (set (keys (:set (first redo))))))
    (t/is (= expected migrated replayed-v))
    (t/is (vector? migrated))
    (t/is (vector? replayed-v))
    (t/is (cts/valid-shape? (get-in (:data after) shape-path)))
    (t/is (cts/valid-shape? (get-in replayed shape-path)))
    (t/is (= [] (cfm/emit-migration replayed clear-paints)))))

(t/deftest materializes-valid-strokes-without-caps
  (assert-vectorized-by-runner :rect {:strokes (list stroke)} [:strokes] [stroke]))

(t/deftest materializes-valid-shape-fills
  (assert-vectorized-by-runner :rect {:fills (list fill)} [:fills] [fill]))

(defn- text-content
  [attrs]
  {:type "root"
   :children [{:type "paragraph-set"
               :children [{:type "paragraph"
                           :children [(assoc attrs :text "Paint")]}]}]})

(def ^:private position-fragment
  {:text "Paint" :x 0 :y 0 :width 42 :height 12 :fills [fill]})

(t/deftest materializes-the-position-data-list
  (assert-vectorized-by-runner :text
                               {:content (text-content {})
                                :position-data (list position-fragment)}
                               [:position-data] [position-fragment]))

(t/deftest materializes-fills-within-a-position-fragment
  (assert-vectorized-by-runner :text
                               {:content (text-content {})
                                :position-data [(assoc position-fragment :fills (list fill))]}
                               [:position-data 0 :fills] [fill]))

(t/deftest materializes-strokes-within-text-content
  (assert-vectorized-by-runner :text {:content (text-content {:strokes (list stroke)})}
                               [:content :children 0 :children 0 :children 0 :strokes] [stroke]))

(t/deftest materializes-fills-within-text-content
  (assert-vectorized-by-runner :text {:content (text-content {:fills (list fill)})}
                               [:content :children 0 :children 0 :children 0 :fills] [fill]))

(t/deftest default-patch-derivation-compares-logical-collection-values
  (let [id     (uuid/next)
        old    {:shadow (list {:color "#123456"})}
        new    (update old :shadow vec)]
    (t/is (= {} (patches/diff-fields old new)))
    (t/is (= [] (patches/derive-objects {:page-id uuid/zero} {id old} {id new})))))

(t/deftest fixes-only-the-obsolete-row-direction-in-pages-and-stored-components
  (let [migration "0017-fix-layout-flex-dir"
        reverse   {:id (uuid/next) :type :frame :name "Flex frame"
                   :layout :flex :layout-flex-dir :reverse-row}
        column    {:id (uuid/next) :type :frame :layout-flex-dir :reverse-column}
        nil-value {:id (uuid/next) :type :frame :layout-flex-dir nil}
        default   {:id (uuid/next) :type :frame}
        before    (make-data [reverse column nil-value default] [reverse])
        fixed     (assoc reverse :layout-flex-dir :row-reverse)
        expected  (make-data [fixed column nil-value default] [fixed])]
    (assert-emitted-result migration before expected
                           #{[(:id reverse) uuid/zero nil] [(:id reverse) nil uuid/zero]})))

(t/deftest replays-an-ordered-batch-and-skips-its-recorded-steps
  (let [token-step "0001-remove-tokens-from-groups"
        flex-step  "0017-fix-layout-flex-dir"
        file       (ctf/make-file {:name "Historical objects"})
        page-id    (first (get-in file [:data :pages]))
        group-id   (uuid/next)
        frame-id   (uuid/next)
        objects    [:data :pages-index page-id :objects]
        group      (assoc (cts/setup-shape {:id group-id :type :group
                                            :parent-id uuid/zero :frame-id uuid/zero})
                          :applied-tokens {:fill "color.main"})
        frame      (assoc (cts/setup-shape {:id frame-id :type :frame
                                            :parent-id uuid/zero :frame-id uuid/zero})
                          :layout-flex-dir :reverse-row)
        before     (-> file
                       (assoc :migrations (disj cfm/available-migrations token-step flex-step))
                       (assoc-in (conj objects uuid/zero :shapes) [group-id frame-id])
                       (assoc-in (conj objects group-id) group)
                       (assoc-in (conj objects frame-id) frame))
        after      (cfm/migrate-file before nil)
        changes    (cfm/get-emitted-changes after)
        expected   (-> before
                       (assoc-in (conj objects group-id)
                                 (-> group (dissoc :applied-tokens) (assoc :fills [])))
                       (assoc-in (conj objects frame-id :layout-flex-dir) :row-reverse))]
    (t/is (= [group-id frame-id] (mapv :id changes)))
    (t/is (= (:data expected) (:data after) (replay-data (:data before) changes)))
    (t/is (= [token-step flex-step] (vec (take-last 2 (:migrations after)))))
    (with-redefs [cfm/emit-migration (fn [& _] (throw (ex-info "Unexpected migration" {})))]
      (t/is (= [] (cfm/get-emitted-changes (cfm/migrate-file after nil)))))))
