;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.logic.newer-copies-test
  "Copies whose overrides were written by a newer version keep them, and only
  follow the changes of their main that would make them invalid."
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.files.validate :as cfv]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes :as gsh]
   [app.common.logic.libraries :as cll]
   [app.common.logic.shapes :as cls]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.types.component :as ctk]
   [app.common.types.container :as ctn]
   [app.common.types.file :as ctf]
   [app.common.types.modifiers :as ctm]
   [app.common.types.shape.layout :as ctsl]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(def ^:private color-1 "#111111")
(def ^:private color-2 "#222222")

(defn- edit-shape
  "Updates the shape data directly, without going through changes."
  [file label f]
  (update-in file [:data :pages-index (:id (thf/current-page file)) :objects (thi/id label)] f))

(defn- change-fill
  [file label color]
  (edit-shape file label #(assoc % :fills (ths/sample-fills-color :fill-color color))))

(defn- fill-color
  [file label]
  (get-in (ths/get-shape file label) [:fills 0 :fill-color]))

(defn- setup-swapped
  "A card with two stars inside and two copies of it. In `:copy` a newer version
  swapped the first star for a heart."
  []
  (let [file (-> (thf/sample-file :file1)
                 (tho/add-simple-component :star :star-main :star-rect)
                 (tho/add-simple-component :heart :heart-main :heart-rect)
                 (tho/add-frame :card-main)
                 (thc/instantiate-component :star :card-star :parent-label :card-main)
                 (thc/instantiate-component :star :card-star-2 :parent-label :card-main)
                 (tho/add-group :card-group :parent-label :card-main)
                 (thc/make-component :card :card-main)
                 (thc/instantiate-component :card :copy :children-labels [:copy-star :copy-star-2])
                 (thc/instantiate-component :card :plain-copy :children-labels [:plain-star])
                 (tho/swap-component-in-shape :copy-star :heart :new-shape-label :copy-heart))]
    (edit-shape file :copy-heart
                #(-> (ctk/remove-swap-slot %)
                     (assoc :shape-ref (thi/id :card-star))
                     (update :touched conj :swap-group)))))

(defn- setup-text
  "A label with a text and a copy whose text has the override `group`."
  [group]
  (-> (thf/sample-file :file1)
      (tho/add-frame-with-text :label-main :main-text "hello")
      (thc/make-component :label :label-main)
      (thc/instantiate-component :label :copy :children-labels [:copy-text])
      (edit-shape :copy-text #(assoc % :touched #{:content-group group}))
      (change-fill :label-main color-1)))

(defn- objects
  [file]
  (:objects (thf/current-page file)))

(defn- error-codes
  [file]
  (into #{} (map :code) (cfv/validate-file file {})))

(t/deftest a-sync-leaves-a-copy-with-a-newer-swap-as-it-is
  (let [file  (-> (setup-swapped)
                  (change-fill :card-main color-1))
        file' (tho/propagate-component-changes file :card)]
    (t/is (= (ths/get-shape file :copy) (ths/get-shape file' :copy)))
    (t/is (= (ths/get-shape file :copy-heart) (ths/get-shape file' :copy-heart)))))

(t/deftest a-sync-updates-the-other-copies-of-the-component
  (let [file' (-> (setup-swapped)
                  (change-fill :card-main color-1)
                  (tho/propagate-component-changes :card))]
    (t/is (= color-1 (fill-color file' :plain-copy)))))

(t/deftest a-sync-leaves-a-copy-with-a-newer-text-override-as-it-is
  (let [file  (setup-text :text-content-size)
        file' (tho/propagate-component-changes file :label)]
    (t/is (= (objects file) (objects file')))))

(t/deftest a-sync-updates-a-copy-with-a-text-override-of-this-version
  (let [file' (-> (setup-text :text-content-attribute)
                  (tho/propagate-component-changes :label))]
    (t/is (= color-1 (fill-color file' :copy)))))

(t/deftest a-sync-leaves-a-flipped-copy-as-it-is
  (let [file  (-> (setup-text :text-content-text)
                  (edit-shape :copy #(assoc % :touched #{:flip-group})))
        file' (tho/propagate-component-changes file :label)]
    (t/is (= (objects file) (objects file')))))

(t/deftest a-reset-leaves-a-copy-with-a-newer-swap-as-it-is
  (let [file  (setup-swapped)
        file' (tho/reset-overrides file (ths/get-shape file :copy))]
    (t/is (= (objects file) (objects file')))))

(t/deftest updating-the-main-from-a-copy-with-a-newer-swap-does-nothing
  (let [file    (-> (setup-swapped)
                    (edit-shape :copy #(assoc %
                                              :fills (ths/sample-fills-color :fill-color color-2)
                                              :touched #{:fill-group})))
        page    (ctn/make-container (thf/current-page file) :page)
        changes (-> (pcb/empty-changes nil (:id page))
                    (pcb/with-container page)
                    (pcb/with-objects (:objects page))
                    (cll/generate-sync-shape-inverse (:data file)
                                                     {(:id file) file}
                                                     page
                                                     (thi/id :copy)))]
    (t/is (empty? (:redo-changes changes)))))

(t/deftest a-newer-swap-is-valid
  (t/is (= #{} (error-codes (setup-swapped)))))

(t/deftest an-unmarked-component-mismatch-is-still-reported
  (let [file (-> (setup-swapped)
                 (edit-shape :copy-heart #(assoc % :touched #{})))]
    (t/is (contains? (error-codes file) :component-id-mismatch))))

(defn- move-stars-into-group
  "Moves the two stars of the card's main into a group of the same main."
  [file]
  (-> file
      (edit-shape :card-main #(assoc % :shapes [(thi/id :card-group)]))
      (edit-shape :card-group #(assoc % :shapes [(thi/id :card-star) (thi/id :card-star-2)]))
      (edit-shape :card-star #(assoc % :parent-id (thi/id :card-group)))
      (edit-shape :card-star-2 #(assoc % :parent-id (thi/id :card-group)))))

(defn- missing-slot-ids
  [file]
  (into #{}
        (comp (filter #(= :missing-slot (:code %)))
              (map :shape-id))
        (cfv/validate-file file {})))

(t/deftest a-skipped-copy-needs-no-slots-when-its-main-changes
  (let [ids (missing-slot-ids (move-stars-into-group (setup-swapped)))]
    (t/is (not (contains? ids (thi/id :copy-heart))))
    (t/is (not (contains? ids (thi/id :copy-star-2))))))

(t/deftest another-copy-still-needs-slots-when-its-main-changes
  (let [ids (missing-slot-ids (move-stars-into-group (setup-swapped)))]
    (t/is (contains? ids (thi/id :plain-star)))))

(t/deftest newer-copies-are-found-by-library
  (let [file (setup-swapped)]
    (t/is (true? (cll/has-newer-copies? (:data file) (:id file))))
    (t/is (false? (cll/has-newer-copies? (:data file) (uuid/next))))))

(t/deftest a-file-of-this-version-has-no-newer-copies
  (let [file (setup-text :text-content-attribute)]
    (t/is (false? (cll/has-newer-copies? (:data file) (:id file))))))

(defn- setup-nested-swap
  "The card of `setup-swapped` inside an outer main, where a newer version
  swapped its first star for a heart, and a copy of that main."
  []
  (-> (setup-swapped)
      (tho/add-frame :outer-main)
      (thc/instantiate-component :card :outer-card
                                 :parent-label :outer-main
                                 :children-labels [:outer-star])
      (tho/swap-component-in-shape :outer-star :heart :new-shape-label :outer-heart)
      (edit-shape :outer-heart
                  #(-> (ctk/remove-swap-slot %)
                       (assoc :shape-ref (thi/id :card-star))
                       (update :touched (fnil into #{}) [:swap-group :fill-group])))
      (thc/make-component :outer :outer-main)
      (thc/instantiate-component :outer :outer-copy
                                 :children-labels [:nested-card :nested-heart])))

(defn- advanced-refs
  "The new references of `label` and its children when it leaves the copies
  around it."
  [file label]
  (let [page  (ctn/make-container (thf/current-page file) :page)
        shape (ths/get-shape file label)]
    (ctf/get-advanced-refs file page {(:id file) file} (:id shape)
                           (ctn/get-nesting-level-delta (:objects page) shape uuid/zero)
                           shape)))

(t/deftest a-newer-swap-that-leaves-its-copy-refers-to-its-own-main
  (let [refs (advanced-refs (setup-swapped) :copy-heart)]
    (t/is (= #{(thi/id :copy-heart)} (set (keys refs))))
    (t/is (= (thi/id :heart-main) (get-in refs [(thi/id :copy-heart) :shape-ref])))
    (t/is (not (contains? (get-in refs [(thi/id :copy-heart) :touched]) :swap-group)))))

(t/deftest a-swap-of-an-outer-main-that-leaves-its-copy-refers-to-its-own-main
  (let [file  (setup-nested-swap)
        refs  (advanced-refs file :nested-heart)
        child (first (:shapes (ths/get-shape file :nested-heart)))]
    (t/is (= (thi/id :heart-main) (get-in refs [(thi/id :nested-heart) :shape-ref])))
    (t/is (= #{:fill-group} (get-in refs [(thi/id :nested-heart) :touched])))
    (t/is (= (thi/id :heart-rect) (get-in refs [child :shape-ref])))))

(t/deftest a-copy-that-leaves-an-outer-copy-keeps-the-swaps-inside-it
  (let [refs (advanced-refs (setup-nested-swap) :nested-card)]
    (t/is (= (thi/id :card-main) (get-in refs [(thi/id :nested-card) :shape-ref])))
    (t/is (= {:shape-ref (thi/id :card-star)
              :touched   #{:swap-group :fill-group}}
             (get refs (thi/id :nested-heart))))))

(defn- setup-swap-over-two-levels
  "A copy of a main that holds a copy of the outer main, where a newer version
  swapped the first star of the card for a heart."
  []
  (-> (setup-swapped)
      (tho/add-frame :outer-main)
      (thc/instantiate-component :card :outer-card
                                 :parent-label :outer-main
                                 :children-labels [:outer-star])
      (thc/make-component :outer :outer-main)
      (tho/add-frame :top-main)
      (thc/instantiate-component :outer :top-outer
                                 :parent-label :top-main
                                 :children-labels [:top-card :top-star])
      (tho/swap-component-in-shape :top-star :heart :new-shape-label :top-heart)
      (edit-shape :top-heart
                  #(-> (ctk/remove-swap-slot %)
                       (assoc :shape-ref (thi/id :outer-star))
                       (update :touched (fnil conj #{}) :swap-group)))))

(t/deftest a-swap-inside-a-copy-that-leaves-an-outer-copy-follows-its-position
  (let [file (setup-swap-over-two-levels)
        refs (advanced-refs file :top-card)
        rect (first (:shapes (ths/get-shape file :top-heart)))]
    (t/is (= (thi/id :card-main) (get-in refs [(thi/id :top-card) :shape-ref])))
    (t/is (= {:shape-ref (thi/id :card-star)
              :touched   #{:swap-group}}
             (get refs (thi/id :top-heart))))
    (t/is (not (contains? refs rect)))))

(defn- flip-copy
  "Marks the copy as flipped by a newer version."
  [file label]
  (edit-shape file label #(assoc % :touched #{:flip-group})))

(defn- detach-shape
  [file label]
  (let [page (thf/current-page file)]
    (thf/apply-changes file
                       (cll/generate-detach-component (pcb/empty-changes nil (:id page))
                                                      (thi/id label)
                                                      (:data file)
                                                      (:id page)
                                                      {(:id file) file})
                       :validate? false)))

(defn- without-component
  "The shape without the attributes that say which component it shows."
  [shape]
  (dissoc shape :component-id :component-file))

(defn- lost-refs
  "The shapes of the copy whose main shape is not there."
  [file label]
  (let [page (ctn/make-container (thf/current-page file) :page)]
    (->> (cfh/get-children-with-self (:objects page) (thi/id label))
         (filter :shape-ref)
         (remove #(ctf/find-ref-shape file page {} %))
         (mapv :id))))

(t/deftest a-skipped-copy-follows-a-swap-in-its-main
  (let [file  (-> (setup-swapped)
                  (flip-copy :plain-copy))
        file' (tho/swap-component-in-shape file :card-star :heart
                                           :propagate-fn #(tho/propagate-component-changes % :card))
        heart (thc/get-component file :heart)]
    (t/is (= #{} (error-codes file')))
    (t/is (= (:id heart) (:component-id (ths/get-shape file' :plain-star))))
    (t/is (= [] (lost-refs file' :plain-copy)))
    (t/is (= (ths/get-shape file :plain-copy) (ths/get-shape file' :plain-copy)))
    ;; The copy that swapped that star keeps its own swap
    (t/is (= (ths/get-shape file :copy-heart) (ths/get-shape file' :copy-heart)))))

(t/deftest a-skipped-copy-follows-a-detach-in-its-main
  (let [file  (-> (setup-swapped)
                  (flip-copy :plain-copy))
        file' (-> file
                  (detach-shape :card-star)
                  (tho/propagate-component-changes :card))]
    (t/is (= #{} (error-codes file')))
    (t/is (not (ctk/instance-head? (ths/get-shape file' :plain-star))))
    (t/is (= (without-component (ths/get-shape file :plain-star))
             (without-component (ths/get-shape file' :plain-star))))
    (t/is (= (ths/get-shape file :plain-copy) (ths/get-shape file' :plain-copy)))))

(t/deftest a-copy-that-loses-its-only-newer-override-syncs-again
  (let [file' (-> (setup-swapped)
                  (detach-shape :card-star)
                  (change-fill :card-main color-1)
                  (tho/propagate-component-changes :card))
        copy  (ths/get-shape file' :copy)]
    (t/is (= #{} (error-codes file')))
    (t/is (not (ctn/newer-copy? (objects file') copy)))
    (t/is (= color-1 (fill-color file' :copy)))))

(t/deftest a-skipped-copy-follows-a-swap-of-a-head-with-heads-inside
  (let [file  (-> (setup-nested-swap)
                  (flip-copy :outer-copy))
        file' (tho/swap-component-in-shape file :outer-card :star
                                           :propagate-fn #(tho/propagate-component-changes % :outer))]
    (t/is (= #{} (error-codes file')))
    (t/is (= (:id (thc/get-component file :star))
             (:component-id (ths/get-shape file' :nested-card))))
    (t/is (= 1 (count (:shapes (ths/get-shape file' :nested-card)))))
    (t/is (= [] (lost-refs file' :outer-copy)))))

(defn- move-to-page
  [file label]
  (let [page (thf/current-page file)]
    (thf/apply-changes file
                       (-> (pcb/empty-changes nil (:id page))
                           (pcb/with-page page)
                           (pcb/with-objects (:objects page))
                           (cls/generate-relocate uuid/zero 0 #{(thi/id label)}))
                       :validate? false)))

(t/deftest a-skipped-copy-loses-the-shapes-moved-out-of-its-main
  (doseq [label [:card-star :card-group]]
    (let [file  (-> (setup-swapped)
                    (flip-copy :plain-copy))
          file' (-> file
                    (move-to-page label)
                    (tho/propagate-component-changes :card))]
      (t/is (= #{} (error-codes file')))
      (t/is (= [] (lost-refs file' :plain-copy)))
      (t/is (= 2 (count (:shapes (ths/get-shape file' :plain-copy))))))))

(t/deftest a-skipped-copy-keeps-the-shapes-of-a-missing-library
  (let [library (-> (thf/sample-file :library :is-shared true)
                    (tho/add-simple-component :badge :badge-main :badge-rect))
        file    (-> (setup-swapped)
                    (tho/swap-component-in-shape :plain-star :badge
                                                 :library library
                                                 :new-shape-label :copy-badge
                                                 :propagate-fn identity)
                    (flip-copy :plain-copy))
        file'   (tho/propagate-component-changes file :card)]
    (t/is (= [(thi/id :copy-badge)] (take 1 (lost-refs file :plain-copy))))
    (t/is (= (objects file) (objects file')))))

(defn- setup-swapped-for-nested
  "A copy of the card where a newer version swapped the first star for a pair,
  a component with another star inside."
  []
  (-> (setup-swapped)
      (tho/add-frame :pair-main)
      (thc/instantiate-component :star :pair-star :parent-label :pair-main)
      (thc/make-component :pair :pair-main)
      (tho/swap-component-in-shape :plain-star :pair :new-shape-label :copy-pair)
      (edit-shape :copy-pair
                  #(-> (ctk/remove-swap-slot %)
                       (assoc :shape-ref (thi/id :card-star))
                       (update :touched (fnil conj #{}) :swap-group)))))

(t/deftest a-newer-swap-follows-a-swap-in-the-main-of-its-component
  (let [file  (setup-swapped-for-nested)
        file' (tho/swap-component-in-shape file :pair-star :heart
                                           :propagate-fn #(tho/propagate-component-changes % :pair))
        inner (first (:shapes (ths/get-shape file' :copy-pair)))]
    (t/is (= #{} (error-codes file')))
    (t/is (= (:id (thc/get-component file :heart))
             (:component-id (get (objects file') inner))))
    (t/is (= [] (lost-refs file' :plain-copy)))
    (t/is (= (ths/get-shape file :copy-pair) (ths/get-shape file' :copy-pair)))))

(t/deftest a-newer-swap-follows-a-detach-in-the-main-of-its-component
  (let [file  (setup-swapped-for-nested)
        file' (-> file
                  (detach-shape :pair-star)
                  (tho/propagate-component-changes :pair))
        inner (first (:shapes (ths/get-shape file' :copy-pair)))]
    (t/is (= #{} (error-codes file')))
    (t/is (not (ctk/instance-head? (get (objects file') inner))))
    (t/is (= (ths/get-shape file :copy-pair) (ths/get-shape file' :copy-pair)))))

(t/deftest a-skipped-copy-inside-a-main-needs-no-slots-when-its-main-changes
  (let [file (-> (setup-nested-swap)
                 (move-stars-into-group)
                 (tho/propagate-component-changes :card)
                 (tho/propagate-component-changes :outer))]
    (t/is (not (contains? (missing-slot-ids file) (thi/id :outer-heart))))
    (t/is (= #{} (error-codes file)))))

(t/deftest a-reset-leaves-a-swap-of-this-version-inside-a-skipped-copy
  (let [file  (-> (setup-swapped)
                  (tho/swap-component-in-shape :plain-star :heart :new-shape-label :plain-heart)
                  (flip-copy :plain-copy))
        file' (tho/reset-overrides file (ths/get-shape file :plain-heart))]
    (t/is (= (objects file) (objects file')))))

(defn- mirror-copy
  "Mirrors the copy horizontally around its center and gives it the overrides
  `touched`."
  [file label touched]
  (let [root      (ths/get-shape file label)
        modifiers (ctm/resize-modifiers (gpt/point -1 1) (gsh/shape->center root))]
    (-> (reduce (fn [file id]
                  (update-in file
                             [:data :pages-index (:id (thf/current-page file)) :objects id]
                             gsh/transform-shape modifiers))
                file
                (cfh/get-children-ids-with-self (objects file) (:id root)))
        (edit-shape label #(assoc % :touched touched)))))

(defn- geometry
  "The position and flip of the copy and the shapes inside it."
  [file label]
  (mapv #(select-keys % [:points :selrect :flip-x :transform])
        (cfh/get-children-with-self (objects file) (thi/id label))))

(defn- setup-small-star
  "A card of 100x100 with a star of 20x20 at its left, and a copy of it. A heart
  is 40 wide."
  []
  (-> (thf/sample-file :file1)
      (tho/add-simple-component :star :star-main :star-rect
                                :root-params {:width 20 :height 20}
                                :child-params {:width 10 :height 20})
      (tho/add-simple-component :heart :heart-main :heart-rect
                                :root-params {:width 40 :height 20}
                                :child-params {:width 20 :height 20})
      (tho/add-frame :card-main :width 100 :height 100)
      (thc/instantiate-component :star :card-star :parent-label :card-main)
      (thc/make-component :card :card-main)
      (thc/instantiate-component :card :copy :children-labels [:copy-star])))

(t/deftest a-swap-followed-in-a-flipped-copy-is-placed-as-in-any-other-copy
  (let [synced-geometry
        (fn [touched]
          (-> (setup-small-star)
              (mirror-copy :copy touched)
              (tho/swap-component-in-shape :card-star :heart
                                           :propagate-fn #(tho/propagate-component-changes % :card))
              (geometry :copy)))
        expected (synced-geometry #{:geometry-group})]
    (t/is (every? :flip-x expected))
    (t/is (= expected (synced-geometry #{:geometry-group :flip-group})))
    (t/is (= expected (synced-geometry #{:flip-group})))))

(t/deftest a-skipped-copy-loses-its-swap-of-a-shape-moved-out-of-its-main
  (let [file  (-> (setup-swapped)
                  (tho/swap-component-in-shape :plain-star :heart :new-shape-label :plain-heart)
                  (flip-copy :plain-copy))
        file' (-> file
                  (move-to-page :card-star)
                  (tho/propagate-component-changes :card))]
    (t/is (= #{} (error-codes file')))
    (t/is (nil? (ths/get-shape file' :plain-heart)))
    (t/is (= 2 (count (:shapes (ths/get-shape file' :plain-copy)))))))

(t/deftest a-skipped-copy-keeps-its-swap-when-its-main-has-the-shape
  (let [file  (-> (setup-swapped)
                  (tho/swap-component-in-shape :plain-star :heart :new-shape-label :plain-heart)
                  (flip-copy :plain-copy))
        file' (-> file
                  (move-to-page :card-star-2)
                  (tho/propagate-component-changes :card))]
    (t/is (= #{} (error-codes file')))
    (t/is (= (ths/get-shape file :plain-heart) (ths/get-shape file' :plain-heart)))))

(t/deftest a-skipped-copy-keeps-its-swap-when-its-main-groups-the-shape
  (let [file  (-> (setup-swapped)
                  (tho/swap-component-in-shape :plain-star :heart :new-shape-label :plain-heart)
                  (flip-copy :plain-copy))
        file' (-> file
                  (move-stars-into-group)
                  (tho/propagate-component-changes :card))]
    (t/is (= #{} (error-codes file')))
    (t/is (= (ths/get-shape file :plain-heart) (ths/get-shape file' :plain-heart)))))

(t/deftest a-skipped-copy-keeps-its-swap-of-a-shape-of-a-deeper-main
  (let [file  (-> (setup-swapped)
                  (tho/add-frame :outer-main)
                  (thc/instantiate-component :card :outer-card :parent-label :outer-main)
                  (thc/make-component :outer :outer-main)
                  (thc/instantiate-component :outer :outer-copy
                                             :children-labels [:nested-card :nested-star])
                  (tho/swap-component-in-shape :nested-star :heart :new-shape-label :nested-heart)
                  (flip-copy :outer-copy))
        file' (tho/propagate-component-changes file :outer)]
    (t/is (= #{} (error-codes file')))
    (t/is (= (thi/id :card-star) (ctk/get-swap-slot (ths/get-shape file :nested-heart))))
    (t/is (= (objects file) (objects file')))))

(defn- set-grid
  "Makes the shape a grid of three columns with its children in the cells."
  [file label]
  (let [tracks #(vec (repeat % {:type :flex :value 1}))]
    (edit-shape file label
                #(-> %
                     (assoc :layout :grid
                            :layout-grid-dir :row
                            :layout-grid-columns (tracks 3)
                            :layout-grid-rows (tracks 1)
                            :layout-grid-cells {})
                     (ctsl/create-cells [1 1 3 1])
                     (ctsl/assign-cells (objects file))))))

(defn- in-cells
  "The shapes in the grid cells of `label`."
  [file label]
  (->> (ths/get-shape file label)
       :layout-grid-cells
       vals
       (mapcat :shapes)
       set))

(defn- children
  [file label]
  (set (:shapes (ths/get-shape file label))))

(t/deftest a-skipped-copy-has-no-grid-cells-of-the-shapes-it-loses
  (let [file (-> (setup-swapped)
                 (set-grid :card-main)
                 (set-grid :plain-copy)
                 (flip-copy :plain-copy))]
    (t/is (= 3 (count (in-cells file :plain-copy))))
    (doseq [remove-shape [move-to-page tho/delete-shape]]
      (let [file' (-> file
                      (remove-shape :card-star)
                      (tho/propagate-component-changes :card))]
        (t/is (= 2 (count (children file' :plain-copy))))
        (t/is (= (children file' :plain-copy) (in-cells file' :plain-copy)))))))

(t/deftest a-swap-for-a-grid-followed-in-a-skipped-copy-has-its-cells
  (let [file' (-> (setup-swapped-for-nested)
                  (set-grid :pair-main)
                  (thc/instantiate-component :card :other-copy :children-labels [:other-star])
                  (flip-copy :other-copy)
                  (tho/swap-component-in-shape :card-star :pair
                                               :propagate-fn #(tho/propagate-component-changes % :card)))]
    (t/is (= 1 (count (children file' :other-star))))
    (t/is (= (children file' :other-star) (in-cells file' :other-star)))))

(t/deftest a-component-swapped-into-its-own-copy-follows-its-main
  (doseq [label [:item-slot :item-icon]]
    (let [file  (-> (thf/sample-file :file1)
                    (tho/add-simple-component :star :star-main :star-rect)
                    (tho/add-simple-component :heart :heart-main :heart-rect)
                    (tho/add-simple-component :badge :badge-main :badge-rect)
                    (tho/add-frame :item-main)
                    (thc/instantiate-component :heart :item-slot :parent-label :item-main)
                    (thc/instantiate-component :star :item-icon :parent-label :item-main)
                    (thc/make-component :item :item-main)
                    (thc/instantiate-component :item :copy :children-labels [:copy-slot])
                    (tho/swap-component-in-shape :copy-slot :item :new-shape-label :inner-item)
                    (edit-shape :inner-item
                                #(-> (ctk/remove-swap-slot %)
                                     (assoc :shape-ref (thi/id :item-slot))
                                     (update :touched (fnil conj #{}) :swap-group))))
          file' (tho/swap-component-in-shape file label :badge
                                             :propagate-fn #(tho/propagate-component-changes % :item))
          heads (map (objects file') (:shapes (ths/get-shape file' :inner-item)))]
      (t/is (= #{} (error-codes file')))
      (t/is (= 2 (count heads)))
      (t/is (every? ctk/instance-head? heads))
      (t/is (every? #(= 1 (count (:shapes %))) heads)))))

(t/deftest a-skipped-copy-keeps-its-swap-when-a-library-is-missing
  (let [cards (-> (setup-swapped)
                  (assoc :id (thi/new-id! :cards)))
        cards (assoc-in cards [:data :id] (:id cards))]
    (let [library (-> (thf/sample-file :library)
                      (tho/add-frame :outer-main)
                      (thc/instantiate-component :card :outer-card
                                                 :library cards
                                                 :parent-label :outer-main)
                      (thc/make-component :outer :outer-main))
          file    (-> (thf/sample-file :file)
                      (thc/instantiate-component :outer :copy
                                                 :library library
                                                 :children-labels [:nested-card :nested-star])
                      (tho/swap-component-in-shape :nested-star :heart
                                                   :library cards
                                                   :new-shape-label :nested-heart
                                                   :propagate-fn identity)
                      (flip-copy :copy))
          changes (cll/generate-sync-file-changes (pcb/empty-changes)
                                                  nil
                                                  :components
                                                  (:id file)
                                                  nil
                                                  (:id library)
                                                  {(:id file) file (:id library) library}
                                                  (:id file))
          file'   (thf/apply-changes file changes :validate? false)]
      (t/is (some? (ctk/get-swap-slot (ths/get-shape file :nested-heart))))
      (t/is (= (objects file) (objects file'))))))

(defn- setup-swap-inside-newer-swap
  "`setup-swapped-for-nested` where this version swapped the star inside the
  pair of the copy for a heart."
  []
  (let [file (setup-swapped-for-nested)]
    (thi/set-id! :pair-inner (first (:shapes (ths/get-shape file :copy-pair))))
    (tho/swap-component-in-shape file :pair-inner :heart :new-shape-label :inner-heart)))

(t/deftest a-swap-inside-a-newer-swap-is-kept
  (let [file (setup-swap-inside-newer-swap)]
    (doseq [component [:card :pair]]
      (let [file' (tho/propagate-component-changes file component)]
        (t/is (= #{} (error-codes file')))
        (t/is (= (ths/get-shape file :inner-heart) (ths/get-shape file' :inner-heart)))))))

(t/deftest a-swap-inside-a-newer-swap-is-lost-with-the-shape-it-replaced
  (let [file' (-> (setup-swap-inside-newer-swap)
                  (move-to-page :pair-star)
                  (tho/propagate-component-changes :pair))]
    (t/is (= #{} (error-codes file')))
    (t/is (nil? (ths/get-shape file' :inner-heart)))
    (t/is (some? (ths/get-shape file' :copy-pair)))))

(defn- texts
  "The text of the shape, one line per paragraph."
  [file label]
  (txt/content->text (:content (ths/get-shape file label))))

(defn- font-sizes
  [file label]
  (into #{}
        (keep :font-size)
        (txt/node-seq txt/is-text-node? (:content (ths/get-shape file label)))))

(defn- change-font-size
  "Changes the size of the whole text, so its style stays uniform."
  [file label size]
  (edit-shape file label
              (fn [shape]
                (update shape :content
                        (partial txt/transform-nodes
                                 (some-fn txt/is-text-node? txt/is-paragraph-node?)
                                 #(assoc % :font-size size))))))

(defn- repeat-node
  "Adds, after the first node at `path` in the content, a copy of it with other
  text."
  [file label path text]
  (edit-shape file label
              #(update-in % (into [:content] path)
                          (fn [nodes]
                            (conj (vec nodes)
                                  (txt/transform-nodes txt/is-text-node?
                                                       (fn [node] (assoc node :text text))
                                                       (first nodes)))))))

(def ^:private paragraphs-path [:children 0 :children])
(def ^:private runs-path [:children 0 :children 0 :children])

;; A newer version marks an added paragraph or run only as a change of text
(t/deftest a-sync-keeps-the-lines-that-a-newer-version-marked-as-text
  (doseq [[path expected] [[paragraphs-path "hello\nmore"]
                           [runs-path "hellomore"]]]
    (let [file' (-> (setup-text :text-content-text)
                    (repeat-node :copy-text path "more")
                    (change-font-size :main-text "20")
                    (tho/propagate-component-changes :label))]
      (t/is (= expected (texts file' :copy-text)))
      (t/is (= #{"20"} (font-sizes file' :copy-text))))))

(t/deftest a-sync-keeps-a-shorter-text-than-its-main
  (let [file' (-> (setup-text :text-content-text)
                  (repeat-node :main-text paragraphs-path "more")
                  (tho/propagate-component-changes :label))]
    (t/is (= "hello" (texts file' :copy-text)))))

(defn- switch-to-big
  "Switches the copy, keeping its overrides, to a component with the same text
  in another size, and returns the text of the new copy."
  [file]
  (let [file' (-> file
                  (tho/add-frame-with-text :big-main :big-text "hello")
                  (change-font-size :big-text "20")
                  (thc/make-component :big :big-main)
                  (tho/swap-component-in-shape :copy :big
                                               :new-shape-label :big-copy
                                               :keep-touched? true))]
    (thi/set-id! :big-copy-text (first (:shapes (ths/get-shape file' :big-copy))))
    file'))

(t/deftest a-switch-keeps-the-lines-that-a-newer-version-marked-as-text
  (let [file' (-> (setup-text :text-content-text)
                  (repeat-node :copy-text paragraphs-path "more")
                  (switch-to-big))]
    (t/is (= "hello\nmore" (texts file' :big-copy-text)))
    (t/is (= #{"20"} (font-sizes file' :big-copy-text)))))

(t/deftest a-switch-keeps-the-lines-of-a-text-with-mixed-styles
  (let [file' (-> (setup-text :text-content-text)
                  (repeat-node :copy-text paragraphs-path "more")
                  (edit-shape :copy-text
                              #(assoc-in % [:content :children 0 :children 0 :children 0 :font-weight] "700"))
                  (switch-to-big))]
    (t/is (= "hello\nmore" (texts file' :big-copy-text)))))

(defn- takes-newer-overrides?
  [file label]
  (ctf/inherits-newer-overrides? (ctn/make-container (thf/current-page file) :page)
                                 {(:id file) file}
                                 (ths/get-shape file label)))

(t/deftest a-nested-copy-takes-the-newer-overrides-of-an-outer-main
  (let [file (setup-nested-swap)]
    (t/is (true? (takes-newer-overrides? file :nested-card)))
    ;; The main of the outer copy has the swap in itself, not around it
    (t/is (false? (takes-newer-overrides? file :outer-copy)))
    (t/is (false? (takes-newer-overrides? file :plain-copy)))))
