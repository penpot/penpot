;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.logic.chained-propagation-test
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.logic.instances :as cli]
   [app.common.logic.libraries :as cll]
   [app.common.logic.shapes :as cls]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.types.container :as ctn]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(t/deftest a-wide-component-cascade-settles
  (let [labels (mapv #(keyword (str "outer-" %)) (range 102))
        file   (reduce (fn [file label]
                         (let [root (keyword (str (name label) "-main"))
                               head (keyword (str (name label) "-nested"))
                               copy (keyword (str (name label) "-copy"))]
                           (-> file
                               (tho/add-frame root)
                               (thc/instantiate-component :inner head :parent-label root)
                               (thc/make-component label root)
                               (thc/instantiate-component label copy))))
                       (-> (thf/sample-file :file1)
                           (tho/add-simple-component :inner :inner-main :inner-child))
                       labels)
        file   (ths/update-shape file :inner-child :fills
                                 (ths/sample-fills-color :fill-color "#FF0000"))
        result (cll/generate-sync-components-cascade
                (pcb/empty-changes) (:id file) #{(thi/id :inner)}
                {(:id file) file} (:id file))
        synced (thf/apply-changes file (:changes result))]
    (t/is (= 103 (count (:component-ids result))))
    (doseq [label labels]
      (t/is (= "#FF0000" (tho/bottom-fill-color synced (keyword (str (name label) "-copy"))))))))

(defn- first-fill-color [file tag]
  (-> (ths/get-shape file tag)
      (:fills)
      first
      :fill-color))

(defn- first-child-fill-color [file tag]
  (let [shape (ths/get-shape file tag)]
    (-> (ths/get-shape-by-id file (first (:shapes shape)))
        (:fills)
        first
        :fill-color)))

(defn- add-nesting-component
  "`file` with a component `label`, whose main `root-label` holds a copy of
  each component of `heads`, a map of the label of a copy to the label of
  its component."
  [file label root-label heads]
  (-> (reduce (fn [file [head-label component-label]]
                (thc/instantiate-component file component-label head-label :parent-label root-label))
              (tho/add-frame file root-label)
              heads)
      (thc/make-component label root-label)))

(defn- sync-cascade
  "The sync of the components `labels` of `file`, as the result of the
  cascade and the file after it."
  [file & labels]
  (let [result (cll/generate-sync-components-cascade
                (pcb/empty-changes) (:id file) (into #{} (map thi/id) labels)
                {(:id file) file} (:id file))]
    [result (thf/apply-changes file (:changes result))]))

(defn- set-red
  [file label]
  (ths/update-shape file label :fills (ths/sample-fills-color :fill-color "#FF0000")))

(t/deftest a-component-reached-by-paths-of-different-length-syncs-once
  ;; :d holds :a, and also :c, that holds :b, that holds :a
  (let [file            (-> (thf/sample-file :file1)
                            (tho/add-simple-component :a :a-root :a-child)
                            (add-nesting-component :b :b-root {:b-head :a})
                            (add-nesting-component :c :c-root {:c-head :b})
                            (add-nesting-component :d :d-root {:d-head-a :a :d-head-c :c})
                            (thc/instantiate-component :d :d-copy)
                            (set-red :a-child))
        [result synced] (sync-cascade file :a)]
    (t/is (= #{(thi/id :a) (thi/id :b) (thi/id :c) (thi/id :d)} (:component-ids result)))
    (t/is (= 4 (:passes result)))
    (t/is (= "#FF0000" (tho/bottom-fill-color synced :d-head-a)))
    (t/is (= "#FF0000" (tho/bottom-fill-color synced :d-head-c)))
    (t/is (= "#FF0000" (tho/bottom-fill-color synced :d-copy)))))

(t/deftest a-path-through-a-deleted-component-syncs-each-component-once
  ;; As above, with :b deleted: its stored main still passes the change on
  (let [file            (-> (thf/sample-file :file1)
                            (tho/add-simple-component :a :a-root :a-child)
                            (add-nesting-component :b :b-root {:b-head :a})
                            (add-nesting-component :c :c-root {:c-head :b})
                            (add-nesting-component :d :d-root {:d-head-a :a :d-head-c :c})
                            (thc/instantiate-component :d :d-copy)
                            (tho/delete-shape :b-root)
                            (set-red :a-child))
        [result synced] (sync-cascade file :a :c)]
    (t/is (= #{(thi/id :a) (thi/id :b) (thi/id :c) (thi/id :d)} (:component-ids result)))
    (t/is (= 4 (:passes result)))
    (t/is (= "#FF0000" (tho/bottom-fill-color synced :d-head-c)))
    (t/is (= "#FF0000" (tho/bottom-fill-color synced :d-copy)))))

(t/deftest components-that-hold-each-other-settle
  ;; A damaged file: the main of :a holds a head of :b, whose main holds :a
  (let [file            (-> (thf/sample-file :file1)
                            (tho/add-simple-component :a :a-root :a-child)
                            (add-nesting-component :b :b-root {:b-head :a})
                            (thc/instantiate-component :b :b-copy)
                            (tho/add-frame :a-inner :parent-label :a-root)
                            (ths/update-shape :a-inner :component-id (thi/id :b))
                            (ths/update-shape :a-inner :component-file (thi/id :file1))
                            (set-red :a-child))
        [result synced] (sync-cascade file :a :b)]
    (t/is (= #{(thi/id :a) (thi/id :b)} (:component-ids result)))
    (t/is (= "#FF0000" (first-child-fill-color synced :b-head)))))

(t/deftest a-copy-that-the-cascade-nests-in-a-main-syncs-too
  ;; The main of :b just got a copy of :x, that the copy of :b in the main
  ;; of :c doesn't have yet, and :x changed too
  (let [file            (-> (thf/sample-file :file1)
                            (tho/add-simple-component :x :x-root :x-child)
                            (tho/add-frame :b-root)
                            (thc/make-component :b :b-root)
                            (add-nesting-component :c :c-root {:c-head :b})
                            (thc/instantiate-component :c :c-copy)
                            (thc/instantiate-component :x :b-head-x :parent-label :b-root)
                            (set-red :x-child))
        [result synced] (sync-cascade file :b :x)]
    (t/is (= #{(thi/id :x) (thi/id :b) (thi/id :c)} (:component-ids result)))
    (t/is (= 3 (:passes result)))
    (t/is (= "#FF0000" (tho/bottom-fill-color synced :c-head)))
    (t/is (= "#FF0000" (tho/bottom-fill-color synced :c-copy)))))

(defn- pull
  "`file` after syncing its copies of `component-ids`, an id or a set of
  them, of `library`."
  [file library component-ids]
  (let [result (cll/generate-sync-file-cascade
                (pcb/empty-changes) nil :components (:id file) component-ids (:id library)
                {(:id file) file (:id library) library} (:id file))]
    (thf/apply-changes file (:changes result))))

(t/deftest a-set-of-library-components-syncs-as-one-after-another
  ;; The main of :local, a component of the file, holds copies of both
  (let [library  (-> (thf/sample-file :library :is-shared true)
                     (tho/add-simple-component :a :a-root :a-child)
                     (tho/add-simple-component :b :b-root :b-child))
        file     (-> (thf/sample-file :file1)
                     (tho/add-frame :local-root)
                     (thc/instantiate-component :a :a-head :parent-label :local-root :library library)
                     (thc/instantiate-component :b :b-head :parent-label :local-root :library library)
                     (thc/make-component :local :local-root)
                     (thc/instantiate-component :local :local-copy
                                                :children-labels [:copy-a-head :copy-b-head]))
        library  (-> library (set-red :a-child) (set-red :b-child))
        together (pull file library #{(thi/id :a) (thi/id :b)})
        apart    (-> file
                     (pull library (thi/id :a))
                     (pull library (thi/id :b)))]
    (t/is (= (:objects (thf/current-page apart)) (:objects (thf/current-page together))))
    (doseq [label [:a-head :b-head :copy-a-head :copy-b-head]]
      (t/is (= "#FF0000" (tho/bottom-fill-color together label))))))

(t/deftest a-cascade-reports-the-components-its-first-pass-changed
  ;; The main of :b holds a copy of :a. A sync that starts from another asset,
  ;; or from another library, changes :a in its first pass and :b after it.
  (t/testing "from a color"
    (let [file   (-> (thf/sample-file :file1)
                     (ths/add-sample-library-color :color :color "#FF0000")
                     (tho/add-simple-component :a :a-root :a-child))
          file   (-> file
                     (ths/update-shape :a-child :fills
                                       (ths/sample-fills-color :fill-color "#000000"
                                                               :fill-color-ref-id (thi/id :color)
                                                               :fill-color-ref-file (:id file)))
                     (add-nesting-component :b :b-root {:b-head :a}))
          result (cll/generate-sync-file-cascade
                  (pcb/empty-changes) nil :colors (:id file) (thi/id :color) (:id file)
                  {(:id file) file} (:id file))]
      (t/is (= #{(thi/id :a) (thi/id :b)} (:changed-ids result)))))

  (t/testing "from a component of another library"
    (let [library (-> (thf/sample-file :library :is-shared true)
                      (tho/add-simple-component :lib :lib-root :lib-child))
          file    (-> (thf/sample-file :file1)
                      (tho/add-frame :a-root)
                      (thc/instantiate-component :lib :lib-head :parent-label :a-root :library library)
                      (thc/make-component :a :a-root)
                      (add-nesting-component :b :b-root {:b-head :a}))
          library (set-red library :lib-child)
          result  (cll/generate-sync-file-cascade
                   (pcb/empty-changes) nil :components (:id file) (thi/id :lib) (:id library)
                   {(:id file) file (:id library) library} (:id file))]
      (t/is (= #{(thi/id :a) (thi/id :b)} (:changed-ids result))))))

;; Related .penpot file: common/test/cases/chained-components-changes-propagation.penpot
(t/deftest test-propagation-with-anidated-components
  (letfn [(setup []
            (-> (thf/sample-file :file1)
                (tho/add-frame :frame-comp-1)
                (ths/add-sample-shape :rectangle :parent-label :frame-comp-1 :fills (ths/sample-fills-color :fill-color "#2653d8"))
                (thc/make-component :comp-1 :frame-comp-1)

                (tho/add-frame :frame-comp-2)
                (thc/instantiate-component :comp-1 :copy-comp-1 :parent-label :frame-comp-2 :children-labels [:rect-comp-2])
                (thc/make-component :comp-2 :frame-comp-2)

                (tho/add-frame :frame-comp-3)
                (thc/instantiate-component :comp-2 :copy-comp-2  :parent-label :frame-comp-3 :children-labels [:comp-1-comp-2])
                (thc/make-component :comp-3 :frame-comp-3)))

          (propagate-all-component-changes [file]
            (-> file
                (tho/propagate-component-changes :comp-1)
                (tho/propagate-component-changes :comp-2)))

          (fill-colors [file]
            [(tho/bottom-fill-color file :frame-comp-1)
             (tho/bottom-fill-color file :frame-comp-2)
             (tho/bottom-fill-color file :frame-comp-3)])

          (validate [file validator]
            (validator file)
            file)]

    (-> (setup)
        ;; Change the color of Comp1 inside Comp2 to red. It will propagate to Comp1 inside Comp3
        (tho/update-bottom-color :frame-comp-2 "#FF0000" :propagate-fn propagate-all-component-changes)
        (validate #(t/is (= (fill-colors %) ["#2653d8" "#FF0000" "#FF0000"])))

        ;; Change the color of Comp1 inside Comp3 to green.
        (tho/update-bottom-color :frame-comp-3 "#00FF00" :propagate-fn propagate-all-component-changes)
        (validate #(t/is (= (fill-colors %) ["#2653d8" "#FF0000" "#00FF00"])))

        ;; Select Comp1 inside Comp3, and do a ‘Reset override’ 
        ;; Desired result: Comp1 inside Comp3 change its color to red, like Comp1 inside Comp2.
        (tho/reset-overrides-in-first-child :copy-comp-2)
        (validate #(t/is (= (fill-colors %) ["#2653d8" "#FF0000" "#FF0000"]))))))

(t/deftest test-propagation-with-deleted-component
  (letfn [(setup []
            (-> (thf/sample-file :file1)
                (tho/add-frame :frame-comp-4)
                (ths/add-sample-shape :rectangle :parent-label :frame-comp-4 :fills (ths/sample-fills-color :fill-color "#b1b2b5"))
                (thc/make-component :comp-4 :frame-comp-4)

                (tho/add-frame :frame-comp-5)
                (thc/instantiate-component :comp-4 :copy-comp-4 :parent-label :frame-comp-5 :children-labels [:rect-comp-5])
                (thc/make-component :comp-5 :frame-comp-5)

                (tho/add-frame :frame-comp-6)
                (thc/instantiate-component :comp-5 :copy-comp-5  :parent-label :frame-comp-6 :children-labels [:comp-4-comp-5])
                (thc/make-component :comp-6 :frame-comp-6)

                (thc/instantiate-component :comp-5 :loose-copy-comp-5)))

          (propagate-all-component-changes [file]
            (-> file
                (tho/propagate-component-changes :comp-4)
                (tho/propagate-component-changes :comp-5)))

          (stored-fill-color [file]
            (let [component (thc/get-component file :comp-5 :include-deleted? true)]
              (when (:deleted component)
                (->> (vals (:objects component))
                     (some #(when (= :rect (:type %))
                              (-> % :fills first :fill-color)))))))

          (fill-colors [file]
            [(tho/bottom-fill-color file :frame-comp-4)
             (tho/bottom-fill-color file :frame-comp-5)
             (tho/bottom-fill-color file :frame-comp-6)
             (tho/bottom-fill-color file :loose-copy-comp-5)])

          (restore-comp-5 [file]
            (let [page (thf/current-page file)]
              (thf/apply-changes file
                                 (cli/generate-restore-component (pcb/empty-changes)
                                                                 (:data file)
                                                                 (thi/id :comp-5)
                                                                 (:id file)
                                                                 page
                                                                 (:objects page)))))

          (validate [file validator]
            (validator file)
            file)]

    (-> (setup)
        ;; Delete Comp5.
        (tho/delete-shape :frame-comp-5)
        (validate #(t/is (= (fill-colors %) ["#b1b2b5" nil "#b1b2b5" "#b1b2b5"])))

        ;; Change the color of Comp4
        ;; Desired result: the deleted Comp5 keeps passing the change on, to
        ;; its stored main, its copy and Comp6
        (tho/update-bottom-color :frame-comp-4 "#FF0000" :propagate-fn propagate-all-component-changes)
        (validate #(t/is (= (fill-colors %) ["#FF0000" nil "#FF0000" "#FF0000"])))
        (validate #(t/is (= (stored-fill-color %) "#FF0000")))

        ;; Restore Comp5: its main comes back up to date
        (restore-comp-5)
        (validate #(t/is (= (fill-colors %) ["#FF0000" "#FF0000" "#FF0000" "#FF0000"]))))))
