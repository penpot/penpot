;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files.validate-test
  "Exhaustive tests for the change-scoped partial validation functions in
   app.common.files.validate and their JVM selection and local checks:

     - validate-file-affected   – returns nil or list of errors
     - validate-file-affected!  – same but raises on non-empty errors
     - validate-file-schema-affected! – schema check of the touched pages
     - process-change :validate-shapes – validates the shapes of a commit
       on the frontend and raises the errors it finds; the backend ignores
       the change

   The tests verify the scoping logic implemented by extract-affected-ids
   (tested indirectly) by injecting controlled broken states into specific
   pages / components and confirming that only the expected entities are
   validated."
  (:require
   #?(:clj [app.common.test-helpers.variants :as thv])
   #?(:clj [app.common.types.page :as ctp])
   #?(:clj [app.common.types.shape :as cts])
   [app.common.files.changes :as ch]
   [app.common.files.validate :as cfv]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.types.file :as ctf]
   [app.common.types.pages-list :as ctpl]
   [app.common.types.shape-tree :as ctst]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

;; ----------------------------------------------------------------
;; Test-local helpers
;; ----------------------------------------------------------------

(defn- inject-broken-child-in
  "Add a reference to a non-existent shape ID to the children list of the
  shape identified by `shape-id` on the page identified by `page-label`.

  This causes `check-parent-children` to report a :child-not-found
  error whenever that shape is validated."
  [file page-label shape-id]
  (let [page-id    (thi/id page-label)
        missing-id (uuid/next)]
    (ctf/update-file-data
     file
     (fn [file-data]
       (ctpl/update-page
        file-data
        page-id
        (fn [page]
          (let [shape (ctst/get-shape page shape-id)]
            (ctst/set-shape page (update shape :shapes conj missing-id)))))))))

(defn- inject-broken-child
  "Add a reference to a non-existent shape ID to the root shape's
  children list on the page identified by `page-label`.

  This causes `check-parent-children` to report a :child-not-found
  error whenever that page is validated."
  [file page-label]
  (inject-broken-child-in file page-label uuid/zero))

(defn- inject-invalid-page
  "Give the page identified by `page-label` a name that is not a string,
  so the page fails the file schema check."
  [file page-label]
  (ctf/update-file-data
   file
   (fn [file-data]
     (ctpl/update-page file-data (thi/id page-label) #(assoc % :name 42)))))

(defn- inject-broken-component
  "Add a deleted component with `:objects nil` to the file.

  This causes `check-component` to report a
  :component-nil-objects-not-allowed error whenever that component is
  validated.  The component id is registered under `comp-label` in the
  ids-map so callers can look it up with `(thi/id comp-label)`."
  [file comp-label]
  (let [comp-id (thi/new-id! comp-label)]
    (ctf/update-file-data
     file
     (fn [file-data]
       (assoc-in file-data [:components comp-id]
                 {:id               comp-id
                  :name             "broken-component"
                  :objects          nil
                  :deleted          true
                  :main-instance-id (uuid/next)
                  :main-instance-page (uuid/next)})))))

(defn- remove-main
  "Remove the main root `root-label` and its child `child-label` from the
  page objects and from the root shape's children, leaving the component
  in place."
  [file page-label root-label child-label]
  (ctf/update-file-data
   file
   (fn [file-data]
     (ctpl/update-page
      file-data
      (thi/id page-label)
      (fn [page]
        (-> page
            (update :objects dissoc (thi/id root-label) (thi/id child-label))
            (update-in [:objects uuid/zero :shapes]
                       (fn [ids] (filterv #(not= % (thi/id root-label)) ids)))))))))

;; ----------------------------------------------------------------
;; 1. Feature gate
;; ----------------------------------------------------------------

(t/deftest validate-file-affected-no-feature
  (t/testing "returns nil when file does not have the components/v2 feature"
    (let [file    (-> (thf/sample-file :file1 :page-label :page1)
                      (assoc :features #{}))
          page-id (thi/id :page1)
          changes [{:type :add-obj :page-id page-id :id (uuid/next)}]]
      (t/is (nil? (cfv/validate-file-affected file {} changes))))))

;; ----------------------------------------------------------------
;; 2. Empty changes – nothing to validate
;; ----------------------------------------------------------------

(t/deftest validate-file-affected-empty-changes
  (t/testing "returns nil when the changes list is empty"
    (let [file (thf/sample-file :file1 :page-label :page1)]
      (t/is (nil? (cfv/validate-file-affected file {} []))))))

;; ----------------------------------------------------------------
;; 3. Page-level scoping – add-obj / mod-obj / fix-obj key: :page-id
;; ----------------------------------------------------------------

(t/deftest validate-file-affected-page-scoping-misses-untouched-page
  (t/testing "add-obj on page1 does not validate broken page2"
    (let [file     (-> (thf/sample-file :file1 :page-label :page1)
                       (thf/add-sample-page :page2))
          file'    (inject-broken-child file :page2)
          page1-id (thi/id :page1)
          ;; The change only touches page1
          changes  [{:type :add-obj :page-id page1-id :id (uuid/next)}]]
      (t/is (nil? (cfv/validate-file-affected file' {} changes)))))

  (t/testing "mod-obj on page1 does not validate broken page2"
    (let [file     (-> (thf/sample-file :file1 :page-label :page1)
                       (thf/add-sample-page :page2))
          file'    (inject-broken-child file :page2)
          page1-id (thi/id :page1)
          changes  [{:type :mod-obj :page-id page1-id :id uuid/zero
                     :operations [{:type :set :attr :name :val "root"}]}]]
      (t/is (nil? (cfv/validate-file-affected file' {} changes)))))

  (t/testing "fix-obj on page1 does not validate broken page2"
    (let [file     (-> (thf/sample-file :file1 :page-label :page1)
                       (thf/add-sample-page :page2))
          file'    (inject-broken-child file :page2)
          page1-id (thi/id :page1)
          changes  [{:type :fix-obj :page-id page1-id :id (uuid/next)
                     :operations []}]]
      (t/is (nil? (cfv/validate-file-affected file' {} changes))))))

(t/deftest validate-file-affected-page-scoping-catches-error-on-touched-page
  (t/testing "add-obj on broken page1 surfaces the error"
    (let [file     (thf/sample-file :file1 :page-label :page1)
          file'    (inject-broken-child file :page1)
          page1-id (thi/id :page1)
          changes  [{:type :add-obj :page-id page1-id :id (uuid/next)}]]
      (let [errors (cfv/validate-file-affected file' {} changes)]
        (t/is (seq errors))
        (t/is (some #(= :child-not-found (:code %)) errors)))))

  (t/testing "mod-obj on broken page1 surfaces the error"
    (let [file     (thf/sample-file :file1 :page-label :page1)
          file'    (inject-broken-child file :page1)
          page1-id (thi/id :page1)
          changes  [{:type :mod-obj :page-id page1-id :id uuid/zero
                     :operations [{:type :set :attr :name :val "root"}]}]]
      (let [errors (cfv/validate-file-affected file' {} changes)]
        (t/is (seq errors))
        (t/is (some #(= :child-not-found (:code %)) errors)))))

  (t/testing "reg-objects on broken page1 surfaces the error"
    (let [file     (thf/sample-file :file1 :page-label :page1)
          file'    (inject-broken-child file :page1)
          page1-id (thi/id :page1)
          changes  [{:type :reg-objects :page-id page1-id :shapes []}]]
      (let [errors (cfv/validate-file-affected file' {} changes)]
        (t/is (seq errors))
        (t/is (some #(= :child-not-found (:code %)) errors)))))

  (t/testing "mov-objects on broken page1 surfaces the error"
    (let [file     (thf/sample-file :file1 :page-label :page1)
          file'    (inject-broken-child file :page1)
          page1-id (thi/id :page1)
          changes  [{:type :mov-objects :page-id page1-id :parent-id uuid/zero :shapes []}]]
      (let [errors (cfv/validate-file-affected file' {} changes)]
        (t/is (seq errors))
        (t/is (some #(= :child-not-found (:code %)) errors))))))

;; ----------------------------------------------------------------
;; 4. add-page / mod-page – scoped by :id (not :page-id)
;; ----------------------------------------------------------------

(t/deftest validate-file-affected-add-page-scoped-by-id
  (t/testing "add-page with :id=page2 validates page2 (broken → errors)"
    (let [file     (-> (thf/sample-file :file1 :page-label :page1)
                       (thf/add-sample-page :page2))
          file'    (inject-broken-child file :page2)
          page2-id (thi/id :page2)
          changes  [{:type :add-page :id page2-id}]]
      (let [errors (cfv/validate-file-affected file' {} changes)]
        (t/is (seq errors))
        (t/is (some #(= :child-not-found (:code %)) errors)))))

  (t/testing "add-page with :id=page1 does not validate broken page2"
    (let [file     (-> (thf/sample-file :file1 :page-label :page1)
                       (thf/add-sample-page :page2))
          file'    (inject-broken-child file :page2)
          page1-id (thi/id :page1)
          changes  [{:type :add-page :id page1-id}]]
      (t/is (nil? (cfv/validate-file-affected file' {} changes)))))

  (t/testing "add-page that carries the page alone validates that page"
    (let [file     (-> (thf/sample-file :file1 :page-label :page1)
                       (thf/add-sample-page :page2))
          file'    (inject-broken-child file :page2)
          page2    (ctpl/get-page (:data file') (thi/id :page2))
          changes  [{:type :add-page :page page2}]]
      (let [errors (cfv/validate-file-affected file' {} changes)]
        (t/is (some #(= :child-not-found (:code %)) errors)))))

  (t/testing "add-page validates the page it stores, not the top-level :id"
    (let [file     (-> (thf/sample-file :file1 :page-label :page1)
                       (thf/add-sample-page :page2))
          file'    (inject-broken-child file :page2)
          page2    (ctpl/get-page (:data file') (thi/id :page2))
          changes  [{:type :add-page :id (uuid/next) :page page2}]]
      (let [errors (cfv/validate-file-affected file' {} changes)]
        (t/is (some #(= :child-not-found (:code %)) errors)))))

  (t/testing "mod-page with :id=page2 validates page2 (broken → errors)"
    (let [file     (-> (thf/sample-file :file1 :page-label :page1)
                       (thf/add-sample-page :page2))
          file'    (inject-broken-child file :page2)
          page2-id (thi/id :page2)
          changes  [{:type :mod-page :id page2-id}]]
      (let [errors (cfv/validate-file-affected file' {} changes)]
        (t/is (seq errors))
        (t/is (some #(= :child-not-found (:code %)) errors))))))

;; ----------------------------------------------------------------
;; 5. del-obj – shape-level op scoped by :page-id
;;    del-page / del-component / mov-page / purge-component – no-ops
;; ----------------------------------------------------------------

(t/deftest validate-file-affected-del-obj-scopes-page
  (t/testing "del-obj scopes its :page-id just like add-obj / mod-obj"
    ;; del-obj is in the same shape-level ops bucket and scopes by :page-id.
    (let [file     (thf/sample-file :file1 :page-label :page1)
          file'    (inject-broken-child file :page1)
          page1-id (thi/id :page1)
          changes  [{:type :del-obj :page-id page1-id :id (uuid/next)}]]
      ;; page1 has an error and del-obj touches page1 → error surfaced
      (let [errors (cfv/validate-file-affected file' {} changes)]
        (t/is (seq errors))
        (t/is (some #(= :child-not-found (:code %)) errors)))))

  (t/testing "del-obj on page1 does not validate broken page2"
    (let [file     (-> (thf/sample-file :file1 :page-label :page1)
                       (thf/add-sample-page :page2))
          file'    (inject-broken-child file :page2)
          page1-id (thi/id :page1)
          changes  [{:type :del-obj :page-id page1-id :id (uuid/next)}]]
      (t/is (nil? (cfv/validate-file-affected file' {} changes))))))

(t/deftest validate-file-affected-noop-change-types
  (t/testing "del-page produces no affected entries"
    (let [file     (thf/sample-file :file1 :page-label :page1)
          file'    (inject-broken-child file :page1)
          page1-id (thi/id :page1)
          changes  [{:type :del-page :id page1-id}]]
      (t/is (nil? (cfv/validate-file-affected file' {} changes)))))

  (t/testing "del-component produces no affected entries"
    (let [file    (-> (thf/sample-file :file1 :page-label :page1)
                      (inject-broken-component :comp1))
          comp-id (thi/id :comp1)
          changes [{:type :del-component :id comp-id}]]
      (t/is (nil? (cfv/validate-file-affected file {} changes)))))

  (t/testing "mov-page produces no affected entries"
    (let [file     (thf/sample-file :file1 :page-label :page1)
          file'    (inject-broken-child file :page1)
          page1-id (thi/id :page1)
          changes  [{:type :mov-page :id page1-id}]]
      (t/is (nil? (cfv/validate-file-affected file' {} changes)))))

  (t/testing "purge-component produces no affected entries"
    (let [file    (-> (thf/sample-file :file1 :page-label :page1)
                      (inject-broken-component :comp1))
          comp-id (thi/id :comp1)
          changes [{:type :purge-component :id comp-id}]]
      (t/is (nil? (cfv/validate-file-affected file {} changes)))))

  (t/testing "add-color (library change) produces no affected entries"
    (let [file     (thf/sample-file :file1 :page-label :page1)
          file'    (inject-broken-child file :page1)
          changes  [{:type :add-color :id (uuid/next) :color {}}]]
      (t/is (nil? (cfv/validate-file-affected file' {} changes)))))

  (t/testing "mod-color (library change) produces no affected entries"
    (let [file     (thf/sample-file :file1 :page-label :page1)
          file'    (inject-broken-child file :page1)
          changes  [{:type :mod-color :id (uuid/next) :color {}}]]
      (t/is (nil? (cfv/validate-file-affected file' {} changes))))))

;; ----------------------------------------------------------------
;; 6. add-component / mod-component – scoped by :id (component-id)
;; ----------------------------------------------------------------

(t/deftest validate-file-affected-add-component-scoped-by-id
  (t/testing "add-component :id=comp1 validates comp1 (broken → errors)"
    (let [file    (-> (thf/sample-file :file1 :page-label :page1)
                      (inject-broken-component :comp1))
          comp-id (thi/id :comp1)
          changes [{:type :add-component :id comp-id}]]
      (let [errors (cfv/validate-file-affected file {} changes)]
        (t/is (seq errors))
        (t/is (some #(= :component-nil-objects-not-allowed (:code %)) errors)))))

  (t/testing "add-component :id=other-id does not validate broken comp1"
    (let [file    (-> (thf/sample-file :file1 :page-label :page1)
                      (inject-broken-component :comp1))
          _       (thi/id :comp1)
          changes [{:type :add-component :id (uuid/next)}]]
      (t/is (nil? (cfv/validate-file-affected file {} changes)))))

  (t/testing "mod-component :id=comp1 validates comp1 (broken → errors)"
    (let [file    (-> (thf/sample-file :file1 :page-label :page1)
                      (inject-broken-component :comp1))
          comp-id (thi/id :comp1)
          changes [{:type :mod-component :id comp-id}]]
      (let [errors (cfv/validate-file-affected file {} changes)]
        (t/is (seq errors))
        (t/is (some #(= :component-nil-objects-not-allowed (:code %)) errors))))))

;; ----------------------------------------------------------------
;; 6b. Live component whose main is missing
;; ----------------------------------------------------------------

(defn- main-not-found-errors
  [errors]
  (filterv #(= :component-main-not-found (:code %)) errors))

(t/deftest validate-component-main-not-found
  (t/testing "validate-file reports a live component whose main was removed"
    (let [file   (-> (thf/sample-file :file1 :page-label :page1)
                     (tho/add-simple-component :component1 :root1 :child1)
                     (remove-main :page1 :root1 :child1))
          errors (cfv/validate-file file {})]
      (t/is (= [:component-main-not-found] (mapv :code errors)))
      (t/is (= (thi/id :component1) (:id (:shape (first errors)))))))

  (t/testing "validate-file-affected reports it for a mod-component change"
    (let [file    (-> (thf/sample-file :file1 :page-label :page1)
                      (tho/add-simple-component :component1 :root1 :child1)
                      (remove-main :page1 :root1 :child1))
          changes [{:type :mod-component :id (thi/id :component1)}]
          errors  (cfv/validate-file-affected file {} changes)]
      (t/is (= [:component-main-not-found] (mapv :code errors)))))

  (t/testing "a main on another page than the component's page is reported"
    (let [file   (-> (thf/sample-file :file1 :page-label :page1)
                     (tho/add-simple-component :component1 :root1 :child1)
                     (thf/add-sample-page :page2)
                     (thc/update-component :component1 :main-instance-page (thi/id :page2)))
          errors (cfv/validate-file file {})]
      (t/is (= 1 (count (main-not-found-errors errors))))))

  (t/testing "a component whose page does not exist is reported"
    (let [file   (-> (thf/sample-file :file1 :page-label :page1)
                     (tho/add-simple-component :component1 :root1 :child1)
                     (thc/update-component :component1 :main-instance-page (uuid/next)))
          errors (cfv/validate-file file {})]
      (t/is (= 1 (count (main-not-found-errors errors))))))

  (t/testing "a component with no main id or page is reported, not thrown"
    (doseq [params [{:main-instance-id nil}
                    {:main-instance-page nil}]]
      (let [file   (-> (thf/sample-file :file1 :page-label :page1)
                       (tho/add-simple-component :component1 :root1 :child1)
                       (thc/update-component :component1 params))
            errors (cfv/validate-file file {})]
        (t/is (some #(= :component-main-not-found (:code %)) errors)
              (pr-str params)))))

  (t/testing "a healthy file reports nothing"
    (let [file (-> (thf/sample-file :file1 :page-label :page1)
                   (tho/add-simple-component :component1 :root1 :child1))]
      (t/is (nil? (cfv/validate-file file {})))))

  (t/testing "a deleted component is not reported"
    (let [file (-> (thf/sample-file :file1 :page-label :page1)
                   (tho/add-simple-component :component1 :root1 :child1)
                   (thc/update-component :component1 :deleted true :objects {}))]
      (t/is (empty? (main-not-found-errors (cfv/validate-file file {})))))))

;; ----------------------------------------------------------------
;; 7. restore-component – scopes BOTH :id (component) and :page-id
;; ----------------------------------------------------------------

(t/deftest validate-file-affected-restore-component-scopes-page
  (t/testing "restore-component touches its :page-id (broken page → errors)"
    (let [file     (-> (thf/sample-file :file1 :page-label :page1)
                       (thf/add-sample-page :page2))
          file'    (inject-broken-child file :page1)
          page1-id (thi/id :page1)
          changes  [{:type :restore-component :id (uuid/next) :page-id page1-id}]]
      (let [errors (cfv/validate-file-affected file' {} changes)]
        (t/is (seq errors))
        (t/is (some #(= :child-not-found (:code %)) errors)))))

  (t/testing "restore-component does not validate a page it does not reference"
    (let [file     (-> (thf/sample-file :file1 :page-label :page1)
                       (thf/add-sample-page :page2))
          file'    (inject-broken-child file :page2)
          page1-id (thi/id :page1)
          changes  [{:type :restore-component :id (uuid/next) :page-id page1-id}]]
      ;; page2 has an error but the change only touches page1
      (t/is (nil? (cfv/validate-file-affected file' {} changes))))))

(t/deftest validate-file-affected-restore-component-scopes-component
  (t/testing "restore-component touches its component :id (broken component → errors)"
    (let [file    (-> (thf/sample-file :file1 :page-label :page1)
                      (inject-broken-component :comp1))
          comp-id (thi/id :comp1)
          page1-id (thi/id :page1)
          changes [{:type :restore-component :id comp-id :page-id page1-id}]]
      (let [errors (cfv/validate-file-affected file {} changes)]
        (t/is (seq errors))
        (t/is (some #(= :component-nil-objects-not-allowed (:code %)) errors))))))

;; ----------------------------------------------------------------
;; 8. Mixed changes – union of affected entities
;; ----------------------------------------------------------------

(t/deftest validate-file-affected-mixed-changes-union
  (t/testing "two changes on different pages: both pages are validated"
    (let [file     (-> (thf/sample-file :file1 :page-label :page1)
                       (thf/add-sample-page :page2))
          ;; page2 is broken; page1 is clean
          file'    (inject-broken-child file :page2)
          page1-id (thi/id :page1)
          page2-id (thi/id :page2)
          ;; Both pages are touched
          changes  [{:type :add-obj :page-id page1-id :id (uuid/next)}
                    {:type :mod-obj :page-id page2-id :id uuid/zero
                     :operations []}]]
      (let [errors (cfv/validate-file-affected file' {} changes)]
        ;; page2 is validated → error surfaced
        (t/is (seq errors))
        (t/is (some #(= :child-not-found (:code %)) errors)))))

  (t/testing "del-page (true no-op) mixed with add-obj on page1: only page1 is validated"
    (let [file     (-> (thf/sample-file :file1 :page-label :page1)
                       (thf/add-sample-page :page2))
          ;; page2 is broken; page1 is clean
          file'    (inject-broken-child file :page2)
          page1-id (thi/id :page1)
          page2-id (thi/id :page2)
          ;; del-page on page2 is a no-op; add-obj on page1 scopes page1 only
          changes  [{:type :del-page :id page2-id}
                    {:type :add-obj :page-id page1-id :id (uuid/next)}]]
      ;; page2's error is NOT surfaced because del-page produces no scope
      (t/is (nil? (cfv/validate-file-affected file' {} changes)))))

  (t/testing "duplicate page-ids in changes are deduplicated (page validated once)"
    (let [file     (thf/sample-file :file1 :page-label :page1)
          file'    (inject-broken-child file :page1)
          page1-id (thi/id :page1)
          ;; Three changes all touching the same page
          changes  [{:type :add-obj   :page-id page1-id :id (uuid/next)}
                    {:type :mod-obj   :page-id page1-id :id uuid/zero :operations []}
                    {:type :del-obj   :page-id page1-id :id (uuid/next)}]]
      ;; del-obj excluded, add-obj + mod-obj both scope page1; error surfaced once
      (let [errors (cfv/validate-file-affected file' {} changes)]
        (t/is (seq errors))
        ;; There should be exactly one :child-not-found (not duplicated)
        (t/is (= 1 (count (filter #(= :child-not-found (:code %)) errors))))))))

;; ----------------------------------------------------------------
;; 9. reorder-children and component-context changes
;; ----------------------------------------------------------------

(t/deftest validate-file-affected-reorder-children
  (t/testing "reorder-children on broken page surfaces the error"
    (let [file     (thf/sample-file :file1 :page-label :page1)
          file'    (inject-broken-child file :page1)
          page1-id (thi/id :page1)
          changes  [{:type :reorder-children :page-id page1-id :id uuid/zero :shapes []}]]
      (let [errors (cfv/validate-file-affected file' {} changes)]
        (t/is (seq errors))
        (t/is (some #(= :child-not-found (:code %)) errors))))))

(t/deftest validate-file-affected-obj-in-component
  (t/testing "add-obj with :component-id (not :page-id) scopes a component"
    ;; When a shape change carries :component-id instead of :page-id it
    ;; means the change happened inside a deleted component's object tree.
    ;; extract-affected-ids routes it to :component-ids.
    (let [file    (-> (thf/sample-file :file1 :page-label :page1)
                      (inject-broken-component :comp1))
          comp-id (thi/id :comp1)
          changes [{:type :add-obj :component-id comp-id :id (uuid/next)}]]
      (let [errors (cfv/validate-file-affected file {} changes)]
        (t/is (seq errors))
        (t/is (some #(= :component-nil-objects-not-allowed (:code %)) errors)))))

  (t/testing "add-obj with :component-id does not scope an unrelated component"
    (let [file    (-> (thf/sample-file :file1 :page-label :page1)
                      (inject-broken-component :comp1))
          _       (thi/id :comp1)
          changes [{:type :add-obj :component-id (uuid/next) :id (uuid/next)}]]
      (t/is (nil? (cfv/validate-file-affected file {} changes))))))

;; ----------------------------------------------------------------
;; 10. validate-file-affected! – raises vs returns nil
;; ----------------------------------------------------------------

(t/deftest validate-file-affected!-returns-nil-on-clean-file
  (t/testing "returns nil when the file has no errors in the touched page"
    (let [file     (thf/sample-file :file1 :page-label :page1)
          page1-id (thi/id :page1)
          changes  [{:type :add-obj :page-id page1-id :id (uuid/next)}]]
      (t/is (nil? (cfv/validate-file-affected! file {} changes))))))

(t/deftest validate-file-affected!-returns-nil-empty-changes
  (t/testing "returns nil when there are no changes (no pages validated)"
    (let [file (thf/sample-file :file1 :page-label :page1)]
      (t/is (nil? (cfv/validate-file-affected! file {} []))))))

(t/deftest validate-file-affected!-raises-on-error
  (t/testing "raises an exception when the touched page has validation errors"
    (let [file     (thf/sample-file :file1 :page-label :page1)
          file'    (inject-broken-child file :page1)
          page1-id (thi/id :page1)
          changes  [{:type :mod-obj :page-id page1-id :id uuid/zero
                     :operations []}]]
      (t/is (thrown? #?(:clj Exception :cljs js/Error)
                     (cfv/validate-file-affected! file' {} changes)))))

  (t/testing "raised exception is of :validation type with :referential-integrity code"
    (let [file     (thf/sample-file :file1 :page-label :page1)
          file'    (inject-broken-child file :page1)
          page1-id (thi/id :page1)
          changes  [{:type :mod-obj :page-id page1-id :id uuid/zero
                     :operations []}]]
      (try
        (cfv/validate-file-affected! file' {} changes)
        (t/is false "expected exception to be thrown")
        (catch #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core.ExceptionInfo) e
          (let [data (ex-data e)]
            (t/is (= :validation (:type data)))
            (t/is (= :referential-integrity (:code data)))
            (t/is (seq (:details data)))))))))

;; ----------------------------------------------------------------
;; 11. validate-file-schema-affected! – schema of the touched pages
;; ----------------------------------------------------------------

(defn- schema-error?
  [file changes]
  (try
    (cfv/validate-file-schema-affected! file changes)
    false
    (catch #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core.ExceptionInfo) _
      true)))

(t/deftest validate-file-schema-affected!-returns-the-file
  (let [file    (thf/sample-file :file1 :page-label :page1)
        changes [{:type :mod-obj :page-id (thi/id :page1) :id uuid/zero :operations []}]]
    (t/is (= file (cfv/validate-file-schema-affected! file changes)))))

(t/deftest validate-file-schema-affected!-checks-touched-pages
  (let [file (-> (thf/sample-file :file1 :page-label :page1)
                 (thf/add-sample-page :page2)
                 (inject-invalid-page :page2))]

    (t/testing "a shape change on the invalid page raises"
      (t/is (schema-error? file [{:type :mod-obj :page-id (thi/id :page2) :id uuid/zero :operations []}])))

    (t/testing "mod-page on the invalid page raises"
      (t/is (schema-error? file [{:type :mod-page :id (thi/id :page2) :name "page2"}])))

    (t/testing "page plugin data on the invalid page raises"
      (t/is (schema-error? file [{:type :set-plugin-data :object-type :page :object-id (thi/id :page2)
                                  :namespace "ns" :key "k" :value "v"}])))

    (t/testing "a guide on the invalid page raises"
      (t/is (schema-error? file [{:type :set-guide :page-id (thi/id :page2) :id (uuid/next) :params nil}])))

    (t/testing "add-page checks the page it stores, not the top-level :id"
      (let [page2 (ctpl/get-page (:data file) (thi/id :page2))]
        (t/is (schema-error? file [{:type :add-page :id (uuid/next) :page page2}]))))))

(t/deftest validate-file-schema-affected!-skips-untouched-pages
  (let [file (-> (thf/sample-file :file1 :page-label :page1)
                 (thf/add-sample-page :page2)
                 (inject-invalid-page :page2))]

    (t/testing "a shape change on another page does not check the invalid page"
      (t/is (not (schema-error? file [{:type :mod-obj :page-id (thi/id :page1) :id uuid/zero :operations []}]))))

    (t/testing "a file level change does not check the invalid page"
      (t/is (not (schema-error? file [{:type :del-color :id (uuid/next)}]))))

    (t/testing "a validate-shapes change does not force the whole file check"
      (t/is (not (schema-error? file [{:type :mod-obj :page-id (thi/id :page1) :id uuid/zero :operations []}
                                      {:type :validate-shapes :page-id (thi/id :page1)
                                       :shape-ids [] :context "test"}]))))))

(t/deftest validate-file-schema-affected!-checks-the-rest-of-the-file
  (let [color-id (uuid/next)
        file     (-> (thf/sample-file :file1 :page-label :page1)
                     (ctf/update-file-data #(assoc-in % [:colors color-id] {:id color-id :name 42})))]
    (t/is (schema-error? file [{:type :mod-obj :page-id (thi/id :page1) :id uuid/zero :operations []}]))))

(t/deftest validate-file-schema-affected!-checks-everything-for-unknown-changes
  (let [file (-> (thf/sample-file :file1 :page-label :page1)
                 (thf/add-sample-page :page2)
                 (inject-invalid-page :page2))]
    (t/is (schema-error? file [{:type :mod-obj :page-id (thi/id :page1) :id uuid/zero :operations []}
                               {:type :some-future-change}]))))

(t/deftest validate-file-affected-reports-a-missing-root
  (let [file (-> (thf/sample-file :file1 :page-label :page1)
                 (ctf/update-file-data
                  (fn [data]
                    (ctpl/update-page data (thi/id :page1) #(update % :objects dissoc uuid/zero)))))
        changes [{:type :mod-obj :page-id (thi/id :page1) :id uuid/zero :operations []}]]
    (t/is (= [:root-not-found] (mapv :code (cfv/validate-file-affected file {} changes))))))

;; ----------------------------------------------------------------
;; 12. process-change :validate-shapes – frontend shape validation
;; ----------------------------------------------------------------

#?(:cljs
   (t/deftest validate-shapes-change-raises
     ;; The frontend runs the validation when a commit is applied, so an
     ;; edit that would leave the file invalid is rejected with the errors
     ;; it found.
     (let [file    (-> (thf/sample-file :file1 :page-label :page1)
                       (inject-broken-child :page1))
           changes [{:type :validate-shapes
                     :page-id (thi/id :page1)
                     :shape-ids [uuid/zero]
                     :context "test"}]
           error   (try
                     (ch/process-changes (:data file) changes true {(:id file) file})
                     nil
                     (catch :default cause
                       (ex-data cause)))]

       (t/is (= :validation (:type error)))
       (t/is (= :referential-integrity (:code error)))
       (t/is (some #(= :child-not-found (:code %)) (:details error))))))

#?(:cljs
   (t/deftest validate-shapes-change-validates-every-shape-id
     ;; The shape ids of one commit share a single page pass, so every id
     ;; must still be checked and its errors collected.
     (let [file    (-> (thf/sample-file :file1 :page-label :page1)
                       (tho/add-simple-component :c01 :m01 :r01)
                       (tho/add-simple-component :c02 :m02 :r02))
           main1   (thi/id :m01)
           main2   (thi/id :m02)
           file    (-> file
                       (inject-broken-child-in :page1 main1)
                       (inject-broken-child-in :page1 main2))
           changes [{:type :validate-shapes
                     :page-id (thi/id :page1)
                     :shape-ids [main1 main2]
                     :context "test"}]
           error   (try
                     (ch/process-changes (:data file) changes true {(:id file) file})
                     nil
                     (catch :default cause
                       (ex-data cause)))]

       (t/is (= :validation (:type error)))
       (t/is (= :referential-integrity (:code error)))
       (t/is (= #{main1 main2}
                (into #{}
                      (comp (filter #(= :child-not-found (:code %)))
                            (map :shape-id))
                      (:details error)))))))

#?(:clj
   (t/deftest validate-shapes-change-is-ignored
     ;; The backend ignores the change, so `update-file` does not pay for
     ;; a validation that only runs on the frontend.
     (let [file    (thf/sample-file :file1 :page-label :page1)
           data    (:data file)
           changes [{:type :validate-shapes
                     :page-id (thi/id :page1)
                     :shape-ids [uuid/zero]
                     :context "test"}]]
       (t/is (= data (ch/process-changes data changes true {(:id file) file}))))))

;; ----------------------------------------------------------------
;; 13. JVM scope and local validation
;; ----------------------------------------------------------------

#?(:clj
   (do
     (t/deftest plugin-shape-selects-only-page-schema
       (let [id (uuid/next)]
         (t/is (= {:pages #{} :components #{} :schema #{id}}
                  (cfv/get-affected-scope [{:type :set-plugin-data :object-type :shape
                                            :page-id id :object-id (uuid/next)}])))))

     (t/deftest plugin-page-selects-its-object-id
       (let [id (uuid/next)]
         (t/is (= #{id} (:schema (cfv/get-affected-scope
                                  [{:type :set-plugin-data :object-type :page :object-id id}]))))))

     (t/deftest restore-selects-page-and-component-but-not-page-schema
       (let [page (uuid/next)
             comp (uuid/next)]
         (t/is (= {:pages #{page} :components #{comp} :schema #{}}
                  (cfv/get-affected-scope [{:type :restore-component :page-id page :id comp}])))))

     (t/deftest embedded-page-id-wins-in-both-selections
       (let [id (uuid/next)]
         (t/is (= {:pages #{id} :components #{} :schema #{id}}
                  (cfv/get-affected-scope [{:type :add-page :id (uuid/next) :page {:id id}}])))))

     (t/deftest file-change-selects-no-pages
       (t/is (= {:pages #{} :components #{} :schema #{}}
                (cfv/get-affected-scope [{:type :set-token}]))))

     (t/deftest frontend-validation-marker-selects-no-server-checks
       (let [page    (uuid/next)
             changes [{:type :validate-shapes :page-id page
                       :shape-ids [uuid/zero] :context "test"}]]
         (t/is (= {:pages #{} :components #{} :schema #{}}
                  (cfv/get-affected-scope changes)))))

     (t/deftest unknown-change-keeps-referential-scope-and-checks-all-page-schemas
       (let [id (uuid/next)]
         (t/is (= {:pages #{id} :components #{} :schema nil}
                  (cfv/get-affected-scope [{:type :mod-page :id id} {:type :future}])))))

     (t/deftest own-token-status-is-not-in-the-file-level-exceptions
       (let [file    (-> (thf/sample-file :file :page-label :p) (inject-invalid-page :p))
             changes [{:type :set-own-tokens-status}]]
         (t/is (nil? (:schema (cfv/get-affected-scope changes))))
         (t/is (schema-error? file changes))))

     (t/deftest equal-page-unions-can-have-different-obligations
       (let [id (uuid/next)
             a  (cfv/get-affected-scope [{:type :mod-page :id id}])
             b  (cfv/get-affected-scope [{:type :set-guide :page-id id}])]
         (t/is (= (into (:pages a) (:schema a)) (into (:pages b) (:schema b))))
         (t/is (not= a b))))

     (t/deftest missing-pages-are-selected-but-not-visited
       (let [id    (uuid/next)
             scope (cfv/get-affected-scope [{:type :mod-page :id id}])]
         (t/is (= #{id} (:pages scope)))
         (t/is (= {:pages [] :components []}
                  (cfv/get-affected-order {:pages-index {} :components (lazy-seq (throw (AssertionError.)))}
                                          scope)))))

     (t/deftest affected-order-matches-ordinary-errors-not-redo-order
       (let [file    (-> (thf/sample-file :file :page-label :p)
                         (thf/add-sample-page :q)
                         (inject-broken-child :p)
                         (inject-broken-child :q)
                         (inject-broken-component :a)
                         (inject-broken-component :b))
             p       (thi/id :p)
             q       (thi/id :q)
             a       (thi/id :a)
             b       (thi/id :b)
             file    (-> file
                         (update-in [:data :pages-index] #(array-map q (get % q) p (get % p)))
                         (update-in [:data :components] #(array-map b (get % b) a (get % a))))
             changes [{:type :mod-component :id a} {:type :mod-page :id p}
                      {:type :mod-component :id b} {:type :mod-page :id q}]
             order   (cfv/get-affected-order (:data file) (cfv/get-affected-scope changes))
             errors  (cfv/validate-file-affected file {} changes)]
         (t/is (= {:pages [q p] :components [b a]} order))
         (t/is (= (into (:pages order) (:components order))
                  (mapv #(or (:page-id %) (:shape-id %)) errors)))))

     (t/deftest geometry-is-local-and-does-not-validate-the-subtree
       (let [file   (-> (thf/sample-file :file :page-label :p)
                        (tho/add-frame-with-child :frame :child))
             page   (thi/id :p)
             frame  (thi/id :frame)
             broken (assoc-in file [:data :pages-index page :objects (thi/id :child) :width] nil)]
         (t/is (cfv/valid-local-checks? broken {} [[page {:geometry [frame]}]]))
         (t/is (false? (cfv/valid-local-checks? broken {} [[page {:subtree [frame]}]])))))

     (t/deftest local-failure-does-not-leak-into-the-next-pass
       (let [file   (thf/sample-file :file :page-label :p)
             page   (thi/id :p)
             broken (assoc-in file [:data :pages-index page :objects uuid/zero :width] nil)
             checks [[page {:geometry [uuid/zero]}]]]
         (t/is (false? (cfv/valid-local-checks? broken {} checks)))
         (t/is (cfv/valid-local-checks? file {} checks))
         (t/is (nil? (cfv/validate-file-affected file {} [{:type :mod-page :id page}])))))

     (t/deftest frame-check-reads-the-parent-even-when-the-target-is-a-frame
       (let [file   (-> (thf/sample-file :file :page-label :p)
                        (tho/add-frame-with-child :frame :child))
             page   (thi/id :p)
             child  (thi/id :child)
             broken (assoc-in file [:data :pages-index page :objects child :frame-id] uuid/zero)
             checks [[page {:frame [child]}]]]
         (t/is (cfv/valid-local-checks? file {} checks))
         (t/is (false? (cfv/valid-local-checks? broken {} checks)))
         (t/is (= [:invalid-frame] (mapv :code (cfv/validate-file-affected broken {} [{:type :mod-page :id page}]))))))

     (t/deftest touched-check-reads-the-content-group
       (let [file   (-> (thf/sample-file :file :page-label :p)
                        (tho/add-minimal-component-with-copy :comp :main :copy))
             page   (thi/id :p)
             copy   (thi/id :copy)
             path   [:data :pages-index page :objects copy :touched]
             broken (assoc-in file path #{:text-content-attribute})
             checks [[page {:touched [copy]}]]]
         (t/is (false? (cfv/valid-local-checks? broken {} checks)))
         (t/is (cfv/valid-local-checks? (update-in broken path conj :content-group) {} checks))))

     (t/deftest equal-copy-ids-on-two-pages-do-not-share-reference-results
       (let [file   (-> (thf/sample-file :file :page-label :p)
                        (tho/add-minimal-component-with-copy :comp :main :copy))
             page   (thi/id :p)
             copy   (thi/id :copy)
             other  (uuid/next)
             broken (-> (thf/get-page file :p)
                        (assoc :id other)
                        (assoc-in [:objects copy :shape-ref] (uuid/next)))
             file   (assoc-in file [:data :pages-index other] broken)
             checks {:subtree [copy]}
             lookup ctf/find-ref-shape
             reads  (volatile! [])]
         (t/is (cfv/valid-local-checks? file {} [[page checks]]))
         ;; Both the reference and head checks ask for the same target.
         ;; Share that read (including a miss), but never between pages.
         (with-redefs [ctf/find-ref-shape (fn [file page & args]
                                            (vswap! reads conj (:id page))
                                            (apply lookup file page args))]
           (t/is (false? (cfv/valid-local-checks? file {} [[page checks] [other checks]]))))
         (t/is (= [page other] @reads))))

     (t/deftest variant-members-are-checked-again-in-a-new-pass
       (let [file   (-> (thf/sample-file :file :page-label :p)
                        (thv/add-variant :board :a :main-a :b :main-b))
             broken (thc/update-component file :a {:variant-properties [{:name "Bad=Name" :value "Value1"}]})
             checks [[(thi/id :p) {:subtree [(thi/id :board)]}]]]
         (t/is (= [:invalid-variant-properties]
                  (mapv :code (cfv/validate-file-affected broken {} [{:type :mod-page :id (thi/id :p)}]))))
         (t/is (cfv/valid-local-checks? file {} checks))
         (t/is (false? (cfv/valid-local-checks? broken {} checks)))))

     (t/deftest mismatched-shape-id-cannot-redirect-a-subtree-check
       (let [file   (thf/sample-file :file :page-label :p)
             page   (thi/id :p)
             broken (assoc-in file [:data :pages-index page :objects uuid/zero :id] (uuid/next))]
         (t/is (false? (cfv/valid-local-checks? broken {} [[page {:subtree [uuid/zero]}]])))))

     (t/deftest missing-local-target-is-not-success
       (let [file (thf/sample-file :file :page-label :p)]
         (t/is (false? (cfv/valid-local-checks? file {} [[(thi/id :p) {:frame [(uuid/next)]}]])))))

     (t/deftest unknown-local-rule-is-not-success
       (let [file (thf/sample-file :file :page-label :p)]
         (t/is (false? (cfv/valid-local-checks? file {} [[(thi/id :p) {:future [uuid/zero]}]])))))

     ;; Review the rule version even for changes that reuse an existing code.
     (t/deftest affected-rule-inventory
       (let [families
             {:tree #{:root-not-found :parent-not-found :child-not-in-parent
                      :duplicated-children :child-not-found :invalid-parent}
              :frame #{:frame-not-found :invalid-frame}
              :geometry #{:invalid-geometry}
              :touched #{:invalid-text-touched}
              :slots #{:component-duplicate-slot :duplicate-slot :misplaced-slot :missing-slot}
              :role #{:component-not-main :component-main-external :component-not-found
                      :invalid-main-instance-id :invalid-main-instance-page :invalid-main-instance-name
                      :invalid-main-instance :component-main :should-be-component-root
                      :should-not-be-component-root :instance-head-not-frame :root-main-not-allowed
                      :nested-main-not-allowed :root-copy-not-allowed :nested-copy-not-allowed
                      :not-head-main-not-allowed :not-head-copy-not-allowed :not-component-not-allowed}
              :references #{:ref-shape-not-found :ref-shape-is-head :ref-shape-is-not-head
                            :shape-ref-in-main :component-id-mismatch :shape-ref-cycle}
              :components #{:component-nil-objects-not-allowed :non-deleted-component-cannot-have-objects
                            :component-main-not-found}
              :variants #{:main-instance-not-a-variant :variant-container-child-not-main
                          :main-instance-invalid-variant-id :invalid-variant-properties :variant-not-main
                          :parent-not-variant :variant-container-bad-name :variant-main-bad-name
                          :variant-main-bad-variant-name :variant-component-bad-name
                          :variant-component-bad-id :variant-main-outside-board}
              :full-file-only #{:missing-tokens-status}}]
         (t/is (= 2 (:version cfv/affected-rules)))
         (t/is (= cfv/error-codes (into #{} cat (vals families))))))

     (t/deftest reviewed-shape-reader-inputs
       (let [readers (:shape-readers cfv/affected-rules)
             inputs  (fn [rule] (into #{} (keep (fn [[attr reader]] (when (= rule reader) attr))) readers))]
         (t/is (= #{:schema :geometry :tree :name :touched :context} (set (vals readers))))
         (t/is (= #{:x :y :width :height :selrect :points} (inputs :geometry)))
         (t/is (= #{:parent-id :frame-id :shapes} (inputs :tree)))
         (t/is (= #{:name} (inputs :name)))
         (t/is (= #{:touched} (inputs :touched)))
         (t/is (= #{:id :type :component-id :component-file :main-instance :component-root
                    :shape-ref :variant-id :variant-name :is-variant-container}
                  (inputs :context)))
         (t/is (= #{:opacity :fills :strokes :shadow :blend-mode :hidden :blocked :content
                    :position-data :token-values :rotation :transform :transform-inverse
                    :flip-x :flip-y :svg-viewbox :applied-tokens :layout :layout-grid-dir
                    :layout-grid-cells :layout-grid-rows :layout-grid-columns :layout-gap
                    :layout-padding :layout-item-h-sizing :layout-item-v-sizing :layout-item-margin
                    :plugin-data}
                  (inputs :schema)))))

     (defn- schema-keys
       [schema]
       (into #{} (map first) (drop 2 schema)))

     (t/deftest reviewed-change-handlers-and-schemas
       (let [changes #{:add-obj :mod-obj :del-obj :fix-obj :mov-objects :reorder-children :reg-objects
                       :set-guide :set-flow :set-default-grid :set-comment-thread-position :set-plugin-data
                       :add-page :mod-page :del-page :mov-page :add-color :mod-color :del-color
                       :add-media :mod-media :del-media :add-component :mod-component :del-component
                       :restore-component :purge-component :add-typography :mod-typography :del-typography
                       :set-tokens-lib :set-token :set-token-set :set-token-theme :set-tokens-status
                       :set-own-tokens-status :rename-token-set-group :move-token-set :move-token-set-group
                       :set-base-font-size :set-tokens-source :validate-shapes}
             ops     #{:assign :set :set-token-values :set-touched :set-remote-synced}]
         (t/is (= changes (schema-keys ch/schema:change) (set (keys (methods ch/process-change)))))
         (t/is (= ops (schema-keys ch/schema:operation) (disj (set (keys (methods ch/process-operation))) :default)))))

     (t/deftest reviewed-page-and-shape-schema-boundaries
       (t/is (= #{:pages :pages-index :options :colors :components :typographies :plugin-data
                  :tokens-source :tokens-lib :tokens-status :own-tokens-status}
                (schema-keys ctf/schema:data)))
       (t/is (= #{:id :name :index :objects :default-grids :flows :guides :plugin-data :background
                  :background-token :pixel-grid-color :pixel-grid-opacity :comment-thread-positions}
                (schema-keys ctp/schema:page)))
       (t/is (= [:map-of :map-of :and] (mapv first [ctf/schema:pages-index ctp/schema:objects cts/schema:shape])))
       (t/is (= ctp/schema:page (last ctf/schema:pages-index)))
       (t/is (= cts/schema:shape (last ctp/schema:objects)))
       (t/is (= #{:frame :group :bool :rect :path :text :circle :svg-raw :image}
                (schema-keys cts/schema:shape-attrs))))

     (t/deftest affected-page-schema-rejects-an-incomplete-component-link
       (let [file    (thf/sample-file :file :page-label :p)
             page    (thi/id :p)
             path    [:data :pages-index page :objects uuid/zero]
             broken  (assoc-in file (conj path :component-id) (uuid/next))
             changes [{:type :mod-page :id page}]]
         (t/is (= {:pages #{page} :components #{} :schema #{page}}
                  (cfv/get-affected-scope changes)))
         (t/is (not (schema-error? file changes)))
         (t/is (schema-error? broken changes))))))
