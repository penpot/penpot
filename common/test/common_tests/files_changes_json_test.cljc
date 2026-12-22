;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files-changes-json-test
  (:require
   [app.common.data :as d]
   [app.common.files.changes :as changes]
   [app.common.files.changes-json :as codec]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.json :as json]
   [app.common.schema :as sm]
   [app.common.schema.generators :as sg]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.types.file.change :as ctfc]
   [app.common.types.fills :as fills]
   [app.common.types.objects-map :as omap]
   [app.common.types.path :as path]
   [app.common.types.shape :as cts]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [clojure.datafy :refer [datafy]]
   [clojure.test :as t]))

(def ^:private shape-id #uuid "69842b8c-784d-41fa-abbd-454a9ed3aa31")
(def ^:private page-id #uuid "d3221466-db87-4422-89be-0a3c1497e737")

(defn- replacement
  [value]
  {:type :patch-entry :page-id page-id :id shape-id :op :replace :value value})

(defn- json-roundtrip
  [changes]
  (-> changes
      (codec/encode-changes)
      (json/encode :key-fn json/write-camel-key)
      (json/decode :key-fn json/read-kebab-key)
      (codec/decode-changes)))

(defn- generated-changes
  [schema]
  (vec (sg/sample schema {:seed 27 :size 40})))

(t/deftest generated-entry-patches-round-trip
  (let [changes (generated-changes ctfc/schema:patch-entry)]
    (t/is (every? ctfc/valid-change? changes))
    (t/is (= changes (json-roundtrip changes)))))

(t/deftest generated-data-patches-round-trip
  (let [changes (generated-changes ctfc/schema:patch-data)]
    (t/is (every? ctfc/valid-change? changes))
    (t/is (= changes (json-roundtrip changes)))))

(t/deftest generated-file-context-patches-round-trip
  (let [changes (generated-changes ctfc/schema:patch-context)]
    (t/is (every? ctfc/valid-change? changes))
    (t/is (= changes (json-roundtrip changes)))))

(t/deftest legacy-shape-replacement-retains-records
  ;; legacy-25 turns a historical shape map and its selrect into records.
  (let [before   {:id shape-id :type :rect :name "Historical rectangle"
                  :selrect {:x 5 :y 10 :width 20 :height 30}}
        after    (-> before (update :selrect grc/make-rect) cts/create-shape)
        change   (replacement after)
        [result] (json-roundtrip [change])]
    (t/is (= change result))
    (t/is (cts/shape? (:value result)))
    (t/is (grc/rect? (get-in result [:value :selrect])))))

(t/deftest legacy-shape-replacement-retains-plain-maps
  (let [value    {:id shape-id :type :rect :name "Plain rectangle"
                  :selrect {:x 5 :y 10 :width 20 :height 30}
                  :hidden false :opacity 0}
        change   (replacement value)
        [result] (json-roundtrip [change])]
    (t/is (= change result))
    (t/is (not (cts/shape? (:value result))))
    (t/is (not (grc/rect? (get-in result [:value :selrect]))))
    (t/is (not (contains? (:value result) :rotation)))))

(t/deftest replacement-retains-literal-map-keys
  (let [plugin-data {"fooBar" false "foo-bar" 0 :foo-bar nil
                     "__proto__" "literal key" "constructor" "literal value"
                     nil :historical shape-id :uuid-key}
        value       (cts/create-shape {:id shape-id :type :rect :plugin-data plugin-data})
        [result]    (json-roundtrip [(replacement value)])]
    (t/is (= plugin-data (get-in result [:value :plugin-data])))))

(t/deftest replacement-retains-records-through-transit
  (let [change   (replacement
                  (cts/create-shape {:id shape-id :type :rect
                                     :selrect (grc/make-rect 5 10 20 30)}))
        [result] (-> [change] transit/encode-str transit/decode-str)]
    (t/is (= change result))
    (t/is (cts/shape? (:value result)))
    (t/is (grc/rect? (get-in result [:value :selrect])))))

(t/deftest decode-literal-json-replacement
  (let [wire (str "[{\"type\":\"patch-entry\",\"op\":\"replace\","
                  "\"pageId\":\"d3221466-db87-4422-89be-0a3c1497e737\","
                  "\"id\":\"69842b8c-784d-41fa-abbd-454a9ed3aa31\","
                  "\"value\":{\"valueKind\":\"shape\",\"data\":"
                  "{\"id\":{\"valueKind\":\"uuid\",\"data\":\"69842b8c-784d-41fa-abbd-454a9ed3aa31\"},"
                  "\"type\":{\"valueKind\":\"keyword\",\"data\":[null,\"rect\"]},"
                  "\"selrect\":{\"valueKind\":\"rect\",\"data\":"
                  "{\"x\":5,\"y\":10,\"width\":20,\"height\":30,\"x1\":5,\"y1\":10,\"x2\":25,\"y2\":40}}}}}]")
        [result] (codec/decode-changes (json/decode wire :key-fn json/read-kebab-key))]
    (t/is (= (replacement (cts/create-shape {:id shape-id :type :rect
                                             :selrect (grc/make-rect 5 10 20 30)}))
             result))))

(t/deftest reads-typed-replacement-bytes-from-the-other-runtime
  ;; Both JSON encoders wrote these fields. Only the outer key order differed.
  ;; The Transit fixtures come from CLJS (compact) and the JVM (verbose).
  (let [value-json (str "{\"valueKind\":\"shape\",\"data\":{\"y\":null,\"transform\":null,\"rotation\":null,"
                        "\"name\":null,\"width\":null,\"type\":{\"valueKind\":\"keyword\",\"data\":[null,\"rect\"]},"
                        "\"points\":null,\"transformInverse\":null,\"id\":{\"valueKind\":\"uuid\","
                        "\"data\":\"69842b8c-784d-41fa-abbd-454a9ed3aa31\"},\"parentId\":null,\"frameId\":null,"
                        "\"x\":null,\"selrect\":{\"valueKind\":\"rect\",\"data\":"
                        "{\"x\":5,\"y\":10,\"width\":20,\"height\":30,\"x1\":5,\"y1\":10,\"x2\":25,\"y2\":40}},"
                        "\"flipX\":null,\"height\":null,\"flipY\":null}}")
        wire-json  #?(:clj (str "[{\"type\":\"patch-entry\",\"op\":\"replace\","
                                "\"pageId\":\"d3221466-db87-4422-89be-0a3c1497e737\","
                                "\"id\":\"69842b8c-784d-41fa-abbd-454a9ed3aa31\",\"value\":" value-json "}]")
                      :cljs (str "[{\"type\":\"patch-entry\",\"pageId\":\"d3221466-db87-4422-89be-0a3c1497e737\","
                                 "\"id\":\"69842b8c-784d-41fa-abbd-454a9ed3aa31\",\"op\":\"replace\",\"value\":"
                                 value-json "}]"))
        wire-transit
        #?(:clj (str "[[\"^ \",\"~:type\",\"~:patch-entry\",\"~:op\",\"~:replace\",\"~:page-id\","
                     "\"~ud3221466-db87-4422-89be-0a3c1497e737\",\"~:id\","
                     "\"~u69842b8c-784d-41fa-abbd-454a9ed3aa31\",\"~:value\",[\"~#shape\",[\"^ \","
                     "\"~:y\",null,\"~:transform\",null,\"~:rotation\",null,\"~:name\",null,\"~:width\",null,"
                     "\"^0\",\"~:rect\",\"~:points\",null,\"~:transform-inverse\",null,\"^5\","
                     "\"~u69842b8c-784d-41fa-abbd-454a9ed3aa31\",\"~:parent-id\",null,\"~:frame-id\",null,"
                     "\"~:x\",null,\"~:selrect\",[\"~#rect\",[\"^ \",\"~:x\",5,\"~:y\",10,\"^;\",20,"
                     "\"~:height\",30,\"~:x1\",5,\"~:y1\",10,\"~:x2\",25,\"~:y2\",40]],"
                     "\"~:flip-x\",null,\"^C\",null,\"~:flip-y\",null]]]]")
           :cljs (str "[{\"~:type\":\"~:patch-entry\",\"~:page-id\":\"~ud3221466-db87-4422-89be-0a3c1497e737\","
                      "\"~:id\":\"~u69842b8c-784d-41fa-abbd-454a9ed3aa31\",\"~:op\":\"~:replace\","
                      "\"~:value\":{\"~#shape\":{\"~:y\":null,\"~:transform\":null,\"~:rotation\":null,"
                      "\"~:name\":null,\"~:width\":null,\"~:type\":\"~:rect\",\"~:points\":null,"
                      "\"~:transform-inverse\":null,\"~:id\":\"~u69842b8c-784d-41fa-abbd-454a9ed3aa31\","
                      "\"~:parent-id\":null,\"~:frame-id\":null,\"~:x\":null,\"~:selrect\":{\"~#rect\":"
                      "{\"~:x\":5,\"~:y\":10,\"~:width\":20,\"~:height\":30,\"~:x1\":5,\"~:y1\":10,"
                      "\"~:x2\":25,\"~:y2\":40}},\"~:flip-x\":null,\"~:height\":null,\"~:flip-y\":null}}}]"))
        [json]     (codec/decode-changes (json/decode wire-json :key-fn json/read-kebab-key))
        [transit]  (transit/decode-str wire-transit #?(:clj {:type :json} :cljs {:type :json-verbose}))
        expected   (replacement (cts/create-shape {:id shape-id :type :rect :selrect (grc/make-rect 5 10 20 30)}))]
    (t/is (= expected json transit))
    (t/is (cts/shape? (:value json)))
    (t/is (grc/rect? (get-in transit [:value :selrect])))))

(t/deftest rejects-duplicate-entries-after-decoding-keys
  (let [wire [{:type "patch-entry" :page-id (str page-id) :id (str shape-id) :op "replace"
               :value {:value-kind "map" :data [["duplicate" 0] ["duplicate" 1]]}}]]
    (t/is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core.ExceptionInfo)
                            #"Invalid Change JSON"
                            (codec/decode-changes wire)))))

(t/deftest rejects-unknown-value-kinds
  (let [wire [{:type "patch-entry" :page-id (str page-id) :id (str shape-id) :op "replace"
               :value {:value-kind "unknown" :data {}}}]]
    (t/is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core.ExceptionInfo)
                            #"Invalid Change JSON"
                            (codec/decode-changes wire)))))

(t/deftest context-and-editor-rename-round-trip-as-one-vector
  (let [changes [{:type :patch-file-context
                  :add-features ["fdata/shape-data-type"]
                  :remove-features ["obsolete"]
                  :migrations ["legacy-26" "legacy-25"]}
                 {:type :mod-obj :page-id page-id :id shape-id
                  :operations [{:type :set :attr :name :val "Renamed"}]}]]
    (t/is (= changes (json-roundtrip changes)))))

(t/deftest legacy-json-editor-operations-use-their-original-shape
  (let [wire (str "[{\"type\":\"mod-obj\",\"pageId\":\"" page-id "\",\"id\":\"" shape-id "\","
                  "\"operations\":[{\"type\":\"set\",\"attr\":\"name\",\"val\":\"Renamed\"},"
                  "{\"type\":\"assign\",\"value\":{\"hidden\":false,\"opacity\":0}},"
                  "{\"type\":\"patch-applied-tokens\",\"set\":{\"strokeWidthTop\":\"tiny\"},"
                  "\"remove\":[\"fill\"],\"empty\":\"absent\",\"restoreTouched\":[\"fill\"]}]}]")]
    (t/is (= [{:type :mod-obj :page-id page-id :id shape-id
               :operations [{:type :set :attr :name :val "Renamed"}
                            {:type :assign :value {:hidden false :opacity 0}}
                            {:type :patch-applied-tokens :set {:stroke-width-top "tiny"}
                             :remove [:fill] :empty :absent :restore-touched #{:fill}}]}]
             (codec/decode-changes (json/decode wire :key-fn json/read-kebab-key))))))

(t/deftest materialized-record-creation-retains-asset-date
  (let [stamp   (ct/inst "2026-12-18T13:05:26.125Z")
        changes [{:type :patch-entry :section :colors :id shape-id :op :create
                  :value {:id shape-id :name "Ink" :color "#123456" :modified-at stamp}}]
        result  (json-roundtrip changes)
        date    (get-in result [0 :value :modified-at])]
    (t/is (ct/inst? date))
    (t/is (= (inst-ms stamp) (inst-ms date)))
    (t/is (= (update-in changes [0 :value] dissoc :modified-at)
             (update-in result [0 :value] dissoc :modified-at)))))

(t/deftest legacy-json-add-object-decodes-a-public-shape
  (let [shape  (cts/setup-shape {:id shape-id :type :rect :name "Rectangle"
                                 :parent-id uuid/zero :frame-id uuid/zero})
        change {:type :add-obj :page-id page-id :id shape-id :frame-id uuid/zero :obj shape}
        data   (sm/encode changes/schema:editor-change change (sm/json-transformer))
        wire   (json/encode [data] :key-fn json/write-camel-key)
        [read] (codec/decode-changes (json/decode wire :key-fn json/read-kebab-key))]
    (t/is (= change read))
    (t/is (cts/shape? (:obj read)))
    (t/is (grc/rect? (get-in read [:obj :selrect])))))

(t/deftest public-schema-branches-round-trip
  (let [branches (drop 2 ctfc/schema:editor-change)
        generate (fn []
                   (mapv (fn [[type schema]]
                           (assoc (sg/generate (sg/generator schema) {:seed 27 :size 4}) :type type))
                         branches))
        changes  #?(:clj (binding [ct/*clock* (ct/fixed-clock "2026-12-18T13:05:26.125Z")] (generate))
                    :cljs (generate))
        compare  (fn [changes] (mapv #(d/update-when % :tokens-lib datafy) changes))
        json     (json-roundtrip changes)
        transit  (-> changes transit/encode-str transit/decode-str)]
    (t/is (= (mapv first branches) (mapv :type json)))
    (t/is (= (compare changes) (compare json)))
    (t/is (= (compare changes) (compare transit)))))

(t/deftest nested-operation-schema-branches-round-trip
  (let [operations [{:type :assign :value {:opacity 0 :hidden false}}
                    {:type :set :attr :name :val "Rename"}
                    {:type :set-token-values :values {:width nil :height 123}}
                    {:type :set-touched :touched #{:fill :layout-flex}}
                    {:type :set-remote-synced :remote-synced false}
                    {:type :patch-applied-tokens :set {:stroke-width-top "spacing.s"}
                     :remove [:fill] :restore-touched #{:stroke-width}}]
        changes    [{:type :mod-obj :page-id page-id :id shape-id :operations operations}]]
    (t/is (= (set (map first (drop 2 ctfc/schema:operation))) (set (map :type operations))))
    (t/is (= changes (json-roundtrip changes)))
    (t/is (= changes (-> changes transit/encode-str transit/decode-str)))))

(t/deftest open-editor-operations-distinguish-uuid-attrs-from-literal-text
  (let [id-text (str shape-id)
        changes [{:type :mod-obj :page-id page-id :id shape-id
                  :operations [{:type :assign :value {:shape-ref shape-id :name id-text}}
                               {:type :set :attr :component-file :val id-text}
                               {:type :set :attr :name :val id-text}]}]
        [wire]  (codec/encode-changes changes)]
    (t/is (= id-text (get-in wire [:operations 0 :value :shape-ref])))
    (t/is (= id-text (get-in wire [:operations 2 :val])))
    (t/is (= changes (json-roundtrip changes)))))

(t/deftest legacy-open-values-are-not-interpreted-as-typed-data
  (let [value {:value-kind "uuid" :data (str shape-id)}
        wire  [{:type "mod-obj" :page-id (str page-id) :id (str shape-id)
                :operations [{:type "set" :attr "plugin-data" :val value}]}]
        [change] (codec/decode-changes wire)]
    (t/is (= value (get-in change [:operations 0 :val])))))

(t/deftest canonical-page-record-retains-null-and-uuid-object-keys
  (let [object  (cts/create-shape {:id shape-id :type :rect :rotation 0})
        record  {:id page-id :name "Page" :objects {nil nil shape-id object}}
        changes [{:type :patch-entry :section :pages-index :id page-id :op :replace :value record}
                 {:type :patch-entry :page-id page-id :id nil :op :delete}
                 {:type :patch-entry :component-id nil :id shape-id :op :modify
                  :set {:hidden false} :remove [:opacity]}
                 {:type :patch-data :sections {:pages-index :map :components :nil :colors :absent}
                  :set {:pages (list page-id) :plugin-data {}} :remove-nil [:recent-colors nil]}
                 {:type :patch-file-context :version nil :remove [:migrations]}]
        decoded (json-roundtrip changes)
        objects (get-in decoded [0 :value :objects])]
    (t/is (= ctfc/resolved-types (set (map :type changes))))
    (t/is (= changes decoded))
    (t/is (contains? objects nil))
    (t/is (nil? (get objects nil)))
    (t/is (cts/shape? (get objects shape-id)))
    (t/is (list? (get-in decoded [3 :set :pages])))
    (t/is (= changes (-> changes transit/encode-str transit/decode-str)))))

(t/deftest compact-objects-retain-their-representation
  (let [object  (cts/create-shape {:id shape-id :type :rect :rotation 0})
        changes [{:type :patch-entry :section :pages-index :id page-id :op :replace
                  :value {:id page-id :objects (omap/wrap {shape-id object})}}]
        decoded (get-in (json-roundtrip changes) [0 :value :objects])]
    (t/is (omap/objects-map? decoded))
    (t/is (= object (get decoded shape-id)))))

(t/deftest nil-root-cleanup-preserves-the-exact-kind-of-key
  (let [change  {:type :patch-data :remove-nil ["recent-colors"]}
        file    {:data {"recent-colors" nil :recent-colors ["#ffffff"]}}
        decoded (json-roundtrip [change])]
    (t/is (= [change] decoded))
    (t/is (= {:data {:recent-colors ["#ffffff"]}}
             (changes/process-file-changes file decoded :exact)))))

(t/deftest replaying-the-wire-vector-retains-the-typed-replacement-and-editor-effect
  (let [path     [:data :pages-index page-id :objects shape-id]
        root     {:id uuid/zero :type :frame :shapes [shape-id]}
        before   (-> (into {} (cts/setup-shape {:id shape-id :type :rect :name "Old"
                                                :parent-id uuid/zero :frame-id uuid/zero
                                                :x 5 :y 10 :width 20 :height 30}))
                     (update :selrect select-keys [:x :y :width :height]))
        file     {:data {:pages-index {page-id {:id page-id :objects {uuid/zero root shape-id before}}}}
                  :version 25 :features #{}}
        after    (-> before (update :selrect grc/make-rect) cts/create-shape)
        redo     [(replacement after)
                  {:type :patch-file-context :add-features ["fdata/shape-data-type"]}
                  {:type :mod-obj :page-id page-id :id shape-id
                   :operations [{:type :set :attr :name :val "Renamed"}]}]
        replay   #(changes/process-file-changes file % :exact)
        expected (replay redo)
        json     (replay (json-roundtrip redo))
        transit  (replay (-> redo transit/encode-str transit/decode-str))]
    (t/is (= expected json transit))
    (t/is (= "Renamed" (get-in json (conj path :name))))
    (t/is (= #{"fdata/shape-data-type"} (:features json)))
    (t/is (cts/shape? (get-in json path)))
    (t/is (grc/rect? (get-in json (conj path :selrect))))))

(t/deftest historical-geometry-and-collections-keep-their-types
  (let [value {:id shape-id :type :path
               :content (path/from-plain [{:command :move-to :params {:x 0 :y 1}}
                                          {:command :line-to :params {:x 2 :y 3}}])
               :fills (fills/from-plain [{:fill-color "#abcdef" :fill-opacity 1}])
               :transform (gmt/matrix)
               :points [(gpt/point 1 2) (gpt/point 3 4)]
               :shapes (list shape-id page-id)
               :plugin-data {:literal (d/ordered-set page-id shape-id) :nested [{:value-kind "map"}]}}
        [decoded] (json-roundtrip [(replacement value)])
        result    (:value decoded)]
    (t/is (= value result))
    (t/is (path/content? (:content result)))
    (t/is (fills/fills? (:fills result)))
    (t/is (gmt/matrix? (:transform result)))
    (t/is (every? gpt/point? (:points result)))
    (t/is (list? (:shapes result)))
    (t/is (= [page-id shape-id] (vec (get-in result [:plugin-data :literal]))))))

(t/deftest tokens-library-and-status-retain-order-and-identity
  (let [stamp   (ct/inst "2026-12-18T13:05:26.125Z")
        token   (ctob/make-token :id uuid/zero :name "size" :type :dimensions :value "4px" :modified-at stamp)
        first   (ctob/make-token-set :id page-id :name "Zebra" :modified-at stamp
                                     :tokens (d/ordered-map "size" token))
        second  (ctob/make-token-set :id shape-id :name "Alpha" :modified-at stamp
                                     :tokens (d/ordered-map "size" (assoc token :value "8px")))
        lib     (-> (ctob/make-tokens-lib) (ctob/add-set first) (ctob/add-set second))
        status  (ctos/make-tokens-status :active-set-ids #{page-id shape-id})
        changes [{:type :patch-data :set {:tokens-lib lib :tokens-status status}
                  :remove [:own-tokens-status]}]
        [decoded] (json-roundtrip changes)
        actual   (get-in decoded [:set :tokens-lib])
        active   (get-in decoded [:set :tokens-status])]
    (t/is (ctob/tokens-lib? actual))
    (t/is (= ["Zebra" "Alpha"] (mapv ctob/get-name (ctob/get-sets actual))))
    (t/is (= [page-id shape-id] (mapv ctob/get-id (ctob/get-sets actual))))
    (t/is (= (datafy lib) (datafy actual)))
    (t/is (ctos/tokens-status? active))
    (t/is (= (datafy status) (datafy active)))))

(t/deftest rejects-retired-namespaced-discriminants
  (t/is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core.ExceptionInfo)
                          #"Invalid Change JSON"
                          (codec/decode-changes [{:type "revision/patch-entry"}]))))

(t/deftest rejects-overly-deep-open-values-before-schema-decoding
  (let [deep (reduce (fn [v _] [v]) false (range 150))
        wire [{:type "mod-obj" :page-id (str page-id) :id (str shape-id)
               :operations [{:type "set" :attr "plugin-data" :val deep}]}]]
    (t/is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core.ExceptionInfo)
                            #"Invalid Change JSON"
                            (codec/decode-changes wire)))))

(t/deftest rejects-values-outside-the-model
  (let [unknown #?(:clj (Object.) :cljs #js {:opaque "object"})
        changes [(replacement {:id shape-id :type :rect :plugin-data {:extra unknown}})]]
    (t/is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core.ExceptionInfo)
                            #"Invalid Change JSON"
                            (codec/encode-changes changes)))))
