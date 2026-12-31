;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.graph-export-test
  "The tables of `app.graph.export`. `backend-tests.graph-parquet-test` covers
  the bytes of a table."
  (:require
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.types.path :as path]
   [app.common.uuid :as uuid]
   [app.graph.export :as export]
   [backend-tests.helpers :as th]
   [clojure.test :as t])
  (:import
   java.io.ByteArrayInputStream
   java.io.ByteArrayOutputStream
   java.util.zip.ZipInputStream))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset thi/test-fixture)

(defn- sample-file
  "A component `:main` with one child, a copy of it, and a path."
  []
  (-> (thf/sample-file :file :page-label :page)
      (tho/add-frame :main-root :name "Main")
      (ths/add-sample-shape :main-child {:type :rect :name "Child" :parent-label :main-root})
      (thc/make-component :main :main-root)
      (thc/instantiate-component :main :copy-root :children-labels [:copy-child])
      (ths/add-sample-shape :path {:type :path
                                   :name "Path"
                                   :content (path/content [{:command :move-to
                                                            :params {:x 0 :y 0}}
                                                           {:command :line-to
                                                            :params {:x 10 :y 10}}])})))

(defn- get-rows
  [tables path]
  (:rows (first (filter #(= path (:path %)) tables))))

(defn- get-ends
  "The ends of every row of a relation, without the pages."
  [tables relation]
  (into #{}
        (map (juxt #(get % "from_type") #(get % "from_id") #(get % "to_type") #(get % "to_id")))
        (get-rows tables (str "relations/" relation))))

(defn- label->id
  [label]
  (str (thi/id label)))

(t/deftest relations-name-the-exported-rows
  (let [file   (sample-file)
        tables (export/get-tables file)]
    (t/is (= #{["Frame" (label->id :main-root) "Component" (label->id :main)]
               ["Frame" (label->id :copy-root) "Component" (label->id :main)]}
             (get-ends tables "IsInstanceOf")))
    (t/is (= #{["Frame" (label->id :copy-root) "Frame" (label->id :main-root)]
               ["Rectangle" (label->id :copy-child) "Rectangle" (label->id :main-child)]}
             (get-ends tables "RefersTo")))
    (t/is (= #{["Page" (label->id :page) "Document" (label->id :file)]
               ["Component" (label->id :main) "Document" (label->id :file)]
               ["Frame" (label->id :main-root) "Page" (label->id :page)]
               ["Rectangle" (label->id :main-child) "Frame" (label->id :main-root)]
               ["Frame" (label->id :copy-root) "Page" (label->id :page)]
               ["Rectangle" (label->id :copy-child) "Frame" (label->id :copy-root)]
               ["Path" (label->id :path) "Page" (label->id :page)]}
             (get-ends tables "IsChildOf")))))

(t/deftest a-path-without-coordinates-is-exported
  ;; A stored path has a nil `:x`, which its schema requires as a key.
  (let [file  (sample-file)
        shape (ths/get-shape file :path)
        [row] (get-rows (export/get-tables file) "nodes/Path")]
    (t/is (contains? shape :x))
    (t/is (nil? (:x shape)))
    (t/is (= (label->id :path) (get row "id")))
    (t/is (nil? (get row "x")))))

(t/deftest a-shape-id-on-two-pages-keeps-its-page
  (let [file    (sample-file)
        page-id (thi/id :page)
        copy-id (uuid/next)
        file    (-> file
                    (update-in [:data :pages] conj copy-id)
                    (assoc-in [:data :pages-index copy-id]
                              (-> (get-in file [:data :pages-index page-id])
                                  (assoc :id copy-id))))
        rows    (get-rows (export/get-tables file) "relations/IsChildOf")]
    (t/is (= #{(str page-id) (str copy-id)}
             (into #{}
                   (comp (filter #(= (label->id :main-child) (get % "from_id")))
                         (map #(get % "from_page_id")))
                   rows)))
    (t/is (every? #(= (get % "from_page_id") (get % "to_page_id"))
                  (filter #(= "Frame" (get % "to_type")) rows)))))

(t/deftest export-file-leaves-a-pending-migration-pending
  (let [profile   (th/create-profile* 1)
        file      (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)
                                      :is-shared false})
        file-id   (:id file)
        migration {:file-id file-id :name "0031-migrate-stroke-width-token-attr"}
        _         (th/db-delete! :file-migration migration)
        output    (ByteArrayOutputStream.)
        counts    (export/export-file th/*system* file-id output)
        entries   (with-open [zip (ZipInputStream. (ByteArrayInputStream. (.toByteArray output)))]
                    (into #{}
                          (take-while some?)
                          (repeatedly #(some-> (.getNextEntry zip) (.getName)))))]
    (t/is (empty? (th/db-query :file-migration migration)))
    (t/is (= 1 (get counts "nodes/Document")))
    (t/is (= entries (into #{} (map #(str % ".parquet")) (keys counts))))))
