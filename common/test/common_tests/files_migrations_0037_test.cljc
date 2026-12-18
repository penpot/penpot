;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files-migrations-0037-test
  (:require
   [app.common.files.migrations :as cfm]
   [app.common.files.revision-replay :as replay]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.rect :as grc]
   [app.common.transit :as transit]
   [app.common.types.file :as ctf]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

;; ======================================================================
;; 0037-fix-shape-svg-attrs-and-defs
;; Stored svg attribute keys are kebab-case (issue #11947). Old birth and
;; the cleaner era stored camelCase React prop names, which the v3 reader
;; kebab-ized on import beyond repair. This migration converts them with
;; the same birth transforms: `:svg-attrs` and `:svg-defs` node attrs go
;; through the whitelist+kebab transform, svg-raw `:content` attrs are
;; kebab-ized spelling-only. It replaces "0021-fix-shape-svg-attrs" and
;; "0035-fix-shape-svg-attrs-and-defs" (ids withdrawn): files that
;; recorded either migrate again through this one.
;; ======================================================================

(def ^:private migration-id
  "0037-fix-shape-svg-attrs-and-defs-v2")

(defn- make-shape
  [shape-id shape]
  (assoc shape :id shape-id))

(defn- camel-shape
  [shape-id]
  (make-shape shape-id
              {:type :rect
               :svg-attrs {:fillRule "evenodd"
                           :stroke-width "2"
                           :stroke-style "dotted"
                           :data-foo "drop-me"}}))

(defn- camel-defs
  []
  {"g1" {:tag :linearGradient
         :attrs {:id "g1"
                 :gradientUnits "userSpaceOnUse"
                 :xlink:href "#base"
                 :data-x "drop-me"}
         :content [{:tag :stop
                    :attrs {:offset "0"
                            :stopColor "#ffffff"}
                    :content []}]}})

(t/deftest migration-0037-converts-camel-svg-attrs-to-kebab-in-pages
  (let [shape-id (uuid/next)
        page-id  (uuid/next)
        data     {:pages-index
                  {page-id
                   {:objects
                    {shape-id (camel-shape shape-id)}}}}
        data'    (cfm/migrate-data data migration-id)
        attrs    (get-in data' [:pages-index page-id :objects shape-id :svg-attrs])
        redo     (cfm/emit-migration data migration-id)
        payload  (-> {:commits [{:redo-changes redo}]} transit/encode-str transit/decode-str)]
    (t/is (= [{:type :patch-entry :op :modify :id shape-id :page-id page-id :set {:svg-attrs attrs}}] redo))
    (t/is (= data' (:data (replay/apply-revision {:data data} payload))))
    (t/is (= [] (cfm/emit-migration data' migration-id)))
    (t/is (= "evenodd" (:fill-rule attrs)))
    (t/is (= "2" (:stroke-width attrs)))
    (t/is (= "dotted" (:stroke-style attrs)) "penpot-extra-attrs survive")
    (t/is (not (contains? attrs :data-foo)) "unknown attrs are dropped")
    (t/is (not (contains? attrs :fillRule)) "no camel keys survive")))

(t/deftest migration-0037-converts-camel-svg-attrs-to-kebab-in-components
  (let [shape-id     (uuid/next)
        component-id (uuid/next)
        data         {:components
                      {component-id
                       {:objects
                        {shape-id (camel-shape shape-id)}}}}
        data'        (cfm/migrate-data data migration-id)
        attrs        (get-in data' [:components component-id :objects shape-id :svg-attrs])]
    (t/is (= "evenodd" (:fill-rule attrs)))
    (t/is (not (contains? attrs :fillRule)) "no camel keys survive")))

(t/deftest migration-0037-normalizes-def-node-attrs
  (let [shape-id (uuid/next)
        page-id  (uuid/next)
        data     {:pages-index
                  {page-id
                   {:objects
                    {shape-id (make-shape shape-id
                                          {:type :rect
                                           :svg-defs (camel-defs)})}}}}
        data'    (cfm/migrate-data data migration-id)
        grad     (get-in data' [:pages-index page-id :objects shape-id :svg-defs "g1"])]
    (t/is (= :linearGradient (:tag grad)) "tags are untouched")
    (t/is (= "g1" (get-in grad [:attrs :id])) ":id survives")
    (t/is (= "userSpaceOnUse" (get-in grad [:attrs :gradient-units])))
    (t/is (= "#base" (get-in grad [:attrs :xlink-href])))
    (t/is (not (contains? (:attrs grad) :data-x)) "unknown def attrs are dropped")
    (t/is (= "#ffffff" (get-in grad [:content 0 :attrs :stop-color]))
          "nested stops are normalized")))

(t/deftest migration-0037-kebabizes-content-spelling-only
  (let [shape-id (uuid/next)
        page-id  (uuid/next)
        raw-id   (uuid/next)
        data     {:pages-index
                  {page-id
                   {:objects
                    {shape-id (make-shape shape-id
                                          {:type :path
                                           :content [{:marker "untouched"}]})
                     raw-id (make-shape raw-id
                                        {:type :svg-raw
                                         :content {:tag :g
                                                   :attrs {:strokeWidth "2"
                                                           :data-foo "keep-me"}
                                                   :content [{:tag :path
                                                              :attrs {:strokeLinecap "round"}
                                                              :content []}]}})}}}}
        data'    (cfm/migrate-data data migration-id)
        path     (get-in data' [:pages-index page-id :objects shape-id])
        raw      (get-in data' [:pages-index page-id :objects raw-id])
        content  (:content raw)]
    (t/is (= [{:marker "untouched"}] (:content path))
          "non-svg-raw content is untouched")
    (t/is (= "2" (get-in content [:attrs :stroke-width])))
    (t/is (= "keep-me" (get-in content [:attrs :data-foo]))
          "unknown content keys survive")
    (t/is (= "round" (get-in content [:content 0 :attrs :stroke-linecap])))))

(defn- string-tag-defs
  []
  {:a {:tag "mask"
       :attrs {:id "a" :maskUnits "userSpaceOnUse"}
       :content [{:tag "rect"
                  :attrs {:width "10" :height "10" :fill "#FFF"}
                  :content []}]}})

(defn- string-tag-content
  []
  {:tag "g"
   :attrs {}
   :content [{:tag "text"
              :attrs {:fontSize "12"}
              :content ["Hi"]}
             {:tag "style"
              :attrs nil
              :content [".a{fill:red}"]}]})

(t/deftest migration-0037-keywordizes-string-tags
  (let [shape-id (uuid/next)
        raw-id   (uuid/next)
        page-id  (uuid/next)
        data     {:pages-index
                  {page-id
                   {:objects
                    {shape-id (make-shape shape-id
                                          {:type :rect
                                           :svg-defs (string-tag-defs)})
                     raw-id   (make-shape raw-id
                                          {:type :svg-raw
                                           :content (string-tag-content)})}}}}
        data'    (cfm/migrate-data data migration-id)
        mask     (get-in data' [:pages-index page-id :objects shape-id :svg-defs :a])
        content  (get-in data' [:pages-index page-id :objects raw-id :content])]
    (t/is (= :mask (:tag mask)))
    (t/is (= :rect (get-in mask [:content 0 :tag])) "nested def tags too")
    (t/is (= "userSpaceOnUse" (get-in mask [:attrs :mask-units])))
    (t/is (= :g (:tag content)))
    (t/is (= :text (get-in content [:content 0 :tag])) "nested content tags too")
    (t/is (= ["Hi"] (get-in content [:content 0 :content])))
    (t/is (= {} (get-in content [:content 1 :attrs])) "nil attrs become an empty map")
    (t/is (= data' (cfm/migrate-data data' migration-id)) "re-running is stable")))

(t/deftest migration-0037-string-tag-file-passes-file-validation
  ;; `migrate-file` validates the whole file data after migrating: a file
  ;; with string node tags or nil node attrs must come out valid, or it
  ;; cannot be opened.
  (let [rect-id (uuid/next)
        raw-id  (uuid/next)
        file    (ctf/make-file {:name "String svg tags"})
        page-id (first (get-in file [:data :pages]))
        rect    (-> (cts/setup-shape {:id rect-id :type :rect :name "rect"})
                    (assoc :svg-defs (string-tag-defs)))
        raw     (-> (cts/setup-shape {:id raw-id :type :svg-raw :name "raw"})
                    (assoc :content (string-tag-content)))
        file    (-> file
                    (assoc :migrations (disj cfm/available-migrations migration-id))
                    (update-in [:data :pages-index page-id :objects] assoc rect-id rect raw-id raw)
                    (update-in [:data :pages-index page-id :objects uuid/zero :shapes] conj rect-id raw-id))
        file'   (cfm/migrate-file file {})]
    (t/is (= :mask (get-in file' [:data :pages-index page-id :objects rect-id :svg-defs :a :tag])))
    (t/is (= :g (get-in file' [:data :pages-index page-id :objects raw-id :content :tag])))))

(t/deftest migration-0037-drops-map-valued-svg-attrs
  ;; Files exported by old Penpot versions hold maps where an svg attr
  ;; value should be, such as a `:filter` that once read
  ;; `url(#filter_2)`. The closed `:svg-attrs` schema admits scalars
  ;; only, so `migrate-file` must drop them or the file cannot be
  ;; imported or opened. The values below are copied from the
  ;; "Avataaars" and "Tutorial for beginners" templates.
  (let [shape-id (uuid/next)
        file     (ctf/make-file {:name "Map-valued svg attrs"})
        page-id  (first (get-in file [:data :pages]))
        shape    (-> (cts/setup-shape {:id shape-id :type :rect :name "rect"})
                     (assoc :svg-attrs {:fillRule "evenodd"
                                        :filter {(keyword "{") "{ \"url(#filter_2) nil}\""}
                                        :mask {(keyword "url(-filter0-d-16837-160)") nil}
                                        :style {:fill "red"
                                                :filter {:a "b"}}}))
        file     (-> file
                     (assoc :migrations (disj cfm/available-migrations migration-id))
                     (update-in [:data :pages-index page-id :objects] assoc shape-id shape)
                     (update-in [:data :pages-index page-id :objects uuid/zero :shapes] conj shape-id))
        file'    (cfm/migrate-file file {})
        attrs    (get-in file' [:data :pages-index page-id :objects shape-id :svg-attrs])]
    (t/is (= {:fill-rule "evenodd" :style {:fill "red"}} attrs)
          "map values are dropped, scalars are kept")))

(t/deftest migration-0037-turns-plain-map-svg-transform-into-matrix
  ;; The svg defs renderer multiplies `:svg-transform` as a matrix; a
  ;; plain map there renders as `matrix(NaN, ...)`.
  (let [plain-id  (uuid/next)
        matrix-id (uuid/next)
        page-id   (uuid/next)
        data      {:pages-index
                   {page-id
                    {:objects
                     {plain-id  (make-shape plain-id
                                            {:type :path
                                             :svg-transform {:a 1.0 :b 0.0 :c 0.0 :d 1.0 :e 10.0 :f 20.0}})
                      matrix-id (make-shape matrix-id
                                            {:type :path
                                             :svg-transform (gmt/matrix 2 0 0 2 0 0)})}}}}
        data'     (cfm/migrate-data data migration-id)
        plain'    (get-in data' [:pages-index page-id :objects plain-id :svg-transform])
        matrix'   (get-in data' [:pages-index page-id :objects matrix-id :svg-transform])]
    (t/is (gmt/matrix? plain'))
    (t/is (= (gmt/matrix 1 0 0 1 10 20) plain'))
    (t/is (= (gmt/matrix 2 0 0 2 0 0) matrix') "matrices are left as they are")
    (t/is (= data' (cfm/migrate-data data' migration-id)) "re-running is stable")))

(t/deftest migration-0037-leaves-kebab-files-equal
  (let [shape-id (uuid/next)
        page-id  (uuid/next)
        data     {:pages-index
                  {page-id
                   {:objects
                    {shape-id (make-shape shape-id
                                          {:type :rect
                                           :svg-attrs {:fill-rule "evenodd"
                                                       :stroke-width "2"}
                                           :svg-defs {"g1" {:tag :linearGradient
                                                            :attrs {:id "g1"
                                                                    :gradient-units "userSpaceOnUse"}
                                                            :content []}}})}}}}
        data'    (cfm/migrate-data data migration-id)]
    (t/is (= data data') "kebab is a fixed point")))

(t/deftest migration-0037-is-idempotent
  (let [shape-id (uuid/next)
        page-id  (uuid/next)
        data     {:pages-index
                  {page-id
                   {:objects
                    {shape-id (camel-shape shape-id)}}}}
        data'    (cfm/migrate-data data migration-id)]
    (t/is (= data' (cfm/migrate-data data' migration-id)))))

(t/deftest migration-0037-normalizes-flat-svg-viewbox-to-rect
  ;; Carried over from the withdrawn 0021: legacy files hold
  ;; `:svg-viewbox` as a plain map instead of a rect record.
  (let [shape-id (uuid/next)
        page-id  (uuid/next)
        data     {:pages-index
                  {page-id
                   {:objects
                    {shape-id (make-shape shape-id
                                          {:type :rect
                                           :svg-viewbox {:x 1 :y 2 :width 3 :height 4}})}}}}
        data'    (cfm/migrate-data data migration-id)
        viewbox  (get-in data' [:pages-index page-id :objects shape-id :svg-viewbox])]
    (t/is (grc/rect? viewbox) "flat viewbox becomes a rect record")
    (t/is (= 1 (:x viewbox)))
    (t/is (= 2 (:y viewbox)))
    (t/is (= 3 (:width viewbox)))
    (t/is (= 4 (:height viewbox)))
    (t/is (= data' (cfm/migrate-data data' migration-id))
          "re-running is stable")))

(t/deftest migration-0037-passes-non-maps-through
  (let [shape-id (uuid/next)
        page-id  (uuid/next)
        data     {:pages-index
                  {page-id
                   {:objects
                    {shape-id (make-shape shape-id
                                          {:type :rect
                                           :svg-attrs "junk"
                                           :svg-defs "junk"})}}}}
        data'    (cfm/migrate-data data migration-id)
        shape    (get-in data' [:pages-index page-id :objects shape-id])]
    (t/is (= "junk" (:svg-attrs shape)) "non-maps reach validation untouched")
    (t/is (= "junk" (:svg-defs shape)))))

(t/deftest migration-0037-junk-viewbox-becomes-default-rect
  ;; Unlike `:svg-attrs`/`:svg-defs` (passed through to validation),
  ;; `:svg-viewbox` goes through `make-rect`, which does not throw on
  ;; junk: it falls back to the default rect. Inherited from 0021.
  (let [shape-id (uuid/next)
        page-id  (uuid/next)
        data     {:pages-index
                  {page-id
                   {:objects
                    {shape-id (make-shape shape-id
                                          {:type :rect
                                           :svg-viewbox "junk"})}}}}
        data'    (cfm/migrate-data data migration-id)
        viewbox  (get-in data' [:pages-index page-id :objects shape-id :svg-viewbox])]
    (t/is (grc/rect? viewbox) "junk viewbox becomes a rect, not an error")
    (t/is (= 0 (:x viewbox)))
    (t/is (= 0.01 (:width viewbox)))))

(t/deftest migration-0037-reruns-for-files-that-recorded-withdrawn-0021
  ;; A file that recorded the withdrawn "0021-fix-shape-svg-attrs" (and
  ;; everything else current) still needs migration: 0021 left
  ;; `available-migrations`, which re-arms it for 0037.
  (let [shape-id (uuid/next)
        file     (ctf/make-file {:name "Legacy camel svg attrs"})
        page-id  (first (get-in file [:data :pages]))
        shape    (-> (cts/setup-shape {:id shape-id :type :rect})
                     (assoc :svg-attrs {:fillRule "evenodd"}))
        file     (-> file
                     (assoc :migrations (-> cfm/available-migrations
                                            (disj migration-id)
                                            (conj "0021-fix-shape-svg-attrs")))
                     (assoc-in [:data :pages-index page-id :objects shape-id] shape))
        file'    (cfm/migrate-file file {})]
    (t/is (cfm/need-migration? file) "new migration detected")
    (t/is (not (cfm/need-migration? file')) "new migration recorded")
    (t/is (contains? (:migrations file') migration-id) "migration id persisted")
    (t/is (not (contains? cfm/available-migrations "0021-fix-shape-svg-attrs"))
          "the withdrawn 0021 id stays out of available-migrations")
    (t/is (= "evenodd"
             (get-in file' [:data :pages-index page-id :objects shape-id :svg-attrs :fill-rule]))
          "migration repaired file data before schema validation")))

(t/deftest migration-0037-reruns-for-files-that-recorded-withdrawn-0035
  ;; A file that recorded 0035 holds camelCase keys when a client that
  ;; loaded it before 0035 ran saved them afterwards (#13107). 0035 also
  ;; left `available-migrations`, so 0037 must run on it again.
  (let [shape-id (uuid/next)
        file     (ctf/make-file {:name "Legacy camel svg attrs"})
        page-id  (first (get-in file [:data :pages]))
        shape    (-> (cts/setup-shape {:id shape-id :type :rect})
                     (assoc :svg-attrs {:fillRule "evenodd"}))
        file     (-> file
                     (assoc :migrations (-> cfm/available-migrations
                                            (disj migration-id)
                                            (conj "0035-fix-shape-svg-attrs-and-defs")))
                     (assoc-in [:data :pages-index page-id :objects shape-id] shape))
        file'    (cfm/migrate-file file {})]
    (t/is (cfm/need-migration? file) "new migration detected")
    (t/is (not (cfm/need-migration? file')) "new migration recorded")
    (t/is (contains? (:migrations file') migration-id) "migration id persisted")
    (t/is (not (contains? cfm/available-migrations "0035-fix-shape-svg-attrs-and-defs"))
          "the withdrawn 0035 id stays out of available-migrations")
    (t/is (= "evenodd"
             (get-in file' [:data :pages-index page-id :objects shape-id :svg-attrs :fill-rule]))
          "migration repaired file data before schema validation")))

;; Files written before 2.20 can hold svg nodes that the closed node
;; schemas reject: nodes without a tag, `nil` or numbers among the
;; children, extra keys in a def node or a def without `:attrs`. Before
;; 2.20 `:svg-defs` and svg-raw `:content` were open maps, so those files
;; loaded; the migration must drop what no renderer can draw, or the
;; file cannot be opened.

(defn- malformed-defs
  []
  {"no-attrs"   {:tag :linearGradient
                 :content [{:tag :stop}]}
   "extra-key"  {:tag :clipPath :attrs {} :id "extra-key" :content nil}
   "bad-kids"   {:tag :g
                 :attrs {}
                 :content [nil 1 {:attrs {}} "text" {:tag :rect}]}
   "no-tag"     {:attrs {:id "no-tag"}}
   "nil-node"   nil
   ;; An uploaded svg whose root has an id stored the whole upload data
   ;; as a def, as seen in production files after 2.20.0.
   "Ebene_1"    {:tag :svg
                 :attrs {:id "Ebene_1" :viewBox "0 0 512 512"}
                 :content [{:tag :path :attrs {:d "M0 0"}}]
                 :name "Jahresabschluss"
                 :x 1076 :y 3032 :width 512 :height 512
                 :offset-x 0 :offset-y 0 :image-data {}}})

(defn- malformed-content
  []
  {:tag :g
   :attrs {:strokeWidth "2"}
   :content [nil 2 {:attrs {}} {:tag :rect :data "kept"} "text"]})

(t/deftest migration-0037-drops-malformed-svg-nodes
  (let [rect-id  (uuid/next)
        raw-id   (uuid/next)
        bare-id  (uuid/next)
        page-id  (uuid/next)
        data     {:pages-index
                  {page-id
                   {:objects
                    {rect-id (make-shape rect-id {:type :rect :svg-defs (malformed-defs)})
                     raw-id  (make-shape raw-id {:type :svg-raw :content (malformed-content)})
                     bare-id (make-shape bare-id {:type :svg-raw :content {:attrs {}}})}}}}
        data'    (cfm/migrate-data data migration-id)
        objects  (get-in data' [:pages-index page-id :objects])
        defs     (get-in objects [rect-id :svg-defs])
        content  (get-in objects [raw-id :content])]
    (t/is (= #{"no-attrs" "extra-key" "bad-kids" "Ebene_1"} (set (keys defs)))
          "defs without a node or a tag are dropped")
    (t/is (= {:tag :svg
              :attrs {:id "Ebene_1" :view-box "0 0 512 512"}
              :content [{:tag :path :attrs {:d "M0 0"}}]}
             (get defs "Ebene_1"))
          "an svg root stored as a def keeps only its node keys")
    (t/is (= {} (get-in defs ["no-attrs" :attrs])) "a missing :attrs becomes an empty map")
    (t/is (= {} (get-in defs ["no-attrs" :content 0 :attrs]))
          "nested nodes get an empty :attrs too")
    (t/is (= {:tag :clipPath :attrs {} :content []} (get defs "extra-key"))
          "def nodes keep only :tag, :attrs and :content")
    (t/is (= ["text" {:tag :rect :attrs {}}] (get-in defs ["bad-kids" :content]))
          "children that are not text or tagged nodes are dropped")
    (t/is (= "2" (get-in content [:attrs :stroke-width])))
    (t/is (= [{:tag :rect :data "kept"} "text"] (:content content))
          "content nodes drop bad children and keep unknown keys")
    (t/is (not (contains? (get objects bare-id) :content))
          "an svg-raw left without a node loses its :content")
    (t/is (= data' (cfm/migrate-data data' migration-id)) "re-running is stable")))

(t/deftest migration-0037-malformed-svg-file-passes-file-validation
  ;; `migrate-file` validates the whole file data after migrating; these
  ;; files failed to open in 2.20.0.
  (let [rect-id (uuid/next)
        raw-id  (uuid/next)
        file    (ctf/make-file {:name "Malformed svg nodes"})
        page-id (first (get-in file [:data :pages]))
        rect    (-> (cts/setup-shape {:id rect-id :type :rect :name "rect"})
                    (assoc :svg-defs (malformed-defs)))
        raw     (-> (cts/setup-shape {:id raw-id :type :svg-raw :name "raw"})
                    (assoc :content (malformed-content)))
        file    (-> file
                    (assoc :migrations (disj cfm/available-migrations migration-id))
                    (update-in [:data :pages-index page-id :objects] assoc rect-id rect raw-id raw)
                    (update-in [:data :pages-index page-id :objects uuid/zero :shapes] conj rect-id raw-id))
        file'   (cfm/migrate-file file {})]
    (t/is (contains? (:migrations file') migration-id))
    (t/is (= :g (get-in file' [:data :pages-index page-id :objects raw-id :content :tag])))))

(t/deftest migration-0037-v2-reruns-for-files-that-recorded-withdrawn-0037
  ;; Files that recorded the first 0037 can still hold svg nodes the
  ;; closed schema rejects; v2 replaces it, so it must run on them again.
  (let [shape-id (uuid/next)
        file     (ctf/make-file {:name "Svg root stored as a def"})
        page-id  (first (get-in file [:data :pages]))
        shape    (-> (cts/setup-shape {:id shape-id :type :rect})
                     (assoc :svg-defs (select-keys (malformed-defs) ["Ebene_1"])))
        file     (-> file
                     (assoc :migrations (-> cfm/available-migrations
                                            (disj migration-id)
                                            (conj "0037-fix-shape-svg-attrs-and-defs")))
                     (assoc-in [:data :pages-index page-id :objects shape-id] shape))
        file'    (cfm/migrate-file file {})]
    (t/is (cfm/need-migration? file) "new migration detected")
    (t/is (not (cfm/need-migration? file')) "new migration recorded")
    (t/is (not (contains? cfm/available-migrations "0037-fix-shape-svg-attrs-and-defs"))
          "the withdrawn 0037 id stays out of available-migrations")
    (t/is (= #{:tag :attrs :content}
             (set (keys (get-in file' [:data :pages-index page-id :objects shape-id :svg-defs "Ebene_1"]))))
          "migration repaired file data before schema validation")))
