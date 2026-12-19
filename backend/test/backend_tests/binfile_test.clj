;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.binfile-test
  "Internal binfile test, no RPC involved"
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.v1 :as v1]
   [app.binfile.v3 :as v3]
   [app.common.data :as d]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.tokens :as cfo]
   [app.common.files.validate :as cfv]
   [app.common.geom.matrix :as gmt]
   [app.common.json :as cjson]
   [app.common.thumbnails :as thc]
   [app.common.time :as ct]
   [app.common.types.shape :as cts]
   [app.common.types.token :as cto]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.features.file-migrations :as fmigr]
   [app.features.file-snapshots :as fsnap]
   [app.features.library-purge :as libraries]
   [app.http.errors :as http-errors]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.binfile :as binfile]
   [app.storage :as sto]
   [app.storage.tmp :as tmp]
   [app.tasks.file-purge-data :as purge-data]
   [backend-tests.helpers :as th]
   [backend-tests.storage-test :as stt]
   [clojure.data.json :as json]
   [clojure.java.io :as jio]
   [clojure.test :as t]
   [cuerdas.core :as str]
   [datoteka.fs :as fs]
   [datoteka.io :as io]
   [yetti.response :as yres])
  (:import
   java.io.ByteArrayInputStream
   java.io.ByteArrayOutputStream
   java.io.DataInputStream
   java.io.DataOutputStream
   java.io.OutputStreamWriter
   java.io.Writer
   java.util.zip.Deflater
   java.util.zip.ZipEntry
   java.util.zip.ZipFile
   java.util.zip.ZipOutputStream))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private update-file! th/update-file!)
(t/deftest sync-does-not-recreate-an-unlinked-relation-with-default-flags
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        library (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true})
        edge    {:file-id (:id file) :library-file-id (:id library)}]
    (binding [cf/flags (disj cf/flags :preserve-deleted-libraries)]
      (db/tx-run! th/*system*
                  (fn [{:keys [::db/conn]}]
                    (bfc/upsert-file-library-sync! conn (assoc edge :synced-at (ct/now)))))
      (t/is (nil? (th/db-get :file-library-sync edge)))
      (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
      (t/is (some? (th/db-get :file-library-sync edge)))
      (db/delete! th/*system* :file-library-sync edge)
      (db/delete! th/*system* :file-library-rel edge)
      (db/tx-run! th/*system*
                  (fn [{:keys [::db/conn]}]
                    (bfc/upsert-file-library-sync! conn (assoc edge :synced-at (ct/now)))))
      (t/is (nil? (th/db-get :file-library-sync edge))))))

(t/deftest sync-contending-with-unlink-cannot-create-an-orphan
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        library (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true})
        edge    {:file-id (:id file) :library-file-id (:id library)}
        blocked (atom false)]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (binding [cf/flags (disj cf/flags :preserve-deleted-libraries)]
      (db/tx-run! th/*system*
                  (fn [{:keys [::db/conn]}]
                    (libraries/lock-team-graph conn (:default-team-id profile))
                    (db/delete! conn :file-library-sync edge)
                    (db/delete! conn :file-library-rel edge)
                    (try
                      (db/tx-run! th/*system*
                                  (fn [{:keys [::db/conn]}]
                                    (bfc/upsert-file-library-sync!
                                     conn (assoc edge :synced-at (ct/now)))))
                      (catch java.sql.SQLTransientException _
                        (reset! blocked true))))))
    (t/is @blocked)
    (t/is (nil? (th/db-get :file-library-rel edge)))
    (t/is (nil? (th/db-get :file-library-sync edge)))))

(defn- assert-initial-base
  [file-id]
  (let [branch     (th/db-get :file-branch {:file-id file-id :id uuid/zero})
        history    (th/db-query :file-change {:file-id file-id} {::db/remove-deleted false})
        by-kind    (group-by :kind history)
        snapshot   (first (get by-kind fchanges/snapshot-kind))
        revision   (first (get by-kind fchanges/revision-kind))
        live       (bfc/get-file th/*system* file-id :migrate? false :realize? true)
        saved      (->> (fsnap/get-snapshot th/*system* file-id (:id snapshot))
                        (#(assoc % :id file-id))
                        (fdata/realize th/*system*))
        migrations (:migrations (db/run! th/*system* fmigr/resolve-applied-migrations live))]
    (t/is (= [0 0]
             ((juxt :revn :vern) live)
             ((juxt :revn :vern) branch)
             ((juxt :replay-base-revn :replay-base-vern) branch)))
    (t/is (= {fchanges/snapshot-kind 1 fchanges/revision-kind 1}
             (frequencies (map :kind history))))
    (t/is (= [uuid/zero 0]
             ((juxt :branch-id :revn) snapshot)
             ((juxt :branch-id :revn) revision)))
    (t/is (= (:id snapshot) (:base-snapshot-id revision)))
    (t/is (= file-id (get-in live [:data :id])))
    (t/is (= (:data live) (:data saved)))
    (t/is (= (:version live) (:version saved)))
    (t/is (= (:features live) (:features saved)))
    (t/is (seq migrations))
    (t/is (= (vec migrations) (vec (:migrations saved))))
    live))

(defn- prepare-simple-file
  ([profile] (prepare-simple-file profile 1))
  ([profile idx]
   (let [page-id-1 (uuid/custom 1 1)
         page-id-2 (uuid/custom 1 2)
         shape-id  (uuid/custom 2 1)
         file      (th/create-file* idx {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)
                                         :is-shared false})]
     (update-file!
      :file-id (:id file)
      :profile-id (:id profile)
      :revn 0
      :vern 0
      :changes
      [{:type :add-page
        :name "test 1"
        :id page-id-1}
       {:type :add-page
        :name "test 2"
        :id page-id-2}])

     (update-file!
      :file-id (:id file)
      :profile-id (:id profile)
      :revn 0
      :vern 0
      :changes
      [{:type :add-obj
        :page-id page-id-1
        :id shape-id
        :parent-id uuid/zero
        :frame-id uuid/zero
        :components-v2 true
        :obj (cts/setup-shape
              {:id shape-id
               :name "image"
               :frame-id uuid/zero
               :parent-id uuid/zero
               :type :rect})}])

     (dissoc file :data))))

(defn- prepare-file-with-tokens-lib
  "A shared library and a linked file with different active token sets.
  The file has a rect with two applied tokens. Returns the created files,
  and the ids and tokens needed to check them."
  [profile]
  (let [lib-page-id    (uuid/custom 5 1)
        file-page-id   (uuid/custom 5 2)
        shape-id       (uuid/custom 5 3)
        set-id         (uuid/custom 5 4)
        theme-id       (uuid/custom 5 5)
        other-set-id   (uuid/custom 5 8)
        other-theme-id (uuid/custom 5 9)

        token-radius  (ctob/make-token :id (uuid/custom 5 6)
                                       :name "token-radius"
                                       :type :border-radius
                                       :value 10)

        token-opacity (ctob/make-token :id (uuid/custom 5 7)
                                       :name "token-opacity"
                                       :type :opacity
                                       :value 0.7)

        tokens-lib    (-> (ctob/make-tokens-lib)
                          (ctob/add-set (ctob/make-token-set :id set-id
                                                             :name "test-token-set"))
                          (ctob/add-theme (ctob/make-token-theme :id theme-id
                                                                 :name "test-theme"
                                                                 :sets #{"test-token-set"}))
                          (ctob/add-set (ctob/make-token-set :id other-set-id
                                                             :name "other-token-set"))
                          (ctob/add-theme (ctob/make-token-theme :id other-theme-id
                                                                 :name "other-theme"
                                                                 :sets #{"other-token-set"}))
                          (ctob/add-token other-set-id (ctob/make-token :id (uuid/custom 5 10)
                                                                        :name "other-token"
                                                                        :type :opacity
                                                                        :value 0.4))
                          (ctob/add-token set-id token-radius)
                          (ctob/add-token set-id token-opacity))

        library       (th/create-file* 1 {:profile-id (:id profile)
                                          :project-id (:default-project-id profile)
                                          :is-shared true
                                          :name "Tokens Library"})

        file          (th/create-file* 2 {:profile-id (:id profile)
                                          :project-id (:default-project-id profile)
                                          :is-shared false})]

    (th/link-file-to-library* {:file-id (:id file)
                               :library-id (:id library)})

    (update-file!
     :file-id (:id library)
     :profile-id (:id profile)
     :revn 0
     :changes
     (-> (pcb/empty-changes nil)
         (pcb/with-library-data (:data library))
         (pcb/add-empty-page lib-page-id "library page")
         (pcb/set-tokens-lib tokens-lib)
         (pcb/set-tokens-status (ctos/make-tokens-status :active-theme-ids #{other-theme-id}
                                                         :active-set-ids #{other-set-id}))
         (:redo-changes)))

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 0
     :changes
     (-> (pcb/empty-changes nil)
         (pcb/with-library-data (:data file))
         (pcb/add-empty-page file-page-id "file page")
         (pcb/set-tokens-source (:id library))
         (pcb/set-tokens-status (ctos/make-tokens-status :active-theme-ids #{theme-id}
                                                         :active-set-ids #{set-id}))
         (:redo-changes)))

    (let [page  (-> (bfc/get-file th/*system* (:id file) {:realize? true})
                    (get-in [:data :pages-index file-page-id]))
          shape (as-> (cts/setup-shape
                       {:id shape-id
                        :name "rect"
                        :frame-id uuid/zero
                        :parent-id uuid/zero
                        :type :rect}) $
                  (cto/apply-token-to-shape {:shape $
                                             :token token-radius
                                             :attributes [:r1 :r2 :r3 :r4]})
                  (cto/apply-token-to-shape {:shape $
                                             :token token-opacity
                                             :attributes [:opacity]}))]
      (update-file!
       :file-id (:id file)
       :profile-id (:id profile)
       :revn 0
       :changes
       (-> (pcb/empty-changes nil)
           (pcb/with-page page)
           (pcb/with-objects (:objects page))
           (pcb/add-object shape)
           (:redo-changes))))

    {:library library
     :file file
     :page-id file-page-id
     :shape-id shape-id
     :token-radius token-radius
     :token-opacity token-opacity}))

(defn- export-file
  [file & {:keys [include-libraries]}]
  (let [output (tmp/tempfile :suffix ".zip")]
    (v3/export-files!
     (cond-> (-> th/*system*
                 (assoc ::bfc/file-ids #{(:id file)})
                 (assoc ::bfc/output (io/output-stream output)))
       include-libraries
       (assoc ::bfc/export-type :include-libraries)))
    output))

(defn- import-bundle
  [profile path]
  (-> th/*system*
      (assoc ::bfc/project-id (:default-project-id profile))
      (assoc ::bfc/team-id (:default-team-id profile))
      (assoc ::bfc/profile-id (:id profile))
      (assoc ::bfc/input path)
      (v3/import-files!)
      (:file-ids)))

(defn- read-manifest
  [path]
  (with-open [zip (ZipFile. (.toFile ^java.nio.file.Path path))]
    (let [entry (.getEntry zip "manifest.json")]
      (with-open [input (.getInputStream zip entry)]
        (json/read-str (slurp input :encoding "UTF-8"))))))

(defn- tamper-manifest-relations
  [src dst relations]
  (with-open [zin  (ZipFile. (.toFile ^java.nio.file.Path src))
              zout (ZipOutputStream. (io/output-stream dst))]
    (doseq [entry (enumeration-seq (.entries zin))]
      (let [name (.getName ^ZipEntry entry)]
        (if (= name "manifest.json")
          (let [manifest (-> (slurp (.getInputStream zin entry) :encoding "UTF-8")
                             (json/read-str)
                             (assoc "relations" relations))]
            (.putNextEntry zout (ZipEntry. name))
            (.write zout (.getBytes (json/write-str manifest) "UTF-8"))
            (.closeEntry zout))
          (do
            (.putNextEntry zout (ZipEntry. name))
            (with-open [input (.getInputStream zin entry)]
              (io/copy input zout))
            (.closeEntry zout)))))))

(defn- remove-file-version
  "Copy the zip `src` to `dst` without the top-level `version` key of its file
  entries, emulating packages exported by older or custom Penpot servers."
  [src dst]
  (with-open [zin  (ZipFile. (.toFile ^java.nio.file.Path src))
              zout (ZipOutputStream. (io/output-stream dst))]
    (doseq [entry (enumeration-seq (.entries zin))]
      (let [name (.getName ^ZipEntry entry)]
        (if (re-matches #"files/[^/]+\.json" name)
          (let [file (-> (slurp (.getInputStream zin entry) :encoding "UTF-8")
                         (json/read-str)
                         (dissoc "version"))]
            (.putNextEntry zout (ZipEntry. name))
            (.write zout (.getBytes (json/write-str file) "UTF-8"))
            (.closeEntry zout))
          (do
            (.putNextEntry zout (ZipEntry. name))
            (with-open [input (.getInputStream zin entry)]
              (io/copy input zout))
            (.closeEntry zout)))))))

(defn- remove-zip-entries
  "Copy the zip `src` to `dst` without the entries whose name ends with
  `suffix`."
  [src dst suffix]
  (with-open [zin  (ZipFile. (.toFile ^java.nio.file.Path src))
              zout (ZipOutputStream. (io/output-stream dst))]
    (doseq [entry (enumeration-seq (.entries zin))]
      (let [name (.getName ^ZipEntry entry)]
        (when-not (str/ends-with? name suffix)
          (.putNextEntry zout (ZipEntry. name))
          (with-open [input (.getInputStream zin entry)]
            (io/copy input zout))
          (.closeEntry zout))))))

(defn- prepare-victim-file
  [n]
  (let [profile  (th/create-profile* n)
        team     (th/create-team* n {:profile-id (:id profile)})
        project  (th/create-project* n {:team-id (:id team)
                                        :profile-id (:id profile)})
        file     (th/create-file* n {:profile-id (:id profile)
                                     :project-id (:id project)})]
    [profile file]))

(def ^:private svg-raw-page-id (uuid/custom 1 1))
(def ^:private svg-raw-root-id (uuid/custom 3 1))
(def ^:private svg-raw-child-id (uuid/custom 3 2))

(defn- prepare-svg-raw-file
  "A file containing an svg-raw subtree (an svg-raw parent with an
  svg-raw child), which is what importing an SVG produces."
  ([profile] (prepare-svg-raw-file profile 1))
  ([profile idx]
   (let [page-id  svg-raw-page-id
         root-id  svg-raw-root-id
         child-id svg-raw-child-id

         file     (th/create-file* idx {:profile-id (:id profile)
                                        :project-id (:default-project-id profile)
                                        :is-shared false})]
     (update-file!
      :file-id (:id file)
      :profile-id (:id profile)
      :revn 0
      :vern 0
      :changes
      [{:type :add-page
        :name "page 1"
        :id page-id}])

     (update-file!
      :file-id (:id file)
      :profile-id (:id profile)
      :revn 0
      :vern 0
      :changes
      [{:type :add-obj
        :page-id page-id
        :id root-id
        :parent-id uuid/zero
        :frame-id uuid/zero
        :components-v2 true
        :obj (cts/setup-shape
              {:id root-id
               :name "svg-root"
               :frame-id uuid/zero
               :parent-id uuid/zero
               :type :svg-raw
               :content {:tag :svg :attrs {} :content []}})}
       {:type :add-obj
        :page-id page-id
        :id child-id
        :parent-id root-id
        :frame-id uuid/zero
        :components-v2 true
        :obj (cts/setup-shape
              {:id child-id
               :name "svg-text"
               :frame-id uuid/zero
               :parent-id root-id
               :type :svg-raw
               :content {:tag :text :attrs {} :content []}})}])

     (dissoc file :data))))

(t/deftest import-binfile-v3-preserves-svg-raw-children
  (let [profile (th/create-profile* 1)
        file    (prepare-svg-raw-file profile)
        output  (tmp/tempfile :suffix ".zip")]

    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/export-type :detach-libraries)
         (assoc ::bfc/output (io/output-stream output))))

    (let [result (-> th/*system*
                     (assoc ::bfc/project-id (:default-project-id profile))
                     (assoc ::bfc/profile-id (:id profile))
                     (assoc ::bfc/team-id (:default-team-id profile))
                     (assoc ::bfc/input output)
                     (v3/import-files!))
          file-id  (first (:file-ids result))
          imported (:result (th/command! {::th/type :get-file
                                          ::rpc/profile-id (:id profile)
                                          :id file-id
                                          :components-v2 true}))
          root     (get-in imported [:data :pages-index svg-raw-page-id
                                     :objects svg-raw-root-id])]

      (t/is (= 1 (count (:file-ids result))))

      ;; The child ids of an svg-raw shape must survive the JSON round
      ;; trip as uuids; when they came back as plain strings they no
      ;; longer resolved against the objects map.
      (t/is (every? uuid? (:shapes root)))
      (t/is (= [svg-raw-child-id] (vec (:shapes root))))

      ;; ...so the imported file passes referential integrity instead
      ;; of failing with :child-not-found on the next update-file.
      (t/is (nil? (cfv/validate-file imported []))))))

(defn- import-svg-attrs-asset
  "Imports the `svg-attrs-camel-case.penpot` asset, a real penpot export
  whose shapes carry `:svg-attrs` keys in camelCase (the spelling the
  binary export wrote at the time), and returns the imported file. The
  v3 reader kebab-izes every key, so the shapes come back with
  kebab-case keys."
  [profile]
  (let [input  (th/tempfile "backend_tests/test_files/svg-attrs-camel-case.penpot")
        result (-> th/*system*
                   (assoc ::bfc/project-id (:default-project-id profile))
                   (assoc ::bfc/profile-id (:id profile))
                   (assoc ::bfc/team-id (:default-team-id profile))
                   (assoc ::bfc/input input)
                   (v3/import-files!))]
    (bfc/get-file th/*system* (first (:file-ids result)))))

(t/deftest direct-import-rejects-a-team-deleted-before-writing
  (let [profile (th/create-profile* 1)
        setup   bfc/configure-import-transaction
        error   (with-redefs [bfc/configure-import-transaction
                              (fn [cfg]
                                (db/tx-run! th/*system*
                                            (fn [cfg]
                                              (db/exec-one! cfg ["SET LOCAL lock_timeout = '3s'"])
                                              (db/update! cfg :team {:deleted-at (ct/now)} {:id (:default-team-id profile)})))
                                (setup cfg))]
                  (try (import-svg-attrs-asset profile)
                       (catch Throwable cause cause)))]
    (t/is (th/ex-of-type? error :not-found))
    (t/is (empty? (th/db-query :file {:project-id (:default-project-id profile)})))))

(t/deftest import-binfile-v3-normalizes-svg-attrs-to-kebab
  ;; The json reader used by the v3 import rewrites every key of every
  ;; zip entry to kebab-case, and birth stores `:svg-attrs` in kebab-case
  ;; too, so a shape exported with `fillRule: "evenodd"` stays kebab and
  ;; the renderer finds the fill rule it expects.
  (let [profile (th/create-profile* 1)
        file    (import-svg-attrs-asset profile)
        shape   (get-in file [:data :pages-index
                              (uuid/uuid "fc80ab5f-1bf2-817c-8008-b5408f039100")
                              :objects
                              (uuid/uuid "ce3641bd-48c8-804c-8008-b54d35cc6f80")])]

    (t/is (some? shape) "the fixture shape was found")
    (t/is (= {:fill-rule "evenodd"}
             (:svg-attrs shape)))))

(t/deftest import-binfile-v3-normalizes-svg-attrs-to-kebab-on-components
  ;; Same guarantee for shapes stored inside a component: the v3 import
  ;; cleans those in a different code path than page shapes.
  (let [profile (th/create-profile* 1)
        file    (import-svg-attrs-asset profile)
        shape   (fn [component-id shape-id]
                  (-> file
                      (get-in [:data :components (uuid/uuid component-id) :objects])
                      (get (uuid/uuid shape-id))
                      :svg-attrs))]

    (t/is (= {:fill-rule "evenodd"}
             (shape "fae4bc76-0cc2-8057-8008-b540912cdf78"
                    "fae4bc76-0cc2-8057-8008-b540912774cb")))

    (t/is (= {:fill-rule "nonzero"}
             (shape "fae4bc76-0cc2-8057-8008-b540912c917b"
                    "fae4bc76-0cc2-8057-8008-b540912774c8")))))

(def ^:private svg-defs-page-id (uuid/custom 4 1))
(def ^:private svg-defs-shape-id (uuid/custom 4 2))

(defn- prepare-svg-defs-file
  "A file with an svg-raw shape carrying a filter def, the stored
  kebab form birth produces (what an SVG import leaves behind)."
  ([profile] (prepare-svg-defs-file profile 1))
  ([profile idx]
   (let [page-id  svg-defs-page-id
         shape-id svg-defs-shape-id

         file     (th/create-file* idx {:profile-id (:id profile)
                                        :project-id (:default-project-id profile)
                                        :is-shared false})]
     (update-file!
      :file-id (:id file)
      :profile-id (:id profile)
      :revn 0
      :vern 0
      :changes
      [{:type :add-page
        :name "page 1"
        :id page-id}])

     (update-file!
      :file-id (:id file)
      :profile-id (:id profile)
      :revn 0
      :vern 0
      :changes
      [{:type :add-obj
        :page-id page-id
        :id shape-id
        :parent-id uuid/zero
        :frame-id uuid/zero
        :components-v2 true
        :obj (cts/setup-shape
              {:id shape-id
               :name "svg-filter"
               :frame-id uuid/zero
               :parent-id uuid/zero
               :type :svg-raw
               :content {:tag :rect
                         :attrs {:x "10" :fill "red"}
                         :content []}
               :svg-attrs {:fill-rule "evenodd"}
               :svg-transform (gmt/matrix 1 0 0 1 10 20)
               :svg-defs {"f1" {:tag :filter
                                :attrs {:id "f1"}
                                :content [{:tag :feGaussianBlur
                                           :attrs {:std-deviation "2"}
                                           :content []}]}}})}])

     (dissoc file :data))))

(defn- export-import-file
  "Exports `file` to a zip and imports it back, returning a map with
  the export output and the imported file."
  [profile file]
  (let [output (tmp/tempfile :suffix ".zip")]
    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/export-type :detach-libraries)
         (assoc ::bfc/output (io/output-stream output))))
    (let [result (-> th/*system*
                     (assoc ::bfc/project-id (:default-project-id profile))
                     (assoc ::bfc/profile-id (:id profile))
                     (assoc ::bfc/team-id (:default-team-id profile))
                     (assoc ::bfc/input output)
                     (v3/import-files!))]
      {:output output
       :imported (bfc/get-file th/*system* (first (:file-ids result)))})))

(defn- svg-defs-shape
  [file]
  (get-in file [:data :pages-index svg-defs-page-id :objects svg-defs-shape-id]))

(t/deftest import-binfile-v3-normalizes-svg-defs-to-kebab
  ;; Def node attrs converge to the stored kebab convention through an
  ;; export/import cycle: tags come back as keywords (the schema decoder
  ;; restores them from the stored strings), attr keys stay kebab, outer
  ;; def keys come back as strings (the decoder prefers the string
  ;; branch), and the string ids inside survive byte-identical.
  (let [profile  (th/create-profile* 1)
        file     (prepare-svg-defs-file profile)
        {:keys [imported]} (export-import-file profile file)
        shape    (svg-defs-shape imported)
        node     (get (:svg-defs shape) "f1")]
    (t/is (some? shape) "the svg shape was found")
    (t/is (= {:fill-rule "evenodd"} (:svg-attrs shape)))
    (t/is (some? node) "the filter def was found")
    (t/is (= :filter (:tag node)) "tags decode back to keywords")
    (t/is (= "f1" (get-in node [:attrs :id])) "def ids survive byte-identical")
    (t/is (= "2" (get-in node [:content 0 :attrs :std-deviation])))
    (t/is (gmt/matrix? (:svg-transform shape))
          "svg-transform comes back as a matrix, not a plain map")
    (t/is (= (gmt/matrix 1 0 0 1 10 20) (:svg-transform shape)))))

(t/deftest export-import-svg-roundtrip-converges
  ;; The determinism proof: export, import, export, import. The first
  ;; import lands on the kebab end state and the second trip leaves it
  ;; exactly there.
  (let [profile   (th/create-profile* 1)
        file      (prepare-svg-defs-file profile)
        trip-1    (:imported (export-import-file profile file))
        shape-1   (svg-defs-shape trip-1)
        trip-2    (:imported (export-import-file profile trip-1))
        shape-2   (svg-defs-shape trip-2)]
    (t/is (some? shape-1) "the svg shape survived the first trip")
    (t/is (some? shape-2) "the svg shape survived the second trip")
    (t/is (= {:fill-rule "evenodd"} (:svg-attrs shape-1))
          "first trip lands on the kebab end state")
    (t/is (= (:svg-attrs shape-1) (:svg-attrs shape-2))
          "svg-attrs are a fixed point")
    (t/is (= (:svg-defs shape-1) (:svg-defs shape-2))
          "svg-defs are a fixed point")))

(t/deftest export-binfile-v3
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        output  (tmp/tempfile :suffix ".zip")]

    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/export-type :detach-libraries)
         (assoc ::bfc/output (io/output-stream output))))

    (let [result (-> th/*system*
                     (assoc ::bfc/project-id (:default-project-id profile))
                     (assoc ::bfc/profile-id (:id profile))
                     (assoc ::bfc/team-id (:default-team-id profile))
                     (assoc ::bfc/input output)
                     (v3/import-files!))]
      (t/is (map? result))
      (t/is (= 1 (count (:file-ids result))))
      (t/is (every? uuid? (:file-ids result)))
      ;; No external libraries in simple case - resolution should be empty
      (t/is (= {} (:resolution result))))))

(t/deftest export-binfile-preserves-public-uri-subpath
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        config  (assoc cf/config :public-uri "https://example.com/penpot")
        params  {:file-id (:id file)
                 ::rpc/profile-id (:id profile)
                 ::bfc/export-type :detach-libraries}
        uri     (binding [cf/config config]
                  (#'binfile/export-binfile th/*system* params))]
    (t/is (str/starts-with? (str uri)
                            "https://example.com/penpot/assets/by-id/"))))

(t/deftest import-binfile-v3-persists-manifest-metadata
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        output  (tmp/tempfile :suffix ".zip")]

    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/export-type :detach-libraries)
         (assoc ::bfc/output (io/output-stream output))))

    (let [result   (-> th/*system*
                       (assoc ::bfc/project-id (:default-project-id profile))
                       (assoc ::bfc/profile-id (:id profile))
                       (assoc ::bfc/team-id (:default-team-id profile))
                       (assoc ::bfc/input output)
                       (v3/import-files!))
          imported (bfc/get-file th/*system* (first (:file-ids result)))]

      (t/is (= 1 (count (:file-ids result))))
      (t/is (some? (get-in imported [:metadata :generated-by])))
      (t/is (= "penpot" (get-in imported [:metadata :referer])))
      (let [file-id (:id imported)
            branch  (th/db-get :file-branch {:file-id file-id :id uuid/zero})
            snap    (th/db-get :file-change {:file-id file-id :kind 1 :revn 0})
            base    (th/db-get :file-change {:file-id file-id :kind 2 :revn 0})]
        (t/is (= [0 0] ((juxt :revn :vern) imported)))
        (t/is (= [0 0] ((juxt :replay-base-revn :replay-base-vern) branch)))
        (t/is (uuid? (:id snap)))
        (t/is (= (:id snap) (:base-snapshot-id base)))))))

(t/deftest import-binfile-v3-without-file-version
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        output  (export-file file)
        patched (tmp/tempfile :suffix ".zip")]

    (remove-file-version output patched)

    (let [file-ids (import-bundle profile patched)]
      (t/is (= 1 (count file-ids)))
      (let [imported (bfc/get-file th/*system* (first file-ids))]
        (t/is (some? (:version imported)))))))

(t/deftest read-obj-rejects-oversized-buffer
  ;; N1-07: read-obj! must reject objects exceeding default-max-binary-entry-size
  ;; before attempting to allocate the buffer
  (let [size (+ bfc/default-max-binary-entry-size 1)
        baos (java.io.ByteArrayOutputStream. 17)
        dos  (java.io.DataOutputStream. baos)]
    (.writeByte dos 5)
    (.writeLong dos (long size))
    (.flush dos)
    (let [input (java.io.DataInputStream.
                 (ByteArrayInputStream. (.toByteArray baos)))]
      (binding [v1/*position* (atom 0)]
        (let [out (try
                    (v1/read-obj! input)
                    nil
                    (catch clojure.lang.ExceptionInfo e
                      (ex-data e)))]
          ;; Without the guard, read-obj! will either OOM or proceed
          ;; to read-bytes! on a truncated stream (no :max-file-size-reached).
          ;; With the guard, it raises :validation :max-file-size-reached.
          (t/is (= :validation (:type out)))
          (t/is (= :max-file-size-reached (:code out))))))))

(t/deftest slugify-name-test
  (t/is (= "my-design-system" (bfc/slugify-name "My Design System!")))
  (t/is (= "icons" (bfc/slugify-name "Icons")))
  (t/is (= "brand-colors-2024" (bfc/slugify-name "Brand Colors 2024")))
  (t/is (= "" (bfc/slugify-name "---"))))

(t/deftest export-includes-external-libraries
  (let [profile (th/create-profile* 1)
        ;; Create a shared library file
        library (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true
                                    :name "Icons Library"})
        ;; Create a file that uses the library
        file    (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})]

    ;; Link file to library
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file)
                 :library-file-id (:id library)})

    ;; Export without including libraries
    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Read the manifest and check external-libraries
      (let [manifest (v3/get-manifest th/*system* output)]
        (t/is (some? (:external-libraries manifest)))
        (t/is (= 1 (count (:external-libraries manifest))))
        (let [ext-lib (first (:external-libraries manifest))]
          (t/is (= (:id library) (:id ext-lib)))
          (t/is (= "Icons Library" (:name ext-lib)))
          (t/is (= "icons-library" (:slug ext-lib)))
          (t/is (= [(:id file)] (:used-by ext-lib))))))))

(defn- zip-entry-names
  [path]
  (with-open [zin (ZipFile. (fs/file path))]
    (into #{} (map #(.getName ^ZipEntry %)) (iterator-seq (.entries zin)))))

(t/deftest export-detach-libraries-removes-tokens-library-although-keeps-applied-tokens
  (let [profile (th/create-profile* 1)
        {:keys [library file page-id shape-id token-radius token-opacity]}
        (prepare-file-with-tokens-lib profile)]

    ;; Precondition: before the export, the file really depends on the
    ;; tokens of the library
    (let [file-data (:data (bfc/get-file th/*system* (:id file)))]
      (t/is (= (:id library) (cfo/get-tokens-source file-data)))
      (t/is (some? (cfo/get-tokens-status file-data)))
      (t/is (nil? (cfo/get-tokens-lib file-data))))

    ;; Do the export, with type :detach-libraries
    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :detach-libraries)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Only the file is exported, not the library
      (let [manifest (v3/get-manifest th/*system* output)
            names    (zip-entry-names output)]
        (t/is (= [(:id file)] (mapv :id (:files manifest))))
        (t/is (empty? (:relations manifest)))
        (t/is (empty? (:external-libraries manifest)))
        (t/is (contains? names (str "files/" (:id file) ".json")))
        (t/is (not-any? #(str/includes? % (str (:id library))) names)))

      ;; The exported file has neither tokens library nor tokens status
      (let [names (zip-entry-names output)]
        (t/is (not (contains? names (str "files/" (:id file) "/tokens.json"))))
        (t/is (not (contains? names (str "files/" (:id file) "/tokens-status.json")))))

      ;; Import the file again
      (let [result    (-> th/*system*
                          (assoc ::bfc/project-id (:default-project-id profile))
                          (assoc ::bfc/team-id (:default-team-id profile))
                          (assoc ::bfc/profile-id (:id profile))
                          (assoc ::bfc/input output)
                          (v3/import-files!))
            imported  (bfc/get-file th/*system* (first (:file-ids result)))
            file-data (:data imported)
            shape     (get-in file-data [:pages-index page-id :objects shape-id])]

        (t/is (= 1 (count (:file-ids result))))

        ;; ...so the imported file has no tokens source, status or library
        (t/is (nil? (cfo/get-tokens-source file-data)))
        (t/is (nil? (cfo/get-tokens-status file-data)))
        (t/is (nil? (cfo/get-tokens-lib file-data)))

        ;; The shape keeps the applied tokens
        (t/is (some? shape))
        (t/is (cfo/token-applied? token-radius shape [:r1 :r2 :r3 :r4]))
        (t/is (cfo/token-applied? token-opacity shape [:opacity]))))))

(t/deftest export-merge-libraries-embeds-tokens-library-and-keeps-applied-tokens
  (let [profile (th/create-profile* 1)
        {:keys [library file page-id shape-id token-radius token-opacity]}
        (prepare-file-with-tokens-lib profile)]

    ;; Precondition: before the export, the file depends on the tokens
    ;; of the library and has no tokens library of its own
    (let [file-data (:data (bfc/get-file th/*system* (:id file)))]
      (t/is (= (:id library) (cfo/get-tokens-source file-data)))
      (t/is (nil? (cfo/get-tokens-lib file-data))))

    (let [library-tokens-lib (-> (bfc/get-file th/*system* (:id library))
                                 (:data)
                                 (cfo/get-tokens-lib))
          output             (tmp/tempfile :suffix ".zip")]

      (t/is (some? library-tokens-lib))

      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :merge-libraries)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Only the file is exported, not the library
      (let [manifest (v3/get-manifest th/*system* output)
            names    (zip-entry-names output)]
        (t/is (= [(:id file)] (mapv :id (:files manifest))))
        (t/is (empty? (:relations manifest)))
        (t/is (empty? (:external-libraries manifest)))
        (t/is (contains? names (str "files/" (:id file) ".json")))
        (t/is (not-any? #(str/includes? % (str (:id library))) names)))

      ;; The exported file carries its own tokens library
      (t/is (contains? (zip-entry-names output)
                       (str "files/" (:id file) "/tokens.json")))

      (let [result    (-> th/*system*
                          (assoc ::bfc/project-id (:default-project-id profile))
                          (assoc ::bfc/team-id (:default-team-id profile))
                          (assoc ::bfc/profile-id (:id profile))
                          (assoc ::bfc/input output)
                          (v3/import-files!))
            imported  (bfc/get-file th/*system* (first (:file-ids result)))
            file-data (:data imported)
            shape     (get-in file-data [:pages-index page-id :objects shape-id])]

        (t/is (= 1 (count (:file-ids result))))

        ;; The tokens library of the library file is now in the file...
        ;; (the import gives new ids to the sets and tokens, so compare
        ;; their content)
        (t/is (some? (cfo/get-tokens-lib file-data)))
        (t/is (= (ctob/export-dtcg-json library-tokens-lib)
                 (ctob/export-dtcg-json (cfo/get-tokens-lib file-data))))

        ;; ...so the file is its own tokens source
        (t/is (nil? (cfo/get-tokens-source file-data)))

        ;; Activation follows the consuming file, using the imported ids.
        (t/is (= {:active-themes #{"/test-theme"}
                  :active-sets #{"test-token-set"}}
                 (cfo/ids->names (cfo/get-tokens-status file-data)
                                 (cfo/get-tokens-lib file-data))))
        (t/is (= #{"token-radius" "token-opacity"}
                 (set (keys (cfo/get-tokens-in-active-sets
                             (cfo/get-tokens-status file-data)
                             (cfo/get-tokens-lib file-data))))))

        ;; The shape keeps the applied tokens
        (t/is (some? shape))
        (t/is (cfo/token-applied? token-radius shape [:r1 :r2 :r3 :r4]))
        (t/is (cfo/token-applied? token-opacity shape [:opacity]))))))

(t/deftest embed-assets-loads-the-library-components
  ;; The library is read without `:realize?`, so its `:components` is an
  ;; unloaded pointer map: `absorb-assets` walks it with `vals`, which calls
  ;; `load!`, and that raises when no loader is bound. The absorb has to run
  ;; under the library's own loader. This is a pre-existing failure, not a
  ;; regression of the migration-on-read work: the migration path returns the
  ;; pointer already loaded by the reattach comparison.
  (let [profile      (th/create-profile* 1)
        library      (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)
                                         :is-shared true})
        file         (th/create-file* 2 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)})
        lib-page     (first (get-in library [:data :pages]))
        file-page    (first (get-in file [:data :pages]))
        component-id (uuid/random)
        main-id      (uuid/random)
        copy-id      (uuid/random)]

    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})

    ;; The library owns one component.
    (update-file!
     :file-id (:id library)
     :profile-id (:id profile)
     :changes
     [{:type :add-obj
       :page-id lib-page
       :id main-id
       :parent-id uuid/zero
       :frame-id uuid/zero
       :components-v2 true
       :obj (cts/setup-shape
             {:id main-id
              :name "Board"
              :frame-id uuid/zero
              :parent-id uuid/zero
              :type :frame
              :main-instance true
              :component-root true
              :component-file (:id library)
              :component-id component-id})}
      {:type :add-component
       :path ""
       :name "Board"
       :main-instance-id main-id
       :main-instance-page lib-page
       :id component-id
       :anotation nil}])

    ;; The file instances it, so the absorb has a usage to embed.
    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :changes
     [{:type :add-obj
       :page-id file-page
       :id copy-id
       :parent-id uuid/zero
       :frame-id uuid/zero
       :components-v2 true
       :obj (cts/setup-shape
             {:id copy-id
              :name "Board"
              :frame-id uuid/zero
              :parent-id uuid/zero
              :type :frame
              :main-instance false
              :component-root true
              :component-file (:id library)
              :component-id component-id})}])

    (t/testing "a plain library is absorbed"
      (let [file-data (-> (bfc/get-file th/*system* (:id file) :realize? true) :data)
            result    (bfc/embed-assets th/*system* file-data (:id file))]
        (t/is (contains? (:components result) component-id))))

    (t/testing "a library that needed a migration is absorbed too"
      ;; The scenario the review reported. It works even without the loader,
      ;; because `reattach-unchanged` loads the pointers it puts back; it
      ;; stays pinned so a future reattach that stops loading does not
      ;; silently break the absorb.
      (th/db-delete! :file-migration
                     {:file-id (:id library)
                      :name "0031-migrate-stroke-width-token-attr"})
      (let [file-data (-> (bfc/get-file th/*system* (:id file) :realize? true) :data)
            result    (bfc/embed-assets th/*system* file-data (:id file))]
        (t/is (contains? (:components result) component-id))))))

(t/deftest export-detach-libraries-preserves-own-tokens-and-status
  (let [profile (th/create-profile* 1)
        {:keys [library file page-id shape-id token-radius token-opacity]}
        (prepare-file-with-tokens-lib profile)
        file-data    (:data (bfc/get-file th/*system* (:id file)))
        library-data (:data (bfc/get-file th/*system* (:id library)))
        tokens-lib   (cfo/get-tokens-lib library-data)
        output       (tmp/tempfile :suffix ".zip")]

    ;; Keep the linked library, but use the file's own tokens.
    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :changes
     (-> (pcb/empty-changes nil)
         (pcb/with-library-data file-data)
         (pcb/set-tokens-source nil)
         (pcb/set-tokens-lib tokens-lib)
         (:redo-changes)))

    (v3/export-files!
     (assoc th/*system*
            ::bfc/file-ids #{(:id file)}
            ::bfc/export-type :detach-libraries
            ::bfc/output (io/output-stream output)))

    (let [names (zip-entry-names output)]
      (t/is (contains? names (str "files/" (:id file) "/tokens.json")))
      (t/is (contains? names (str "files/" (:id file) "/tokens-status.json"))))

    (let [result    (v3/import-files!
                     (assoc th/*system*
                            ::bfc/project-id (:default-project-id profile)
                            ::bfc/team-id (:default-team-id profile)
                            ::bfc/profile-id (:id profile)
                            ::bfc/input output))
          imported  (bfc/get-file th/*system* (first (:file-ids result)))
          file-data (:data imported)
          shape     (get-in file-data [:pages-index page-id :objects shape-id])]
      (t/is (nil? (cfo/get-tokens-source file-data)))
      (t/is (= (ctob/export-dtcg-json tokens-lib)
               (ctob/export-dtcg-json (cfo/get-tokens-lib file-data))))
      (t/is (some? (cfo/get-tokens-status file-data)))
      (when-let [status (cfo/get-tokens-status file-data)]
        (t/is (= {:active-themes #{"/test-theme"}
                  :active-sets #{"test-token-set"}}
                 (cfo/ids->names status (cfo/get-tokens-lib file-data)))))
      (t/is (cfo/token-applied? token-radius shape [:r1 :r2 :r3 :r4]))
      (t/is (cfo/token-applied? token-opacity shape [:opacity])))))

(defn- import-output
  "Import the exported output in the default project of the profile and
  return the imported files, indexed by name."
  [profile output]
  (let [result (v3/import-files!
                (assoc th/*system*
                       ::bfc/project-id (:default-project-id profile)
                       ::bfc/team-id (:default-team-id profile)
                       ::bfc/profile-id (:id profile)
                       ::bfc/input output))]
    (into {}
          (map (fn [id]
                 (let [file (bfc/get-file th/*system* id)]
                   [(:name file) file])))
          (:file-ids result))))

(t/deftest export-include-libraries-keeps-tokens-status-of-the-file
  (let [profile (th/create-profile* 1)
        {:keys [library file]} (prepare-file-with-tokens-lib profile)
        output (tmp/tempfile :suffix ".zip")]

    (v3/export-files!
     (assoc th/*system*
            ::bfc/file-ids #{(:id file)}
            ::bfc/export-type :include-libraries
            ::bfc/output (io/output-stream output)))

    (let [files        (import-output profile output)
          library'     (get files (:name library))
          file'        (get files (:name file))
          file-data    (:data file')
          library-lib  (cfo/get-tokens-lib (:data library'))
          file-status  (cfo/get-tokens-status file-data)]

      (t/is (= 2 (count files)))
      (t/is (= (:id library') (cfo/get-tokens-source file-data)))

      ;; The active sets of the file are resolved against the sets of the
      ;; imported library, so they are not lost.
      (t/is (= {:active-themes #{"/test-theme"}
                :active-sets #{"test-token-set"}}
               (cfo/ids->names file-status library-lib)))
      (t/is (= #{"token-radius" "token-opacity"}
               (set (keys (cfo/get-tokens-in-active-sets file-status library-lib))))))))

(t/deftest export-file-preserves-tokens-from-an-unlinked-library
  (let [profile    (th/create-profile* 1)
        {:keys [library file]} (prepare-file-with-tokens-lib profile)
        project    (th/create-project* 2 {:profile-id (:id profile)
                                          :team-id (:default-team-id profile)})
        output     (tmp/tempfile :suffix ".zip")]

    ;; The source and its project are in the trash and unlinked, but the
    ;; source still belongs to a live team accessible to the profile.
    (th/db-update! :file {:project-id (:id project)} {:id (:id library)})
    (th/db-update! :file {:deleted-at (ct/in-future {:days 7})} {:id (:id library)})
    (th/db-update! :project {:deleted-at (ct/in-future {:days 7})} {:id (:id project)})
    (th/db-delete! :file-library-rel {:library-file-id (:id library)})

    (v3/export-files!
     (assoc th/*system*
            ::bfc/file-ids #{(:id file)}
            ::bfc/profile-id (:id profile)
            ::bfc/export-type :include-libraries
            ::bfc/output (io/output-stream output)))

    (t/is (contains? (zip-entry-names output)
                     (str "files/" (:id file) "/tokens.json")))
    (let [manifest (v3/get-manifest th/*system* output)]
      (t/is (= #{(:id file)} (set (map :id (:files manifest)))))
      (t/is (empty? (:relations manifest))))

    (let [files     (import-output profile output)
          file-data (:data (get files (:name file)))]
      (t/is (= 1 (count files)))
      (t/is (nil? (cfo/get-tokens-source file-data)))
      (t/is (= (ctob/export-dtcg-json (cfo/get-tokens-lib (:data (bfc/get-file th/*system* (:id library) :include-deleted? true))))
               (ctob/export-dtcg-json (cfo/get-tokens-lib file-data))))
      (t/is (= {:active-themes #{"/test-theme"} :active-sets #{"test-token-set"}}
               (cfo/ids->names (cfo/get-tokens-status file-data)
                               (cfo/get-tokens-lib file-data)))))))

(t/deftest export-file-with-missing-tokens-library-is-rejected
  (let [profile (th/create-profile* 1)
        {:keys [library file]} (prepare-file-with-tokens-lib profile)
        output  (tmp/tempfile :suffix ".zip")]

    ;; The tokens source points to a library that does not exist anymore
    (th/db-delete! :file-library-rel {:library-file-id (:id library)})
    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :changes
     (-> (pcb/empty-changes nil)
         (pcb/with-library-data (:data (bfc/get-file th/*system* (:id file))))
         (pcb/set-tokens-source (uuid/next))
         (:redo-changes)))

    (let [error (try
                  (v3/export-files!
                   (assoc th/*system*
                          ::bfc/file-ids #{(:id file)}
                          ::bfc/profile-id (:id profile)
                          ::bfc/export-type :include-libraries
                          ::bfc/output (io/output-stream output)))
                  nil
                  (catch clojure.lang.ExceptionInfo cause cause))]
      (t/is (= :not-found (:type (ex-data error)))))))

(t/deftest export-file-with-inaccessible-tokens-library-is-rejected
  (let [profile (th/create-profile* 1)
        other   (th/create-profile* 2)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        library (th/create-file* 2 {:profile-id (:id other)
                                    :project-id (:default-project-id other)})
        output  (tmp/tempfile :suffix ".zip")]
    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :changes
     (-> (pcb/empty-changes nil)
         (pcb/with-library-data (:data file))
         (pcb/set-tokens-source (:id library))
         (:redo-changes)))
    (let [error (try
                  (v3/export-files!
                   (assoc th/*system*
                          ::bfc/file-ids #{(:id file)}
                          ::bfc/profile-id (:id profile)
                          ::bfc/export-type :link-later
                          ::bfc/output (io/output-stream output)))
                  nil
                  (catch clojure.lang.ExceptionInfo cause cause))]
      (t/is (= :not-found (:type (ex-data error)))))))

(t/deftest import-auto-links-single-candidate
  (let [profile (th/create-profile* 1)
        ;; Create a shared library file
        library (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true
                                    :name "Icons Library"})
        ;; Create a file that uses the library
        file    (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})]

    ;; Link file to library
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file)
                 :library-file-id (:id library)})

    ;; Export without including libraries
    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Remove the source library to simulate a cross-environment import
      ;; where the original library does not exist in the target team.
      (db/update! th/*system* :file
                  {:deleted-at (ct/now)}
                  {:id (:id library)})

      ;; Now create a new shared library with the same name in the same team
      ;; (simulating the library existing in the target environment)
      (let [library2 (th/create-file* 3 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)
                                         :is-shared true
                                         :name "Icons Library"})

            result   (-> th/*system*
                         (assoc ::bfc/project-id (:default-project-id profile))
                         (assoc ::bfc/profile-id (:id profile))
                         (assoc ::bfc/team-id (:default-team-id profile))
                         (assoc ::bfc/input output)
                         (v3/import-files!))]

        ;; Check that the library was auto-linked in the resolution
        (let [resolution (:resolution result)
              file-id    (first (:file-ids result))
              file-res   (get resolution file-id)]
          ;; File should have name
          (t/is (some? (:name file-res)))
          ;; File should have one auto-linked library in :done
          (t/is (= 1 (count (:done file-res))))
          (let [done-entry (first (:done file-res))]
            (t/is (= (:id library) (:id done-entry)))
            (t/is (= (:id library2) (:linked-to done-entry))))
          ;; No pending candidates
          (t/is (= [] (:pending file-res))))

        ;; Verify the file-library-rel was created
        (let [rels (db/query th/*system* :file-library-rel
                             {:library-file-id (:id library2)})]
          (t/is (= 1 (count rels))))))))

(t/deftest link-later-serializes-with-library-unpublish
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        library (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true :name "Linkable"})
        output  (tmp/tempfile :suffix ".zip")
        perms   bfc/get-file-permissions
        blocked (atom false)]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (v3/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                             ::bfc/export-type :link-later
                             ::bfc/output (io/output-stream output)))
    (let [result (with-redefs [bfc/get-file-permissions
                               (fn [conn profile-id file-id]
                                 (when (= file-id (:id library))
                                   (try
                                     (db/tx-run! th/*system*
                                                 (fn [cfg]
                                                   (db/exec-one! cfg ["SET LOCAL lock_timeout = '250ms'"])
                                                   (db/update! cfg :file {:is-shared false} {:id file-id})))
                                     (catch java.sql.SQLException cause
                                       (if (= "55P03" (.getSQLState cause))
                                         (reset! blocked true)
                                         (throw cause)))))
                                 (perms conn profile-id file-id))]
                   (v3/import-files! (assoc th/*system*
                                            ::bfc/project-id (:default-project-id profile)
                                            ::bfc/team-id (:default-team-id profile)
                                            ::bfc/profile-id (:id profile)
                                            ::bfc/input output)))
          id     (first (:file-ids result))]
      (t/is @blocked)
      (t/is (= (:id library) (get-in result [:resolution id :done 0 :linked-to])))
      (t/is (some? (th/db-get :file-library-rel {:file-id id :library-file-id (:id library)})))
      (t/is (some? (th/db-get :file-library-sync {:file-id id :library-file-id (:id library)}))))))

(t/deftest link-later-does-not-link-unpublished-candidate
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        library (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true :name "Linkable"})
        output  (tmp/tempfile :suffix ".zip")]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (v3/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                             ::bfc/export-type :link-later
                             ::bfc/output (io/output-stream output)))
    (db/update! th/*system* :file {:is-shared false} {:id (:id library)})
    (let [result (v3/import-files! (assoc th/*system*
                                          ::bfc/project-id (:default-project-id profile)
                                          ::bfc/team-id (:default-team-id profile)
                                          ::bfc/profile-id (:id profile)
                                          ::bfc/input output))
          id     (first (:file-ids result))]
      (t/is (= {} (:resolution result)))
      (t/is (empty? (th/db-query :file-library-rel {:file-id id})))
      (t/is (empty? (th/db-query :file-library-sync {:file-id id}))))))

(t/deftest link-later-lists-but-does-not-link-a-marked-library
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        library (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true :name "Marked Library"})
        output  (tmp/tempfile :suffix ".zip")]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id library)})
    (v3/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                             ::bfc/export-type :link-later
                             ::bfc/output (io/output-stream output)))
    (t/is (= (:id library)
             (get-in (v3/get-manifest th/*system* output) [:external-libraries 0 :id])))
    (let [result (v3/import-files! (assoc th/*system*
                                          ::bfc/project-id (:default-project-id profile)
                                          ::bfc/team-id (:default-team-id profile)
                                          ::bfc/profile-id (:id profile)
                                          ::bfc/input output))
          id     (first (:file-ids result))]
      (t/is (= {} (:resolution result)))
      (t/is (empty? (th/db-query :file-library-rel {:file-id id})))
      (t/is (empty? (th/db-query :file-library-sync {:file-id id}))))))

(t/deftest import-no-auto-link-no-match
  (let [profile (th/create-profile* 1)
        ;; Create a shared library file
        library (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true
                                    :name "Icons Library"})
        ;; Create a file that uses the library
        file    (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})]

    ;; Link file to library
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file)
                 :library-file-id (:id library)})

    ;; Export without including libraries
    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :detach-libraries)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Remove the source library to simulate a cross-environment import
      ;; where no matching library exists in the target team.
      (db/update! th/*system* :file
                  {:deleted-at (ct/now)}
                  {:id (:id library)})

      ;; Import without any matching library in the team
      (let [result (-> th/*system*
                       (assoc ::bfc/project-id (:default-project-id profile))
                       (assoc ::bfc/profile-id (:id profile))
                       (assoc ::bfc/team-id (:default-team-id profile))
                       (assoc ::bfc/input output)
                       (v3/import-files!))]

        ;; No auto-linking should happen - resolution should be empty
        (t/is (= {} (:resolution result)))))))

(t/deftest import-returns-multi-match-candidates
  (let [profile (th/create-profile* 1)
        ;; Create a shared library file
        library (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true
                                    :name "Icons Library"})
        ;; Create a file that uses the library
        file    (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})]

    ;; Link file to library
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file)
                 :library-file-id (:id library)})

    ;; Export without including libraries
    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Remove the source library to simulate a cross-environment import
      ;; where the original library does not exist in the target team.
      (db/update! th/*system* :file
                  {:deleted-at (ct/now)}
                  {:id (:id library)})

      ;; Create TWO shared libraries with the same name
      (let [library2 (th/create-file* 3 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)
                                         :is-shared true
                                         :name "Icons Library"})
            library3 (th/create-file* 4 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)
                                         :is-shared true
                                         :name "Icons Library"})

            result   (-> th/*system*
                         (assoc ::bfc/project-id (:default-project-id profile))
                         (assoc ::bfc/profile-id (:id profile))
                         (assoc ::bfc/team-id (:default-team-id profile))
                         (assoc ::bfc/input output)
                         (v3/import-files!))]

        ;; No auto-linking (multi-match) - check resolution structure
        (let [resolution (:resolution result)
              file-id    (first (:file-ids result))
              file-res   (get resolution file-id)]
          ;; File should have name
          (t/is (some? (:name file-res)))
          ;; No auto-linked libraries
          (t/is (= [] (:done file-res)))
          ;; Should have pending candidates
          (t/is (= 1 (count (:pending file-res))))
          (let [pending-entry (first (:pending file-res))]
            (t/is (= (:id library) (:id pending-entry)))
            (t/is (= 2 (count (:candidates pending-entry))))
            ;; Each candidate should have project info
            (doseq [candidate (:candidates pending-entry)]
              (t/is (some? (:project-id candidate)))
              (t/is (some? (:project-name candidate))))))

        ;; No file-library-rel should be created automatically
        (let [rels (db/query th/*system* :file-library-rel
                             {:library-file-id (:id library2)})]
          (t/is (= 0 (count rels))))
        (let [rels (db/query th/*system* :file-library-rel
                             {:library-file-id (:id library3)})]
          (t/is (= 0 (count rels))))))))

(t/deftest import-auto-link-respects-library-permissions
  (let [owner   (th/create-profile* 1)
        team    (th/create-team* 1 {:profile-id (:id owner)})
        viewer  (th/create-profile* 2)
        _       (th/create-team-role* {:team-id    (:id team)
                                       :profile-id (:id viewer)
                                       :role       :viewer})

        library (th/create-file* 1 {:profile-id (:id owner)
                                    :project-id (:default-project-id owner)
                                    :is-shared true
                                    :name "Icons Library"})
        file    (th/create-file* 2 {:profile-id (:id owner)
                                    :project-id (:default-project-id owner)
                                    :is-shared false})]

    ;; Link file to library
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file)
                 :library-file-id (:id library)})

    ;; Export with link-later to compute external-libraries
    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Remove the source library and recreate a matching one owned by owner
      (db/update! th/*system* :file
                  {:deleted-at (ct/now)}
                  {:id (:id library)})

      ;; Create a project in the team for the matched library and import.
      (let [project  (th/create-project* 1 {:profile-id (:id owner)
                                            :team-id    (:id team)})

            library2 (th/create-file* 3 {:profile-id (:id owner)
                                         :project-id (:id project)
                                         :is-shared true
                                         :name "Icons Library"})

            result   (-> th/*system*
                         (assoc ::bfc/project-id (:id project))
                         (assoc ::bfc/profile-id (:id viewer))
                         (assoc ::bfc/team-id (:id team))
                         (assoc ::bfc/input output)
                         (v3/import-files!))]

        ;; Auto-link must be skipped because viewer cannot edit the library
        (let [resolution (:resolution result)
              file-id    (first (:file-ids result))
              file-res   (get resolution file-id)]
          ;; No auto-linked libraries - file may not be in resolution map at all
          (t/is (or (nil? file-res)
                    (= [] (:done file-res)))))

        ;; No file-library-rel should have been created
        (let [rels (db/query th/*system* :file-library-rel
                             {:library-file-id (:id library2)})]
          (t/is (= 0 (count rels))))

        ;; Control: the same import performed by the owner (who has edit
        ;; permission on the library) should auto-link.
        (let [result (-> th/*system*
                         (assoc ::bfc/project-id (:id project))
                         (assoc ::bfc/profile-id (:id owner))
                         (assoc ::bfc/team-id (:id team))
                         (assoc ::bfc/input output)
                         (v3/import-files!))]

          (let [resolution (:resolution result)
                file-id    (first (:file-ids result))
                file-res   (get resolution file-id)]
            ;; Should have name
            (t/is (some? (:name file-res)))
            ;; Should have one auto-linked library
            (t/is (= 1 (count (:done file-res))))
            (t/is (= (:id library2) (:linked-to (first (:done file-res))))))

          (let [rels (db/query th/*system* :file-library-rel
                               {:library-file-id (:id library2)})]
            (t/is (= 1 (count rels)))))))))

(t/deftest import-auto-link-only-files-that-used-library
  (let [profile (th/create-profile* 1)
        library (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true
                                    :name "Icons Library"})
        file1   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        file2   (th/create-file* 3 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})]

    ;; Only file1 uses the library
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file1)
                 :library-file-id (:id library)})

    ;; Export both files without including libraries
    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file1) (:id file2)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Remove the source library and recreate a matching one
      (db/update! th/*system* :file
                  {:deleted-at (ct/now)}
                  {:id (:id library)})

      (let [library2 (th/create-file* 4 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)
                                         :is-shared true
                                         :name "Icons Library"})

            result   (-> th/*system*
                         (assoc ::bfc/project-id (:default-project-id profile))
                         (assoc ::bfc/profile-id (:id profile))
                         (assoc ::bfc/team-id (:default-team-id profile))
                         (assoc ::bfc/input output)
                         (v3/import-files!))]

        ;; The library should be auto-linked for the file that used it
        (let [resolution (:resolution result)
              ;; Find the file that has auto-linked libraries
              file-with-done (d/seek #(seq (:done %)) (vals resolution))]
          (t/is (some? file-with-done))
          ;; Should have name
          (t/is (some? (:name file-with-done)))
          (t/is (= 1 (count (:done file-with-done))))
          (t/is (= (:id library2) (:linked-to (first (:done file-with-done)))))

          ;; But only one file-library-rel should exist (for file1)
          (let [rels (db/query th/*system* :file-library-rel
                               {:library-file-id (:id library2)})]
            (t/is (= 1 (count rels)))))))))

;; =============================================================================
;; COMPREHENSIVE LINK-LATER TESTS
;; =============================================================================

(defn- import-sample-file
  "Import the file-with-library.penpot sample file and return
  {:profile :file :library :team}. The sample contains a library and
  a file that uses it."
  ([]
   (import-sample-file th/*system*))
  ([system]
   (let [profile (th/create-profile* system 1 {})
         input (th/tempfile "backend_tests/test_files/file-with-library.penpot")
         result (-> system
                    (assoc ::bfc/project-id (:default-project-id profile))
                    (assoc ::bfc/profile-id (:id profile))
                    (assoc ::bfc/team-id (:default-team-id profile))
                    (assoc ::bfc/input input)
                    (v3/import-files!))
         file-ids (:file-ids result)
         ;; Find the file-library-rel to identify which id is the file
         ;; and which is the library. Relation: file-id -> library-file-id.
         rels (keep #(when-let [r (db/query system :file-library-rel
                                            {:file-id %})]
                       (first r))
                    file-ids)
         rel (first rels)
         file-id (:file-id rel)
         library-id (:library-file-id rel)]
     {:profile profile
      :file-id file-id
      :library-id library-id
      :all-file-ids (set file-ids)
      :team-id (:default-team-id profile)})))

(defn- create-named-library
  "Create a shared library with the given name in the given team."
  ([team-id name]
   (create-named-library th/*system* 1 team-id name))
  ([system i team-id name]
   (let [profile (th/create-profile* system i {})
         project (th/create-project* system i {:profile-id (:id profile)
                                               :team-id team-id})]
     (th/create-file* system i {:profile-id (:id profile)
                                :project-id (:id project)
                                :is-shared true
                                :name name}))))

(defn- get-file-shapes
  "Get all shapes from a file's data."
  [file-data]
  (let [pages (vals (:pages-index file-data))]
    (mapcat vals (map :objects pages))))

;; -----------------------------------------------------------------------------
;; Category 1: Same-Team Round-Trip
;; -----------------------------------------------------------------------------

(t/deftest link-later-same-team-round-trip
  (let [{:keys [profile file-id team-id]} (import-sample-file)
        _ (t/is (some? file-id))
        output (tmp/tempfile :suffix ".zip")]
    ;; Export file with link-later
    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{file-id})
         (assoc ::bfc/export-type :link-later)
         (assoc ::bfc/output (io/output-stream output))))

    ;; Verify manifest has external-libraries
    (let [manifest (v3/get-manifest th/*system* output)
          ext-libs (:external-libraries manifest)]
      (t/is (some? ext-libs))
      (t/is (pos? (count ext-libs))))

    ;; Re-import in same team
    (let [result (-> th/*system*
                     (assoc ::bfc/project-id (:default-project-id profile))
                     (assoc ::bfc/profile-id (:id profile))
                     (assoc ::bfc/team-id team-id)
                     (assoc ::bfc/input output)
                     (v3/import-files!))
          resolution (:resolution result)
          new-file-id (first (:file-ids result))
          file-res (get resolution new-file-id)]

      ;; Should have auto-linked library
      (t/is (some? file-res))
      (t/is (some? (:name file-res)))
      (t/is (= 1 (count (:done file-res))))
      (t/is (= [] (:pending file-res)))

      ;; Verify file-library-rel was created
      (let [rels (db/query th/*system* :file-library-rel {:file-id new-file-id})]
        (t/is (pos? (count rels)))))))

(t/deftest link-later-preserves-internal-and-external-relations
  (let [profile                 (th/create-profile* 1)
        {:keys [file library]}  (prepare-file-with-tokens-lib profile)
        external                (th/create-file* 3 {:profile-id (:id profile)
                                                    :project-id (:default-project-id profile)
                                                    :is-shared true
                                                    :name "External Library"})
        output                  (tmp/tempfile :suffix ".zip")]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id external)})
    (v3/export-files!
     (assoc th/*system*
            ::bfc/file-ids #{(:id file) (:id library)}
            ::bfc/export-type :link-later
            ::bfc/output (io/output-stream output)))
    (let [manifest (v3/get-manifest th/*system* output)]
      (t/is (= #{[(:id file) (:id library)]} (set (:relations manifest))))
      (t/is (= #{(:id external)} (set (map :id (:external-libraries manifest)))))
      (t/is (= [(:id file)] (:used-by (first (:external-libraries manifest))))))
    (let [result   (v3/import-files!
                    (assoc th/*system*
                           ::bfc/project-id (:default-project-id profile)
                           ::bfc/team-id (:default-team-id profile)
                           ::bfc/profile-id (:id profile)
                           ::bfc/input output))
          files    (into {} (map (fn [id]
                                   (let [f (bfc/get-file th/*system* id)]
                                     [(:name f) f])))
                         (:file-ids result))
          file'    (get files (:name file))
          library' (get files (:name library))
          internal {:file-id (:id file') :library-file-id (:id library')}
          external-edge {:file-id (:id file') :library-file-id (:id external)}
          status   (cfo/get-tokens-status (:data file'))
          tokens   (cfo/get-tokens-lib (:data library'))]
      (t/is (= 2 (count files)))
      (t/is (not= (:id library) (:id library')))
      (t/is (= (:id library') (cfo/get-tokens-source (:data file'))))
      (t/is (= {:active-themes #{"/test-theme"} :active-sets #{"test-token-set"}}
               (cfo/ids->names status tokens)))
      (t/is (some? (th/db-get :file-library-rel internal)))
      (t/is (some? (th/db-get :file-library-sync internal)))
      (t/is (some? (th/db-get :file-library-rel external-edge)))
      (t/is (some? (th/db-get :file-library-sync external-edge)))
      (t/is (= #{(:id external)}
               (set (map :linked-to (get-in result [:resolution (:id file') :done]))))))))

(t/deftest link-later-same-team-idempotent
  (let [{:keys [profile file-id team-id]} (import-sample-file)
        output (tmp/tempfile :suffix ".zip")]
    ;; Export file with link-later
    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{file-id})
         (assoc ::bfc/export-type :link-later)
         (assoc ::bfc/output (io/output-stream output))))

    ;; First import
    (let [result1 (-> th/*system*
                      (assoc ::bfc/project-id (:default-project-id profile))
                      (assoc ::bfc/profile-id (:id profile))
                      (assoc ::bfc/team-id team-id)
                      (assoc ::bfc/input output)
                      (v3/import-files!))]
      (t/is (= 1 (count (:file-ids result1)))))

    ;; Second import (should succeed)
    (let [result2 (-> th/*system*
                      (assoc ::bfc/project-id (:default-project-id profile))
                      (assoc ::bfc/profile-id (:id profile))
                      (assoc ::bfc/team-id team-id)
                      (assoc ::bfc/input output)
                      (v3/import-files!))]
      (t/is (= 1 (count (:file-ids result2))))
      (let [resolution (:resolution result2)
            new-file-id (first (:file-ids result2))
            file-res (get resolution new-file-id)]
        (t/is (some? file-res))
        (t/is (= 1 (count (:done file-res))))))))

(t/deftest import-rejects-an-in-place-import
  ;; The in-place import was removed: it never carried the previous storage
  ;; pointer, so it could leave the replaced object unreclaimed. A caller that
  ;; still sets `::bfc/file-id` fails instead of importing as new files.
  (let [{:keys [profile file-id team-id]} (import-sample-file)
        output (tmp/tempfile :suffix ".zip")
        cause  (try
                 (-> th/*system*
                     (assoc ::bfc/project-id (:default-project-id profile))
                     (assoc ::bfc/profile-id (:id profile))
                     (assoc ::bfc/team-id team-id)
                     (assoc ::bfc/file-id file-id)
                     (assoc ::bfc/input output)
                     (v3/import-files!))
                 nil
                 (catch clojure.lang.ExceptionInfo cause cause))]
    (t/is (= :not-supported (:code (ex-data cause))))))

;; -----------------------------------------------------------------------------
;; Category 2: Cross-Team Migration
;; -----------------------------------------------------------------------------

(t/deftest link-later-cross-team-library-pre-exists
  (let [{:keys [profile file-id team-id]} (import-sample-file)
        ;; Create a second team with a library named "LIbrary"
        team2 (th/create-team* 2 {:profile-id (:id profile)})
        library2 (create-named-library th/*system* 10 (:id team2) "LIbrary")
        output (tmp/tempfile :suffix ".zip")]

    ;; Export file with link-later from team 1
    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{file-id})
         (assoc ::bfc/export-type :link-later)
         (assoc ::bfc/output (io/output-stream output))))

    ;; Import in team 2 (where library with same name exists)
    (let [result (-> th/*system*
                     (assoc ::bfc/project-id (:default-project-id team2))
                     (assoc ::bfc/profile-id (:id profile))
                     (assoc ::bfc/team-id (:id team2))
                     (assoc ::bfc/input output)
                     (v3/import-files!))
          resolution (:resolution result)
          new-file-id (first (:file-ids result))
          file-res (get resolution new-file-id)]

      ;; Should auto-link to library2
      (t/is (some? file-res))
      (t/is (= 1 (count (:done file-res))))
      (t/is (= (:id library2) (:linked-to (first (:done file-res)))))

      ;; Verify file-library-rel was created
      (let [rels (db/query th/*system* :file-library-rel
                           {:library-file-id (:id library2)})]
        (t/is (= 1 (count rels)))))))

(t/deftest link-later-cross-team-no-library
  (let [{:keys [profile file-id]} (import-sample-file)
        team2 (th/create-team* 2 {:profile-id (:id profile)})
        output (tmp/tempfile :suffix ".zip")]

    ;; Export file with link-later
    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{file-id})
         (assoc ::bfc/export-type :link-later)
         (assoc ::bfc/output (io/output-stream output))))

    ;; Import in team 2 (no library exists)
    (let [result (-> th/*system*
                     (assoc ::bfc/project-id (:default-project-id team2))
                     (assoc ::bfc/profile-id (:id profile))
                     (assoc ::bfc/team-id (:id team2))
                     (assoc ::bfc/input output)
                     (v3/import-files!))
          resolution (:resolution result)]

      ;; No linking should happen
      (t/is (= {} resolution)))))

(t/deftest link-later-cross-team-different-library-name
  (let [{:keys [profile file-id]} (import-sample-file)
        team2 (th/create-team* 2 {:profile-id (:id profile)})
        library2 (create-named-library th/*system* 10 (:id team2) "Buttons Library")
        output (tmp/tempfile :suffix ".zip")]

    ;; Export file with link-later
    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{file-id})
         (assoc ::bfc/export-type :link-later)
         (assoc ::bfc/output (io/output-stream output))))

    ;; Import in team 2 (library with different name)
    (let [result (-> th/*system*
                     (assoc ::bfc/project-id (:default-project-id team2))
                     (assoc ::bfc/profile-id (:id profile))
                     (assoc ::bfc/team-id (:id team2))
                     (assoc ::bfc/input output)
                     (v3/import-files!))
          resolution (:resolution result)]

      ;; No linking (slug mismatch)
      (t/is (= {} resolution)))))

(t/deftest link-later-cross-team-library-not-shared
  (let [{:keys [profile file-id]} (import-sample-file)
        team2 (th/create-team* 2 {:profile-id (:id profile)})
        ;; Create a private (non-shared) library
        _ (let [priv-project (th/create-project* th/*system* 20 {:profile-id (:id profile)
                                                                 :team-id (:id team2)})
                priv-lib (th/create-file* th/*system* 21 {:profile-id (:id profile)
                                                          :project-id (:id priv-project)
                                                          :is-shared false
                                                          :name "LIbrary"})])
        output (tmp/tempfile :suffix ".zip")]

    ;; Export file with link-later
    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{file-id})
         (assoc ::bfc/export-type :link-later)
         (assoc ::bfc/output (io/output-stream output))))

    ;; Import in team 2 (library exists but not shared)
    (let [result (-> th/*system*
                     (assoc ::bfc/project-id (:default-project-id team2))
                     (assoc ::bfc/profile-id (:id profile))
                     (assoc ::bfc/team-id (:id team2))
                     (assoc ::bfc/input output)
                     (v3/import-files!))
          resolution (:resolution result)]

      ;; No linking (library not shared)
      (t/is (= {} resolution)))))

(t/deftest link-later-cross-team-library-deleted
  (let [{:keys [profile file-id]} (import-sample-file)
        team2 (th/create-team* 2 {:profile-id (:id profile)})
        library2 (create-named-library th/*system* 10 (:id team2) "LIbrary")
        output (tmp/tempfile :suffix ".zip")]

    ;; Export file with link-later
    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{file-id})
         (assoc ::bfc/export-type :link-later)
         (assoc ::bfc/output (io/output-stream output))))

    ;; Delete the library in team 2
    (db/update! th/*system* :file
                {:deleted-at (ct/now)}
                {:id (:id library2)})

    ;; Import in team 2 (library deleted)
    (let [result (-> th/*system*
                     (assoc ::bfc/project-id (:default-project-id team2))
                     (assoc ::bfc/profile-id (:id profile))
                     (assoc ::bfc/team-id (:id team2))
                     (assoc ::bfc/input output)
                     (v3/import-files!))
          resolution (:resolution result)]

      ;; No linking (library deleted)
      (t/is (= {} resolution)))))

;; -----------------------------------------------------------------------------
;; Category 3: Multiple Libraries
;; -----------------------------------------------------------------------------

(t/deftest link-later-multiple-libraries-both-match
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        ;; Create two libraries
        lib1 (th/create-file* 1 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared true
                                 :name "Icons Library"})
        lib2 (th/create-file* 2 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared true
                                 :name "Colors Library"})
        ;; Create file linked to both
        file (th/create-file* 3 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared false})]

    ;; Link file to both libraries
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id lib1)})
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id lib2)})

    ;; Export with link-later
    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Delete original libraries
      (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id lib1)})
      (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id lib2)})

      ;; Create new libraries with same names
      (let [lib1b (th/create-file* 10 {:profile-id (:id profile)
                                       :project-id (:default-project-id profile)
                                       :is-shared true
                                       :name "Icons Library"})
            lib2b (th/create-file* 11 {:profile-id (:id profile)
                                       :project-id (:default-project-id profile)
                                       :is-shared true
                                       :name "Colors Library"})

            result (-> th/*system*
                       (assoc ::bfc/project-id (:default-project-id profile))
                       (assoc ::bfc/profile-id (:id profile))
                       (assoc ::bfc/team-id team-id)
                       (assoc ::bfc/input output)
                       (v3/import-files!))
            resolution (:resolution result)
            new-file-id (first (:file-ids result))
            file-res (get resolution new-file-id)]

        ;; Both libraries should be auto-linked
        (t/is (some? file-res))
        (t/is (= 2 (count (:done file-res))))
        (t/is (= [] (:pending file-res)))

        ;; Verify both linked-to ids
        (let [linked-ids (set (map :linked-to (:done file-res)))]
          (t/is (contains? linked-ids (:id lib1b)))
          (t/is (contains? linked-ids (:id lib2b))))))))

(t/deftest link-later-multiple-libraries-one-matches
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        lib1 (th/create-file* 1 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared true
                                 :name "Icons Library"})
        lib2 (th/create-file* 2 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared true
                                 :name "Colors Library"})
        file (th/create-file* 3 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared false})]

    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id lib1)})
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id lib2)})

    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Delete both libraries
      (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id lib1)})
      (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id lib2)})

      ;; Only recreate Icons (not Colors)
      (let [lib1b (th/create-file* 10 {:profile-id (:id profile)
                                       :project-id (:default-project-id profile)
                                       :is-shared true
                                       :name "Icons Library"})

            result (-> th/*system*
                       (assoc ::bfc/project-id (:default-project-id profile))
                       (assoc ::bfc/profile-id (:id profile))
                       (assoc ::bfc/team-id team-id)
                       (assoc ::bfc/input output)
                       (v3/import-files!))
            resolution (:resolution result)
            new-file-id (first (:file-ids result))
            file-res (get resolution new-file-id)]

        ;; Only Icons should be auto-linked
        (t/is (some? file-res))
        (t/is (= 1 (count (:done file-res))))
        (t/is (= (:id lib1b) (:linked-to (first (:done file-res)))))))))

(t/deftest link-later-multiple-libraries-both-multi-match
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        lib1 (th/create-file* 1 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared true
                                 :name "Icons Library"})
        lib2 (th/create-file* 2 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared true
                                 :name "Colors Library"})
        file (th/create-file* 3 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared false})]

    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id lib1)})
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id lib2)})

    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Delete original libraries
      (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id lib1)})
      (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id lib2)})

      ;; Create TWO of each library (multi-match)
      (let [_ (th/create-file* 10 {:profile-id (:id profile)
                                   :project-id (:default-project-id profile)
                                   :is-shared true
                                   :name "Icons Library"})
            _ (th/create-file* 11 {:profile-id (:id profile)
                                   :project-id (:default-project-id profile)
                                   :is-shared true
                                   :name "Icons Library"})
            _ (th/create-file* 12 {:profile-id (:id profile)
                                   :project-id (:default-project-id profile)
                                   :is-shared true
                                   :name "Colors Library"})
            _ (th/create-file* 13 {:profile-id (:id profile)
                                   :project-id (:default-project-id profile)
                                   :is-shared true
                                   :name "Colors Library"})

            result (-> th/*system*
                       (assoc ::bfc/project-id (:default-project-id profile))
                       (assoc ::bfc/profile-id (:id profile))
                       (assoc ::bfc/team-id team-id)
                       (assoc ::bfc/input output)
                       (v3/import-files!))
            resolution (:resolution result)
            new-file-id (first (:file-ids result))
            file-res (get resolution new-file-id)]

        ;; Both libraries should be pending (multi-match)
        (t/is (some? file-res))
        (t/is (= [] (:done file-res)))
        (t/is (= 2 (count (:pending file-res))))

        ;; Each pending should have 2 candidates
        (doseq [pending-entry (:pending file-res)]
          (t/is (= 2 (count (:candidates pending-entry)))))))))

(t/deftest link-later-multiple-libraries-mixed-single-and-multi
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        lib1 (th/create-file* 1 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared true
                                 :name "Icons Library"})
        lib2 (th/create-file* 2 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared true
                                 :name "Colors Library"})
        file (th/create-file* 3 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared false})]

    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id lib1)})
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id lib2)})

    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Delete original libraries
      (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id lib1)})
      (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id lib2)})

      ;; Create ONE Icons (single match) and TWO Colors (multi-match)
      (let [lib1b (th/create-file* 10 {:profile-id (:id profile)
                                       :project-id (:default-project-id profile)
                                       :is-shared true
                                       :name "Icons Library"})
            _ (th/create-file* 11 {:profile-id (:id profile)
                                   :project-id (:default-project-id profile)
                                   :is-shared true
                                   :name "Colors Library"})
            _ (th/create-file* 12 {:profile-id (:id profile)
                                   :project-id (:default-project-id profile)
                                   :is-shared true
                                   :name "Colors Library"})

            result (-> th/*system*
                       (assoc ::bfc/project-id (:default-project-id profile))
                       (assoc ::bfc/profile-id (:id profile))
                       (assoc ::bfc/team-id team-id)
                       (assoc ::bfc/input output)
                       (v3/import-files!))
            resolution (:resolution result)
            new-file-id (first (:file-ids result))
            file-res (get resolution new-file-id)]

        ;; Icons done, Colors pending
        (t/is (some? file-res))
        (t/is (= 1 (count (:done file-res))))
        (t/is (= (:id lib1b) (:linked-to (first (:done file-res)))))
        (t/is (= 1 (count (:pending file-res))))
        (t/is (= 2 (count (:candidates (first (:pending file-res))))))))))

;; -----------------------------------------------------------------------------
;; Category 4: Multiple Files
;; -----------------------------------------------------------------------------

(t/deftest link-later-multiple-files-same-library
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        lib (th/create-file* 1 {:profile-id (:id profile)
                                :project-id (:default-project-id profile)
                                :is-shared true
                                :name "Icons Library"})
        file1 (th/create-file* 2 {:profile-id (:id profile)
                                  :project-id (:default-project-id profile)
                                  :is-shared false})
        file2 (th/create-file* 3 {:profile-id (:id profile)
                                  :project-id (:default-project-id profile)
                                  :is-shared false})]

    ;; Both files use the library
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file1) :library-file-id (:id lib)})
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file2) :library-file-id (:id lib)})

    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file1) (:id file2)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Delete original library and recreate
      (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id lib)})
      (let [lib-b (th/create-file* 10 {:profile-id (:id profile)
                                       :project-id (:default-project-id profile)
                                       :is-shared true
                                       :name "Icons Library"})

            result (-> th/*system*
                       (assoc ::bfc/project-id (:default-project-id profile))
                       (assoc ::bfc/profile-id (:id profile))
                       (assoc ::bfc/team-id team-id)
                       (assoc ::bfc/input output)
                       (v3/import-files!))
            resolution (:resolution result)]

        ;; Both files should have auto-linked
        (t/is (= 2 (count (keys resolution))))
        (doseq [[file-id file-res] resolution]
          (t/is (= 1 (count (:done file-res))))
          (t/is (= (:id lib-b) (:linked-to (first (:done file-res))))))))))

(t/deftest link-later-multiple-files-only-one-uses-library
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        lib (th/create-file* 1 {:profile-id (:id profile)
                                :project-id (:default-project-id profile)
                                :is-shared true
                                :name "Icons Library"})
        file1 (th/create-file* 2 {:profile-id (:id profile)
                                  :project-id (:default-project-id profile)
                                  :is-shared false})
        file2 (th/create-file* 3 {:profile-id (:id profile)
                                  :project-id (:default-project-id profile)
                                  :is-shared false})]

    ;; Only file1 uses the library
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file1) :library-file-id (:id lib)})

    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file1) (:id file2)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Delete original library and recreate
      (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id lib)})
      (let [lib-b (th/create-file* 10 {:profile-id (:id profile)
                                       :project-id (:default-project-id profile)
                                       :is-shared true
                                       :name "Icons Library"})

            result (-> th/*system*
                       (assoc ::bfc/project-id (:default-project-id profile))
                       (assoc ::bfc/profile-id (:id profile))
                       (assoc ::bfc/team-id team-id)
                       (assoc ::bfc/input output)
                       (v3/import-files!))
            resolution (:resolution result)]

        ;; Only file1 should have auto-linked
        (let [files-with-done (filter #(seq (:done (val %))) resolution)]
          (t/is (= 1 (count files-with-done)))
          (let [[file-id file-res] (first files-with-done)]
            (t/is (= (:id lib-b) (:linked-to (first (:done file-res)))))))))))

(t/deftest link-later-multiple-files-different-libraries
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        lib-icons (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)
                                      :is-shared true
                                      :name "Icons Library"})
        lib-colors (th/create-file* 2 {:profile-id (:id profile)
                                       :project-id (:default-project-id profile)
                                       :is-shared true
                                       :name "Colors Library"})
        file1 (th/create-file* 3 {:profile-id (:id profile)
                                  :project-id (:default-project-id profile)
                                  :is-shared false})
        file2 (th/create-file* 4 {:profile-id (:id profile)
                                  :project-id (:default-project-id profile)
                                  :is-shared false})]

    ;; file1 uses Icons, file2 uses Colors
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file1) :library-file-id (:id lib-icons)})
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file2) :library-file-id (:id lib-colors)})

    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file1) (:id file2)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Delete original libraries and recreate
      (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id lib-icons)})
      (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id lib-colors)})
      (let [lib-icons-b (th/create-file* 10 {:profile-id (:id profile)
                                             :project-id (:default-project-id profile)
                                             :is-shared true
                                             :name "Icons Library"})
            lib-colors-b (th/create-file* 11 {:profile-id (:id profile)
                                              :project-id (:default-project-id profile)
                                              :is-shared true
                                              :name "Colors Library"})

            result (-> th/*system*
                       (assoc ::bfc/project-id (:default-project-id profile))
                       (assoc ::bfc/profile-id (:id profile))
                       (assoc ::bfc/team-id team-id)
                       (assoc ::bfc/input output)
                       (v3/import-files!))
            resolution (:resolution result)]

        ;; Each file should have its respective library
        (t/is (= 2 (count (keys resolution))))
        (doseq [[file-id file-res] resolution]
          (t/is (= 1 (count (:done file-res))))
          (let [linked-id (:linked-to (first (:done file-res)))]
            (t/is (or (= linked-id (:id lib-icons-b))
                      (= linked-id (:id lib-colors-b))))))))))

;; -----------------------------------------------------------------------------
;; Category 5: Permission Scenarios
;; -----------------------------------------------------------------------------

(t/deftest link-later-permission-viewer-cannot-link
  (let [owner (th/create-profile* 1)
        team (th/create-team* 1 {:profile-id (:id owner)})
        viewer (th/create-profile* 2)
        _ (th/create-team-role* {:team-id (:id team)
                                 :profile-id (:id viewer)
                                 :role :viewer})
        project (th/create-project* 1 {:profile-id (:id owner)
                                       :team-id (:id team)})
        lib (th/create-file* 1 {:profile-id (:id owner)
                                :project-id (:id project)
                                :is-shared true
                                :name "Icons Library"})
        file (th/create-file* 2 {:profile-id (:id owner)
                                 :project-id (:id project)
                                 :is-shared false})]

    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id lib)})

    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Import as viewer (no edit permission on library)
      (let [result (-> th/*system*
                       (assoc ::bfc/project-id (:id project))
                       (assoc ::bfc/profile-id (:id viewer))
                       (assoc ::bfc/team-id (:id team))
                       (assoc ::bfc/input output)
                       (v3/import-files!))
            resolution (:resolution result)
            new-file-id (first (:file-ids result))
            file-res (get resolution new-file-id)]

        ;; No auto-link (viewer lacks edit permission)
        (t/is (or (nil? file-res)
                  (= [] (:done file-res))))))))

(t/deftest link-later-permission-editor-can-link
  (let [owner (th/create-profile* 1)
        team (th/create-team* 1 {:profile-id (:id owner)})
        editor (th/create-profile* 2)
        _ (th/create-team-role* {:team-id (:id team)
                                 :profile-id (:id editor)
                                 :role :editor})
        project (th/create-project* 1 {:profile-id (:id owner)
                                       :team-id (:id team)})
        lib (th/create-file* 1 {:profile-id (:id owner)
                                :project-id (:id project)
                                :is-shared true
                                :name "Icons Library"})
        file (th/create-file* 2 {:profile-id (:id owner)
                                 :project-id (:id project)
                                 :is-shared false})]

    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id lib)})

    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Import as editor (has edit permission)
      (let [result (-> th/*system*
                       (assoc ::bfc/project-id (:id project))
                       (assoc ::bfc/profile-id (:id editor))
                       (assoc ::bfc/team-id (:id team))
                       (assoc ::bfc/input output)
                       (v3/import-files!))
            resolution (:resolution result)
            new-file-id (first (:file-ids result))
            file-res (get resolution new-file-id)]

        ;; Auto-link should succeed
        (t/is (some? file-res))
        (t/is (= 1 (count (:done file-res))))))))

;; -----------------------------------------------------------------------------
;; Category 6: Edge Cases
;; -----------------------------------------------------------------------------

(t/deftest link-later-edge-special-chars-in-name
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        lib (th/create-file* 1 {:profile-id (:id profile)
                                :project-id (:default-project-id profile)
                                :is-shared true
                                :name "Icons & Buttons!"})
        file (th/create-file* 2 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared false})]

    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id lib)})

    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Verify slug in manifest
      (let [manifest (v3/get-manifest th/*system* output)
            ext-lib (first (:external-libraries manifest))]
        (t/is (= "icons-buttons" (:slug ext-lib)))))))

(t/deftest link-later-edge-empty-slug-library
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        ;; Library name that slugifies to empty
        lib (th/create-file* 1 {:profile-id (:id profile)
                                :project-id (:default-project-id profile)
                                :is-shared true
                                :name "---"})
        file (th/create-file* 2 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared false})]

    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id lib)})

    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Library with empty slug should be dropped from external-libraries
      (let [manifest (v3/get-manifest th/*system* output)
            ext-libs (:external-libraries manifest)]
        (t/is (or (nil? ext-libs)
                  (empty? ext-libs)))))))

(t/deftest link-later-edge-file-without-libraries
  (let [profile (th/create-profile* 1)
        file (th/create-file* 1 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared false})
        output (tmp/tempfile :suffix ".zip")]

    ;; Export file with no libraries
    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/export-type :link-later)
         (assoc ::bfc/output (io/output-stream output))))

    ;; Manifest should have no external-libraries
    (let [manifest (v3/get-manifest th/*system* output)]
      (t/is (nil? (:external-libraries manifest))))

    ;; Import should succeed with empty resolution
    (let [result (-> th/*system*
                     (assoc ::bfc/project-id (:default-project-id profile))
                     (assoc ::bfc/profile-id (:id profile))
                     (assoc ::bfc/team-id (:default-team-id profile))
                     (assoc ::bfc/input output)
                     (v3/import-files!))]
      (t/is (= {} (:resolution result))))))

(t/deftest link-later-edge-case-insensitive-match
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        lib (th/create-file* 1 {:profile-id (:id profile)
                                :project-id (:default-project-id profile)
                                :is-shared true
                                :name "ICONS Library"})
        file (th/create-file* 2 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared false})]

    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id lib)})

    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Delete original and create with different case
      (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id lib)})
      (let [lib-b (th/create-file* 10 {:profile-id (:id profile)
                                       :project-id (:default-project-id profile)
                                       :is-shared true
                                       :name "icons library"})

            result (-> th/*system*
                       (assoc ::bfc/project-id (:default-project-id profile))
                       (assoc ::bfc/profile-id (:id profile))
                       (assoc ::bfc/team-id team-id)
                       (assoc ::bfc/input output)
                       (v3/import-files!))
            resolution (:resolution result)
            new-file-id (first (:file-ids result))
            file-res (get resolution new-file-id)]

        ;; Should match (slug is lowercase)
        (t/is (some? file-res))
        (t/is (= 1 (count (:done file-res))))
        (t/is (= (:id lib-b) (:linked-to (first (:done file-res)))))))))

;; -----------------------------------------------------------------------------
;; Category 7: Reference Integrity
;; -----------------------------------------------------------------------------

(t/deftest link-later-reference-integrity-component-file-remapped
  (let [{:keys [profile file-id team-id file]} (import-sample-file)
        output (tmp/tempfile :suffix ".zip")]

    ;; Export file with link-later
    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{file-id})
         (assoc ::bfc/export-type :link-later)
         (assoc ::bfc/output (io/output-stream output))))

    ;; Re-import in same team
    (let [result (-> th/*system*
                     (assoc ::bfc/project-id (:default-project-id profile))
                     (assoc ::bfc/profile-id (:id profile))
                     (assoc ::bfc/team-id team-id)
                     (assoc ::bfc/input output)
                     (v3/import-files!))
          new-file-id (first (:file-ids result))
          resolution (:resolution result)
          file-res (get resolution new-file-id)]

      ;; Verify auto-link happened
      (t/is (= 1 (count (:done file-res))))
      (let [linked-lib-id (:linked-to (first (:done file-res)))]
        ;; Get the imported file's data
        (let [imported (:result (th/command! {::th/type :get-file
                                              ::rpc/profile-id (:id profile)
                                              :id new-file-id
                                              :components-v2 true}))
              shapes (get-file-shapes (:data imported))]
          ;; Check that component-file references point to the new library
          (doseq [shape shapes]
            (when (contains? shape :component-file)
              (t/is (= linked-lib-id (:component-file shape))
                    "component-file should reference the linked library"))))))))

(t/deftest link-later-reference-integrity-no-match-dangling-refs
  (let [{:keys [profile file-id]} (import-sample-file)
        team2 (th/create-team* 2 {:profile-id (:id profile)})
        output (tmp/tempfile :suffix ".zip")]

    ;; Export file with link-later
    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{file-id})
         (assoc ::bfc/export-type :link-later)
         (assoc ::bfc/output (io/output-stream output))))

    ;; Import in team 2 (no library exists)
    (let [result (-> th/*system*
                     (assoc ::bfc/project-id (:default-project-id team2))
                     (assoc ::bfc/profile-id (:id profile))
                     (assoc ::bfc/team-id (:id team2))
                     (assoc ::bfc/input output)
                     (v3/import-files!))
          new-file-id (first (:file-ids result))]

      ;; Get the original library id from the manifest
      (let [manifest (v3/get-manifest th/*system* output)
            original-lib-id (:id (first (:external-libraries manifest)))]
        ;; Get the imported file's data
        (let [imported (:result (th/command! {::th/type :get-file
                                              ::rpc/profile-id (:id profile)
                                              :id new-file-id
                                              :components-v2 true}))
              file-data (:data imported)
              pages (vals (:pages-index file-data))
              all-shapes (mapcat vals (map :objects pages))
              shapes-with-refs (filter #(contains? % :component-file) all-shapes)]
          ;; component-file refs should remain as original (dangling)
          (t/is (seq shapes-with-refs) "expected shapes with component-file refs")
          (doseq [shape shapes-with-refs]
            (t/is (= original-lib-id (:component-file shape))
                  "component-file should remain as original UUID when no match")))))))

;; -----------------------------------------------------------------------------
;; Category 8: Resolution Structure Verification
;; -----------------------------------------------------------------------------

(t/deftest link-later-resolution-structure-single-file-single-lib
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        lib (th/create-file* 1 {:profile-id (:id profile)
                                :project-id (:default-project-id profile)
                                :is-shared true
                                :name "Icons Library"})
        file (th/create-file* 2 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared false})]

    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id lib)})

    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Delete and recreate library
      (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id lib)})
      (let [lib-b (th/create-file* 10 {:profile-id (:id profile)
                                       :project-id (:default-project-id profile)
                                       :is-shared true
                                       :name "Icons Library"})

            result (-> th/*system*
                       (assoc ::bfc/project-id (:default-project-id profile))
                       (assoc ::bfc/profile-id (:id profile))
                       (assoc ::bfc/team-id team-id)
                       (assoc ::bfc/input output)
                       (v3/import-files!))
            resolution (:resolution result)
            new-file-id (first (:file-ids result))
            file-res (get resolution new-file-id)]

        ;; Verify exact structure
        (t/is (map? file-res))
        (t/is (= new-file-id (:id file-res)))
        (t/is (some? (:name file-res)))
        (t/is (vector? (:done file-res)))
        (t/is (vector? (:pending file-res)))
        (t/is (= 1 (count (:done file-res))))

        ;; Verify done entry structure
        (let [done-entry (first (:done file-res))]
          (t/is (contains? done-entry :id))
          (t/is (contains? done-entry :name))
          (t/is (contains? done-entry :linked-to))
          (t/is (= (:id lib) (:id done-entry)))
          (t/is (= "Icons Library" (:name done-entry)))
          (t/is (= (:id lib-b) (:linked-to done-entry))))))))

(t/deftest link-later-resolution-structure-multi-match
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        lib (th/create-file* 1 {:profile-id (:id profile)
                                :project-id (:default-project-id profile)
                                :is-shared true
                                :name "Icons Library"})
        file (th/create-file* 2 {:profile-id (:id profile)
                                 :project-id (:default-project-id profile)
                                 :is-shared false})]

    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id lib)})

    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :link-later)
           (assoc ::bfc/output (io/output-stream output))))

      ;; Delete and create two libraries with same name
      (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id lib)})
      (let [_ (th/create-file* 10 {:profile-id (:id profile)
                                   :project-id (:default-project-id profile)
                                   :is-shared true
                                   :name "Icons Library"})
            _ (th/create-file* 11 {:profile-id (:id profile)
                                   :project-id (:default-project-id profile)
                                   :is-shared true
                                   :name "Icons Library"})

            result (-> th/*system*
                       (assoc ::bfc/project-id (:default-project-id profile))
                       (assoc ::bfc/profile-id (:id profile))
                       (assoc ::bfc/team-id team-id)
                       (assoc ::bfc/input output)
                       (v3/import-files!))
            resolution (:resolution result)
            new-file-id (first (:file-ids result))
            file-res (get resolution new-file-id)]

        ;; Verify pending structure
        (t/is (= [] (:done file-res)))
        (t/is (= 1 (count (:pending file-res))))

        (let [pending-entry (first (:pending file-res))]
          (t/is (contains? pending-entry :id))
          (t/is (contains? pending-entry :name))
          (t/is (contains? pending-entry :candidates))
          (t/is (= (:id lib) (:id pending-entry)))
          (t/is (= "Icons Library" (:name pending-entry)))
          (t/is (= 2 (count (:candidates pending-entry))))

          ;; Verify candidate structure
          (doseq [candidate (:candidates pending-entry)]
            (t/is (contains? candidate :id))
            (t/is (contains? candidate :name))
            (t/is (contains? candidate :project-id))
            (t/is (contains? candidate :project-name))))))))

;; -----------------------------------------------------------------------------
;; Code Review Regression Tests: Reference Integrity Bug Fix
;; -----------------------------------------------------------------------------

(t/deftest link-later-multi-match-leaves-refs-dangling
  (let [{:keys [profile file-id team-id library-id]} (import-sample-file)
        output (tmp/tempfile :suffix ".zip")]

    ;; Create a SECOND library with the same name in the same team
    (create-named-library th/*system* 2 team-id "LIbrary")

    ;; Export file with link-later
    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{file-id})
         (assoc ::bfc/export-type :link-later)
         (assoc ::bfc/output (io/output-stream output))))

    ;; Re-import in same team
    (let [result (-> th/*system*
                     (assoc ::bfc/project-id (:default-project-id profile))
                     (assoc ::bfc/profile-id (:id profile))
                     (assoc ::bfc/team-id team-id)
                     (assoc ::bfc/input output)
                     (v3/import-files!))
          new-file-id (first (:file-ids result))
          resolution (:resolution result)
          file-res (get resolution new-file-id)]

      ;; Multi-match should produce pending candidates, not auto-link
      (t/is (seq (:pending file-res))
            "multi-match should produce pending candidates")
      (t/is (= [] (:done file-res))
            "multi-match should NOT auto-link")

      ;; Refs must remain as original UUID (dangling), NOT remapped to any
      ;; of the candidate libraries
      (let [manifest (v3/get-manifest th/*system* output)
            original-lib-id (:id (first (:external-libraries manifest)))
            imported (:result (th/command! {::th/type :get-file
                                            ::rpc/profile-id (:id profile)
                                            :id new-file-id
                                            :components-v2 true}))
            file-data (:data imported)
            pages (vals (:pages-index file-data))
            all-shapes (mapcat vals (map :objects pages))
            shapes-with-refs (filter #(contains? % :component-file) all-shapes)]
        (t/is (seq shapes-with-refs) "expected shapes with component-file refs")
        ;; The key assertion: refs should NOT be remapped to any candidate
        ;; (they should remain as the original UUID from the manifest)
        (let [slug (-> manifest :external-libraries first :slug)
              matching (into #{} (map :id (bfc/find-shared-files-by-slug th/*system* team-id slug)))
              candidate-ids (disj matching original-lib-id)]
          (doseq [shape shapes-with-refs]
            (t/is (not (contains? candidate-ids (:component-file shape)))
                  "component-file must NOT be remapped to any candidate library")
            (t/is (= original-lib-id (:component-file shape))
                  "component-file must remain as original UUID on multi-match")))))))

(t/deftest link-later-no-edit-permission-leaves-refs-dangling
  (let [{:keys [profile file-id team-id library-id]} (import-sample-file)
        output (tmp/tempfile :suffix ".zip")]

    ;; Export file with link-later
    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{file-id})
         (assoc ::bfc/export-type :link-later)
         (assoc ::bfc/output (io/output-stream output))))

    ;; Create a viewer profile (no edit permission on the library)
    (let [viewer (th/create-profile* th/*system* 2 {})
          _ (th/create-team-role* {:team-id team-id
                                   :profile-id (:id viewer)
                                   :role :viewer})]

      ;; Import as viewer
      (let [result (-> th/*system*
                       (assoc ::bfc/project-id (:default-project-id profile))
                       (assoc ::bfc/profile-id (:id viewer))
                       (assoc ::bfc/team-id team-id)
                       (assoc ::bfc/input output)
                       (v3/import-files!))
            new-file-id (first (:file-ids result))
            resolution (:resolution result)
            file-res (get resolution new-file-id)]

        ;; Viewer lacks edit permission, so no auto-link
        (t/is (or (nil? file-res)
                  (= [] (:done file-res)))
              "viewer should NOT auto-link")

        ;; Refs must remain as original UUID (dangling)
        (let [manifest (v3/get-manifest th/*system* output)
              original-lib-id (:id (first (:external-libraries manifest)))
              imported (:result (th/command! {::th/type :get-file
                                              ::rpc/profile-id (:id viewer)
                                              :id new-file-id
                                              :components-v2 true}))
              file-data (:data imported)
              pages (vals (:pages-index file-data))
              all-shapes (mapcat vals (map :objects pages))
              shapes-with-refs (filter #(contains? % :component-file) all-shapes)]
          (t/is (seq shapes-with-refs) "expected shapes with component-file refs")
          (doseq [shape shapes-with-refs]
            (t/is (= original-lib-id (:component-file shape))
                  "component-file must remain as original UUID when viewer has no edit permission")))))))

(t/deftest export-type-takes-precedence-over-legacy-boolean
  (let [{:keys [file-id]} (import-sample-file)
        output (tmp/tempfile :suffix ".zip")]

    ;; Call export with BOTH type=:link-later AND include-libraries=true
    ;; type should win
    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{file-id})
         (assoc ::bfc/export-type :link-later)
         (assoc ::bfc/include-libraries true)
         (assoc ::bfc/output (io/output-stream output))))

    ;; Verify manifest has external-libraries (only produced by link-later)
    (let [manifest (v3/get-manifest th/*system* output)
          ext-libs (:external-libraries manifest)]
      (t/is (some? ext-libs)
            "type :link-later should produce external-libraries even with include-libraries=true")
      (t/is (pos? (count ext-libs))))))

(t/deftest import-rejects-too-many-zip-entries
  ;; import must reject ZIP files exceeding max-zip-entries (default-max-zip-entries)
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        output  (tmp/tempfile :suffix ".zip")]

    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/export-type :detach-libraries)
         (assoc ::bfc/output (io/output-stream output))))

    ;; Import with max-zip-entries=1 — the exported ZIP has more entries
    (let [cfg (-> th/*system*
                  (assoc ::bfc/project-id (:default-project-id profile))
                  (assoc ::bfc/profile-id (:id profile))
                  (assoc ::bfc/team-id (:default-team-id profile))
                  (assoc ::bfc/input output)
                  (assoc ::bfc/import-max-zip-entries 1))
          out (try
                (v3/import-files! cfg)
                :no-error
                (catch Throwable e
                  (let [d (or (ex-data e) (some-> (ex-cause e) ex-data))]
                    d)))]
      (t/is (= :validation (:type out)))
      (t/is (= :too-many-zip-entries (:code out))))))

(defn- prepare-file-with-media
  "Creates a file with a media object backed by a real storage object,
  so that v3 export produces objects/ entries."
  [profile]
  (let [storage (-> (:app.storage/storage th/*system*)
                    (stt/configure-storage-backend))

        sobject (sto/put-object! storage {::sto/content (sto/content "<svg xmlns=\"http://www.w3.org/2000/svg\"/>")
                                          :content-type "image/svg+xml"
                                          :bucket "file-media-object"})

        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})

        mobj    (th/create-file-media-object* {:file-id (:id file)
                                               :is-local true
                                               :media-id (:id sobject)})]
    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :add-media
       :object mobj}])

    (dissoc file :data)))

(t/deftest import-rejects-oversized-object
  ;; import must reject storage objects exceeding default-max-binary-entry-size
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-media profile)
        output  (tmp/tempfile :suffix ".zip")]

    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/export-type :detach-libraries)
         (assoc ::bfc/output (io/output-stream output))))

    ;; Import with max-binary-entry-size=1 — the media object will exceed this
    (let [cfg (-> th/*system*
                  (assoc ::bfc/project-id (:default-project-id profile))
                  (assoc ::bfc/profile-id (:id profile))
                  (assoc ::bfc/team-id (:default-team-id profile))
                  (assoc ::bfc/input output)
                  (assoc ::bfc/import-max-binary-entry-size 1))
          out (try
                (v3/import-files! cfg)
                :no-error
                (catch Throwable e
                  (let [d (or (ex-data e) (some-> (ex-cause e) ex-data))]
                    d)))]
      (t/is (= :validation (:type out)))
      (t/is (= :binfile-binary-entry-too-large (:code out))))))

;; --- GHSA-qcw7-v626-g6cf: decompression-bomb guards on JSON/text entries

(def ^:private bomb-entry-size
  "Decompressed size of the test bomb entries. Over the 20 MiB default
  per-entry limit, small enough to stay fast and lean under the guard."
  (* 1024 1024 25))

(defn- write-bomb-entry!
  "Writes a zip entry whose content is a single JSON string of `size` bytes
  made of a repeated char. Streams in chunks, so neither the writer nor the
  (guarded) reader ever needs to hold the full payload in memory. Compresses
  ~1:1000, like the reported exploit."
  [^ZipOutputStream zos ^String entry-name ^long size]
  (.putNextEntry zos (ZipEntry. entry-name))
  (let [w     (OutputStreamWriter. zos "UTF-8")
        chunk (apply str (repeat 8192 \A))]
    (.write w "\"")
    (loop [remaining size]
      (when (pos? remaining)
        (let [n (min remaining (count chunk))]
          (.write ^Writer w ^String chunk (int 0) (int n))
          (recur (- remaining n)))))
    (.write w "\"")
    (.flush w))
  (.closeEntry zos))

(defn- replace-zip-entry!
  "Copies the zip at `src-path` to `dst-path`, replacing the entry
  `entry-name` with a bomb entry of `bomb-size` decompressed bytes."
  [src-path dst-path entry-name bomb-size]
  (with-open [zin (ZipFile. (fs/file src-path))
              out (io/output-stream dst-path)
              zos (ZipOutputStream. out)]
    (.setLevel zos Deflater/BEST_COMPRESSION)
    (doseq [entry (iterator-seq (.entries zin))]
      (let [entry-name' (.getName ^ZipEntry entry)]
        (if (= entry-name' entry-name)
          (write-bomb-entry! zos entry-name bomb-size)
          (do
            (.putNextEntry zos (ZipEntry. entry-name'))
            (with-open [in (.getInputStream zin entry)]
              (io/copy in zos))
            (.closeEntry zos)))))))

(defn- try-import-files!
  "Runs v3/import-files! and returns the ex-data of the raised error,
  or :no-error when the import unexpectedly succeeds."
  [cfg]
  (try
    (v3/import-files! cfg)
    :no-error
    (catch Throwable e
      (or (ex-data e) (some-> (ex-cause e) ex-data)))))

(t/deftest import-rejects-oversized-json-entry
  ;; GHSA-qcw7-v626-g6cf: a single files/<id>.json entry expanding beyond
  ;; the per-entry text limit must be rejected with its specific code
  ;; instead of exhausting the heap. The manifest comes from a real export
  ;; so it is valid; only the file entry is replaced by the bomb.
  (let [profile  (th/create-profile* 1)
        file     (prepare-simple-file profile)
        exported (tmp/tempfile :suffix ".zip")]

    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/embed-assets false)
         (assoc ::bfc/include-libraries false)
         (assoc ::bfc/output (io/output-stream exported))))

    (let [bombed (tmp/tempfile :suffix ".zip")]
      (replace-zip-entry! exported bombed
                          (str "files/" (:id file) ".json")
                          bomb-entry-size)
      (let [cfg (-> th/*system*
                    (assoc ::bfc/project-id (:default-project-id profile))
                    (assoc ::bfc/profile-id (:id profile))
                    (assoc ::bfc/team-id (:default-team-id profile))
                    (assoc ::bfc/input bombed))
            out (try-import-files! cfg)]
        (t/is (= :validation (:type out)))
        (t/is (= :binfile-text-entry-too-large (:code out)))))))

(t/deftest get-manifest-rejects-oversized-manifest
  ;; GHSA-qcw7-v626-g6cf: the synchronous manifest read on the RPC thread
  ;; (v3/get-manifest) must reject a manifest.json bomb the same way.
  ;; Decoding/validation is never reached, so the payload needs no schema.
  (let [bombed (tmp/tempfile :suffix ".zip")]
    (with-open [out (io/output-stream bombed)
                zos (ZipOutputStream. out)]
      (.setLevel zos Deflater/BEST_COMPRESSION)
      (write-bomb-entry! zos "manifest.json" bomb-entry-size))
    (let [out (try
                (v3/get-manifest th/*system* bombed)
                :no-error
                (catch Throwable e
                  (or (ex-data e) (some-> (ex-cause e) ex-data))))]
      (t/is (= :validation (:type out)))
      (t/is (= :binfile-text-entry-too-large (:code out))))))

(t/deftest manifest-limit-errors-reach-http
  (let [path    (tmp/tempfile :suffix ".zip")
        payload (.getBytes "{\"type\":\"penpot/export-files\",\"version\":1,\"files\":[]}" "UTF-8")]
    (with-open [out (io/output-stream path)
                zip (ZipOutputStream. out)]
      (.putNextEntry zip (ZipEntry. "manifest.json"))
      (.write zip payload)
      (.closeEntry zip))
    (doseq [[cfg code] [[{::bfc/import-max-text-entry-size 1
                          ::bfc/import-max-text-total-size 1000}
                         :binfile-text-entry-too-large]
                        [{::bfc/import-max-text-entry-size 1000
                          ::bfc/import-max-text-total-size 1}
                         :binfile-text-total-too-large]]]
      (t/testing (str code)
        (let [error (try
                      (v3/get-manifest cfg path)
                      nil
                      (catch clojure.lang.ExceptionInfo cause cause))
              response (when error (http-errors/handle-error error nil nil))]
          (t/is (some? error))
          (t/is (= code (:code (ex-data error))))
          (t/is (= 400 (::yres/status response)))
          (t/is (= code (:code (::yres/body response)))))))))

(t/deftest import-rejects-excessive-total-text-size
  ;; The job-wide cumulative budget must reject an import whose entries,
  ;; each individually under the per-entry cap, exceed the total limit.
  ;; A tiny total budget over a legitimate small export proves the
  ;; cumulative counter fires independently of the per-entry guard.
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        output  (tmp/tempfile :suffix ".zip")]

    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/embed-assets false)
         (assoc ::bfc/include-libraries false)
         (assoc ::bfc/output (io/output-stream output))))

    (let [cfg (-> th/*system*
                  (assoc ::bfc/project-id (:default-project-id profile))
                  (assoc ::bfc/profile-id (:id profile))
                  (assoc ::bfc/team-id (:default-team-id profile))
                  (assoc ::bfc/input output)
                  (assoc ::bfc/import-max-text-total-size 100))
          out (try-import-files! cfg)]
      (t/is (= :validation (:type out)))
      (t/is (= :binfile-text-total-too-large (:code out))))))

(t/deftest default-text-total-budget-fits-giant-legit-files
  ;; A real-world giant export held ~437 MiB of JSON across ~178k
  ;; KB-sized entries without tripping any per-entry cap. The default
  ;; cumulative budget must clear that scale, or such files cannot be
  ;; imported out of the box.
  (t/is (>= bfc/default-max-text-total-size (* 1024 1024 450))))

(defn- text-entries-sizes
  "Returns the decompressed sizes of every `.json` entry in the zip at
  `zip-path`. Used to pick a cumulative budget that sits between the
  largest single entry and the summed total."
  [zip-path]
  (with-open [zin (ZipFile. (fs/file zip-path))]
    (->> (iterator-seq (.entries zin))
         (filter #(.endsWith ^String (.getName ^ZipEntry %) ".json"))
         (map #(.getSize ^ZipEntry %))
         (remove neg?)
         vec)))

(t/deftest import-rejects-accumulated-text-across-entries
  ;; The cumulative budget must account bytes across entries sharing one
  ;; counter: a budget just over the largest single entry (so no entry
  ;; alone can trip it) but under the summed total (so the running total
  ;; must trip it) is rejected. If the shared counter ever regressed to
  ;; a fresh atom per entry, every entry alone would pass and the valid
  ;; import would succeed, so this test would go red.
  (let [profile  (th/create-profile* 1)
        file     (prepare-simple-file profile)
        exported (tmp/tempfile :suffix ".zip")]

    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/embed-assets false)
         (assoc ::bfc/include-libraries false)
         (assoc ::bfc/output (io/output-stream exported))))

    (let [sizes      (text-entries-sizes exported)
          max-single (apply max 0 sizes)
          summed     (reduce + 0 sizes)
          budget     (inc max-single)]
      ;; Preconditions that make the test meaningful: more than one
      ;; entry worth of text, so the trip can only come from
      ;; accumulation, never from a single entry.
      (t/is (> summed budget))
      (let [cfg (-> th/*system*
                    (assoc ::bfc/project-id (:default-project-id profile))
                    (assoc ::bfc/profile-id (:id profile))
                    (assoc ::bfc/team-id (:default-team-id profile))
                    (assoc ::bfc/input exported)
                    (assoc ::bfc/import-max-text-total-size budget))
            out (try-import-files! cfg)]
        (t/is (= :validation (:type out)))
        (t/is (= :binfile-text-total-too-large (:code out)))
        (t/is (some? (:path out)))))))

(t/deftest size-limiting-stream-counts-skip
  ;; Skipped bytes were already decompressed, so they must count against
  ;; the budget like read bytes do.
  (let [payload   (.getBytes "abcdefghijklmnopqrstuvwxyz" "UTF-8")
        mk-stream (fn [cap]
                    (@#'v3/size-limiting-stream
                     (ByteArrayInputStream. payload) cap :binfile-text-entry-too-large "test-entry"))]
    ;; Skipping past the cap trips the guard.
    (let [out (try
                (with-open [s (mk-stream 10)]
                  (.skip ^java.io.InputStream s 20)
                  :no-error)
                (catch clojure.lang.ExceptionInfo e
                  (ex-data e)))]
      (t/is (= :validation (:type out)))
      (t/is (= :binfile-text-entry-too-large (:code out)))
      (t/is (= "test-entry" (:path out))))
    ;; Skipping under the cap leaves the remainder accounted: 6 skipped
    ;; plus 10 read over a cap of 10 trips the guard.
    (let [out (try
                (with-open [s (mk-stream 10)]
                  (.skip ^java.io.InputStream s 6)
                  (.read ^java.io.InputStream s (byte-array 10))
                  :no-error)
                (catch clojure.lang.ExceptionInfo e
                  (ex-data e)))]
      (t/is (= :validation (:type out)))
      (t/is (= :binfile-text-entry-too-large (:code out))))))

(t/deftest size-limiting-stream-counts-zero-bytes
  (let [input (ByteArrayInputStream. (byte-array [0 0]))
        stream (@#'v3/size-limiting-stream input 1 :binfile-text-entry-too-large "entry")]
    (with-open [stream stream]
      (t/is (= 0 (.read ^java.io.InputStream stream)))
      (let [error (try
                    (.read ^java.io.InputStream stream)
                    nil
                    (catch clojure.lang.ExceptionInfo cause
                      (ex-data cause)))]
        (t/is (= :binfile-text-entry-too-large (:code error)))
        (t/is (= "entry" (:path error)))
        (t/is (= 1 (:max error)))))))

(t/deftest size-limiting-stream-shares-total-counter
  (let [counter (atom 0)
        first-stream (@#'v3/size-limiting-stream
                      (ByteArrayInputStream. (byte-array [1 2]))
                      3 :binfile-text-total-too-large "first" counter)
        second-stream (@#'v3/size-limiting-stream
                       (ByteArrayInputStream. (byte-array [3 4]))
                       3 :binfile-text-total-too-large "second" counter)]
    (with-open [first-stream first-stream
                second-stream second-stream]
      (t/is (= 2 (.read ^java.io.InputStream first-stream (byte-array 2))))
      (t/is (= 3 (.read ^java.io.InputStream second-stream)))
      (let [error (try
                    (.read ^java.io.InputStream second-stream)
                    nil
                    (catch clojure.lang.ExceptionInfo cause
                      (ex-data cause)))]
        (t/is (= :binfile-text-total-too-large (:code error)))
        (t/is (= "second" (:path error)))))))

(t/deftest size-limiting-stream-allows-exact-limit-and-eof
  (let [counter (atom 0)
        stream (@#'v3/size-limiting-stream
                (ByteArrayInputStream. (byte-array [0 1 2]))
                3 :binfile-binary-entry-too-large "object" counter)
        buffer (byte-array 2)]
    (with-open [stream stream]
      (t/is (= 2 (.read ^java.io.InputStream stream buffer)))
      (t/is (= 2 (.read ^java.io.InputStream stream)))
      (t/is (= -1 (.read ^java.io.InputStream stream)))
      (t/is (= -1 (.read ^java.io.InputStream stream buffer)))
      (t/is (= 0 (.skip ^java.io.InputStream stream 1)))
      (t/is (= 3 @counter)))))

(t/deftest oversized-binary-stream-reports-limit-during-hash-and-read
  (let [path (tmp/tempfile :suffix ".zip")]
    (with-open [out (io/output-stream path)
                zip (ZipOutputStream. out)]
      (.putNextEntry zip (ZipEntry. "objects/test.svg"))
      (.write zip (.getBytes "test" "UTF-8"))
      (.closeEntry zip))
    (with-open [zip (ZipFile. (fs/file path))]
      (let [entry (.getEntry zip "objects/test.svg")
            content (@#'v3/zip-entry-storage-content zip entry :max-size 1)]
        (doseq [read-content [(fn [] (sto/get-hash content))
                              (fn []
                                (with-open [input (io/input-stream content)]
                                  (io/read input)))]]
          (let [error (try
                        (read-content)
                        nil
                        (catch clojure.lang.ExceptionInfo cause
                          (ex-data cause)))]
            (t/is (= :binfile-binary-entry-too-large (:code error)))
            (t/is (= "objects/test.svg" (:path error)))))))))

(def ^:private sql:current-idle-timeout
  "SELECT current_setting('idle_in_transaction_session_timeout')::interval
          = interval '30 minutes' AS ok")

(t/deftest binfile-transactions-use-a-finite-idle-timeout
  ;; The binfile import and export transactions must set a finite
  ;; ceiling for idle_in_transaction_session_timeout (30 min) instead
  ;; of disabling it entirely: a stalled transaction must not retain a
  ;; pool connection without any upper bound. The ceiling is scoped
  ;; with SET LOCAL: once the transaction ends, the pool session
  ;; default is restored for subsequent transactions.
  (let [profile (th/create-profile* 1)]
    (db/tx-run! th/*system*
                (fn [{::db/keys [conn] :as cfg}]
                  (t/testing "export transaction"
                    (bfc/set-transaction-idle-timeout cfg)
                    (t/is (true? (-> (db/exec-one! conn [sql:current-idle-timeout])
                                     :ok))))

                  (t/testing "import transaction"
                    (bfc/configure-import-transaction (assoc cfg ::bfc/project-id (:default-project-id profile)))
                    (t/is (true? (-> (db/exec-one! conn [sql:current-idle-timeout])
                                     :ok))))))))

(def ^:private index-test-file-id "22222222-2222-2222-2222-222222222222")
(def ^:private index-test-page-id "44444444-4444-4444-4444-444444444444")

(defn- index-entries-of
  [names]
  (@#'v3/index-entries (map #(java.util.zip.ZipEntry. %) names)))

(t/deftest index-entries-classifies-entry-names
  (let [f     index-test-file-id
        page  index-test-page-id
        index (index-entries-of
               ["manifest.json"
                (str "files/" f ".json")
                (str "files/" f "/plugin-data.json")
                (str "files/" f "/tokens.json")
                "objects/11111111-1111-1111-1111-111111111111.json"
                (str "files/" f "/media/33333333-3333-3333-3333-333333333333.json")
                (str "files/" f "/colors/not-a-uuid.json")
                (str "files/" f "/components/comp.json")
                (str "files/" f "/typographies/t.json")
                (str "files/" f "/pages/" page ".json")
                (str "files/" f "/pages/" page "/shape.json")
                (str "files/" f "/thumbnails/medium/" page "/frame.json")])]

    (t/is (= [(parse-uuid "11111111-1111-1111-1111-111111111111")]
             (mapv :id (:objects index))))

    (t/is (= #{f} (set (keys (:media index)))))
    (t/is (= [(parse-uuid "33333333-3333-3333-3333-333333333333")]
             (mapv :id (get (:media index) f))))

    (t/is (= #{f} (set (keys (:colors index)))))
    ;; non-uuid ids are preserved as nil, same as the matchers do today
    (t/is (= [nil] (mapv :id (get (:colors index) f))))

    (t/is (= #{f} (set (keys (:components index)))))
    (t/is (= #{f} (set (keys (:typographies index)))))

    (t/is (= #{f} (set (keys (:pages index)))))
    (t/is (= [(parse-uuid page)] (mapv :id (get (:pages index) f))))

    (t/is (= #{f} (set (keys (:shapes index)))))
    (t/is (= #{page} (set (keys (get (:shapes index) f)))))
    (t/is (= [nil] (mapv :id (get (get (:shapes index) f) page))))

    (t/is (= #{f} (set (keys (:thumbnails index)))))
    (let [thumb (first (get (:thumbnails index) f))]
      (t/is (= "medium" (:tag thumb)))
      (t/is (= (parse-uuid page) (:page-id thumb)))
      (t/is (= (parse-uuid "frame") (:frame-id thumb)))
      (t/is (= f (:file-id thumb))))

    (t/is (= #{f} (set (keys (:tokens index)))))))

(t/deftest index-entries-ignores-unknown-entry-names
  ;; unknown paths, wrong depth, wrong suffix or non-uuid file segments
  ;; are all ignored, same as today's anchored regexes
  (t/is (empty? (index-entries-of ["manifest.json"])))
  (t/is (empty? (index-entries-of [(str "files/" index-test-file-id ".json")])))
  (t/is (empty? (index-entries-of [(str "files/" index-test-file-id "/plugin-data.json")])))
  (t/is (empty? (index-entries-of ["objects/a/b.json"])))
  (t/is (empty? (index-entries-of [(str "files/" index-test-file-id "/media/a/b.json")])))
  (t/is (empty? (index-entries-of [(str "files/" index-test-file-id "/media/a.txt")])))
  (t/is (empty? (index-entries-of [(str "files/" index-test-file-id "/unknown/a.json")])))
  (t/is (empty? (index-entries-of [(str "files//media/a.json")]))))

(t/deftest index-entries-requires-literal-json-suffix
  ;; deliberate tightening vs today's regexes: the dot is unescaped in
  ;; `([^/]+).json$` / `tokens.json$`, so today `tokensXjson` and
  ;; `objects/x-json` DO match; the classifier requires a literal
  ;; `.json` suffix and ignores them
  (t/is (empty? (index-entries-of [(str "files/" index-test-file-id "/tokensXjson")])))
  (t/is (empty? (index-entries-of ["objects/x-json"]))))

(t/deftest import-binfile-v3-multiple-files-preserves-per-file-content
  ;; the entries index must attribute every zip entry to the file it
  ;; belongs to: with several files in the same manifest, pages and
  ;; shapes of one file must not leak into another. The file also
  ;; carries library content (color, typography, component and tokens
  ;; set) so every rewired consumer is exercised on its present path.
  (let [profile (th/create-profile* 1)
        simple  (prepare-simple-file profile)
        color-id (uuid/custom 5 1)
        typo-id  (uuid/custom 5 2)
        comp-id  (uuid/custom 5 3)
        svg     (prepare-svg-raw-file profile 2)
        output  (tmp/tempfile :suffix ".zip")]

    (update-file!
     :file-id (:id simple)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :add-color
       :color {:id color-id
               :name "import-color"
               :color "#FF0000"}}
      {:type :add-typography
       :typography {:id typo-id
                    :name "import-typography"
                    :font-id "source-sans-pro"
                    :font-family "Source Sans Pro"
                    :font-variant-id "regular"
                    :font-size "16"
                    :font-weight "400"
                    :font-style "normal"
                    :line-height "1.4"
                    :letter-spacing "0"
                    :text-transform "none"}}
      {:type :add-component
       :id comp-id
       :name "import-component"
       :path ""
       :main-instance-id (uuid/custom 2 1)
       :main-instance-page (uuid/custom 1 1)}
      {:type :set-tokens-lib
       :tokens-lib (-> (ctob/make-tokens-lib)
                       (ctob/add-set (ctob/make-token-set :name "ImportSet")))}])

    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id simple) (:id svg)})
         (assoc ::bfc/embed-assets false)
         (assoc ::bfc/include-libraries false)
         (assoc ::bfc/output (io/output-stream output))))

    ;; import returns the imported file ids plus the library link
    ;; resolution; the test only needs the ids
    (let [result (:file-ids (-> th/*system*
                                (assoc ::bfc/project-id (:default-project-id profile))
                                (assoc ::bfc/profile-id (:id profile))
                                (assoc ::bfc/team-id (:default-team-id profile))
                                (assoc ::bfc/input output)
                                (v3/import-files!)))
          files  (map #(bfc/get-file th/*system* %) result)
          svg-imported (some #(when (contains? (get-in % [:data :pages-index
                                                          svg-raw-page-id
                                                          :objects])
                                               svg-raw-root-id)
                                %)
                             files)
          simple-imported (some #(when (contains? (get-in % [:data :pages-index
                                                             (uuid/custom 1 1)
                                                             :objects])
                                                  (uuid/custom 2 1))
                                   %)
                                files)]

      (t/is (= 2 (count result)))
      (t/is (= 2 (count (distinct result))))
      (t/is (some? svg-imported))
      (t/is (some? simple-imported))

      ;; the svg-raw file keeps its subtree on its own page (plus the
      ;; default page created by create-file)
      (t/is (= [svg-raw-child-id]
               (get-in svg-imported [:data :pages-index svg-raw-page-id
                                     :objects svg-raw-root-id :shapes])))
      (t/is (= 2 (count (get-in svg-imported [:data :pages-index]))))

      ;; the simple file keeps its default page plus its two pages and
      ;; its shape
      (t/is (= 3 (count (get-in simple-imported [:data :pages-index]))))
      (t/is (contains? (get-in simple-imported
                               [:data :pages-index (uuid/custom 1 1) :objects])
                       (uuid/custom 2 1)))

      ;; library content is restored on its present path: the
      ;; consumers' get-in keys must match the classifier buckets
      (t/is (some? (get-in simple-imported [:data :colors color-id])))
      (t/is (some? (get-in simple-imported [:data :typographies typo-id])))
      (t/is (some? (get-in simple-imported [:data :components comp-id])))
      (t/is (= ["ImportSet"]
               (vec (ctob/get-set-names
                     (get-in simple-imported [:data :tokens-lib]))))))))

(t/deftest import-binfile-v3-restores-media-objects
  ;; storage objects, per-file media entries and object thumbnails
  ;; are classified through the entries index and restored end to end
  (let [profile        (th/create-profile* 1)
        file           (prepare-file-with-media profile)
        page-id        (first (get-in (bfc/get-file th/*system* (:id file)) [:data :pages]))
        shape-id       (uuid/next)
        mobj           (th/db-get :file-media-object {:file-id (:id file)})
        image          (select-keys mobj [:id :width :height :mtype])
        thumb-page-id  (uuid/custom 1 1)
        thumb-frame-id (uuid/custom 6 1)
        thumb-tag      "medium"
        output         (tmp/tempfile :suffix ".zip")]

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 1
     :changes [(assoc-in (th/add-rect-change page-id shape-id)
                         [:obj :fills] [{:fill-image image :fill-opacity 1}])])

    ;; a thumbnail row backed by the same storage object as the media
    ;; object, so the export produces a thumbnails/ zip entry
    (db/insert! th/*system* :file-tagged-object-thumbnail
                {:file-id (:id file)
                 :tag thumb-tag
                 :object-id (thc/fmt-object-id {:file-id (:id file)
                                                :page-id thumb-page-id
                                                :frame-id thumb-frame-id
                                                :tag thumb-tag})
                 :media-id (:media-id mobj)})

    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/embed-assets false)
         (assoc ::bfc/include-libraries false)
         (assoc ::bfc/output (io/output-stream output))))

    ;; import returns the imported file ids plus the library link
    ;; resolution; the test only needs the ids
    (let [result   (:file-ids (-> th/*system*
                                  (assoc ::bfc/project-id (:default-project-id profile))
                                  (assoc ::bfc/profile-id (:id profile))
                                  (assoc ::bfc/team-id (:default-team-id profile))
                                  (assoc ::bfc/features #{"fdata/pointer-map"})
                                  (assoc ::bfc/input output)
                                  (v3/import-files!)))
          file-id  (first result)
          mobjs    (th/db-query :file-media-object {:file-id file-id})
          media    (first mobjs)
          thumbs   (th/db-query :file-tagged-object-thumbnail {:file-id file-id})
          live     (assert-initial-base file-id)
          image-id (get-in live [:data :pages-index page-id :objects shape-id
                                 :fills 0 :fill-image :id])]
      (t/is (= 1 (count result)))
      (t/is (not= (:id file) file-id))
      (t/is (= 1 (count mobjs)))
      (t/is (uuid? (:media-id media)))
      (t/is (contains? (:features live) "fdata/pointer-map"))
      (t/is (= (:id media) image-id))
      (t/is (not= (:id mobj) image-id))

      ;; the thumbnail is restored with its object-id rebuilt around
      ;; the new file id and a media-id that resolves to storage
      (t/is (= 1 (count thumbs)))
      (let [thumb (first thumbs)]
        (t/is (= thumb-tag (:tag thumb)))
        (t/is (= (str file-id "/" thumb-page-id "/" thumb-frame-id "/" thumb-tag)
                 (:object-id thumb)))
        (t/is (some? (:media-id thumb)))))))

(t/deftest get-file-without-data-can-lock
  ;; Locking is legal without loading the data: the row-only query selects
  ;; directly from `file`, so `FOR UPDATE`/`FOR SHARE` apply to the row and
  ;; the lock lives until the enclosing transaction ends. `SKIP LOCKED` only
  ;; modifies a locking read, so on its own it is ignored. The SQL is pinned
  ;; because a plain `SELECT` also returns the row: the lock clause is what
  ;; serializes with the other writers.
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    (doseq [[opt sql] {:lock-for-share?  (str bfc/sql:get-file-without-data " FOR SHARE of f")
                       :lock-for-update? (str bfc/sql:get-file-without-data " FOR UPDATE of f")
                       :skip-locked?     bfc/sql:get-file-without-data}]
      (let [[row sqls] (th/read-recording-sql
                        #(bfc/get-file th/*system* (:id file) :load-data? false opt true))]
        (t/is (= (:id file) (:id row)))
        (t/is (nil? (:data row)))
        (t/is (= [sql] sqls))))))

(t/deftest get-file-rejects-realize-without-data
  ;; `:realize?` walks the decoded data; asking for it without loading or
  ;; decoding the data is a caller bug. The guard fires before any query, so
  ;; no file row is needed.
  (let [id (uuid/random)]
    (t/is (thrown? IllegalArgumentException
                   (bfc/get-file th/*system* id :realize? true :decode? false)))
    (t/is (thrown? IllegalArgumentException
                   (bfc/get-file th/*system* id :realize? true :load-data? false)))))

(t/deftest get-file-rejects-a-shared-lock-with-data
  ;; The probe inherits the caller's lock and the migration branch re-reads
  ;; with FOR UPDATE, so a shared lock on a data read is a lock upgrade. The
  ;; guard fires before any query, so no row is needed.
  (t/is (thrown? IllegalArgumentException
                 (bfc/get-file th/*system* (uuid/random) :lock-for-share? true))))

(t/deftest get-file-rejects-a-bare-pool-or-connection
  ;; The read opens a transaction (unless it is read-only) and resolves the
  ;; cfg, so it takes a cfg map only: a bare pool or connection is a caller
  ;; bug. The guard is an `IllegalArgumentException`, not an `assert`, which
  ;; is elided when the backend runs without `:backend-asserts`.
  (let [id (uuid/random)]
    (t/is (thrown? IllegalArgumentException (bfc/get-file th/*pool* id)))
    (with-open [conn (db/open th/*system*)]
      (t/is (thrown? IllegalArgumentException (bfc/get-file conn id))))))

;; --- Library relations security tests

(t/deftest import-v3-ignores-relations-outside-package
  (let [profile     (th/create-profile* 1)
        file        (prepare-simple-file profile)
        [_ victim]  (prepare-victim-file 3)
        bundle      (export-file file)
        evil        (tmp/tempfile :suffix ".zip")
        _           (tamper-manifest-relations bundle evil
                                               [[(str (:id file)) (str (:id victim))]])
        [file-id :as result] (import-bundle profile evil)]
    (t/is (= 1 (count result)))
    (t/is (empty? (th/db-query :file-library-rel {:file-id file-id})))
    (t/is (empty? (th/db-query :file-library-sync {:file-id file-id})))))

(defn- prepare-other-team
  [n]
  (let [profile (th/create-profile* n)
        team    (th/create-team* n {:profile-id (:id profile)})
        project (th/create-project* n {:team-id (:id team)
                                       :profile-id (:id profile)})
        file    (th/create-file* n {:profile-id (:id profile)
                                    :project-id (:id project)})
        library (th/create-file* (inc n) {:profile-id (:id profile)
                                          :project-id (:id project)
                                          :is-shared true})]
    [profile file library]))

(t/deftest import-v3-ignores-foreign-file-id
  (let [profile     (th/create-profile* 1)
        file        (prepare-simple-file profile)
        [_ victim]  (prepare-victim-file 3)
        bundle      (export-file file)
        evil        (tmp/tempfile :suffix ".zip")
        _           (tamper-manifest-relations bundle evil
                                               [[(str (:id victim)) (str (:id file))]])
        result      (import-bundle profile evil)]
    (t/is (= 1 (count result)))
    (t/is (empty? (th/db-query :file-library-rel {:file-id (:id victim)})))
    (t/is (empty? (th/db-query :file-library-sync {:file-id (:id victim)})))))

(t/deftest import-v3-ignores-unknown-library
  (let [profile     (th/create-profile* 1)
        file        (prepare-simple-file profile)
        bundle      (export-file file)
        evil        (tmp/tempfile :suffix ".zip")
        _           (tamper-manifest-relations bundle evil
                                               [[(str (:id file)) (str (uuid/random))]])
        [file-id :as result] (import-bundle profile evil)]
    (t/is (= 1 (count result)))
    (t/is (empty? (th/db-query :file-library-rel {:file-id file-id})))))

(t/deftest import-v3-ignores-self-library-relation
  (let [profile     (th/create-profile* 1)
        file        (prepare-simple-file profile)
        bundle      (export-file file)
        evil        (tmp/tempfile :suffix ".zip")
        _           (tamper-manifest-relations bundle evil
                                               [[(str (:id file)) (str (:id file))]])
        [file-id :as result] (import-bundle profile evil)]
    (t/is (= 1 (count result)))
    (t/is (empty? (th/db-query :file-library-rel {:file-id file-id})))
    (t/is (empty? (th/db-query :file-library-sync {:file-id file-id})))))

(t/deftest import-v3-keeps-valid-library-relation
  (let [profile  (th/create-profile* 1)
        file     (prepare-simple-file profile)
        library  (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared true})]
    (th/link-file-to-library* {:file-id (:id file)
                               :library-id (:id library)})
    (let [bundle   (export-file file :include-libraries true)
          result   (import-bundle profile bundle)
          new-file (->> result
                        (map #(bfc/get-file th/*system* %))
                        (some #(when (= (:name %) (:name file)) %)))]
      (t/is (= 2 (count result)))
      (t/is (some? new-file))
      (t/is (= 1 (count (th/db-query :file-library-rel
                                     {:file-id (:id new-file)})))))))

(t/deftest import-skips-circular-library-relations
  ;; https://github.com/penpot/penpot/issues/12052: two libraries that use
  ;; each other (possible before the 2.17.1 guard) export both relations in
  ;; the manifest; the import must skip the one closing the cycle instead
  ;; of recreating it. The cycle is built with direct inserts because the
  ;; UI command `link-file-to-library` already rejects it. Relations are
  ;; processed in sorted manifest order and the first edge wins.
  (let [profile (th/create-profile* 1)
        lib-a   (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true
                                    :name "Library A"})
        lib-b   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true
                                    :name "Library B"})]
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id lib-a)
                 :library-file-id (:id lib-b)})
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id lib-b)
                 :library-file-id (:id lib-a)})

    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id lib-a) (:id lib-b)})
           (assoc ::bfc/export-type :include-libraries)
           (assoc ::bfc/output (io/output-stream output))))

      (let [result (import-bundle profile output)
            rels   (mapcat #(db/query th/*system* :file-library-rel {:file-id %})
                           result)
            syncs  (mapcat #(db/query th/*system* :file-library-sync {:file-id %})
                           result)]
        (t/is (= 2 (count result)))
        ;; only one of the two cycle edges survives the import
        (t/is (= 1 (count rels)))
        ;; the skipped edge leaves no sync row behind
        (t/is (= 1 (count syncs)))
        (t/is (= (set (map (juxt :file-id :library-file-id) syncs))
                 (set (map (juxt :file-id :library-file-id) rels))))
        ;; no imported file lists itself among its transitive libraries
        (doseq [file-id result]
          (t/is (not (contains? (bfc/get-libraries th/*system* [file-id])
                                file-id))))))))

(t/deftest import-skips-transitive-cycle
  ;; A three-node cycle (A -> B -> C -> A) only breaks when the check uses
  ;; the transitive closure: a direct-edge-only check would keep all three
  ;; edges. Built with direct inserts because the UI command rejects it.
  (let [profile (th/create-profile* 1)
        lib-a   (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true
                                    :name "Library A"})
        lib-b   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true
                                    :name "Library B"})
        lib-c   (th/create-file* 3 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true
                                    :name "Library C"})]
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id lib-a)
                 :library-file-id (:id lib-b)})
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id lib-b)
                 :library-file-id (:id lib-c)})
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id lib-c)
                 :library-file-id (:id lib-a)})

    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id lib-a) (:id lib-b) (:id lib-c)})
           (assoc ::bfc/export-type :include-libraries)
           (assoc ::bfc/output (io/output-stream output))))

      (let [result (import-bundle profile output)
            rels   (mapcat #(db/query th/*system* :file-library-rel {:file-id %})
                           result)
            syncs  (mapcat #(db/query th/*system* :file-library-sync {:file-id %})
                           result)]
        (t/is (= 3 (count result)))
        ;; only two of the three cycle edges survive the import
        (t/is (= 2 (count rels)))
        ;; the skipped edge leaves no sync row behind
        (t/is (= 2 (count syncs)))
        (t/is (= (set (map (juxt :file-id :library-file-id) syncs))
                 (set (map (juxt :file-id :library-file-id) rels))))
        ;; no imported file lists itself among its transitive libraries
        (doseq [file-id result]
          (t/is (not (contains? (bfc/get-libraries th/*system* [file-id])
                                file-id))))))))

(t/deftest import-keeps-acyclic-library-relations
  ;; Control test: a chain without cycles must be imported untouched, so
  ;; the new guard only skips edges that would close a cycle.
  (let [profile (th/create-profile* 1)
        lib-a   (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true
                                    :name "Library A"})
        lib-b   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true
                                    :name "Library B"})
        lib-c   (th/create-file* 3 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true
                                    :name "Library C"})]
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id lib-a)
                 :library-file-id (:id lib-b)})
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id lib-b)
                 :library-file-id (:id lib-c)})

    (let [output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id lib-a) (:id lib-b) (:id lib-c)})
           (assoc ::bfc/export-type :include-libraries)
           (assoc ::bfc/output (io/output-stream output))))

      (let [result (import-bundle profile output)
            rels   (mapcat #(db/query th/*system* :file-library-rel {:file-id %})
                           result)
            syncs  (mapcat #(db/query th/*system* :file-library-sync {:file-id %})
                           result)]
        (t/is (= 3 (count result)))
        (t/is (= 2 (count rels)))
        ;; every kept relation has its sync row
        (t/is (= 2 (count syncs)))
        (t/is (= (set (map (juxt :file-id :library-file-id) syncs))
                 (set (map (juxt :file-id :library-file-id) rels))))))))

(t/deftest import-v1-skips-circular-library-relations
  ;; Issue #12052 also names the version 1 importer: importing a package
  ;; whose libraries use each other must not recreate the cycle. The cycle
  ;; is built with direct inserts because `link-file-to-library` already
  ;; rejects it. The exported file only *uses* one of the libraries, so the
  ;; package carries the cycle the same way a real export does.
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        lib-a   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true
                                    :name "Library A"})
        lib-b   (th/create-file* 3 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true
                                    :name "Library B"})]
    (th/link-file-to-library* {:file-id (:id file)
                               :library-id (:id lib-a)})
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id lib-a)
                 :library-file-id (:id lib-b)})
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id lib-b)
                 :library-file-id (:id lib-a)})

    (let [output (tmp/tempfile :suffix ".penpot")]
      (v1/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/include-libraries true))
       (io/output-stream output))

      (let [result (:file-ids (-> th/*system*
                                  (assoc ::bfc/project-id (:default-project-id profile))
                                  (assoc ::bfc/profile-id (:id profile))
                                  (assoc ::bfc/input output)
                                  (v1/import-files!)))
            rels   (mapcat #(db/query th/*system* :file-library-rel {:file-id %})
                           result)
            syncs  (mapcat #(db/query th/*system* :file-library-sync {:file-id %})
                           result)]
        (t/is (= 3 (count result)))
        ;; the relation of the file to its library, plus one of the two
        ;; cycle edges; the edge that would close the cycle is skipped
        (t/is (= 2 (count rels)))
        ;; the skipped edge leaves no sync row behind
        (t/is (= 2 (count syncs)))
        (t/is (= (set (map (juxt :file-id :library-file-id) syncs))
                 (set (map (juxt :file-id :library-file-id) rels))))
        ;; no imported file lists itself among its transitive libraries
        (doseq [file-id result]
          (t/is (not (contains? (bfc/get-libraries th/*system* [file-id])
                                file-id))))))))

(defn- prepare-marked-library-chain
  []
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        file    (prepare-simple-file profile)
        direct  (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true :name "Direct"})
        trans   (th/create-file* 3 {:profile-id (:id profile)
                                    :project-id (:id project)
                                    :is-shared true :name "Transitive"})]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id direct)})
    (th/link-file-to-library* {:file-id (:id direct) :library-id (:id trans)})
    (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id direct)})
    (db/update! th/*system* :project {:deleted-at (ct/now)} {:id (:id project)})
    {:profile profile :file file}))

(defn- assert-imported-library-chain
  [ids]
  (let [files (mapv #(bfc/get-file th/*system* %) ids)
        rels  (mapcat #(db/query th/*system* :file-library-rel {:file-id %}) ids)
        syncs (mapcat #(db/query th/*system* :file-library-sync {:file-id %}) ids)
        by-id (into {} (map (juxt :id identity)) files)]
    (t/is (= 3 (count files)))
    (t/is (= 2 (count rels)))
    (t/is (= (set (map (juxt :file-id :library-file-id) rels))
             (set (map (juxt :file-id :library-file-id) syncs))))
    (t/is (every? #(true? (:is-shared (get by-id (:library-file-id %)))) rels))
    (t/is (every? #(nil? (:deleted-at %)) files))))

(t/deftest v1-roundtrip-includes-marked-library-chain
  (let [{:keys [profile file]} (prepare-marked-library-chain)
        output (tmp/tempfile :suffix ".penpot")]
    (v1/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                             ::bfc/include-libraries true)
                      (io/output-stream output))
    (assert-imported-library-chain
     (:file-ids (v1/import-files! (assoc th/*system*
                                         ::bfc/profile-id (:id profile)
                                         ::bfc/project-id (:default-project-id profile)
                                         ::bfc/input output))))))

(t/deftest v1-roundtrip-restores-marked-library-media
  (let [profile (th/create-profile* 1)
        library (prepare-file-with-media profile)
        file    (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :name "Consumer"})
        media   (th/db-get :file-media-object {:file-id (:id library)})
        output  (tmp/tempfile :suffix ".penpot")]
    (db/update! th/*system* :file {:is-shared true} {:id (:id library)})
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (db/update! th/*system* :file-media-object {:deleted-at (ct/now)} {:id (:id media)})
    (db/update! th/*system* :file {:deleted-at (ct/now)} {:id (:id library)})

    (v1/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                             ::bfc/include-libraries true)
                      (io/output-stream output))
    (let [ids       (:file-ids (v1/import-files! (assoc th/*system*
                                                        ::bfc/profile-id (:id profile)
                                                        ::bfc/project-id (:default-project-id profile)
                                                        ::bfc/input output)))
          files     (mapv #(bfc/get-file th/*system* % :realize? true) ids)
          copy      (some #(when (:is-shared %) %) files)
          rel       (th/db-get :file-library-rel {:library-file-id (:id copy)})
          copied    (th/db-get :file-media-object {:file-id (:id copy)})
          referenced (bfc/get-file-media th/*system* copy)
          storage   (sto/resolve th/*system*)
          object    (sto/get-object storage (:media-id copied))]
      (t/is (= 2 (count ids)))
      (t/is (nil? (:deleted-at copy)))
      (t/is (some? rel))
      (t/is (some? copied))
      (t/is (nil? (:deleted-at copied)))
      (t/is (not= (:id media) (:id copied)))
      (t/is (= [(:id copied)] (mapv :id referenced)))
      (t/is (some? object))
      (with-open [input (sto/get-object-data storage object)]
        (t/is (str/includes? (slurp input) "<svg"))))))

(t/deftest v3-roundtrip-includes-marked-library-chain
  (let [{:keys [profile file]} (prepare-marked-library-chain)
        output (tmp/tempfile :suffix ".zip")]
    (v3/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                             ::bfc/export-type :include-libraries
                             ::bfc/output (io/output-stream output)))
    (assert-imported-library-chain (import-bundle profile output))))

(t/deftest export-does-not-traverse-private-library-targets
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        private (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        shared  (th/create-file* 3 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true})
        output  (tmp/tempfile :suffix ".zip")]
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id private)})
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id private) :library-file-id (:id shared)})
    (v3/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                             ::bfc/export-type :include-libraries
                             ::bfc/output (io/output-stream output)))
    (let [manifest (read-manifest output)]
      (t/is (= #{(str (:id file))} (set (map #(get % "id") (get manifest "files")))))
      (t/is (empty? (get manifest "relations"))))))

(t/deftest export-omits-a-historical-self-link
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true})
        output  (tmp/tempfile :suffix ".zip")]
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id file)})
    (v3/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                             ::bfc/export-type :include-libraries
                             ::bfc/output (io/output-stream output)))
    (let [manifest (read-manifest output)]
      (t/is (= 1 (count (get manifest "files"))))
      (t/is (empty? (get manifest "relations"))))))

(t/deftest export-snapshot-stays-coherent-when-a-link-is-removed
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        library (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true})
        output  (tmp/tempfile :suffix ".zip")
        get-rels bfc/get-export-rels
        removed (atom false)]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (with-redefs [bfc/get-export-rels
                  (fn [cfg ids]
                    (let [rels (get-rels cfg ids)]
                      (when (compare-and-set! removed false true)
                        (db/delete! th/*system* :file-library-rel
                                    {:file-id (:id file) :library-file-id (:id library)}))
                      rels))]
      (v3/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                               ::bfc/export-type :include-libraries
                               ::bfc/output (io/output-stream output))))
    (let [manifest (read-manifest output)]
      (t/is @removed)
      (t/is (= #{(str (:id file)) (str (:id library))}
               (set (map #(get % "id") (get manifest "files")))))
      (t/is (= [[(str (:id file)) (str (:id library))]]
               (get manifest "relations")))
      (t/is (nil? (th/db-get :file-library-rel
                             {:file-id (:id file) :library-file-id (:id library)}))))))

(defn- export-after-library-change
  [change]
  (let [profile  (th/create-profile* 1)
        file     (prepare-simple-file profile)
        library  (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared true})
        output   (tmp/tempfile :suffix ".zip")
        get-rels bfc/get-export-rels
        changed  (atom false)]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (let [failure
          (try
            (with-redefs [bfc/get-export-rels
                          (fn [cfg ids]
                            (let [rels (get-rels cfg ids)]
                              (when-not @changed
                                (change (:id library))
                                (reset! changed true))
                              rels))]
              (v3/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                                       ::bfc/export-type :include-libraries
                                       ::bfc/output (io/output-stream output))))
            nil
            (catch Throwable cause cause))]
      (t/is @changed)
      (t/is (some? failure)))))

(defn- unpublish-library
  [id]
  (db/tx-run! th/*system*
              (fn [{:keys [::db/conn]}]
                (db/exec-one! conn ["SELECT id FROM file WHERE id = ? FOR UPDATE" id])
                (libraries/lock-file-graphs conn [id])
                (db/delete! conn :file-library-sync {:library-file-id id})
                (db/delete! conn :file-library-rel {:library-file-id id})
                (db/update! conn :file {:is-shared false} {:id id}))))

(t/deftest export-fails-when-library-is-unpublished-after-graph-read
  (export-after-library-change unpublish-library))

(defn- hard-delete-library
  [id]
  (db/tx-run! th/*system*
              (fn [{:keys [::db/conn] :as cfg}]
                (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                (db/exec-one! conn ["SELECT id FROM file WHERE id = ? FOR UPDATE" id])
                (libraries/lock-file-graphs conn [id])
                (purge-data/delete-descendants cfg id)
                (db/delete! conn :file-library-sync {:file-id id})
                (db/delete! conn :file-library-sync {:library-file-id id})
                (db/delete! conn :file {:id id}))))

(t/deftest export-fails-when-library-is-deleted-after-graph-read
  (export-after-library-change hard-delete-library))

(t/deftest v1-export-snapshot-stays-coherent-when-a-link-is-removed
  (let [profile  (th/create-profile* 1)
        file     (prepare-simple-file profile)
        library  (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared true})
        edge     {:file-id (:id file) :library-file-id (:id library)}
        output   (tmp/tempfile :suffix ".penpot")
        get-rels bfc/get-export-rels
        removed  (atom false)]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (with-redefs [bfc/get-export-rels
                  (fn [cfg ids]
                    (let [rels (get-rels cfg ids)]
                      (when (compare-and-set! removed false true)
                        (db/tx-run! th/*system*
                                    (fn [{:keys [::db/conn]}]
                                      (libraries/lock-file-graphs conn [(:id file) (:id library)])
                                      (db/delete! conn :file-library-sync edge)
                                      (db/delete! conn :file-library-rel edge))))
                      rels))]
      (v1/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                               ::bfc/include-libraries true)
                        (io/output-stream output)))
    (let [ids   (:file-ids (v1/import-files! (assoc th/*system*
                                                    ::bfc/profile-id (:id profile)
                                                    ::bfc/project-id (:default-project-id profile)
                                                    ::bfc/input output)))
          files (mapv #(bfc/get-file th/*system* %) ids)
          copy  (some #(when (:is-shared %) %) files)
          rels  (mapcat #(th/db-query :file-library-rel {:file-id %}) ids)]
      (t/is @removed)
      (t/is (nil? (th/db-get :file-library-rel edge)))
      (t/is (= 2 (count files)))
      (t/is (= 1 (count rels)))
      (t/is (= (:id copy) (:library-file-id (first rels)))))))

(defn- v1-export-after-library-change
  [change]
  (let [profile  (th/create-profile* 1)
        file     (prepare-simple-file profile)
        library  (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared true})
        output   (tmp/tempfile :suffix ".penpot")
        get-rels bfc/get-export-rels
        changed  (atom false)]
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (let [failure (try
                    (with-redefs [bfc/get-export-rels
                                  (fn [cfg ids]
                                    (let [rels (get-rels cfg ids)]
                                      (when-not @changed
                                        (change (:id library))
                                        (reset! changed true))
                                      rels))]
                      (v1/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                                               ::bfc/include-libraries true)
                                        (io/output-stream output)))
                    nil
                    (catch java.sql.SQLException cause cause))]
      (t/is @changed)
      (t/is (some? failure))
      (t/is (= "40001" (some-> failure .getSQLState))))))

(t/deftest v1-export-fails-when-library-is-unpublished-after-graph-read
  (v1-export-after-library-change unpublish-library))

(t/deftest v1-export-fails-when-library-is-deleted-after-graph-read
  (v1-export-after-library-change hard-delete-library))

(t/deftest v1-export-propagates-io-failures
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        output  (tmp/tempfile :suffix ".penpot")]
    (with-redefs [bfc/get-file-media (fn [& _] (throw (java.io.IOException. "unavailable")))]
      (t/is (thrown? java.io.IOException
                     (v1/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)})
                                       (io/output-stream output)))))))

(t/deftest v3-export-propagates-io-failures
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        output  (tmp/tempfile :suffix ".zip")]
    (with-redefs [bfc/get-file-media (fn [& _] (throw (java.io.IOException. "unavailable")))]
      (t/is (thrown? java.io.IOException
                     (v3/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                                              ::bfc/output (io/output-stream output))))))))

(t/deftest v3-export-propagates-interruption
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        output  (tmp/tempfile :suffix ".zip")]
    (with-redefs [bfc/get-file-media (fn [& _] (throw (ex-info "interrupted" {:type :interrupt})))]
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (v3/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                                              ::bfc/output (io/output-stream output))))))))

(t/deftest import-v1-skips-private-library-target
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        library (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        output  (tmp/tempfile :suffix ".penpot")]
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id library)})
    ;; Build a legacy package with an invalid edge, which current exports
    ;; no longer emit.
    (let [get-graph bfc/get-export-graph]
      (with-redefs [bfc/get-export-graph
                    (fn [cfg roots]
                      (-> (get-graph cfg roots)
                          (update :file-ids conj (:id library))
                          (update :relations conj {:file-id (:id file)
                                                   :library-file-id (:id library)})))]
        (v1/export-files!
         (assoc th/*system* ::bfc/file-ids #{(:id file)}
                ::bfc/include-libraries true)
         (io/output-stream output))))
    (let [ids (:file-ids (v1/import-files!
                          (assoc th/*system*
                                 ::bfc/project-id (:default-project-id profile)
                                 ::bfc/profile-id (:id profile)
                                 ::bfc/input output)))]
      (t/is (= 2 (count ids)))
      (t/is (empty? (mapcat #(db/query th/*system* :file-library-rel {:file-id %}) ids)))
      (t/is (empty? (mapcat #(db/query th/*system* :file-library-sync {:file-id %}) ids))))))

(t/deftest import-v3-skips-private-library-target
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        library (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        output  (tmp/tempfile :suffix ".zip")]
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id file) :library-file-id (:id library)})
    (let [get-graph bfc/get-export-graph]
      (with-redefs [bfc/get-export-graph
                    (fn [cfg roots]
                      (-> (get-graph cfg roots)
                          (update :file-ids conj (:id library))
                          (update :relations conj {:file-id (:id file)
                                                   :library-file-id (:id library)})))]
        (v3/export-files!
         (assoc th/*system* ::bfc/file-ids #{(:id file)}
                ::bfc/export-type :include-libraries
                ::bfc/output (io/output-stream output)))))
    (let [ids (import-bundle profile output)]
      (t/is (= 2 (count ids)))
      (t/is (empty? (mapcat #(db/query th/*system* :file-library-rel {:file-id %}) ids)))
      (t/is (empty? (mapcat #(db/query th/*system* :file-library-sync {:file-id %}) ids))))))

(t/deftest import-v1-tolerates-repeated-file-entries
  ;; Old v1 exports could list the same file twice in the package metadata:
  ;; the exporter unioned the requested files with their libraries without
  ;; deduplicating, and a file inside a library cycle is one of its own
  ;; libraries. The import must read every entry and import each file once.
  (let [profile  (th/create-profile* 1)
        lib-a    (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared true
                                     :name "Library A"})
        lib-b    (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared true
                                     :name "Library B"})
        page-id  (first (get-in lib-a [:data :pages]))
        shape-id (uuid/next)
        color-id (uuid/next)]
    (update-file!
     :file-id (:id lib-a)
     :profile-id (:id profile)
     :changes [{:type :add-color
                :color {:id color-id :name "Library color" :color "#FF0000"}}
               (assoc-in (th/add-rect-change page-id shape-id) [:obj :fills]
                         [{:fill-color "#FF0000"
                           :fill-opacity 1
                           :fill-color-ref-id color-id
                           :fill-color-ref-file (:id lib-a)}])])

    (db/insert! th/*system* :file-library-rel
                {:file-id (:id lib-a)
                 :library-file-id (:id lib-b)})
    (db/insert! th/*system* :file-library-rel
                {:file-id (:id lib-b)
                 :library-file-id (:id lib-a)})

    (let [output (tmp/tempfile :suffix ".penpot")]
      ;; exporting only lib-a repeats its id in the metadata, because it is
      ;; among its own transitive libraries
      (v1/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id lib-a)})
           (assoc ::bfc/include-libraries true))
       (io/output-stream output))

      (let [result (:file-ids (-> th/*system*
                                  (assoc ::bfc/project-id (:default-project-id profile))
                                  (assoc ::bfc/profile-id (:id profile))
                                  (assoc ::bfc/input output)
                                  (v1/import-files!)))
            rels   (mapcat #(db/query th/*system* :file-library-rel {:file-id %})
                           result)
            syncs  (mapcat #(db/query th/*system* :file-library-sync {:file-id %})
                           result)
            files  (mapv assert-initial-base result)
            file-a (some #(when (= (:name lib-a) (:name %)) %) files)
            fill   (get-in file-a [:data :pages-index page-id :objects shape-id :fills 0])]
        ;; two files: the repeated entry is imported once
        (t/is (= 2 (count result)))
        (t/is (= 2 (count (distinct result))))
        (t/is (not-any? #{(:id lib-a) (:id lib-b)} result))
        (t/is (some? file-a))
        (t/is (= color-id (:fill-color-ref-id fill)))
        (t/is (= (:id file-a) (:fill-color-ref-file fill)))
        ;; one of the two cycle edges survives the import
        (t/is (= 1 (count rels)))
        (t/is (= 1 (count syncs)))
        (t/is (= (set (map (juxt :file-id :library-file-id) syncs))
                 (set (map (juxt :file-id :library-file-id) rels))))
        ;; no imported file lists itself among its transitive libraries
        (doseq [file-id result]
          (t/is (not (contains? (bfc/get-libraries th/*system* [file-id])
                                file-id))))))))

(t/deftest export-multi-file-includes-package-relations
  (let [profile          (th/create-profile* 1)
        file             (prepare-simple-file profile)
        library          (th/create-file* 2 {:profile-id (:id profile)
                                             :project-id (:default-project-id profile)
                                             :is-shared true})
        [_ other-file other-library] (prepare-other-team 3)
        _                (th/link-file-to-library* {:file-id (:id file)
                                                    :library-id (:id library)})
        _                (th/link-file-to-library* {:file-id (:id other-file)
                                                    :library-id (:id other-library)})
        _                (th/db-insert! :file-library-rel
                                        {:file-id (:id file)
                                         :library-file-id (:id other-library)})
        output           (tmp/tempfile :suffix ".zip")]
    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file) (:id other-file)})
         (assoc ::bfc/export-type :include-libraries)
         (assoc ::bfc/output (io/output-stream output))))
    (let [rels (set (map vec (get (read-manifest output) "relations")))]
      (t/is (contains? rels [(str (:id file)) (str (:id library))]))
      (t/is (contains? rels [(str (:id other-file)) (str (:id other-library))]))
      (t/is (not (contains? rels [(str (:id file)) (str (:id other-library))]))))))

;; --- Forbidden library relations cleanup (migration candidate)
;;
;; The two statements below are the exact cleanup proposed for a future
;; migration (see tmp/CHECK-LIBRARY-RELATIONS.sql, section 6). The sync
;; rows must go first: the second statement reads file_library_rel
;; while it still contains the forbidden rows.

(def ^:private sql:delete-forbidden-library-sync
  "WITH forbidden AS (
     SELECT flr.file_id, flr.library_file_id
       FROM file_library_rel flr
       JOIN file f ON f.id = flr.file_id
       JOIN project fp ON fp.id = f.project_id
       JOIN file l ON l.id = flr.library_file_id
       JOIN project lp ON lp.id = l.project_id
      WHERE fp.team_id <> lp.team_id
         OR flr.file_id = flr.library_file_id
   )
   DELETE FROM file_library_sync fls
   USING forbidden
   WHERE fls.file_id = forbidden.file_id
     AND fls.library_file_id = forbidden.library_file_id")

(def ^:private sql:delete-forbidden-library-rel
  "WITH forbidden AS (
     SELECT flr.file_id, flr.library_file_id
       FROM file_library_rel flr
       JOIN file f ON f.id = flr.file_id
       JOIN project fp ON fp.id = f.project_id
       JOIN file l ON l.id = flr.library_file_id
       JOIN project lp ON lp.id = l.project_id
      WHERE fp.team_id <> lp.team_id
         OR flr.file_id = flr.library_file_id
   )
   DELETE FROM file_library_rel flr
   USING forbidden
   WHERE flr.file_id = forbidden.file_id
     AND flr.library_file_id = forbidden.library_file_id")

(t/deftest cleanup-deletes-forbidden-library-relations
  (let [profile    (th/create-profile* 1)
        file       (prepare-simple-file profile)
        library    (th/create-file* 2 {:profile-id (:id profile)
                                       :project-id (:default-project-id profile)
                                       :is-shared true})
        [_ victim] (prepare-victim-file 3)
        _          (th/link-file-to-library* {:file-id (:id file)
                                              :library-id (:id library)})
        _          (th/db-insert! :file-library-rel
                                  {:file-id (:id file)
                                   :library-file-id (:id victim)})
        _          (th/db-insert! :file-library-sync
                                  {:file-id (:id file)
                                   :library-file-id (:id victim)})
        _          (th/db-insert! :file-library-rel
                                  {:file-id (:id file)
                                   :library-file-id (:id file)})
        _          (th/db-insert! :file-library-sync
                                  {:file-id (:id file)
                                   :library-file-id (:id file)})]
    (t/is (= 3 (count (th/db-query :file-library-rel {:file-id (:id file)}))))
    (th/db-exec! [sql:delete-forbidden-library-sync])
    (th/db-exec! [sql:delete-forbidden-library-rel])
    (t/testing "same-team relation and its sync row survive"
      (t/is (= [{:file-id (:id file) :library-file-id (:id library)}]
               (map #(select-keys % [:file-id :library-file-id])
                    (th/db-query :file-library-rel {:file-id (:id file)}))))
      (t/is (= [{:file-id (:id file) :library-file-id (:id library)}]
               (map #(select-keys % [:file-id :library-file-id])
                    (th/db-query :file-library-sync {:file-id (:id file)})))))
    (t/testing "cross-team and self relations and their sync rows are gone"
      (t/is (empty? (th/db-query :file-library-rel {:library-file-id (:id victim)})))
      (t/is (empty? (th/db-query :file-library-sync {:library-file-id (:id victim)})))
      (t/is (empty? (th/db-query :file-library-rel {:library-file-id (:id file)})))
      (t/is (empty? (th/db-query :file-library-sync {:library-file-id (:id file)}))))))

(t/deftest file-permissions-ignore-soft-deleted
  ;; sql:file-permissions must not grant anything through a file,
  ;; project or team that is soft-deleted (GHSA-m53j-2766-6jqw: the
  ;; websocket re-check relies on this query, and the subscribe handler
  ;; additionally refuses deleted files via check-file-exists).
  (let [owner   (th/create-profile* 1 {:is-active true})
        editor  (th/create-profile* 2 {:is-active true})
        team    (th/create-team* 1 {:profile-id (:id owner)})]
    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})
    (let [project (th/create-project* 1 {:profile-id (:id editor)
                                         :team-id (:id team)})
          file    (th/create-file* 1 {:profile-id (:id editor)
                                      :project-id (:id project)})
          perms?  #(some? (bfc/get-file-permissions th/*system* (:id editor) (:id file)))
          undelete (fn [table id]
                     (db/update! th/*system* table {:deleted-at nil} {:id id}))
          soft-delete (fn [table id]
                        (db/update! th/*system* table {:deleted-at (ct/now)} {:id id}))]

      (t/testing "a live member can read the live file"
        (t/is (perms?)))

      (t/testing "a soft-deleted file grants nothing"
        (soft-delete :file (:id file))
        (t/is (nil? (bfc/get-file-permissions th/*system* (:id editor) (:id file))))
        (undelete :file (:id file))
        (t/is (perms?)))

      (t/testing "a soft-deleted project grants nothing"
        (soft-delete :project (:id project))
        (t/is (nil? (bfc/get-file-permissions th/*system* (:id editor) (:id file))))
        (undelete :project (:id project))
        (t/is (perms?)))

      (t/testing "a soft-deleted team grants nothing"
        (soft-delete :team (:id team))
        (t/is (nil? (bfc/get-file-permissions th/*system* (:id editor) (:id file))))
        (undelete :team (:id team))
        (t/is (perms?))))))

(t/deftest import-v3-adds-missing-page-root
  (let [profile  (th/create-profile* 1)
        file     (prepare-simple-file profile)
        bundle   (export-file file)
        damaged  (tmp/tempfile :suffix ".zip")
        _        (remove-zip-entries bundle damaged (str "/" uuid/zero ".json"))
        [file-id] (import-bundle profile damaged)
        imported (bfc/get-file th/*system* file-id :realize? true)
        page     (get-in imported [:data :pages-index (uuid/custom 1 1)])
        root     (get-in page [:objects uuid/zero])]
    (t/is (= :frame (:type root)))
    (t/is (= [(uuid/custom 2 1)] (:shapes root)))
    (t/is (nil? (cfv/validate-file imported {})))))

(t/deftest import-v3-keeps-existing-page-root
  (let [profile   (th/create-profile* 1)
        file      (prepare-simple-file profile)
        page-id   (uuid/custom 1 1)
        first-id  (uuid/custom 2 1)
        second-id (uuid/custom 2 2)
        ;; The new shape goes first in the root and the root gets a custom
        ;; name, so a rebuilt root would differ from the stored one.
        _         (update-file!
                   :file-id (:id file)
                   :profile-id (:id profile)
                   :revn 2
                   :vern 0
                   :changes
                   [{:type :add-obj
                     :page-id page-id
                     :id second-id
                     :parent-id uuid/zero
                     :frame-id uuid/zero
                     :index 0
                     :components-v2 true
                     :obj (cts/setup-shape
                           {:id second-id
                            :name "second"
                            :frame-id uuid/zero
                            :parent-id uuid/zero
                            :type :rect})}
                    {:type :mod-obj
                     :page-id page-id
                     :id uuid/zero
                     :operations [{:type :set :attr :name :val "Custom root"}]}])
        [file-id] (import-bundle profile (export-file file))
        imported  (bfc/get-file th/*system* file-id :realize? true)
        root      (get-in imported [:data :pages-index page-id :objects uuid/zero])]
    (t/is (= [second-id first-id] (:shapes root)))
    (t/is (= "Custom root" (:name root)))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; STORAGE OBJECT REFERENCES
;;
;; The bucket of a storage object is decided by the reference that uses
;; it, not by the label that the object carries in the file.
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- read-zip-entries
  "Return a map of entry name to bytes for the given zip file."
  [path]
  (with-open [zip (java.util.zip.ZipFile. (jio/file path))]
    (into {}
          (map (fn [^java.util.zip.ZipEntry entry]
                 [(.getName entry)
                  (with-open [stream (.getInputStream zip entry)]
                    (io/read stream))]))
          (enumeration-seq (.entries zip)))))

(defn- write-zip-entries
  "Write a new zip file with the given entries (name -> bytes or string)."
  [entries]
  (let [path (tmp/tempfile :suffix ".zip")]
    (with-open [output (java.util.zip.ZipOutputStream. (io/output-stream path))]
      (doseq [[name data] entries]
        (.putNextEntry output (java.util.zip.ZipEntry. ^String name))
        (.write output ^bytes (if (bytes? data) data (.getBytes ^String data "UTF-8")))
        (.closeEntry output)))
    path))

(defn- read-json-entry
  [data]
  (cjson/decode (String. ^bytes data "UTF-8") :key-fn cjson/read-kebab-key))

(defn- map-json-entries
  "Apply `f` to the decoded json of every entry whose name matches `path?`.
  Entries that do not match are copied as they are; when `f` returns nil the
  entry is dropped."
  [entries path? f]
  (into {}
        (keep (fn [[name data]]
                (if (path? name)
                  (when-let [result (f (read-json-entry data))]
                    [name (cjson/encode result)])
                  [name data])))
        entries))

(defn- media-entry?
  [name]
  (some? (re-matches #"files/[^/]+/media/[^/]+\.json" name)))

(defn- object-entry?
  [name]
  (some? (re-matches #"objects/[^/]+\.json" name)))

(defn- thumbnail-entry?
  [name]
  (some? (re-matches #"files/[^/]+/thumbnails/[^/]+/[^/]+/[^/]+\.json" name)))

(def ^:private real-penpot-export
  "A real penpot export: file, pages, shapes, object thumbnails and their
  png blobs."
  "backend_tests/test_files/svg-attrs-camel-case.penpot")

(defn- bundle-file-id
  "Return the id (as string) of the first file of the bundle."
  [entries]
  (->> entries
       keys
       (keep #(second (re-matches #"files/([^/]+)\.json" %)))
       first))

(defn- prepare-bundle
  "Copy the bundle at `input`, apply `f` to the decoded json of every entry
  whose name matches `path?` and add the `extra` entries (name -> data)."
  [input path? f extra]
  (-> (read-zip-entries input)
      (map-json-entries path? f)
      (merge extra)
      (write-zip-entries)))

(defn- export-to-zip
  [file-id]
  (let [output (tmp/tempfile :suffix ".zip")]
    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{file-id})
         (assoc ::bfc/export-type :detach-libraries)
         (assoc ::bfc/output output)))
    output))

(defn- import-zip
  [profile input]
  (-> th/*system*
      (assoc ::bfc/project-id (:default-project-id profile))
      (assoc ::bfc/profile-id (:id profile))
      (assoc ::bfc/team-id (:default-team-id profile))
      (assoc ::bfc/input input)
      (v3/import-files!)))

(t/deftest import-v3-does-not-inherit-deleted-at
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        params     {:profile-id (:id profile) :project-id project-id}
        first-file (th/create-file* 1 params)
        other-file (th/create-file* 2 params)
        source-ids #{(:id first-file) (:id other-file)}
        output     (tmp/tempfile :suffix ".zip")
        path       (str "files/" (:id first-file) ".json")
        deleted-at "2024-01-02T03:04:05Z"]
    (v3/export-files! (assoc th/*system*
                             ::bfc/file-ids source-ids
                             ::bfc/export-type :detach-libraries
                             ::bfc/output output))
    (let [bundle (-> (read-zip-entries output)
                     (map-json-entries #{path} #(assoc % :deleted-at deleted-at))
                     (write-zip-entries))
          result (:file-ids (import-zip profile bundle))]
      (t/is (= 2 (count result)))
      (t/is (= 2 (count (distinct result))))
      (t/is (not-any? source-ids result))
      (doseq [file-id result]
        (let [row (th/db-get :file {:id file-id} {::db/remove-deleted false})]
          (t/is (= project-id (:project-id row)))
          (t/is (nil? (:deleted-at row))))
        (assert-initial-base file-id)))))

(defn- put-image-object
  "Store a real image from the test files as a storage object."
  [storage bucket resource]
  (let [source  (th/tempfile resource)
        content (-> (sto/content source)
                    (sto/wrap-with-hash (sto/calculate-hash source)))]
    (sto/put-object! storage {::sto/content content
                              :content-type "image/jpeg"
                              :bucket bucket})))

(defn- prepare-file-with-media-object
  "Like `prepare-file-with-media` but also returns the media row and the
  storage object it points to."
  [profile]
  (let [storage (-> (:app.storage/storage th/*system*)
                    (stt/configure-storage-backend))

        sobject (put-image-object storage "file-media-object"
                                  "backend_tests/test_files/sample.jpg")

        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})

        mobj    (th/create-file-media-object* {:file-id (:id file)
                                               :is-local true
                                               :media-id (:id sobject)})]

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes [{:type :add-media :object mobj}])

    {:file    (dissoc file :data)
     :row     mobj
     :sobject sobject
     :storage storage}))

(t/deftest import-v3-ignores-storage-bucket-label
  (let [profile (th/create-profile* 1)
        {:keys [file sobject storage]} (prepare-file-with-media-object profile)
        input (export-to-zip (:id file))
        hash (sto/calculate-hash (sto/get-object-bytes storage sobject))]
    (doseq [change [(fn [entry] (dissoc entry :bucket))
                    #(assoc % :bucket nil)
                    #(assoc % :bucket "unknown-future-bucket")
                    #(assoc % :bucket {:unexpected "value"})
                    #(assoc % :bucket "file-object-thumbnail")]]
      (let [bundle (prepare-bundle input object-entry? change {})
            result (import-zip profile bundle)
            media (first (th/db-query :file-media-object
                                      {:file-id (first (:file-ids result))}))
            object (sto/get-object storage (:media-id media))]
        (t/is (= "file-media-object" (:bucket (meta object))))
        (t/is (= hash (sto/calculate-hash (sto/get-object-bytes storage object))))))))

(t/deftest resolve-storage-reference-raises-on-missing-object
  ;; A reference to a storage row that no longer exists fails loudly
  ;; instead of emitting a null that the import would reject.
  (let [out (binding [bfc/*state* (volatile! (bfc/initial-state))]
              (try
                (with-redefs [sto/get-object (fn [_ _ _] nil)]
                  (bfc/resolve-storage-reference nil (uuid/random) "file-media-object"))
                :no-error
                (catch Throwable e
                  (ex-data e))))]
    (t/is (= :internal (:type out)))
    (t/is (= :storage-object-not-found (:code out)))))

(t/deftest export-binfile-v3-falls-back-when-twin-blob-is-missing
  (let [profile (th/create-profile* 1)
        {:keys [file row storage]} (prepare-file-with-media-object profile)
        source  (put-image-object storage "file-object-thumbnail"
                                  "backend_tests/test_files/sample2.jpg")
        twin    (put-image-object storage "file-media-object"
                                  "backend_tests/test_files/sample2.jpg")
        _       (fs/delete (sto/get-object-path storage twin))
        _       (th/db-update! :file-media-object {:thumbnail-id (:id source)} {:id (:id row)})
        zip     (export-to-zip (:id file))
        entries (read-zip-entries zip)
        media   (->> entries
                     (keep (fn [[name data]]
                             (when (media-entry? name)
                               (read-json-entry data))))
                     first)
        alias   (:thumbnail-id media)
        params  (read-json-entry (get entries (str "objects/" alias ".json")))
        bytes   (get entries (str "objects/" alias ".jpg"))
        result  (import-zip profile zip)
        new-id  (first (:file-ids result))
        imported (first (th/db-query :file-media-object {:file-id new-id :deleted-at nil}))
        object  (sto/get-object storage (:thumbnail-id imported))
        hash    (sto/calculate-hash (th/tempfile "backend_tests/test_files/sample2.jpg"))]
    (t/is (not= (str (:id source)) alias))
    (t/is (not= (str (:id twin)) alias))
    (t/is (= "file-media-object" (:bucket params)))
    (t/is (= hash (sto/calculate-hash bytes)))
    (t/is (some? (:thumbnail-id imported)))
    (t/is (= "file-media-object" (:bucket (meta object))))
    (t/is (= hash (sto/calculate-hash (sto/get-object-bytes storage object))))))

(t/deftest export-binfile-v3-rejects-missing-source-blob
  (let [profile (th/create-profile* 1)
        {:keys [file row storage]} (prepare-file-with-media-object profile)
        source (put-image-object storage "file-object-thumbnail"
                                 "backend_tests/test_files/sample2.jpg")]
    (fs/delete (sto/get-object-path storage source))
    (th/db-update! :file-media-object {:thumbnail-id (:id source)} {:id (:id row)})
    (let [error (try (export-to-zip (:id file))
                     nil
                     (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (t/is (= :filesystem-object-does-not-exists (:code error))))))

(t/deftest export-resolution-caches-each-source-and-bucket
  (let [source-id (uuid/random)
        twin-id   (uuid/random)
        source    (with-meta {:id source-id :backend :fs} {:bucket "first" :hash "hash"})
        twin      (with-meta {:id twin-id :backend :fs} {:bucket "second"})
        calls     (atom {:source 0 :twin 0 :probe 0})]
    (binding [bfc/*state* (volatile! (bfc/initial-state))]
      (with-redefs [sto/get-object (fn [& _] (swap! calls update :source inc) source)
                    sto/get-object-by-hash (fn [& _] (swap! calls update :twin inc) twin)
                    sto/readable-object? (fn [& _] (swap! calls update :probe inc) true)]
        (t/is (= source-id (bfc/resolve-storage-reference nil source-id "first")))
        (t/is (= source-id (bfc/resolve-storage-reference nil source-id "first")))
        (t/is (= twin-id (bfc/resolve-storage-reference nil source-id "second")))
        (t/is (= twin-id (bfc/resolve-storage-reference nil source-id "second")))
        (t/is (= {:source 2 :twin 1 :probe 1} @calls))))))

(t/deftest export-resolution-propagates-twin-probe-errors
  (let [source-id (uuid/random)
        source    (with-meta {:id source-id :backend :fs} {:bucket "first" :hash "hash"})
        twin      {:id (uuid/random) :backend :fs}]
    (binding [bfc/*state* (volatile! (bfc/initial-state))]
      (with-redefs [sto/get-object (fn [& _] source)
                    sto/get-object-by-hash (fn [& _] twin)
                    sto/readable-object? (fn [& _] (throw (ex-info "backend failure" {})))]
        (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"backend failure"
                                (bfc/resolve-storage-reference nil source-id "second")))
        (t/is (empty? (:storage-aliases @bfc/*state*)))))))

(t/deftest export-resolution-caches-missing-twin-alias
  (let [source-id (uuid/random)
        source    (with-meta {:id source-id :backend :fs} {:bucket "first" :hash "hash"})
        twin      {:id (uuid/random) :backend :fs}
        calls     (atom 0)]
    (binding [bfc/*state* (volatile! (bfc/initial-state))]
      (with-redefs [sto/get-object (fn [& _] source)
                    sto/get-object-by-hash (fn [& _] twin)
                    sto/readable-object? (fn [& _] (swap! calls inc) false)]
        (let [alias (bfc/resolve-storage-reference nil source-id "second")]
          (t/is (not= source-id alias))
          (t/is (= alias (bfc/resolve-storage-reference nil source-id "second")))
          (t/is (= 1 @calls))
          (t/is (= source-id (get-in @bfc/*state* [:storage-aliases alias :source-id]))))))))

(t/deftest export-binfile-v3-normalizes-cross-bucket-reference
  ;; A reference that points to an object of the wrong bucket is exported
  ;; pointing to the alive object with the same content, so the bundle does
  ;; not carry the incoherence.
  (let [profile (th/create-profile* 1)
        {:keys [file row sobject storage]} (prepare-file-with-media-object profile)

        ;; the same real image, stored with the wrong bucket
        foreign (put-image-object storage "file-object-thumbnail"
                                  "backend_tests/test_files/sample.jpg")

        _       (th/db-update! :file-media-object {:thumbnail-id (:id foreign)} {:id (:id row)})
        entries (read-zip-entries (export-to-zip (:id file)))
        media   (->> entries
                     (keep (fn [[name data]]
                             (when (media-entry? name)
                               (read-json-entry data))))
                     first)]

    (t/is (some? media))
    (t/is (not= (str (:id foreign)) (:thumbnail-id media)))
    (t/is (= (str (:id sobject)) (:thumbnail-id media)))
    (t/is (not (contains? entries (str "objects/" (:id foreign) ".json"))))))

(t/deftest export-binfile-v3-emits-a-copy-without-twin
  ;; When there is no alive object with the same content and the required
  ;; bucket, the export emits a copy of the object with that bucket.
  (let [profile (th/create-profile* 1)
        {:keys [file row storage]} (prepare-file-with-media-object profile)

        ;; a different real image, stored with the wrong bucket
        foreign (put-image-object storage "file-object-thumbnail"
                                  "backend_tests/test_files/sample2.jpg")

        _       (th/db-update! :file-media-object {:thumbnail-id (:id foreign)} {:id (:id row)})
        entries (read-zip-entries (export-to-zip (:id file)))
        media   (->> entries
                     (keep (fn [[name data]]
                             (when (media-entry? name)
                               (read-json-entry data))))
                     first)
        thumb   (:thumbnail-id media)
        params  (read-json-entry (get entries (str "objects/" thumb ".json")))]

    (t/is (some? media))
    (t/is (not= (str (:id foreign)) thumb))
    (t/is (= "file-media-object" (:bucket params)))
    (t/is (= (alength ^bytes (io/read (io/input-stream (th/tempfile "backend_tests/test_files/sample2.jpg"))))
             (alength ^bytes (get entries (str "objects/" thumb ".jpg")))))))

(t/deftest export-binfile-v3-emits-a-single-copy-per-bucket
  ;; Two references of the same bucket sharing one wrong-bucket object
  ;; resolve to the same emitted copy, not to one copy each.
  (let [profile (th/create-profile* 1)
        {:keys [file row storage]} (prepare-file-with-media-object profile)

        ;; a different real image, stored with the wrong bucket
        foreign (put-image-object storage "file-object-thumbnail"
                                  "backend_tests/test_files/sample2.jpg")

        _       (th/db-update! :file-media-object
                               {:media-id (:id foreign)
                                :thumbnail-id (:id foreign)}
                               {:id (:id row)})
        entries (read-zip-entries (export-to-zip (:id file)))
        media   (->> entries
                     (keep (fn [[name data]]
                             (when (media-entry? name)
                               (read-json-entry data))))
                     first)
        copies  (filter object-entry? (keys entries))]

    (t/is (some? media))
    (t/is (= (:media-id media) (:thumbnail-id media)))
    (t/is (not= (str (:id foreign)) (:media-id media)))
    (t/is (= 1 (count copies)))
    (t/is (= (str "objects/" (:media-id media) ".json")
             (first copies)))))

(t/deftest export-import-binfile-v3-round-trips-emitted-copy
  ;; End to end of the issue case: a reference to a wrong-bucket object
  ;; without a live twin exports an alias copy and imports it back as an
  ;; object of the required bucket, with identical content.
  (let [profile (th/create-profile* 1)
        {:keys [file row storage]} (prepare-file-with-media-object profile)

        foreign (put-image-object storage "file-object-thumbnail"
                                  "backend_tests/test_files/sample2.jpg")

        _       (sto/del-object! storage (:id foreign))
        _       (th/db-update! :file-media-object {:thumbnail-id (:id foreign)} {:id (:id row)})
        result  (import-zip profile (export-to-zip (:id file)))
        new-id  (first (:file-ids result))
        media   (first (th/db-query :file-media-object {:file-id new-id :deleted-at nil}))
        backend (-> (:app.storage/storage th/*system*)
                    (stt/configure-storage-backend))
        obj1    (sto/get-object backend (:media-id media))
        obj2    (sto/get-object backend (:thumbnail-id media))
        sample1 (io/read (io/input-stream (th/tempfile "backend_tests/test_files/sample.jpg")))
        sample2 (io/read (io/input-stream (th/tempfile "backend_tests/test_files/sample2.jpg")))]

    (t/is (= 1 (count (:file-ids result))))
    (t/is (nil? (sto/get-object storage (:id foreign))))
    (t/is (some? (sto/get-object storage (:id foreign) {:include-deleted? true})))
    (t/is (some? media))
    (t/is (some? obj1))
    (t/is (some? obj2))
    (t/is (= "file-media-object" (:bucket (meta obj1))))
    (t/is (= "file-media-object" (:bucket (meta obj2))))
    (t/is (= (sto/calculate-hash sample1)
             (sto/calculate-hash (sto/get-object-bytes backend obj1))))
    (t/is (= (sto/calculate-hash sample2)
             (sto/calculate-hash (sto/get-object-bytes backend obj2))))))

(t/deftest import-binfile-v3-rejects-undefined-storage-reference
  ;; A reference to an object that the bundle does not contain must be
  ;; rejected: it would end up dangling or pointing to an object of another
  ;; file.
  (let [profile  (th/create-profile* 1)
        input    (th/tempfile real-penpot-export)
        file-id  (bundle-file-id (read-zip-entries input))
        media-id (uuid/random)
        entry    {:id media-id
                  :name "sample"
                  :width 100
                  :height 100
                  :mtype "image/png"
                  :is-local true
                  :media-id (uuid/random)}
        bundle   (prepare-bundle input media-entry? identity
                                 {(str "files/" file-id "/media/" media-id ".json")
                                  (cjson/encode entry)})
        out      (try
                   (import-zip profile bundle)
                   :no-error
                   (catch Throwable e
                     (or (ex-data e) (some-> (ex-cause e) ex-data))))]

    (t/is (= :validation (:type out)))
    (t/is (= :inconsistent-penpot-file (:code out)))))

(t/deftest import-binfile-v3-does-not-store-unreferenced-objects
  ;; Objects that no reference uses are not persisted.
  (let [profile (th/create-profile* 1)
        input   (th/tempfile real-penpot-export)
        png     (th/tempfile "backend_tests/test_files/sample.png")
        blob    (io/read (io/input-stream png))
        junk-id (uuid/random)
        bundle  (prepare-bundle input (constantly false) identity
                                {(str "objects/" junk-id ".json")
                                 (cjson/encode {:id junk-id
                                                :size (alength ^bytes blob)
                                                :content-type "image/png"
                                                :bucket "file-thumbnail"
                                                :hash (sto/calculate-hash png)})
                                 (str "objects/" junk-id ".png")
                                 blob})]

    (import-zip profile bundle)

    (t/is (empty? (th/db-exec! ["select id from storage_object where metadata->>'bucket' = ? or metadata->>'~:bucket' = ?"
                                "file-thumbnail" "file-thumbnail"])))))

(t/deftest import-binfile-v1-stores-objects-per-reference
  ;; The legacy importer stores every object with the bucket required by the
  ;; reference that uses it, and resolves each reference with its own object.
  ;; The legacy format carries no bucket labels, so one object shared by a
  ;; media thumbnail and by an object thumbnail has to be split in two.
  (let [profile (th/create-profile* 1)
        {:keys [file row sobject]} (prepare-file-with-media-object profile)

        _      (th/db-update! :file-media-object
                              {:thumbnail-id (:id sobject)}
                              {:id (:id row)})

        _      (th/db-insert! :file-tagged-object-thumbnail
                              {:file-id (:id file)
                               :object-id (thc/fmt-object-id {:file-id (:id file)
                                                              :page-id (uuid/random)
                                                              :frame-id (uuid/random)})
                               :tag "frame"
                               :media-id (:id sobject)})

        output (tmp/tempfile :suffix ".penpot")]

    (v1/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/embed-assets false)
         (assoc ::bfc/include-libraries false))
     (io/output-stream output))

    (let [result  (-> th/*system*
                      (assoc ::bfc/project-id (:default-project-id profile))
                      (assoc ::bfc/profile-id (:id profile))
                      (assoc ::bfc/input output)
                      (v1/import-files!))
          new-id  (first (:file-ids result))
          media   (first (th/db-query :file-media-object {:file-id new-id :deleted-at nil}))
          thumb   (first (bfc/get-file-object-thumbnails th/*system* new-id))
          storage (-> (:app.storage/storage th/*system*)
                      (stt/configure-storage-backend))
          obj1    (sto/get-object storage (:media-id media))
          obj2    (sto/get-object storage (:media-id thumb))]

      (t/is (= 1 (count (:file-ids result))))
      (t/is (some? media))
      (t/is (some? thumb))
      (t/is (not= (:id obj1) (:id obj2)))
      (t/is (= "file-media-object" (:bucket (meta obj1))))
      (t/is (= "file-object-thumbnail" (:bucket (meta obj2))))
      (t/is (= (sto/calculate-hash (sto/get-object-bytes storage obj1))
               (sto/calculate-hash (sto/get-object-bytes storage obj2)))))))

(t/deftest import-binfile-v3-splits-object-shared-by-two-buckets
  ;; A media object that references an object of the `file-object-thumbnail`
  ;; bucket (the shape found in production) is imported storing the object
  ;; once per bucket, and each reference points to its own object.
  (let [profile  (th/create-profile* 1)
        input    (th/tempfile real-penpot-export)
        entries  (read-zip-entries input)
        file-id  (bundle-file-id entries)

        ;; a storage object that is already referenced by an object thumbnail
        original-thumb (->> entries
                            (keep (fn [[name data]]
                                    (when (thumbnail-entry? name)
                                      (read-json-entry data))))
                            first)
        shared   (:media-id original-thumb)

        media-id (uuid/random)
        entry    {:id media-id
                  :name "sample"
                  :width 100
                  :height 100
                  :mtype "image/png"
                  :is-local true
                  :media-id shared}
        bundle   (prepare-bundle input media-entry? identity
                                 {(str "files/" file-id "/media/" media-id ".json")
                                  (cjson/encode entry)})

        result   (import-zip profile bundle)
        new-id   (first (:file-ids result))
        media    (first (th/db-query :file-media-object {:file-id new-id :deleted-at nil}))
        thumb    (first (th/db-query :file-tagged-object-thumbnail
                                     {:file-id new-id
                                      :tag (:tag original-thumb)
                                      :object-id (thc/fmt-object-id (assoc original-thumb :file-id new-id))}))
        storage  (-> (:app.storage/storage th/*system*)
                     (stt/configure-storage-backend))
        obj1     (sto/get-object storage (:media-id media))
        obj2     (sto/get-object storage (:media-id thumb))]

    (t/is (some? shared))
    (t/is (= 1 (count (:file-ids result))))
    (t/is (some? media))
    (t/is (some? thumb))
    (t/is (some? obj1))
    (t/is (some? obj2))
    (t/is (not= (:id obj1) (:id obj2)))
    (t/is (= "file-media-object" (:bucket (meta obj1))))
    (t/is (= "file-object-thumbnail" (:bucket (meta obj2))))
    (t/is (= (sto/calculate-hash (sto/get-object-bytes storage obj1))
             (sto/calculate-hash (sto/get-object-bytes storage obj2))))))

(defn- v1-sobjects-input
  "Build a minimal :v1/sobjects section body: an ids vector followed by
  one (uuid, metadata, blob) triple per id, using the same writers the
  exporter uses."
  [objects]
  (let [baos (java.io.ByteArrayOutputStream.)
        out  (io/data-output-stream baos)]
    (binding [v1/*position* (atom 0)]
      (v1/write-obj! out (mapv :id objects))
      (doseq [{:keys [id meta blob]} objects]
        (v1/write-uuid! out id)
        (v1/write-obj! out meta)
        (v1/write-stream! out (java.io.ByteArrayInputStream. ^bytes blob) (alength ^bytes blob))))
    (io/input-stream (.toByteArray baos))))

(defn- read-v1-sobjects
  "Run the :v1/sobjects import section over `objects` with the given
  media and thumbnail rows and file-id index already in the state."
  [objects media thumbnails index]
  (let [input (v1-sobjects-input objects)]
    (db/tx-run! th/*system*
                (fn [system]
                  (let [cfg (assoc system
                                   ::bfc/timestamp (ct/now)
                                   ::bfc/input (io/data-input-stream input)
                                   ::v1/section :v1/sobjects)]
                    (binding [bfc/*state* (volatile! {:media media
                                                      :thumbnails thumbnails
                                                      :index index})
                              v1/*position* (atom 0)]
                      (v1/read-section cfg)))))))

(defn- count-storage-objects
  []
  (-> (th/db-exec! ["select count(*) as n from storage_object"])
      first
      :n))

(t/deftest import-binfile-v1-does-not-store-unreferenced-objects
  ;; Objects that no reference uses are not persisted.
  (let [blob   (.getBytes "unreferenced-blob" "UTF-8")
        before (count-storage-objects)]
    (read-v1-sobjects [{:id (uuid/random)
                        :meta {:content-type "image/png"}
                        :blob blob}]
                      []
                      []
                      {})
    (t/is (= before (count-storage-objects)))))

(t/deftest import-binfile-v1-rejects-undefined-storage-reference
  ;; A reference to an object that the section does not contain must be
  ;; rejected instead of dangling.
  (let [file-id    (uuid/random)
        media-item {:id (uuid/random)
                    :file-id file-id
                    :media-id (uuid/random)}
        out        (try
                     (read-v1-sobjects [] [media-item] [] {file-id (uuid/random)})
                     :no-error
                     (catch Throwable e
                       (or (ex-data e) (some-> (ex-cause e) ex-data))))]
    (t/is (= :validation (:type out)))
    (t/is (= :inconsistent-penpot-file (:code out)))))
