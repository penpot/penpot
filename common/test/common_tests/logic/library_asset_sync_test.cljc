;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.logic.library-asset-sync-test
  "Library color and typography sync in component copies. The sync writes
   the asset's new value into every shape that uses it, copies included.
   That write is derived from the library, not authored on the copy, so it
   must not touch the copy (`mem:common/component-sync-contract`), and later
   main edits must still reach it."
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.logic.libraries :as cll]
   [app.common.logic.library-assets :as clla]
   [app.common.logic.shapes :as cls]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.types.library :as ctl]
   [app.common.types.text :as txt]
   [app.common.types.typographies-list :as cttl]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(defn- sync-file
  "Apply the sync of `asset-type` (`:colors`, `:typographies` or
   `:components`) for `asset-id` from the file to itself."
  [file asset-type asset-id]
  (let [changes (cll/generate-sync-file-changes (pcb/empty-changes)
                                                nil
                                                asset-type
                                                (:id file)
                                                asset-id
                                                (:id file)
                                                {(:id file) file}
                                                (:id file))]
    (thf/apply-changes file changes)))

(defn- update-shape
  "Change the shape `label` with `f` through the production change path."
  [file label f]
  (let [page    (thf/current-page file)
        changes (cls/generate-update-shapes (pcb/empty-changes nil (:id page))
                                            #{(thi/id label)}
                                            f
                                            (:objects page)
                                            {})]
    (thf/apply-changes file changes)))

;; ---- Colors

(defn- color-fill
  [color]
  {:fill-color          color
   :fill-opacity        1
   :fill-color-ref-id   (thi/id :color1)
   :fill-color-ref-file (thi/id :file1)})

(defn- component-using-color
  "A component whose child is filled with the library color :color1
   (#111111), and a copy of it."
  []
  (-> (thf/sample-file :file1)
      (ths/add-sample-library-color :color1 :color "#111111")
      (tho/add-simple-component-with-copy :component1 :main-root :main-child :copy-root
                                          :main-child-params {:fills [(color-fill "#111111")]}
                                          :copy-root-params {:children-labels [:copy-child]})))

(defn- change-library-color
  [file color]
  (-> file
      (assoc-in [:data :colors (thi/id :color1) :color] color)
      (sync-file :colors (thi/id :color1))))

(t/deftest library-color-sync-reaches-the-copy-untouched
  (let [file' (change-library-color (component-using-color) "#222222")
        copy  (ths/get-shape file' :copy-child)]
    (t/is (= "#222222" (-> copy :fills first :fill-color)))
    ;; a library sync is a derived write
    (t/is (nil? (:touched copy)))))

(t/deftest main-fill-edit-reaches-the-copy-after-a-library-color-sync
  (let [file' (-> (component-using-color)
                  (change-library-color "#222222")
                  (sync-file :components (thi/id :component1))
                  (update-shape :main-child #(assoc % :fills (ths/sample-fills-color :fill-color "#333333")))
                  (sync-file :components (thi/id :component1)))]
    (t/is (= "#333333" (-> (ths/get-shape file' :copy-child) :fills first :fill-color)))))

;; Scenario: a shape holds the library color with its hex in lower case,
;; and the library stores it in upper case. Proves: the sync changes
;; nothing, as both are the same color.
(t/deftest library-color-sync-ignores-the-case-of-the-hex
  (let [file    (-> (thf/sample-file :file1)
                    (ths/add-sample-library-color :color1 :color "#1C2024")
                    (tho/add-simple-component-with-copy :component1 :main-root :main-child :copy-root
                                                        :main-child-params {:fills [(color-fill "#1c2024")]}
                                                        :copy-root-params {:children-labels [:copy-child]}))
        changes (cll/generate-sync-file-changes (pcb/empty-changes) nil :colors (:id file) nil (:id file)
                                                {(:id file) file} (:id file))]
    (t/is (empty? (:redo-changes changes)))))

(t/deftest only-the-diverging-color-reference-needs-to-sync
  (let [file    (-> (thf/sample-file :file1)
                    (ths/add-sample-library-color :color1 :color "#222222")
                    (ths/add-sample-library-color :same-color :color "#1C2024")
                    (tho/add-rect :rect :fills [(color-fill "#111111")
                                                (assoc (color-fill "#1c2024")
                                                       :fill-color-ref-id (thi/id :same-color))]))
        shape   (ths/get-shape file :rect)
        changed (ths/get-shape (sync-file file :colors nil) :rect)]
    (t/is (= [(thi/id :color1)]
             (ctl/get-color-ids-to-sync shape (:id file) (get-in file [:data :colors]))))
    (t/is (= ["#222222" "#1c2024"] (mapv :fill-color (:fills changed))))))

(t/deftest a-missing-color-reference-needs-to-sync
  (let [file    (-> (component-using-color)
                    (update-in [:data :colors] dissoc (thi/id :color1)))
        shape   (ths/get-shape file :copy-child)
        changed (ths/get-shape (sync-file file :colors nil) :copy-child)]
    (t/is (= [(thi/id :color1)]
             (ctl/get-color-ids-to-sync shape (:id file) (get-in file [:data :colors]))))
    (t/is (= {:fill-color "#111111" :fill-opacity 1} (first (:fills changed))))))

(defn- color-text
  "A text with `text` filled, on every node, with the library color :color1
   of value `color`."
  [text color]
  (->> (txt/change-text (:content (ths/sample-shape :tmp :type :text)) text)
       (txt/transform-nodes txt/is-content-node? #(assoc % :fills [(color-fill color)]))))

(defn- span-of
  "The text and the fill color of each span of the text `shape`."
  [shape]
  (->> (txt/node-seq txt/is-text-node? (:content shape))
       (mapv (juxt :text #(-> % :fills first :fill-color)))))

;; Scenario: the main's text changes its letters and the library changes
;; the color the text uses; then one sync brings both. Proves: the copy
;; takes both, as the color pass reads the copy the component pass left.
(t/deftest a-full-sync-takes-the-main-letters-and-the-library-color
  (let [file  (-> (thf/sample-file :file1)
                  (ths/add-sample-library-color :color1 :color "#111111")
                  (tho/add-frame-with-text :main-root :main-child "hello"
                                           :child-params {:content (color-text "hello" "#111111")})
                  (thc/make-component :component1 :main-root)
                  (thc/instantiate-component :component1 :copy-root :children-labels [:copy-child]))
        file' (-> file
                  (update-shape :main-child #(assoc % :content (color-text "howdy" "#111111")))
                  (assoc-in [:data :colors (thi/id :color1) :color] "#222222")
                  (sync-file nil nil))]
    (t/is (= [["howdy" "#222222"]] (span-of (ths/get-shape file' :copy-child))))))

;; ---- Typographies

(defn- typography-text
  "A text \"hello\" styled, on every node, with the library typography
   :typography1, as applying a typography in the app does."
  [font-size]
  (-> (txt/change-text (:content (ths/sample-shape :tmp :type :text)) "hello")
      (->> (txt/transform-nodes txt/is-content-node?
                                #(assoc %
                                        :font-size font-size
                                        :typography-ref-id (thi/id :typography1)
                                        :typography-ref-file (thi/id :file1))))))

(defn- component-using-typography
  "A component whose child is a text styled with the library typography
   :typography1 (font size 14), and a copy of it."
  []
  (-> (thf/sample-file :file1)
      (ths/add-sample-typography :typography1 :font-size "14")
      (tho/add-frame-with-text :main-root :main-child "hello"
                               :child-params {:content (typography-text "14")})
      (thc/make-component :component1 :main-root)
      (thc/instantiate-component :component1 :copy-root :children-labels [:copy-child])))

(defn- font-size-of
  "The font size of the first span of the text `shape`."
  [shape]
  (get-in shape [:content :children 0 :children 0 :children 0 :font-size]))

(defn- change-library-typography
  [file font-size]
  (-> file
      (update :data cttl/update-typography (thi/id :typography1) assoc :font-size font-size)
      (sync-file :typographies (thi/id :typography1))))

(t/deftest library-typography-sync-reaches-the-copy-untouched
  (let [file' (change-library-typography (component-using-typography) "24")
        copy  (ths/get-shape file' :copy-child)]
    (t/is (= "24" (font-size-of copy)))
    ;; a library sync is a derived write
    (t/is (nil? (:touched copy)))))

(t/deftest main-font-edit-reaches-the-copy-after-a-library-typography-sync
  (let [file' (-> (component-using-typography)
                  (change-library-typography "24")
                  (sync-file :components (thi/id :component1))
                  (update-shape :main-child
                                (fn [shape]
                                  (update shape :content
                                          #(txt/transform-nodes txt/is-content-node? (fn [node] (assoc node :font-size "40")) %))))
                  (sync-file :components (thi/id :component1)))]
    (t/is (= "40" (font-size-of (ths/get-shape file' :copy-child))))))

(t/deftest library-typography-sync-writes-only-text-styles
  (let [file' (change-library-typography (component-using-typography) "24")
        node  (get-in (ths/get-shape file' :main-child) [:content :children 0 :children 0 :children 0])]
    (t/is (not (contains? node :modified-at)))))

(t/deftest only-the-missing-typography-reference-needs-to-sync
  (let [file        (-> (component-using-typography)
                        (ths/add-sample-typography :same-style :font-size "24")
                        (update-in [:data :typographies] dissoc (thi/id :typography1)))
        typography  (get-in file [:data :typographies (thi/id :same-style)])
        file        (update-shape file :main-child
                                  (fn [shape]
                                    (update shape :content
                                            (fn [content]
                                              (txt/transform-nodes
                                               txt/is-text-node?
                                               #(merge % (select-keys typography txt/typography-fields)
                                                       {:typography-ref-id (:id typography)})
                                               content)))))
        shape       (ths/get-shape file :main-child)
        definitions (get-in file [:data :typographies])
        changed     (ths/get-shape (sync-file file :typographies nil) :main-child)
        root        (:content changed)
        span        (first (txt/node-seq txt/is-text-node? root))]
    (t/is (= #{(thi/id :typography1)}
             (set (clla/get-typography-ids-to-sync shape (:id file) definitions))))
    (t/is (empty? (clla/get-typography-ids-to-sync shape (thi/id :same-style) definitions))
          "the same references do not belong to another library")
    (t/is (= "14" (:font-size root)))
    (t/is (not (contains? root :typography-ref-id)))
    (t/is (not (contains? root :typography-ref-file)))
    (t/is (= (:id typography) (:typography-ref-id span)))
    (t/is (= "24" (:font-size span)))))

(t/deftest undo-of-a-library-typography-sync-gives-back-the-text
  (let [pos-data [{:x 1 :y 2 :width 30 :height 14 :fills [] :text "hello"}]
        file     (-> (component-using-typography)
                     (ths/update-shape :main-child :position-data pos-data)
                     (update :data cttl/update-typography (thi/id :typography1) assoc :font-size "24"))
        changes  (cll/generate-sync-file-changes (pcb/empty-changes) nil :typographies (:id file)
                                                 (thi/id :typography1) (:id file) {(:id file) file} (:id file))
        file'    (thf/apply-changes file changes)
        file''   (thf/apply-undo-changes file' changes)
        main     (ths/get-shape file'' :main-child)]
    (t/is (nil? (:position-data (ths/get-shape file' :main-child))))
    (t/is (= "14" (font-size-of main)))
    (t/is (= pos-data (:position-data main)))))


;; Scenario: the main's text changes its letters and the library changes
;; the typography the text uses; then one sync brings both. Proves: the
;; copy takes both, as the typography pass reads the copy the component
;; pass left.
(t/deftest a-full-sync-takes-the-main-letters-and-the-library-typography
  (let [file' (-> (component-using-typography)
                  (update-shape :main-child #(assoc % :content (txt/change-text (:content %) "howdy")))
                  (update :data cttl/update-typography (thi/id :typography1) assoc :font-size "20")
                  (sync-file nil nil))
        copy  (ths/get-shape file' :copy-child)]
    (t/is (= "howdy" (txt/content->text (:content copy))))
    (t/is (= "20" (font-size-of copy)))))
