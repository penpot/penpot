;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files-migrations-0033-test
  "Regression coverage for the shape tree traversal of the
  `0033-normalize-main-instance-names-v3` migration.

  The migration walks a container from its root down, following the
  `:shapes` vectors. A file can hold a `:shapes` entry pointing to a
  shape that is not in the `:objects` map (a dangling reference). The
  repair that runs before the walk drops it instead of storing a nil
  shape into the `:objects` map, and the walk keeps normalizing the
  names of the shapes that do exist. A container whose root is a stub
  with no `:id` is walked from the children of the stub, and a cycle in
  `:shapes` is removed: a shape that lists itself or one of its
  ancestors loses that id."
  (:require
   [app.common.files.migrations :as cfm]
   [app.common.files.validate :as cfv]
   [app.common.types.file :as ctf]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(def ^:private migration "0033-normalize-main-instance-names-v3")

(defn- make-root
  [children]
  (cts/setup-shape {:id uuid/zero
                    :type :frame
                    :name "Root"
                    :shapes children}))

(defn- make-main-instance
  "A frame declared as the main instance of a component."
  [main-id file-id component-id name]
  (-> (cts/setup-shape {:id main-id :type :frame :name name})
      (assoc :main-instance true
             :component-id component-id
             :component-file file-id)))

(defn- page-data
  "File data with a single page owning `objects`."
  [page-id objects]
  {:pages-index {page-id {:id page-id :objects objects}}})

(defn- component-data
  "File data with a single component owning `objects`."
  [component-id objects]
  {:components {component-id {:id component-id :objects objects}}})

;; --- A missing child is dropped, and never becomes a nil shape

(t/deftest missing-child-of-a-page-does-not-create-a-nil-shape
  (let [page-id   (uuid/next)
        child-id  (uuid/next)
        root      (make-root [child-id])
        data      (page-data page-id {uuid/zero root})
        migrated  (cfm/migrate-data data migration)
        objects'  (get-in migrated [:pages-index page-id :objects])]

    (t/is (not (contains? objects' nil))
          "no nil key is added to the objects map")
    (t/is (= 1 (count objects'))
          "the objects map keeps only the shapes that exist")
    (t/is (= (assoc root :shapes []) (get objects' uuid/zero))
          "the dangling child is dropped, the rest of the root is left untouched")))

(t/deftest missing-child-of-a-component-does-not-create-a-nil-shape
  (let [component-id (uuid/next)
        child-id     (uuid/next)
        root         (make-root [child-id])
        data         (component-data component-id {uuid/zero root})
        migrated     (cfm/migrate-data data migration)
        objects'     (get-in migrated [:components component-id :objects])]

    (t/is (not (contains? objects' nil))
          "no nil key is added to the objects map")
    (t/is (= 1 (count objects'))
          "the objects map keeps only the shapes that exist")
    (t/is (= (assoc root :shapes []) (get objects' uuid/zero))
          "the dangling child is dropped, the rest of the component root is left untouched")))

(t/deftest missing-child-deep-in-the-tree-does-not-create-a-nil-shape
  (let [page-id    (uuid/next)
        frame-id   (uuid/next)
        missing-id (uuid/next)
        frame      (-> (cts/setup-shape {:id frame-id :type :frame :name "Frame"})
                       (assoc :shapes [missing-id]))
        data       (page-data page-id {uuid/zero (make-root [frame-id])
                                       frame-id frame})
        migrated   (cfm/migrate-data data migration)
        objects'   (get-in migrated [:pages-index page-id :objects])]

    (t/is (not (contains? objects' nil))
          "no nil key is added to the objects map")
    (t/is (= (assoc frame :shapes []) (get objects' frame-id))
          "the missing child is dropped, the rest of its parent is left untouched")))

;; --- The behavior: names keep being normalized next to a missing child

(t/deftest main-instance-of-a-page-is-renamed-next-to-a-missing-child
  (let [file-id      (uuid/next)
        page-id      (uuid/next)
        component-id (uuid/next)
        main-id      (uuid/next)
        missing-id   (uuid/next)
        main-shape   (make-main-instance main-id file-id component-id "Group/Name")
        data         (assoc (page-data page-id {uuid/zero (make-root [missing-id main-id])
                                                main-id main-shape})
                            :components {component-id {:id component-id
                                                       :name "Name"
                                                       :path "Group"
                                                       :main-instance-id main-id}})
        migrated     (cfm/migrate-data data migration)
        objects'     (get-in migrated [:pages-index page-id :objects])]

    (t/is (not (contains? objects' nil))
          "no nil key is added to the objects map")
    (t/is (= "Group / Name" (get-in objects' [main-id :name]))
          "the main instance takes the path and name of its component")))

(t/deftest main-instance-of-a-component-is-renamed-next-to-a-missing-child
  (let [file-id      (uuid/next)
        component-id (uuid/next)
        main-id      (uuid/next)
        missing-id   (uuid/next)
        main-shape   (make-main-instance main-id file-id component-id "Group/Name")
        data         (component-data component-id {uuid/zero (make-root [missing-id main-id])
                                                   main-id main-shape})
        data         (assoc-in data [:components component-id :name] "Name")
        data         (assoc-in data [:components component-id :path] "Group")
        data         (assoc-in data [:components component-id :main-instance-id] main-id)
        migrated     (cfm/migrate-data data migration)
        objects'     (get-in migrated [:components component-id :objects])]

    (t/is (not (contains? objects' nil))
          "no nil key is added to the objects map")
    (t/is (= "Group / Name" (get-in objects' [main-id :name]))
          "the main instance takes the path and name of its component")))

;; --- A container that lost its root shape
;;
;; A container can keep, under `uuid/zero`, a stub of its root made only
;; of a `:shapes` vector, with no `:id` and no `:parent-id`. The stub has
;; no parent, so it is taken as the container root. In a page the stub is
;; replaced by a real root; a component keeps it. The walk must not ask
;; for a shape with a nil id, and must still reach the stub's children.

(def ^:private stub-root
  {:shapes []})

(t/deftest page-with-a-stub-root-renames-its-main-instances
  (let [file-id      (uuid/next)
        page-id      (uuid/next)
        component-id (uuid/next)
        main-id      (uuid/next)
        main-shape   (-> (make-main-instance main-id file-id component-id "Group/Name")
                         (assoc :parent-id uuid/zero :frame-id uuid/zero))
        stub         (assoc stub-root :shapes [main-id])
        data         (assoc (page-data page-id {uuid/zero stub
                                                main-id main-shape})
                            :components {component-id {:id component-id
                                                       :name "Name"
                                                       :path "Group"
                                                       :main-instance-id main-id}})
        migrated     (cfm/migrate-data data migration)
        objects'     (get-in migrated [:pages-index page-id :objects])
        root'        (get objects' uuid/zero)]

    (t/is (and (= uuid/zero (:id root')) (= :frame (:type root')))
          "the stub root of a page becomes a real root")
    (t/is (= [main-id] (:shapes root'))
          "the new root keeps the children of the stub")
    (t/is (= "Group / Name" (get-in objects' [main-id :name]))
          "the main instance under the stub takes the path and name of its component")))

(t/deftest component-with-a-stub-root-renames-its-main-instances
  (let [file-id      (uuid/next)
        component-id (uuid/next)
        main-id      (uuid/next)
        main-shape   (-> (make-main-instance main-id file-id component-id "Group/Name")
                         (assoc :parent-id uuid/zero :frame-id uuid/zero))
        stub         (assoc stub-root :shapes [main-id])
        data         (-> (component-data component-id {uuid/zero stub
                                                       main-id main-shape})
                         (update-in [:components component-id] assoc
                                    :name "Name"
                                    :path "Group"
                                    :main-instance-id main-id))
        migrated     (cfm/migrate-data data migration)
        objects'     (get-in migrated [:components component-id :objects])]

    (t/is (= stub (get objects' uuid/zero))
          "the stub root is left untouched")
    (t/is (= "Group / Name" (get-in objects' [main-id :name]))
          "the main instance under the stub takes the path and name of its component")))

;; --- A cycle in the shape tree
;;
;; A shape can be listed inside its own subtree. The walk removes the id
;; that closes the loop, so the render, the validation and its repair
;; never meet the cycle.

(t/deftest page-with-a-cycle-in-its-shapes-migrates
  (let [file-id      (uuid/next)
        page-id      (uuid/next)
        component-id (uuid/next)
        main-id      (uuid/next)
        frame-id     (uuid/next)
        ;; The main instance lists the frame that contains it as a child.
        main-shape   (-> (make-main-instance main-id file-id component-id "Group/Name")
                         (assoc :parent-id frame-id :frame-id frame-id :shapes [frame-id]))
        frame        (cts/setup-shape {:id frame-id
                                       :type :frame
                                       :name "Frame"
                                       :parent-id uuid/zero
                                       :frame-id uuid/zero
                                       :shapes [main-id frame-id]})
        data         (assoc (page-data page-id {uuid/zero (make-root [frame-id])
                                                frame-id frame
                                                main-id main-shape})
                            :components {component-id {:id component-id
                                                       :name "Name"
                                                       :path "Group"
                                                       :main-instance-id main-id}})
        migrated     (cfm/migrate-data data migration)
        objects'     (get-in migrated [:pages-index page-id :objects])]

    (t/is (= "Group / Name" (get-in objects' [main-id :name]))
          "the main instance in the cycle takes the path and name of its component")
    (t/is (= [] (get-in objects' [main-id :shapes]))
          "the main instance no longer lists the frame that holds it")
    (t/is (= [main-id] (get-in objects' [frame-id :shapes]))
          "the frame no longer lists itself and keeps its real child")
    (t/is (= [frame-id] (get-in objects' [uuid/zero :shapes]))
          "a shape outside the cycle does not change")))

(t/deftest shape-listed-by-two-parents-is-not-a-cycle
  ;; A shape listed by two parents that are not its descendants does not
  ;; close a loop, so both parents keep it.
  (let [page-id   (uuid/next)
        a-id      (uuid/next)
        b-id      (uuid/next)
        rect-id   (uuid/next)
        frame     (fn [id] (cts/setup-shape {:id id :type :frame :name "Frame"
                                             :parent-id uuid/zero :frame-id uuid/zero
                                             :shapes [rect-id]}))
        rect      (cts/setup-shape {:id rect-id :type :rect :name "Rect"
                                    :parent-id a-id :frame-id a-id})
        data      (page-data page-id {uuid/zero (make-root [a-id b-id])
                                      a-id (frame a-id)
                                      b-id (frame b-id)
                                      rect-id rect})
        objects'  (get-in (cfm/migrate-data data migration) [:pages-index page-id :objects])]

    (t/is (= [rect-id] (get-in objects' [a-id :shapes])))
    (t/is (= [rect-id] (get-in objects' [b-id :shapes])))))

;; --- The whole load path
;;
;; `migrate-file` checks the file data against the schema after running
;; the migrations. A stub root in a page is not a shape, so the migration
;; must leave a real root there, or the file still cannot be opened. (The
;; component schema accepts the stub, so components keep it.)

(defn- file-pending-v3
  "A new file that only needs the v3 migration."
  []
  (-> (ctf/make-file {:name "Stub root"})
      (assoc :migrations (disj cfm/available-migrations migration))))

(t/deftest page-with-a-stub-root-loads
  (let [file      (file-pending-v3)
        page-id   (first (get-in file [:data :pages]))
        rect-id   (uuid/next)
        rect      (cts/setup-shape {:id rect-id :type :rect :name "Rect"
                                    :parent-id uuid/zero :frame-id uuid/zero})
        file      (assoc-in file [:data :pages-index page-id :objects]
                            {uuid/zero {:shapes [rect-id]}
                             rect-id rect})
        file'     (cfm/migrate-file file {})
        root      (get-in file' [:data :pages-index page-id :objects uuid/zero])]

    (t/is (= uuid/zero (:id root)) "the stub becomes a real root")
    (t/is (= :frame (:type root)))
    (t/is (= [rect-id] (:shapes root)) "the root keeps the children of the stub")))

(t/deftest page-with-a-cycle-in-its-shapes-validates
  ;; The validation walks `:shapes` from the root too: it must report the
  ;; cycle instead of recursing forever.
  (let [file      (ctf/make-file {:name "Cycle" :features #{"components/v2"}})
        page-id   (first (get-in file [:data :pages]))
        frame-id  (uuid/next)
        frame     (cts/setup-shape {:id frame-id :type :frame :name "Frame"
                                    :parent-id uuid/zero :frame-id uuid/zero
                                    :shapes [frame-id]})
        file      (-> file
                      (assoc-in [:data :pages-index page-id :objects frame-id] frame)
                      (update-in [:data :pages-index page-id :objects uuid/zero :shapes]
                                 conj frame-id))
        errors    (cfv/validate-file file {})]

    (t/is (seq errors) "the cycle is reported")))

(t/deftest page-with-a-cycle-loads-without-errors
  ;; After the migration the file has no cycle left, so the validation
  ;; finds nothing to repair.
  (let [file      (-> (ctf/make-file {:name "Cycle" :features #{"components/v2"}})
                      (assoc :migrations (disj cfm/available-migrations migration)))
        page-id   (first (get-in file [:data :pages]))
        frame-id  (uuid/next)
        rect-id   (uuid/next)
        frame     (cts/setup-shape {:id frame-id :type :frame :name "Frame"
                                    :parent-id uuid/zero :frame-id uuid/zero
                                    :shapes [rect-id frame-id]})
        rect      (cts/setup-shape {:id rect-id :type :rect :name "Rect"
                                    :parent-id frame-id :frame-id frame-id
                                    :shapes [frame-id]})
        file      (-> file
                      (assoc-in [:data :pages-index page-id :objects frame-id] frame)
                      (assoc-in [:data :pages-index page-id :objects rect-id] rect)
                      (update-in [:data :pages-index page-id :objects uuid/zero :shapes]
                                 conj frame-id))
        file'     (cfm/migrate-file file {})
        objects'  (get-in file' [:data :pages-index page-id :objects])]

    (t/is (= [rect-id] (get-in objects' [frame-id :shapes])))
    (t/is (empty? (get-in objects' [rect-id :shapes])))
    (t/is (empty? (cfv/validate-file file' {})) "the validation reports no errors")))
