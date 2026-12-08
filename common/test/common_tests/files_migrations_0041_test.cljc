;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files-migrations-0041-test
  (:require
   [app.common.files.migrations :as fmg]
   [app.common.types.page :as ctp]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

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
    (t/is (thrown? #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core/ExceptionInfo)
                   (fmg/migrate-file file (delay {}))))
    (t/is (= data (:data (fmg/migrate-file file (delay {}) :skip-noop-repair-validation true))))))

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
  (let [page    (ctp/make-empty-page {})
        data    (get-file-data page)
        damaged (-> data
                    (assoc :pages [nil])
                    (update-in [:pages-index (:id page)] dissoc :id))]
    (t/is (= data (get-migrated-data damaged)))))
