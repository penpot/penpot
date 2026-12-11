;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files-migrations-0041-test
  (:require
   [app.common.files.migrations :as fmg]
   [app.common.files.validate :as cfv]
   [app.common.schema :as sm]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.types.page :as ctp]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(def ^:private repair-id "0041-repair-nil-page-ids")

(defn- get-file-data
  [& pages]
  {:id (uuid/next)
   :pages (mapv :id pages)
   :pages-index (into {} (map (juxt :id identity)) pages)})

(defn- add-damaged-page
  [data page]
  (-> data
      (update :pages conj nil)
      (assoc-in [:pages-index nil] page)))

(defn- get-migrated-data
  [data & pending]
  (let [migrations (reduce disj fmg/available-migrations (conj pending repair-id))]
    (:data (fmg/migrate-file {:id (:id data)
                              :version fmg/version
                              :migrations migrations
                              :data data}
                             (delay {})))))

(defn- get-page-with-object
  []
  (let [shape   (cts/setup-shape {:id (uuid/next)
                                  :name "Existing shape"
                                  :type :rect
                                  :parent-id uuid/zero
                                  :frame-id uuid/zero})
        objects {(:id shape) shape}]
    {:name "Existing page"
     :background "#ffffff"
     :objects (assoc objects uuid/zero (ctp/make-root-shape objects))}))

(defn- get-file-with-main
  []
  (-> (thf/sample-file nil :page-label :main-page)
      (update :features conj "components/v2")
      (tho/add-minimal-component :component :main)))

(defn- get-schema-error
  [file & {:as options}]
  (try
    (fmg/migrate-file file (delay {}) options)
    nil
    (catch #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core/ExceptionInfo) e
      (let [{:keys [code hint ::sm/explain]} (ex-data e)]
        {:code code :hint hint :invalid-fields (mapv :in (:errors explain))}))))

(t/deftest healthy-data-is-unchanged
  (let [data (get-file-data (ctp/make-empty-page {}) (ctp/make-empty-page {}))]
    (t/is (identical? data (fmg/migrate-data data repair-id)))))

(t/deftest an-empty-placeholder-does-not-need-to-read-share-links
  (let [data    (get-file-data (ctp/make-empty-page {}))
        pending (disj fmg/available-migrations repair-id)
        file    {:id (:id data) :version fmg/version :migrations pending
                 :data (add-damaged-page data {})}
        result  (fmg/migrate-file file (delay {})
                                  :reserved-page-ids (delay (throw (ex-info "Unexpected share link read" {}))))]
    (t/is (= data (:data result)))))

(t/deftest only-stored-file-callers-can-skip-validation-after-a-no-op
  (let [page (ctp/make-empty-page {})
        data (assoc-in (get-file-data page) [:pages-index (:id page) :name] nil)
        file {:id (:id data) :version fmg/version :data data
              :migrations (disj fmg/available-migrations repair-id)}]
    (t/is (= {:code :data-validation :hint "invalid file data"
              :invalid-fields [[:pages-index (:id page) :name]]}
             (get-schema-error file)))
    (t/is (= data (:data (fmg/migrate-file file (delay {}) :skip-noop-repair-validation true))))))

(t/deftest an-effective-page-repair-still-validates-stored-data
  (let [page (ctp/make-empty-page {})
        data (assoc-in (get-file-data page) [:pages-index (:id page) :name] nil)
        file {:id (:id data) :version fmg/version :data (update data :pages conj nil)
              :migrations (disj fmg/available-migrations repair-id)}]
    (t/is (= data (fmg/migrate-data (:data file) repair-id)))
    (t/is (= {:code :data-validation :hint "invalid file data"
              :invalid-fields [[:pages-index (:id page) :name]]}
             (get-schema-error file)
             (get-schema-error file :skip-noop-repair-validation true)))))

(t/deftest another-pending-migration-still-validates-stored-data-after-a-no-op-page-repair
  (let [page    (ctp/make-empty-page {})
        data    (assoc-in (get-file-data page) [:pages-index (:id page) :name] nil)
        pending "0040-repair-collapsed-layout-children"
        file    {:id (:id data) :version fmg/version :data data
                 :migrations (disj fmg/available-migrations repair-id pending)}]
    (t/is (identical? data (fmg/migrate-data data repair-id)))
    (t/is (identical? data (fmg/migrate-data data pending)))
    (t/is (= {:code :data-validation :hint "invalid file data"
              :invalid-fields [[:pages-index (:id page) :name]]}
             (get-schema-error file)
             (get-schema-error file :skip-noop-repair-validation true)))))

(t/deftest removes-a-hole-and-an-empty-placeholder
  (let [a       (ctp/make-empty-page {})
        b       (ctp/make-empty-page {})
        data    (get-file-data a b)
        damaged (-> (add-damaged-page data {:objects {}})
                    (assoc :pages [(:id a) nil (:id b) nil]))]
    (t/is (= data (get-migrated-data damaged)))))

(t/deftest recovery-keeps-the-position-but-does-not-reactivate-an-unverified-id
  (let [a       (ctp/make-empty-page {})
        b       (ctp/make-empty-page {})
        page    (assoc (get-page-with-object) :id (uuid/next))
        damaged (-> (add-damaged-page (get-file-data a b) page)
                    (assoc :pages [(:id a) nil (:id b)]))
        clean   (get-migrated-data damaged "legacy-57")
        pid     (second (:pages clean))]
    (t/is (= [(:id a) pid (:id b)] (:pages clean)))
    (t/is (not= (:id page) pid))
    (t/is (= (assoc page :id pid) (get-in clean [:pages-index pid])))
    (t/is (not (contains? (:pages-index clean) nil)))))

(t/deftest recovery-assigns-a-stable-id-without-overwriting-another-page
  (let [a       (ctp/make-empty-page {})
        b       (ctp/make-empty-page {})
        page    (assoc (get-page-with-object) :id (:id a))
        damaged (-> (add-damaged-page (get-file-data a b) page)
                    (assoc :pages [nil (:id a) nil (:id b)]))
        clean   (get-migrated-data damaged)
        id      (peek (:pages clean))]
    (t/is (= [(:id a) (:id b) id] (:pages clean)))
    (t/is (uuid/user-provided? id))
    (t/is (not= (:id a) id))
    (t/is (= a (get-in clean [:pages-index (:id a)])))
    (t/is (= (assoc page :id id) (get-in clean [:pages-index id])))
    (t/is (= clean (get-migrated-data damaged)))
    (t/is (= clean (get-migrated-data clean)))))

(t/deftest explicit-nil-objects-is-not-a-discardable-empty-map
  (let [data  (get-file-data (ctp/make-empty-page {}))
        clean (get-migrated-data (add-damaged-page data {:objects nil}) "legacy-2" "legacy-57")
        id    (peek (:pages clean))]
    (t/is (= 2 (count (:pages clean))))
    (t/is (uuid/user-provided? id))
    (t/is (= #{uuid/zero} (set (keys (get-in clean [:pages-index id :objects])))))))

(t/deftest different-recovered-content-does-not-reuse-a-generated-page-id
  (let [data    (get-file-data (ctp/make-empty-page {}))
        before  (get-page-with-object)
        after   (assoc before :background "#222222")
        restore #(peek (:pages (get-migrated-data (add-damaged-page data %))))]
    (t/is (not= (restore before) (restore after)))
    (t/is (= (restore before) (restore (into (sorted-map) before))))))

(t/deftest recovery-preserves-an-object-that-a-pending-migration-would-drop
  (let [data  (get-file-data (ctp/make-empty-page {}))
        page  (get-page-with-object)
        id    (first (remove #{uuid/zero} (keys (:objects page))))
        shape (get-in page [:objects id])
        page  (update page :objects #(-> % (dissoc id) (assoc nil shape)))
        clean (get-migrated-data (add-damaged-page data page) "legacy-57" "0036-clear-nil-keys-in-objects")
        pid   (peek (:pages clean))]
    (t/is (= shape (get-in clean [:pages-index pid :objects id])))
    (t/is (not (contains? (get-in clean [:pages-index pid :objects]) nil)))))

(t/deftest recovery-relinks-a-main-instance-proven-by-the-shape
  (let [page      (get-page-with-object)
        main-id   (first (remove #{uuid/zero} (keys (:objects page))))
        comp-id   (uuid/next)
        data      (get-file-data (ctp/make-empty-page {}))
        page      (update-in page [:objects main-id] assoc
                             :component-id comp-id :component-file (:id data)
                             :main-instance true :page-id nil)
        component {:id comp-id :name "Component" :path ""
                   :main-instance-page nil :main-instance-id main-id}
        clean     (get-migrated-data (-> (add-damaged-page data page)
                                         (assoc-in [:components comp-id] component)))
        pid       (peek (:pages clean))]
    (t/is (= (assoc component :main-instance-page pid) (get-in clean [:components comp-id])))
    (t/is (= (assoc (get-in page [:objects main-id]) :page-id pid)
             (get-in clean [:pages-index pid :objects main-id])))))

(t/deftest recovery-relinks-the-unique-main-on-a-page-with-a-uuid-key
  (let [file      (get-file-with-main)
        pid       (thi/id :main-page)
        comp-path [:components (thi/id :component) :main-instance-page]
        damaged   (-> (:data file)
                      (update-in [:pages-index pid] dissoc :id)
                      (assoc-in comp-path nil))
        clean     (get-migrated-data damaged)]
    (t/is (= pid (get-in clean comp-path)))
    (t/is (nil? (cfv/validate-file (assoc file :data clean) {})))))

(t/deftest recovery-keeps-the-current-valid-main-destination
  (let [data    (:data (get-file-with-main))
        pid     (thi/id :main-page)
        page    (get-in data [:pages-index pid])
        clean   (get-migrated-data (add-damaged-page data (dissoc page :id)))]
    (t/is (= pid (get-in clean [:components (thi/id :component) :main-instance-page])))))

(t/deftest recovery-does-not-treat-a-non-main-shape-as-a-valid-destination
  (let [data    (:data (get-file-with-main))
        pid     (thi/id :main-page)
        page    (get-in data [:pages-index pid])
        damaged (-> data
                    (update-in [:pages-index pid :objects (thi/id :main)] dissoc :main-instance)
                    (add-damaged-page (dissoc page :id)))
        clean   (get-migrated-data damaged)]
    (t/is (= (peek (:pages clean))
             (get-in clean [:components (thi/id :component) :main-instance-page])))))

(t/deftest recovery-does-not-relink-between-two-recovered-mains
  (let [data      (:data (get-file-with-main))
        pid       (thi/id :main-page)
        comp-path [:components (thi/id :component) :main-instance-page]
        page      (dissoc (get-in data [:pages-index pid]) :id)
        damaged   (-> data
                      (assoc-in [:pages-index pid] page)
                      (add-damaged-page page)
                      (assoc-in comp-path nil))
        clean     (get-migrated-data damaged)]
    (t/is (nil? (get-in clean comp-path)))))

(t/deftest recovery-checks-unrecovered-pages-for-ambiguous-mains
  (let [data      (:data (get-file-with-main))
        pid       (thi/id :main-page)
        comp-path [:components (thi/id :component) :main-instance-page]
        page      (dissoc (get-in data [:pages-index pid]) :id)
        damaged   (assoc-in (add-damaged-page data page) comp-path nil)
        clean     (get-migrated-data damaged)]
    (t/is (nil? (get-in clean comp-path)))))

(t/deftest recovery-requires-the-main-shapes-internal-id-to-match
  (let [data      (:data (get-file-with-main))
        pid       (thi/id :main-page)
        comp-path [:components (thi/id :component) :main-instance-page]
        page      (-> (get-in data [:pages-index pid])
                      (dissoc :id)
                      (assoc-in [:objects (thi/id :main) :id] (uuid/next)))
        damaged   (-> data
                      (assoc :pages [nil] :pages-index {nil page})
                      (assoc-in comp-path nil))
        clean     (get-migrated-data damaged)]
    (t/is (nil? (get-in clean comp-path)))))

(t/deftest recovery-does-not-relink-a-deleted-component
  (let [data      (:data (get-file-with-main))
        pid       (thi/id :main-page)
        comp-path [:components (thi/id :component)]
        page      (dissoc (get-in data [:pages-index pid]) :id)
        damaged   (-> data
                      (assoc :pages [nil] :pages-index {nil page})
                      (update-in comp-path assoc :deleted true :main-instance-page nil))
        clean     (get-migrated-data damaged)]
    (t/is (= (get-in damaged comp-path) (get-in clean comp-path)))))

(t/deftest creates-a-valid-page-when-there-is-only-an-empty-placeholder
  (let [clean (get-migrated-data (add-damaged-page (get-file-data) {}))
        pid   (first (:pages clean))]
    (t/is (= [pid] (:pages clean)))
    (t/is (uuid/user-provided? pid))
    (t/is (= {pid (ctp/make-empty-page {:id pid})} (:pages-index clean)))))

(t/deftest restores-a-missing-internal-id-from-the-index
  (let [page  (ctp/make-empty-page {})
        data  (get-file-data page)
        clean (get-migrated-data (update-in data [:pages-index (:id page)] dissoc :id))]
    (t/is (= data clean))))

(t/deftest restores-an-indexed-page-when-its-ordered-slot-is-nil
  (let [a       (ctp/make-empty-page {})
        b       (ctp/make-empty-page {})
        page    (assoc (get-page-with-object) :id (uuid/next))
        data    (get-file-data a page b)
        damaged (-> data
                    (assoc :pages [(:id a) nil (:id b)])
                    (update-in [:pages-index (:id page)] dissoc :id))
        clean   (get-migrated-data damaged)]
    (t/is (= (:pages data) (:pages clean)))
    (t/is (= page (get-in clean [:pages-index (:id page)])))
    (t/is (identical? a (get-in clean [:pages-index (:id a)])))
    (t/is (identical? b (get-in clean [:pages-index (:id b)])))))

(t/deftest a-single-contiguous-run-of-nils-is-one-slot
  (let [a       (ctp/make-empty-page {})
        b       (ctp/make-empty-page {})
        page    (ctp/make-empty-page {})
        data    (get-file-data a page b)
        damaged (-> data
                    (assoc :pages [(:id a) nil nil (:id b)])
                    (update-in [:pages-index (:id page)] dissoc :id))]
    (t/is (= (:pages data) (:pages (get-migrated-data damaged))))))

(t/deftest multiple-unlisted-recovered-pages-are-appended-in-id-order
  (let [a       (ctp/make-empty-page {})
        b       (ctp/make-empty-page {})
        ;; This indexed ID sorts after the generated ID.
        page    (ctp/make-empty-page {:id (uuid/uuid "ffffffff-ffff-8fff-8fff-ffffffffffff")})
        data    (get-file-data a page b)
        damaged (-> (add-damaged-page data (get-page-with-object))
                    (assoc :pages [(:id a) nil (:id b)])
                    (update-in [:pages-index (:id page)] dissoc :id))
        clean   (get-migrated-data damaged)
        new-id  (first (remove (set (:pages data)) (:pages clean)))]
    (t/is (uuid? new-id))
    (t/is (= [(:id a) (:id b) new-id (:id page)] (:pages clean)))))

(t/deftest a-recovered-page-already-listed-does-not-compete-for-the-slot
  (let [a       (ctp/make-empty-page {})
        b       (ctp/make-empty-page {})
        page    (ctp/make-empty-page {})
        data    (get-file-data a page b)
        damaged (-> data
                    (assoc :pages [(:id a) nil (:id b)])
                    (update-in [:pages-index (:id a)] dissoc :id)
                    (update-in [:pages-index (:id page)] dissoc :id))]
    (t/is (= (:pages data) (:pages (get-migrated-data damaged))))))

(t/deftest separated-nil-runs-do-not-fix-the-position-of-an-indexed-page
  (let [a       (ctp/make-empty-page {})
        b       (ctp/make-empty-page {})
        page    (ctp/make-empty-page {})
        data    (get-file-data a page b)
        damaged (-> data
                    (assoc :pages [nil (:id a) nil (:id b)])
                    (update-in [:pages-index (:id page)] dissoc :id))
        clean   (get-migrated-data damaged)]
    (t/is (= [(:id a) (:id b) (:id page)] (:pages clean)))))
