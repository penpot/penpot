;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.logic.sync-tokens-test
  "The sync of a file with a library whose tokens have other values: the
  copies take the values of the tokens in their own file."
  (:require
   [app.common.data :as d]
   [app.common.files.changes-builder :as pcb]
   [app.common.geom.shapes :as gsh]
   [app.common.logic.libraries :as cll]
   [app.common.logic.sync-tokens :as clst]
   [app.common.math :as mth]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.types.container :as ctn]
   [app.common.types.modifiers :as ctm]
   [app.common.types.text :as txt]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(def ^:private library-red "#f37575")
(def ^:private file-red "#ec1c1c")

(defn- make-resolved-tokens-ctx
  "The resolved-tokens-ctx of a file where the tokens have `values`, by name."
  [values & {:as opts}]
  (clst/make-resolved-tokens-ctx (into {} (map (fn [[name value]] [name {:name name :resolved-value value}])) values)
                                 opts))

(defn- sync-changes
  [file library resolved-tokens-ctx & {:keys [early-return?] :or {early-return? false}}]
  (cll/generate-sync-file-changes (pcb/empty-changes)
                                  nil
                                  nil
                                  (:id file)
                                  nil
                                  (:id library)
                                  {(:id file) file (:id library) library}
                                  (:id file)
                                  early-return?
                                  resolved-tokens-ctx))

(defn- sync-file
  [file library resolved-tokens-ctx]
  (thf/apply-changes file (sync-changes file library resolved-tokens-ctx)))

(defn- update-derived
  "`file` with the shape `label` changed by `f`, without touching it."
  [file label f]
  (let [page (thf/current-page file)]
    (thf/apply-changes file (-> (pcb/empty-changes nil (:id page))
                                (pcb/with-objects (:objects page))
                                (pcb/update-shapes [(thi/id label)] f {:ignore-touched true})))))

(defn- fill
  [file label]
  (-> (ths/get-shape file label) :fills first :fill-color))

(defn- red-library
  "A library with a component whose child applies the token `red`."
  []
  (-> (thf/sample-file :library :is-shared true)
      (tho/add-simple-component :c1 :main :main-child
                                :child-params {:fills (ths/sample-fills-color :fill-color library-red)})
      (ths/update-shape :main-child :applied-tokens {:fill "red"})))

(defn- file-with-copy
  [library & {:keys [children] :or {children [:copy-child]}}]
  (-> (thf/sample-file :file1)
      (thc/instantiate-component :c1 :copy :library library :children-labels children)))

(t/deftest no-resolved-tokens-ctx-without-tokens
  (t/is (nil? (make-resolved-tokens-ctx {})))
  (t/is (nil? (clst/make-resolved-tokens-ctx nil {}))))

(t/deftest a-sync-gives-the-copies-the-values-of-their-file
  (let [library (red-library)
        file    (file-with-copy library)]
    (t/is (= library-red (fill file :copy-child)))
    (t/is (= file-red (fill (sync-file file library (make-resolved-tokens-ctx {"red" file-red})) :copy-child)))))

(t/deftest a-sync-without-tokens-gives-the-copies-the-values-of-the-main
  (let [library (red-library)
        file    (-> (file-with-copy library)
                    (update-derived :copy-child #(assoc % :fills (ths/sample-fills-color :fill-color file-red))))]
    (t/is (= library-red (fill (sync-file file library nil) :copy-child)))))

(t/deftest a-token-that-the-file-does-not-resolve-gives-the-value-of-the-main
  (let [library (red-library)
        file    (file-with-copy library)
        library (ths/update-shape library :main-child :fills (ths/sample-fills-color :fill-color "#123456"))]
    (t/is (= "#123456" (fill (sync-file file library (make-resolved-tokens-ctx {"blue" "#0000ff"})) :copy-child)))))

(t/deftest a-library-change-that-the-file-does-not-show-is-not-a-change
  ;; https://github.com/penpot/penpot/issues/13654
  (let [library             (red-library)
        resolved-tokens-ctx #(make-resolved-tokens-ctx {"red" file-red})
        file                (sync-file (file-with-copy library) library (resolved-tokens-ctx))
        ;; another theme of the library gives the token another value
        library'            (ths/update-shape library :main-child :fills (ths/sample-fills-color :fill-color "#123456"))]
    (t/is (seq (:redo-changes (sync-changes file library' nil))))
    (t/is (empty? (:redo-changes (sync-changes file library' (resolved-tokens-ctx) :early-return? true))))
    (t/is (empty? (:redo-changes (sync-changes file library' (resolved-tokens-ctx)))))))

(t/deftest an-override-of-the-copy-stays
  (let [library (red-library)
        file    (-> (file-with-copy library)
                    (ths/update-shape :copy-child :fills (ths/sample-fills-color :fill-color "#abcdef")))]
    (t/is (= "#abcdef" (fill (sync-file file library (make-resolved-tokens-ctx {"red" file-red})) :copy-child)))))

(t/deftest a-new-child-of-the-main-comes-with-the-values-of-the-file
  (let [library (red-library)
        file    (file-with-copy library)
        library (-> library
                    (ths/add-sample-shape :new-child :parent-label :main
                                          :fills (ths/sample-fills-color :fill-color library-red))
                    (ths/update-shape :new-child :applied-tokens {:fill "red"}))
        file'   (sync-file file library (make-resolved-tokens-ctx {"red" file-red}))
        added   (->> (vals (:objects (thf/current-page file')))
                     (d/seek #(= (thi/id :new-child) (:shape-ref %))))]
    (t/is (= file-red (-> added :fills first :fill-color)))
    (t/is (= {:fill "red"} (:applied-tokens added)))
    (t/is (nil? (:touched added)))))

(t/deftest a-size-token-resizes-the-children-too
  (let [library             (-> (thf/sample-file :library :is-shared true)
                                (tho/add-simple-component :c1 :main :main-child
                                                          :root-params {:width 100 :height 100}
                                                          :child-params {:x 0 :y 0 :width 100 :height 20
                                                                         :constraints-h :leftright
                                                                         :constraints-v :top})
                                (ths/update-shape :main :applied-tokens {:width "size"}))
        file                (file-with-copy library)
        resolved-tokens-ctx #(make-resolved-tokens-ctx {"size" 250})
        file'               (sync-file file library (resolved-tokens-ctx))]
    (t/is (mth/close? 250 (:width (ths/get-shape file' :copy))))
    (t/is (mth/close? 250 (:width (ths/get-shape file' :copy-child))))
    (t/is (mth/close? (:x (ths/get-shape file :copy)) (:x (ths/get-shape file' :copy))) "the copy stays in place")
    (t/is (nil? (:touched (ths/get-shape file' :copy))))
    (t/is (empty? (:redo-changes (sync-changes file' library (resolved-tokens-ctx)))))))

(t/deftest a-shadow-token-with-more-shadows-than-the-main-settles
  (let [shadow              {:offset-x 1 :offset-y 2 :blur 3 :spread 0 :color "#000000" :inset false}
        library             (-> (red-library)
                                (ths/update-shape :main-child :applied-tokens {:shadow "shadow"}))
        resolved-tokens-ctx #(make-resolved-tokens-ctx {"shadow" [shadow (assoc shadow :offset-x 5)]})
        file                (sync-file (file-with-copy library) library (resolved-tokens-ctx))]
    (t/is (= [1 5] (map :offset-x (:shadow (ths/get-shape file :copy-child)))))
    (t/is (empty? (:redo-changes (sync-changes file library (resolved-tokens-ctx)))))))

(t/deftest the-values-are-recorded-only-when-the-file-keeps-them
  (let [library (red-library)
        file    (file-with-copy library)
        sync    (fn [record?]
                  (-> (sync-file file library (make-resolved-tokens-ctx {"red" file-red} :record-values? record?))
                      (ths/get-shape :copy-child)))]
    (t/is (= {:fill file-red} (:token-values (sync true))))
    (t/is (not (contains? (sync false) :token-values)))))

(t/deftest the-copies-of-a-deleted-component-take-the-values-of-their-file
  (let [library (red-library)
        file    (file-with-copy library)
        library (tho/delete-shape library :main)]
    (t/is (true? (:deleted (thc/get-component library :c1 :include-deleted? true))))
    (t/is (= file-red (fill (sync-file file library (make-resolved-tokens-ctx {"red" file-red})) :copy-child)))))

(t/deftest a-main-of-the-file-passes-the-values-to-its-copies
  ;; the main of :local holds a copy of the library component
  (let [library (red-library)
        file    (-> (thf/sample-file :file1)
                    (tho/add-frame :local-main)
                    (thc/instantiate-component :c1 :nested :library library :parent-label :local-main
                                               :children-labels [:nested-child])
                    (thc/make-component :local :local-main)
                    (thc/instantiate-component :local :local-copy
                                               :children-labels [:copy-nested :copy-nested-child]))
        {:keys [changes component-ids]}
        (cll/generate-sync-file-cascade (pcb/empty-changes) nil nil (:id file) nil (:id library)
                                        {(:id file) file (:id library) library} (:id file)
                                        (make-resolved-tokens-ctx {"red" file-red}))
        file'   (thf/apply-changes file changes)]
    (t/is (= #{(thi/id :local)} component-ids))
    (t/is (= file-red (fill file' :nested-child)))
    (t/is (= file-red (fill file' :copy-nested-child)))))

(t/deftest a-reset-gives-the-copy-the-values-of-its-file
  (let [library (red-library)
        file    (-> (file-with-copy library)
                    (ths/update-shape :copy-child :fills (ths/sample-fills-color :fill-color "#abcdef")))
        page    (thf/current-page file)
        changes (cll/generate-reset-component (pcb/empty-changes)
                                              file
                                              {(:id file) file (:id library) library}
                                              (ctn/make-container page :page)
                                              (thi/id :copy)
                                              (make-resolved-tokens-ctx {"red" file-red}))
        file'   (thf/apply-changes file changes)]
    (t/is (= file-red (fill file' :copy-child)))
    (t/is (nil? (:touched (ths/get-shape file' :copy-child))))))

;; --- Texts

(defn- set-measures
  "The shape `text` as the renderer measures it, `width` pixels wide."
  [text width]
  (-> text
      (gsh/transform-shape (ctm/change-size text width 40))
      (as-> text (assoc text :position-data [{:x (:x text) :y (+ (:y text) 40) :width width :height 40
                                              :fills [] :text "hello"}]))))

(defn- text-library
  "A library with a component that holds an auto-width text with the token
  `big`; with `layout`, its root lays the text out."
  [& {:as layout}]
  (-> (thf/sample-file :library :is-shared true)
      (tho/add-frame-with-text :main :main-text "hello"
                               :frame-params layout
                               :child-params {:grow-type :auto-width})
      (thc/make-component :c1 :main)
      (update-derived :main-text #(-> (set-measures % 60) (assoc :applied-tokens {:font-size "big"})))))

(defn- font-sizes
  [file label]
  (into #{}
        (map :font-size)
        (txt/node-seq txt/is-text-node? (:content (ths/get-shape file label)))))

(t/deftest a-text-takes-the-token-and-is-measured-again
  (let [library (text-library)
        file    (file-with-copy library :children [:copy-text])
        file'   (sync-file file library (make-resolved-tokens-ctx {"big" 40}))]
    (t/is (= #{"40"} (font-sizes file' :copy-text)))
    (t/is (nil? (:position-data (ths/get-shape file' :copy-text))))
    (t/is (nil? (:touched (ths/get-shape file' :copy-text))))))

(t/deftest the-measures-of-a-text-are-not-a-library-change
  (let [library             (text-library)
        resolved-tokens-ctx #(make-resolved-tokens-ctx {"big" 40})
        file                (-> (file-with-copy library :children [:copy-text])
                                (sync-file library (resolved-tokens-ctx))
                                (update-derived :copy-text #(set-measures % 200)))]
    (t/is (mth/close? 200 (:width (ths/get-shape file :copy-text))))
    (t/is (empty? (:redo-changes (sync-changes file library (resolved-tokens-ctx)))))))

;; The flex layout only runs on the JS runtime.
#?(:cljs
   (t/deftest the-measures-of-a-text-in-a-layout-are-not-a-library-change
     (let [library             (text-library :layout :flex :layout-flex-dir :row
                                             :layout-item-h-sizing :auto :layout-item-v-sizing :auto
                                             :layout-padding-type :multiple
                                             :layout-padding {:p1 0 :p2 0 :p3 0 :p4 0}
                                             :layout-gap {:row-gap 0 :column-gap 0})
           resolved-tokens-ctx #(make-resolved-tokens-ctx {"big" 40})
           file                (-> (file-with-copy library :children [:copy-text])
                                   (sync-file library (resolved-tokens-ctx))
                                   (update-derived :copy-text #(set-measures % 200)))
           ;; the board of the copy hugs its text, as the renderer lays it out
           file                (update-derived file :copy #(gsh/transform-shape % (ctm/change-size % 200 40)))
           text                (ths/get-shape file :copy-text)
           root                (ths/get-shape file :copy)
           file                (update-derived file :copy-text
                                               #(gsh/move % {:x (- (:x root) (:x text)) :y (- (:y root) (:y text))}))]
       (t/is (mth/close? 200 (:width root)))
       (t/is (empty? (:redo-changes (sync-changes file library (resolved-tokens-ctx))))))))
