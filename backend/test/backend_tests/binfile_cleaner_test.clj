;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.binfile-cleaner-test
  (:require
   [app.binfile.cleaner :as cleaner]
   [app.common.files.changes :as cpc]
   [app.common.files.revision-replay :as replay]
   [app.common.geom.matrix :as gmt]
   [app.common.schema :as sm]
   [app.common.transit :as transit]
   [app.common.types.file :as ctf]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.features.file-revisions :as frev]
   [app.storage :as sto]
   [app.util.blob :as blob]
   [app.util.pointer-map :as pmap]
   [clojure.test :as t]))

(defn- make-clean-file
  []
  (let [file-id (uuid/next)]
    {:id file-id :revn 12 :vern 0 :data (ctf/make-file-data file-id)}))

(defn- root-path
  [file]
  [:data :pages-index (first (get-in file [:data :pages])) :objects uuid/zero])

(defn- encode-revision
  [file redo]
  (blob/encode {:commits [{:id (uuid/next) :base-revn (:revn file)
                           :undo-group nil :tags [] :redo-changes redo}]}))

(defn- unexpected-read
  [& _]
  (throw (ex-info "Cleaner redo must replay without cleaning or loading data" {})))

(t/deftest emits-only-affected-page-and-stored-component-objects
  (let [file          (make-clean-file)
        page-id       (first (get-in file [:data :pages]))
        component-id  (uuid/next)
        frame-id      (uuid/next)
        clean-id      (uuid/next)
        stored-id     (uuid/next)
        color-id      (uuid/next)
        valid-id      (uuid/next)
        matrix        (gmt/matrix 1 0 0 1 10 20)
        root          (root-path file)
        page-objects  [:data :pages-index page-id :objects]
        stored        [:data :components component-id :objects]
        root-shape    (assoc (get-in file root) :shapes [frame-id clean-id])
        page-shape    (cts/setup-shape {:type :frame :id frame-id :name "Flex frame"
                                        :parent-id uuid/zero :frame-id uuid/zero
                                        :layout :flex :layout-flex-dir :row-reverse
                                        :touched #{:name-group}
                                        :shadow [{:color {:id color-id :color "#123456"}}
                                                 {:color {:color "#345678"}}
                                                 {:color {:id valid-id :color "#567890"}}]})
        stored-shape  (cts/setup-shape {:type :frame :id stored-id :name "Stored frame"
                                        :layout :flex :layout-flex-dir :column-reverse
                                        :svg-transform matrix})
        expected      (-> file
                          (assoc-in root root-shape)
                          (assoc-in (conj page-objects frame-id) page-shape)
                          (assoc-in (conj page-objects clean-id)
                                    (cts/setup-shape {:type :rect :id clean-id :name "Unchanged"
                                                      :parent-id uuid/zero :frame-id uuid/zero}))
                          (assoc-in [:data :components component-id]
                                    {:id component-id :name "Stored component"
                                     :deleted true :main-instance-id stored-id
                                     :objects {stored-id stored-shape}}))
        base          (-> expected
                          (update-in root assoc :parent-id frame-id :frame-id frame-id
                                     :selrect nil :points [])
                          (assoc-in (conj page-objects nil) nil)
                          (update-in (conj page-objects frame-id)
                                     #(-> %
                                          (assoc :layout-flex-dir :reverse-row)
                                          (assoc-in [:shadow 0 :color :id] (str color-id))
                                          (assoc-in [:shadow 1 :color :id] "not a uuid")))
                          (assoc-in (conj stored nil) nil)
                          (update-in (conj stored stored-id) assoc
                                     :layout-flex-dir :reverse-column
                                     :svg-transform (into {} matrix)))
        redo          (cleaner/emit-clean-file-changes base)
        bytes         (encode-revision base redo)
        decoded       (blob/decode bytes)
        result        (replay/apply-revision base decoded)]
    (t/is (= expected (cleaner/clean-file base) result))
    (t/is (= #{[page-id uuid/zero] [page-id frame-id] [page-id nil]
               [component-id stored-id] [component-id nil]}
             (into #{} (map (juxt #(or (:page-id %) (:component-id %)) :id)) redo)))
    (t/is (= 5 (count redo)))
    (t/is (every? #(= :patch-entry (:type %)) redo))
    (t/is (cts/shape? (get-in result root)))
    (t/is (gmt/matrix? (get-in result (conj stored stored-id :svg-transform))))
    (t/is (= redo (:changes (frev/decode-public-projection {:replay-vern 0} bytes 1048576))))
    (t/is (= [] (cleaner/emit-clean-file-changes result)))))

(t/deftest round-trips-a-plain-root-as-a-shape
  (let [expected (make-clean-file)
        root     (root-path expected)
        base     (update-in expected root #(into {} %))
        redo     (cleaner/emit-clean-file-changes base)
        result   (replay/apply-revision base (blob/decode (encode-revision base redo)))]
    (t/is (not (cts/shape? (get-in base root))))
    (t/is (= expected (cleaner/clean-file base) result))
    (t/is (cts/shape? (get-in result root)))
    (t/is (= [{:type :patch-entry :op :replace :page-id (nth root 2) :id uuid/zero
               :value (get-in expected root)}]
             redo))
    (t/is (= [] (cleaner/emit-clean-file-changes result)))))

(defn- assert-shadow-vector-round-trip
  [base object-path unchanged-path shadow]
  (let [redo       (cleaner/emit-clean-file-changes base)
        clean      (cleaner/clean-file base)
        bytes      (encode-revision base redo)
        replayed   (replay/apply-revision base (blob/decode bytes))
        shadow-at  (conj object-path :shadow)
        valid?     (sm/validator ctf/schema:data)]
    (t/is (list? (get-in base shadow-at)))
    (t/is (= [(peek object-path)] (mapv :id redo)))
    (t/is (= [{:shadow [shadow]}] (mapv :set redo)))
    (t/is (= [shadow] (get-in clean shadow-at) (get-in replayed shadow-at)))
    (t/is (vector? (get-in clean shadow-at)))
    (t/is (vector? (get-in replayed shadow-at)))
    (t/is (= (get-in base unchanged-path) (get-in clean unchanged-path) (get-in replayed unchanged-path)))
    (t/is (valid? (:data clean)))
    (t/is (valid? (:data replayed)))
    (t/is (= redo (:changes (frev/decode-public-projection {:replay-vern 0} bytes 1048576))))
    (t/is (= [] (cleaner/emit-clean-file-changes replayed)))))

(defn- make-shadow
  []
  {:id (uuid/next) :style :drop-shadow :offset-x 1 :offset-y 2 :blur 3
   :spread 4 :hidden false :color {:color "#123456" :opacity 0.5}})

(t/deftest emits-only-the-shadow-list-conversion-on-a-page
  (let [file       (make-clean-file)
        page-id    (first (get-in file [:data :pages]))
        objects    [:data :pages-index page-id :objects]
        legacy-id  (uuid/next)
        current-id (uuid/next)
        shadow     (make-shadow)
        rect       (fn [id shadows]
                     (cts/setup-shape {:id id :type :rect :parent-id uuid/zero
                                       :frame-id uuid/zero :shadow shadows}))
        base       (-> file
                       (assoc-in (conj objects uuid/zero :shapes) [legacy-id current-id])
                       (assoc-in (conj objects legacy-id) (rect legacy-id (list shadow)))
                       (assoc-in (conj objects current-id) (rect current-id [shadow])))]
    (assert-shadow-vector-round-trip base (conj objects legacy-id) (conj objects current-id) shadow)))

(t/deftest emits-only-the-shadow-list-conversion-in-a-stored-component
  (let [file         (make-clean-file)
        page-id      (first (get-in file [:data :pages]))
        component-id (uuid/next)
        root-id      (uuid/next)
        child-id     (uuid/next)
        shadow       (make-shadow)
        root         (cts/setup-shape {:id root-id :type :frame :shapes [child-id]
                                       :parent-id uuid/zero :frame-id uuid/zero :shadow [shadow]})
        child        (cts/setup-shape {:id child-id :type :rect :parent-id root-id
                                       :frame-id root-id :shadow (list shadow)})
        path         [:data :components component-id]
        objects      (conj path :objects)
        base         (assoc-in file path {:id component-id :name "Stored" :path "" :deleted true
                                          :main-instance-id root-id :main-instance-page page-id
                                          :objects {root-id root child-id child}})]
    (assert-shadow-vector-round-trip base (conj objects child-id) (conj objects root-id) shadow)))

(t/deftest canonical-root-nil-cleanup-has-a-complete-projection-only-with-proof
  (let [file     (make-clean-file)
        root     (root-path file)
        expected (-> file
                     (assoc-in [:data :options :legacy-nil] nil)
                     (assoc-in [:data :legacy-flag] false)
                     (assoc :legacy-envelope nil :storage-object-id (uuid/next)))
        base     (-> expected
                     (assoc-in (conj root :frame-id) nil)
                     (update :data assoc :recent-colors nil :components nil))
        redo     (cleaner/emit-clean-file-changes base)
        bytes    (encode-revision base redo)
        payload  (blob/decode bytes)
        result   (binding [pmap/*load-fn* unexpected-read]
                   (with-redefs [cleaner/clean-file unexpected-read
                                 cleaner/clean-shape-post-decode unexpected-read
                                 sto/get-object unexpected-read
                                 sto/get-object-bytes-bounded unexpected-read]
                     (replay/apply-revision base payload)))]
    (t/is (= expected (cleaner/clean-file base) result))
    (t/is (= redo (get-in payload [:commits 0 :redo-changes])))
    (t/is (every? cpc/resolved-change? redo))
    (t/is (every? cpc/valid-change? redo))
    (t/is (= {:type :patch-data :remove-nil #{:recent-colors :components}}
             (update (peek redo) :remove-nil set)))
    (t/is (not-any? transit/pointer? (tree-seq coll? seq redo)))
    (t/is (not-any? #{(:storage-object-id base)} (tree-seq coll? seq redo)))
    (t/is (= redo (:changes (frev/decode-public-projection {:replay-vern 0} bytes 1048576))))
    (t/is (nil? (frev/decode-public-projection nil bytes 1048576)))
    (t/is (= [] (cleaner/emit-clean-file-changes result)))))

(t/deftest root-nil-cleanup-preserves-a-non-nil-value-and-does-not-descend
  (let [base     (-> (make-clean-file)
                     (assoc-in [:data :recent-colors] nil)
                     (assoc-in [:data :options :recent-colors] nil))
        redo     (cleaner/emit-clean-file-changes base)
        payload  (blob/decode (encode-revision base redo))
        non-nil  (assoc-in base [:data :recent-colors] ["#123456"])
        expected (update base :data dissoc :recent-colors)]
    (t/is (= [{:type :patch-data :remove-nil [:recent-colors]}] redo))
    (t/is (not (cpc/valid-change? {:type :patch-data :remove [:recent-colors]})))
    (t/is (not-any? cpc/valid-editor-change? redo))
    (t/is (= expected (replay/apply-revision base payload)))
    (t/is (thrown? clojure.lang.ExceptionInfo (replay/apply-revision non-nil payload)))
    (t/is (thrown? clojure.lang.ExceptionInfo (replay/apply-revision expected payload)))))

(t/deftest emits-no-changes-for-a-clean-file
  (let [clean (make-clean-file)]
    (t/is (= clean (cleaner/clean-file clean)))
    (t/is (= [] (cleaner/emit-clean-file-changes clean)))))
