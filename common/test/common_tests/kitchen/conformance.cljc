;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.kitchen.conformance
  "Checks of Kitchen's conformance suites. The weaver writes a test
  namespace per experiment with data into the woven tree
  (`common/test/kitchen_conformance/`), which calls these checks with
  the experiment's id. They read what the experiment contributes from
  `app.common.kitchen.open`, so they only mean something in a woven
  tree: core has no experiments.

  Each check takes values from the schemas the experiment declares and
  runs them through core's own code: changes, undo, library sync,
  detach, the encodings files travel in, and Kitchen's removal and
  stripping. Not covered here: undo of an experiment's own change types
  (core can't build their inverse), binfile export and import (backend;
  the shape type checks cover the JSON it writes), and data migrations
  (none in v1)."
  (:require
   #?(:clj [app.common.fressian :as fres])
   [app.common.data :as d]
   [app.common.files.changes :as cfc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.validate :as cfv]
   [app.common.json :as json]
   [app.common.kitchen :as kitchen]
   [app.common.kitchen.fallbacks :as fallbacks]
   [app.common.kitchen.installed :as installed]
   [app.common.kitchen.open :as open]
   [app.common.kitchen.runtime :as rt]
   [app.common.logic.libraries :as cll]
   [app.common.logic.shapes :as cls]
   [app.common.schema :as sm]
   [app.common.schema.generators :as sg]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.types.component :as ctk]
   [app.common.types.file :as ctf]
   [app.common.types.fills.impl :as fills.impl]
   [app.common.types.path :as path]
   [app.common.types.shape :as cts]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

;; ---- Helpers

(defn get-contribution
  "Returns what the experiment `id` contributes, as
  `app.common.kitchen.open/get-contributions` gives it, or nil."
  [id]
  (d/seek #(= id (:experiment %)) (open/get-contributions)))

(defn- gen-value
  "Generates a value of `schema`. On the JVM, with a clock of
  milliseconds: fressian keeps no more, as in the browser."
  [schema]
  #?(:clj (binding [ct/*clock* (ct/tick-millis-clock)]
            (sg/generate (sg/generator schema)))
     :cljs (sg/generate (sg/generator schema))))

(defn get-validation-error
  "Returns the message of the first problem core's validation finds in
  `file`, or nil when it is valid."
  [file]
  (try
    (cfv/validate-file-schema! file)
    (cfv/validate-file! file {})
    nil
    (catch #?(:clj Exception :cljs :default) cause
      (str (ex-message cause) " " (pr-str (ex-data cause))))))

(defn- round-trip
  "Returns `value` after the encodings files travel in: transit, and on
  the JVM fressian, which the backend stores files in."
  [value]
  (-> value
      (transit/encode-str)
      (transit/decode-str)
      #?(:clj (-> (fres/encode) (fres/decode)))))

(defn- has-own-data?
  [id value]
  (contains? (kitchen/get-experiment-ids value) id))

(defn- check-contribution
  [id]
  (t/is (some? (get-contribution id))
        (str "the data namespace of " (name id) " defines a contribution")))

(defn- update-shapes
  "Returns changes that apply `update-fn` to the shapes `labels` of the
  current page of `file`, with their undo."
  [file labels update-fn]
  (let [page (thf/current-page file)]
    (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                (into #{} (map thi/id) labels)
                                update-fn
                                (:objects page)
                                {})))

(defn- sync-component
  "Returns `file` after syncing the copies of `:component` with its
  main, as the workspace does after an edit."
  [file]
  (let [changes (cll/generate-sync-file-changes (pcb/empty-changes)
                                                nil
                                                :components
                                                (:id file)
                                                (thi/id :component)
                                                (:id file)
                                                {(:id file) file}
                                                (:id file))]
    (thf/apply-changes file changes)))

(defn- remove-own-data
  [file id]
  (ctf/update-file-data file #(kitchen/remove-experiment-data % #{id})))

(defn- check-removal
  "Checks that removing the experiment `id` from `file`, which holds its
  data, leaves a valid file without any."
  [file id]
  (t/is (has-own-data? id (:data file)) "the file holds the data before removal")
  (let [file' (remove-own-data file id)]
    (t/is (not (has-own-data? id (:data file'))) "removal leaves none of the data")
    (t/is (nil? (get-validation-error file')) "removal leaves a valid file")))

;; ---- Shape attributes

(defn- check-shape-attr
  [id attr {:keys [schema sync-group]}]
  (let [value   (gen-value schema)
        other   (gen-value schema)
        file    (-> (thf/sample-file :file)
                    (tho/add-rect :rect))
        changes (update-shapes file [:rect] #(assoc % attr value))
        file'   (thf/apply-changes file changes {:validate? false})]

    (t/testing "a change sets it and the file stays valid"
      (t/is (= value (get (ths/get-shape file' :rect) attr)))
      (t/is (nil? (get-validation-error file'))))

    (t/testing "the encodings files travel in keep it"
      (t/is (= (ths/get-shape file' :rect)
               (round-trip (ths/get-shape file' :rect)))))

    (t/testing "undo returns the shape to where it was, and redo sets it again"
      (let [undone (thf/apply-undo-changes file' changes)
            redone (thf/apply-changes undone changes)]
        (t/is (= (ths/get-shape file :rect) (ths/get-shape undone :rect)))
        (t/is (= (ths/get-shape file' :rect) (ths/get-shape redone :rect)))))

    (t/testing "a change to a shape another user deleted does nothing"
      (let [gone (ctf/update-file-data
                  file
                  #(cfc/process-changes % [{:type :del-obj
                                            :id (thi/id :rect)
                                            :page-id (thf/current-page-id file)}]))
            gone' (thf/apply-changes gone changes {:validate? false})]
        (t/is (nil? (ths/get-shape gone' :rect)))
        (t/is (nil? (get-validation-error gone')))))

    (t/testing "it has a sync group"
      (t/is (some? sync-group))
      (t/is (= sync-group (get ctk/sync-attrs attr))))

    (t/testing "library sync carries it to copies, and detach keeps it"
      (let [file      (-> (thf/sample-file :file)
                          (tho/add-simple-component-with-copy
                           :component :main-root :main-child :copy-root
                           :copy-root-params {:children-labels [:copy-child]}))
            edited    (thf/apply-changes file (update-shapes file [:main-child] #(assoc % attr value)))
            synced    (sync-component edited)
            page      (thf/current-page synced)
            detach    (cll/generate-detach-instance (-> (pcb/empty-changes nil)
                                                        (pcb/with-page page)
                                                        (pcb/with-objects (:objects page)))
                                                    page
                                                    {(:id synced) synced}
                                                    (thi/id :copy-root))
            detached  (thf/apply-changes synced detach)]
        (t/is (= value (get (ths/get-shape synced :copy-child) attr)))
        (t/is (= value (get (ths/get-shape detached :copy-child) attr)))))

    (t/testing "library sync keeps a value a copy changed"
      (let [file    (-> (thf/sample-file :file)
                        (tho/add-simple-component-with-copy
                         :component :main-root :main-child :copy-root
                         :copy-root-params {:children-labels [:copy-child]}))
            touched (thf/apply-changes file (update-shapes file [:copy-child] #(assoc % attr other)))
            edited  (thf/apply-changes touched (update-shapes touched [:main-child] #(assoc % attr value)))
            synced  (sync-component edited)]
        (when (not= value other)
          (t/is (= other (get (ths/get-shape synced :copy-child) attr))))))

    (t/testing "stripping a change keeps the data out"
      (let [stripped (kitchen/remove-experiment-changes (:redo-changes changes) #{id})
            file''   (ctf/update-file-data file #(cfc/process-changes % stripped))]
        (t/is (not (has-own-data? id stripped)))
        (t/is (not (has-own-data? id (:data file''))))))

    (t/testing "removal"
      (check-removal file' id))))

(defn check-shape-attrs
  "Runs the shape attribute checks for every shape attribute the
  experiment `id` declares."
  [id]
  (check-contribution id)
  (doseq [[attr spec] (:shape-attrs (get-contribution id))]
    (t/testing (str attr)
      (check-shape-attr id attr spec))))

;; ---- Fill attributes

(defn- check-fill-bit
  "An attribute with a `:fill-bit` reaches the renderer in that bit of
  the fill's flags: it must be a boolean, and no experiment earlier in
  the registry may hold the bit."
  [attr {:keys [schema fill-bit]}]
  (t/testing "its fill bit carries it to the renderer"
    (t/is (= :boolean schema)
          (str attr " declares a fill bit, so its schema must be :boolean"))
    (t/is (= fill-bit (get fills.impl/fill-flag-attrs attr))
          (str attr " doesn't hold bit " fill-bit
               ": the bit is outside 0 to 7, or an experiment earlier in the registry holds it"))
    (let [fill {:fill-color "#000000" :fill-opacity 1 attr true}]
      (t/is (true? (get (first (fills.impl/from-plain [fill])) attr))))))

(defn- check-fill-attr
  [id attr {:keys [schema fill-bit] :as spec}]
  (let [value   (gen-value schema)
        fills   [{:fill-color "#000000" :fill-opacity 1}
                 {:fill-color "#ffffff" :fill-opacity 0.5}]
        file    (-> (thf/sample-file :file)
                    (tho/add-rect :rect :fills fills))
        changes (update-shapes file [:rect] #(assoc-in % [:fills 0 attr] value))
        file'   (thf/apply-changes file changes {:validate? false})
        fill    #(-> (ths/get-shape % :rect) :fills (nth %2))]

    (t/testing "a change sets it on the fill and the file stays valid"
      (t/is (= value (get (fill file' 0) attr)))
      (t/is (nil? (get-validation-error file'))))

    (t/testing "the encodings files travel in keep it"
      (t/is (= (ths/get-shape file' :rect)
               (round-trip (ths/get-shape file' :rect)))))

    (t/testing "moving the fill carries it"
      (let [file'' (thf/apply-changes
                    file'
                    (update-shapes file' [:rect] #(update % :fills (fn [fills] (vec (reverse fills)))))
                    {:validate? false})]
        (t/is (= value (get (fill file'' 1) attr)))
        (t/is (not (contains? (fill file'' 0) attr)))))

    (t/testing "undo takes it away"
      (let [undone (thf/apply-undo-changes file' changes)]
        (t/is (not (contains? (fill undone 0) attr)))))

    (when (some? fill-bit)
      (check-fill-bit attr spec))

    (t/testing "removal"
      (check-removal file' id))))

(defn check-fill-attrs
  "Runs the fill attribute checks for every fill attribute the
  experiment `id` declares."
  [id]
  (check-contribution id)
  (doseq [[attr spec] (:fill-attrs (get-contribution id))]
    (t/testing (str attr)
      (check-fill-attr id attr spec))))

;; ---- Page attributes

(defn- check-page-attr
  [id attr {:keys [schema]}]
  (let [value   (gen-value schema)
        file    (thf/sample-file :file)
        page-id (thf/current-page-id file)
        file'   (ctf/update-file-data file #(assoc-in % [:pages-index page-id attr] value))]

    (t/testing "a page with it is valid"
      (t/is (nil? (get-validation-error file'))))

    (t/testing "the encodings files travel in keep it"
      (let [page (get-in file' [:data :pages-index page-id])]
        (t/is (= page (round-trip page)))))

    (t/testing "removal"
      (check-removal file' id))))

(defn check-page-attrs
  "Runs the page attribute checks for every page attribute the
  experiment `id` declares."
  [id]
  (check-contribution id)
  (doseq [[attr spec] (:page-attrs (get-contribution id))]
    (t/testing (str attr)
      (check-page-attr id attr spec))))

;; ---- Change types

(defn- point-change
  "Returns `change` with its page and object pointing at the page of
  `file` and the shape `:rect`, when it has those keys."
  [change file]
  (cond-> change
    (contains? change :page-id) (assoc :page-id (thf/current-page-id file))
    (contains? change :id)      (assoc :id (thi/id :rect))))

(defn- check-change-type
  [id type {:keys [schema]}]
  (let [file   (-> (thf/sample-file :file)
                   (tho/add-rect :rect))
        change (-> (gen-value schema)
                   (assoc :type type)
                   (point-change file))]

    (t/testing "a change of its own is a valid change"
      (t/is (cfc/valid-change? change)))

    (t/testing "the encodings changes travel in keep it"
      (t/is (= change (round-trip change))))

    (t/testing "processing it leaves a valid file, the same each time"
      (let [file'  (ctf/update-file-data file #(cfc/process-changes % [change]))
            file'' (ctf/update-file-data file #(cfc/process-changes % [change]))]
        (t/is (nil? (get-validation-error file')))
        (t/is (= (:data file') (:data file'')))
        (t/testing "and writes only data of its own"
          (t/is (= (:data (remove-own-data file id))
                   (:data (remove-own-data file' id)))))
        (when (has-own-data? id (:data file'))
          (t/testing "removal"
            (check-removal file' id)))))

    (t/testing "a change to a page another user deleted does nothing"
      (let [other (assoc change :page-id (thi/new-id! :missing-page))
            file' (ctf/update-file-data file #(cfc/process-changes % [other]))]
        (t/is (nil? (get-validation-error file')))))

    (t/testing "stripping removes the change"
      (t/is (empty? (kitchen/remove-experiment-changes [change] #{id}))))))

(defn check-change-types
  "Runs the change type checks for every change type the experiment
  `id` declares."
  [id]
  (check-contribution id)
  (doseq [[type spec] (:change-types (get-contribution id))]
    (t/testing (str type)
      (check-change-type id type spec))))

;; ---- Text attributes

(def ^:private level-matchers
  {:root      #(= "root" (:type %))
   :paragraph #(= "paragraph" (:type %))
   :span      txt/is-text-node?})

(def ^:private level-attrs
  {:root      txt/root-attrs
   :paragraph txt/paragraph-attrs
   :span      txt/text-node-attrs})

(defn- check-text-attr
  [id attr {:keys [level kind schema]}]
  (let [value  (gen-value schema)
        style? (= kind :style)
        match? (get level-matchers level)
        file   (-> (thf/sample-file :file)
                   (tho/add-text :text "Hello"))
        file'  (thf/apply-changes
                file
                (update-shapes file [:text]
                               (fn [shape]
                                 (update shape :content
                                         #(txt/transform-nodes match? (fn [node] (assoc node attr value)) %))))
                {:validate? false})
        nodes  (txt/node-seq match? (:content (ths/get-shape file' :text)))]

    (t/testing "a change sets it on the text and the file stays valid"
      (t/is (seq nodes))
      (t/is (every? #(= value (get % attr)) nodes))
      (t/is (nil? (get-validation-error file'))))

    (t/testing "the encodings files travel in keep it"
      (t/is (= (ths/get-shape file' :text) (round-trip (ths/get-shape file' :text)))))

    (t/testing (if style?
                 "copying styles carries it"
                 "copying styles leaves it")
      (t/is (= style? (boolean (d/index-of (get level-attrs level) attr))))
      (t/is (= style? (boolean (d/index-of txt/text-style-attrs attr)))))

    (t/testing "removal"
      (check-removal file' id))))

(defn check-text-attrs
  "Runs the text attribute checks for every text attribute the
  experiment `id` declares."
  [id]
  (check-contribution id)
  (doseq [[attr spec] (:text-attrs (get-contribution id))]
    (t/testing (str attr)
      (check-text-attr id attr spec))))

;; ---- Shape types

(defn- get-active
  "The active set with the experiment `id` on, in its first variant."
  [id]
  {id (-> (d/seek #(= id (:id %)) installed/experiments) :variants first :id)})

(defn- json-round-trip
  "Returns `value` of `schema` after the JSON binfile export writes, as
  the schema encodes and decodes it."
  [schema value]
  (let [encode (sm/encoder schema (sm/json-transformer))
        decode (sm/decoder schema (sm/json-transformer))]
    (-> (encode value)
        (json/encode :key-fn json/write-camel-key)
        (json/decode :key-fn json/read-kebab-key)
        (decode))))

(defn- add-shape
  "Returns changes that add `shape` to the root of the current page of
  `file`."
  [file shape]
  (let [page (thf/current-page file)]
    (-> (pcb/empty-changes nil (:id page))
        (pcb/with-objects (:objects page))
        (pcb/add-object shape))))

(defn- check-shape-type
  [id type {:keys [schema]}]
  (let [shape   (ths/sample-shape :shape (merge {:type type :x 10 :y 20 :width 100 :height 50
                                                 :parent-id uuid/zero :frame-id uuid/zero}
                                                (gen-value schema)))
        file    (thf/sample-file :file)
        changes (add-shape file shape)
        file'   (thf/apply-changes file changes {:validate? false})]

    (t/testing "a new shape of the type passes core's schema"
      (t/is (cts/valid-shape? shape) (pr-str (cts/explain-shape shape))))

    (t/testing "a change adds it and the file stays valid"
      (t/is (= type (:type (ths/get-shape file' :shape))))
      (t/is (nil? (get-validation-error file'))))

    (t/testing "the encodings files travel in keep it"
      (t/is (= shape (round-trip shape)))
      (t/is (= shape (json-round-trip cts/schema:shape shape))))

    (t/testing "undo takes it away"
      (t/is (nil? (ths/get-shape (thf/apply-undo-changes file' changes) :shape))))

    (t/testing "turned into a path, it is a valid path shape"
      (let [result (path/convert-to-path (ths/get-shape file' :shape)
                                         (:objects (thf/current-page file')))]
        (t/is (= :path (:type result)))
        (t/is (cts/valid-shape? result) (pr-str (cts/explain-shape result)))))

    (t/testing "stripping a change drops it"
      (let [stripped (kitchen/remove-experiment-changes (:redo-changes changes) #{id})]
        (t/is (not (has-own-data? id stripped)))))

    (t/testing "removal deletes it and leaves a valid file"
      (let [file'' (remove-own-data file' id)]
        (t/is (nil? (ths/get-shape file'' :shape)))
        (t/is (nil? (get-validation-error file'')))))

    (when (contains? fallbacks/fallbacks type)
      (t/testing "removal with its fallback leaves a core shape in its place"
        (let [file'' (ctf/update-file-data file' #(-> %
                                                      (kitchen/apply-fallbacks fallbacks/fallbacks #{id})
                                                      (kitchen/remove-experiment-data #{id})))
              result (ths/get-shape file'' :shape)]
          (t/is (some? result))
          (t/is (not (has-own-data? id result)))
          (t/is (nil? (get-validation-error file''))))))))

(defn check-shape-types
  "Runs the shape type checks for every shape type the experiment `id`
  adds, with the experiment on."
  [id]
  (check-contribution id)
  (binding [rt/*active* (get-active id)]
    (doseq [[type spec] (:shape-types (get-contribution id))]
      (t/testing (str type)
        (check-shape-type id type spec)))))

;; ---- Asset types

(defn- check-asset-type
  [id key {:keys [schema ref sync]}]
  (let [;; A generated map keys each asset by any id: key them by their own
        assets   (->> (gen-value [:and schema [:fn seq]])
                      (vals)
                      (into {} (map (juxt :id identity))))
        asset    (val (first assets))
        library  (-> (thf/sample-file :library)
                     (assoc-in [:data key] assets))
        file     (-> (thf/sample-file :file)
                     (tho/add-rect :rect)
                     (ths/update-shape :rect ref {:id (:id asset) :file-id (:id library)}))
        libs     {(:id file) file (:id library) library}
        since    (fn [offset] (ct/inst (+ (inst-ms (:modified-at asset)) offset)))
        uses?    (fn [file asset-type]
                   (some #(= asset-type (:asset-type %))
                         (ctf/used-assets-changed-since (:data file) library (since -1000))))]

    (t/testing "a library that holds them is a valid file"
      (t/is (nil? (get-validation-error library))))

    (t/testing "the encodings files travel in keep them"
      (t/is (= assets (get (round-trip (:data library)) key)))
      (t/is (= assets (json-round-trip schema assets))))

    (t/testing "a file that uses one is valid"
      (t/is (nil? (get-validation-error file))))

    (t/testing "the file needs to sync while the asset is newer than the last sync"
      (t/is (uses? file key))
      (t/is (not (some #(= key (:asset-type %))
                       (ctf/used-assets-changed-since (:data file) library (since 1000))))))

    (t/testing "sync gives the shape the asset's values"
      (let [changes (cll/generate-sync-file-changes (pcb/empty-changes) nil key (:id file) nil
                                                    (:id library) libs (:id file))
            synced  (thf/apply-changes file changes)]
        (t/is (= (sync (ths/get-shape file :rect) asset)
                 (ths/get-shape synced :rect)))))

    (t/testing "absorb copies the asset into the file and points the shape at it"
      (let [data (ctf/absorb-assets (:data file) (:data library))]
        (t/is (= asset (get-in data [key (:id asset)])))
        (t/is (= {:id (:id asset) :file-id (:id file)}
                 (get (ths/get-shape (assoc file :data data) :rect) ref)))))

    (t/testing "a detached export keeps no reference to the library"
      (let [file' (ctf/detach-external-references file (:id file))]
        (t/is (not (contains? (ths/get-shape file' :rect) ref)))
        (t/is (nil? (get-validation-error file')))))

    (t/testing "removal"
      (check-removal library id)
      (check-removal file id))))

(defn check-asset-types
  "Runs the asset type checks for every asset type the experiment `id`
  adds."
  [id]
  (check-contribution id)
  (doseq [[key spec] (:asset-types (get-contribution id))]
    (t/testing (str key)
      (check-asset-type id key spec))))

;; ---- Files that require the experiment

(defn check-other-users
  "Checks that a file requiring the experiment `id` opens for a user who
  doesn't have it on, and that a file that excludes it doesn't take its
  data."
  [id]
  (check-contribution id)
  (let [variant (-> (d/seek #(= id (:id %)) installed/experiments) :variants first :id)
        kitchen {:required {id {:variant variant}}}
        states  (kitchen/get-file-states installed/experiments installed/registered kitchen #{} #{})]
    (t/testing "a file that requires it opens"
      (t/is (some #(= {:id id :state :active} %) states))
      (t/is (empty? (kitchen/get-blocking-states states))))

    (t/testing "a file that excludes it doesn't take its data"
      (let [data {:pages-index {(thi/new-id! :page) {(keyword (str "exp." (name id)) "x") 1}}}]
        (t/is (contains? (kitchen/get-unaccepted-ids installed/experiments {:excluded #{id}} data #{})
                         id))))))
