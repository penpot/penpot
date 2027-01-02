;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.binfile-test
  "Internal binfile test, no RPC involved"
  (:require
   [app.binfile.cleaner :as cleaner]
   [app.binfile.common :as bfc]
   [app.binfile.v1 :as v1]
   [app.binfile.v3 :as v3]
   [app.common.data :as d]
   [app.common.features :as cfeat]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.comp-processors :as cfcp]
   [app.common.files.migrations :as fmg]
   [app.common.files.page-chunks :as pc]
   [app.common.files.shape-compact :as fsc]
   [app.common.files.swap-slots :as cfss]
   [app.common.files.tokens :as cfo]
   [app.common.files.validate :as cfv]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.json :as cjson]
   [app.common.logic.shapes :as cls]
   [app.common.math :as mth]
   [app.common.pprint :as pp]
   [app.common.schema :as sm]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.test-helpers.texts :as cthtx]
   [app.common.thumbnails :as thc]
   [app.common.time :as ct]
   [app.common.types.component :as ctk]
   [app.common.types.page :as ctp]
   [app.common.types.shape :as cts]
   [app.common.types.token :as cto]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.features.file-lifecycle :as lifecycle]
   [app.features.file-migrations :as fmigr]
   [app.features.file-snapshots :as fsnap]
   [app.http.errors :as http-errors]
   [app.nitrate :as nitrate]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.binfile :as binfile]
   [app.rpc.commands.files :as files]
   [app.storage :as sto]
   [app.storage.tmp :as tmp]
   [app.tasks.export-binfile :as export-job]
   [app.tasks.purge-file :as purge]
   [app.util.events :as events]
   [backend-tests.helpers :as th]
   [backend-tests.storage-test :as stt]
   [clojure.data.json :as json]
   [clojure.java.io :as jio]
   [clojure.string :as cstr]
   [clojure.test :as t]
   [cuerdas.core :as str]
   [datoteka.fs :as fs]
   [datoteka.io :as io]
   [yetti.response :as yres])
  (:import
   com.github.luben.zstd.ZstdInputStream
   com.github.luben.zstd.ZstdOutputStream
   java.io.ByteArrayInputStream
   java.io.ByteArrayOutputStream
   java.io.DataInputStream
   java.io.DataOutputStream
   java.io.OutputStreamWriter
   java.io.Writer
   java.util.zip.Deflater
   java.util.zip.ZipEntry
   java.util.zip.ZipFile
   java.util.zip.ZipInputStream
   java.util.zip.ZipOutputStream))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(t/deftest plugin-data-cleaning-preserves-unrelated-content
  (let [plugin-data {:shared/test {"key" "secret"}}
        shape       {:plugin-data plugin-data
                     :content {:plugin-data "ordinary content"}}
        data        {:plugin-data plugin-data
                     :pages-index {1 {:plugin-data plugin-data :objects {2 shape}}}
                     :components {3 {:plugin-data plugin-data :objects {4 shape}}}
                     :colors {5 {:plugin-data plugin-data :name "color"}}
                     :typographies {6 {:plugin-data plugin-data :name "type"}}}
        cleaned     (cleaner/remove-file-plugin-data data)]
    (t/is (not (contains? cleaned :plugin-data)))
    (t/is (not (contains? (get-in cleaned [:pages-index 1]) :plugin-data)))
    (t/is (not (contains? (get-in cleaned [:pages-index 1 :objects 2]) :plugin-data)))
    (t/is (not (contains? (get-in cleaned [:components 3]) :plugin-data)))
    (t/is (not (contains? (get-in cleaned [:components 3 :objects 4]) :plugin-data)))
    (t/is (not (contains? (get-in cleaned [:colors 5]) :plugin-data)))
    (t/is (not (contains? (get-in cleaned [:typographies 6]) :plugin-data)))
    (t/is (= "ordinary content" (get-in cleaned [:pages-index 1 :objects 2 :content :plugin-data])))
    (t/is (= plugin-data (:plugin-data data)))))

(def ^:private update-file! th/update-file!)
(t/deftest sync-does-not-recreate-an-unlinked-relation
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        library (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true})
        edge    {:file-id (:id file) :library-file-id (:id library)}]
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
    (t/is (nil? (th/db-get :file-library-sync edge)))))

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
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (lifecycle/lock-team-library-links conn (:default-team-id profile))
                  (db/delete! conn :file-library-sync edge)
                  (db/delete! conn :file-library-rel edge)
                  (try
                    (db/tx-run! th/*system*
                                (fn [{:keys [::db/conn]}]
                                  (bfc/upsert-file-library-sync!
                                   conn (assoc edge :synced-at (ct/now)))))
                    (catch java.sql.SQLTransientException _
                      (reset! blocked true)))))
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
    (t/is (= (:id snapshot) (:base-source-change-id revision)))
    (t/is (= 0 (:vern revision)))
    (t/is (= file-id (get-in live [:data :id])))
    (t/is (= (:data live) (:data saved)))
    (t/is (= (:version live) (:version saved)))
    (t/is (= (:features live) (:features saved)))
    (t/is (seq migrations))
    (t/is (= (vec migrations) (vec (:migrations saved))))
    live))

(defn- prepare-simple-file
  ([profile] (prepare-simple-file profile 1))
  ([profile idx] (prepare-simple-file profile idx {}))
  ([profile idx {:keys [file-id page-id shape-id]
                 :or {page-id (uuid/custom 1 1) shape-id (uuid/custom 2 1)}}]
   (let [page-id-2 (uuid/custom 1 2)
         file      (th/create-file* idx (cond-> {:profile-id (:id profile)
                                                 :project-id (:default-project-id profile)
                                                 :is-shared false}
                                          file-id (assoc :id file-id)))]
     (update-file!
      :file-id (:id file)
      :profile-id (:id profile)
      :revn 0
      :vern 0
      :changes
      [{:type :add-page
        :name "test 1"
        :id page-id}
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
        :page-id page-id
        :id shape-id
        :parent-id uuid/zero
        :frame-id uuid/zero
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
  [file & {:keys [include-libraries preceding-file-id variant]}]
  (let [output (tmp/tempfile :suffix ".zip")
        ids    (if preceding-file-id
                 (d/ordered-set preceding-file-id (:id file))
                 #{(:id file)})]
    (v3/export-files!
     (cond-> (-> th/*system*
                 (assoc ::bfc/file-ids ids)
                 (assoc ::bfc/output (io/output-stream output)))
       variant
       (assoc ::bfc/variant variant)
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

(defn- add-plugin-data-to-simple-file
  [profile file]
  (update-file!
   :profile-id (:id profile)
   :file-id (:id file)
   :changes [{:type :add-color :color {:id (uuid/custom 5 1) :name "color" :color "#FF0000"}}
             {:type :add-typography
              :typography {:id (uuid/custom 5 2) :name "type" :font-id "source-sans-pro"
                           :font-family "Source Sans Pro" :font-variant-id "regular"
                           :font-size "16" :font-weight "400" :font-style "normal"
                           :line-height "1.4" :letter-spacing "0" :text-transform "none"}}
             {:type :add-component :id (uuid/custom 5 3) :name "component" :path ""
              :main-instance-id (uuid/custom 2 1) :main-instance-page (uuid/custom 1 1)}
             {:type :set-plugin-data :object-type :file
              :namespace :shared/test :key "key" :value "file-secret"}
             {:type :set-plugin-data :object-type :page :object-id (uuid/custom 1 1)
              :namespace :shared/test :key "key" :value "page-secret"}
             {:type :set-plugin-data :object-type :shape :page-id (uuid/custom 1 1)
              :object-id (uuid/custom 2 1)
              :namespace :shared/test :key "key" :value "shape-secret"}
             {:type :set-plugin-data :object-type :color :object-id (uuid/custom 5 1)
              :namespace :shared/test :key "key" :value "color-secret"}
             {:type :set-plugin-data :object-type :typography :object-id (uuid/custom 5 2)
              :namespace :shared/test :key "key" :value "typography-secret"}
             {:type :set-plugin-data :object-type :component :object-id (uuid/custom 5 3)
              :namespace :shared/test :key "key" :value "component-secret"}])
  (update-file!
   :profile-id (:id profile)
   :file-id (:id file)
   :changes (mapv #(assoc % :type :set-plugin-data
                          :namespace (keyword "plugin" "12345678-1234-8123-8123-123456789abc")
                          :key "key" :value "private-secret")
                  [{:object-type :file}
                   {:object-type :page :object-id (uuid/custom 1 1)}
                   {:object-type :shape :page-id (uuid/custom 1 1) :object-id (uuid/custom 2 1)}
                   {:object-type :color :object-id (uuid/custom 5 1)}
                   {:object-type :typography :object-id (uuid/custom 5 2)}
                   {:object-type :component :object-id (uuid/custom 5 3)}])))

(defn- prepare-linked-plugin-data-files
  [profile]
  (let [file    (prepare-simple-file profile 1)
        library (prepare-simple-file profile 2)]
    (th/db-update! :file {:is-shared true} {:id (:id library)})
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id library)})
    (doseq [item [file library]]
      (add-plugin-data-to-simple-file profile item)
      ;; Deleted components retain their main-instance shapes in :objects.
      (update-file! :profile-id (:id profile)
                    :file-id (:id item)
                    :changes [{:type :del-component :id (uuid/custom 5 3)}]))
    [file library]))

(defn- assert-simple-file-without-plugin-data
  [file-id]
  (let [data      (:data (bfc/get-file th/*system* file-id {:realize? true}))
        component (get-in data [:components (uuid/custom 5 3)])
        shape     (get-in component [:objects (uuid/custom 2 1)])]
    (t/is (not (contains? data :plugin-data)))
    (t/is (not (contains? (get-in data [:pages-index (uuid/custom 1 1)]) :plugin-data)))
    (t/is (not (contains? (get-in data [:pages-index (uuid/custom 1 1)
                                        :objects (uuid/custom 2 1)]) :plugin-data)))
    (t/is (= "image" (get-in data [:pages-index (uuid/custom 1 1)
                                   :objects (uuid/custom 2 1) :name])))
    (t/is (some? (get-in data [:colors (uuid/custom 5 1)])))
    (t/is (some? (get-in data [:typographies (uuid/custom 5 2)])))
    (t/is (some? component))
    (doseq [family [:colors :typographies :components]
            object (vals (get data family))]
      (t/is (not (contains? object :plugin-data))))
    (t/is (some? shape))
    (t/is (= "image" (:name shape)))
    (t/is (not (contains? shape :plugin-data)))))

(defn- assert-imported-library-relation
  [file-ids]
  (let [ids  (set file-ids)
        rels (mapcat #(db/query th/*system* :file-library-rel {:file-id %}) file-ids)
        names (into {} (map (fn [id] [id (:name (th/db-get :file {:id id}))])) file-ids)]
    (t/is (= 2 (count ids)))
    (t/is (= 1 (count rels)))
    (t/is (= ids (set (mapcat (juxt :file-id :library-file-id) rels))))
    (t/is (= #{"file1"} (set (map (comp names :file-id) rels))))
    (t/is (= #{"file2"} (set (map (comp names :library-file-id) rels))))))

(defn- check-plugin-data-export
  [variant]
  (let [profile (th/create-profile* 1)
        [file library] (prepare-linked-plugin-data-files profile)
        component-payloads (atom 0)
        output  (tmp/tempfile :suffix ".zip")]
    (v3/export-files! (-> th/*system*
                          (assoc ::bfc/file-ids #{(:id file)})
                          (assoc ::bfc/export-type :include-libraries)
                          (assoc ::bfc/variant variant)
                          (assoc ::bfc/output (io/output-stream output))))
    (with-open [zip (ZipFile. (fs/file output))]
      (doseq [entry (enumeration-seq (.entries zip))]
        (let [name (.getName ^ZipEntry entry)]
          (when (or (str/ends-with? name ".json") (str/ends-with? name ".json.zstd"))
            (with-open [raw (.getInputStream zip entry)
                        input (if (str/ends-with? name ".zstd") (ZstdInputStream. raw) raw)]
              (let [text (slurp input)]
                (when (and (str/includes? name "/components/")
                           (str/includes? text "\"objects\"")
                           (str/includes? text "\"image\""))
                  (swap! component-payloads inc))
                (t/is (not (str/includes? text "page-secret")))
                (t/is (not (str/includes? text "shape-secret")))
                (t/is (not (str/includes? text "file-secret")))
                (t/is (not (str/includes? text "color-secret")))
                (t/is (not (str/includes? text "typography-secret")))
                (t/is (not (str/includes? text "component-secret")))
                (t/is (not (str/includes? text "private-secret")))))))))
    (t/is (= 2 @component-payloads))
    (doseq [item [file library]]
      (let [original (:data (bfc/get-file th/*system* (:id item) {:realize? true}))]
        (t/is (= "page-secret" (get-in original [:pages-index (uuid/custom 1 1)
                                                 :plugin-data :shared/test "key"])))
        (t/is (= "shape-secret" (get-in original [:components (uuid/custom 5 3)
                                                  :objects (uuid/custom 2 1)
                                                  :plugin-data :shared/test "key"])))
        (t/is (= "private-secret" (get-in original [:components (uuid/custom 5 3)
                                                    :objects (uuid/custom 2 1)
                                                    :plugin-data (keyword "plugin" "12345678-1234-8123-8123-123456789abc") "key"])))))))

(t/deftest export-verbose-excludes-plugin-data
  (check-plugin-data-export :verbose))

(t/deftest export-compact-excludes-plugin-data
  (check-plugin-data-export :compact))

(t/deftest export-compact-zstd-excludes-plugin-data
  (check-plugin-data-export :compact-zstd))

(t/deftest import-v1-excludes-plugin-data
  (let [profile (th/create-profile* 1)
        [file _library] (prepare-linked-plugin-data-files profile)
        output  (tmp/tempfile :suffix ".penpot")]
    (v1/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)} ::bfc/include-libraries true)
                      (io/output-stream output))
    (let [result (v1/import-files! (assoc th/*system*
                                          ::bfc/project-id (:default-project-id profile)
                                          ::bfc/profile-id (:id profile)
                                          ::bfc/input output))]
      (t/is (= 2 (count (:file-ids result))))
      (assert-imported-library-relation (:file-ids result))
      (doseq [file-id (:file-ids result)]
        (assert-simple-file-without-plugin-data file-id)))))

(defn- add-malformed-component-plugin-data
  [component]
  (-> component
      (assoc "pluginData" ["invalid"])
      (update "objects"
              (fn [objects]
                (into {} (map (fn [[id shape]]
                                [id (assoc shape "pluginData" ["invalid"])]))
                      objects)))))

(defn- add-legacy-plugin-data
  [source target file-id legacy-json]
  (with-open [zip (ZipFile. (fs/file source))
              out (ZipOutputStream. (io/output-stream target))]
    (doseq [entry (enumeration-seq (.entries zip))]
      (let [path (.getName ^ZipEntry entry)]
        (.putNextEntry out (ZipEntry. path))
        (if (or (re-matches #"files/[^/]+/pages/[^/]+(?:/[^/]+)?\.json" path)
                (re-matches #"files/[^/]+/components/[^/]+\.json" path))
          (let [object (-> (slurp (.getInputStream zip entry))
                           (json/read-str)
                           (cond-> (str/includes? path "/components/")
                             (add-malformed-component-plugin-data))
                           (assoc "pluginData" ["invalid" "plugin data"]))]
            (.write out (.getBytes (json/write-str object) "UTF-8")))
          (with-open [input (.getInputStream zip entry)]
            (io/copy input out)))
        (.closeEntry out)))
    (.putNextEntry out (ZipEntry. (str "files/" file-id "/plugin-data.json")))
    (.write out (.getBytes ^String legacy-json "UTF-8"))
    (.closeEntry out)))

(t/deftest import-v3-discards-malformed-entity-and-legacy-plugin-data
  (let [profile  (th/create-profile* 1)
        [file _library] (prepare-linked-plugin-data-files profile)
        exported (export-file file :include-libraries true)
        crafted  (tmp/tempfile :suffix ".zip")]
    (add-legacy-plugin-data exported crafted (:id file) "[\"invalid\"]")
    (let [file-ids (import-bundle profile crafted)]
      (t/is (= 2 (count file-ids)))
      (assert-imported-library-relation file-ids)
      (doseq [file-id file-ids]
        (assert-simple-file-without-plugin-data file-id)))))

(t/deftest import-v3-enforces-limits-on-discarded-plugin-data
  (let [profile  (th/create-profile* 1)
        file     (prepare-simple-file profile)
        exported (export-file file)
        crafted  (tmp/tempfile :suffix ".zip")]
    (add-legacy-plugin-data exported crafted (:id file) (json/write-str (apply str (repeat 10000 "x"))))
    (let [cfg (assoc th/*system*
                     ::bfc/project-id (:default-project-id profile)
                     ::bfc/team-id (:default-team-id profile)
                     ::bfc/profile-id (:id profile)
                     ::bfc/input crafted
                     ::bfc/import-max-text-entry-size 5000)
          result (try
                   (v3/import-files! cfg)
                   nil
                   (catch Throwable cause
                     (or (ex-data cause) (some-> cause ex-cause ex-data))))]
      (t/is (= :binfile-text-entry-too-large (:code result))))))

(t/deftest import-v3-counts-discarded-plugin-data-toward-total-limit
  (let [profile  (th/create-profile* 1)
        file     (prepare-simple-file profile)
        exported (export-file file)
        crafted  (tmp/tempfile :suffix ".zip")
        path     (str "files/" (:id file) "/plugin-data.json")
        cfg      (assoc th/*system*
                        ::bfc/project-id (:default-project-id profile)
                        ::bfc/team-id (:default-team-id profile)
                        ::bfc/profile-id (:id profile)
                        ::bfc/import-max-text-entry-size 20000
                        ::bfc/import-max-text-total-size 9000)]
    (add-legacy-plugin-data exported crafted (:id file) (json/write-str (apply str (repeat 10000 "x"))))
    (t/is (= 1 (count (:file-ids (v3/import-files! (assoc cfg ::bfc/input exported))))))
    (let [result (try
                   (v3/import-files! (assoc cfg ::bfc/input crafted))
                   nil
                   (catch Throwable cause
                     (or (ex-data cause) (some-> cause ex-cause ex-data))))]
      (t/is (= :binfile-text-total-too-large (:code result)))
      (t/is (= path (:path result))))))

(t/deftest import-v3-rejects-invalid-json-in-discarded-plugin-data
  (let [profile  (th/create-profile* 1)
        file     (prepare-simple-file profile)
        exported (export-file file)
        crafted  (tmp/tempfile :suffix ".zip")]
    (add-legacy-plugin-data exported crafted (:id file) "{invalid")
    (t/is (thrown? Exception (import-bundle profile crafted)))))

(defn- add-compact-plugin-data
  [source target]
  (with-open [zip (ZipFile. (fs/file source))
              out (ZipOutputStream. (io/output-stream target))]
    (doseq [entry (enumeration-seq (.entries zip))]
      (let [path       (.getName ^ZipEntry entry)
            page?      (re-matches #"files/[^/]+/pages/[^/]+\.json" path)
            component? (str/includes? path "/components/chunks/")
            chunk?     (or (re-matches #"files/[^/]+/pages/[^/]+/chunks/[0-9]+\.json(?:\.zstd)?" path)
                           (re-matches #"files/[^/]+/(?:colors|typographies|components)/chunks/[0-9]+\.json(?:\.zstd)?" path))
            compressed (str/ends-with? path ".zstd")]
        (.putNextEntry out (ZipEntry. path))
        (if (or page? chunk?)
          (let [text (with-open [raw (.getInputStream zip entry)
                                 input (if compressed (ZstdInputStream. raw) raw)]
                       (slurp input))
                text (if page?
                       (json/write-str (assoc (json/read-str text) "pluginData" ["invalid"]))
                       (->> (cstr/split-lines text)
                            (map (fn [line]
                                   (let [[id shape] (json/read-str line)]
                                     (json/write-str [id (if component?
                                                           (add-malformed-component-plugin-data shape)
                                                           (assoc shape "pluginData" ["invalid"]))]))))
                            (cstr/join "\n")))
                bytes (.getBytes ^String text "UTF-8")]
            (if compressed
              (let [buffer (ByteArrayOutputStream.)]
                (with-open [zstd (ZstdOutputStream. buffer)]
                  (.write zstd bytes))
                (.write out (.toByteArray buffer)))
              (.write out bytes)))
          (with-open [input (.getInputStream zip entry)]
            (io/copy input out)))
        (.closeEntry out)))))

(defn- check-compact-plugin-data-import
  [variant]
  (let [profile  (th/create-profile* 1)
        [file _library] (prepare-linked-plugin-data-files profile)
        exported (tmp/tempfile :suffix ".zip")
        crafted  (tmp/tempfile :suffix ".zip")]
    (v3/export-files! (assoc th/*system*
                             ::bfc/file-ids #{(:id file)}
                             ::bfc/export-type :include-libraries
                             ::bfc/variant variant
                             ::bfc/output (io/output-stream exported)))
    (add-compact-plugin-data exported crafted)
    (let [file-ids (import-bundle profile crafted)]
      (t/is (= 2 (count file-ids)))
      (assert-imported-library-relation file-ids)
      (doseq [file-id file-ids]
        (assert-simple-file-without-plugin-data file-id)))))

(t/deftest import-compact-discards-malformed-plugin-data
  (check-compact-plugin-data-import :compact))

(t/deftest import-compact-zstd-discards-malformed-plugin-data
  (check-compact-plugin-data-import :compact-zstd))

(defn- inline-compact-page-objects
  [source target]
  (with-open [zip (ZipFile. (fs/file source))
              out (ZipOutputStream. (io/output-stream target))]
    (doseq [entry (enumeration-seq (.entries zip))]
      (let [path (.getName ^ZipEntry entry)]
        (when-not (re-matches #"files/[^/]+/pages/[^/]+/chunks/[0-9]+\.json" path)
          (.putNextEntry out (ZipEntry. path))
          (if (re-matches #"files/[^/]+/pages/[^/]+\.json" path)
            (let [page       (json/read-str (slurp (.getInputStream zip entry)))
                  chunk-path (str (subs path 0 (- (count path) 5)) "/chunks/0.json")
                  chunk      (.getEntry zip chunk-path)
                  objects    (if chunk
                               (->> (slurp (.getInputStream zip chunk))
                                    cstr/split-lines
                                    (map json/read-str)
                                    (map (fn [[id shape]]
                                           [id (assoc shape "pluginData" ["invalid"])]))
                                    (into {}))
                               {})
                  page       (-> page
                                 (dissoc "chunks")
                                 (assoc "objects" objects "pluginData" ["invalid"]))]
              (.write out (.getBytes (json/write-str page) "UTF-8")))
            (with-open [input (.getInputStream zip entry)]
              (io/copy input out)))
          (.closeEntry out))))))

(t/deftest import-compact-inline-objects-discards-malformed-plugin-data
  (let [profile  (th/create-profile* 1)
        [file _library] (prepare-linked-plugin-data-files profile)
        exported (tmp/tempfile :suffix ".zip")
        crafted  (tmp/tempfile :suffix ".zip")]
    (v3/export-files! (assoc th/*system*
                             ::bfc/file-ids #{(:id file)}
                             ::bfc/export-type :include-libraries
                             ::bfc/variant :compact
                             ::bfc/output (io/output-stream exported)))
    (inline-compact-page-objects exported crafted)
    (let [file-ids (import-bundle profile crafted)]
      (assert-imported-library-relation file-ids)
      (doseq [file-id file-ids]
        (assert-simple-file-without-plugin-data file-id)))))

(defn- set-tokens-state-direct
  ([file-id source-id]
   (set-tokens-state-direct file-id source-id nil))
  ([file-id source-id tokens-status]
   (db/tx-run! th/*system*
               (fn [cfg]
                 (let [file (bfc/get-file cfg file-id :realize? true)
                       data (cond-> (cfo/set-tokens-source (:data file) source-id)
                              (some? tokens-status)
                              (assoc :tokens-status tokens-status))]
                   (bfc/update-file! cfg (assoc file :data data)))))))

(defn- set-raw-tokens-state-direct
  [file-id source-id]
  (db/tx-run! th/*system*
              (fn [cfg]
                (let [file (bfc/get-file cfg file-id :realize? true)]
                  (bfc/update-file! cfg (assoc-in file [:data :tokens-source] source-id))))))

(defn- prepare-tokens-source
  [profile idx token-name]
  (let [set-id     (uuid/next)
        theme-id   (uuid/next)
        tokens-lib (-> (ctob/make-tokens-lib)
                       (ctob/add-set (ctob/make-token-set :id set-id :name "foreign-set"))
                       (ctob/add-theme (ctob/make-token-theme :id theme-id
                                                              :name "foreign-theme"
                                                              :sets #{"foreign-set"}))
                       (ctob/add-token set-id (ctob/make-token :id (uuid/next)
                                                               :name token-name
                                                               :type :border-radius
                                                               :value 10)))
        file       (th/create-file* idx {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)
                                         :name "Foreign tokens"})]
    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :changes
     (-> (pcb/empty-changes nil)
         (pcb/with-library-data (:data file))
         (pcb/set-tokens-lib tokens-lib)
         (:redo-changes)))
    {:file       file
     :set-id     set-id
     :theme-id   theme-id
     :tokens-lib tokens-lib}))

(defn- prepare-tokens-file
  [profile idx token-name]
  (:file (prepare-tokens-source profile idx token-name)))

(defn- tokens-lib-token-names
  [tokens-lib]
  (into #{} (map :name) (when tokens-lib (ctob/get-all-tokens tokens-lib))))

(defn- read-bundle-json-entry
  [path name]
  (with-open [zip (ZipFile. (.toFile ^java.nio.file.Path path))]
    (let [entry (.getEntry zip name)]
      (with-open [input (.getInputStream zip entry)]
        (json/read-str (slurp input :encoding "UTF-8"))))))

(defn- read-manifest
  [path]
  (read-bundle-json-entry path "manifest.json"))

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

(defn- replace-shape-attrs-in-bundle
  [src dst file-id page-id shape-id component-id page-attrs component-attrs update-file-json]
  (let [file-entry      (str "files/" file-id ".json")
        shape-entry     (str "files/" file-id "/pages/" page-id "/" shape-id ".json")
        component-entry (str "files/" file-id "/components/" component-id ".json")]
    (with-open [zin (ZipFile. (fs/file src))
                zout (ZipOutputStream. (io/output-stream dst))]
      (let [shape (-> (.getInputStream zin (.getEntry zin shape-entry))
                      (slurp :encoding "UTF-8")
                      (json/read-str))]
        (doseq [entry (enumeration-seq (.entries zin))]
          (let [name (.getName ^ZipEntry entry)]
            (.putNextEntry zout (ZipEntry. name))
            (cond
              (and update-file-json (= name file-entry))
              (let [data (-> (slurp (.getInputStream zin entry) :encoding "UTF-8")
                             (json/read-str)
                             (update-file-json))]
                (.write zout (.getBytes (json/write-str data) "UTF-8")))

              (= name shape-entry)
              (.write zout (.getBytes (json/write-str (merge shape page-attrs)) "UTF-8"))

              (= name component-entry)
              (let [component (-> (slurp (.getInputStream zin entry) :encoding "UTF-8")
                                  (json/read-str)
                                  (assoc "objects" {(str shape-id) (merge shape component-attrs)}))]
                (.write zout (.getBytes (json/write-str component) "UTF-8")))

              :else
              (with-open [input (.getInputStream zin entry)]
                (io/copy input zout)))
            (.closeEntry zout)))))))

(defn- prepare-shape-attrs-bundle
  [profile attrs & {:keys [file component-only page-only preceding-file-id update-file-json]}]
  (let [file         (or file (prepare-simple-file profile))
        page-id      (uuid/custom 1 1)
        shape-id     (uuid/custom 2 1)
        component-id (uuid/custom 5 3)
        output       (tmp/tempfile :suffix ".zip")]
    (update-file! :file-id (:id file) :profile-id (:id profile)
                  :changes [{:type :add-component
                             :id component-id
                             :name "component"
                             :path ""
                             :main-instance-id shape-id
                             :main-instance-page page-id}])
    (replace-shape-attrs-in-bundle (export-file file :preceding-file-id preceding-file-id)
                                   output (:id file) page-id shape-id component-id
                                   (when-not component-only attrs)
                                   (when-not page-only attrs)
                                   update-file-json)
    {:path output :source-file-id (:id file)
     :page-id page-id :shape-id shape-id :component-id component-id}))

(defn- prepare-shape-attr-bundle
  [profile attr value & {:as opts}]
  (prepare-shape-attrs-bundle profile {attr value} opts))

(defn- prepare-stroke-map-bundle
  [profile stroke]
  (prepare-shape-attr-bundle profile "strokes" [stroke]))

(defn- prepare-stroke-bundle
  [profile value]
  (prepare-stroke-map-bundle profile {"strokeWidth" 1 "strokeColor" "#000000"
                                      "strokeCapRound" value}))

(defn- get-project-file-data
  [project-id]
  (into {}
        (map (fn [{:keys [id]}]
               [id (:data (bfc/get-file th/*system* id {:realize? true}))]))
        (db/query th/*system* :file {:project-id project-id})))

(def ^:private interaction-migration "0002-clean-shape-interactions")
(def ^:private navigation-board-id (uuid/custom 3 1))
(def ^:private navigate-json
  {"actionType" "navigate" "eventType" "click" "preserveScroll" true
   "destination" (str navigation-board-id)})
(def ^:private navigate-interaction
  {:action-type :navigate :event-type :click :preserve-scroll true
   :destination navigation-board-id})

(defn- prepare-navigation-bundle
  [profile interactions & {:keys [migration-pending page-only preceding-file-id]}]
  (let [file    (prepare-simple-file profile)
        page-id (uuid/custom 1 1)]
    (update-file! :file-id (:id file) :profile-id (:id profile)
                  :changes [{:type :add-obj
                             :page-id page-id
                             :id navigation-board-id
                             :parent-id uuid/zero
                             :frame-id uuid/zero
                             :obj (cts/setup-shape {:type :frame
                                                    :id navigation-board-id
                                                    :name "Navigation destination"
                                                    :parent-id uuid/zero
                                                    :frame-id uuid/zero})}])
    (let [rewrite (when migration-pending
                    #(update % "migrations" (partial filterv (complement #{interaction-migration}))))
          {:keys [path source-file-id] :as bundle}
          (prepare-shape-attrs-bundle profile {"interactions" interactions}
                                      :file file
                                      :page-only page-only
                                      :preceding-file-id preceding-file-id
                                      :update-file-json rewrite)
          entry (read-bundle-json-entry path (str "files/" source-file-id ".json"))]
      (t/is (= (not migration-pending) (contains? (set (get entry "migrations")) interaction-migration)))
      bundle)))

(defn- assert-imported-navigation
  [profile {:keys [path page-id shape-id component-id]} expected]
  (let [ids       (import-bundle profile path)
        file      (bfc/get-file th/*system* (first ids) :migrate? false :realize? true)
        page      (get-in file [:data :pages-index page-id])
        component (get-in file [:data :components component-id])]
    (t/is (= 1 (count ids)))
    (t/is (= :frame (get-in page [:objects navigation-board-id :type])))
    (t/is (contains? (:migrations file) interaction-migration))
    (t/is (= expected (get-in page [:objects shape-id :interactions])))
    (t/is (= expected (get-in component [:objects shape-id :interactions])))))

(t/deftest import-v3-keeps-navigation-with-empty-animation-on-page-and-component
  (let [profile (th/create-profile* 1)
        bundle  (prepare-navigation-bundle
                 profile
                 [(assoc navigate-json "animation" nil)
                  (assoc navigate-json "eventType" "mouse-enter" "animation" {})
                  (assoc navigate-json "eventType" "mouse-leave" "animation" {"animationType" nil})
                  (assoc navigate-json "eventType" "mouse-press")
                  (assoc navigate-json "eventType" "mouse-over"
                         "animation" {"animationType" "dissolve" "duration" 300 "easing" "linear"})])]
    (assert-imported-navigation
     profile bundle
     [navigate-interaction
      (assoc navigate-interaction :event-type :mouse-enter)
      (assoc navigate-interaction :event-type :mouse-leave)
      (assoc navigate-interaction :event-type :mouse-press)
      (assoc navigate-interaction :event-type :mouse-over
             :animation {:animation-type :dissolve :duration 300 :easing :linear})])))

(t/deftest import-v3-keeps-navigation-when-the-interactions-migration-is-pending
  (let [profile (th/create-profile* 1)
        bundle  (prepare-navigation-bundle profile [(assoc navigate-json "animation" {"animationType" nil})]
                                           :migration-pending true)]
    (assert-imported-navigation profile bundle [navigate-interaction])))

(defn- assert-invalid-animation-rolls-back
  [profile path field]
  (let [project-id (:default-project-id profile)
        before     (get-project-file-data project-id)
        error      (try
                     (import-bundle profile path)
                     nil
                     (catch clojure.lang.ExceptionInfo e (ex-data e)))]
    (t/is (= :data-validation (:code error)))
    (t/is (some #(= [:interactions 0 :animation field] (drop 4 (:in %)))
                (get-in error [:app.common.schema/explain :errors])))
    (t/is (= before (get-project-file-data project-id)))))

(defn- assert-invalid-navigation-animation
  [animation field]
  (let [profile        (th/create-profile* 1)
        {:keys [path]} (prepare-navigation-bundle profile [(assoc navigate-json "animation" animation)]
                                                  :page-only true)]
    (assert-invalid-animation-rolls-back profile path field)))

(t/deftest import-v3-rejects-boolean-animation-type
  (assert-invalid-navigation-animation {"animationType" false} :animation-type))

(t/deftest import-v3-rejects-numeric-animation-type
  (assert-invalid-navigation-animation {"animationType" 5} :animation-type))

(t/deftest import-v3-rejects-none-as-an-animation-type
  (assert-invalid-navigation-animation {"animationType" "none"} :animation-type))

(t/deftest import-v3-rejects-animation-settings-with-null-type-and-rolls-back-package
  (let [profile        (th/create-profile* 1)
        first-file     (th/create-file* 2 {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)})
        action         (assoc navigate-json "animation" {"animationType" nil "duration" 300 "easing" "linear"})
        {:keys [path]} (prepare-navigation-bundle profile [action]
                                                  :page-only true :preceding-file-id (:id first-file))]
    (t/is (= (str (:id first-file)) (get-in (read-manifest path) ["files" 0 "id"])))
    (assert-invalid-animation-rolls-back profile path :animation-type)))

(t/deftest import-v3-rejects-incomplete-dissolve-animation
  (assert-invalid-navigation-animation {"animationType" "dissolve"} :duration))

(t/deftest import-v3-rejects-empty-overlay-animation
  (let [profile        (th/create-profile* 1)
        action         (assoc navigate-json "actionType" "open-overlay" "animation" {})
        {:keys [path]} (prepare-navigation-bundle profile [action] :page-only true)]
    (assert-invalid-animation-rolls-back profile path :animation-type)))

(defn- assert-imported-constraints
  [horizontal]
  (let [profile        (th/create-profile* 1)
        {:keys [path source-file-id page-id shape-id component-id]}
        (prepare-shape-attrs-bundle profile {"constraintsH" horizontal
                                             "constraintsV" "bottom"
                                             "layoutItemAlignSelf" "stretch"})
        page-path      [:data :pages-index page-id :objects shape-id]
        component-path [:data :components component-id :objects shape-id]
        attrs          [:x :y :width :height :selrect :points :transform :transform-inverse]
        source         (bfc/get-file th/*system* source-file-id :migrate? false :realize? true)
        geometry       (select-keys (get-in source page-path) attrs)
        expected       (assoc geometry :constraints-h :leftright
                              :constraints-v :bottom
                              :layout-item-align-self :stretch)
        saved-attrs    (into attrs [:constraints-h :constraints-v :layout-item-align-self])
        ids            (import-bundle profile path)
        imported       (bfc/get-file th/*system* (first ids) :migrate? false :realize? true)]
    (t/is (= 1 (count ids)))
    (t/is (= expected (select-keys (get-in imported page-path) saved-attrs)))
    (t/is (= expected (select-keys (get-in imported component-path) saved-attrs)))))

(t/deftest import-v3-repairs-horizontal-stretch-in-page-and-component
  (assert-imported-constraints "stretch"))

(t/deftest import-v3-preserves-canonical-horizontal-constraints
  (assert-imported-constraints "leftright"))

(defn- assert-invalid-constraint-rolls-back
  [profile project-id path attr]
  (let [before (get-project-file-data project-id)
        error  (try
                 (import-bundle profile path)
                 nil
                 (catch clojure.lang.ExceptionInfo e (ex-data e)))]
    (t/is (= :data-validation (:code error)))
    (t/is (some #(= attr (last (:in %)))
                (get-in error [:app.common.schema/explain :errors])))
    (t/is (= before (get-project-file-data project-id)))))

(t/deftest import-v3-rejects-other-invalid-horizontal-constraints-and-rolls-back
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        first-file (th/create-file* 2 {:profile-id (:id profile) :project-id project-id})
        {:keys [path]} (prepare-shape-attr-bundle profile "constraintsH" "unsupported"
                                                  :preceding-file-id (:id first-file))]
    (t/is (= (str (:id first-file)) (get-in (read-manifest path) ["files" 0 "id"])))
    (assert-invalid-constraint-rolls-back profile project-id path :constraints-h)))

(t/deftest import-v3-rejects-vertical-stretch-and-rolls-back
  (let [profile (th/create-profile* 1)
        {:keys [path]} (prepare-shape-attr-bundle profile "constraintsV" "stretch")]
    (assert-invalid-constraint-rolls-back profile (:default-project-id profile) path :constraints-v)))

(def ^:private gradient-json
  {"type" "linear" "startX" 0 "startY" 0 "endX" 1 "endY" 1 "width" 1
   "stops" [{"color" "#123456" "offset" 0} {"color" "#abcdef" "offset" 1}]})

(def ^:private empty-gradient-fill-json
  {"fillColorGradient" (assoc gradient-json "stops" []) "fillOpacity" 1})

(defn- assert-import-fills
  [fills expected]
  (let [profile        (th/create-profile* 1)
        stroke         {"strokeColor" "#00aa00" "strokeWidth" 2
                        "strokeStyle" "solid" "strokeAlignment" "center"}
        bundle         (prepare-shape-attrs-bundle profile {"fills" fills "strokes" [stroke]})
        {:keys [path source-file-id page-id shape-id component-id]} bundle
        page-path      [:pages-index page-id :objects shape-id]
        component-path [:components component-id :objects shape-id]
        source         (:data (bfc/get-file th/*system* source-file-id {:realize? true :migrate? false}))
        attrs          [:id :x :y :width :height :selrect :points :transform :transform-inverse]
        geometry       (select-keys (get-in source page-path) attrs)
        file-entry     (read-bundle-json-entry path (str "files/" source-file-id ".json"))]
    (t/is (some #{"0013-clear-invalid-strokes-and-fills"} (get file-entry "migrations")))
    (let [ids             (import-bundle profile path)
          data            (:data (bfc/get-file th/*system* (first ids) {:realize? true :migrate? false}))
          page-shape      (get-in data page-path)
          component-shape (get-in data component-path)
          strokes         [{:stroke-color "#00aa00" :stroke-width 2
                            :stroke-style :solid :stroke-alignment :center}]]
      (t/is (= 1 (count ids)))
      (t/is (= shape-id (:id page-shape) (:id component-shape)))
      (t/is (= geometry (select-keys page-shape attrs) (select-keys component-shape attrs)))
      (t/is (= strokes (:strokes page-shape) (:strokes component-shape)))
      (t/is (= expected (:fills page-shape) (:fills component-shape))))))

(t/deftest import-v3-removes-the-only-empty-gradient-fill
  (assert-import-fills [empty-gradient-fill-json] []))

(t/deftest import-v3-removes-empty-gradient-fill-preserving-neighbors
  (assert-import-fills [{"fillColor" "#0f6f6b"} empty-gradient-fill-json
                        {"fillColorGradient" gradient-json}]
                       [{:fill-color "#0f6f6b"}
                        {:fill-color-gradient {:type :linear :start-x 0 :start-y 0
                                               :end-x 1 :end-y 1 :width 1
                                               :stops [{:color "#123456" :offset 0}
                                                       {:color "#abcdef" :offset 1}]}}]))

(t/deftest import-v3-repairs-mixed-fills-on-page-and-component
  (let [profile (th/create-profile* 1)
        fills   [{"fillColor" "#0f6f6b" "fillColorGradient" gradient-json "fillOpacity" 0.75}
                 {"fillColor" "#abcdef" "fillColorGradient" (assoc gradient-json "stops" [])}]
        {:keys [path page-id shape-id component-id]} (prepare-shape-attr-bundle profile "fills" fills)
        ids     (binding [cf/flags (conj cf/flags :file-schema-validation)]
                  (import-bundle profile path))
        data    (:data (bfc/get-file th/*system* (first ids) {:realize? true}))
        expected [{:fill-color-gradient {:type :linear :start-x 0 :start-y 0
                                         :end-x 1 :end-y 1 :width 1
                                         :stops [{:color "#123456" :offset 0}
                                                 {:color "#abcdef" :offset 1}]}
                   :fill-opacity 0.75}
                  {:fill-color "#abcdef"}]]
    (t/is (= 1 (count ids)))
    (t/is (= expected (get-in data [:pages-index page-id :objects shape-id :fills])))
    (t/is (= expected (get-in data [:components component-id :objects shape-id :fills])))))

(defn- assert-invalid-fill-rolls-back
  [profile fill invalid-key]
  (let [{:keys [path]} (prepare-shape-attr-bundle profile "fills" [fill] :page-only true)
        project-id     (:default-project-id profile)
        before         (get-project-file-data project-id)
        error          (try
                         (binding [cf/flags (disj cf/flags :file-schema-validation :soft-file-schema-validation)]
                           (import-bundle profile path))
                         nil
                         (catch clojure.lang.ExceptionInfo e (ex-data e)))]
    (t/is (= :data-validation (:code error)))
    (t/is (some #(let [path (:in %)]
                   (and (= :fills (nth path 4 nil)) (= invalid-key (last path))))
                (get-in error [:app.common.schema/explain :errors])))
    (t/is (= before (get-project-file-data project-id)))))

(t/deftest import-v3-rejects-mixed-fill-with-invalid-solid-and-rolls-back
  (let [profile (th/create-profile* 1)]
    (assert-invalid-fill-rolls-back profile
                                    {"fillColor" "invalid" "fillColorGradient" gradient-json}
                                    :fill-color)))

(t/deftest import-v3-rejects-mixed-fill-with-invalid-gradient-and-rolls-back
  (let [profile  (th/create-profile* 1)
        gradient (assoc-in gradient-json ["stops" 0 "color"] "invalid")]
    (assert-invalid-fill-rolls-back profile
                                    {"fillColor" "#123456" "fillColorGradient" gradient}
                                    :color)))

(t/deftest import-v3-rejects-referenced-empty-gradient-on-page-and-rolls-back
  (assert-invalid-fill-rolls-back
   (th/create-profile* 1)
   (assoc empty-gradient-fill-json "fillColorRefId" (str (uuid/custom 8 1)))
   :stops))

(defn- assert-invalid-component-fill-rolls-back
  [fill invalid-key]
  (let [profile        (th/create-profile* 1)
        project-id     (:default-project-id profile)
        first-file     (th/create-file* 2 {:profile-id (:id profile) :project-id project-id})
        {:keys [path]} (prepare-shape-attr-bundle profile "fills" [fill]
                                                  :component-only true :preceding-file-id (:id first-file))
        before         (get-project-file-data project-id)
        error          (try
                         (binding [cf/flags (disj cf/flags :file-schema-validation :soft-file-schema-validation)]
                           (import-bundle profile path))
                         nil
                         (catch clojure.lang.ExceptionInfo e (ex-data e)))]
    (t/is (= (str (:id first-file)) (get-in (read-manifest path) ["files" 0 "id"])))
    (t/is (= :data-validation (:code error)))
    (t/is (some #(= invalid-key (last (:in %)))
                (get-in error [:app.common.schema/explain :errors])))
    (t/is (= before (get-project-file-data project-id)))))

(t/deftest import-v3-rejects-malformed-component-only-gradient-and-rolls-back
  (let [gradient (assoc-in gradient-json ["stops" 0 "color"] "invalid")]
    (assert-invalid-component-fill-rolls-back
     {"fillColor" "#123456" "fillColorGradient" gradient} :color)))

(t/deftest import-v3-rejects-invalid-solid-with-valid-gradient-in-component-and-rolls-back
  (assert-invalid-component-fill-rolls-back
   {"fillColor" "invalid" "fillColorGradient" gradient-json} :fill-color))

(t/deftest import-v3-rejects-nil-component-only-gradient-without-solid-and-rolls-back
  (assert-invalid-component-fill-rolls-back
   {"fillColorGradient" nil} :fill-color-gradient))

(t/deftest import-v3-rejects-referenced-empty-gradient-in-component-and-rolls-back
  (assert-invalid-component-fill-rolls-back
   (assoc empty-gradient-fill-json "fillColorRefId" (str (uuid/custom 8 1)))
   :stops))

(def ^:private shadow-json
  {"style" "drop-shadow" "color" {"color" "#123456" "opacity" 0.4}
   "offsetX" 1 "offsetY" 2 "blur" 5 "spread" 3})

(def ^:private shadow-attrs
  {:style :drop-shadow :color {:color "#123456" :opacity 0.4}
   :offset-x 1 :offset-y 2 :blur 5 :spread 3})

(def ^:private shape-attrs-to-preserve
  [:id :type :name :x :y :width :height :points :selrect :transform :fills :strokes])

(defn- assert-shadow-color-migration-applied
  [{:keys [path source-file-id]}]
  (let [entry (read-bundle-json-entry path (str "files/" source-file-id ".json"))]
    (t/is (some #{"0015-clean-shadow-color"} (get entry "migrations")))))

(t/deftest import-v3-completes-page-shadow-fields
  (let [profile    (th/create-profile* 1)
        shadow-id  (uuid/custom 8 1)
        shadows    [shadow-json
                    (assoc shadow-json "style" "inner-shadow" "hidden" false)
                    (assoc shadow-json "id" (str shadow-id) "hidden" true)]
        bundle     (prepare-shape-attr-bundle profile "shadow" shadows)
        {:keys [path source-file-id page-id shape-id]} bundle
        shape-path [:data :pages-index page-id :objects shape-id]
        source     (get-in (bfc/get-file th/*system* source-file-id {:realize? true :migrate? false}) shape-path)]
    (assert-shadow-color-migration-applied bundle)
    (let [ids      (import-bundle profile path)
          imported (get-in (bfc/get-file th/*system* (first ids) {:realize? true :migrate? false}) shape-path)
          shadows  (:shadow imported)
          [id-1 id-2 id-3] (map :id shadows)]
      (t/is (= 1 (count ids)))
      (t/is (= (select-keys source shape-attrs-to-preserve)
               (select-keys imported shape-attrs-to-preserve)))
      (t/is (every? uuid? [id-1 id-2]))
      (t/is (distinct? id-1 id-2 id-3))
      (t/is (= [(assoc shadow-attrs :id id-1 :hidden false)
                (assoc shadow-attrs :id id-2 :style :inner-shadow :hidden false)
                (assoc shadow-attrs :id shadow-id :hidden true)]
               shadows)))))

(t/deftest import-v3-completes-shadow-fields-in-component-only
  (let [profile    (th/create-profile* 1)
        bundle     (prepare-shape-attr-bundle profile "shadow" [shadow-json] :component-only true)
        {:keys [path source-file-id page-id shape-id component-id]} bundle
        shape-path [:data :pages-index page-id :objects shape-id]
        source     (get-in (bfc/get-file th/*system* source-file-id {:realize? true :migrate? false}) shape-path)]
    (assert-shadow-color-migration-applied bundle)
    (let [ids        (import-bundle profile path)
          file       (bfc/get-file th/*system* (first ids) {:realize? true :migrate? false})
          page-shape (get-in file shape-path)
          [shadow :as shadows] (get-in file [:data :components component-id :objects shape-id :shadow])]
      (t/is (= 1 (count ids)))
      (t/is (= (select-keys source shape-attrs-to-preserve)
               (select-keys page-shape shape-attrs-to-preserve)))
      (t/is (not (contains? page-shape :shadow)))
      (t/is (uuid? (:id shadow)))
      (t/is (= [(assoc shadow-attrs :id (:id shadow) :hidden false)] shadows)))))

(t/deftest import-v3-clamps-negative-layout-values-in-component-only
  (let [profile      (th/create-profile* 1)
        bundle       (prepare-shape-attrs-bundle
                      profile
                      {"layoutPadding" {"p1" -2.27e-13 "p2" -1.0e-10
                                        "p3" 0 "p4" 5}
                       "layoutGap" {"rowGap" -3.5e-14 "columnGap" -0.0001}}
                      :component-only true)
        {:keys [path page-id shape-id component-id]} bundle
        ids          (import-bundle profile path)
        file         (bfc/get-file th/*system* (first ids)
                                   {:realize? true :migrate? false})
        page-shape   (get-in file [:data :pages-index page-id :objects shape-id])
        component-shape (get-in file [:data :components component-id :objects shape-id])]
    (t/is (= 1 (count ids)))
    (t/is (not (contains? page-shape :layout-padding)))
    (t/is (not (contains? page-shape :layout-gap)))
    (t/is (= {:p1 0 :p2 0 :p3 0 :p4 5} (:layout-padding component-shape)))
    (t/is (= {:row-gap 0 :column-gap 0} (:layout-gap component-shape)))))

(t/deftest import-v3-normalizes-other-constrained-values-in-component-only
  (let [profile    (th/create-profile* 1)
        shadow-id  (uuid/custom 8 1)
        blur-id    (uuid/custom 8 2)
        bundle     (prepare-shape-attrs-bundle
                    profile
                    {"r1" -0.5
                     "layoutItemMinW" -1
                     "strokes" [{"strokeColor" "#123456" "strokeWidth" -2}]
                     "shadow" [(assoc shadow-json
                                      "id" (str shadow-id)
                                      "hidden" false
                                      "blur" -3)]
                     "blur" {"id" (str blur-id) "type" "layer-blur"
                             "value" -4 "hidden" false}
                     "exports" [{"type" "png" "scale" 0 "suffix" ""}]
                     "grids" [{"type" "square" "display" true
                               "params" {"size" -5
                                         "color" {"color" "#000000" "opacity" 1}}}]}
                    :component-only true)
        {:keys [path component-id shape-id]} bundle
        ids        (import-bundle profile path)
        file       (bfc/get-file th/*system* (first ids)
                                 {:realize? true :migrate? false})
        component-shape (get-in file [:data :components component-id :objects shape-id])]
    (t/is (= 1 (count ids)))
    (t/is (zero? (:r1 component-shape)))
    (t/is (zero? (:layout-item-min-w component-shape)))
    (t/is (zero? (get-in component-shape [:strokes 0 :stroke-width])))
    (t/is (zero? (get-in component-shape [:shadow 0 :blur])))
    (t/is (= shadow-id (get-in component-shape [:shadow 0 :id])))
    (t/is (zero? (get-in component-shape [:blur :value])))
    (t/is (= 1 (get-in component-shape [:exports 0 :scale])))
    (t/is (= 0.01 (get-in component-shape [:grids 0 :params :size])))))

(t/deftest import-v3-rejects-explicit-null-shadow-visibility-and-rolls-back
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        bundle     (prepare-shape-attr-bundle profile "shadow" [(assoc shadow-json "hidden" nil)] :page-only true)
        before     (get-project-file-data project-id)]
    (assert-shadow-color-migration-applied bundle)
    (let [error (try
                  (import-bundle profile (:path bundle))
                  nil
                  (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (t/is (= :data-validation (:code error)))
      (t/is (some #(= [:shadow 0 :hidden] (drop 4 (:in %)))
                  (get-in error [:app.common.schema/explain :errors])))
      (t/is (= before (get-project-file-data project-id))))))

(defn- prepare-group-bundle
  [profile mode]
  (let [file         (prepare-simple-file profile)
        page-id      (uuid/custom 1 1)
        shape-id     (uuid/custom 2 1)
        child-id     (uuid/custom 2 2)
        component-id (uuid/custom 5 3)
        output       (tmp/tempfile :suffix ".zip")]
    (update-file! :file-id (:id file) :profile-id (:id profile)
                  :changes [{:type :add-component :id component-id :name "component"
                             :path "" :main-instance-id shape-id :main-instance-page page-id}])
    (let [src             (export-file file)
          shape-entry     (str "files/" (:id file) "/pages/" page-id "/" shape-id ".json")
          component-entry (str "files/" (:id file) "/components/" component-id ".json")]
      (with-open [zin (ZipFile. (fs/file src))
                  zout (ZipOutputStream. (io/output-stream output))]
        (let [original (-> (.getInputStream zin (.getEntry zin shape-entry))
                           (slurp :encoding "UTF-8")
                           (json/read-str))
              child    (assoc original "id" (str child-id) "parentId" (str shape-id)
                              "type" "group" "shapes" [] "points" nil "name" "child")
              altered  (cond-> (assoc original "type" "group" "shapes" [] "points" nil)
                         (= mode :nested)
                         (assoc "shapes" [(str child-id)])
                         (= mode :bad-inverse)
                         (assoc "transformInverse" {"a" 0 "b" 0 "c" 0 "d" 0 "e" 0 "f" 0})
                         (= mode :displaced-center)
                         (assoc "transform" {"a" 1 "b" 0 "c" 0 "d" 1 "e" 1000 "f" -250}
                                "transformInverse" {"a" 1 "b" 0 "c" 0 "d" 1 "e" -1000 "f" 250})
                         (= mode :bad-shape)
                         (assoc "x" 100)
                         (= mode :masked)
                         (-> (assoc "maskedGroup" true)
                             (dissoc "selrect")))]
          (doseq [entry (enumeration-seq (.entries zin))]
            (let [name (.getName ^ZipEntry entry)]
              (.putNextEntry zout (ZipEntry. name))
              (cond
                (= name shape-entry)
                (.write zout (.getBytes (json/write-str altered) "UTF-8"))

                (= name component-entry)
                (let [component (-> (slurp (.getInputStream zin entry) :encoding "UTF-8")
                                    (json/read-str)
                                    (assoc "objects" (cond-> {(str shape-id) altered}
                                                       (= mode :nested)
                                                       (assoc (str child-id) child))))]
                  (.write zout (.getBytes (json/write-str component) "UTF-8")))

                :else
                (with-open [input (.getInputStream zin entry)]
                  (io/copy input zout)))
              (.closeEntry zout)))
          (when (= mode :nested)
            (.putNextEntry zout (ZipEntry. (str "files/" (:id file) "/pages/" page-id "/" child-id ".json")))
            (.write zout (.getBytes (json/write-str child) "UTF-8"))
            (.closeEntry zout)))))
    {:path output :page-id page-id :shape-id shape-id :child-id child-id :component-id component-id}))

(t/deftest import-v3-repairs-group-points-on-page-and-component
  (let [profile (th/create-profile* 1)
        {:keys [path page-id shape-id component-id]} (prepare-group-bundle profile :empty)
        ids (binding [cf/flags (conj cf/flags :file-schema-validation)]
              (import-bundle profile path))
        data (:data (bfc/get-file th/*system* (first ids) {:realize? true}))
        page-shape (get-in data [:pages-index page-id :objects shape-id])
        component-shape (get-in data [:components component-id :objects shape-id])]
    (t/is (= 1 (count ids)))
    (t/is (= 4 (count (:points page-shape))))
    (t/is (= (:points page-shape) (:points (cts/setup-rect (dissoc page-shape :points)))))
    (t/is (= (:points page-shape) (:points component-shape)))
    (t/is (= (:name page-shape) (:name component-shape)))
    (t/is (= [] (:shapes page-shape)))))

(t/deftest import-v3-rejects-empty-masked-group-without-geometry
  (let [profile (th/create-profile* 1)
        {:keys [path]} (prepare-group-bundle profile :masked)
        project-id (:default-project-id profile)
        before (get-project-file-data project-id)
        error (try
                (binding [cf/flags (conj cf/flags :file-schema-validation)]
                  (db/tx-run! th/*system*
                              (fn [cfg]
                                (v3/import-files! (assoc cfg
                                                         ::bfc/project-id project-id
                                                         ::bfc/team-id (:default-team-id profile)
                                                         ::bfc/profile-id (:id profile)
                                                         ::bfc/input path)))))
                nil
                (catch Exception e (ex-data e)))]
    (t/is (= :data-validation (:code error)))
    (t/is (= before (get-project-file-data project-id)))))

(t/deftest import-v3-repairs-nested-groups-in-page-and-component
  (let [profile (th/create-profile* 1)
        {:keys [path page-id shape-id child-id component-id]} (prepare-group-bundle profile :nested)
        ids (binding [cf/flags (conj cf/flags :file-schema-validation)]
              (import-bundle profile path))
        data (:data (bfc/get-file th/*system* (first ids) {:realize? true}))
        page-objects (get-in data [:pages-index page-id :objects])
        component-objects (get-in data [:components component-id :objects])
        parent (get page-objects shape-id)
        child (get page-objects child-id)]
    (t/is (= [child-id] (:shapes parent)))
    (t/is (= shape-id (:parent-id child)))
    (t/is (= [] (:shapes child)))
    (t/is (= 4 (count (:points parent))))
    (t/is (= 4 (count (:points child))))
    (t/is (= (:points parent) (get-in component-objects [shape-id :points])))
    (t/is (= (:points child) (get-in component-objects [child-id :points])))
    (t/is (= [child-id] (get-in component-objects [shape-id :shapes])))
    (t/is (= shape-id (get-in component-objects [child-id :parent-id])))))

(defn- assert-invalid-group-rolls-back
  [profile path]
  (let [project-id (:default-project-id profile)
        before (get-project-file-data project-id)
        error (try
                (binding [cf/flags (disj cf/flags :file-schema-validation :soft-file-schema-validation)]
                  (db/tx-run! th/*system*
                              (fn [cfg]
                                (v3/import-files! (assoc cfg
                                                         ::bfc/project-id project-id
                                                         ::bfc/team-id (:default-team-id profile)
                                                         ::bfc/profile-id (:id profile)
                                                         ::bfc/input path)))))
                nil
                (catch Exception e (ex-data e)))]
    (t/is (= :data-validation (:code error)))
    (t/is (some #(= :points (last (:in %)))
                (get-in error [:app.common.schema/explain :errors])))
    (t/is (= before (get-project-file-data project-id)))))

(t/deftest import-v3-rejects-group-with-inconsistent-inverse
  (let [profile (th/create-profile* 1)
        {:keys [path]} (prepare-group-bundle profile :bad-inverse)]
    (assert-invalid-group-rolls-back profile path)))

(t/deftest import-v3-rejects-group-with-inconsistent-shape-geometry
  (let [profile (th/create-profile* 1)
        {:keys [path]} (prepare-group-bundle profile :bad-shape)]
    (assert-invalid-group-rolls-back profile path)))

(t/deftest import-v3-rejects-group-with-displaced-center
  (let [profile (th/create-profile* 1)
        {:keys [path]} (prepare-group-bundle profile :displaced-center)]
    (assert-invalid-group-rolls-back profile path)))

(t/deftest import-library-120-empty-group-package
  (let [profile (th/create-profile* 1)
        path (th/tempfile "backend_tests/test_files/library-1.2.0-empty-group.zip")
        ids (binding [cf/flags (conj cf/flags :file-schema-validation)]
              (import-bundle profile path))
        data (:data (bfc/get-file th/*system* (first ids) {:realize? true}))
        page-id (uuid/uuid "15a5f59e-af93-809e-8009-0cb443337f34")
        shape-id (uuid/uuid "15a5f59e-af93-809e-8009-0cb443449cf8")
        group (get-in data [:pages-index page-id :objects shape-id])]
    (t/is (= 1 (count ids)))
    (t/is (= "empty" (:name group)))
    (t/is (= [] (:shapes group)))
    (t/is (= [[0.0 0.0] [0.01 0.0] [0.01 0.01] [0.0 0.01]]
             (mapv (juxt :x :y) (:points group))))))

(t/deftest import-library-120-empty-masked-group-rolls-back
  (let [profile (th/create-profile* 1)
        path (th/tempfile "backend_tests/test_files/library-1.2.0-empty-masked-group.zip")]
    (assert-invalid-group-rolls-back profile path)))

(defn- assert-invalid-stroke-import
  [profile path]
  (let [project-id     (:default-project-id profile)
        before         (get-project-file-data project-id)
        error          (try
                         (binding [cf/flags (conj cf/flags :file-schema-validation)]
                           (db/tx-run! th/*system*
                                       (fn [cfg]
                                         (v3/import-files! (assoc cfg
                                                                  ::bfc/project-id project-id
                                                                  ::bfc/team-id (:default-team-id profile)
                                                                  ::bfc/profile-id (:id profile)
                                                                  ::bfc/input path)))))
                         nil
                         (catch Exception e (ex-data e)))
        after          (get-project-file-data project-id)]
    (t/is (= :data-validation (:code error)))
    (t/is (= before after))
    error))

(defn- import-invalid-stroke
  [profile stroke]
  (let [{:keys [path]} (prepare-stroke-map-bundle profile stroke)]
    (assert-invalid-stroke-import profile path)))

(t/deftest import-v3-removes-butt-caps-in-page-and-component
  (let [profile (th/create-profile* 1)
        {:keys [path page-id shape-id component-id]}
        (prepare-stroke-map-bundle profile {"strokeWidth" 2 "strokeColor" "#123456"
                                            "strokeCapStart" "butt"
                                            "strokeCapEnd" "butt"})
        ids (binding [cf/flags (conj cf/flags :file-schema-validation)]
              (import-bundle profile path))
        data (:data (bfc/get-file th/*system* (first ids) {:realize? true}))
        page-stroke (get-in data [:pages-index page-id :objects shape-id :strokes 0])
        component-stroke (get-in data [:components component-id :objects shape-id :strokes 0])]
    (t/is (= 1 (count ids)))
    (t/is (= {:stroke-width 2 :stroke-color "#123456"} page-stroke))
    (t/is (= page-stroke component-stroke))))

(t/deftest import-v3-rejects-other-invalid-cap-and-rolls-back
  (let [profile (th/create-profile* 1)
        error (import-invalid-stroke profile {"strokeWidth" 1 "strokeColor" "#000000"
                                              "strokeCapStart" "invalid"})]
    (t/is (some #(= :stroke-cap-start (last (:in %)))
                (get-in error [:app.common.schema/explain :errors])))))

(t/deftest import-v3-rejects-butt-with-unknown-stroke-key-and-rolls-back
  (let [profile (th/create-profile* 1)
        error (import-invalid-stroke profile {"strokeWidth" 1 "strokeColor" "#000000"
                                              "strokeCapStart" "butt"
                                              "strokeUnknown" true})]
    (t/is (some #(= :stroke-unknown (last (:in %)))
                (get-in error [:app.common.schema/explain :errors])))))

(t/deftest import-v3-repairs-outside-alignment-in-page-and-component
  (let [profile (th/create-profile* 1)
        {:keys [path page-id shape-id component-id]}
        (prepare-stroke-map-bundle profile {"strokeWidth" 2 "strokeColor" "#123456"
                                            "strokeAlignment" "outside"})
        ids (binding [cf/flags (conj cf/flags :file-schema-validation)]
              (import-bundle profile path))
        data (:data (bfc/get-file th/*system* (first ids) {:realize? true}))
        page-stroke (get-in data [:pages-index page-id :objects shape-id :strokes 0])
        component-stroke (get-in data [:components component-id :objects shape-id :strokes 0])]
    (t/is (= 1 (count ids)))
    (t/is (= {:stroke-width 2 :stroke-color "#123456" :stroke-alignment :outer}
             page-stroke))
    (t/is (= page-stroke component-stroke))))

(t/deftest import-v3-rejects-other-invalid-alignment-and-rolls-back
  (let [profile (th/create-profile* 1)
        error (import-invalid-stroke profile {"strokeWidth" 1 "strokeColor" "#000000"
                                              "strokeAlignment" "invalid"})]
    (t/is (some #(= :stroke-alignment (last (:in %)))
                (get-in error [:app.common.schema/explain :errors])))))

(t/deftest import-v3-rejects-outside-with-unknown-stroke-key-and-rolls-back
  (let [profile (th/create-profile* 1)
        error (import-invalid-stroke profile {"strokeWidth" 1 "strokeColor" "#000000"
                                              "strokeAlignment" "outside"
                                              "strokeUnknown" true})]
    (t/is (some #(= :stroke-unknown (last (:in %)))
                (get-in error [:app.common.schema/explain :errors])))))

(def ^:private stroke-cleanup-migration "0013-clear-invalid-strokes-and-fills")

(def ^:private inside-stroke-json
  {"strokeWidth" 2 "strokeColor" "#123456" "strokeAlignment" "inside"})

(defn- prepare-strokes-with-migrations
  [profile strokes migrations]
  (let [{:keys [path source-file-id] :as bundle}
        (prepare-shape-attr-bundle profile "strokes" strokes
                                   :update-file-json #(assoc % "migrations" (vec migrations)))
        metadata (read-bundle-json-entry path (str "files/" source-file-id ".json"))]
    (t/is (= (set migrations) (set (get metadata "migrations"))))
    bundle))

(defn- assert-import-preserves-inside-strokes
  [migrations]
  (let [profile  (th/create-profile* 1)
        strokes  [inside-stroke-json
                  {"strokeWidth" 3 "strokeColor" "#654321" "strokeAlignment" "center"}]
        expected [{:stroke-width 2 :stroke-color "#123456" :stroke-alignment :inner}
                  {:stroke-width 3 :stroke-color "#654321" :stroke-alignment :center}]
        {:keys [path page-id shape-id component-id]}
        (prepare-strokes-with-migrations profile strokes migrations)
        [id :as ids] (import-bundle profile path)
        file     (bfc/get-file th/*system* id :realize? true :migrate? false)
        data     (:data file)]
    (t/is (= 1 (count ids)))
    (t/is (= expected (get-in data [:pages-index page-id :objects shape-id :strokes])))
    (t/is (= expected (get-in data [:components component-id :objects shape-id :strokes])))
    (t/is (contains? (:migrations file) stroke-cleanup-migration))))

(t/deftest import-v3-preserves-inside-strokes-with-stroke-cleanup-already-applied
  (assert-import-preserves-inside-strokes fmg/available-migrations))

(t/deftest import-v3-preserves-inside-strokes-with-stroke-cleanup-pending
  (assert-import-preserves-inside-strokes (disj fmg/available-migrations stroke-cleanup-migration)))

(t/deftest import-v3-rejects-an-unknown-key-on-an-inside-stroke-and-rolls-back
  (let [profile (th/create-profile* 1)
        stroke  (assoc inside-stroke-json "strokeUnknown" true)
        {:keys [path]} (prepare-strokes-with-migrations profile [stroke] fmg/available-migrations)
        error   (assert-invalid-stroke-import profile path)
        attrs   (into #{} (map (comp last :in)) (get-in error [:app.common.schema/explain :errors]))]
    (t/is (contains? attrs :stroke-unknown))
    (t/is (not (contains? attrs :stroke-alignment)))))

(t/deftest import-v3-repairs-page-and-component-strokes
  (let [profile (th/create-profile* 1)
        {:keys [path page-id shape-id component-id]} (prepare-stroke-bundle profile true)
        ids (binding [cf/flags (conj cf/flags :file-schema-validation)]
              (import-bundle profile path))
        data (:data (bfc/get-file th/*system* (first ids) {:realize? true}))
        page-stroke (get-in data [:pages-index page-id :objects shape-id :strokes 0])
        component-stroke (get-in data [:components component-id :objects shape-id :strokes 0])]
    (t/is (= {:stroke-width 1 :stroke-color "#000000" :stroke-cap-start :round :stroke-cap-end :round}
             page-stroke))
    (t/is (= page-stroke component-stroke))))

(t/deftest import-v3-rejects-invalid-stroke-and-rolls-back
  (let [profile (th/create-profile* 1)
        {:keys [path]} (prepare-stroke-bundle profile false)
        project-id (:default-project-id profile)
        before (set (map :id (db/query th/*system* :file {:project-id project-id})))
        error (try
                (binding [cf/flags (conj cf/flags :file-schema-validation)]
                  (db/tx-run! th/*system*
                              (fn [cfg]
                                (v3/import-files! (assoc cfg
                                                         ::bfc/project-id project-id
                                                         ::bfc/team-id (:default-team-id profile)
                                                         ::bfc/profile-id (:id profile)
                                                         ::bfc/input path)))))
                nil
                (catch Exception e (ex-data e)))
        after (set (map :id (db/query th/*system* :file {:project-id project-id})))]
    (t/is (= :data-validation (:code error)))
    (t/is (some #(= :stroke-cap-round (last (:in %)))
                (get-in error [:app.common.schema/explain :errors])))
    (t/is (= before after))))

(defn- prepare-text-bundle
  [profile invalid-fills]
  (let [file         (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)})
        page-id      (uuid/custom 6 1)
        shape-id     (uuid/custom 6 2)
        valid-id     (uuid/custom 6 3)
        component-id (uuid/custom 6 4)
        content      {:type "root"
                      :children [{:type "paragraph-set"
                                  :children [{:type "paragraph"
                                              :children [{:text "Hello"
                                                          :fills [{:fill-color "#123456"}]}]}]}]}
        positions    [{:x 0 :y 10 :width 20 :height 10 :fills [{:fill-color "#123456"}]}
                      {:x 20 :y 10 :width 20 :height 10 :fills [{:fill-color "#abcdef"}]}]
        shape        (fn [id]
                       (cts/setup-shape {:id id :name "text" :type :text
                                         :frame-id uuid/zero :parent-id uuid/zero
                                         :content content :position-data positions}))
        output       (tmp/tempfile :suffix ".zip")]
    (update-file! :file-id (:id file) :profile-id (:id profile)
                  :changes [{:type :add-page :name "page" :id page-id}])
    (update-file! :file-id (:id file) :profile-id (:id profile)
                  :changes [{:type :add-obj :page-id page-id :id shape-id
                             :parent-id uuid/zero :frame-id uuid/zero
                             :components-v2 true :obj (shape shape-id)}
                            {:type :add-obj :page-id page-id :id valid-id
                             :parent-id uuid/zero :frame-id uuid/zero
                             :components-v2 true :obj (shape valid-id)}
                            {:type :add-component :id component-id :name "component"
                             :path "" :main-instance-id shape-id :main-instance-page page-id}])
    (let [src             (export-file file)
          shape-entry     (str "files/" (:id file) "/pages/" page-id "/" shape-id ".json")
          component-entry (str "files/" (:id file) "/components/" component-id ".json")]
      (with-open [zin  (ZipFile. (fs/file src))
                  zout (ZipOutputStream. (io/output-stream output))]
        (let [original (-> (.getInputStream zin (.getEntry zin shape-entry))
                           (slurp :encoding "UTF-8")
                           (json/read-str))
              altered  (if invalid-fills
                         (assoc-in original ["positionData" 1 "fills"] "invalid")
                         (update-in original ["positionData" 1] dissoc "fills"))]
          (doseq [entry (enumeration-seq (.entries zin))]
            (let [name (.getName ^ZipEntry entry)]
              (.putNextEntry zout (ZipEntry. name))
              (cond
                (= name shape-entry)
                (.write zout (.getBytes (json/write-str altered) "UTF-8"))

                (= name component-entry)
                (let [component (-> (slurp (.getInputStream zin entry) :encoding "UTF-8")
                                    (json/read-str)
                                    (assoc "objects" {(str shape-id) altered}))]
                  (.write zout (.getBytes (json/write-str component) "UTF-8")))

                :else
                (with-open [input (.getInputStream zin entry)]
                  (io/copy input zout)))
              (.closeEntry zout))))))
    {:path output :page-id page-id :shape-id shape-id :valid-id valid-id
     :component-id component-id :content content :positions positions}))

(t/deftest import-v3-repairs-missing-text-fills-in-page-and-component
  (let [profile (th/create-profile* 1)
        {:keys [path page-id shape-id valid-id component-id content positions]}
        (prepare-text-bundle profile false)
        ids (binding [cf/flags (conj cf/flags :file-schema-validation)]
              (import-bundle profile path))
        data (:data (bfc/get-file th/*system* (first ids) {:realize? true}))
        page-shape (get-in data [:pages-index page-id :objects shape-id])
        component-shape (get-in data [:components component-id :objects shape-id])
        valid-shape (get-in data [:pages-index page-id :objects valid-id])]
    (t/is (= 1 (count ids)))
    (t/is (some? page-shape))
    (t/is (some? component-shape))
    (t/is (not (contains? page-shape :position-data)))
    (t/is (not (contains? component-shape :position-data)))
    (t/is (= content (:content page-shape) (:content component-shape)))
    (t/is (= positions (:position-data valid-shape)))))

(t/deftest import-v3-rejects-invalid-text-fills-and-rolls-back
  (let [profile (th/create-profile* 1)
        {:keys [path]} (prepare-text-bundle profile true)
        project-id (:default-project-id profile)
        before (set (map :id (db/query th/*system* :file {:project-id project-id})))
        error (try
                (binding [cf/flags (conj cf/flags :file-schema-validation)]
                  (db/tx-run! th/*system*
                              (fn [cfg]
                                (v3/import-files! (assoc cfg
                                                         ::bfc/project-id project-id
                                                         ::bfc/team-id (:default-team-id profile)
                                                         ::bfc/profile-id (:id profile)
                                                         ::bfc/input path)))))
                nil
                (catch Exception e (ex-data e)))
        after (set (map :id (db/query th/*system* :file {:project-id project-id})))]
    (t/is (= :data-validation (:code error)))
    (t/is (some #(= :fills (last (:in %)))
                (get-in error [:app.common.schema/explain :errors])))
    (t/is (= before after))))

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
                                          :id file-id}))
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

(defn- prepare-simple-file-with-ids
  [profile]
  (let [page-id-1 (uuid/custom 1 1)
        page-id-2 (uuid/custom 1 2)
        shape-id  (uuid/custom 2 1)
        file      (th/create-file* 1 {:profile-id (:id profile)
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

    {:file-id (:id file)
     :page-id-1 page-id-1
     :page-id-2 page-id-2
     :shape-id shape-id}))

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
        (t/is (= (:id snap) (:base-source-change-id base)))
        (t/is (= 0 (:vern base)))))))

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

(defn- read-lines
  "Reads a JSONL stream into a vector of `[key value]` pairs, with the key
  normalized the way the reader does it: a uuid becomes a keyword and a
  `tag/page-id/frame-id` stays a string."
  [^java.io.Reader in]
  (with-open [reader (java.io.PushbackReader. in 4096)]
    (loop [acc []]
      (let [value (cjson/read reader
                              :key-fn cjson/read-kebab-key
                              :eof-error? false
                              :eof-value ::eof)]
        (if (= ::eof value)
          acc
          (recur (conj acc (if (and (vector? value) (= 2 (count value)))
                             [(cjson/read-kebab-key (first value)) (second value)]
                             value))))))))

(defn- read-zip-lines
  [^ZipFile zip path]
  (read-lines (io/reader (.getInputStream zip (.getEntry zip path)))))

(defn- read-zstd-zip-lines
  [^ZipFile zip path]
  (read-lines (java.io.InputStreamReader.
               (ZstdInputStream. (.getInputStream zip (.getEntry zip path)))
               java.nio.charset.StandardCharsets/UTF_8)))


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
            result    (bfc/embed-assets th/*system* (:default-team-id profile) file-data (:id file)
                                        (:file-ids (bfc/get-export-graph th/*system* #{(:id file)})))]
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
            result    (bfc/embed-assets th/*system* (:default-team-id profile) file-data (:id file)
                                        (:file-ids (bfc/get-export-graph th/*system* #{(:id file)})))]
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

(t/deftest reachable-library-ids-follow-both-branches-of-a-diamond
  (let [links {:a [:b :c] :b [:d] :c [:d] :e [:a]}]
    (t/is (= #{:b :c :d} (bfc/get-reachable-library-ids links :a)))
    (t/is (= #{:d} (bfc/get-reachable-library-ids links :b)))))

(t/deftest reachable-library-ids-exclude-the-root-of-a-legacy-cycle
  (let [links {:a [:b] :b [:c] :c [:a]}]
    (t/is (= #{:b :c} (bfc/get-reachable-library-ids links :a)))))

(defn- export-token-graph
  [cfg]
  (let [output (tmp/tempfile :suffix ".zip")]
    (v3/export-files! (merge th/*system* {::bfc/export-type :include-libraries
                                          ::bfc/output output} cfg))
    output))

(defn- export-frontiers
  [file-id]
  (let [get-rels  bfc/get-export-rels
        frontiers (atom [])
        output    (with-redefs [bfc/get-export-rels
                                (fn [cfg ids]
                                  (swap! frontiers conj ids)
                                  (get-rels cfg ids))]
                    (export-token-graph {::bfc/file-ids #{file-id}}))]
    [output @frontiers]))

(t/deftest export-reads-each-frontier-once-without-tokens
  (let [profile (th/create-profile* 1)
        opts    {:profile-id (:id profile) :project-id (:default-project-id profile) :is-shared true}
        a       (:id (th/create-file* 1 opts))
        b       (:id (th/create-file* 2 opts))
        c       (:id (th/create-file* 3 opts))]
    (th/link-file-to-library* {:file-id a :library-id b})
    (th/link-file-to-library* {:file-id b :library-id c})
    (let [[output frontiers] (export-frontiers a)]
      (t/is (= [#{a} #{b} #{c}] frontiers))
      (t/is (= #{a b c} (set (map :id (:files (v3/get-manifest th/*system* output)))))))))

(defn- prepare-indirect-token-source
  []
  (let [profile (th/create-profile* 1)
        {:keys [file library]} (prepare-file-with-tokens-lib profile)
        middle  (th/create-file* 3 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true})]
    (th/db-delete! :file-library-rel {:file-id (:id file) :library-file-id (:id library)})
    (th/link-file-to-library* {:file-id (:id file) :library-id (:id middle)})
    (th/link-file-to-library* {:file-id (:id middle) :library-id (:id library)})
    [(:id file) (:id middle) (:id library)]))

(defn- check-indirect-tokens
  [output a c]
  (t/is (= (str c) (get (read-bundle-json-entry output (str "files/" a ".json")) "tokensSource")))
  (t/is (= {"activeThemes" ["/test-theme"] "activeSets" ["test-token-set"]}
           (read-bundle-json-entry output (str "files/" a "/tokens-status.json")))))

(t/deftest export-reuses-the-graph-for-indirect-tokens-and-status
  (let [[a b c]            (prepare-indirect-token-source)
        [output frontiers] (export-frontiers a)]
    (t/is (= [#{a} #{b} #{c}] frontiers))
    (check-indirect-tokens output a c)))

(t/deftest export-resolves-status-from-the-token-sources-own-links
  (let [profile (th/create-profile* 1)
        opts    {:profile-id (:id profile) :project-id (:default-project-id profile)}
        a       (:id (th/create-file* 1 opts))
        b       (:id (th/create-file* 2 (assoc opts :is-shared true)))
        source  (prepare-tokens-source profile 3 "source-token")
        c       (:id (:file source))
        status  (ctos/make-tokens-status :active-theme-ids #{(:theme-id source)}
                                         :active-set-ids #{(:set-id source)})]
    ;; A links B and C, but B must absorb C to resolve A's active sets.
    (th/db-update! :file {:is-shared true} {:id c})
    (th/link-file-to-library* {:file-id a :library-id b})
    (th/link-file-to-library* {:file-id a :library-id c})
    (set-tokens-state-direct b c)
    (set-tokens-state-direct a b status)
    (let [output (export-token-graph {::bfc/file-ids #{a} ::bfc/profile-id (:id profile)})]
      (t/is (= {"activeThemes" ["/foreign-theme"] "activeSets" ["foreign-set"]}
               (read-bundle-json-entry output (str "files/" a "/tokens-status.json")))))))

(t/deftest link-later-follows-indirect-token-sources-beyond-the-direct-links
  (let [[a _ c] (prepare-indirect-token-source)
        output  (export-token-graph {::bfc/file-ids #{a} ::bfc/export-type :link-later})]
    (check-indirect-tokens output a c)))

(t/deftest export-keeps-local-tokens-without-resolving-a-self-reference
  (let [profile (th/create-profile* 1)
        id      (:id (prepare-tokens-file profile 1 "local-token"))]
    (set-raw-tokens-state-direct id id)
    (let [[output frontiers] (export-frontiers id)]
      (t/is (= [#{id}] frontiers))
      (t/is (contains? (zip-entry-names output) (str "files/" id "/tokens.json"))))))

(t/deftest export-absorbs-a-disconnected-token-source-included-by-another-root
  (let [profile (th/create-profile* 1)
        {:keys [file library]} (prepare-file-with-tokens-lib profile)
        a       (:id file)
        c       (:id library)
        d       (:id (th/create-file* 3 {:profile-id (:id profile) :project-id (:default-project-id profile)}))]
    (th/db-delete! :file-library-rel {:file-id a :library-file-id c})
    (th/link-file-to-library* {:file-id d :library-id c})
    (let [output (export-token-graph {::bfc/file-ids #{a d} ::bfc/profile-id (:id profile)})]
      (t/is (not (contains? (read-bundle-json-entry output (str "files/" a ".json")) "tokensSource")))
      (t/is (= (read-bundle-json-entry output (str "files/" c "/tokens.json"))
               (read-bundle-json-entry output (str "files/" a "/tokens.json")))))))

(t/deftest organization-owner-can-only-absorb-a-live-disconnected-token-source
  (let [profile (th/create-profile* 1)
        reader  (th/create-profile* 2)
        {:keys [file library]} (prepare-file-with-tokens-lib profile)
        cfg     {::bfc/file-ids #{(:id file)} ::bfc/profile-id (:id reader)}]
    (th/db-delete! :file-library-rel {:library-file-id (:id library)})
    (with-redefs [nitrate/organization-owner-of-team? (constantly true)]
      (t/is (contains? (zip-entry-names (export-token-graph cfg))
                       (str "files/" (:id file) "/tokens.json")))
      (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
      (let [error (try
                    (export-token-graph cfg)
                    (catch clojure.lang.ExceptionInfo cause (ex-data cause)))]
        (t/is (= :not-found (:type error)))))))

(t/deftest export-detaches-foreign-tokens-even-when-another-root-includes-them
  (let [profile (th/create-profile* 1)
        other   (th/create-profile* 2)
        a       (:id (th/create-file* 1 {:profile-id (:id profile) :project-id (:default-project-id profile)}))
        c       (:id (prepare-tokens-file other 2 "foreign-token"))
        d       (:id (th/create-file* 3 {:profile-id (:id other) :project-id (:default-project-id other)}))
        read    bfc/get-file
        loads   (atom [])]
    (th/create-team-role* {:team-id (:default-team-id other) :profile-id (:id profile) :role :viewer})
    (th/db-update! :file {:is-shared true} {:id c})
    (th/link-file-to-library* {:file-id d :library-id c})
    (set-tokens-state-direct a c)
    (let [output (with-redefs [bfc/get-file
                               (fn [cfg id & opts]
                                 (when (= id c)
                                   (swap! loads conj (::v3/file-id cfg)))
                                 (apply read cfg id opts))]
                   (export-token-graph {::bfc/file-ids #{a d} ::bfc/profile-id (:id profile)}))
          names  (zip-entry-names output)]
      (t/is (= [c] @loads))
      (t/is (contains? names (str "files/" c "/tokens.json")))
      (t/is (not (contains? names (str "files/" a "/tokens.json"))))
      (t/is (not (contains? (read-bundle-json-entry output (str "files/" a ".json")) "tokensSource"))))))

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
    (set-tokens-state-direct (:id file) (uuid/next))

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

(t/deftest export-link-later-detaches-foreign-tokens-even-for-a-member
  (let [profile (th/create-profile* 1)
        other   (th/create-profile* 2)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        library (prepare-tokens-file other 2 "foreign-token")
        output  (tmp/tempfile :suffix ".zip")]
    (th/db-insert! :team-profile-rel {:team-id (:default-team-id other)
                                      :profile-id (:id profile)
                                      :is-owner false :is-admin false :can-edit false})
    (set-tokens-state-direct (:id file) (:id library))
    (v3/export-files!
     (assoc th/*system*
            ::bfc/file-ids #{(:id file)}
            ::bfc/profile-id (:id profile)
            ::bfc/export-type :link-later
            ::bfc/output (io/output-stream output)))
    (let [data (:data (get (import-output profile output) (:name file)))]
      (t/is (some? data))
      (t/is (nil? (cfo/get-tokens-source data)))
      (t/is (not (contains? (zip-entry-names output)
                            (str "files/" (:id file) "/tokens.json")))))))

(t/deftest export-include-libraries-drops-cross-team-tokens-source
  (let [profile   (th/create-profile* 1)
        other     (th/create-profile* 2)
        file      (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)
                                      :name "Attacker"})
        foreign   (prepare-tokens-source other 2 "foreign-token")
        status    (ctos/make-tokens-status :active-theme-ids #{(:theme-id foreign)}
                                           :active-set-ids #{(:set-id foreign)})
        _         (set-tokens-state-direct (:id file) (:id (:file foreign)) status)
        output    (export-file file :include-libraries true)
        names     (zip-entry-names output)
        file-json (read-bundle-json-entry output (str "files/" (:id file) ".json"))
        files     (import-output profile output)
        data      (:data (get files "Attacker"))]

    (t/is (= 1 (count files)))
    (t/is (not (contains? file-json "tokensSource")))
    (t/is (not (contains? file-json "tokens-source")))
    (t/is (not (contains? names (str "files/" (:id file) "/tokens.json"))))
    (t/is (not (contains? names (str "files/" (:id file) "/tokens-status.json"))))
    (t/is (nil? (cfo/get-tokens-source data)))
    (t/is (not (contains? (tokens-lib-token-names (cfo/get-tokens-lib data))
                          "foreign-token")))))

(t/deftest export-merge-libraries-drops-cross-team-tokens-source
  (let [profile (th/create-profile* 1)
        other   (th/create-profile* 2)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :name "Attacker"})
        foreign (prepare-tokens-file other 2 "foreign-token")
        _       (set-tokens-state-direct (:id file) (:id foreign))
        output  (tmp/tempfile :suffix ".zip")]

    (v3/export-files!
     (assoc th/*system*
            ::bfc/file-ids #{(:id file)}
            ::bfc/export-type :merge-libraries
            ::bfc/output (io/output-stream output)))

    (let [names     (zip-entry-names output)
          file-json (read-bundle-json-entry output (str "files/" (:id file) ".json"))
          files     (import-output profile output)
          data      (:data (get files "Attacker"))]
      (t/is (= 1 (count files)))
      (t/is (not (contains? file-json "tokensSource")))
      (t/is (not (contains? file-json "tokens-source")))
      (t/is (not (contains? names (str "files/" (:id file) "/tokens.json"))))
      (t/is (nil? (cfo/get-tokens-source data)))
      (t/is (not (contains? (tokens-lib-token-names (cfo/get-tokens-lib data))
                            "foreign-token"))))))

(t/deftest export-v1-embed-assets-absorbs-deleted-same-team-tokens-library
  (let [profile  (th/create-profile* 1)
        {:keys [library file]} (prepare-file-with-tokens-lib profile)
        tokens-lib (-> (bfc/get-file th/*system* (:id library))
                       (:data)
                       (cfo/get-tokens-lib))
        output   (tmp/tempfile :suffix ".penpot")]

    (th/db-update! :file {:deleted-at (ct/in-future {:days 7})} {:id (:id library)})
    (th/db-delete! :file-library-rel {:library-file-id (:id library)})

    (v1/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/profile-id (:id profile))
         (assoc ::bfc/embed-assets true)
         (assoc ::bfc/include-libraries false))
     (io/output-stream output))

    (let [result   (-> th/*system*
                       (assoc ::bfc/project-id (:default-project-id profile))
                       (assoc ::bfc/profile-id (:id profile))
                       (assoc ::bfc/input output)
                       (v1/import-files!))
          imported (bfc/get-file th/*system* (first (:file-ids result)))
          data     (:data imported)]
      (t/is (= 1 (count (:file-ids result))))
      (t/is (nil? (cfo/get-tokens-source data)))
      (t/is (= (ctob/export-dtcg-json tokens-lib)
               (ctob/export-dtcg-json (cfo/get-tokens-lib data)))))))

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

(defn- import-counting-graph-locks
  [cfg expected]
  (let [reserve lifecycle/try-lock-team-library-links
        calls   (atom [])
        result  (with-redefs [lifecycle/try-lock-team-library-links
                              (fn [conn team-id]
                                (swap! calls conj team-id)
                                (reserve conn team-id))]
                  (v3/import-files! cfg))]
    (t/is (= (repeat expected (::bfc/team-id cfg)) @calls))
    result))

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

(t/deftest link-later-two-external-libraries-resolve-to-one-direct-link
  (let [profile  (th/create-profile* 1)
        opts     {:profile-id (:id profile) :project-id (:default-project-id profile)}
        file     (th/create-file* 1 opts)
        library  (assoc opts :is-shared true :name "Icons")
        first-id (:id (th/create-file* 2 library))
        other-id (:id (th/create-file* 3 library))
        output   (tmp/tempfile :suffix ".zip")]
    (th/link-file-to-library* {:file-id (:id file) :library-id first-id})
    (th/link-file-to-library* {:file-id (:id file) :library-id other-id})
    (v3/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                             ::bfc/export-type :link-later ::bfc/output (io/output-stream output)))
    (th/db-update! :file {:name "Other"} {:id other-id})
    (let [result (v3/import-files! (assoc th/*system* ::bfc/input output
                                          ::bfc/project-id (:default-project-id profile)
                                          ::bfc/team-id (:default-team-id profile)
                                          ::bfc/profile-id (:id profile)))
          id     (first (:file-ids result))]
      (t/is (= [first-id first-id] (mapv :linked-to (get-in result [:resolution id :done]))))
      (t/is (= [first-id] (mapv :library-file-id (th/db-query :file-library-rel {:file-id id}))))
      (t/is (= [first-id] (mapv :library-file-id (th/db-query :file-library-sync {:file-id id})))))))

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
                     (import-counting-graph-locks 0))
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
                       (import-counting-graph-locks 1))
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
                       (import-counting-graph-locks 0))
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
                       (import-counting-graph-locks 0))
            resolution (:resolution result)
            new-file-id (first (:file-ids result))
            file-res (get resolution new-file-id)]

        (t/is (= [] (:done file-res)))
        (t/is (= [(:id lib)] (mapv :id (get-in file-res [:pending 0 :candidates]))))))))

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
                                              :id new-file-id}))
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
                                              :id new-file-id}))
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

(defn- external-link-fixture
  ([] (external-link-fixture false))
  ([with-tokens]
   (let [{:keys [profile file-id library-id team-id]} (import-sample-file)
         team    (th/create-team* 2 {:profile-id (:id profile)})
         library (create-named-library th/*system* 10 (:id team) "Library")
         output  (tmp/tempfile :suffix ".zip")]
     (when with-tokens
       (let [tokens (th/create-file* 20 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)
                                         :name "Tokens" :is-shared true})]
         (th/link-file-to-library* {:file-id file-id :library-id (:id tokens)})
         (set-tokens-state-direct file-id (:id tokens))))
     (v3/export-files! (assoc th/*system* ::bfc/file-ids #{file-id}
                              ::bfc/export-type :link-later
                              ::bfc/output (io/output-stream output)))
     {:library library
      :source-id library-id
      :source-team-id team-id
      :cfg (assoc th/*system* ::bfc/project-id (:default-project-id team)
                  ::bfc/profile-id (:id profile)
                  ::bfc/team-id (:id team)
                  ::db/lock-timeout 1000
                  ::bfc/input output)})))

(defn- import-after-discovery
  [{:keys [cfg library]} change]
  (let [discover bfc/find-shared-files-by-slug]
    (with-redefs [bfc/find-shared-files-by-slug
                  (fn [config team-id slug]
                    (let [matches (vec (discover config team-id slug))]
                      (t/is (= [(:id library)] (mapv :id matches)))
                      (change library)
                      matches))]
      (v3/import-files! cfg))))

(defn- assert-external-link
  [result target-id component-id]
  (let [id      (first (:file-ids result))
        targets (if target-id [target-id] [])
        data    (:data (assert-initial-base id))]
    (t/is (= #{component-id} (into #{} (keep :component-file) (get-file-shapes data))))
    (t/is (= targets (mapv :linked-to (get-in result [:resolution id :done]))))
    (t/is (= targets (mapv :library-file-id (th/db-query :file-library-rel {:file-id id}))))
    (t/is (= targets (mapv :library-file-id (th/db-query :file-library-sync {:file-id id}))))
    data))

(t/deftest link-later-allows-concurrent-library-save
  (let [{:keys [library] :as fixture} (external-link-fixture)
        result (db/tx-run! th/*system*
                           (fn [writer]
                             (import-after-discovery
                              fixture
                              #(db/update! writer :file {:modified-at (ct/now)} {:id (:id %)}))))]
    (assert-external-link result (:id library) (:id library))))

(t/deftest link-later-skips-project-marked-after-discovery
  (let [{:keys [source-id] :as fixture} (external-link-fixture)
        result (import-after-discovery
                fixture
                #(th/db-update! :project {:deleted-at (ct/now)} {:id (:project-id %)}))]
    (t/is (empty? (:resolution result)))
    (assert-external-link result nil source-id)))

(t/deftest link-later-skips-file-marked-after-discovery
  (let [{:keys [source-id] :as fixture} (external-link-fixture)
        result (import-after-discovery
                fixture
                #(th/db-update! :file {:deleted-at (ct/now)} {:id (:id %)}))]
    (t/is (empty? (:resolution result)))
    (assert-external-link result nil source-id)))

(t/deftest link-later-does-not-substitute-a-new-match
  (let [{:keys [cfg source-id] :as fixture} (external-link-fixture)
        result (import-after-discovery
                fixture
                (fn [library]
                  (th/db-update! :file {:name "Renamed"} {:id (:id library)})
                  (create-named-library th/*system* 11 (::bfc/team-id cfg) "Library")))]
    (t/is (empty? (:resolution result)))
    (assert-external-link result nil source-id)))

(t/deftest link-later-skips-library-moved-to-another-team
  (let [{:keys [source-id source-team-id] :as fixture} (external-link-fixture)
        result (import-after-discovery
                fixture
                #(th/db-update! :project {:team-id source-team-id} {:id (:project-id %)}))]
    (t/is (empty? (:resolution result)))
    (assert-external-link result nil source-id)))

(defn- unpublish-import-candidate
  [{:keys [cfg library]}]
  (db/tx-run! (assoc th/*system* ::db/lock-timeout 1000)
              #'files/set-file-shared
              {:id (:id library) :profile-id (::bfc/profile-id cfg) :is-shared false}))

(t/deftest link-later-rechecks-publication-after-first-permission-check
  (let [{:keys [cfg library source-id] :as fixture} (external-link-fixture)
        reserve lifecycle/try-lock-team-library-links
        result  (with-redefs [lifecycle/try-lock-team-library-links
                              (fn [conn team-id]
                                (with-redefs [lifecycle/try-lock-team-library-links reserve]
                                  (unpublish-import-candidate fixture))
                                (reserve conn team-id))]
                  (v3/import-files! cfg))]
    (t/is (false? (:is-shared (th/db-get :file {:id (:id library)}))))
    (t/is (empty? (:resolution result)))
    (assert-external-link result nil source-id)))

(defn- import-with-change-after-decision
  [cfg change]
  (let [decide @#'v3/compute-link-decisions]
    (with-redefs-fn
      {#'v3/compute-link-decisions
       (fn [config]
         (let [decisions (decide config)]
           (change)
           decisions))}
      #(v3/import-files! cfg))))

(t/deftest link-later-serializes-with-library-unpublish
  (let [{:keys [cfg library] :as fixture} (external-link-fixture)
        result (import-with-change-after-decision
                cfg
                #(t/is (thrown-with-msg? java.sql.SQLTransientException
                                         #"Library dependency graph is busy"
                                         (unpublish-import-candidate fixture))))]
    (t/is (:is-shared (th/db-get :file {:id (:id library)})))
    (assert-external-link result (:id library) (:id library))))

(t/deftest link-later-keeps-renamed-library-after-decision
  (let [{:keys [cfg library]} (external-link-fixture)
        result (import-with-change-after-decision
                cfg #(th/db-update! :file {:name "Renamed"} {:id (:id library)}))]
    (assert-external-link result (:id library) (:id library))))

(t/deftest link-later-keeps-library-marked-with-project-after-decision
  (let [{:keys [cfg library]} (external-link-fixture)
        result (import-with-change-after-decision
                cfg #(th/db-update! :project {:deleted-at (ct/now)} {:id (:project-id library)}))]
    (assert-external-link result (:id library) (:id library))))

(t/deftest link-later-rechecks-edit-permission-under-graph-lock
  (let [{:keys [cfg library source-id]} (external-link-fixture)
        editor  (th/create-profile* 3)
        role    {:team-id (::bfc/team-id cfg) :profile-id (:id editor)}
        reserve lifecycle/try-lock-team-library-links]
    (th/create-team-role* (assoc role :role :editor))
    (let [result (with-redefs [lifecycle/try-lock-team-library-links
                               (fn [conn team-id]
                                 (th/db-update! :team-profile-rel {:can-edit false} role)
                                 (reserve conn team-id))]
                   (v3/import-files! (assoc cfg ::bfc/profile-id (:id editor))))
          id     (first (:file-ids result))]
      (t/is (false? (:can-edit (th/db-get :team-profile-rel role))))
      (t/is (= [(:id library)] (mapv :id (get-in result [:resolution id :pending 0 :candidates]))))
      (assert-external-link result nil source-id))))

(t/deftest link-later-other-team-graph-does-not-interfere
  (let [{:keys [cfg library source-team-id]} (external-link-fixture)
        result (db/tx-run! th/*system*
                           (fn [{:keys [::db/conn]}]
                             (lifecycle/lock-team-library-links conn source-team-id)
                             (import-counting-graph-locks cfg 1)))]
    (assert-external-link result (:id library) (:id library))))

(t/deftest link-later-busy-graph-leaves-both-libraries-pending
  (let [{:keys [cfg library source-id]} (external-link-fixture true)
        tokens  (create-named-library th/*system* 11 (::bfc/team-id cfg) "Tokens")
        result  (db/tx-run! th/*system*
                            (fn [{:keys [::db/conn]}]
                              (lifecycle/lock-team-library-links conn (::bfc/team-id cfg))
                              (import-counting-graph-locks cfg 1)))
        id      (first (:file-ids result))
        pending (get-in result [:resolution id :pending])
        data    (assert-external-link result nil source-id)]
    (t/is (= #{(:id library) (:id tokens)} (into #{} (map :id) (mapcat :candidates pending))))
    (t/is (nil? (cfo/get-tokens-source data)))))

(t/deftest link-later-remaps-only-available-library-in-one-write
  (let [{:keys [cfg library]} (external-link-fixture true)
        writes (atom [])
        upsert fdata/upsert!
        result (with-redefs [fdata/upsert!
                             (fn [config params & opts]
                               (when (= "main" (:type params))
                                 (swap! writes conj (:file-id params)))
                               (apply upsert config params opts))]
                 (import-counting-graph-locks cfg 1))
        data   (assert-external-link result (:id library) (:id library))]
    (t/is (= (:file-ids result) @writes))
    (t/is (nil? (cfo/get-tokens-source data)))))

(defn- import-after-candidate-change
  [change]
  (let [{:keys [profile file-id library-id team-id]} (import-sample-file)
        team      (th/create-team* 2 {:profile-id (:id profile)})
        first-lib (create-named-library th/*system* 10 (:id team) "Library")
        other-lib (create-named-library th/*system* 11 (:id team) "Library")
        output    (tmp/tempfile :suffix ".zip")
        resolve   @#'v3/resolve-and-link-libraries]
    ;; The imported consumer also matches, but was not an original candidate.
    (db/update! th/*system* :file {:is-shared true :name "Library"} {:id file-id})
    (v3/export-files! (assoc th/*system* ::bfc/file-ids #{file-id}
                             ::bfc/export-type :link-later
                             ::bfc/output (io/output-stream output)))
    (let [result (with-redefs-fn
                   {#'v3/resolve-and-link-libraries
                    (fn [cfg decisions files]
                      (db/tx-run! (assoc th/*system* ::db/lock-timeout 1000)
                                  #(change % first-lib other-lib team-id))
                      (resolve cfg decisions files))}
                   #(v3/import-files! (assoc th/*system*
                                             ::bfc/project-id (:default-project-id team)
                                             ::bfc/profile-id (:id profile)
                                             ::bfc/team-id (:id team)
                                             ::bfc/input output)))
          id     (first (:file-ids result))
          data   (get-in (th/command! {::th/type :get-file ::rpc/profile-id (:id profile) :id id})
                         [:result :data])]
      (t/is (= #{library-id} (into #{} (keep :component-file) (get-file-shapes data))))
      (t/is (empty? (th/db-query :file-library-rel {:file-id id})))
      (t/is (empty? (th/db-query :file-library-sync {:file-id id})))
      {:resolution (:resolution result)
       :file-id id
       :library-id library-id
       :other-lib other-lib})))

(t/deftest link-later-excludes-moved-project-and-keeps-the-remaining-match-pending
  (let [{:keys [resolution file-id library-id other-lib]}
        (import-after-candidate-change
         (fn [cfg library other team-id]
           (db/update! cfg :project {:team-id team-id :name "Private project"} {:id (:project-id library)})
           (db/update! cfg :project {:name "Current project"} {:id (:project-id other)})
           (db/update! cfg :file {:name "LIBRARY"} {:id (:id other)})))
        file (get resolution file-id)]
    (t/is (= [] (:done file)))
    (t/is (= [library-id] (mapv :id (:pending file))))
    (t/is (= [{:id (:id other-lib) :name "LIBRARY"
               :project-id (:project-id other-lib) :project-name "Current project"}]
             (get-in file [:pending 0 :candidates])))))

(t/deftest link-later-omits-pending-entry-after-project-deletion-and-unpublish
  (let [result (import-after-candidate-change
                (fn [cfg library other _]
                  (db/update! cfg :project {:deleted-at (ct/now)} {:id (:project-id library)})
                  (db/update! cfg :file {:is-shared false} {:id (:id other)})))]
    (t/is (= {} (:resolution result)))))

(t/deftest link-later-excludes-renamed-candidate-with-a-different-slug
  (let [{:keys [resolution file-id other-lib]}
        (import-after-candidate-change
         (fn [cfg library _ _]
           (db/update! cfg :file {:name "Another library"} {:id (:id library)})))]
    (t/is (= [(:id other-lib)] (mapv :id (get-in resolution [file-id :pending 0 :candidates]))))))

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
                                            :id new-file-id}))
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
                                              :id new-file-id}))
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

(def ^:private png-bytes
  "A 1x1 transparent PNG, already compressed and small enough to buffer."
  (.decode (java.util.Base64/getDecoder)
           "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="))

(defn- prepare-file-with-png-media
  "Like `prepare-file-with-media`, with a png storage object, whose payload is
  already compressed."
  [profile]
  (let [storage (-> (:app.storage/storage th/*system*)
                    (stt/configure-storage-backend))

        sobject (sto/put-object! storage {::sto/content (sto/content png-bytes)
                                          :content-type "image/png"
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

    {:file (dissoc file :data) :media-id (:id sobject)}))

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
  "SELECT current_setting('transaction_isolation') AS isolation,
          current_setting('transaction_read_only') AS read_only,
          current_setting('idle_in_transaction_session_timeout')::interval
          = interval '30 minutes' AS ok")

(defn- check-export-transaction
  [export]
  (let [profile     (th/create-profile* 1)
        file        (th/create-file* 1 {:profile-id (:id profile)
                                        :project-id (:default-project-id profile)})
        set-timeout bfc/set-transaction-idle-timeout
        settings    (atom nil)]
    (with-redefs [bfc/set-transaction-idle-timeout
                  (fn [cfg]
                    (let [result (set-timeout cfg)]
                      (reset! settings (db/exec-one! cfg [sql:current-idle-timeout]))
                      result))]
      (export (assoc th/*system* ::bfc/file-ids #{(:id file)}) (ByteArrayOutputStream.)))
    (t/is (= {:isolation "repeatable read" :read-only "off" :ok true} @settings))))

(t/deftest v1-export-transaction-settings
  (check-export-transaction v1/export-files!))

(t/deftest v3-export-transaction-settings
  (check-export-transaction
   (fn [cfg output]
     (v3/export-files! (assoc cfg ::bfc/export-type :link-later ::bfc/output output)))))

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
                (str "files/" f "/media.json")
                (str "files/" f "/media/chunks/1.json.zstd")
                "objects.json"
                "objects/chunks/2.json"
                "objects/11111111-1111-1111-1111-111111111111.json"
                (str "files/" f "/media/33333333-3333-3333-3333-333333333333.json")
                (str "files/" f "/colors/not-a-uuid.json")
                (str "files/" f "/components/comp.json")
                (str "files/" f "/typographies/t.json")
                (str "files/" f "/pages/" page ".json")
                (str "files/" f "/pages/" page "/shape.json")
                (str "files/" f "/pages/" page "/chunks/0.json.zstd")
                (str "files/" f "/thumbnails/medium/" page "/frame.json")])]

    (t/is (= [(parse-uuid "11111111-1111-1111-1111-111111111111")]
             (mapv :id (:objects index))))

    (t/is (some? (:objects-packed index))
          "objects.json is indexed as the packed metadata of the storage objects")
    (t/is (= 2 (:index (first (:objects-chunks index))))
          "objects/chunks/<n>.json is indexed by its index")

    (t/is (some? (get-in index [:media-packed (str f)]))
          "media.json is indexed as the packed family of the file")
    (t/is (= 1 (:index (first (get-in index [:media-chunks (str f)]))))
          "media/chunks/<n>.json.zstd is indexed by its index")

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

    (t/is (= 0 (:index (first (get-in index [:page-chunks f page]))))
          "a .json.zstd chunk is indexed by its index")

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

(t/deftest index-entries-rejects-an-unregistered-codec
  (let [path  (str "files/" index-test-file-id "/media/"
                   "44444444-4444-4444-4444-444444444444.json.lz4")
        cause (try
                (index-entries-of [path])
                nil
                (catch clojure.lang.ExceptionInfo cause cause))]
    (t/is (= :unsupported-binfile-codec (:code (ex-data cause)))
          "an entry with a codec nobody registered fails instead of being ignored")
    (t/is (= path (:path (ex-data cause)))
          "and the error names the entry, so it can be found in the package")))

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

(t/deftest get-file-rejects-a-shared-lock-when-migrations-may-persist
  ;; The probe inherits the caller's lock and the migration branch re-reads
  ;; with FOR UPDATE, so a shared lock would need an upgrade. The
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
        _           (th/db-update! :file {:is-shared true} {:id (:id file)})
        bundle      (export-file file)
        evil        (tmp/tempfile :suffix ".zip")
        _           (tamper-manifest-relations bundle evil
                                               [[(str (:id file)) (str (:id file))]])
        [file-id :as result] (import-bundle profile evil)]
    (t/is (= 1 (count result)))
    (t/is (empty? (th/db-query :file-library-rel {:file-id file-id})))
    (t/is (empty? (th/db-query :file-library-sync {:file-id file-id})))))

(defn- prepare-library-import
  [version]
  (let [profile (th/create-profile* 1)
        opts    {:profile-id (:id profile) :project-id (:default-project-id profile)}
        file    (th/create-file* 1 opts)
        library (th/create-file* 2 (assoc opts :is-shared true))
        output  (tmp/tempfile :suffix ".penpot")
        cfg     (assoc th/*system* ::bfc/file-ids #{(:id file)})]
    (db/insert! th/*system* :file-library-rel {:file-id (:id file) :library-file-id (:id library)})
    (case version
      ;; Simulate an old package: file_library_rel still defaults synced_at.
      :v1 (let [graph bfc/get-export-graph]
            (with-redefs [bfc/get-export-graph
                          (fn [cfg roots]
                            (update (graph cfg roots) :relations
                                    #(mapv (fn [rel] (dissoc rel :synced-at)) %)))]
              (v1/export-files! (assoc cfg ::bfc/include-libraries true) (io/output-stream output))))
      :v3 (v3/export-files! (assoc cfg ::bfc/export-type :include-libraries
                                   ::bfc/output (io/output-stream output))))
    (assoc th/*system*
           ::bfc/input output
           ::bfc/profile-id (:id profile)
           ::bfc/team-id (:default-team-id profile)
           ::bfc/project-id (:default-project-id profile)
           ::bfc/timestamp (java.time.Instant/parse "2025-01-01T00:00:00Z"))))

(defn- check-direct-import-team
  [cfg import-files]
  (let [team    (th/create-team* 2 {:profile-id (::bfc/profile-id cfg)})
        project {:project-id (:default-project-id team)}
        error   (try
                  (import-files (assoc cfg ::bfc/project-id (:project-id project)))
                  (catch Exception cause cause))]
    (t/is (= :import-team-changed (th/ex-code error)))
    (t/is (empty? (th/db-query :file project)))))

(t/deftest direct-v1-import-rejects-a-mismatched-team
  (check-direct-import-team (prepare-library-import :v1) v1/import-files!))

(t/deftest direct-v3-import-rejects-a-mismatched-team
  (check-direct-import-team (prepare-library-import :v3) v3/import-files!))

(defn- check-internal-library-sync
  [cfg import-files]
  (let [lock    lifecycle/lock-file-library-links
        get-row db/get*
        locks   (atom [])
        reads   (atom [])
        result  (with-redefs [lifecycle/lock-file-library-links
                              (fn [conn ids]
                                (swap! locks conj ids)
                                (lock conn ids))
                              db/get*
                              (fn [conn table params & opts]
                                (when (= table :file-library-rel)
                                  (swap! reads conj params))
                                (apply get-row conn table params opts))]
                  (import-files cfg))
        rels    (mapcat #(th/db-query :file-library-rel {:file-id %}) (:file-ids result))
        edge    (select-keys (first rels) [:file-id :library-file-id])]
    (t/is (= 1 (count rels)))
    (t/is (= [[(:file-id edge) (:library-file-id edge)]] @locks))
    (t/is (empty? @reads))
    (t/is (= (::bfc/timestamp cfg) (:synced-at (th/db-get :file-library-sync edge))))))

(t/deftest import-v1-syncs-once-under-the-original-graph-lock
  (check-internal-library-sync (prepare-library-import :v1) v1/import-files!))

(t/deftest import-v3-syncs-once-under-the-original-graph-lock
  (check-internal-library-sync (prepare-library-import :v3) v3/import-files!))

(defn- check-library-sync-rollback
  [cfg import-files]
  (with-open [observer (db/open th/*system*)]
    (let [edge (atom nil)]
      (with-redefs [bfc/write-file-library-sync
                    (fn [conn params]
                      (reset! edge (select-keys params [:file-id :library-file-id]))
                      (t/is (some? (db/get* conn :file-library-rel @edge)))
                      (throw (ex-info "sync failed" {})))]
        (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"sync failed" (import-files cfg))))
      (t/is (some? @edge))
      (t/is (nil? (db/get* observer :file-library-rel @edge)))
      (t/is (nil? (db/get* observer :file-library-sync @edge))))))

(t/deftest import-v1-rolls-back-the-link-on-sync-failure
  (check-library-sync-rollback (prepare-library-import :v1) v1/import-files!))

(t/deftest import-v3-rolls-back-the-link-on-sync-failure
  (check-library-sync-rollback (prepare-library-import :v3) v3/import-files!))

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

(t/deftest v1-import-restores-marked-library-media-from-legacy-packages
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

    ;; Current exports exclude marked media. Model a historical package
    ;; that still carries the original row and its deletion mark.
    (let [marked (bfc/get-file th/*system* (:id library) :include-deleted? true :realize? true)]
      (t/is (empty? (bfc/get-file-media th/*system* marked))))
    (with-redefs [bfc/get-export-file-media (fn [_ exported _]
                                              (when (= (:id library) (:id exported))
                                                [(assoc media :deleted-at (ct/now))]))]
      (v1/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                               ::bfc/include-libraries true)
                        (io/output-stream output)))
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

(t/deftest v3-compact-roundtrip-includes-marked-library-chain
  (let [{:keys [profile file]} (prepare-marked-library-chain)
        output (tmp/tempfile :suffix ".zip")]
    (v3/export-files!
     (bfc/export-cfg th/*system* {:file-ids #{(:id file)}
                                  :profile-id (:id profile)
                                  :export-type :include-libraries
                                  :variant :compact
                                  :output (io/output-stream output)}))
    (t/is (= 2 (:version (v3/get-manifest th/*system* output))))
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

(t/deftest concurrent-v3-exports-share-library-and-token-source-locks
  (let [profile (th/create-profile* 1)
        {:keys [file library]} (prepare-file-with-tokens-lib profile)
        a       (:id file)
        b       (:id (th/create-file* 3 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)
                                         :is-shared true}))
        c       (:id library)
        pending {:file-id c :name "0031-migrate-stroke-width-token-attr"}
        graph   bfc/get-export-graph
        read    @#'v3/get-file
        read-c  (promise)
        read-b  (promise)
        resume  (promise)
        pause   (fn [ready]
                  (deliver ready true)
                  (when-not (deref resume 15000 false)
                    (throw (ex-info "Export barrier timed out" {}))))]
    (th/link-file-to-library* {:file-id a :library-id b})
    (th/link-file-to-library* {:file-id b :library-id c})
    (t/is (some? (th/db-get :file-migration pending)))
    (th/db-delete! :file-migration pending)
    (with-redefs-fn
      {#'bfc/get-export-graph
       (fn [cfg roots]
         (update (graph cfg roots) :file-ids
                 #(into (d/ordered-set) (sort-by {a 0 b 1 c 2} %))))
       #'v3/get-file
       (fn [cfg id]
         (let [result (read cfg id)]
           ;; A reads C for tokens-status before B. B reads itself before C.
           (cond
             (and (= a (::v3/file-id cfg)) (= c id)) (pause read-c)
             (and (= #{b} (::bfc/file-ids cfg)) (= b id)) (pause read-b))
           result))}
      (fn []
        (let [left  (future (export-file file :include-libraries true))
              right (future (export-file {:id b} :include-libraries true))]
          (try
            (t/is (deref read-c 5000 false))
            (t/is (deref read-b 5000 false))
            (t/is (= "55P03"
                     (try
                       (db/tx-run! th/*system*
                                   (fn [cfg]
                                     (db/exec-one! cfg ["SELECT id FROM file WHERE id = ? FOR NO KEY UPDATE NOWAIT" c])))
                       (catch java.sql.SQLException cause (.getSQLState cause)))))
            (finally
              (deliver resume true)))
          (let [left-output  (deref left 15000 nil)
                right-output (deref right 15000 nil)]
            (t/is (nil? (th/db-get :file-migration pending)))
            (t/is (= 3 (count (import-bundle profile left-output))))
            (t/is (= 2 (count (import-bundle profile right-output))))))))))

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
                (lifecycle/lock-file-library-links conn [id])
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
                (lifecycle/lock-file-library-links conn [id])
                (#'purge/delete-file-data cfg id)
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
                                      (lifecycle/lock-file-library-links conn [(:id file) (:id library)])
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
    (with-redefs [bfc/get-export-file-media (fn [& _] (throw (java.io.IOException. "unavailable")))]
      (t/is (thrown? java.io.IOException
                     (v1/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)})
                                       (io/output-stream output)))))))

(t/deftest v3-export-propagates-io-failures
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        output  (tmp/tempfile :suffix ".zip")]
    (with-redefs [bfc/get-export-file-media (fn [& _] (throw (java.io.IOException. "unavailable")))]
      (t/is (thrown? java.io.IOException
                     (v3/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                                              ::bfc/output (io/output-stream output))))))))

(t/deftest v3-export-propagates-interruption
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        output  (tmp/tempfile :suffix ".zip")]
    (with-redefs [bfc/get-export-file-media (fn [& _] (throw (InterruptedException.)))]
      (t/is (thrown? InterruptedException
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

(def ^:private flow-migration "0043-normalize-page-flows")
(def ^:private flow-page-id (uuid/custom 1 1))
(def ^:private flow-board-ids (mapv #(uuid/custom 3 %) (range 1 10)))
(def ^:private legacy-page-flows
  (mapv (fn [n board-id]
          {:id (uuid/custom 4 (- 10 n))
           :name (str "Start → " n)
           :starting-frame board-id})
        (range 1 10)
        flow-board-ids))

(defn- prepare-flow-file
  [profile & [idx]]
  (let [file (prepare-simple-file profile (or idx 1))]
    (update-file! :file-id (:id file) :profile-id (:id profile)
                  :changes
                  (mapv (fn [board-id]
                          {:type :add-obj
                           :page-id flow-page-id
                           :id board-id
                           :parent-id uuid/zero
                           :frame-id uuid/zero
                           :components-v2 true
                           :obj (cts/setup-shape
                                 {:id board-id
                                  :name "Board"
                                  :frame-id uuid/zero
                                  :parent-id uuid/zero
                                  :hide-in-viewer (= board-id (first flow-board-ids))
                                  :type :frame})})
                        flow-board-ids))
    (bfc/get-file th/*system* (:id file) :realize? true)))

(defn- flow->json
  [{:keys [id name starting-frame]}]
  {"id" (str id) "name" name "startingFrame" (str starting-frame)})

(defn- get-persisted-import
  [file-id]
  (bfc/get-file th/*system* file-id :migrate? false :realize? true))

(defn- flow-import-cfg
  [profile path]
  (assoc th/*system*
         ::bfc/project-id (:default-project-id profile)
         ::bfc/team-id (:default-team-id profile)
         ::bfc/profile-id (:id profile)
         ::bfc/input path))

(defn- prepare-v3-flow-bundle
  [profile update-page-json & {:keys [file preceding-file legacy-55-pending update-file-json
                                      update-preceding-page-json variant]
                               :or {update-file-json identity}}]
  (let [file         (or file (prepare-flow-file profile))
        file-entry   (str "files/" (:id file) ".json")
        page-entry   #(str "files/" (:id %) "/pages/" flow-page-id ".json")
        page-updates (cond-> {(page-entry file) update-page-json}
                       update-preceding-page-json
                       (assoc (page-entry preceding-file) update-preceding-page-json))
        source       (export-file file :preceding-file-id (:id preceding-file) :variant variant)
        output       (tmp/tempfile :suffix ".zip")]
    (with-open [zin  (ZipFile. (fs/file source))
                zout (ZipOutputStream. (io/output-stream output))]
      (doseq [^ZipEntry entry (enumeration-seq (.entries zin))]
        (let [name (.getName entry)]
          (.putNextEntry zout (ZipEntry. name))
          (with-open [input (.getInputStream zin entry)]
            (cond
              (= name file-entry)
              (let [migrations (cond-> fmg/available-migrations
                                 legacy-55-pending (disj "legacy-55"))
                    data       (-> (json/read-str (slurp input :encoding "UTF-8"))
                                   (assoc "migrations" (vec migrations))
                                   (update-file-json))]
                (.write zout (.getBytes (json/write-str data) "UTF-8")))

              (contains? page-updates name)
              (let [^String page ((get page-updates name) (slurp input :encoding "UTF-8"))]
                (.write zout (.getBytes page "UTF-8")))

              :else
              (io/copy input zout)))
          (.closeEntry zout))))
    {:source-file file :path output :cfg (flow-import-cfg profile output)}))

(defn- add-page-json-fields
  [fields]
  (fn [page-json]
    (json/write-str (merge (json/read-str page-json) fields) :escape-unicode false)))

(defn- prepare-v1-flow-bundle
  [profile page-fields & {:keys [file preceding-file legacy-55-pending update-file-metadata]}]
  (let [file      (or file (prepare-flow-file profile))
        file-id   (:id file)
        output    (tmp/tempfile :suffix ".penpot")
        write-obj v1/write-obj!]
    ;; Save malformed data directly to exercise the real Fressian writer and reader.
    (when (seq page-fields)
      (let [data (update-in (:data file) [:pages-index flow-page-id] merge page-fields)]
        (db/tx-run! th/*system*
                    (fn [cfg]
                      (bfc/update-file! cfg file :data data :migrations fmg/available-migrations)))))
    (when preceding-file
      (th/db-update! :file {:is-shared true} {:id file-id})
      (th/link-file-to-library* {:file-id (:id preceding-file) :library-id file-id}))
    (let [cfg (assoc th/*system*
                     ::bfc/file-ids #{(or (:id preceding-file) file-id)}
                     ::bfc/include-libraries (some? preceding-file))]
      (if (or legacy-55-pending update-file-metadata)
        ;; Change only the serialized fixture, after the exporter has read the
        ;; current file. Otherwise the exporter would try to migrate it first.
        (with-redefs [v1/write-obj!
                      (fn [output value]
                        (write-obj output (if (= file-id (:id value))
                                            (cond-> value
                                              legacy-55-pending (update :migrations disj "legacy-55")
                                              update-file-metadata (update-file-metadata))
                                            value)))]
          (v1/export-files! cfg output))
        (v1/export-files! cfg output)))
    {:source-file file :cfg (flow-import-cfg profile output)}))

(defn- assert-imported-flows
  [source-file imported-file expected-flows]
  (let [page     (get-in imported-file [:data :pages-index flow-page-id])
        objects  (:objects page)
        other-id (uuid/custom 1 2)
        other    (get-in imported-file [:data :pages-index other-id])]
    (t/is (contains? (:migrations imported-file) flow-migration))
    (t/is (= (mapv (juxt :id identity) expected-flows) (vec (:flows page))))
    (t/is (= (get-in source-file [:data :pages]) (get-in imported-file [:data :pages])))
    (t/is (= {:id other-id :name "test 2"} (select-keys other [:id :name])))
    (t/is (not (contains? other :flows)))
    (t/is (every? #(= :frame (:type (get objects %))) flow-board-ids))
    (t/is (true? (get-in objects [(first flow-board-ids) :hide-in-viewer])))
    (t/is (not (contains? (:options page) :flows)))))

(defn- prepare-flow-file-after-deletion
  [profile delete-changes]
  (let [file (prepare-flow-file profile)
        flow (first legacy-page-flows)
        path [:data :pages-index flow-page-id]
        file (-> file
                 (assoc-in (conj path :flows) {(:id flow) flow})
                 (assoc-in (into path [:options :flows]) [flow]))
        page (get-in file path)
        file (cthf/apply-changes file (delete-changes file page flow))]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (bfc/update-file! cfg file :migrations fmg/available-migrations)))
    (get-persisted-import (:id file))))

(defn- delete-last-flow
  [_file page flow]
  (-> (pcb/empty-changes nil (:id page))
      (pcb/with-page page)
      (pcb/set-flow (:id flow) nil)))

(defn- delete-flow-board
  [file page flow]
  (let [[_ changes] (cls/generate-delete-shapes (pcb/empty-changes nil (:id page))
                                                (:data file) page (:objects page)
                                                #{(:starting-frame flow)} {})]
    changes))

(defn- assert-deleted-flow-page
  [file board-present? legacy-flows]
  (let [page     (get-in file [:data :pages-index flow-page-id])
        board-id (first flow-board-ids)]
    (t/is (= flow-page-id (:id page)))
    (t/is (not (contains? page :flows)))
    (if board-present?
      (t/is (= :frame (get-in page [:objects board-id :type])))
      (t/is (not (contains? (:objects page) board-id))))
    (t/is (= legacy-flows (get-in page [:options :flows])))))

(defn- legacy-flow-page-json
  [flows]
  (add-page-json-fields {"options" {"flows" (mapv flow->json flows)}}))

(t/deftest import-v3-does-not-restore-the-last-deleted-flow
  (let [profile (th/create-profile* 1)
        file    (prepare-flow-file-after-deletion profile delete-last-flow)
        flows   (get-in file [:data :pages-index flow-page-id :options :flows])]
    (assert-deleted-flow-page file true [(first legacy-page-flows)])
    (let [{:keys [cfg]} (prepare-v3-flow-bundle profile (legacy-flow-page-json flows) :file file)
          imported      (get-persisted-import (first (:file-ids (v3/import-files! cfg))))]
      (assert-deleted-flow-page imported true nil))))

(t/deftest import-v3-does-not-restore-a-flow-whose-board-was-deleted
  (let [profile (th/create-profile* 1)
        file    (prepare-flow-file-after-deletion profile delete-flow-board)
        flows   (get-in file [:data :pages-index flow-page-id :options :flows])]
    (assert-deleted-flow-page file false [(first legacy-page-flows)])
    (let [{:keys [cfg]} (prepare-v3-flow-bundle profile (legacy-flow-page-json flows) :file file)
          imported      (get-persisted-import (first (:file-ids (v3/import-files! cfg))))]
      (assert-deleted-flow-page imported false nil))))

(t/deftest import-v1-does-not-restore-the-last-deleted-flow
  (let [profile (th/create-profile* 1)
        file    (prepare-flow-file-after-deletion profile delete-last-flow)
        flows   [(first legacy-page-flows)]]
    (assert-deleted-flow-page file true flows)
    (let [{:keys [cfg]} (prepare-v1-flow-bundle profile {} :file file)
          imported      (get-persisted-import (first (:file-ids (v1/import-files! cfg))))]
      (assert-deleted-flow-page imported true flows))))

(t/deftest import-v1-does-not-restore-a-flow-whose-board-was-deleted
  (let [profile (th/create-profile* 1)
        file    (prepare-flow-file-after-deletion profile delete-flow-board)
        flows   [(first legacy-page-flows)]]
    (assert-deleted-flow-page file false flows)
    (let [{:keys [cfg]} (prepare-v1-flow-bundle profile {} :file file)
          imported      (get-persisted-import (first (:file-ids (v1/import-files! cfg))))]
      (assert-deleted-flow-page imported false flows))))

(t/deftest import-v3-repairs-ordered-page-flows-with-migration-already-applied
  (let [profile (th/create-profile* 1)
        {:keys [cfg source-file]}
        (prepare-v3-flow-bundle profile
                                (add-page-json-fields {"flows" (mapv flow->json legacy-page-flows)}))
        imported (get-persisted-import (first (:file-ids (v3/import-files! cfg))))]
    (assert-imported-flows source-file imported legacy-page-flows)))

(t/deftest import-v3-does-not-skip-page-metadata-that-is-not-an-object
  (let [profile (th/create-profile* 1)
        {:keys [cfg]} (prepare-v3-flow-bundle profile (constantly "[]"))]
    (t/is (thrown? Exception (v3/import-files! cfg)))))

(t/deftest import-v1-repairs-ordered-page-flows-with-migration-already-applied
  (let [profile (th/create-profile* 1)
        {:keys [cfg source-file]}
        (prepare-v1-flow-bundle profile {:flows legacy-page-flows})
        imported (get-persisted-import (first (:file-ids (v1/import-files! cfg))))]
    (assert-imported-flows source-file imported legacy-page-flows)))

(t/deftest import-v1-keeps-unrelated-page-options
  (let [profile (th/create-profile* 1)
        {:keys [cfg source-file]}
        (prepare-v1-flow-bundle profile {:options {:flows legacy-page-flows
                                                   :background "#112233"}}
                                :legacy-55-pending true)
        imported (get-persisted-import (first (:file-ids (v1/import-files! cfg))))]
    (assert-imported-flows source-file imported legacy-page-flows)
    (t/is (= {:background "#112233"}
             (get-in imported [:data :pages-index flow-page-id :options])))))

(t/deftest import-v1-recovers-legacy-flows-from-the-data-version-with-an-empty-migration-set
  (let [profile (th/create-profile* 1)
        {:keys [cfg source-file]}
        (prepare-v1-flow-bundle profile {:options {:flows legacy-page-flows}}
                                :update-file-metadata #(-> %
                                                           (dissoc :version)
                                                           (assoc :migrations #{})
                                                           (assoc-in [:data :version] 54)))
        imported (get-persisted-import (first (:file-ids (v1/import-files! cfg))))]
    (assert-imported-flows source-file imported legacy-page-flows)))

(t/deftest import-v1-leaves-legacy-flows-inactive-with-file-version-55-and-no-migration-set
  (let [profile (th/create-profile* 1)
        flows   [(first legacy-page-flows)]
        {:keys [cfg]}
        (prepare-v1-flow-bundle profile {:options {:flows flows}}
                                :update-file-metadata #(-> %
                                                           (assoc :version 55)
                                                           (dissoc :migrations)
                                                           (assoc-in [:data :version] 54)))
        imported (get-persisted-import (first (:file-ids (v1/import-files! cfg))))]
    (assert-deleted-flow-page imported true flows)))

(t/deftest import-v1-prefers-the-migration-set-over-an-older-file-version
  (let [profile (th/create-profile* 1)
        flows   [(first legacy-page-flows)]
        {:keys [cfg]}
        (prepare-v1-flow-bundle profile {:options {:flows flows}}
                                :update-file-metadata #(assoc % :version 54))
        imported (get-persisted-import (first (:file-ids (v1/import-files! cfg))))]
    (assert-deleted-flow-page imported true flows)))

(t/deftest import-v1-uses-each-files-migration-history-within-one-package
  (let [profile      (th/create-profile* 1)
        legacy-file  (prepare-flow-file profile 2)
        current-file (prepare-flow-file-after-deletion profile delete-last-flow)
        {:keys [cfg]}
        (prepare-v1-flow-bundle profile {:options {:flows legacy-page-flows}}
                                :file legacy-file
                                :preceding-file current-file
                                :legacy-55-pending true)
        files        (into {} (map (juxt :name identity))
                           (map get-persisted-import (:file-ids (v1/import-files! cfg))))]
    (t/is (= #{(:name legacy-file) (:name current-file)} (set (keys files))))
    (assert-imported-flows legacy-file (get files (:name legacy-file)) legacy-page-flows)
    (assert-deleted-flow-page (get files (:name current-file)) true [(first legacy-page-flows)])))

(t/deftest import-v1-prefers-canonical-page-flows
  (let [profile   (th/create-profile* 1)
        canonical [(first legacy-page-flows)]
        {:keys [cfg source-file]}
        (prepare-v1-flow-bundle profile
                                {:flows canonical
                                 :options {:flows [(second legacy-page-flows)]}})
        imported  (get-persisted-import (first (:file-ids (v1/import-files! cfg))))]
    (assert-imported-flows source-file imported canonical)
    (t/is (not (contains? (get-in imported [:data :pages-index flow-page-id]) :options)))))

(t/deftest import-v1-preserves-pages-without-flows
  (let [profile (th/create-profile* 1)
        {:keys [cfg source-file]} (prepare-v1-flow-bundle profile {})
        imported (get-persisted-import (first (:file-ids (v1/import-files! cfg))))
        path     [:data :pages-index flow-page-id]]
    (t/is (= (get-in source-file [:data :pages]) (get-in imported [:data :pages])))
    (t/is (= (get-in source-file path) (get-in imported path)))
    (t/is (not (contains? (get-in imported path) :flows)))))

(t/deftest import-v3-recovers-legacy-flows-from-normalized-option-keys
  (let [profile (th/create-profile* 1)
        {:keys [cfg source-file]}
        (prepare-v3-flow-bundle profile
                                (add-page-json-fields
                                 {"Options" {"Flows" (mapv flow->json legacy-page-flows)
                                             "background" "#112233"}})
                                :legacy-55-pending true)
        imported (get-persisted-import (first (:file-ids (v3/import-files! cfg))))]
    (assert-imported-flows source-file imported legacy-page-flows)
    (t/is (not (contains? (get-in imported [:data :pages-index flow-page-id]) :options)))))

(t/deftest import-v3-recovers-legacy-flows-on-a-chunked-page
  (let [profile (th/create-profile* 1)
        {:keys [cfg source-file]}
        (prepare-v3-flow-bundle profile (legacy-flow-page-json legacy-page-flows)
                                :legacy-55-pending true
                                :variant :compact)
        imported (get-persisted-import (first (:file-ids (v3/import-files! cfg))))]
    (assert-imported-flows source-file imported legacy-page-flows)))

(t/deftest import-v3-recovers-legacy-flows-from-file-version-54-with-no-migration-set
  (let [profile (th/create-profile* 1)
        {:keys [cfg source-file]}
        (prepare-v3-flow-bundle profile (legacy-flow-page-json legacy-page-flows)
                                :update-file-json #(-> % (assoc "version" 54) (dissoc "migrations")))
        imported (get-persisted-import (first (:file-ids (v3/import-files! cfg))))]
    (assert-imported-flows source-file imported legacy-page-flows)))

(t/deftest import-v3-leaves-legacy-flows-inactive-with-file-version-55-and-an-empty-migration-set
  (let [profile (th/create-profile* 1)
        {:keys [cfg]}
        (prepare-v3-flow-bundle profile (legacy-flow-page-json legacy-page-flows)
                                :update-file-json #(assoc % "version" 55 "migrations" []))
        imported (get-persisted-import (first (:file-ids (v3/import-files! cfg))))]
    (assert-deleted-flow-page imported true nil)))

(t/deftest import-v3-uses-each-files-migration-history-within-one-package
  (let [profile      (th/create-profile* 1)
        current-file (prepare-flow-file-after-deletion profile delete-last-flow)
        legacy-file  (prepare-flow-file profile 2)
        {:keys [cfg]}
        (prepare-v3-flow-bundle profile (legacy-flow-page-json legacy-page-flows)
                                :file legacy-file
                                :preceding-file current-file
                                :update-preceding-page-json (legacy-flow-page-json [(first legacy-page-flows)])
                                :legacy-55-pending true)
        files        (into {} (map (juxt :name identity))
                           (map get-persisted-import (:file-ids (v3/import-files! cfg))))]
    (t/is (= #{(:name legacy-file) (:name current-file)} (set (keys files))))
    (assert-imported-flows legacy-file (get files (:name legacy-file)) legacy-page-flows)
    (assert-deleted-flow-page (get files (:name current-file)) true nil)))

(defn- flow-with-both-frame-aliases
  [flow]
  (assoc (flow->json flow) "starting-frame" (str (second flow-board-ids))))

(t/deftest import-v3-prefers-the-migration-set-and-ignores-ambiguous-inactive-legacy-flows
  (let [profile (th/create-profile* 1)
        flow    (flow-with-both-frame-aliases (first legacy-page-flows))
        {:keys [cfg]}
        (prepare-v3-flow-bundle profile (add-page-json-fields {"options" {"flows" [flow]}})
                                :update-file-json #(assoc % "version" 54))
        imported (get-persisted-import (first (:file-ids (v3/import-files! cfg))))]
    (assert-deleted-flow-page imported true nil)))

(t/deftest import-v3-ignores-ambiguous-legacy-flows-when-canonical-flows-exist
  (let [profile   (th/create-profile* 1)
        canonical [(first legacy-page-flows)]
        {:keys [cfg source-file]}
        (prepare-v3-flow-bundle profile
                                (add-page-json-fields
                                 {"Flows" (mapv flow->json canonical)
                                  "options" {"flows" [(flow-with-both-frame-aliases
                                                       (first legacy-page-flows))]}})
                                :legacy-55-pending true)
        imported  (get-persisted-import (first (:file-ids (v3/import-files! cfg))))]
    (assert-imported-flows source-file imported canonical)))

(defn- assert-invalid-flow-import-rolls-back
  [importer cfg reason]
  (let [files  (fn [] (into #{} (map :id)
                            (db/query th/*system* :file {:project-id (::bfc/project-id cfg)})))
        before (files)
        error  (try
                 (importer cfg)
                 nil
                 (catch clojure.lang.ExceptionInfo cause
                   (ex-data cause)))]
    (t/is (= :data-validation (:code error)))
    (t/is (= :flows (:field error)))
    (t/is (= reason (:reason error)))
    (t/is (= before (files)))))

(t/deftest import-v3-rejects-duplicate-flow-id-and-rolls-back
  (let [profile    (th/create-profile* 1)
        first-file (prepare-simple-file profile 2)
        flow       (first legacy-page-flows)
        {:keys [cfg path]}
        (prepare-v3-flow-bundle profile
                                (add-page-json-fields
                                 {"flows" [(flow->json flow)
                                           (flow->json (assoc (second legacy-page-flows) :id (:id flow)))]})
                                :preceding-file first-file)]
    (t/is (= (str (:id first-file)) (get-in (read-manifest path) ["files" 0 "id"])))
    (assert-invalid-flow-import-rolls-back v3/import-files! cfg :duplicate-flow-id)))

(t/deftest import-v3-rejects-missing-flow-board-and-rolls-back
  (let [profile    (th/create-profile* 1)
        first-file (prepare-simple-file profile 2)
        flow       (assoc (first legacy-page-flows) :starting-frame (uuid/custom 3 10))
        {:keys [cfg]}
        (prepare-v3-flow-bundle profile (add-page-json-fields {"flows" [(flow->json flow)]})
                                :preceding-file first-file)]
    (assert-invalid-flow-import-rolls-back v3/import-files! cfg :invalid-starting-frame)))

(t/deftest import-v1-rejects-invalid-flows-without-legacy-copy-and-rolls-back
  (let [profile    (th/create-profile* 1)
        first-file (prepare-simple-file profile 2)
        flow       (assoc (first legacy-page-flows) :starting-frame (uuid/custom 3 10))
        {:keys [cfg]}
        (prepare-v1-flow-bundle profile {:flows [flow]} :preceding-file first-file)]
    (assert-invalid-flow-import-rolls-back v1/import-files! cfg :invalid-starting-frame)))

(t/deftest import-v1-rejects-invalid-canonical-flows-even-with-legacy-55-pending
  (let [profile (th/create-profile* 1)
        invalid (assoc (first legacy-page-flows) :starting-frame (uuid/custom 3 10))
        {:keys [cfg]}
        (prepare-v1-flow-bundle profile
                                {:flows [invalid] :options {:flows [(second legacy-page-flows)]}}
                                :legacy-55-pending true)]
    (assert-invalid-flow-import-rolls-back v1/import-files! cfg :invalid-starting-frame)))

(t/deftest import-v3-rejects-null-canonical-flows-instead-of-using-legacy-copy
  (let [profile (th/create-profile* 1)
        {:keys [cfg]}
        (prepare-v3-flow-bundle profile
                                (add-page-json-fields
                                 {"flows" nil
                                  "options" {"flows" (mapv flow->json legacy-page-flows)}})
                                :legacy-55-pending true)]
    (assert-invalid-flow-import-rolls-back v3/import-files! cfg :invalid-flow-list)))

(t/deftest import-v3-rejects-ambiguous-field-in-page-flows
  (let [profile (th/create-profile* 1)
        flow    (flow-with-both-frame-aliases (first legacy-page-flows))
        {:keys [cfg]}
        (prepare-v3-flow-bundle profile (add-page-json-fields {"flows" [flow]}))]
    (assert-invalid-flow-import-rolls-back v3/import-files! cfg :ambiguous-flow-keys)))

(t/deftest import-v3-rejects-ambiguous-field-in-capitalized-page-flows
  (let [profile (th/create-profile* 1)
        flow    (flow-with-both-frame-aliases (first legacy-page-flows))
        {:keys [cfg]}
        (prepare-v3-flow-bundle profile (add-page-json-fields {"Flows" [flow]}))]
    (assert-invalid-flow-import-rolls-back v3/import-files! cfg :ambiguous-flow-keys)))

(t/deftest import-v3-rejects-ambiguous-field-in-effective-legacy-flows
  (let [profile    (th/create-profile* 1)
        first-file (prepare-simple-file profile 2)
        flow       (flow-with-both-frame-aliases (first legacy-page-flows))
        {:keys [cfg]}
        (prepare-v3-flow-bundle profile (add-page-json-fields {"Options" {"Flows" [flow]}})
                                :preceding-file first-file
                                :legacy-55-pending true)]
    (assert-invalid-flow-import-rolls-back v3/import-files! cfg :ambiguous-flow-keys)))

(t/deftest import-v3-checks-only-the-last-textual-alias-for-legacy-options
  (let [profile (th/create-profile* 1)
        flow    (first legacy-page-flows)
        add-legacy-options
        (fn [page]
          (str (subs page 0 (dec (count page)))
               ",\"options\":{\"flows\":" (json/write-str [(flow->json flow)]) "}"
               ",\"Options\":{\"flows\":" (json/write-str [(flow-with-both-frame-aliases flow)]) "}"
               ",\"options\":{\"flows\":" (json/write-str [(flow->json flow)])
               ",\"Flows\":" (json/write-str [(flow-with-both-frame-aliases flow)])
               ",\"flows\":" (json/write-str [(flow->json flow)]) "}}"))
        {:keys [cfg source-file]} (prepare-v3-flow-bundle profile add-legacy-options :legacy-55-pending true)
        imported (get-persisted-import (first (:file-ids (v3/import-files! cfg))))]
    (assert-imported-flows source-file imported [flow])))

(defn- import-v3-flow-map
  [profile flow-id flow-json]
  (let [{:keys [cfg]} (prepare-v3-flow-bundle profile
                                              (add-page-json-fields {"flows" {(str flow-id) flow-json}}))
        imported      (get-persisted-import (first (:file-ids (v3/import-files! cfg))))]
    (get-in imported [:data :pages-index flow-page-id :flows])))

(t/deftest import-v3-rejects-canonical-flow-map-with-kebab-case-alias-last
  (let [profile (th/create-profile* 1)
        flow    (first legacy-page-flows)
        start   (second flow-board-ids)
        value   (array-map "id" (str (:id flow)) "name" (:name flow)
                           "startingFrame" (str (:starting-frame flow)) "starting-frame" (str start))]
    (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"invalid file data"
                            (import-v3-flow-map profile (:id flow) value)))))

(t/deftest import-v3-rejects-canonical-flow-map-with-camel-case-alias-last
  (let [profile (th/create-profile* 1)
        flow    (first legacy-page-flows)
        start   (second flow-board-ids)
        value   (array-map "id" (str (:id flow)) "name" (:name flow)
                           "starting-frame" (str (:starting-frame flow)) "startingFrame" (str start))]
    (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"invalid file data"
                            (import-v3-flow-map profile (:id flow) value)))))

(t/deftest import-v3-rejects-canonical-flow-map-key-mismatch
  (let [profile (th/create-profile* 1)
        flow    (first legacy-page-flows)
        map-key (uuid/custom 4 10)
        {:keys [cfg]} (prepare-v3-flow-bundle profile
                                              (add-page-json-fields
                                               {"flows" {(str map-key) (flow->json flow)}}))]
    (assert-invalid-flow-import-rolls-back v3/import-files! cfg :invalid-flow-map-key)))

(t/deftest import-v3-rejects-canonical-flow-map-with-a-missing-board
  (let [profile (th/create-profile* 1)
        flow    (assoc (first legacy-page-flows) :starting-frame (uuid/custom 3 10))
        {:keys [cfg]} (prepare-v3-flow-bundle profile
                                              (add-page-json-fields
                                               {"flows" {(str (:id flow)) (flow->json flow)}}))]
    (assert-invalid-flow-import-rolls-back v3/import-files! cfg :invalid-starting-frame)))

(t/deftest import-v1-rejects-canonical-flow-map-key-mismatch
  (let [profile (th/create-profile* 1)
        flow    (first legacy-page-flows)
        {:keys [cfg]} (prepare-v1-flow-bundle profile {:flows {(uuid/custom 4 10) flow}})]
    (assert-invalid-flow-import-rolls-back v1/import-files! cfg :invalid-flow-map-key)))

(t/deftest import-v1-rejects-canonical-flow-map-with-a-missing-board
  (let [profile (th/create-profile* 1)
        flow    (assoc (first legacy-page-flows) :starting-frame (uuid/custom 3 10))
        {:keys [cfg]} (prepare-v1-flow-bundle profile {:flows {(:id flow) flow}})]
    (assert-invalid-flow-import-rolls-back v1/import-files! cfg :invalid-starting-frame)))

(t/deftest import-v3-rejects-canonical-flow-map-with-duplicate-normalized-keys
  (let [profile (th/create-profile* 1)
        flow    (assoc (first legacy-page-flows) :id (uuid/parse "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"))
        id      (str (:id flow))
        {:keys [cfg]} (prepare-v3-flow-bundle profile
                                              (add-page-json-fields
                                               {"flows" {id (flow->json flow)
                                                         (.toUpperCase id) (flow->json flow)}}))]
    (assert-invalid-flow-import-rolls-back v3/import-files! cfg :duplicate-flow-id)))

(t/deftest import-v1-rejects-incomplete-flow-in-canonical-map
  (let [profile (th/create-profile* 1)
        flow    (dissoc (first legacy-page-flows) :name)
        {:keys [cfg]} (prepare-v1-flow-bundle profile {:flows {(:id flow) flow}})]
    (assert-invalid-flow-import-rolls-back v1/import-files! cfg :invalid-flow)))

(t/deftest import-v3-rejects-incomplete-flow-in-canonical-map
  (let [profile (th/create-profile* 1)
        flow    (first legacy-page-flows)
        {:keys [cfg]} (prepare-v3-flow-bundle profile
                                              (add-page-json-fields
                                               {"flows" {(str (:id flow))
                                                         (dissoc (flow->json flow) "name")}}))]
    (assert-invalid-flow-import-rolls-back v3/import-files! cfg :invalid-flow)))

(t/deftest import-v1-rejects-canonical-flows-sharing-a-board
  (let [profile (th/create-profile* 1)
        flow    (first legacy-page-flows)
        other   (assoc (second legacy-page-flows) :starting-frame (:starting-frame flow))
        {:keys [cfg]} (prepare-v1-flow-bundle profile {:flows {(:id flow) flow (:id other) other}})]
    (assert-invalid-flow-import-rolls-back v1/import-files! cfg :duplicate-starting-frame)))

(t/deftest import-v3-rejects-canonical-flows-sharing-a-board
  (let [profile (th/create-profile* 1)
        flow    (first legacy-page-flows)
        other   (assoc (second legacy-page-flows) :starting-frame (:starting-frame flow))
        {:keys [cfg]} (prepare-v3-flow-bundle profile
                                              (add-page-json-fields
                                               {"flows" {(str (:id flow)) (flow->json flow)
                                                         (str (:id other)) (flow->json other)}}))]
    (assert-invalid-flow-import-rolls-back v3/import-files! cfg :duplicate-starting-frame)))

(t/deftest import-v1-rejects-duplicate-flow-ids-in-a-list
  (let [profile (th/create-profile* 1)
        flow    (first legacy-page-flows)
        other   (assoc (second legacy-page-flows) :id (:id flow))
        {:keys [cfg]} (prepare-v1-flow-bundle profile {:flows [flow other]})]
    (assert-invalid-flow-import-rolls-back v1/import-files! cfg :duplicate-flow-id)))

(t/deftest import-v3-rejects-incomplete-flow-in-a-list
  (let [profile (th/create-profile* 1)
        flow    (dissoc (flow->json (first legacy-page-flows)) "name")
        {:keys [cfg]} (prepare-v3-flow-bundle profile (add-page-json-fields {"flows" [flow]}))]
    (assert-invalid-flow-import-rolls-back v3/import-files! cfg :invalid-flow)))

(t/deftest import-v1-preserves-valid-canonical-flow-map
  (let [profile (th/create-profile* 1)
        flow    (first legacy-page-flows)
        {:keys [cfg source-file]} (prepare-v1-flow-bundle profile {:flows {(:id flow) flow}})
        imported (get-persisted-import (first (:file-ids (v1/import-files! cfg))))]
    (assert-imported-flows source-file imported [flow])))

(t/deftest import-v3-legacy-page-flows-charge-text-budget-once
  (let [profile (th/create-profile* 1)
        {:keys [cfg path source-file]}
        (prepare-v3-flow-bundle profile (add-page-json-fields {"flows" (mapv flow->json legacy-page-flows)}))
        size    (reduce + (text-entries-sizes path))
        result  (v3/import-files! (assoc cfg ::bfc/import-max-text-total-size size))
        saved   (get-persisted-import (first (:file-ids result)))
        error   (try-import-files! (assoc cfg ::bfc/import-max-text-total-size (dec size)))]
    (assert-imported-flows source-file saved legacy-page-flows)
    (t/is (= :binfile-text-total-too-large (:code error)))
    (t/is (= (dec size) (:max error)))))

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

(defn- file-entry?
  [name]
  (some? (re-matches #"files/[^/]+\.json" name)))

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

(t/deftest import-binfile-v3-drops-unresolved-tokens-source
  (let [profile  (th/create-profile* 1)
        other    (th/create-profile* 2)
        foreign  (prepare-tokens-file other 2 "foreign-token")
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        input    (export-to-zip (:id file))
        bundle   (prepare-bundle input file-entry?
                                 #(assoc % :tokens-source (:id foreign))
                                 {})
        result   (import-zip profile bundle)
        imported (bfc/get-file th/*system* (first (:file-ids result)))
        data     (:data imported)]
    (t/is (nil? (cfo/get-tokens-source data)))
    (t/is (not (contains? (tokens-lib-token-names (cfo/get-tokens-lib data))
                          "foreign-token")))))

(t/deftest import-binfile-v3-drops-self-tokens-source
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        input    (export-to-zip (:id file))
        file-id  (uuid/parse (bundle-file-id (read-zip-entries input)))
        bundle   (prepare-bundle input file-entry?
                                 #(assoc % :tokens-source file-id)
                                 {})
        result   (import-zip profile bundle)
        imported (bfc/get-file th/*system* (first (:file-ids result)))]
    (t/is (nil? (cfo/get-tokens-source (:data imported))))))

(t/deftest import-binfile-v3-remaps-tokens-source-to-linked-external-library
  (let [profile  (th/create-profile* 1)
        {:keys [library file]} (prepare-file-with-tokens-lib profile)
        output   (tmp/tempfile :suffix ".zip")]

    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/export-type :link-later)
         (assoc ::bfc/output (io/output-stream output))))

    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})

    (let [replacement (th/create-file* 3 {:profile-id (:id profile)
                                          :project-id (:default-project-id profile)
                                          :is-shared true
                                          :name (:name library)})
          result      (import-zip profile output)
          imported    (bfc/get-file th/*system* (first (:file-ids result)))]
      (t/is (= (:id replacement)
               (cfo/get-tokens-source (:data imported)))))))

(t/deftest import-binfile-v3-drops-unresolved-external-tokens-source
  (let [profile  (th/create-profile* 1)
        {:keys [library file]} (prepare-file-with-tokens-lib profile)
        output   (tmp/tempfile :suffix ".zip")]

    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/export-type :link-later)
         (assoc ::bfc/output (io/output-stream output))))

    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})

    (dotimes [i 2]
      (th/create-file* (+ 3 i) {:profile-id (:id profile)
                                :project-id (:default-project-id profile)
                                :is-shared true
                                :name (:name library)}))

    (let [result   (import-zip profile output)
          imported (bfc/get-file th/*system* (first (:file-ids result)))]
      (t/is (nil? (cfo/get-tokens-source (:data imported)))))))

(t/deftest import-binfile-v1-drops-unresolved-tokens-source
  (let [profile  (th/create-profile* 1)
        other    (th/create-profile* 2)
        foreign  (prepare-tokens-file other 2 "foreign-token")
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        _        (set-tokens-state-direct (:id file) (:id foreign))
        output   (tmp/tempfile :suffix ".penpot")]

    (v1/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/embed-assets false)
         (assoc ::bfc/include-libraries true))
     (io/output-stream output))

    (let [result   (-> th/*system*
                       (assoc ::bfc/project-id (:default-project-id profile))
                       (assoc ::bfc/profile-id (:id profile))
                       (assoc ::bfc/input output)
                       (v1/import-files!))
          imported (bfc/get-file th/*system* (first (:file-ids result)))]
      (t/is (nil? (cfo/get-tokens-source (:data imported)))))))

(t/deftest import-binfile-v1-drops-self-tokens-source
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        _        (set-raw-tokens-state-direct (:id file) (:id file))
        output   (tmp/tempfile :suffix ".penpot")]

    (v1/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/embed-assets false)
         (assoc ::bfc/include-libraries true))
     (io/output-stream output))

    (let [result   (-> th/*system*
                       (assoc ::bfc/project-id (:default-project-id profile))
                       (assoc ::bfc/profile-id (:id profile))
                       (assoc ::bfc/input output)
                       (v1/import-files!))
          imported (bfc/get-file th/*system* (first (:file-ids result)))]
      (t/is (nil? (cfo/get-tokens-source (:data imported)))))))

(t/deftest import-binfile-v1-remaps-tokens-source
  (let [profile  (th/create-profile* 1)
        {:keys [library file]} (prepare-file-with-tokens-lib profile)
        output   (tmp/tempfile :suffix ".penpot")]

    (v1/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/embed-assets false)
         (assoc ::bfc/include-libraries true))
     (io/output-stream output))

    (let [result       (-> th/*system*
                           (assoc ::bfc/project-id (:default-project-id profile))
                           (assoc ::bfc/profile-id (:id profile))
                           (assoc ::bfc/input output)
                           (v1/import-files!))
          files        (mapv #(bfc/get-file th/*system* %) (:file-ids result))
          imported     (first (filter #(some? (cfo/get-tokens-source (:data %))) files))
          imported-lib (first (filter #(= (:name library) (:name %)) files))]
      (t/is (some? imported))
      (t/is (some? imported-lib))
      (t/is (= (:id imported-lib)
               (cfo/get-tokens-source (:data imported)))))))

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

(defn- add-image-fill
  [profile file row]
  (let [page-id  (uuid/next)
        shape-id (uuid/next)]
    (update-file! :profile-id (:id profile) :file-id (:id file)
                  :changes [{:type :add-page :name "Image" :id page-id}
                            (assoc-in (th/add-rect-change page-id shape-id) [:obj :fills]
                                      [{:fill-opacity 1
                                        :fill-image (select-keys row [:id :width :height :mtype])}])])
    [:data :pages-index page-id :objects shape-id :fills 0 :fill-image :id]))

(defn- prepare-marked-image
  [mark indirect?]
  (let [profile (th/create-profile* 1)
        image   (prepare-file-with-media-object profile)
        file    (:file image)
        row     (:row image)
        project (th/create-project* 2 {:profile-id (:id profile) :team-id (:default-team-id profile)})
        opts    {:profile-id (:id profile) :project-id (:id project)}
        root    (th/create-file* 2 (assoc opts :name "Consumer"))
        via     (when indirect? (th/create-file* 3 (assoc opts :is-shared true)))]
    (th/db-update! :file {:is-shared true} {:id (:id file)})
    (when via
      (th/link-file-to-library* {:file-id (:id root) :library-id (:id via)}))
    (th/link-file-to-library* {:file-id (:id (or via root)) :library-id (:id file)})
    (let [library-path (add-image-fill profile file row)]
      (th/db-update! mark {:deleted-at (ct/now)}
                     {:id (if (= mark :file) (:id file) (:project-id file))})
      (assoc image :profile profile :root root :library-path library-path
             :root-path (add-image-fill profile root row)))))

(defn- check-marked-image-roundtrip
  [variant mode mark indirect?]
  (let [{:keys [profile file root row storage sobject library-path root-path]}
        (prepare-marked-image mark indirect?)

        output  (tmp/tempfile :suffix ".penpot")
        hash    (sto/calculate-hash (sto/get-object-bytes storage sobject))
        merge?  (= mode :merge-libraries)
        cfg     (assoc th/*system* ::bfc/file-ids #{(:id root)} ::bfc/profile-id (:id profile))
        profile (assoc profile :default-project-id (:project-id root))]
    (if (= variant :v1)
      (v1/export-files! (assoc cfg ::bfc/include-libraries (not merge?) ::bfc/embed-assets merge?)
                        (io/output-stream output))
      (v3/export-files! (assoc cfg ::bfc/export-type mode ::bfc/variant variant
                               ::bfc/output (io/output-stream output))))
    (sto/del-object! storage (:id sobject))
    (let [ids    (if (= variant :v1)
                   (:file-ids (v1/import-files! (assoc cfg ::bfc/project-id (:project-id root)
                                                       ::bfc/input output)))
                   (import-bundle profile output))
          files  (mapv #(bfc/get-file th/*system* % :realize? true) ids)
          copy   (some #(when (= (:name (if merge? root file)) (:name %)) %) files)
          media  (first (bfc/get-file-media th/*system* copy))]
      (t/is (some? copy))
      (t/is (some? media))
      (when media
        (t/is (= (:id copy) (:file-id (th/db-get :file-media-object {:id (:id media)}))))
        (t/is (= (:id media) (get-in copy (if merge? root-path library-path))))
        (t/is (not= (:id row) (:id media)))
        (t/is (not= (:id sobject) (:media-id media)))
        (let [object (sto/get-object storage (:media-id media))]
          (t/is (= hash (sto/calculate-hash (sto/get-object-bytes storage object)))))))))

(t/deftest v3-includes-marked-library-image
  (check-marked-image-roundtrip :verbose :include-libraries :file false))

(t/deftest compact-includes-indirect-marked-project-image
  (check-marked-image-roundtrip :compact :include-libraries :project true))

(t/deftest v3-merges-marked-project-image
  (check-marked-image-roundtrip :verbose :merge-libraries :project false))

(t/deftest compact-merges-indirect-marked-library-image
  (check-marked-image-roundtrip :compact :merge-libraries :file true))

(t/deftest v1-includes-marked-project-image
  (check-marked-image-roundtrip :v1 :include-libraries :project false))

(t/deftest v1-merges-marked-library-image
  (check-marked-image-roundtrip :v1 :merge-libraries :file false))

(defn- image-descriptor
  [file row]
  (str "files/" (:id file) "/media/" (:id row) ".json"))

(t/deftest v3-inclusion-does-not-share-marked-owners-between-roots
  (let [{:keys [profile file root row]} (prepare-marked-image :file false)
        other   (th/create-file* 4 {:profile-id (:id profile) :project-id (:project-id root)})
        _       (add-image-fill profile other row)
        entries (read-zip-entries (export-file root :include-libraries true :preceding-file-id (:id other)))]
    (t/is (contains? entries (image-descriptor file row)))
    (t/is (contains? entries (image-descriptor root row)))
    (t/is (contains? entries (str "files/" (:id other) ".json")))
    (t/is (not (contains? entries (image-descriptor other row))))))

(t/deftest v3-inclusion-rejects-marked-dependency-requested-as-root
  (let [{:keys [profile file root]} (prepare-marked-image :file false)
        output (tmp/tempfile :suffix ".zip")]
    (t/is (= :object-not-found
             (try
               (v3/export-files! (assoc th/*system* ::bfc/file-ids #{(:id root) (:id file)}
                                        ::bfc/profile-id (:id profile)
                                        ::bfc/export-type :include-libraries
                                        ::bfc/output (io/output-stream output)))
               (catch Exception e (th/ex-code e)))))))

(t/deftest v3-inclusion-omits-marked-media-of-marked-dependency
  (let [{:keys [file root row]} (prepare-marked-image :file false)]
    (th/db-update! :file-media-object {:deleted-at (ct/now)} {:id (:id row)})
    (let [entries (read-zip-entries (export-file root :include-libraries true))]
      (t/is (not (contains? entries (image-descriptor root row))))
      (t/is (not (contains? entries (image-descriptor file row)))))))

(t/deftest v3-inclusion-omits-marked-image-behind-private-library
  (let [{:keys [file root row]} (prepare-marked-image :file false)]
    (th/db-update! :file {:is-shared false} {:id (:id file)})
    (let [entries (read-zip-entries (export-file root :include-libraries true))]
      (t/is (not (contains? entries (image-descriptor root row)))))))

(t/deftest v3-inclusion-omits-marked-image-behind-foreign-library
  (let [{:keys [root row]} (prepare-marked-image :file true)
        foreign (th/create-profile* 2)
        link    (th/db-get :file-library-rel {:file-id (:id root)})]
    (th/db-update! :file {:project-id (:default-project-id foreign)} {:id (:library-file-id link)})
    (let [entries (read-zip-entries (export-file root :include-libraries true))]
      (t/is (not (contains? entries (image-descriptor root row)))))))

(defn- check-marked-image-omitted
  [mode]
  (let [{:keys [root row]} (prepare-marked-image :file false)
        output (tmp/tempfile :suffix ".zip")]
    (v3/export-files! (assoc th/*system* ::bfc/file-ids #{(:id root)} ::bfc/export-type mode
                             ::bfc/output (io/output-stream output)))
    (t/is (not (contains? (read-zip-entries output) (image-descriptor root row))))))

(t/deftest detach-omits-marked-image
  (check-marked-image-omitted :detach-libraries))

(t/deftest link-later-omits-marked-image
  (check-marked-image-omitted :link-later))

(t/deftest duplicate-omits-marked-library-image
  (let [{:keys [profile root]} (prepare-marked-image :file false)
        out (th/command! {::th/type :duplicate-file ::rpc/profile-id (:id profile)
                          :file-id (:id root) :name "Copy"})
        id  (get-in out [:result :id])]
    (t/is (some? id))
    (t/is (empty? (th/db-query :file-media-object {:file-id id})))))

(t/deftest v3-export-omits-media-from-another-team
  (let [victim-profile (th/create-profile* 1)
        {:keys [row]}  (prepare-file-with-media-object victim-profile)
        attacker       (th/create-profile* 2)
        attacker-file  (th/create-file* 2 {:profile-id (:id attacker)
                                           :project-id (:default-project-id attacker)
                                           :is-shared false})
        _              (update-file!
                        :profile-id (:id attacker)
                        :file-id (:id attacker-file)
                        :revn 0
                        :vern 0
                        :changes [{:type :add-media :object row}])
        entries        (read-zip-entries (export-file attacker-file))]
    (t/is (contains? entries (str "files/" (:id attacker-file) ".json")))
    (t/is (not (contains? entries (str "files/" (:id attacker-file)
                                       "/media/" (:id row) ".json"))))
    (t/is (not-any? #(str/starts-with? % (str "objects/" (:media-id row) "."))
                    (keys entries)))))

(t/deftest v3-export-keeps-media-from-same-team-file
  (let [profile (th/create-profile* 1)
        {:keys [row]} (prepare-file-with-media-object profile)
        file2   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        _       (update-file!
                 :profile-id (:id profile)
                 :file-id (:id file2)
                 :revn 0
                 :vern 0
                 :changes [{:type :add-media :object row}])
        entries (read-zip-entries (export-file file2))]
    (t/is (contains? entries (str "files/" (:id file2)
                                  "/media/" (:id row) ".json")))
    (t/is (some #(str/starts-with? % (str "objects/" (:media-id row) "."))
                (keys entries)))))

(t/deftest v3-export-omits-soft-deleted-same-team-media
  (let [profile (th/create-profile* 1)
        {:keys [row]} (prepare-file-with-media-object profile)
        file2   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        _       (update-file!
                 :profile-id (:id profile)
                 :file-id (:id file2)
                 :revn 0
                 :vern 0
                 :changes [{:type :add-media :object row}])
        _       (th/db-update! :file-media-object
                               {:deleted-at (ct/now)}
                               {:id (:id row)})
        entries (read-zip-entries (export-file file2))]
    (t/is (contains? entries (str "files/" (:id file2) ".json")))
    (t/is (not (contains? entries (str "files/" (:id file2)
                                       "/media/" (:id row) ".json"))))
    (t/is (not-any? #(str/starts-with? % (str "objects/" (:media-id row) "."))
                    (keys entries)))))

(t/deftest v3-export-omits-media-from-deleted-same-team-file
  (let [profile (th/create-profile* 1)
        {:keys [file row]} (prepare-file-with-media-object profile)
        file2   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})
        _       (update-file!
                 :profile-id (:id profile)
                 :file-id (:id file2)
                 :revn 0
                 :vern 0
                 :changes [{:type :add-media :object row}])
        _       (th/db-update! :file {:deleted-at (ct/now)} {:id (:id file)})
        entries (read-zip-entries (export-file file2))]
    (t/is (contains? entries (str "files/" (:id file2) ".json")))
    (t/is (not (contains? entries (str "files/" (:id file2)
                                       "/media/" (:id row) ".json"))))
    (t/is (not-any? #(str/starts-with? % (str "objects/" (:media-id row) "."))
                    (keys entries)))))

(t/deftest v3-export-omits-media-from-deleted-same-team-project
  (let [profile (th/create-profile* 1)
        {:keys [file row]} (prepare-file-with-media-object profile)
        project (th/create-project* 2 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        file2   (th/create-file* 2 {:profile-id (:id profile)
                                    :project-id (:id project)
                                    :is-shared false})
        _       (update-file!
                 :profile-id (:id profile)
                 :file-id (:id file2)
                 :revn 0
                 :vern 0
                 :changes [{:type :add-media :object row}])
        _       (th/db-update! :project
                               {:deleted-at (ct/now)}
                               {:id (:project-id file)})
        entries (read-zip-entries (export-file file2))]
    (t/is (contains? entries (str "files/" (:id file2) ".json")))
    (t/is (not (contains? entries (str "files/" (:id file2)
                                       "/media/" (:id row) ".json"))))
    (t/is (not-any? #(str/starts-with? % (str "objects/" (:media-id row) "."))
                    (keys entries)))))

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

(t/deftest export-binfile-v3-compact
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id-1 shape-id]} (prepare-simple-file-with-ids profile)
        output  (tmp/tempfile :suffix ".zip")]

    (v3/export-files!
     (bfc/export-cfg th/*system*
                     {:file-ids    #{file-id}
                      :export-type :detach-libraries
                      :profile-id  (:id profile)
                      :variant     :compact
                      :output      (io/output-stream output)}))

    ;; Verify manifest version
    (let [manifest (v3/get-manifest th/*system* output)]
      (t/is (= 2 (:version manifest))))

    (let [result (-> th/*system*
                     (assoc ::bfc/project-id (:default-project-id profile))
                     (assoc ::bfc/profile-id (:id profile))
                     (assoc ::bfc/team-id (:default-team-id profile))
                     (assoc ::bfc/input output)
                     (v3/import-files!))]
      (t/is (= 1 (count (:file-ids result))))
      (t/is (every? uuid? (:file-ids result)))

      ;; Verify imported data has correct shapes with preserved geometry
      (let [imported-id  (first (:file-ids result))
            imported-data (-> (bfc/get-file th/*system* imported-id {:realize? true})
                              :data)
            pages-index   (get imported-data :pages-index)
            page          (get pages-index page-id-1)
            shape         (get-in page [:objects shape-id])]
        (t/is page "page should exist after import")
        (t/is shape "shape should exist after import")
        (t/is (= :rect (:type shape)))
        (t/is (mth/close? (:x shape) 0))
        (t/is (mth/close? (:y shape) 0))
        (t/is (mth/close? (:width shape) 0.01))
        (t/is (mth/close? (:height shape) 0.01))))))

(t/deftest export-binfile-v3-compact-round-trip
  (let [profile    (th/create-profile* 1)
        {:keys [file-id page-id-1 shape-id]} (prepare-simple-file-with-ids profile)
        output1    (tmp/tempfile :suffix ".zip")
        output2    (tmp/tempfile :suffix ".zip")]

    (v3/export-files!
     (bfc/export-cfg th/*system*
                     {:file-ids    #{file-id}
                      :export-type :detach-libraries
                      :profile-id  (:id profile)
                      :variant     :compact
                      :output      (io/output-stream output1)}))

    ;; Verify compact manifest
    (let [manifest (v3/get-manifest th/*system* output1)]
      (t/is (= 2 (:version manifest))))

    (let [result      (-> th/*system*
                          (assoc ::bfc/project-id (:default-project-id profile))
                          (assoc ::bfc/profile-id (:id profile))
                          (assoc ::bfc/team-id (:default-team-id profile))
                          (assoc ::bfc/input output1)
                          (v3/import-files!))
          imported-id (first (:file-ids result))]

      ;; Re-export with the verbose layout and verify the round trip.
      (v3/export-files!
       (bfc/export-cfg th/*system*
                       {:file-ids    #{imported-id}
                        :export-type :detach-libraries
                        :profile-id  (:id profile)
                        :variant     :verbose
                        :output      (io/output-stream output2)}))

      (let [manifest2 (v3/get-manifest th/*system* output2)
            result2   (-> th/*system*
                          (assoc ::bfc/project-id (:default-project-id profile))
                          (assoc ::bfc/profile-id (:id profile))
                          (assoc ::bfc/team-id (:default-team-id profile))
                          (assoc ::bfc/input output2)
                          (v3/import-files!))]
        (t/is (= 1 (:version manifest2)) "a verbose re-export marks version 1")
        (t/is (= 1 (count (:file-ids result2))))
        (t/is (every? uuid? (:file-ids result2)))

        ;; Verify shapes survive the compact -> import -> legacy re-export round-trip
        (let [reimported-id   (first (:file-ids result2))
              reimported-data (-> (bfc/get-file th/*system* reimported-id {:realize? true})
                                  :data)
              pages-index     (get reimported-data :pages-index)
              page            (get pages-index page-id-1)
              shape           (get-in page [:objects shape-id])]
          (t/is page "page should exist after round-trip")
          (t/is shape "shape should exist after round-trip")
          (t/is (= :rect (:type shape)))
          (t/is (mth/close? (:x shape) 0))
          (t/is (mth/close? (:y shape) 0))
          (t/is (mth/close? (:width shape) 0.01))
          (t/is (mth/close? (:height shape) 0.01)))))))

(t/deftest export-binfile-v3-compact-page-structure
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id-1 shape-id]} (prepare-simple-file-with-ids profile)
        output  (tmp/tempfile :suffix ".zip")]

    (v3/export-files!
     (bfc/export-cfg th/*system*
                     {:file-ids    #{file-id}
                      :export-type :detach-libraries
                      :profile-id  (:id profile)
                      :variant     :compact
                      :output      (io/output-stream output)}))

    (with-open [^ZipFile zip (ZipFile. (fs/file output))]
      (let [entries     (iterator-seq (.entries zip))
            page-path   (str "files/" file-id "/pages/" page-id-1 ".json")
            chunk-path  (str "files/" file-id "/pages/" page-id-1 "/chunks/0.json")
            page-entry  (.getEntry zip page-path)
            chunk-entry (.getEntry zip chunk-path)]

        (t/is page-entry "compact page entry should exist")
        (t/is chunk-entry "the page should have its chunk")
        (t/is (= ZipEntry/DEFLATED (.getMethod chunk-entry))
              "the compact layout keeps writing deflated json chunks")

        ;; Per-shape entries should NOT exist in compact format
        (doseq [^java.util.zip.ZipEntry entry entries]
          (let [name (.getName entry)]
            (t/is (or (= name chunk-path)
                      (not (.startsWith name (str "files/" file-id "/pages/" page-id-1 "/"))))
                  (str "should not have per-shape entries: " name))))

        (t/testing "the page entry names its chunks and carries no shapes"
          (with-open [reader (io/reader (.getInputStream zip page-entry))]
            (let [page-data (cjson/read reader :key-fn cjson/read-kebab-key)]
              (t/is (= 1 (:chunks page-data)))
              (t/is (not (contains? page-data :objects))))))

        (t/testing "the chunk carries the shapes as JSONL"
          (with-open [in (.getInputStream zip chunk-entry)]
            (let [chunk-data (into {} (read-lines (io/reader in)))]
              (t/is (> (count chunk-data) 0)
                    "the chunk should not be empty")
              (t/is (contains? chunk-data (keyword (str shape-id)))
                    "the chunk should contain the shape"))))))))

(t/deftest export-binfile-v3-compact-round-trip-tree
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 2 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})
        page-id  (uuid/next)
        frame-id (uuid/next)
        group-id (uuid/next)
        rect-id  (uuid/next)
        output   (tmp/tempfile :suffix ".zip")]

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :changes
     [{:type :add-page :name "tree" :id page-id}])

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :changes
     [{:type :add-obj
       :page-id page-id
       :id frame-id
       :parent-id uuid/zero
       :frame-id uuid/zero
       :components-v2 true
       :obj (cts/setup-shape
             {:id frame-id :name "Board" :type :frame
              :x 0 :y 0 :width 400 :height 300
              :parent-id uuid/zero :frame-id uuid/zero})}
      {:type :add-obj
       :page-id page-id
       :id group-id
       :parent-id frame-id
       :frame-id frame-id
       :components-v2 true
       :obj (-> (cts/setup-shape
                 {:id group-id :name "Group" :type :group
                  :x 10 :y 10 :width 100 :height 80
                  :parent-id frame-id :frame-id frame-id})
                (assoc :opacity 1
                       :blend-mode :normal
                       :layout-item-h-sizing :fix
                       :layout-item-v-sizing :fix
                       :layout-item-absolute false
                       :touched #{}
                       :constraints-h :left
                       :constraints-v :top))}
      {:type :add-obj
       :page-id page-id
       :id rect-id
       :parent-id group-id
       :frame-id frame-id
       :components-v2 true
       :obj (cts/setup-shape
             {:id rect-id :name "Rect" :type :rect
              :x 20 :y 20 :width 40 :height 30
              :parent-id group-id :frame-id frame-id})}])

    (let [source (-> (bfc/get-file th/*system* (:id file) {:realize? true})
                     :data :pages-index (get page-id))]
      (v3/export-files!
       (bfc/export-cfg th/*system*
                       {:file-ids    #{(:id file)}
                        :export-type :detach-libraries
                        :profile-id  (:id profile)
                        :variant     :compact
                        :output      (io/output-stream output)}))

      ;; The stored shapes carry no id that the key or the tree rebuilds
      (with-open [^ZipFile zip (ZipFile. (fs/file output))]
        (let [page-path  (str "files/" (:id file) "/pages/" page-id ".json")
              chunk-path (str "files/" (:id file) "/pages/" page-id "/chunks/0.json")
              page-entry (.getEntry zip page-path)
              chunk      (.getEntry zip chunk-path)]
          (t/is (some? page-entry) "compact page entry should exist")

          (with-open [reader (io/reader (.getInputStream zip page-entry))]
            (let [page-data (cjson/read reader :key-fn cjson/read-kebab-key)]
              (t/is (= 1 (:chunks page-data)) "the page entry names its chunk")
              (t/is (not (contains? page-data :objects))
                    "the shapes do not travel in the page entry")))

          (t/is (some? chunk) "the page should have its chunk")
          (with-open [in (.getInputStream zip chunk)]
            (let [stored-objects (into {} (read-lines (io/reader in)))]
              (doseq [id [frame-id group-id rect-id]]
                (let [stored (get stored-objects (keyword (str id)))]
                  (t/is (some? stored) (str "stored shape " id))
                  (t/is (not (contains? stored :id)) (str "no :id on " id))
                  (t/is (contains? stored :parent-id)
                        (str "the parent stays as data on " id))
                  (t/is (contains? stored :frame-id)
                        (str "the frame stays as data on " id))))

              ;; The group carried only default values, an empty set and the
              ;; two sizing keys, which are kept on purpose
              (let [stored (get stored-objects (keyword (str group-id)))]
                (doseq [k [:opacity :blend-mode :layout-item-absolute :touched
                           :constraints-h :constraints-v]]
                  (t/is (not (contains? stored k)) (str "no " k " on the group")))
                (doseq [k [:layout-item-h-sizing :layout-item-v-sizing]]
                  (t/is (contains? stored k) (str k " stays on the group"))))))))

      ;; And the import rebuilds them
      (let [result      (-> th/*system*
                            (assoc ::bfc/project-id (:default-project-id profile))
                            (assoc ::bfc/profile-id (:id profile))
                            (assoc ::bfc/team-id (:default-team-id profile))
                            (assoc ::bfc/input output)
                            (v3/import-files!))
            imported-id (first (:file-ids result))
            imported    (-> (bfc/get-file th/*system* imported-id {:realize? true})
                            :data :pages-index (get page-id))]

        (t/is (some? imported) "page should exist after import")

        (doseq [id [frame-id group-id rect-id]]
          (doseq [k [:id :parent-id :frame-id :x :y :width :height]]
            (t/is (= (get-in source [:objects id k])
                     (get-in imported [:objects id k]))
                  (str k " of " id " reads back unchanged"))))

        (let [group (get-in imported [:objects group-id])
              rect  (get-in imported [:objects rect-id])]
          (t/is (= 1 (:opacity group)) "a default value comes back")
          (t/is (= :normal (:blend-mode group)))
          (t/is (false? (:layout-item-absolute group)))
          (t/is (= :fix (:layout-item-h-sizing group))
                "the sizing survives verbatim")
          (t/is (= :left (:constraints-h group)))
          (t/is (= :top (:constraints-v group)))
          (t/is (not (contains? group :touched))
                "an empty set reads back as absent")
          (t/is (= :scale (:constraints-h rect)) "the derived constraint comes back")
          (t/is (= :scale (:constraints-v rect))))

        (t/is (= uuid/zero (:frame-id (get-in imported [:objects frame-id])))
              "a top-level frame keeps the zero frame")
        (t/is (= frame-id (:parent-id (get-in imported [:objects group-id])))
              "a group inside a frame keeps its parent")
        (t/is (= frame-id (:frame-id (get-in imported [:objects rect-id])))
              "a shape inside a group keeps the frame of the group")))))

(t/deftest import-binfile-v3-compact-keeps-the-stored-ids
  ;; A version 2 package written before the pruning carries `:id` inside every
  ;; object (any writer that still does). The reader fills only what is absent,
  ;; so a stored id remains untouched.
  (let [profile    (th/create-profile* 1)
        {:keys [file-id page-id-1 shape-id]} (prepare-simple-file-with-ids profile)
        output     (tmp/tempfile :suffix ".zip")
        output2    (tmp/tempfile :suffix ".zip")
        injected   (uuid/next)
        chunk-path (str "files/" file-id "/pages/" page-id-1 "/chunks/0.json")]

    (v3/export-files!
     (bfc/export-cfg th/*system*
                     {:file-ids    #{file-id}
                      :export-type :detach-libraries
                      :profile-id  (:id profile)
                      :variant     :compact
                      :output      (io/output-stream output)}))

    ;; Rewrite only the chunk entry, injecting an id that differs from the key
    (with-open [in  (ZipInputStream. (io/input-stream output))
                out (ZipOutputStream. (io/output-stream output2))]
      (loop []
        (when-let [^ZipEntry entry (.getNextEntry in)]
          (let [path (.getName entry)]
            (.putNextEntry out (ZipEntry. path))
            (if (= path chunk-path)
              (let [lines  (read-lines
                            (java.io.InputStreamReader.
                             (java.io.ByteArrayInputStream. (.readAllBytes in))
                             java.nio.charset.StandardCharsets/UTF_8))
                    writer (io/writer out)]
                (doseq [[k value] lines]
                  (cjson/write writer
                               [(if (keyword? k) (name k) (str k))
                                (cond-> value
                                  (= (keyword (str shape-id)) k)
                                  (assoc :id (str injected)))]
                               :key-fn cjson/write-camel-key)
                  (.write writer "\n"))
                (.flush writer))
              (.transferTo ^java.io.InputStream in out))
            (.closeEntry out)
            (recur)))))

    (let [result   (-> th/*system*
                       (assoc ::bfc/project-id (:default-project-id profile))
                       (assoc ::bfc/profile-id (:id profile))
                       (assoc ::bfc/team-id (:default-team-id profile))
                       (assoc ::bfc/input output2)
                       (v3/import-files!))
          imported (-> (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})
                       :data :pages-index (get page-id-1))]
      (t/is (some? imported) "page should exist after import")
      (t/is (= injected (get-in imported [:objects shape-id :id]))
            "the stored id is not overwritten by the key"))))

;; --- CHUNKED PAGES

(defn- add-page-with-rects
  "A file with one page that holds `shapes` rects and nothing else, for the
  tests that need a page with several shapes."
  [profile shapes]
  (let [file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)
                                     :is-shared false})
        page-id  (uuid/next)
        rect-ids (vec (repeatedly shapes uuid/next))]
    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :changes
     (into [{:type :add-page :name "chunks" :id page-id}]
           (map (fn [id]
                  {:type :add-obj
                   :page-id page-id
                   :id id
                   :parent-id uuid/zero
                   :frame-id uuid/zero
                   :components-v2 true
                   :obj (cts/setup-shape
                         {:id id
                          :name (str "rect " id)
                          :type :rect
                          :x 10 :y 20 :width 30 :height 40
                          :parent-id uuid/zero
                          :frame-id uuid/zero})}))
           rect-ids))
    {:file-id (:id file) :page-id page-id :rect-ids rect-ids}))

(def ^:private text-content
  "The minimal valid text tree the changes machinery accepts; the management
  tests use the same shape."
  {:type "root"
   :children [{:type "paragraph-set"
               :children [{:type "paragraph"
                           :children [{:text "cheap meds"}]}]}]})

(defn- add-page-with-texts
  "A file with one page that holds two texts identical except for `:grow-type`:
  one carries `:fixed` and the other has no key at all."
  [profile]
  (let [file      (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)
                                      :is-shared false})
        page-id   (uuid/next)
        fixed-id  (uuid/next)
        absent-id (uuid/next)
        text      (fn [id grow-type]
                    (cond-> (cts/setup-shape
                             {:id id :name "text" :type :text
                              :x 10 :y 20 :width 100 :height 20
                              :parent-id uuid/zero :frame-id uuid/zero
                              :content text-content})
                      grow-type (assoc :grow-type :fixed)))]

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :changes
     [{:type :add-page :name "texts" :id page-id}
      {:type :add-obj :page-id page-id :id fixed-id
       :parent-id uuid/zero :frame-id uuid/zero :components-v2 true
       :obj (text fixed-id true)}
      {:type :add-obj :page-id page-id :id absent-id
       :parent-id uuid/zero :frame-id uuid/zero :components-v2 true
       :obj (text absent-id false)}])

    {:file-id (:id file) :page-id page-id
     :fixed-id fixed-id :absent-id absent-id}))

(defn- export-compact!
  "Exports `file-id` with the compact layout. A `budget` overrides the chunk
  size, so a test can force several chunks without a page of megabytes."
  [file-id output budget]
  (with-redefs-fn (cond-> {} (some? budget) (assoc #'pc/default-chunk-size budget))
    (fn []
      (v3/export-files!
       (assoc th/*system*
              ::bfc/file-ids #{file-id}
              ::bfc/export-type :detach-libraries
              ::bfc/variant :compact
              ::bfc/output (io/output-stream output))))))

(t/deftest export-binfile-v3-compact-page-compacts-each-shape-in-the-chunk
  ;; The page writer compacts one shape at a time inside the chunk serializer,
  ;; with the same helper the page pass uses, so it never builds a compacted
  ;; copy of the page. The emitted line is exactly what that helper produces.
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id rect-ids]} (add-page-with-rects profile 2)
        output  (tmp/tempfile :suffix ".zip")
        source  (-> (bfc/get-file th/*system* file-id {:realize? true})
                    :data :pages-index (get page-id))]

    (export-compact! file-id output nil)

    (with-open [zip (ZipFile. (fs/file output))]
      (let [path     (pc/chunk-path file-id page-id 0)
            lines    (-> (.getInputStream zip (.getEntry zip path))
                         (io/reader)
                         (slurp)
                         (.split "\n")
                         (vec))
            expected (set (map (fn [id]
                                 (#'v3/serialize-shape
                                  id (fsc/compact-object id (get-in source [:objects id]))))
                               (keys (:objects source))))]
        (t/is (= (count (:objects source)) (count lines))
              "one line per shape of the page, the root frame included")
        (t/is (= expected (set lines))
              "every line is the compact-object of its shape")))))

(defn- export-compact-zstd!
  "Exports `file-id` with the zstd compact layout. A `budget` overrides the
  chunk size, so a test can force several chunks without a page of megabytes."
  [file-id output budget]
  (with-redefs-fn (cond-> {} (some? budget) (assoc #'pc/compressed-chunk-size budget))
    (fn []
      (v3/export-files!
       (assoc th/*system*
              ::bfc/file-ids #{file-id}
              ::bfc/export-type :detach-libraries
              ::bfc/variant :compact-zstd
              ::bfc/output (io/output-stream output))))))

(defn- read-zip-json
  [^ZipFile zip path]
  (with-open [reader (io/reader (.getInputStream zip (.getEntry zip path)))]
    (cjson/read reader :key-fn cjson/read-kebab-key)))

(defn- read-zstd-zip-json
  [^ZipFile zip path]
  (with-open [in     (ZstdInputStream. (.getInputStream zip (.getEntry zip path)))
              reader (java.io.InputStreamReader. in java.nio.charset.StandardCharsets/UTF_8)]
    (cjson/read reader :key-fn cjson/read-kebab-key)))

(defn- import-package
  ([profile input] (import-package profile input nil))
  ([profile input extra]
   (-> th/*system*
       (merge extra)
       (assoc ::bfc/project-id (:default-project-id profile))
       (assoc ::bfc/profile-id (:id profile))
       (assoc ::bfc/team-id (:default-team-id profile))
       (assoc ::bfc/input input)
       (v3/import-files!))))

(defn- assert-compact-package-signal
  [variant]
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id rect-ids]} (add-page-with-rects profile 2)
        output (tmp/tempfile :suffix ".zip")]
    (v3/export-files!
     (bfc/export-cfg th/*system* {:file-ids #{file-id}
                                  :export-type :detach-libraries
                                  :profile-id (:id profile)
                                  :variant variant
                                  :output (io/output-stream output)}))
    (let [manifest (v3/get-manifest th/*system* output)
          file-entry (with-open [zip (ZipFile. (fs/file output))]
                       (read-zip-json zip (str "files/" file-id ".json")))]
      (t/is (contains? (:features (first (:files manifest))) cfeat/binfile-compact-feature))
      (t/is (not (contains? (set (:features file-entry)) cfeat/binfile-compact-feature))))
    (let [writes (atom 0)
          cause (with-redefs [cfeat/supported-features (disj cfeat/supported-features cfeat/binfile-compact-feature)
                              bfc/save-file! (fn [& _] (swap! writes inc))
                              sto/put-object! (fn [& _] (swap! writes inc))]
                  (try (import-package profile output)
                       (catch clojure.lang.ExceptionInfo e e)))]
      (t/is (= :feature-not-supported (:code (ex-data cause))))
      (t/is (zero? @writes)))
    (let [result   (import-package profile output)
          imported (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})]
      (t/is (not (contains? (:features imported) cfeat/binfile-compact-feature)))
      (t/is (every? #(contains? (get-in imported [:data :pages-index page-id :objects]) %) rect-ids)))))

(t/deftest compact-package-carries-a-nonpersistent-feature-signal
  (with-redefs [cfeat/get-enabled-features (fn [& _] (disj cfeat/supported-features cfeat/binfile-compact-feature))]
    (assert-compact-package-signal :compact)))

(t/deftest compact-zstd-package-carries-a-nonpersistent-feature-signal
  (with-redefs [cfeat/get-enabled-features (fn [& _] (disj cfeat/supported-features cfeat/binfile-compact-feature))]
    (assert-compact-package-signal :compact-zstd)))

(t/deftest verbose-package-does-not-carry-the-compact-signal
  (with-redefs [cfeat/get-enabled-features (fn [& _] (disj cfeat/supported-features cfeat/binfile-compact-feature))]
    (let [profile (th/create-profile* 1)
          {:keys [file-id]} (add-page-with-rects profile 1)
          output (tmp/tempfile :suffix ".zip")]
      (v3/export-files!
       (bfc/export-cfg th/*system* {:file-ids    #{file-id}
                                    :export-type :detach-libraries
                                    :profile-id  (:id profile)
                                    :variant     :verbose
                                    :output      (io/output-stream output)}))
      (t/is (not (contains? (:features (first (:files (v3/get-manifest th/*system* output))))
                            cfeat/binfile-compact-feature))))))

(t/deftest export-binfile-v3-compact-round-trip-align-self
  ;; Absence means automatic alignment and the sidebar clears the override with
  ;; nil, so the value is data: the compact layout writes an explicit
  ;; `:stretch`/`:center` and never invents the key on a shape that has none.
  (let [profile    (th/create-profile* 1)
        file       (th/create-file* 2 {:profile-id (:id profile)
                                       :project-id (:default-project-id profile)
                                       :is-shared false})
        page-id    (uuid/next)
        frame-id   (uuid/next)
        auto-id    (uuid/next)
        stretch-id (uuid/next)
        center-id  (uuid/next)
        output     (tmp/tempfile :suffix ".zip")
        child      (fn [id name x align-self]
                     {:type        :add-obj
                      :page-id     page-id
                      :id          id
                      :parent-id   frame-id
                      :frame-id    frame-id
                      :components-v2 true
                      :obj (cond-> (cts/setup-shape
                                    {:id id :name name :type :rect
                                     :x x :y 0 :width 40 :height 20
                                     :parent-id frame-id :frame-id frame-id})
                             (some? align-self)
                             (assoc :layout-item-align-self align-self))})]

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :changes
     [{:type :add-page :name "flex" :id page-id}])

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :changes
     [{:type        :add-obj
       :page-id     page-id
       :id          frame-id
       :parent-id   uuid/zero
       :frame-id    uuid/zero
       :components-v2 true
       :obj (-> (cts/setup-shape
                 {:id frame-id :name "Flex" :type :frame
                  :x 0 :y 0 :width 400 :height 200
                  :parent-id uuid/zero :frame-id uuid/zero})
                (assoc :layout-flex-dir :row))}
      (child auto-id "Auto" 0 nil)
      (child stretch-id "Stretch" 40 :stretch)
      (child center-id "Center" 80 :center)])

    (export-compact! (:id file) output nil)

    (t/testing "the chunk stores the value and never invents it"
      (with-open [^ZipFile zip (ZipFile. (fs/file output))]
        (let [chunk-path (str "files/" (:id file) "/pages/" page-id "/chunks/0.json")
              stored     (into {} (read-lines
                                   (io/reader (.getInputStream zip (.getEntry zip chunk-path)))))]
          (t/is (not (contains? (get stored (keyword (str auto-id)))
                                :layout-item-align-self))
                "an absent alignment stays absent")
          (t/is (= "stretch" (:layout-item-align-self
                              (get stored (keyword (str stretch-id)))))
                "an explicit stretch is written")
          (t/is (= "center" (:layout-item-align-self
                             (get stored (keyword (str center-id)))))
                "an explicit center is written"))))

    (t/testing "and the import reads the three states back"
      (let [result   (import-package profile output)
            imported (-> (bfc/get-file th/*system* (first (:file-ids result))
                                       {:realize? true})
                         :data :pages-index (get page-id))]
        (t/is (not (contains? (get-in imported [:objects auto-id])
                              :layout-item-align-self))
              "the key is not materialized on the absent child")
        (t/is (= :stretch (get-in imported [:objects stretch-id
                                            :layout-item-align-self])))
        (t/is (= :center (get-in imported [:objects center-id
                                           :layout-item-align-self])))))))

(t/deftest export-binfile-v3-compact-round-trip-grow-type
  ;; The compaction must not turn an absent :grow-type into :fixed: a text
  ;; without the key is re-measured after a style change and one carrying
  ;; :fixed is not. The importer serializes, decodes and cleans every shape, so
  ;; the two states must survive the whole trip.
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id fixed-id absent-id]} (add-page-with-texts profile)
        output  (tmp/tempfile :suffix ".zip")]

    (export-compact! file-id output nil)

    (let [result   (import-package profile output)
          imported (-> (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})
                       :data :pages-index (get page-id)
                       :objects)
          fixed    (get imported fixed-id)
          absent   (get imported absent-id)]

      (t/is (some? fixed))
      (t/is (some? absent))
      (t/is (= :fixed (:grow-type fixed))
            "an explicit value survives the round trip")
      (t/is (not (contains? absent :grow-type))
            "an absent key stays absent"))))

(t/deftest export-binfile-stores-the-already-compressed-media
  (let [profile (th/create-profile* 1)
        {:keys [file media-id]} (prepare-file-with-png-media profile)
        output  (tmp/tempfile :suffix ".zip")]

    (export-compact! (:id file) output nil)

    (with-open [zip (ZipFile. (fs/file output))]
      (t/is (= ZipEntry/STORED
               (.getMethod (.getEntry zip (str "objects/" media-id ".png"))))
            "an already-compressed binary does not go through deflate"))

    (let [result (import-package profile output)]
      (t/is (= 1 (count (db/query th/*system* :file-media-object
                                  {:file-id (first (:file-ids result))})))
            "and the import restores it from the STORED entry"))))

(t/deftest export-binfile-deflates-a-binary-that-is-not-compressed
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-media profile)
        media-id (:media-id (th/db-get :file-media-object {:file-id (:id file)}))
        output  (tmp/tempfile :suffix ".zip")]

    (export-compact! (:id file) output nil)

    (with-open [zip (ZipFile. (fs/file output))]
      (t/is (= ZipEntry/DEFLATED
               (.getMethod (.getEntry zip (str "objects/" media-id ".svg"))))
            "svg is text and deflate still shrinks it"))))

(t/deftest export-binfile-streams-a-binary-over-the-buffer-threshold
  (let [profile (th/create-profile* 1)
        {:keys [file media-id]} (prepare-file-with-png-media profile)
        output  (tmp/tempfile :suffix ".zip")]

    (with-redefs-fn {#'v3/max-buffered-binary-size 0}
      #(export-compact! (:id file) output nil))

    (with-open [zip (ZipFile. (fs/file output))]
      (t/is (= ZipEntry/DEFLATED
               (.getMethod (.getEntry zip (str "objects/" media-id ".png"))))
            "a binary over the threshold falls back to the streaming path"))))


(t/deftest the-chunk-budget-stays-a-quarter-of-the-entry-cap
  (t/is (< pc/default-chunk-size bfc/default-max-text-entry-size))
  (t/is (>= (quot bfc/default-max-text-entry-size pc/default-chunk-size) 4)))

(t/deftest export-binfile-v3-compact-splits-a-page-in-chunks
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 3)
        output  (tmp/tempfile :suffix ".zip")
        shapes  (-> (bfc/get-file th/*system* file-id {:realize? true})
                    :data :pages-index (get page-id) :objects
                    count)]

    ;; A budget smaller than any shape puts one shape per chunk
    (export-compact! file-id output 1)

    (let [names (zip-entry-names output)
          page  (with-open [zip (ZipFile. (fs/file output))]
                  (read-zip-json zip (str "files/" file-id "/pages/" page-id ".json")))]

      (t/testing "the page entry names its chunks and carries no shapes"
        (t/is (= shapes (:chunks page)))
        (t/is (not (contains? page :objects))))

      (t/testing "one entry per chunk, each one with a single shape"
        (doseq [index (range shapes)]
          (let [path (pc/chunk-path file-id page-id index)]
            (t/is (contains? names path))
            (with-open [zip (ZipFile. (fs/file output))]
              (t/is (= 1 (count (read-zip-lines zip path)))))))
        (t/is (not (contains? names (pc/chunk-path file-id page-id shapes)))
              "no chunk past the count of the page")))))

(t/deftest export-binfile-v3-compact-round-trip-chunks
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id rect-ids]} (add-page-with-rects profile 3)
        output  (tmp/tempfile :suffix ".zip")
        source  (-> (bfc/get-file th/*system* file-id {:realize? true})
                    :data :pages-index (get page-id) :objects)]

    (export-compact! file-id output 1)

    (let [result   (import-package profile output)
          imported (-> (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})
                       :data :pages-index (get page-id))]

      (t/testing "every shape comes back from the chunk that carried it"
        (doseq [id rect-ids]
          (doseq [k [:id :x :y :width :height :parent-id :frame-id]]
            (t/is (= (get-in source [id k])
                     (get-in imported [:objects id k]))
                  (str k " of " id " reads back unchanged"))))))))

(t/deftest import-binfile-v3-compact-reads-a-page-written-with-objects
  ;; A version 2 package written before the chunks carries the shapes in the
  ;; entry of the page. The reader still accepts that layout.
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id rect-ids]} (add-page-with-rects profile 2)
        output  (tmp/tempfile :suffix ".zip")
        output2 (tmp/tempfile :suffix ".zip")
        path    (str "files/" file-id "/pages/" page-id ".json")
        shapes  (-> (bfc/get-file th/*system* file-id {:realize? true})
                    :data :pages-index (get page-id) :objects
                    count)]

    (export-compact! file-id output 1)

    (let [page   (with-open [zip (ZipFile. (fs/file output))]
                   (read-zip-json zip path))
          chunks (with-open [zip (ZipFile. (fs/file output))]
                   (mapv #(read-zip-lines zip (pc/chunk-path file-id page-id %))
                         (range (:chunks page))))
          page   (-> page
                     (assoc :objects (into {} cat chunks))
                     (dissoc :chunks))]

      (with-open [in  (ZipInputStream. (io/input-stream output))
                  out (ZipOutputStream. (io/output-stream output2))]
        (loop []
          (when-let [^ZipEntry entry (.getNextEntry in)]
            (let [name (.getName entry)]
              (cond
                (str/includes? name (str "/pages/" page-id "/chunks/"))
                nil

                (= name path)
                (do (.putNextEntry out (ZipEntry. name))
                    (let [writer (io/writer out)]
                      (cjson/write writer page)
                      (.flush writer))
                    (.closeEntry out))

                :else
                (do (.putNextEntry out (ZipEntry. name))
                    (.transferTo ^java.io.InputStream in out)
                    (.closeEntry out))))
            (recur)))))

    (let [result   (import-package profile output2)
          imported (-> (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})
                       :data :pages-index (get page-id))]

      (t/is (= shapes (count (:objects imported)))
            "the page keeps every shape it carried in its objects")
      (doseq [id rect-ids]
        (t/is (= (str id) (str (:id (get-in imported [:objects id])))))))))

(t/deftest import-binfile-v3-compact-rejects-a-missing-chunk
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 3)
        output  (tmp/tempfile :suffix ".zip")
        output2 (tmp/tempfile :suffix ".zip")
        missing (pc/chunk-path file-id page-id 1)
        cause   (atom nil)]

    (export-compact! file-id output 1)

    ;; Copy the package without the chunk that the page names
    (with-open [in  (ZipInputStream. (io/input-stream output))
                out (ZipOutputStream. (io/output-stream output2))]
      (loop []
        (when-let [^ZipEntry entry (.getNextEntry in)]
          (when-not (= missing (.getName entry))
            (.putNextEntry out (ZipEntry. (.getName entry)))
            (.transferTo ^java.io.InputStream in out)
            (.closeEntry out))
          (recur))))

    (try
      (import-package profile output2)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "the import refuses a page without its chunks")
    (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
    (t/is (= (str "files/" file-id "/pages/" page-id ".json")
             (:path (ex-data @cause)))
          "and names the page whose count does not match")))

(t/deftest import-binfile-v3-compact-rejects-an-invalid-chunk-count
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 2)
        output  (tmp/tempfile :suffix ".zip")
        output2 (tmp/tempfile :suffix ".zip")
        path    (str "files/" file-id "/pages/" page-id ".json")
        cause   (atom nil)]

    (export-compact! file-id output 1)

    ;; Rewrite the page entry with a count no package can carry
    (with-open [in  (ZipInputStream. (io/input-stream output))
                out (ZipOutputStream. (io/output-stream output2))]
      (loop []
        (when-let [^ZipEntry entry (.getNextEntry in)]
          (.putNextEntry out (ZipEntry. (.getName entry)))
          (if (= path (.getName entry))
            (let [page   (cjson/read (io/reader in) :key-fn cjson/read-kebab-key)
                  writer (io/writer out)]
              (cjson/write writer (assoc page :chunks -1))
              (.flush writer))
            (.transferTo ^java.io.InputStream in out))
          (.closeEntry out)
          (recur))))

    (try
      (import-package profile output2)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "the import refuses an absurd chunk count")
    (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
    (t/is (= -1 (:chunks (ex-data @cause))))))

(defn- rewrite-json-entry
  "Copies `input` to `output` replacing the json entry at `path` with the
  result of applying `f` to the decoded entry."
  [input output path f]
  (with-open [in  (ZipInputStream. (io/input-stream input))
              out (ZipOutputStream. (io/output-stream output))]
    (loop []
      (when-let [^ZipEntry entry (.getNextEntry in)]
        (let [name (.getName entry)]
          (.putNextEntry out (ZipEntry. name))
          (if (= name path)
            (let [writer (io/writer out)]
              (cjson/write writer (f (cjson/read (io/reader in) :key-fn cjson/read-kebab-key)))
              (.flush writer))
            (.transferTo ^java.io.InputStream in out))
          (.closeEntry out))
        (recur)))))

(t/deftest import-compact-package-does-not-persist-package-feature
  (let [profile       (th/create-profile* 1)
        {:keys [file-id]} (add-page-with-rects profile 1)
        packed        (tmp/tempfile :suffix ".zip")
        input         (tmp/tempfile :suffix ".zip")
        path          (str "files/" file-id ".json")
        team-id       (:default-team-id profile)
        team-features (db/decode-pgarray (:features (th/db-get :team {:id team-id})) #{})]
    (export-compact! file-id packed nil)
    (rewrite-json-entry packed input path
                        #(update % :features
                                 (fn [features]
                                   (into (vec (remove #{"layout/grid"} features))
                                         [cfeat/binfile-compact-feature "design-tokens/v1"]))))
    (let [manifest   (v3/get-manifest th/*system* input)
          file-entry (with-open [zip (ZipFile. (fs/file input))]
                       (read-zip-json zip path))
          result     (import-package profile input
                                     {::bfc/features #{cfeat/binfile-compact-feature
                                                       "layout/grid"}})
          imported-id (first (:file-ids result))
          features   (db/decode-pgarray (:features (th/db-get :file {:id imported-id})) #{})
          response   (th/command! {::th/type :get-file
                                   ::rpc/profile-id (:id profile)
                                   :id imported-id
                                   :components-v2 true})]
      (t/is (contains? (:features (first (:files manifest))) cfeat/binfile-compact-feature))
      (t/is (contains? (set (:features file-entry)) cfeat/binfile-compact-feature))
      (t/is (not (contains? (set (:features file-entry)) "layout/grid")))
      (t/is (not (contains? team-features cfeat/binfile-compact-feature)))
      (t/is (not (contains? features cfeat/binfile-compact-feature)))
      (t/is (contains? features "design-tokens/v1"))
      (t/is (contains? features "layout/grid"))
      (t/is (= team-features
               (db/decode-pgarray (:features (th/db-get :team {:id team-id})) #{})))
      (t/is (nil? (:error response)))
      (t/is (= imported-id (get-in response [:result :id]))))))

(t/deftest import-compact-package-rejects-other-unsupported-features
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (add-page-with-rects profile 1)
        packed  (tmp/tempfile :suffix ".zip")
        input   (tmp/tempfile :suffix ".zip")]
    (export-compact! file-id packed nil)
    (rewrite-json-entry packed input "manifest.json"
                        #(update-in % [:files 0 :features] conj "unknown/feature"))
    (let [cause (try (import-package profile input)
                     (catch clojure.lang.ExceptionInfo e e))]
      (t/is (= :feature-not-supported (:code (ex-data cause))))
      (t/is (= "unknown/feature" (:feature (ex-data cause)))))))

(defn- rewrite-zip
  "Copies `input` to `output` dropping `drop-paths` and adding `entries`, a map
  of path to json data. `add-json-entry` only appends, and rebuilding the
  per-entry layout of a family needs both halves."
  [input output drop-paths entries]
  (with-open [in  (ZipInputStream. (io/input-stream input))
              out (ZipOutputStream. (io/output-stream output))]
    (loop []
      (when-let [^ZipEntry entry (.getNextEntry in)]
        (let [name (.getName entry)]
          (when-not (contains? drop-paths name)
            (.putNextEntry out (ZipEntry. name))
            (.transferTo ^java.io.InputStream in out)
            (.closeEntry out)))
        (recur)))
    (doseq [[path data] entries]
      (.putNextEntry out (ZipEntry. path))
      (let [writer (io/writer out)]
        (cjson/write writer data :key-fn cjson/write-camel-key)
        (.flush writer))
      (.closeEntry out))))

(defn- add-json-entry
  "Copies `input` to `output` and appends a json entry at `path`."
  [input output path data]
  (with-open [in  (ZipInputStream. (io/input-stream input))
              out (ZipOutputStream. (io/output-stream output))]
    (loop []
      (when-let [^ZipEntry entry (.getNextEntry in)]
        (.putNextEntry out (ZipEntry. (.getName entry)))
        (.transferTo ^java.io.InputStream in out)
        (.closeEntry out)
        (recur)))
    (.putNextEntry out (ZipEntry. path))
    (let [writer (io/writer out)]
      (cjson/write writer data)
      (.flush writer))
    (.closeEntry out)))

(defn- assert-compact-rejects-individual-shape
  [variant]
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 1)
        input (tmp/tempfile :suffix ".zip")
        crafted (tmp/tempfile :suffix ".zip")
        path (str "files/" file-id "/pages/" page-id "/" (uuid/next) ".json")
        files-before (count (th/db-query :file {:project-id (:default-project-id profile)}))
        storage-before (count-storage-objects)]
    (if (= variant :compact)
      (export-compact! file-id input nil)
      (export-compact-zstd! file-id input nil))
    (add-json-entry input crafted path {})
    (let [error (try (import-package profile crafted)
                     (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (t/is (= :inconsistent-penpot-file (:code error)))
      (t/is (= files-before (count (th/db-query :file {:project-id (:default-project-id profile)}))))
      (t/is (= storage-before (count-storage-objects))))))

(t/deftest compact-package-rejects-individual-shape-entry
  (assert-compact-rejects-individual-shape :compact))

(t/deftest compact-zstd-package-rejects-individual-shape-entry
  (assert-compact-rejects-individual-shape :compact-zstd))

(t/deftest import-v3-rejects-media-path-id-mismatch-before-writes
  (let [profile (th/create-profile* 1)
        {:keys [file]} (prepare-file-with-media-object profile)
        input (export-to-zip (:id file))
        bundle (prepare-bundle input media-entry? #(assoc % :id (uuid/next)) {})
        files-before (count (th/db-query :file {:project-id (:default-project-id profile)}))
        storage-before (count-storage-objects)
        error (try (import-zip profile bundle)
                   (catch clojure.lang.ExceptionInfo e (ex-data e)))]
    (t/is (= :inconsistent-penpot-file (:code error)))
    (t/is (= files-before (count (th/db-query :file {:project-id (:default-project-id profile)}))))
    (t/is (= storage-before (count-storage-objects)))))

(t/deftest import-v3-accepts-media-descriptor-with-foreign-file-id
  (let [profile (th/create-profile* 1)
        {:keys [file storage sobject]} (prepare-file-with-media-object profile)
        input (export-to-zip (:id file))
        bundle (prepare-bundle input media-entry? #(assoc % :file-id (uuid/next)) {})
        result (import-zip profile bundle)
        imported-id (first (:file-ids result))
        media (first (th/db-query :file-media-object {:file-id imported-id}))
        object (sto/get-object storage (:media-id media))]
    (t/is (= imported-id (:file-id media)))
    (t/is (some? object))
    (t/is (= (sto/calculate-hash (sto/get-object-bytes storage sobject))
             (sto/calculate-hash (sto/get-object-bytes storage object))))))

(defn- check-cross-file-image-roundtrip
  [variant]
  (let [profile (th/create-profile* 1)
        storage (stt/configure-storage-backend (:app.storage/storage th/*system*))
        source-object (put-image-object storage "file-media-object"
                                        "backend_tests/test_files/sample.jpg")
        source-file (th/create-file* 1 {:profile-id (:id profile)
                                        :project-id (:default-project-id profile)})
        target-file (th/create-file* 2 {:profile-id (:id profile)
                                        :project-id (:default-project-id profile)})
        source-media (th/create-file-media-object* {:file-id (:id source-file)
                                                    :media-id (:id source-object)
                                                    :mtype "image/jpeg"})
        page-id (uuid/next)
        shape-id (uuid/next)
        output (tmp/tempfile :suffix ".zip")]
    (t/is (= (:id source-file) (:file-id (th/db-get :file-media-object {:id (:id source-media)}))))
    (t/is (empty? (th/db-query :file-media-object {:file-id (:id target-file)})))
    (update-file! :profile-id (:id profile)
                  :file-id (:id target-file)
                  :changes [{:type :add-page :name "image page" :id page-id}])
    (update-file! :profile-id (:id profile)
                  :file-id (:id target-file)
                  :changes [(assoc-in (th/add-rect-change page-id shape-id)
                                      [:obj :fills]
                                      [{:fill-opacity 1
                                        :fill-image (select-keys source-media [:id :width :height :mtype])}])])
    (let [saved (bfc/get-file th/*system* (:id target-file) {:realize? true})
          shape (get-in saved [:data :pages-index page-id :objects shape-id])
          image (get-in shape [:fills 0 :fill-image])
          media (th/db-get :file-media-object {:id (:id image)})]
      (t/is (some? shape))
      (t/is (some? media))
      (t/is (= (:id target-file) (:file-id media)))
      (t/is (not= (:id source-media) (:id media)))
      (t/is (= (:media-id source-media) (:media-id media)))
      (t/is (= (select-keys source-media [:width :height :mtype])
               (select-keys image [:width :height :mtype])))
      (v3/export-files! (assoc th/*system*
                               ::bfc/file-ids #{(:id target-file)}
                               ::bfc/variant variant
                               ::bfc/output (io/output-stream output)))
      (when (= :verbose variant)
        (let [path (str "files/" (:id target-file) "/media/" (:id media) ".json")]
          (with-open [zip (ZipFile. (fs/file output))]
            (let [entry (.getEntry zip path)]
              (t/is (some? entry))
              (when entry
                (with-open [input (.getInputStream zip entry)]
                  (t/is (= (str (:id media)) (get (json/read-str (slurp input)) "id")))))))))
      (let [result (import-zip profile output)
            imported-id (first (:file-ids result))
            imported (bfc/get-file th/*system* imported-id {:realize? true})
            imported-shape (get-in imported [:data :pages-index page-id :objects shape-id])
            imported-image (get-in imported-shape [:fills 0 :fill-image])
            imported-media (th/db-get :file-media-object {:id (:id imported-image)})
            imported-object (sto/get-object storage (:media-id imported-media))]
        (t/is (= 1 (count (:file-ids result))))
        (t/is (some? imported-shape))
        (t/is (some? imported-media))
        (t/is (= imported-id (:file-id imported-media)))
        (t/is (= (select-keys source-media [:width :height :mtype])
                 (select-keys imported-image [:width :height :mtype])
                 (select-keys imported-media [:width :height :mtype])))
        (t/is (some? imported-object))
        (t/is (= (sto/calculate-hash (sto/get-object-bytes storage source-object))
                 (sto/calculate-hash (sto/get-object-bytes storage imported-object))))))))

(t/deftest verbose-roundtrip-preserves-cross-file-image
  (check-cross-file-image-roundtrip :verbose))

(t/deftest compact-roundtrip-preserves-cross-file-image
  (check-cross-file-image-roundtrip :compact))

(t/deftest compact-zstd-roundtrip-preserves-cross-file-image
  (check-cross-file-image-roundtrip :compact-zstd))

(defn- zip-entry-bytes
  [path entry-name]
  (with-open [zip (ZipFile. (fs/file path))
              in  (.getInputStream zip (.getEntry zip entry-name))]
    (.readAllBytes in)))

(defn- lines-bytes
  "Serializes `pairs` as JSONL bytes, one `[key value]` per line."
  [pairs]
  (let [sw (java.io.StringWriter.)]
    (doseq [[k v] pairs]
      (cjson/write sw [k v] :key-fn cjson/write-camel-key)
      (.write sw "\n"))
    (.getBytes (str sw) java.nio.charset.StandardCharsets/UTF_8)))

(defn- rewrite-entry
  "Copies `input` to `output`, replacing the entry at `path` with `new-path`
  and `bytes`. Unlike `rewrite-json-entry` the payload is raw, so a chunk can
  change its codec suffix."
  [input output path new-path bytes]
  (with-open [in  (ZipInputStream. (io/input-stream input))
              out (ZipOutputStream. (io/output-stream output))]
    (loop []
      (when-let [^ZipEntry entry (.getNextEntry in)]
        (if (= path (.getName entry))
          (do
            (.putNextEntry out (ZipEntry. new-path))
            (.write out ^bytes bytes 0 (alength ^bytes bytes))
            (.closeEntry out))
          (do
            (.putNextEntry out (ZipEntry. (.getName entry)))
            (.transferTo ^java.io.InputStream in out)
            (.closeEntry out)))
        (recur)))))

(defn- unzstd
  [^bytes bytes]
  (with-open [in (ZstdInputStream. (java.io.ByteArrayInputStream. bytes))]
    (.readAllBytes in)))

(defn- assert-compact-imports-legacy-bool
  [variant inline?]
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id rect-ids]} (add-page-with-rects profile 2)
        shape-id (first rect-ids)
        shadow-shape-id (second rect-ids)
        shadow-id (uuid/next)
        input (tmp/tempfile :suffix ".zip")
        crafted (tmp/tempfile :suffix ".zip")
        compressed? (= variant :compact-zstd)
        path (if compressed?
               (pc/compressed-chunk-path file-id page-id 0)
               (pc/chunk-path file-id page-id 0))
        content [{:command "move-to" :params {:x 0 :y 0}}
                 {:command "close-path"}]
        shadow {:id shadow-id :style "drop-shadow" :offset-x 4 :offset-y 5
                :blur 6 :spread 1 :hidden false
                :color {:color "#123456" :opacity 0.5}}]
    (if compressed?
      (export-compact-zstd! file-id input nil)
      (export-compact! file-id input nil))
    (let [pairs (with-open [zip (ZipFile. (fs/file input))]
                  (if compressed? (read-zstd-zip-lines zip path) (read-zip-lines zip path)))
          pairs (mapv (fn [[id shape]]
                        [id (cond
                              (= (name id) (str shape-id))
                              (assoc shape :type "bool" :bool-type "union"
                                     :shapes [] :bool-content content)

                              (= (name id) (str shadow-shape-id))
                              (assoc shape :shadow [shadow])

                              :else shape)])
                      pairs)
          bytes (lines-bytes pairs)
          bytes (if compressed?
                  (let [buffer (ByteArrayOutputStream.)]
                    (with-open [out (ZstdOutputStream. buffer)]
                      (.write out bytes))
                    (.toByteArray buffer))
                  bytes)]
      (if inline?
        (let [chunked (tmp/tempfile :suffix ".zip")]
          (rewrite-entry input chunked path path bytes)
          (inline-compact-page-objects chunked crafted))
        (rewrite-entry input crafted path path bytes)))
    (let [result (import-package profile crafted)
          objects (-> (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})
                      :data :pages-index (get page-id) :objects)
          shape (get objects shape-id)
          shadow-shape (get objects shadow-shape-id)]
      (t/is (= :bool (:type shape)))
      (t/is (= [:move-to :close-path] (mapv :command (:content shape))))
      (t/is (== 0 (get-in (first (:content shape)) [:params :x])))
      (t/is (== 0 (get-in (first (:content shape)) [:params :y])))
      (t/is (not (contains? shape :bool-content)))
      (t/is (= :rect (:type shadow-shape)))
      (t/is (= [(assoc shadow :style :drop-shadow)] (:shadow shadow-shape))))))

(t/deftest compact-imports-legacy-bool
  (assert-compact-imports-legacy-bool :compact false))

(t/deftest compact-zstd-imports-legacy-bool
  (assert-compact-imports-legacy-bool :compact-zstd false))

(t/deftest compact-inline-imports-legacy-bool
  (assert-compact-imports-legacy-bool :compact true))

(defn- chunk-sizes
  [^ZipFile zip file-id page-id chunks]
  (mapv (fn [index]
          (.getSize ^ZipEntry (.getEntry zip (pc/chunk-path file-id page-id index))))
        (range chunks)))

(t/deftest read-page-chunks-rejects-a-duplicated-chunk
  ;; A zip cannot carry two entries with the same name (`ZipOutputStream`
  ;; refuses them), so the case goes straight to the function: the duplicate
  ;; check runs before any entry is read.
  (let [file-id (uuid/next)
        page-id (uuid/next)
        cfg     {::bfc/input nil
                 ::v3/max-zip-entries 10
                 ::v3/entries-index
                 {:page-chunks
                  {(str file-id) {(str page-id) [{:entry nil :index 0}
                                                 {:entry nil :index 0}]}}}}
        cause   (try
                  (@#'v3/read-page-chunks cfg file-id page-id 1)
                  nil
                  (catch Throwable cause cause))]

    (t/is (some? cause) "a duplicated chunk is refused")
    (t/is (= :inconsistent-penpot-file (:code (ex-data cause))))
    (t/is (= (str "files/" file-id "/pages/" page-id ".json")
             (:path (ex-data cause))))
    (t/is (= 0 (:index (ex-data cause))))))

(t/deftest import-binfile-v3-compact-rejects-a-non-integer-chunk-count
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 2)
        output  (tmp/tempfile :suffix ".zip")
        output2 (tmp/tempfile :suffix ".zip")
        path    (str "files/" file-id "/pages/" page-id ".json")]

    (export-compact! file-id output 1)

    (doseq [chunks ["2" 2.0]]
      (let [cause (atom nil)]
        (rewrite-json-entry output output2 path #(assoc % :chunks chunks))
        (try
          (import-package profile output2)
          (catch Throwable error
            (reset! cause error)))

        (t/is (some? @cause) (str "a chunk count of " (pr-str chunks) " is refused"))
        (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
        (t/is (= chunks (:chunks (ex-data @cause))))))))

(t/deftest import-binfile-v3-compact-rejects-a-chunk-count-above-the-cap
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 2)
        output  (tmp/tempfile :suffix ".zip")
        output2 (tmp/tempfile :suffix ".zip")
        path    (str "files/" file-id "/pages/" page-id ".json")
        chunks  (inc bfc/default-max-zip-entries)
        cause   (atom nil)]

    (export-compact! file-id output 1)
    (rewrite-json-entry output output2 path #(assoc % :chunks chunks))

    (try
      (import-package profile output2)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "a chunk count above the zip entry cap is refused")
    (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
    (t/is (= chunks (:chunks (ex-data @cause))))))

(t/deftest import-binfile-v3-compact-rejects-a-chunk-that-is-not-a-map-of-shapes
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 2)
        output  (tmp/tempfile :suffix ".zip")
        output2 (tmp/tempfile :suffix ".zip")
        path    (pc/chunk-path file-id page-id 0)]

    (export-compact! file-id output 1)

    (doseq [replacement [{} nil []]]
      (let [cause (atom nil)]
        (rewrite-json-entry output output2 path (constantly replacement))
        (try
          (import-package profile output2)
          (catch Throwable error
            (reset! cause error)))

        (t/is (some? @cause)
              (str "a chunk with " (pr-str replacement) " is refused"))
        (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
        (t/is (= path (:path (ex-data @cause))))))))

(t/deftest import-binfile-v3-compact-ignores-a-non-numeric-chunk
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id rect-ids]} (add-page-with-rects profile 2)
        output  (tmp/tempfile :suffix ".zip")
        output2 (tmp/tempfile :suffix ".zip")
        stray   (str "files/" file-id "/pages/" page-id "/chunks/abc.json")]

    (export-compact! file-id output 1)
    (add-json-entry output output2 stray {:objects {}})

    (let [result   (import-package profile output2)
          imported (-> (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})
                       :data :pages-index (get page-id))]
      (t/is (every? #(contains? (:objects imported) %) rect-ids)
            "the stray entry is ignored and the page keeps its shapes"))))

(t/deftest import-binfile-v3-compact-reads-a-page-with-no-chunks
  ;; A page that names no chunks carries no shapes either; the reader takes it
  ;; as an empty page instead of failing.
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 2)
        output  (tmp/tempfile :suffix ".zip")
        output2 (tmp/tempfile :suffix ".zip")
        output3 (tmp/tempfile :suffix ".zip")
        path    (str "files/" file-id "/pages/" page-id ".json")]

    (export-compact! file-id output 1)

    ;; Forge a page that declares no chunks: rewrite the count and drop the
    ;; chunk entries, so the package is coherent.
    (let [n (with-open [zip (ZipFile. (fs/file output))]
              (:chunks (read-zip-json zip path)))]
      (rewrite-json-entry output output2 path #(assoc % :chunks 0))
      (rewrite-zip output2 output3
                   (into #{} (map #(pc/chunk-path file-id page-id %)) (range n))
                   {}))

    (let [result   (import-package profile output3)
          imported (-> (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})
                       :data :pages-index (get page-id))]
      (t/is (= #{uuid/zero} (set (keys (:objects imported))))
            "a page that names no chunks has a repaired root"))))

(t/deftest export-binfile-v3-compact-bounds-every-chunk
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 3)
        page-path (str "files/" file-id "/pages/" page-id ".json")
        single    (tmp/tempfile :suffix ".zip")]

    ;; One entry per chunk, to know what each entry weighs on its own
    (export-compact! file-id single 1)

    (let [entries (with-open [zip (ZipFile. (fs/file single))]
                    (chunk-sizes zip file-id page-id
                                 (:chunks (read-zip-json zip page-path))))
          biggest (apply max entries)
          ;; Room for any two entries, never for three
          budget  (* 2 biggest)
          output  (tmp/tempfile :suffix ".zip")]

      (export-compact! file-id output budget)

      (with-open [zip (ZipFile. (fs/file output))]
        (let [page  (read-zip-json zip page-path)
              sizes (chunk-sizes zip file-id page-id (:chunks page))]

          (t/is (< (:chunks page) (count entries))
                "some chunk carries more than one shape")
          (t/is (every? #(<= % budget) sizes)
                "every chunk stays within the budget when no shape alone passes it")
          (t/is (every? pos? sizes) "no chunk is empty"))))))

(t/deftest export-binfile-takes-an-optional-variant
  (let [schema @#'binfile/schema:export-binfile
        job-schema @#'export-job/schema:params]
    (t/is (sm/validate schema {:file-id (uuid/next) :variant :verbose})
          "the synchronous command accepts the verbose layout")
    (t/is (sm/validate schema {:file-id (uuid/next) :variant :compact})
          "the synchronous command accepts the compact layout")
    (t/is (sm/validate schema {:file-id (uuid/next) :variant :compact-zstd})
          "the synchronous command accepts the zstd compact layout")
    (t/is (sm/validate job-schema {:file-ids #{}
                                   :export-type :detach-libraries
                                   :variant :compact-zstd})
          "the export job accepts the zstd compact layout")
    (t/is (sm/validate schema {:file-id (uuid/next)})
          "and keeps working without it")
    (t/is (not (sm/validate schema {:file-id (uuid/next) :variant :normal}))
          "the old normal name is not accepted")
    (t/is (not (sm/validate schema {:file-id (uuid/next) :variant :bogus}))
          "an unknown variant is refused before the export runs"))

  (t/is (= :compact (::bfc/variant (bfc/export-cfg th/*system* {:variant :compact}))))
  (t/is (= :compact-zstd (::bfc/variant (bfc/export-cfg th/*system* {:variant :compact-zstd}))))
  (t/is (= :verbose (::bfc/variant (bfc/export-cfg th/*system* {:variant :verbose}))))
  (t/is (= :compact (::bfc/variant (bfc/export-cfg th/*system* {})))
        "the default is the compact layout"))

;; --- COMPRESSED CHUNKS

(defn- rewrite-entry-bytes
  "Copies `input` to `output` replacing the entry at `path` with raw bytes."
  [input output path bytes]
  (with-open [in  (ZipInputStream. (io/input-stream input))
              out (ZipOutputStream. (io/output-stream output))]
    (loop []
      (when-let [^ZipEntry entry (.getNextEntry in)]
        (.putNextEntry out (ZipEntry. (.getName entry)))
        (if (= path (.getName entry))
          (.write out ^bytes bytes 0 (alength ^bytes bytes))
          (.transferTo ^java.io.InputStream in out))
        (.closeEntry out)
        (recur)))))

(t/deftest the-compressed-chunk-budget-leaves-room-under-the-entry-cap
  (t/is (< pc/compressed-chunk-size bfc/default-max-text-entry-size))
  (t/is (>= (- bfc/default-max-text-entry-size pc/compressed-chunk-size)
            (* 2 1024 1024))
        "the budget leaves 2 MiB of margin under the per-entry cap"))

(t/deftest export-binfile-v3-compact-zstd-writes-stored-zstd-chunks
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id rect-ids]} (add-page-with-rects profile 3)
        output    (tmp/tempfile :suffix ".zip")
        page-path (str "files/" file-id "/pages/" page-id ".json")]

    (export-compact-zstd! file-id output 1)

    (with-open [zip (ZipFile. (fs/file output))]
      (let [manifest (read-zip-json zip "manifest.json")
            page     (read-zip-json zip page-path)]

        (t/is (= 3 (:version manifest))
              "the compressed layout marks the manifest with version 3")
        (t/is (> (:chunks page) 1)
              "a budget of one byte puts one shape per chunk")
        (t/is (not (contains? page :objects)))
        (t/is (some? (.getEntry zip (pc/compressed-chunk-path file-id page-id 0))))
        (t/is (nil? (.getEntry zip (pc/chunk-path file-id page-id 0)))
              "the compressed chunk does not carry the plain json name")

        (doseq [index (range (:chunks page))]
          (let [^ZipEntry entry (.getEntry zip (pc/compressed-chunk-path file-id page-id index))]
            (t/is (= ZipEntry/STORED (.getMethod entry))
                  "the chunk is stored, not deflated")
            (with-open [in (.getInputStream zip entry)]
              (let [magic (byte-array 4)]
                (.read in magic)
                (t/is (= [0x28 0xB5 0x2F 0xFD]
                         (mapv #(bit-and (long %) 0xff) magic))
                      "the payload starts with the zstd magic")))))

        (let [chunks  (mapv #(read-zstd-zip-lines zip (pc/compressed-chunk-path file-id page-id %))
                            (range (:chunks page)))
              objects (into {} cat chunks)]
          (t/is (every? #(contains? objects (keyword (str %))) rect-ids)
                "every shape is inside a decompressed chunk"))))))

(t/deftest export-binfile-v3-compact-zstd-round-trip
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id rect-ids]} (add-page-with-rects profile 3)
        output  (tmp/tempfile :suffix ".zip")
        source  (-> (bfc/get-file th/*system* file-id {:realize? true})
                    :data :pages-index (get page-id) :objects)]

    (export-compact-zstd! file-id output 1)

    (let [result   (import-package profile output)
          imported (-> (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})
                       :data :pages-index (get page-id))]

      (doseq [id rect-ids
              k  [:id :x :y :width :height :parent-id :frame-id]]
        (t/is (= (get-in source [id k])
                 (get-in imported [:objects id k]))
              (str k " of " id " reads back unchanged"))))))

(t/deftest import-binfile-v3-compact-zstd-rejects-a-corrupt-chunk
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 2)
        output  (tmp/tempfile :suffix ".zip")
        output2 (tmp/tempfile :suffix ".zip")
        path    (pc/compressed-chunk-path file-id page-id 0)
        cause   (atom nil)]

    (export-compact-zstd! file-id output 1)
    (rewrite-entry-bytes output output2 path
                         (.getBytes "not a zstd frame" "UTF-8"))

    (try
      (import-package profile output2)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "the import refuses a chunk it cannot decompress")
    (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
    (t/is (= path (:path (ex-data @cause))))))

(t/deftest import-binfile-v3-compact-zstd-caps-the-decompressed-chunk
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 20)
        output  (tmp/tempfile :suffix ".zip")
        path    (pc/compressed-chunk-path file-id page-id 0)]

    ;; One chunk with every shape: the json is much larger than its frame.
    (export-compact-zstd! file-id output (* 1024 1024))

    (with-open [zip (ZipFile. (fs/file output))]
      (let [^ZipEntry entry (.getEntry zip path)
            declared        (.getSize entry)
            cfg             {::v3/max-text-entry-size (inc declared)
                             ::v3/max-text-total-size (* 64 1024 1024)
                             ::v3/accumulated-total-text-size (atom 0)}
            cause           (try
                              (with-open [reader (@#'v3/zip-entry-reader cfg zip entry)]
                                (slurp reader))
                              nil
                              (catch Throwable cause cause))]
        (t/is (some? cause)
              "a chunk that decompresses past the cap is refused")
        (t/is (= :binfile-text-entry-too-large (:code (ex-data cause))))))))

(t/deftest import-binfile-v3-rejects-an-unknown-manifest-version
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (add-page-with-rects profile 1)
        output  (tmp/tempfile :suffix ".zip")
        output2 (tmp/tempfile :suffix ".zip")
        cause   (atom nil)]

    (export-compact! file-id output 1024)
    (rewrite-json-entry output output2 "manifest.json" #(assoc % :version 4))

    (try
      (import-package profile output2)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "an unknown manifest version is refused")
    (t/is (= :invalid-binfile-v3-manifest (:code (ex-data @cause))))
    (t/is (= 4 (:version (ex-data @cause))))))


;; --- PACKED COLLECTIONS AND CODEC DETECTION

(defn- add-library-content!
  "Adds a color, a typography and two components to `file`, which must be a
  `prepare-simple-file` one: the components point to its page and shapes."
  [profile file]
  (let [color-id      (uuid/custom 5 1)
        typography-id (uuid/custom 5 2)
        component-id  (uuid/custom 5 3)
        other-id      (uuid/custom 5 4)]
    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :add-obj
       :page-id (uuid/custom 1 1)
       :id (uuid/custom 2 2)
       :parent-id uuid/zero
       :frame-id uuid/zero
       :components-v2 true
       :obj (cts/setup-shape
             {:id (uuid/custom 2 2)
              :name "other"
              :frame-id uuid/zero
              :parent-id uuid/zero
              :type :rect})}
      {:type :add-color
       :color {:id color-id :name "packed-color" :color "#00FF00"}}
      {:type :add-typography
       :typography {:id typography-id
                    :name "packed-typography"
                    :font-id "sourcesanspro"
                    :font-family "Source Sans Pro"
                    :font-variant-id "regular"
                    :font-size "14"
                    :font-weight "400"
                    :font-style "normal"
                    :line-height "1.2"
                    :letter-spacing "0"
                    :text-transform "none"}}
      {:type :add-component
       :id component-id
       :name "packed-component"
       :path ""
       :main-instance-id (uuid/custom 2 1)
       :main-instance-page (uuid/custom 1 1)}
      {:type :add-component
       :id other-id
       :name "other-component"
       :path ""
       :main-instance-id (uuid/custom 2 2)
       :main-instance-page (uuid/custom 1 1)}])
    {:color-id color-id
     :typography-id typography-id
     :component-id component-id
     :other-component-id other-id}))

(t/deftest export-binfile-v3-compact-packs-the-object-families
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        ids     (add-library-content! profile file)
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))]

    (export-compact! (:id file) output nil)

    (let [names (zip-entry-names output)]
      (t/is (contains? names (str "files/" f "/components.json"))
            "the components are one packed entry")
      (t/is (contains? names (str "files/" f "/colors.json"))
            "the colors are one packed entry")
      (t/is (contains? names (str "files/" f "/typographies.json"))
            "the typographies are one packed entry")
      (t/is (contains? names (str "files/" f "/components/chunks/0.json"))
            "the family travels in chunks")
      (t/is (contains? names (str "files/" f "/colors/chunks/0.json")))
      (t/is (contains? names (str "files/" f "/typographies/chunks/0.json")))
      (doseq [category ["components" "colors" "typographies"]]
        (t/is (not-any? #(and (str/starts-with? % (str "files/" f "/" category "/"))
                              (not (str/starts-with? % (str "files/" f "/" category "/chunks/"))))
                        names)
              (str "the compact layout writes no per-" category " entry"))))

    (let [result   (import-package profile output)
          imported (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})]
      (t/is (contains? (get-in imported [:data :components]) (:component-id ids)))
      (t/is (contains? (get-in imported [:data :components]) (:other-component-id ids)))
      (t/is (contains? (get-in imported [:data :colors]) (:color-id ids)))
      (t/is (contains? (get-in imported [:data :typographies]) (:typography-id ids))))))

(t/deftest export-binfile-v3-compact-zstd-writes-the-families-as-zstd-entries
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        ids     (add-library-content! profile file)
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))]

    (export-compact-zstd! (:id file) output nil)

    (with-open [zip (ZipFile. (fs/file output))]
      (let [components-header (read-zip-json zip (str "files/" f "/components.json"))
            colors-header     (read-zip-json zip (str "files/" f "/colors.json"))
            components        (read-zstd-zip-lines zip (str "files/" f "/components/chunks/0.json.zstd"))
            colors            (read-zstd-zip-lines zip (str "files/" f "/colors/chunks/0.json.zstd"))]
        (t/is (= 1 (:chunks components-header)))
        (t/is (= 1 (:chunks colors-header)))
        (t/is (contains? (into {} components) (keyword (str (:component-id ids)))))
        (t/is (contains? (into {} colors) (keyword (str (:color-id ids)))))
        (t/is (nil? (.getEntry zip (str "files/" f "/components.json.zstd")))
              "the header stays plain json")))

    (let [result   (import-package profile output)
          imported (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})]
      (t/is (contains? (get-in imported [:data :components]) (:component-id ids)))
      (t/is (contains? (get-in imported [:data :colors]) (:color-id ids)))
      (t/is (contains? (get-in imported [:data :typographies]) (:typography-id ids))))))

(t/deftest export-binfile-v3-compact-chunks-a-family-that-does-not-fit
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        ids     (add-library-content! profile file)
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))]

    ;; A one-byte budget puts one component per chunk.
    (export-compact! (:id file) output 1)

    (with-open [zip (ZipFile. (fs/file output))]
      (let [header (read-zip-json zip (str "files/" f "/components.json"))]
        (t/is (= 2 (:chunks header))
              "the header names the number of chunks")
        (t/is (some? (.getEntry zip (str "files/" f "/components/chunks/0.json"))))
        (t/is (some? (.getEntry zip (str "files/" f "/components/chunks/1.json"))))))

    (let [result   (import-package profile output)
          imported (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})]
      (t/is (contains? (get-in imported [:data :components]) (:component-id ids)))
      (t/is (contains? (get-in imported [:data :components]) (:other-component-id ids))))))

(t/deftest export-binfile-v3-compact-packs-the-objects-and-media
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-media profile)
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))]

    (export-compact! (:id file) output nil)

    (let [names (zip-entry-names output)]
      (t/is (contains? names "objects.json")
            "the storage object metadata is one packed entry")
      (t/is (contains? names "objects/chunks/0.json"))
      (t/is (contains? names (str "files/" f "/media.json"))
            "the media descriptors are one packed entry")
      (t/is (contains? names (str "files/" f "/media/chunks/0.json")))
      (t/is (not-any? #(re-matches #"objects/[0-9a-f-]+\.json" %) names)
            "no per-object metadata entry is written")
      (t/is (not-any? #(and (str/starts-with? % (str "files/" f "/media/"))
                            (not (str/starts-with? % (str "files/" f "/media/chunks/"))))
                      names)
            "no per-media descriptor entry is written"))

    (let [result (import-package profile output)
          mobjs  (db/query th/*system* :file-media-object
                           {:file-id (first (:file-ids result))})]
      (t/is (= 1 (count mobjs)))
      (t/is (every? some? (map :media-id mobjs))))))

(t/deftest import-binfile-v3-reads-a-version-3-package-with-plain-chunks
  ;; The codec comes from the entry name, not from the manifest: a version 3
  ;; package whose chunks are plain json still imports.
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id rect-ids]} (add-page-with-rects profile 3)
        output  (tmp/tempfile :suffix ".zip")
        output2 (tmp/tempfile :suffix ".zip")]

    (export-compact! file-id output 1)
    (rewrite-json-entry output output2 "manifest.json" #(assoc % :version 3))

    (let [result   (import-package profile output2)
          imported (-> (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})
                       :data :pages-index (get page-id))]
      (t/is (every? #(contains? (:objects imported) %) rect-ids)
            "every shape comes back from a plain chunk of a version 3 package"))))

(t/deftest import-binfile-v3-reads-a-page-with-mixed-chunk-codecs
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id rect-ids]} (add-page-with-rects profile 3)
        output    (tmp/tempfile :suffix ".zip")
        output2   (tmp/tempfile :suffix ".zip")
        zstd-path (pc/compressed-chunk-path file-id page-id 0)
        json-path (pc/chunk-path file-id page-id 0)]

    ;; One shape per chunk, so chunk 0 is a whole frame of its own.
    (export-compact-zstd! file-id output 1)
    (rewrite-entry output output2 zstd-path json-path
                   (unzstd (zip-entry-bytes output zstd-path)))

    (let [result   (import-package profile output2)
          imported (-> (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})
                       :data :pages-index (get page-id))]
      (t/is (every? #(contains? (:objects imported) %) rect-ids)
            "a plain chunk and a zstd chunk of the same page both read"))))

(t/deftest import-binfile-v3-refuses-a-family-packed-and-per-entry
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        ids     (add-library-content! profile file)
        compact (tmp/tempfile :suffix ".zip")
        verbose (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))
        path    (str "files/" f "/components/" (:component-id ids) ".json")
        cause   (atom nil)]

    (export-compact! (:id file) compact nil)
    (v3/export-files!
     (bfc/export-cfg th/*system*
                     {:file-ids    #{(:id file)}
                      :export-type :detach-libraries
                      :profile-id  (:id profile)
                      :variant     :verbose
                      :output      (io/output-stream verbose)}))

    (let [data (with-open [zip (ZipFile. (fs/file verbose))]
                 (read-zip-json zip path))]
      (add-json-entry compact output path data))

    (try
      (import-package profile output)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "the two layouts of the same family are refused")
    (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))))

;; --- PACKED FAMILIES: GUARDS, COVERAGE AND DOCUMENTED LIMITS

(defn- key-text
  "The text of a packed collection key. The json reader answers a keyword when
  the key has no slash and the string itself otherwise."
  [k]
  (if (keyword? k) (name k) (str k)))


(defn- prepare-file-with-all-families
  "A file with two objects of every packed family: two components, two colors
  and two typographies (the second of each added here), two media descriptors
  backed by real storage objects, and two thumbnail rows pointing at them, so
  a one-byte chunk budget leaves every family in chunks."
  [profile]
  (let [file    (prepare-simple-file profile)
        _       (add-library-content! profile file)
        storage (-> (:app.storage/storage th/*system*)
                    (stt/configure-storage-backend))
        media!  (fn []
                  (let [sobject (sto/put-object! storage
                                                 {::sto/content (sto/content "<svg xmlns=\"http://www.w3.org/2000/svg\"/>")
                                                  :content-type "image/svg+xml"
                                                  :bucket "file-media-object"})
                        mobj    (th/create-file-media-object* {:file-id (:id file)
                                                               :is-local true
                                                               :media-id (:id sobject)})]
                    (update-file!
                     :file-id (:id file)
                     :profile-id (:id profile)
                     :revn 0
                     :vern 0
                     :changes [{:type :add-media :object mobj}])
                    (:media-id mobj)))
        media-ids [(media!) (media!)]
        tag       "medium"
        pages     [(uuid/custom 1 1) (uuid/custom 1 2)]
        frames    [(uuid/custom 6 1) (uuid/custom 6 2)]]

    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :add-color
       :color {:id (uuid/custom 5 5) :name "second-color" :color "#0000FF"}}
      {:type :add-typography
       :typography {:id (uuid/custom 5 6)
                    :name "second-typography"
                    :font-id "sourcesanspro"
                    :font-family "Source Sans Pro"
                    :font-variant-id "regular"
                    :font-size "16"
                    :font-weight "400"
                    :font-style "normal"
                    :line-height "1.4"
                    :letter-spacing "0"
                    :text-transform "none"}}])

    (doseq [[page-id frame-id media-id] (map vector pages frames media-ids)]
      (db/insert! th/*system* :file-tagged-object-thumbnail
                  {:file-id (:id file)
                   :tag tag
                   :object-id (thc/fmt-object-id {:file-id (:id file)
                                                  :page-id page-id
                                                  :frame-id frame-id
                                                  :tag tag})
                   :media-id media-id}))

    file))

(t/deftest export-binfile-v3-compact-taps-the-storage-binaries
  ;; The binaries are the units of the stage. The packed metadata reported
  ;; every chunk as a new unit without a total, which restarted the counter of
  ;; the job at the end of the export; it writes no tap now.
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        output  (tmp/tempfile :suffix ".zip")
        taps    (atom [])]

    (binding [events/*sink* (fn [[_type data]] (swap! taps conj data))]
      (export-compact! (:id file) output nil))

    ;; Two media objects travel twice: once under their own bucket and
    ;; once as the copy the file-object-thumbnail references require.
    (let [storage-taps (filterv #(= :storage-object (:section %)) @taps)]
      (t/is (= 4 (count storage-taps)) "one tap per binary and none for the metadata")
      (t/is (= [1 2 3 4] (mapv :current storage-taps)) "the counter only grows")
      (t/is (= [4 4 4 4] (mapv :total storage-taps)) "and keeps its denominator"))))

(t/deftest export-binfile-skips-a-thumbnail-row-with-an-unparseable-object-id
  ;; A file can carry a thumbnail row written before the creation command
  ;; validated the object id. Its object id does not split into the four
  ;; segments the exporter needs, and the entry it used to produce looked like
  ;; the packed family on import, which made the whole package unreadable,
  ;; version 1 included. The export drops the row and the derived cache, and
  ;; the package reads back.
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        f       (str (:id file))
        storage (-> (:app.storage/storage th/*system*)
                    (stt/configure-storage-backend))
        sobject (sto/put-object! storage
                                 {::sto/content (sto/content "<svg xmlns=\"http://www.w3.org/2000/svg\"/>")
                                  :content-type "image/svg+xml"
                                  :bucket "file-media-object"})]

    ;; A media nobody else references: a package that carried the broken row
    ;; would also carry an orphan binary for it.
    (db/insert! th/*system* :file-tagged-object-thumbnail
                {:file-id (:id file)
                 :tag "frame"
                 :object-id "test-key-1"
                 :media-id (:id sobject)})

    (doseq [variant [:verbose :compact]]
      (let [output (tmp/tempfile :suffix ".zip")]
        (v3/export-files!
         (bfc/export-cfg th/*system*
                         {:file-ids    #{(:id file)}
                          :export-type :detach-libraries
                          :profile-id  (:id profile)
                          :variant     variant
                          :output      (io/output-stream output)}))
        (let [names (zip-entry-names output)]
          (t/is (not (contains? names (str "files/" f "/thumbnails///.json")))
                (str variant ": the row produces no entry"))
          (t/is (not-any? #(str/starts-with? % (str "objects/" (:id sobject))) names)
                (str variant ": and no orphan binary")))

        (let [result   (import-package profile output)
              imported (first (:file-ids result))
              thumbs   (db/query th/*system* :file-tagged-object-thumbnail
                                 {:file-id imported})]
          (t/is (some? imported) (str variant ": the package imports"))
          (t/is (= 2 (count thumbs))
                (str variant ": the two valid rows read back and the broken one is gone")))))))

(t/deftest import-binfile-v3-validates-a-component-when-it-reads-it
  ;; Every family validates on read, and components were the only one the
  ;; reader trusted until the end of the import, where `check-file` repeats
  ;; the work with a path relative to the whole file. The failure points at
  ;; the component itself (`[:name]`), which is what the family check sees.
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))
        cause   (atom nil)]

    (v3/export-files!
     (bfc/export-cfg th/*system*
                     {:file-ids    #{(:id file)}
                      :export-type :detach-libraries
                      :profile-id  (:id profile)
                      :variant     :verbose
                      :output      (io/output-stream packed)}))

    (let [path (->> (zip-entry-names packed)
                    (filter #(str/starts-with? % (str "files/" f "/components/")))
                    sort
                    first)]
      (t/is (some? path) "the verbose export writes one entry per component")

      (rewrite-json-entry packed output path #(assoc % :name 42))

      (try
        (import-package profile output)
        (catch Throwable error
          (reset! cause error)))

      (t/is (some? @cause) "a component that does not satisfy its schema is refused")
      (t/is (= :data-validation (:code (ex-data @cause))))
      (t/is (some #(= [:name] (:in %))
                  (-> @cause ex-data ::sm/explain :errors))
            "the failure names the component, not the whole file"))))

(t/deftest import-binfile-v3-refuses-a-packed-object-with-a-foreign-id
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))
        path    (str "files/" f "/components/chunks/0.json")
        cause   (atom nil)]

    (export-compact! (:id file) packed nil)

    (let [pairs (with-open [zip (ZipFile. (fs/file packed))]
                  (read-zip-lines zip path))]
      (t/is (seq pairs) "the family travels in chunks")
      (rewrite-entry-bytes
       packed output path
       (lines-bytes (map (fn [[k value]]
                           [(key-text k) (assoc value :id (str (uuid/next)))])
                         pairs))))

    (try
      (import-package profile output)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "a component whose id contradicts its key is refused")
    (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
    (t/is (some? (:key (ex-data @cause))))
    (t/is (not= (:key (ex-data @cause)) (:id (ex-data @cause))))))

(t/deftest import-binfile-v3-refuses-a-packed-thumbnail-with-a-bad-key
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        packed  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))
        path    (str "files/" f "/thumbnails/chunks/0.json")
        segs    (fn [k] (str/split k "/"))]

    (export-compact! (:id file) packed nil)

    (doseq [[label bad-key]
            [["a key without the frame"
              (fn [k] (let [[tag page _] (segs k)] (str tag "/" page)))]
             ["a key pointing at another frame"
              (fn [k] (let [[tag page _] (segs k)] (str tag "/" page "/" (uuid/next))))]
             ["a tag with a C0 control"
              (fn [k] (let [[_ page frame] (segs k)] (str "bad\u0001tag/" page "/" frame)))]
             ["a tag with a C1 control"
              (fn [k] (let [[_ page frame] (segs k)] (str "bad\u0085tag/" page "/" frame)))]
             ["a key with a trailing separator"
              (fn [k] (str k "/"))]]]
      (let [output (tmp/tempfile :suffix ".zip")
            cause  (atom nil)
            pairs  (with-open [zip (ZipFile. (fs/file packed))]
                     (read-zip-lines zip path))]
        (t/is (seq pairs) "the thumbnails travel in chunks")
        (rewrite-entry-bytes
         packed output path
         (lines-bytes (map (fn [[k value]] [(bad-key k) value]) pairs)))
        (try
          (import-package profile output)
          (catch Throwable error
            (reset! cause error)))

        (t/is (some? @cause) label)
        (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))) label)
        (t/is (contains? (ex-data @cause) :key) label)))))

(t/deftest import-binfile-v3-refuses-a-per-entry-thumbnail-with-a-control-tag
  ;; The tag is the first segment of the key the export writes. A row whose tag
  ;; carries a control character would be dropped by the next export, so the
  ;; import refuses it instead of creating it.
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        packed  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))]

    (v3/export-files!
     (bfc/export-cfg th/*system*
                     {:file-ids    #{(:id file)}
                      :export-type :detach-libraries
                      :profile-id  (:id profile)
                      :variant     :verbose
                      :output      (io/output-stream packed)}))

    (let [path (->> (zip-entry-names packed)
                    (filter #(and (str/starts-with? % (str "files/" f "/thumbnails/"))
                                  (not (str/includes? % "/chunks/"))))
                    sort
                    first)
          segs (str/split path "/")]

      (t/is (some? path) "the verbose export writes one entry per thumbnail")

      (doseq [[label bad-tag] [["a C0 control" "bad\u0001tag"]
                               ["a C1 control" "bad\u0085tag"]]]
        (let [output   (tmp/tempfile :suffix ".zip")
              new-path (str/join "/" (concat (take 3 segs) [bad-tag] (drop 4 segs)))
              cause    (atom nil)]

          (rewrite-entry packed output path new-path (zip-entry-bytes packed path))

          (try
            (import-package profile output)
            (catch Throwable error
              (reset! cause error)))

          (t/is (some? @cause) label)
          (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))) label)
          (t/is (= new-path (:path (ex-data @cause))) label)
          (t/is (= bad-tag (:tag (ex-data @cause)))
                "the failure names the tag, not a key that does not match"))))))

(t/deftest import-binfile-v3-ignores-a-family-chunk-without-its-entry
  ;; The entry of the family is what declares it. Its chunks on their own are
  ;; as meaningless as any other path the importer does not manage, so they are
  ;; ignored instead of failing the import.
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))]

    (export-compact! (:id file) packed 1)

    (t/is (contains? (zip-entry-names packed)
                     (str "files/" f "/components/chunks/0.json")))

    (rewrite-zip packed output #{(str "files/" f "/components.json")} {})

    (let [result   (import-package profile output)
          imported (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})]
      (t/is (empty? (get-in imported [:data :components]))
            "the family is absent, and its chunks do not become objects"))))

(t/deftest import-binfile-v3-refuses-a-page-with-chunks-and-objects
  ;; The two representations of a page can carry different shapes, and the
  ;; reader can only keep one: refusing is the only way not to import fewer
  ;; objects than the package has.
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 2)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        path    (str "files/" file-id "/pages/" page-id ".json")
        cause   (atom nil)]

    (export-compact! file-id packed 1)

    (rewrite-json-entry packed output path
                        #(assoc % :objects {(keyword (str (uuid/next)))
                                            {:type "rect"}}))

    (try
      (import-package profile output)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "the import refuses a page with two representations")
    (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
    (t/is (= path (:path (ex-data @cause))) "and names the page")))

(t/deftest import-binfile-v3-refuses-page-chunks-without-a-count
  ;; The page entry is what declares its chunks. Chunk entries that its page
  ;; does not count would be ignored, so the package would import fewer shapes
  ;; than it carries; the reader refuses it instead.
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 2)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        path    (str "files/" file-id "/pages/" page-id ".json")
        cause   (atom nil)]

    (export-compact! file-id packed 1)

    (t/is (< 1 (:chunks (with-open [zip (ZipFile. (fs/file packed))]
                          (read-zip-json zip path))))
          "the page travels in several chunks")

    (rewrite-json-entry packed output path #(dissoc % :chunks))

    (try
      (import-package profile output)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "the import refuses chunks the page does not count")
    (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
    (t/is (= path (:path (ex-data @cause))) "and names the page")
    (t/is (< 1 (:chunks (ex-data @cause))) "and how many it would drop")))

(t/deftest import-binfile-v3-refuses-page-chunks-in-a-verbose-package
  ;; A package in the verbose layout declares no page chunks at all, so any
  ;; chunk entry is data the reader would not visit.
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 2)
        output  (tmp/tempfile :suffix ".zip")
        output2 (tmp/tempfile :suffix ".zip")
        cause   (atom nil)]

    (v3/export-files!
     (bfc/export-cfg th/*system*
                     {:file-ids    #{file-id}
                      :export-type :detach-libraries
                      :profile-id  (:id profile)
                      :variant     :verbose
                      :output      (io/output-stream output)}))

    (add-json-entry output output2 (pc/chunk-path file-id page-id 0)
                    {(keyword (str (uuid/next))) {:type "rect"}})

    (try
      (import-package profile output2)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "the import refuses a page chunk of a verbose package")
    (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
    (t/is (= (str "files/" file-id "/pages/" page-id ".json")
             (:path (ex-data @cause)))
          "and names the page")))

(t/deftest import-binfile-v3-refuses-a-compact-package-that-declares-version-1
  ;; The manifest declares the layout. A compact package rewritten as version 1
  ;; would lose every chunked page and every packed family, because the verbose
  ;; reader visits neither of them.
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (add-page-with-rects profile 2)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        cause   (atom nil)]

    (export-compact! file-id packed 1)

    (rewrite-json-entry packed output "manifest.json" #(assoc % :version 1))

    (try
      (import-package profile output)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause)
          "the import refuses a compact package that declares version 1")
    (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
    (t/is (str/starts-with? (:path (ex-data @cause))
                            (str "files/" file-id "/pages/"))
          "and names a page entry that declares its chunks")
    (t/is (str/ends-with? (:path (ex-data @cause)) ".json"))))

(t/deftest import-binfile-v3-refuses-a-verbose-page-that-declares-chunks
  ;; A verbose page has no chunks at all. One that declares them describes a
  ;; layout its own package does not have, and the reader would not read them
  ;; even when they are absent.
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 2)
        output  (tmp/tempfile :suffix ".zip")
        output2 (tmp/tempfile :suffix ".zip")
        path    (str "files/" file-id "/pages/" page-id ".json")
        cause   (atom nil)]

    (v3/export-files!
     (bfc/export-cfg th/*system*
                     {:file-ids    #{file-id}
                      :export-type :detach-libraries
                      :profile-id  (:id profile)
                      :variant     :verbose
                      :output      (io/output-stream output)}))

    (rewrite-json-entry output output2 path #(assoc % :chunks 1))

    (try
      (import-package profile output2)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "the import refuses the declaration")
    (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
    (t/is (= path (:path (ex-data @cause))) "and names the page")
    (t/is (= 1 (:chunks (ex-data @cause))))))

(t/deftest import-binfile-v3-refuses-a-packed-family-in-a-verbose-package
  ;; A packed family is the structure of versions 2 and 3. In a verbose package
  ;; the reader never visits it, so the objects it carries would be lost.
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (add-page-with-rects profile 2)
        output  (tmp/tempfile :suffix ".zip")
        output2 (tmp/tempfile :suffix ".zip")
        path    (str "files/" file-id "/components.json")
        cause   (atom nil)]

    (v3/export-files!
     (bfc/export-cfg th/*system*
                     {:file-ids    #{file-id}
                      :export-type :detach-libraries
                      :profile-id  (:id profile)
                      :variant     :verbose
                      :output      (io/output-stream output)}))

    (add-json-entry output output2 path {:chunks 0})

    (try
      (import-package profile output2)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "the import refuses a packed family in version 1")
    (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
    (t/is (= path (:path (ex-data @cause))) "and names the family entry")))

(t/deftest import-binfile-v3-refuses-packed-storage-metadata-in-a-verbose-package
  ;; The packed storage metadata is the structure of versions 2 and 3; a
  ;; verbose package writes one entry per object and would never read it.
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (add-page-with-rects profile 2)
        output  (tmp/tempfile :suffix ".zip")
        output2 (tmp/tempfile :suffix ".zip")
        cause   (atom nil)]

    (v3/export-files!
     (bfc/export-cfg th/*system*
                     {:file-ids    #{file-id}
                      :export-type :detach-libraries
                      :profile-id  (:id profile)
                      :variant     :verbose
                      :output      (io/output-stream output)}))

    (add-json-entry output output2 "objects.json" {:chunks 0})

    (try
      (import-package profile output2)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "the import refuses packed storage metadata in version 1")
    (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
    (t/is (= "objects.json" (:path (ex-data @cause))))))

(t/deftest import-binfile-v3-ignores-an-unknown-entry
  ;; A path that matches no recognized pattern carries nothing the importer
  ;; would read in any layout, so it is ignored instead of failing.
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 2)
        output  (tmp/tempfile :suffix ".zip")
        output2 (tmp/tempfile :suffix ".zip")]

    (v3/export-files!
     (bfc/export-cfg th/*system*
                     {:file-ids    #{file-id}
                      :export-type :detach-libraries
                      :profile-id  (:id profile)
                      :variant     :verbose
                      :output      (io/output-stream output)}))

    (add-json-entry output output2 "foobar.json" {:hello "world"})

    (let [result   (import-package profile output2)
          imported (-> (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})
                       :data :pages-index (get page-id))]
      (t/is (= 1 (count (:file-ids result))))
      (t/is (= 2 (count (filter (comp #{:rect} :type) (vals (:objects imported)))))
            "the shapes of the package are imported"))))

(t/deftest import-binfile-v3-ignores-a-family-chunk-in-a-verbose-package
  ;; A family exists because its main entry exists. Its chunks on their own are
  ;; not a declaration in any layout, so a verbose package ignores them instead
  ;; of failing.
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 2)
        output  (tmp/tempfile :suffix ".zip")
        output2 (tmp/tempfile :suffix ".zip")]

    (v3/export-files!
     (bfc/export-cfg th/*system*
                     {:file-ids    #{file-id}
                      :export-type :detach-libraries
                      :profile-id  (:id profile)
                      :variant     :verbose
                      :output      (io/output-stream output)}))

    (add-json-entry output output2
                    (str "files/" file-id "/colors/chunks/0.json")
                    {(keyword (str (uuid/next))) {:name "red"}})

    (let [result (import-package profile output2)
          file   (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})
          page   (get-in file [:data :pages-index page-id])]
      (t/is (= 1 (count (:file-ids result))))
      (t/is (= 2 (count (filter (comp #{:rect} :type) (vals (:objects page)))))
            "the shapes of the package are imported")
      (t/is (empty? (get-in file [:data :colors]))
            "the orphan chunk does not become a color"))))

(t/deftest import-binfile-v3-ignores-an-objects-chunk-in-a-verbose-package
  ;; The packed storage metadata is declared by `objects.json`. Its chunks
  ;; without that entry are ignored, like any other chunk without its main
  ;; entry.
  (let [profile (th/create-profile* 1)
        {:keys [file-id]} (add-page-with-rects profile 2)
        output  (tmp/tempfile :suffix ".zip")
        output2 (tmp/tempfile :suffix ".zip")]

    (v3/export-files!
     (bfc/export-cfg th/*system*
                     {:file-ids    #{file-id}
                      :export-type :detach-libraries
                      :profile-id  (:id profile)
                      :variant     :verbose
                      :output      (io/output-stream output)}))

    (add-json-entry output output2 "objects/chunks/0.json"
                    {(keyword (str (uuid/next))) {:bucket "file-media-object"}})

    (let [result (import-package profile output2)]
      (t/is (= 1 (count (:file-ids result)))
            "the package imports despite the orphan chunk"))))

(t/deftest import-binfile-v3-refuses-a-family-header-with-members
  ;; A chunked family keeps its objects in the chunks; a member next to the
  ;; count is data the reader cannot keep, so the package is refused instead
  ;; of importing the chunks and dropping it.
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))
        path    (str "files/" f "/components.json")
        cause   (atom nil)]

    (export-compact! (:id file) packed nil)

    (with-open [zip (ZipFile. (fs/file packed))]
      (t/is (= 1 (:chunks (read-zip-json zip path)))
            "the family travels as a header plus chunks"))

    (rewrite-json-entry packed output path
                        #(assoc % :components {:inline {:id (str (uuid/next))}}))

    (try
      (import-package profile output)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "the import refuses a header with members")
    (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
    (t/is (= path (:path (ex-data @cause))) "and names the family")
    (t/is (= [:components] (:keys (ex-data @cause)))
          "and the keys it would have dropped")))

(t/deftest import-binfile-v3-names-the-entry-of-an-unknown-codec
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))
        path    (str "files/" f "/colors.json")
        renamed (str path ".lz4")
        cause   (atom nil)]

    (export-compact! (:id file) packed nil)
    (rewrite-entry packed output path renamed (zip-entry-bytes packed path))

    (try
      (import-package profile output)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause))
    (t/is (= :unsupported-binfile-codec (:code (ex-data @cause))))
    (t/is (= renamed (:path (ex-data @cause)))
          "the error names the entry, not only the codec")))

(t/deftest index-entries-refuses-a-duplicated-base-path
  (let [f      index-test-file-id
        colors (str "files/" f "/colors.json")
        zstd   (str "files/" f "/colors.json.zstd")]

    (doseq [[label names] [["the same name twice" [colors colors]]
                           ["the same path in two codecs" [colors zstd]]]]
      (let [cause (try
                    (index-entries-of names)
                    nil
                    (catch Throwable cause cause))]
        (t/is (some? cause) label)
        (t/is (= :inconsistent-penpot-file (:code (ex-data cause))) label)
        (t/is (= (vec (sort names)) (:paths (ex-data cause))) label)))))

(t/deftest index-entries-splits-every-name-once
  (let [f      index-test-file-id
        page   index-test-page-id
        names  ["manifest.json"
                (str "files/" f ".json")
                (str "files/" f "/pages/" page ".json")
                (str "files/" f "/pages/" page "/chunks/0.json.zstd")
                (str "files/" f "/colors.json")
                (str "files/" f "/components/chunks/1.json")
                "objects.json"
                "objects/aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa.png"]
        calls  (atom 0)
        split  @#'v3/split-json-entry-name]

    (with-redefs-fn {#'v3/split-json-entry-name
                     (fn [name] (swap! calls inc) (split name))}
      #(index-entries-of names))

    (t/is (= (count names) @calls)
          "every entry name is split once, duplicates included")))

(t/deftest export-binfile-v3-writes-chunks-as-jsonl
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 2)
        output  (tmp/tempfile :suffix ".zip")
        path    (pc/chunk-path file-id page-id 0)]

    (export-compact! file-id output 1)

    (with-open [zip (ZipFile. (fs/file output))]
      (let [lines (read-zip-lines zip path)]
        (t/is (= 1 (count lines))
              "one line per shape under a one-byte budget")
        (t/is (vector? (first lines)) "a line is a [key value] pair")
        (t/is (= 2 (count (first lines))))
        (t/is (map? (second (first lines))))))

    (t/is (= "[" (subs (String. (zip-entry-bytes output path)
                                java.nio.charset.StandardCharsets/UTF_8)
                       0 1))
          "the chunk starts with a pair, not with a json object")))

(t/deftest export-binfile-v3-chunks-every-packed-family
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        f       (str (:id file))]

    (doseq [[variant export! suffix]
            [[:compact export-compact! ".json"]
             [:compact-zstd export-compact-zstd! ".json.zstd"]]]
      (let [output (tmp/tempfile :suffix ".zip")]
        (export! (:id file) output 1)

        (with-open [zip (ZipFile. (fs/file output))]
          (let [names    (zip-entry-names output)
                families [["components" (str "files/" f "/components.json")
                           (str "files/" f "/components/chunks/")]
                          ["colors" (str "files/" f "/colors.json")
                           (str "files/" f "/colors/chunks/")]
                          ["typographies" (str "files/" f "/typographies.json")
                           (str "files/" f "/typographies/chunks/")]
                          ["media" (str "files/" f "/media.json")
                           (str "files/" f "/media/chunks/")]
                          ["thumbnails" (str "files/" f "/thumbnails.json")
                           (str "files/" f "/thumbnails/chunks/")]
                          ["objects" "objects.json" "objects/chunks/"]]]

            (doseq [[family header-path chunk-prefix] families]
              (let [header   (read-zip-json zip header-path)
                    chunks   (->> names
                                  (filter #(str/starts-with? % chunk-prefix))
                                  sort
                                  vec)
                    ;; The storage objects are emitted once per bucket
                    ;; their references require: the two media objects
                    ;; travel once as file-media-object and once as a
                    ;; copy for the file-object-thumbnail references.
                    expected (if (= family "objects") 4 2)]

                (t/is (map? header) (str variant " " family " header"))
                (t/is (= expected (:chunks header))
                      (str variant " " family " names its chunks"))
                (t/is (= expected (count chunks))
                      (str variant " " family " writes one chunk per object"))
                (t/is (every? #(str/ends-with? % suffix) chunks)
                      (str variant " " family " names its chunks with the codec"))
                (t/is (nil? (.getEntry zip (str header-path ".zstd")))
                      (str variant " " family " keeps its header plain"))))))

        (let [result   (import-package profile output)
              imported (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})
              file-id  (first (:file-ids result))]

          (t/is (= 2 (count (get-in imported [:data :components])))
                (str variant " imports every component"))
          (t/is (= 2 (count (get-in imported [:data :colors])))
                (str variant " imports every color"))
          (t/is (= 2 (count (get-in imported [:data :typographies])))
                (str variant " imports every typography"))
          (t/is (= 2 (count (db/query th/*system* :file-media-object
                                      {:file-id file-id})))
                (str variant " imports every media descriptor"))
          (t/is (= 2 (count (db/query th/*system* :file-tagged-object-thumbnail
                                      {:file-id file-id})))
                (str variant " imports every thumbnail")))))))

(t/deftest import-binfile-v3-taps-once-per-packed-family
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        output  (tmp/tempfile :suffix ".zip")
        taps    (atom [])]

    (export-compact! (:id file) output nil)

    (binding [events/*sink* (fn [[_type data]] (swap! taps conj data))]
      (import-package profile output))

    ;; The read tap of a packed family reports the family, so it carries no id;
    ;; the insert loop of the import taps once per object, and those carry one.
    (let [read-taps (remove :id @taps)
          counts    (frequencies (map :section read-taps))]
      (t/is (= 1 (get counts :component))
            (str "one read tap per packed family: " (pr-str counts)))
      (t/is (= 1 (get counts :color)))
      (t/is (= 1 (get counts :typography)))
      (t/is (= 1 (get counts :media)))
      (t/is (= 1 (get counts :thumbnails))))))

(t/deftest import-binfile-v3-reads-a-library-style-version-2-package
  ;; `@penpot/library` writes version 2 with one entry per object, while the
  ;; backend packs the same families; both layouts must import.
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))]

    (export-compact! (:id file) packed nil)

    (with-open [zip (ZipFile. (fs/file packed))]
      (let [manifest (read-zip-json zip "manifest.json")
            families [["components" (str "files/" f "/components")]
                      ["colors" (str "files/" f "/colors")]
                      ["typographies" (str "files/" f "/typographies")]
                      ["media" (str "files/" f "/media")]
                      ["thumbnails" (str "files/" f "/thumbnails")]
                      ["objects" "objects"]]
            lines    (fn [prefix]
                       (read-zip-lines zip (str prefix "/chunks/0.json")))
            entries  (into {}
                           (mapcat (fn [[_ prefix]]
                                     (map (fn [[k value]]
                                            [(if (= prefix "objects")
                                               (str "objects/" (key-text k) ".json")
                                               (str prefix "/" (key-text k) ".json"))
                                             value])
                                          (lines prefix)))
                                   families))
            names    (zip-entry-names packed)
            drop     (into #{}
                           (mapcat (fn [[_ prefix]]
                                     (cons (str prefix ".json")
                                           (filter #(str/starts-with? % (str prefix "/chunks/"))
                                                   names)))
                                   families))]

        (t/is (= 2 (:version manifest))
              "the package keeps the version of the compact layout")
        (rewrite-zip packed output drop entries)))

    (let [result   (import-package profile output)
          file-id  (first (:file-ids result))
          imported (bfc/get-file th/*system* file-id {:realize? true})]
      (t/is (= 2 (count (get-in imported [:data :components])))
            "the per-entry components import")
      (t/is (= 2 (count (get-in imported [:data :colors]))))
      (t/is (= 2 (count (get-in imported [:data :typographies]))))
      (t/is (= 2 (count (db/query th/*system* :file-media-object
                                  {:file-id file-id}))))
      (t/is (= 2 (count (db/query th/*system* :file-tagged-object-thumbnail
                                  {:file-id file-id})))))))

(t/deftest binfile-variants-map-to-a-version-and-a-codec
  (t/is (= 1 (@#'v3/variant->version nil)))
  (t/is (= 1 (@#'v3/variant->version :verbose)))
  (t/is (= 2 (@#'v3/variant->version :compact)))
  (t/is (= 3 (@#'v3/variant->version :compact-zstd)))

  (t/is (nil? (@#'v3/variant->codec nil)))
  (t/is (nil? (@#'v3/variant->codec :verbose)))
  (t/is (nil? (@#'v3/variant->codec :compact)))
  (t/is (= :zstd (@#'v3/variant->codec :compact-zstd)))

  (t/testing "the layout carries codec, compactness and budget together"
    (t/is (= {:codec nil :compact? false :budget pc/default-chunk-size}
             (@#'v3/variant->layout :verbose)))
    (t/is (= {:codec nil :compact? true :budget pc/default-chunk-size}
             (@#'v3/variant->layout :compact)))
    (t/is (= {:codec :zstd :compact? true :budget pc/compressed-chunk-size}
             (@#'v3/variant->layout :compact-zstd)))))

(t/deftest export-binfile-refuses-an-unregistered-compact-variant
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        output  (tmp/tempfile :suffix ".zip")
        cause   (atom nil)]

    (try
      (v3/export-files!
       (bfc/export-cfg th/*system*
                       {:file-ids    #{(:id file)}
                        :export-type :detach-libraries
                        :profile-id  (:id profile)
                        :variant     :compact-lz4
                        :output      (io/output-stream output)}))
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause))
    (t/is (= :unsupported-binfile-codec (:code (ex-data @cause))))
    (t/is (= :compact-lz4 (:variant (ex-data @cause)))
          "the writer names the variant")))

(t/deftest import-binfile-v3-caps-the-decompressed-family-chunk
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))
        path    (str "files/" f "/components/chunks/0.json.zstd")]

    (export-compact-zstd! (:id file) output 1)

    (with-open [zip (ZipFile. (fs/file output))]
      (let [^ZipEntry entry (.getEntry zip path)
            declared        (.getSize entry)
            cfg             {::v3/max-text-entry-size (inc declared)
                             ::v3/max-text-total-size (* 64 1024 1024)
                             ::v3/accumulated-total-text-size (atom 0)}
            cause           (try
                              (with-open [reader (@#'v3/zip-entry-reader cfg zip entry)]
                                (slurp reader))
                              nil
                              (catch Throwable cause cause))]

        (t/is (some? entry) "the family writes its chunk with the codec suffix")
        (t/is (some? cause)
              "a family chunk that decompresses past the cap is refused")
        (t/is (= :binfile-text-entry-too-large (:code (ex-data cause))))))))

;; --- PACKED COLLECTION READER: ONE TEST PER GUARD

(t/deftest import-binfile-v3-refuses-an-invalid-family-chunk-count
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        packed  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))
        path    (str "files/" f "/components.json")]

    ;; A one-byte budget leaves the components in chunks, so the entry names
    ;; a count.
    (export-compact! (:id file) packed 1)

    (doseq [chunks ["2" 2.0 -1 (inc bfc/default-max-zip-entries)]]
      (let [output (tmp/tempfile :suffix ".zip")
            cause  (atom nil)]
        (rewrite-json-entry packed output path #(assoc % :chunks chunks))
        (try
          (import-package profile output)
          (catch Throwable error
            (reset! cause error)))

        (t/is (some? @cause) (str "a chunk count of " (pr-str chunks) " is refused"))
        (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))) (pr-str chunks))
        (t/is (= chunks (:chunks (ex-data @cause))) (pr-str chunks))))))

(t/deftest read-packed-collection-rejects-a-duplicated-chunk
  ;; A zip cannot carry two entries with the same name, and the index refuses
  ;; a duplicated base path before this runs, so the case goes straight to the
  ;; function with the real entries of a package.
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        packed  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))
        hpath   (str "files/" f "/components.json")
        cpath   (str "files/" f "/components/chunks/0.json")]

    (export-compact! (:id file) packed 1)

    (with-open [zip (ZipFile. (fs/file packed))]
      (let [cfg   {::bfc/input zip
                   ::v3/max-text-entry-size (* 20 1024 1024)
                   ::v3/max-text-total-size (* 64 1024 1024)
                   ::v3/accumulated-total-text-size (atom 0)
                   ::v3/max-zip-entries bfc/default-max-zip-entries}
            cause (try
                    (@#'v3/read-packed-collection
                     cfg
                     {:entry (.getEntry zip hpath)}
                     [{:entry (.getEntry zip cpath) :index 0}
                      {:entry (.getEntry zip cpath) :index 0}])
                    nil
                    (catch Throwable cause cause))]

        (t/is (some? cause) "a duplicated chunk is refused")
        (t/is (= :inconsistent-penpot-file (:code (ex-data cause))))
        (t/is (= cpath (:path (ex-data cause))))))))

(t/deftest import-binfile-v3-refuses-a-family-header-with-a-missing-chunk
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))
        path    (str "files/" f "/components.json")
        cause   (atom nil)]

    (export-compact! (:id file) packed 1)

    ;; The package carries two chunks; the header claims three.
    (rewrite-json-entry packed output path #(assoc % :chunks 3))

    (try
      (import-package profile output)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "a header naming a chunk the package lacks is refused")
    (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
    (t/is (= path (:path (ex-data @cause))))))

(t/deftest import-binfile-v3-refuses-a-family-chunk-that-is-not-a-map
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))
        path    (str "files/" f "/components/chunks/0.json")
        cause   (atom nil)]

    (export-compact! (:id file) packed 1)
    (rewrite-json-entry packed output path (constantly []))

    (try
      (import-package profile output)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "a chunk that is not a map is refused")
    (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
    (t/is (= path (:path (ex-data @cause))))))

(t/deftest import-binfile-v3-refuses-a-family-that-declares-chunks-and-carries-none
  ;; The inline branch must not read a `{:chunks n}` header as a family of
  ;; objects keyed by `chunks`.
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))
        path    (str "files/" f "/components.json")
        chunk   (str "files/" f "/components/chunks/0.json")
        cause   (atom nil)]

    (export-compact! (:id file) packed nil)
    ;; Drop the only chunk and the header, and write the header back alone.
    (rewrite-zip packed output #{chunk path} {path {:chunks 1}})

    (try
      (import-package profile output)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "a header without its chunks is refused")
    (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
    (t/is (= 1 (:chunks (ex-data @cause))))))

(t/deftest import-binfile-v3-refuses-a-family-entry-that-is-not-a-map
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))
        path    (str "files/" f "/components.json")
        cause   (atom nil)]

    (export-compact! (:id file) packed nil)
    (rewrite-json-entry packed output path (constantly []))

    (try
      (import-package profile output)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "a packed collection that is not a map is refused")
    (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
    (t/is (= path (:path (ex-data @cause))))))

;; --- PER-ENTRY AND CROSS-CHUNK CONTRADICTIONS

(t/deftest import-binfile-v3-refuses-a-per-entry-object-with-a-foreign-id
  ;; The per-entry layout, which the library writes, must refuse the same
  ;; contradiction the packed one refuses instead of dropping the object.
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))
        cause   (atom nil)]

    (v3/export-files!
     (bfc/export-cfg th/*system*
                     {:file-ids    #{(:id file)}
                      :export-type :detach-libraries
                      :profile-id  (:id profile)
                      :variant     :verbose
                      :output      (io/output-stream packed)}))

    (let [path (->> (zip-entry-names packed)
                    (filter #(str/starts-with? % (str "files/" f "/components/")))
                    sort
                    first)]
      (t/is (some? path) "the verbose export writes one entry per component")

      (rewrite-json-entry packed output path #(assoc % :id (str (uuid/next))))

      (try
        (import-package profile output)
        (catch Throwable error
          (reset! cause error)))

      (t/is (some? @cause) "the object is not silently dropped")
      (t/is (= :inconsistent-penpot-file (:code (ex-data @cause))))
      (t/is (= path (:path (ex-data @cause)))))))

(t/deftest import-binfile-v3-refuses-a-page-with-a-foreign-id
  (let [profile (th/create-profile* 1)
        file    (prepare-simple-file profile)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))
        page-id (uuid/custom 1 1)
        path    (str "files/" f "/pages/" page-id ".json")
        cause   (atom nil)]

    (v3/export-files!
     (bfc/export-cfg th/*system*
                     {:file-ids    #{(:id file)}
                      :export-type :detach-libraries
                      :profile-id  (:id profile)
                      :variant     :verbose
                      :output      (io/output-stream packed)}))

    (rewrite-json-entry packed output path #(assoc % :id (str (uuid/next))))

    (try
      (import-package profile output)
      (catch Throwable error
        (reset! cause error)))

    (t/is (some? @cause) "a page whose id contradicts its path is refused")
    (t/is (= :binfile-invalid-page-identity (:code (ex-data @cause))))
    (t/is (= :page-id-mismatch (:reason (ex-data @cause))))))

(t/deftest import-binfile-v3-refuses-a-shape-repeated-across-page-chunks
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 3)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        c0      (pc/chunk-path file-id page-id 0)
        c1      (pc/chunk-path file-id page-id 1)]

    (export-compact! file-id packed 1)

    (let [[dup value] (with-open [zip (ZipFile. (fs/file packed))]
                        (first (read-zip-lines zip c0)))]
      (rewrite-entry-bytes packed output c1 (lines-bytes [[(name dup) value]]))

      (let [cause (try
                    (import-package profile output)
                    nil
                    (catch Throwable cause cause))]
        (t/is (some? cause) "a key repeated in two chunks is refused")
        (t/is (= :inconsistent-penpot-file (:code (ex-data cause))))
        (t/is (= (str "files/" file-id "/pages/" page-id ".json")
                 (:path (ex-data cause))))
        (t/is (= (name dup) (:key (ex-data cause))))))))

(t/deftest import-binfile-v3-refuses-an-object-repeated-across-collection-chunks
  (let [profile (th/create-profile* 1)
        file    (prepare-file-with-all-families profile)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        f       (str (:id file))
        c0      (str "files/" f "/components/chunks/0.json")
        c1      (str "files/" f "/components/chunks/1.json")]

    (export-compact! (:id file) packed 1)

    (let [[dup value] (with-open [zip (ZipFile. (fs/file packed))]
                        (first (read-zip-lines zip c0)))]
      (rewrite-entry-bytes packed output c1 (lines-bytes [[(name dup) value]]))

      (let [cause (try
                    (import-package profile output)
                    nil
                    (catch Throwable cause cause))]
        (t/is (some? cause) "a key repeated in two family chunks is refused")
        (t/is (= :inconsistent-penpot-file (:code (ex-data cause))))
        (t/is (= (str "files/" f "/components.json") (:path (ex-data cause))))
        (t/is (= (name dup) (:key (ex-data cause))))))))

(t/deftest import-binfile-v3-refuses-a-key-repeated-inside-a-chunk
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 2)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        c0      (pc/chunk-path file-id page-id 0)]

    (export-compact! file-id packed 1)

    (let [[dup value] (with-open [zip (ZipFile. (fs/file packed))]
                        (first (read-zip-lines zip c0)))]
      (rewrite-entry-bytes packed output c0
                           (lines-bytes [[(name dup) value]
                                         [(name dup) value]]))

      (let [cause (try
                    (import-package profile output)
                    nil
                    (catch Throwable cause cause))]
        (t/is (some? cause) "a key repeated inside one chunk is refused")
        (t/is (= :inconsistent-penpot-file (:code (ex-data cause))))
        (t/is (= c0 (:path (ex-data cause))))
        (t/is (= (name dup) (:key (ex-data cause))))))))

(t/deftest import-binfile-v3-refuses-a-chunk-index-outside-the-count
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 1)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        extra   (pc/chunk-path file-id page-id 5)]

    (export-compact! file-id packed 1)
    (add-json-entry packed output extra {})

    (let [page  (with-open [zip (ZipFile. (fs/file packed))]
                  (read-zip-json zip (str "files/" file-id "/pages/" page-id ".json")))
          cause (try
                  (import-package profile output)
                  nil
                  (catch Throwable cause cause))]
      (t/is (some? cause) "a chunk above the count of the page is refused")
      (t/is (= :inconsistent-penpot-file (:code (ex-data cause))))
      (t/is (= extra (:path (ex-data cause))))
      (t/is (= 5 (:index (ex-data cause))))
      (t/is (= (:chunks page) (:chunks (ex-data cause)))))))

(t/deftest import-binfile-v3-refuses-an-empty-chunk
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 2)
        packed  (tmp/tempfile :suffix ".zip")
        output  (tmp/tempfile :suffix ".zip")
        c0      (pc/chunk-path file-id page-id 0)]

    (export-compact! file-id packed 1)
    (rewrite-entry-bytes packed output c0 (byte-array 0))

    (let [cause (try
                  (import-package profile output)
                  nil
                  (catch Throwable cause cause))]
      (t/is (some? cause) "a chunk with no lines is refused")
      (t/is (= :inconsistent-penpot-file (:code (ex-data cause))))
      (t/is (= c0 (:path (ex-data cause)))))))

(t/deftest import-binfile-v3-imports-a-package-produced-by-the-library
  ;; Preserve this historical, unsignalled @penpot/library fixture. The current
  ;; writer adds the compact signal and must not regenerate this package.
  (let [profile  (th/create-profile* 1)
        input    (-> (jio/resource "backend_tests/test_files/library-v2.penpot")
                     jio/file)
        manifest (v3/get-manifest th/*system* input)
        result   (import-package profile input)
        file-id  (first (:file-ids result))
        imported (bfc/get-file th/*system* file-id {:realize? true})
        data     (:data imported)
        page-id  (first (:pages data))
        page     (get-in data [:pages-index page-id])]

    (t/is (not (contains? (:features (first (:files manifest))) cfeat/binfile-compact-feature)))
    (t/is (= 1 (count (:file-ids result))))
    (t/is (= 1 (count (:pages data))))
    (let [rects (filter #(= :rect (:type %)) (vals (:objects page)))]
      (t/is (= 2 (count rects))
            (pr-str (map (juxt :id :type) (vals (:objects page))))))
    (t/is (contains? (:objects page) uuid/zero)
          "and the root frame the library writes")
    (t/is (= 1 (count (:components data)))
          "the packed components import")
    (t/is (= 1 (count (:colors data))))
    (t/is (= 1 (count (:typographies data))))
    (t/is (= 1 (count (db/query th/*system* :file-media-object {:file-id file-id})))
          "the packed media descriptor imports")
    (t/is (some? (:media-id (first (db/query th/*system* :file-media-object
                                             {:file-id file-id}))))
          "and resolves to the restored storage object")))

(t/deftest import-binfile-v3-imports-library-compact-tokens-status
  (with-redefs [cfeat/get-enabled-features (fn [& _] (disj cfeat/supported-features cfeat/binfile-compact-feature))]
    (let [profile  (th/create-profile* 1)
          input    (-> (jio/resource "backend_tests/test_files/library-v2-tokens.penpot")
                       jio/file)
          manifest (v3/get-manifest th/*system* input)
          result   (import-package profile input)
          imported (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})
          data     (:data imported)]
      (t/is (= 2 (:version manifest)))
      (t/is (contains? (:features (first (:files manifest))) cfeat/binfile-compact-feature))
      (t/is (= 1 (count (:file-ids result))))
      (t/is (= {:active-themes #{"Mode/Light"}
                :active-sets #{"Mode/Light"}}
               (cfo/ids->names (cfo/get-tokens-status data)
                               (cfo/get-tokens-lib data))))
      (t/is (not (contains? (:features imported) cfeat/binfile-compact-feature))))))

(t/deftest import-binfile-v3-rejects-library-compact-package-with-older-supported-features
  (let [profile  (th/create-profile* 1)
        input    (-> (jio/resource "backend_tests/test_files/library-v2-tokens.penpot")
                     jio/file)
        manifest (v3/get-manifest th/*system* input)
        writes   (atom [])
        cause    (with-redefs [cfeat/supported-features (disj cfeat/supported-features cfeat/binfile-compact-feature)
                               bfc/save-file! (fn [& _] (swap! writes conj :file))
                               sto/put-object! (fn [& _] (swap! writes conj :storage))]
                   (try (import-package profile input)
                        (catch clojure.lang.ExceptionInfo e e)))]
    (t/is (= 2 (:version manifest)))
    (t/is (contains? (:features (first (:files manifest))) cfeat/binfile-compact-feature))
    (t/is (= :feature-not-supported (:code (ex-data cause))))
    (t/is (= cfeat/binfile-compact-feature (:feature (ex-data cause))))
    (t/is (empty? @writes))))

(t/deftest import-binfile-v3-keeps-no-transport-key-on-the-page
  ;; `:chunks` (and `:index`, `:options`) are how the package travels, not page
  ;; data: an imported page must not carry them into the stored file.
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id]} (add-page-with-rects profile 2)
        output  (tmp/tempfile :suffix ".zip")]

    (export-compact! file-id output 1)

    (let [result   (import-package profile output)
          imported (-> (bfc/get-file th/*system* (first (:file-ids result)) {:realize? true})
                       :data :pages-index (get page-id))]

      (t/is (some? imported))
      (t/is (not (contains? imported :chunks)) "no chunk count in the stored page")
      (t/is (not (contains? imported :index)) "no position in the stored page")
      (t/is (not (contains? imported :options)) "no options in the stored page"))))
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; V3 PAGE SHAPE IDENTITY
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- shape-entry-name
  [file-id page-id basename]
  (str "files/" file-id "/pages/" page-id "/" basename ".json"))

(defn- prepare-shape-identity-export
  [profile & {:keys [preceding-file file-id page-id variant]
              :or {file-id #uuid "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
                   page-id #uuid "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"}}]
  (let [shape-id #uuid "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        file     (prepare-simple-file profile 1 {:file-id file-id
                                                 :page-id page-id
                                                 :shape-id shape-id})]
    {:path (export-file file :preceding-file-id (:id preceding-file) :variant variant)
     :file-id file-id
     :page-id page-id
     :shape-id shape-id
     :shape-entry (shape-entry-name file-id page-id shape-id)
     :root-entry (shape-entry-name file-id page-id uuid/zero)}))

(defn- rewrite-identity-zip
  "Replace entries by original name, and optionally append new entries.
  Replacements and additions are pairs of ZIP name and raw text."
  [path replacements & [additions]]
  (let [output (tmp/tempfile :suffix ".zip")]
    (with-open [zip (ZipFile. (fs/file path))
                out (ZipOutputStream. (io/output-stream output))]
      (doseq [^ZipEntry entry (enumeration-seq (.entries zip))]
        (let [name (.getName entry)]
          (if-let [[new-name ^String text] (get replacements name)]
            (do
              (.putNextEntry out (ZipEntry. new-name))
              (.write out (.getBytes text "UTF-8")))
            (do
              (.putNextEntry out (ZipEntry. name))
              (with-open [input (.getInputStream zip entry)]
                (io/copy input out))))
          (.closeEntry out)))
      (doseq [[name ^String text] additions]
        (.putNextEntry out (ZipEntry. name))
        (.write out (.getBytes text "UTF-8"))
        (.closeEntry out)))
    output))

(defn- change-shape-json
  [{:keys [path shape-entry] :as bundle} update-json]
  (let [shape (read-bundle-json-entry path shape-entry)
        path  (rewrite-identity-zip path {shape-entry [shape-entry (json/write-str (update-json shape))]})]
    (assoc bundle :path path)))

(defn prepare-v3-missing-shape-id-bundle
  "A valid v3 export with only the page rect's JSON id removed."
  [profile]
  (change-shape-json (prepare-shape-identity-export profile) #(dissoc % "id")))

(defn- get-project-file-ids
  [profile]
  (into #{} (map :id)
        (th/db-query :file {:project-id (:default-project-id profile)})))

(defn- assert-shape-import-rejected
  [profile {:keys [path file-id page-id]} reason]
  (let [before (get-project-file-ids profile)
        error  (try-import-files! (flow-import-cfg profile path))
        hint   (:hint error)]
    (t/is (= {:type :validation
              :code :binfile-invalid-shape-identity
              :reason reason
              :file-id file-id
              :page-id page-id}
             (if (map? error)
               (select-keys error [:type :code :reason :file-id :page-id])
               error)))
    (t/is (re-find #"(?i)corrupt" (or hint "")))
    (t/is (not (re-find #"(?i)[0-9a-f]{8}-[0-9a-f]{4}-|files/|\.json" (or hint ""))))
    (t/is (= before (get-project-file-ids profile)))))

(t/deftest export-v3-preserves-shape-ids-in-entry-names-and-json
  (let [{:keys [path shape-entry root-entry shape-id]}
        (prepare-shape-identity-export (th/create-profile* 1))]
    (t/is (= (str shape-id) (get (read-bundle-json-entry path shape-entry) "id")))
    (t/is (= (str uuid/zero) (get (read-bundle-json-entry path root-entry) "id")))))

(t/deftest import-v3-rejects-an-empty-shape-basename-with-a-missing-body-id
  (let [profile (th/create-profile* 1)
        {:keys [path file-id page-id shape-entry] :as bundle}
        (prepare-shape-identity-export profile)
        shape   (dissoc (read-bundle-json-entry path shape-entry) "id")
        damaged (rewrite-identity-zip path {shape-entry [(shape-entry-name file-id page-id "")
                                                         (json/write-str shape)]})]
    (assert-shape-import-rejected profile (assoc bundle :path damaged) :invalid-entry-id)))

(t/deftest import-v3-rejects-a-non-uuid-shape-basename-with-a-null-body-id
  (let [profile (th/create-profile* 1)
        {:keys [path file-id page-id shape-entry] :as bundle}
        (prepare-shape-identity-export profile)
        shape   (assoc (read-bundle-json-entry path shape-entry) "id" nil)
        damaged (rewrite-identity-zip path {shape-entry [(shape-entry-name file-id page-id "not-a-shape-id")
                                                         (json/write-str shape)]})]
    (assert-shape-import-rejected profile (assoc bundle :path damaged) :invalid-entry-id)))

(t/deftest import-v3-rejects-an-abbreviated-uuid-as-a-shape-basename
  (let [profile (th/create-profile* 1)
        {:keys [path file-id page-id shape-entry] :as bundle}
        (prepare-shape-identity-export profile)
        shape   (assoc (read-bundle-json-entry path shape-entry) "id" "0000000a-000b-000c-000d-00000000000e")
        damaged (rewrite-identity-zip path {shape-entry [(shape-entry-name file-id page-id "a-b-c-d-e")
                                                         (json/write-str shape)]})]
    (assert-shape-import-rejected profile (assoc bundle :path damaged) :invalid-entry-id)))

(t/deftest import-v3-rejects-a-missing-shape-id
  (let [profile (th/create-profile* 1)]
    (assert-shape-import-rejected profile (prepare-v3-missing-shape-id-bundle profile) :missing-shape-id)))

(t/deftest import-v3-rejects-a-null-shape-id
  (let [profile (th/create-profile* 1)
        bundle  (change-shape-json (prepare-shape-identity-export profile) #(assoc % "id" nil))]
    (assert-shape-import-rejected profile bundle :missing-shape-id)))

(t/deftest import-v3-rejects-an-empty-shape-id
  (let [profile (th/create-profile* 1)
        bundle  (change-shape-json (prepare-shape-identity-export profile) #(assoc % "id" ""))]
    (assert-shape-import-rejected profile bundle :invalid-shape-id)))

(t/deftest import-v3-rejects-a-non-uuid-shape-id
  (let [profile (th/create-profile* 1)
        bundle  (change-shape-json (prepare-shape-identity-export profile) #(assoc % "id" "not-a-shape-id"))]
    (assert-shape-import-rejected profile bundle :invalid-shape-id)))

(t/deftest import-v3-rejects-a-non-string-shape-id
  (let [profile (th/create-profile* 1)
        bundle  (change-shape-json (prepare-shape-identity-export profile) #(assoc % "id" false))]
    (assert-shape-import-rejected profile bundle :invalid-shape-id)))

(t/deftest import-v3-rejects-a-shape-id-that-differs-from-the-basename
  (let [profile (th/create-profile* 1)
        bundle  (change-shape-json (prepare-shape-identity-export profile) #(assoc % "id" (str uuid/zero)))]
    (assert-shape-import-rejected profile bundle :shape-id-mismatch)))

(t/deftest import-v3-rolls-back-the-first-file-when-only-nil-keys-migration-is-pending-on-the-invalid-second-file
  (let [profile    (th/create-profile* 1)
        first-file (prepare-simple-file profile 2)
        {:keys [path file-id page-id shape-entry] :as bundle}
        (prepare-shape-identity-export profile :preceding-file first-file)
        file-entry (str "files/" file-id ".json")
        metadata   (-> (read-bundle-json-entry path file-entry)
                       (assoc "migrations" (vec (disj fmg/available-migrations "0036-clear-nil-keys-in-objects"))))
        shape      (assoc (read-bundle-json-entry path shape-entry) "id" nil)
        damaged    (rewrite-identity-zip path {file-entry [file-entry (json/write-str metadata)]
                                               shape-entry [(shape-entry-name file-id page-id "")
                                                            (json/write-str shape)]})
        saved      (atom [])
        save-file  bfc/save-file!]
    (t/is (= [(:id first-file) file-id] (mapv :id (:files (v3/get-manifest th/*system* damaged)))))
    (with-redefs [bfc/save-file! (fn [cfg file]
                                   (let [result (save-file cfg file)]
                                     (swap! saved conj (:name file))
                                     result))]
      (assert-shape-import-rejected profile (assoc bundle :path damaged) :invalid-entry-id))
    (t/is (= [(:name first-file)] @saved))))

(t/deftest import-v3-rejects-duplicate-shape-basenames-with-different-case-before-reading-bodies
  (let [profile (th/create-profile* 1)
        {:keys [path file-id page-id shape-id shape-entry] :as bundle} (prepare-shape-identity-export profile)
        alias (shape-entry-name file-id page-id (str/upper (str shape-id)))
        path  (rewrite-identity-zip path {shape-entry [shape-entry "not JSON"]} [[alias "not JSON"]])]
    (assert-shape-import-rejected profile (assoc bundle :path path) :duplicate-shape-id)))

(t/deftest index-entries-rejects-repeated-identical-shape-entry-names
  (let [file-id index-test-file-id
        page-id index-test-page-id
        id      #uuid "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        name    (shape-entry-name file-id page-id id)
        error   (try
                  (index-entries-of [name name])
                  nil
                  (catch clojure.lang.ExceptionInfo cause
                    (ex-data cause)))]
    (t/is (= :inconsistent-penpot-file (:code error)))
    (t/is (= [name name] (:paths error)))))

(defn- assert-noncanonical-shape-path-rejected
  [profile {:keys [path shape-entry] :as bundle} alias keep-canonical]
  (let [path (if keep-canonical
               (rewrite-identity-zip path {} [[alias "not JSON"]])
               (rewrite-identity-zip path {shape-entry [alias "not JSON"]}))]
    (assert-shape-import-rejected profile (assoc bundle :path path) :noncanonical-shape-path)))

(t/deftest import-v3-rejects-a-shape-with-an-uppercase-file-segment
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id shape-id] :as bundle} (prepare-shape-identity-export profile)
        alias (shape-entry-name (str/upper (str file-id)) page-id shape-id)]
    (assert-noncanonical-shape-path-rejected profile bundle alias false)))

(t/deftest import-v3-rejects-an-uppercase-file-segment-even-with-the-canonical-shape-entry
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id shape-id] :as bundle} (prepare-shape-identity-export profile)
        alias (shape-entry-name (str/upper (str file-id)) page-id shape-id)]
    (assert-noncanonical-shape-path-rejected profile bundle alias true)))

(t/deftest import-v3-rejects-a-shape-with-an-uppercase-page-segment
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id shape-id] :as bundle} (prepare-shape-identity-export profile)
        alias (shape-entry-name file-id (str/upper (str page-id)) shape-id)]
    (assert-noncanonical-shape-path-rejected profile bundle alias false)))

(t/deftest import-v3-rejects-an-uppercase-page-segment-even-with-the-canonical-shape-entry
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id shape-id] :as bundle} (prepare-shape-identity-export profile)
        alias (shape-entry-name file-id (str/upper (str page-id)) shape-id)]
    (assert-noncanonical-shape-path-rejected profile bundle alias true)))

(t/deftest import-v3-rejects-a-slash-after-the-shape-uuid
  (let [profile (th/create-profile* 1)
        {:keys [path file-id page-id shape-id shape-entry] :as bundle} (prepare-shape-identity-export profile)
        name    (shape-entry-name file-id page-id (str shape-id "/"))
        shape   (read-bundle-json-entry path shape-entry)
        damaged (rewrite-identity-zip path {shape-entry [name (json/write-str shape)]})]
    (assert-shape-import-rejected profile (assoc bundle :path damaged) :noncanonical-shape-path)))

(t/deftest import-v3-rejects-slashes-after-the-shape-uuid-even-with-the-canonical-shape-entry
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id shape-id] :as bundle} (prepare-shape-identity-export profile)
        name    (shape-entry-name file-id page-id (str shape-id "//"))]
    (assert-noncanonical-shape-path-rejected profile bundle name true)))

(t/deftest import-v3-rejects-an-abbreviated-file-segment
  (let [profile (th/create-profile* 1)
        {:keys [page-id shape-id] :as bundle}
        (prepare-shape-identity-export profile :file-id #uuid "0000000a-000b-000c-000d-00000000000e")
        alias   (shape-entry-name "a-b-c-d-e" page-id shape-id)]
    (assert-noncanonical-shape-path-rejected profile bundle alias false)))

(t/deftest import-v3-rejects-an-abbreviated-file-segment-even-with-the-canonical-shape-entry
  (let [profile (th/create-profile* 1)
        {:keys [page-id shape-id] :as bundle}
        (prepare-shape-identity-export profile :file-id #uuid "0000000a-000b-000c-000d-00000000000e")
        alias   (shape-entry-name "a-b-c-d-e" page-id shape-id)]
    (assert-noncanonical-shape-path-rejected profile bundle alias true)))

(t/deftest import-v3-rejects-an-abbreviated-page-segment
  (let [profile (th/create-profile* 1)
        {:keys [file-id shape-id] :as bundle}
        (prepare-shape-identity-export profile :page-id #uuid "0000000a-000b-000c-000d-00000000000e")
        alias   (shape-entry-name file-id "a-b-c-d-e" shape-id)]
    (assert-noncanonical-shape-path-rejected profile bundle alias false)))

(t/deftest import-v3-rejects-an-abbreviated-page-segment-even-with-the-canonical-shape-entry
  (let [profile (th/create-profile* 1)
        {:keys [file-id shape-id] :as bundle}
        (prepare-shape-identity-export profile :page-id #uuid "0000000a-000b-000c-000d-00000000000e")
        alias   (shape-entry-name file-id "a-b-c-d-e" shape-id)]
    (assert-noncanonical-shape-path-rejected profile bundle alias true)))

(t/deftest import-v3-ignores-shape-path-aliases-outside-the-imported-pages
  (let [profile (th/create-profile* 1)
        {:keys [path file-id page-id shape-id]} (prepare-shape-identity-export profile)
        other-page #uuid "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        other-file "FFFFFFFF-FFFF-4FFF-8FFF-FFFFFFFFFFFF"
        path   (rewrite-identity-zip
                path {}
                [[(shape-entry-name other-file page-id shape-id) "not JSON"]
                 [(shape-entry-name file-id (str/upper (str other-page)) shape-id) "not JSON"]
                 [(shape-entry-name "a-b-c-d-e" page-id shape-id) "not JSON"]
                 [(shape-entry-name file-id "a-b-c-d-e" shape-id) "not JSON"]
                 [(shape-entry-name file-id other-page (str shape-id "/")) "not JSON"]
                 [(str "files/" other-file "/pages/" other-page ".json") "not JSON"]
                 [(str "files/" file-id "/pages/" page-id "/" shape-id ".txt") "not JSON"]
                 [(str "files/" file-id "/pages/" page-id "/nested/.json") "not JSON"]
                 [(str "files/" (str/upper (str file-id)) "/components/" shape-id ".json") "not JSON"]])
        [id]   (import-bundle profile path)
        pages  (get-in (get-persisted-import id) [:data :pages-index])
        objects (get-in pages [page-id :objects])]
    (t/is (not (contains? pages other-page)))
    (t/is (= #{uuid/zero shape-id} (set (keys objects))))
    (t/is (= shape-id (get-in objects [shape-id :id])))
    (t/is (= [shape-id] (get-in objects [uuid/zero :shapes])))))

(t/deftest import-v3-rejects-a-zero-id-shape-that-is-not-a-root-frame
  (let [profile (th/create-profile* 1)
        {:keys [path root-entry] :as bundle} (prepare-shape-identity-export profile)
        root   (-> (read-bundle-json-entry path root-entry)
                   (assoc "type" "rect" "name" "Not a root frame" "shapes" false))
        path   (rewrite-identity-zip path {root-entry [root-entry (json/write-str root)]})]
    (assert-shape-import-rejected profile (assoc bundle :path path) :invalid-root-type)))

(defn- page-entry-name
  [file-id page-id]
  (str "files/" file-id "/pages/" page-id ".json"))

(defn- assert-page-import-rejected
  [profile {:keys [path file-id]} reason]
  (let [before (get-project-file-ids profile)
        error  (try-import-files! (flow-import-cfg profile path))]
    (t/is (= {:type :validation :code :binfile-invalid-page-identity
              :reason reason :file-id file-id}
             (if (map? error) (select-keys error [:type :code :reason :file-id]) error)))
    (t/is (re-find #"(?i)corrupt" (or (:hint error) "")))
    (t/is (= before (get-project-file-ids profile)))))

(defn- change-page-json
  [{:keys [path file-id page-id] :as bundle} update-json]
  (let [entry (page-entry-name file-id page-id)
        page  (update-json (read-bundle-json-entry path entry))]
    (assoc bundle :path (rewrite-identity-zip path {entry [entry (json/write-str page)]}))))

(t/deftest import-v3-rejects-page-body-id-mismatch
  (let [profile (th/create-profile* 1)
        bundle  (change-page-json (prepare-shape-identity-export profile)
                                  #(assoc % "id" (str (uuid/next))))]
    (assert-page-import-rejected profile bundle :page-id-mismatch)))

(t/deftest import-v3-rejects-missing-page-body-id
  (let [profile (th/create-profile* 1)
        bundle  (change-page-json (prepare-shape-identity-export profile) #(dissoc % "id"))]
    (assert-page-import-rejected profile bundle :missing-page-id)))

(t/deftest import-v3-rejects-invalid-page-body-id
  (let [profile (th/create-profile* 1)
        bundle  (change-page-json (prepare-shape-identity-export profile) #(assoc % "id" "bad"))]
    (assert-page-import-rejected profile bundle :invalid-page-id)))

(t/deftest import-v3-rejects-a-file-without-pages
  (let [profile (th/create-profile* 1)
        {:keys [path file-id] :as bundle} (prepare-shape-identity-export profile)
        output (tmp/tempfile :suffix ".zip")]
    (with-open [zip (ZipFile. (fs/file path))
                out (ZipOutputStream. (io/output-stream output))]
      (doseq [^ZipEntry entry (enumeration-seq (.entries zip))
              :let [name (.getName entry)]
              :when (not (re-matches (re-pattern (str "files/" file-id "/pages/[^/]+\\.json")) name))]
        (.putNextEntry out (ZipEntry. name))
        (with-open [input (.getInputStream zip entry)]
          (io/copy input out))
        (.closeEntry out)))
    (assert-page-import-rejected profile (assoc bundle :path output) :missing-pages)))

(t/deftest import-v3-rejects-invalid-page-basename-alongside-a-valid-page
  (let [profile (th/create-profile* 1)
        {:keys [path file-id] :as bundle} (prepare-shape-identity-export profile)
        path (rewrite-identity-zip path {} [[(page-entry-name file-id "invalid") "not JSON"]])]
    (assert-page-import-rejected profile (assoc bundle :path path) :invalid-entry-id)))

(defn- assert-page-alias-rejected
  [profile {:keys [path file-id page-id] :as bundle} alias keep-canonical]
  (let [entry (page-entry-name file-id page-id)
        path  (if keep-canonical
                (rewrite-identity-zip path {} [[alias "not JSON"]])
                (rewrite-identity-zip path {entry [alias "not JSON"]}))]
    (assert-page-import-rejected profile (assoc bundle :path path) :noncanonical-page-path)))

(t/deftest import-v3-rejects-uppercase-file-page-metadata-alias
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id] :as bundle} (prepare-shape-identity-export profile)]
    (assert-page-alias-rejected profile bundle (page-entry-name (str/upper (str file-id)) page-id) false)))

(t/deftest import-v3-rejects-uppercase-file-page-metadata-alias-with-canonical-entry
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id] :as bundle} (prepare-shape-identity-export profile)]
    (assert-page-alias-rejected profile bundle (page-entry-name (str/upper (str file-id)) page-id) true)))

(t/deftest import-v3-rejects-uppercase-page-metadata-alias
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id] :as bundle} (prepare-shape-identity-export profile)]
    (assert-page-alias-rejected profile bundle (page-entry-name file-id (str/upper (str page-id))) false)))

(t/deftest import-v3-rejects-uppercase-page-metadata-alias-with-canonical-entry
  (let [profile (th/create-profile* 1)
        {:keys [file-id page-id] :as bundle} (prepare-shape-identity-export profile)]
    (assert-page-alias-rejected profile bundle (page-entry-name file-id (str/upper (str page-id))) true)))

(t/deftest import-v3-rejects-abbreviated-file-page-metadata-alias
  (let [profile (th/create-profile* 1)
        {:keys [page-id] :as bundle} (prepare-shape-identity-export profile :file-id #uuid "0000000a-000b-000c-000d-00000000000e")]
    (assert-page-alias-rejected profile bundle (page-entry-name "a-b-c-d-e" page-id) true)))

(t/deftest import-v3-rejects-abbreviated-file-page-metadata-alias-alone
  (let [profile (th/create-profile* 1)
        {:keys [page-id] :as bundle} (prepare-shape-identity-export profile :file-id #uuid "0000000a-000b-000c-000d-00000000000e")]
    (assert-page-alias-rejected profile bundle (page-entry-name "a-b-c-d-e" page-id) false)))

(t/deftest import-v3-rejects-abbreviated-page-metadata-alias
  (let [profile (th/create-profile* 1)
        {:keys [file-id] :as bundle} (prepare-shape-identity-export profile :page-id #uuid "0000000a-000b-000c-000d-00000000000e")]
    (assert-page-alias-rejected profile bundle (page-entry-name file-id "a-b-c-d-e") false)))

(t/deftest import-v3-rejects-abbreviated-page-metadata-alias-with-canonical-entry
  (let [profile (th/create-profile* 1)
        {:keys [file-id] :as bundle} (prepare-shape-identity-export profile :page-id #uuid "0000000a-000b-000c-000d-00000000000e")]
    (assert-page-alias-rejected profile bundle (page-entry-name file-id "a-b-c-d-e") true)))

(t/deftest import-v3-rejects-file-alias-even-with-invalid-page-basename
  (let [profile (th/create-profile* 1)
        {:keys [file-id] :as bundle} (prepare-shape-identity-export profile)]
    (assert-page-alias-rejected profile bundle (page-entry-name (str/upper (str file-id)) "invalid") true)))

(t/deftest import-v3-rejects-duplicate-page-filenames-before-reading-bodies
  ;; ZipOutputStream rejects duplicate names; rename an equal-length entry in
  ;; both ZIP headers after writing the archive.
  (let [profile (th/create-profile* 1)
        {:keys [path file-id page-id] :as bundle} (prepare-shape-identity-export profile)
        entry   (page-entry-name file-id page-id)
        alias   (page-entry-name file-id #uuid "dddddddd-dddd-4ddd-8ddd-dddddddddddd")
        path    (rewrite-identity-zip path {entry [entry "not JSON"]} [[alias "not JSON"]])
        bytes   (java.nio.file.Files/readAllBytes path)
        text    (String. bytes "ISO-8859-1")
        text    (str/replace text alias entry)]
    (java.nio.file.Files/write path (.getBytes text "ISO-8859-1") (make-array java.nio.file.OpenOption 0))
    (let [error (try
                  (import-bundle profile path)
                  nil
                  (catch clojure.lang.ExceptionInfo cause
                    (ex-data cause)))]
      (t/is (= :inconsistent-penpot-file (:code error)))
      (t/is (= [entry entry] (:paths error))))))

(t/deftest import-v3-preserves-all-valid-pages
  (let [profile (th/create-profile* 1)
        {:keys [path file-id page-id]} (prepare-shape-identity-export profile)
        other-id (uuid/next)
        entry (page-entry-name file-id page-id)
        page  (assoc (read-bundle-json-entry path entry) "id" (str other-id) "index" 1)
        expected (into #{other-id}
                       (keep (fn [name]
                               (some-> (re-matches (re-pattern (str "files/" file-id "/pages/([^/]+)\\.json")) name)
                                       second uuid/parse)))
                       (zip-entry-names path))
        path  (rewrite-identity-zip path {} [[(page-entry-name file-id other-id) (json/write-str page)]])
        [id]  (import-bundle profile path)
        pages (get-in (get-persisted-import id) [:data :pages])]
    (t/is (= expected (set pages)))
    (t/is (= (count expected) (count pages)))))

(defn prepare-v3-invalid-page-second-file-bundle
  [profile]
  (let [first-file (prepare-simple-file profile 2)
        bundle     (prepare-shape-identity-export profile :preceding-file first-file)]
    (change-page-json bundle #(assoc % "id" (str (uuid/next))))))

(defn prepare-v3-invalid-root-bundle
  [profile]
  (let [{:keys [path root-entry] :as bundle} (prepare-shape-identity-export profile)
        root (assoc (read-bundle-json-entry path root-entry) "type" "rect")]
    (assoc bundle :path (rewrite-identity-zip path {root-entry [root-entry (json/write-str root)]}))))

(t/deftest import-v3-rejects-a-non-frame-root-in-a-page-chunk
  (let [profile (th/create-profile* 1)
        {:keys [path file-id page-id] :as bundle}
        (prepare-shape-identity-export profile :variant :compact)
        chunk   (pc/chunk-path file-id page-id 0)
        shapes  (with-open [zip (ZipFile. (fs/file path))]
                  (read-zip-lines zip chunk))
        output  (tmp/tempfile :suffix ".zip")
        payload (lines-bytes (map (fn [[id shape]]
                                    [(name id) (cond-> shape
                                                 (= (name id) (str uuid/zero))
                                                 (assoc :type "rect"))])
                                  shapes))]
    (rewrite-entry-bytes path output chunk payload)
    (assert-shape-import-rejected profile (assoc bundle :path output) :invalid-root-type)))

(t/deftest import-v3-rejects-an-invalid-root-id-instead-of-rebuilding-the-root
  (let [profile (th/create-profile* 1)
        {:keys [path root-entry] :as bundle} (prepare-shape-identity-export profile)
        root   (assoc (read-bundle-json-entry path root-entry) "id" "" "type" "rect")
        path   (rewrite-identity-zip path {root-entry [root-entry (json/write-str root)]})]
    (assert-shape-import-rejected profile (assoc bundle :path path) :invalid-shape-id)))

(t/deftest import-v3-cleans-existing-frame-root-attributes
  (let [profile (th/create-profile* 1)
        {:keys [path root-entry page-id]} (prepare-shape-identity-export profile)
        root (assoc (read-bundle-json-entry path root-entry)
                    "parentId" (str (uuid/next)) "frameId" (str (uuid/next)))
        path (rewrite-identity-zip path {root-entry [root-entry (json/write-str root)]})
        [id] (import-bundle profile path)
        root (get-in (get-persisted-import id) [:data :pages-index page-id :objects uuid/zero])]
    (t/is (= uuid/zero (:parent-id root)))
    (t/is (= uuid/zero (:frame-id root)))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; V3 PAGE GEOMETRY
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private geometry-page-id (uuid/custom 16 1))
(def ^:private geometry-text-id (uuid/custom 16 2))
(def ^:private geometry-sibling-id (uuid/custom 16 3))

(defn- get-geometry-objects
  [file]
  (get-in file [:data :pages-index geometry-page-id :objects]))

(defn- prepare-page-geometry-file
  [profile update-objects]
  (let [file-id (uuid/next)
        _       (th/create-file* 1 {:id file-id
                                    :profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        text    (cts/setup-shape {:id geometry-text-id
                                  :type :text
                                  :name "Synthetic text"
                                  :frame-id uuid/zero
                                  :parent-id uuid/zero
                                  :x 12.25 :y -7.5 :width 28.5 :height 13.75
                                  :content {:type "root"
                                            :children [{:type "paragraph-set"
                                                        :children [{:type "paragraph"
                                                                    :children [{:text "Synthetic text"}]}]}]}})
        sibling (cts/setup-shape {:id geometry-sibling-id
                                  :type :rect
                                  :name "Synthetic sibling"
                                  :frame-id uuid/zero
                                  :parent-id uuid/zero})
        objects {uuid/zero (ctp/make-root-shape {geometry-text-id text
                                                 geometry-sibling-id sibling})
                 geometry-text-id text
                 geometry-sibling-id sibling}
        objects (-> objects
                    (assoc-in [uuid/zero :name] "Synthetic root")
                    (assoc-in [uuid/zero :shapes] [geometry-sibling-id geometry-text-id])
                    (update-objects))
        file    (get-persisted-import file-id)
        data    (-> (:data file)
                    (assoc :pages [geometry-page-id])
                    (assoc :pages-index
                           {geometry-page-id {:id geometry-page-id
                                              :name "Geometry"
                                              :objects objects}}))]
    ;; Save the fixture below the normal editing checks, not through a stub
    ;; of the export reader. Mark all migrations as already applied.
    (db/tx-run! th/*system*
                (fn [cfg]
                  (bfc/update-file! cfg file :data data :migrations fmg/available-migrations)))
    (get-persisted-import file-id)))

(defn prepare-v3-text-with-nil-selrect-corners
  "Persist a text shape whose selection rectangle has no corner coordinates."
  [profile]
  (prepare-page-geometry-file profile
                              #(update-in % [geometry-text-id :selrect]
                                          assoc :x1 nil :y1 nil :x2 nil :y2 nil)))

(defn- get-geometry-json
  [bundle file shape-id]
  (read-bundle-json-entry bundle (shape-entry-name (:id file) geometry-page-id shape-id)))

(defn- get-geometry-attrs
  [shape]
  (select-keys shape [:id :name :type :content :parent-id :frame-id :shapes
                      :x :y :width :height :selrect :points :transform :transform-inverse]))

(defn- get-geometry-snapshot
  [file]
  (update-vals (get-geometry-objects file) get-geometry-attrs))

(defn- set-geometry-text-matrices
  [objects transform inverse]
  (update objects geometry-text-id
          (fn [text]
            (-> text
                (dissoc :points)
                (assoc :transform (apply gmt/matrix transform)
                       :transform-inverse (apply gmt/matrix inverse))
                (cts/setup-rect)))))

(t/deftest export-v3-writes-valid-page-matrix-vectors-as-objects
  (let [profile   (th/create-profile* 1)
        unit      [1 0 0 1 0 0]
        shear     [1 0 0.25 1 0 0]
        inverse   [1 0 -0.25 1 0 0]
        set-matrices #(set-geometry-text-matrices % shear inverse)
        control   (prepare-page-geometry-file profile set-matrices)
        source    (prepare-page-geometry-file profile
                                              #(-> (set-matrices %)
                                                   (update uuid/zero assoc :transform unit :transform-inverse unit)
                                                   (update geometry-text-id assoc :transform shear :transform-inverse inverse)))
        reference (export-file control)
        bundle    (export-file source)
        root-json (get-geometry-json bundle source uuid/zero)
        text-json (get-geometry-json bundle source geometry-text-id)
        [control-id :as control-ids] (import-bundle profile reference)
        [import-id :as import-ids]    (import-bundle profile bundle)
        imported  (get-persisted-import import-id)
        source'   (get-persisted-import (:id source))]
    (t/is (= [(str (:id source))] (mapv #(get % "id") (get (read-manifest bundle) "files"))))
    (t/is (= unit (get-in (get-geometry-objects source) [uuid/zero :transform])))
    (t/is (= shear (get-in (get-geometry-objects source) [geometry-text-id :transform])))
    (t/is (= {"a" 1.0 "b" 0.0 "c" 0.0 "d" 1.0 "e" 0.0 "f" 0.0}
             (get root-json "transform") (get root-json "transformInverse")))
    (t/is (= {"a" 1.0 "b" 0.0 "c" 0.25 "d" 1.0 "e" 0.0 "f" 0.0} (get text-json "transform")))
    (t/is (= {"a" 1.0 "b" 0.0 "c" -0.25 "d" 1.0 "e" 0.0 "f" 0.0} (get text-json "transformInverse")))
    (t/is (= {"x" 12.25 "y" -7.5 "width" 28.5 "height" 13.75
              "x1" 12.25 "y1" -7.5 "x2" 40.75 "y2" 6.25}
             (get text-json "selrect")))
    (t/is (= 1 (count control-ids) (count import-ids)))
    (t/is (= fmg/available-migrations (:migrations source) (:migrations source') (:migrations imported)))
    (t/is (= (get-geometry-snapshot control)
             (get-geometry-snapshot (get-persisted-import control-id))
             (get-geometry-snapshot imported)))
    (t/is (= (get-geometry-snapshot source) (get-geometry-snapshot source')))))

(def ^:private export-geometry-error
  {:type :validation
   :code :binfile-invalid-page-geometry
   :hint "Cannot export a page shape with invalid geometry."})

(defn- get-export-error
  [file]
  (try
    (export-file file)
    nil
    (catch clojure.lang.ExceptionInfo cause
      (ex-data cause))))

(t/deftest export-v3-rejects-a-nonconvertible-root-transform-before-writing-that-entry
  (let [profile (th/create-profile* 1)
        valid   (prepare-page-geometry-file profile identity)
        invalid (prepare-page-geometry-file profile #(assoc-in % [uuid/zero :transform] [1 0 0 1 0]))
        output  (tmp/tempfile :suffix ".zip")
        error   (try
                  (v3/export-files! (assoc th/*system*
                                           ::bfc/file-ids (d/ordered-set (:id valid) (:id invalid))
                                           ::bfc/output output))
                  nil
                  (catch clojure.lang.ExceptionInfo cause
                    (ex-data cause)))]
    (t/is (= export-geometry-error error))
    (with-open [zip (ZipFile. (fs/file output))]
      (t/is (some? (.getEntry zip (shape-entry-name (:id valid) geometry-page-id uuid/zero))))
      (t/is (nil? (.getEntry zip (shape-entry-name (:id invalid) geometry-page-id uuid/zero))))
      (t/is (nil? (.getEntry zip "manifest.json"))))))

(t/deftest export-v3-rejects-a-nonconvertible-root-inverse-transform
  (let [file (prepare-page-geometry-file (th/create-profile* 1)
                                         #(assoc-in % [uuid/zero :transform-inverse] [1 0 0 1 0]))]
    (t/is (= export-geometry-error (get-export-error file)))))

(t/deftest export-v3-rejects-a-nonconvertible-text-transform
  (let [file (prepare-page-geometry-file (th/create-profile* 1)
                                         #(assoc-in % [geometry-text-id :transform] [1 0 0 1 0]))]
    (t/is (= export-geometry-error (get-export-error file)))))

(t/deftest export-v3-rejects-a-nonconvertible-text-inverse-transform
  (let [file (prepare-page-geometry-file (th/create-profile* 1)
                                         #(assoc-in % [geometry-text-id :transform-inverse] [1 0 0 1 0]))]
    (t/is (= export-geometry-error (get-export-error file)))))

(t/deftest export-v3-rejects-nil-text-selection-rectangle-corners
  (let [file (prepare-v3-text-with-nil-selrect-corners (th/create-profile* 1))
        rect (get-in (get-geometry-objects file) [geometry-text-id :selrect])]
    (t/is (grc/rect? rect))
    (t/is (= {:x1 nil :y1 nil :x2 nil :y2 nil} (select-keys rect [:x1 :y1 :x2 :y2])))
    (t/is (= export-geometry-error (get-export-error file)))))

(t/deftest export-v3-rejects-a-missing-text-selection-rectangle-corner
  (let [file (prepare-page-geometry-file (th/create-profile* 1)
                                         #(update-in % [geometry-text-id :selrect] dissoc :x2))]
    (t/is (= export-geometry-error (get-export-error file)))))

(t/deftest export-v3-does-not-check-other-page-shapes-for-these-geometry-defects
  (let [file   (prepare-page-geometry-file (th/create-profile* 1)
                                           #(-> %
                                                (assoc-in [geometry-sibling-id :transform] [1 0 0 1 0])
                                                (assoc-in [geometry-sibling-id :selrect :x2] nil)))
        bundle (export-file file)
        rect   (get-geometry-json bundle file geometry-sibling-id)]
    (t/is (= [1 0 0 1 0] (get rect "transform")))
    (t/is (nil? (get-in rect ["selrect" "x2"])))
    (t/is (= [(str (:id file))] (mapv #(get % "id") (get (read-manifest bundle) "files"))))))

(def ^:private json-rect-corners ["x1" "y1" "x2" "y2"])
(def ^:private identity-vector [1 0 0 1 0 0])

(defn- omit-json-rect-corners
  [shape]
  (update shape "selrect" #(apply dissoc % json-rect-corners)))

(defn- rewrite-geometry-bundle
  [bundle updates]
  (rewrite-identity-zip
   bundle
   (reduce-kv (fn [entries entry update-json]
                (let [value (read-bundle-json-entry bundle entry)]
                  (assoc entries entry [entry (json/write-str (update-json value))])))
              {}
              updates)))

(defn- get-imported-geometry-file
  [profile bundle]
  (let [[id :as ids] (import-bundle profile bundle)
        file         (get-persisted-import id)]
    (t/is (= 1 (count ids)))
    (t/is (= fmg/available-migrations (:migrations file)))
    file))

(defn- assert-geometry-round-trip
  [profile source reference modified]
  (let [control  (get-imported-geometry-file profile reference)
        imported (get-imported-geometry-file profile modified)]
    (t/is (= (get-geometry-snapshot source)
             (get-geometry-snapshot control)
             (get-geometry-snapshot imported)))
    (t/is (= "Synthetic root" (get-in (get-geometry-objects imported) [uuid/zero :name])))
    (t/is (= [geometry-sibling-id geometry-text-id] (get-in (get-geometry-objects imported) [uuid/zero :shapes])))))

(t/deftest import-v3-preserves-page-root-and-nonidentity-text-matrix-vectors
  (let [profile (th/create-profile* 1)
        skew    [1.0 0.125 0 1 0 0]
        inverse [1.0 -0.125 0 1 0 0]
        source  (prepare-page-geometry-file profile #(set-geometry-text-matrices % skew inverse))
        control (export-file source)
        altered (rewrite-geometry-bundle
                 control
                 {(shape-entry-name (:id source) geometry-page-id uuid/zero)
                  #(assoc % "transform" identity-vector "transformInverse" identity-vector)
                  (shape-entry-name (:id source) geometry-page-id geometry-text-id)
                  #(assoc % "transform" skew "transformInverse" inverse)})]
    (assert-geometry-round-trip profile source control altered)))

(t/deftest import-v3-accepts-a-vector-and-object-matrix-pair
  (let [profile (th/create-profile* 1)
        skew    [1 0 0.25 1 0 0]
        source  (prepare-page-geometry-file profile #(set-geometry-text-matrices % skew [1 0 -0.25 1 0 0]))
        control (export-file source)
        altered (rewrite-geometry-bundle
                 control
                 {(shape-entry-name (:id source) geometry-page-id geometry-text-id)
                  #(assoc % "transform" skew)})]
    (assert-geometry-round-trip profile source control altered)))

(defn- assert-text-rectangle-repaired
  [profile edit-json & {:keys [update-objects migrations]
                        :or {update-objects identity migrations fmg/available-migrations}}]
  (let [source     (prepare-page-geometry-file profile update-objects)
        control    (export-file source)
        file-entry (str "files/" (:id source) ".json")
        shape      (shape-entry-name (:id source) geometry-page-id geometry-text-id)
        altered    (rewrite-geometry-bundle
                    control
                    {shape edit-json
                     file-entry #(assoc % "migrations" (vec migrations))})]
    (t/is (= migrations (set (get (read-bundle-json-entry altered file-entry) "migrations"))))
    (assert-geometry-round-trip profile source control altered)))

(t/deftest import-v3-repairs-omitted-text-rectangle-corners
  (assert-text-rectangle-repaired
   (th/create-profile* 1)
   #(dissoc (omit-json-rect-corners %) "rotation" "flipX" "flipY")))

(t/deftest import-v3-repairs-null-text-rectangle-corners
  (assert-text-rectangle-repaired
   (th/create-profile* 1)
   #(-> %
        (update "selrect" assoc "x1" nil "y1" nil "x2" nil "y2" nil)
        (assoc "rotation" 0 "flipX" false "flipY" false))))

(defn- omit-corners-and-use-matrix-vectors
  [shape]
  (-> shape
      (omit-json-rect-corners)
      (assoc "transform" identity-vector "transformInverse" identity-vector)))

(t/deftest import-v3-repairs-combined-text-geometry-with-all-migrations-recorded
  (assert-text-rectangle-repaired (th/create-profile* 1) omit-corners-and-use-matrix-vectors))

(t/deftest import-v3-repairs-combined-text-geometry-with-two-legacy-migrations-pending
  (assert-text-rectangle-repaired
   (th/create-profile* 1)
   omit-corners-and-use-matrix-vectors
   :migrations (disj fmg/available-migrations "legacy-25" "legacy-26")))

(defn- set-tiny-text-geometry
  [objects]
  (update objects geometry-text-id
          (fn [{:keys [x y selrect] :as text}]
            (let [width  0.00048828125
                  height 0.000244140625
                  right  (+ x width)
                  bottom (+ y height)]
              (assoc text
                     :width width
                     :height height
                     :selrect (assoc selrect :width width :height height :x2 right :y2 bottom)
                     :points [(gpt/point x y) (gpt/point right y)
                              (gpt/point right bottom) (gpt/point x bottom)])))))

(t/deftest import-v3-repairs-small-positive-text-rectangles-without-clamping
  (assert-text-rectangle-repaired
   (th/create-profile* 1)
   omit-json-rect-corners
   :update-objects set-tiny-text-geometry))

(t/deftest import-v3-corroborates-text-geometry-within-tolerance-without-rewriting-points
  (assert-text-rectangle-repaired
   (th/create-profile* 1)
   omit-json-rect-corners
   :update-objects
   #(-> %
        (update-in [geometry-text-id :x] + 0.0005)
        (update-in [geometry-text-id :points 1 :x] - 0.0008))))

(defn- assert-text-geometry-rejected
  [profile update-json expected-field & {:keys [preceding-file update-objects]
                                         :or {update-objects identity}}]
  (let [source     (prepare-page-geometry-file profile update-objects)
        control    (export-file source :preceding-file-id (:id preceding-file))
        file-entry (str "files/" (:id source) ".json")
        entry      (shape-entry-name (:id source) geometry-page-id geometry-text-id)
        malformed  (rewrite-geometry-bundle control {entry update-json})
        before     (get-project-file-ids profile)
        error      (binding [cf/flags (disj cf/flags :file-schema-validation)]
                     (try-import-files! (flow-import-cfg profile malformed)))
        paths      (into #{} (map :in) (get-in error [:app.common.schema/explain :errors]))
        prefix     [:pages-index geometry-page-id :objects geometry-text-id]]
    (t/is (= fmg/available-migrations
             (set (get (read-bundle-json-entry control file-entry) "migrations"))
             (set (get (read-bundle-json-entry malformed file-entry) "migrations"))))
    (when preceding-file
      (t/is (= [(str (:id preceding-file)) (str (:id source))]
               (mapv #(get % "id") (get (read-manifest malformed) "files")))))
    (t/is (= {:type :assertion :code :data-validation :hint "invalid file data"}
             (if (map? error) (select-keys error [:type :code :hint]) error)))
    (t/is (some #(= expected-field (get % (count prefix))) paths))
    (t/is (every? #(= prefix (vec (take (count prefix) %))) paths))
    (t/is (= before (get-project-file-ids profile)))
    paths))

(t/deftest import-v3-rejects-a-nonconvertible-page-matrix-with-complete-corners
  (assert-text-geometry-rejected (th/create-profile* 1) #(assoc % "transform" [1 0 0 1 0]) :transform))

(t/deftest import-v3-rejects-a-missing-text-rectangle
  (assert-text-geometry-rejected (th/create-profile* 1) #(dissoc % "selrect") :selrect))

(t/deftest import-v3-does-not-complete-a-partial-text-rectangle
  (assert-text-geometry-rejected (th/create-profile* 1) #(update % "selrect" dissoc "x2") :selrect))

(t/deftest import-v3-does-not-repair-corners-on-a-zero-width-text
  (assert-text-geometry-rejected
   (th/create-profile* 1)
   (fn [shape]
     (let [x (get shape "x")]
       (-> shape
           (omit-json-rect-corners)
           (assoc "width" 0)
           (assoc-in ["selrect" "width"] 0)
           (update "points" #(mapv (fn [point] (assoc point "x" x)) %)))))
   :selrect))

(t/deftest import-v3-does-not-repair-corners-when-text-and-rectangle-dimensions-differ
  (assert-text-geometry-rejected (th/create-profile* 1)
                                 #(assoc (omit-json-rect-corners %) "height" 123)
                                 :selrect))

(t/deftest import-v3-does-not-repair-corners-without-points
  (assert-text-geometry-rejected (th/create-profile* 1) #(dissoc (omit-json-rect-corners %) "points") :selrect))

(t/deftest import-v3-does-not-repair-corners-with-an-extra-point
  (assert-text-geometry-rejected (th/create-profile* 1)
                                 #(update (omit-json-rect-corners %) "points" (fn [points] (conj points (first points))))
                                 :selrect))

(t/deftest import-v3-does-not-repair-corners-with-reordered-points
  (assert-text-geometry-rejected (th/create-profile* 1) #(update (omit-json-rect-corners %) "points" (comp vec reverse)) :selrect))

(t/deftest import-v3-does-not-repair-tiny-text-corners-with-inverted-columns
  (assert-text-geometry-rejected
   (th/create-profile* 1)
   #(update (omit-json-rect-corners %) "points"
            (fn [[top-left top-right bottom-right bottom-left]]
              [top-right top-left bottom-left bottom-right]))
   :selrect
   :update-objects set-tiny-text-geometry))

(t/deftest import-v3-does-not-repair-tiny-text-corners-with-inverted-rows
  (assert-text-geometry-rejected
   (th/create-profile* 1)
   #(update (omit-json-rect-corners %) "points"
            (fn [[top-left top-right bottom-right bottom-left]]
              [bottom-left bottom-right top-right top-left]))
   :selrect
   :update-objects set-tiny-text-geometry))

(t/deftest import-v3-does-not-repair-corners-outside-point-tolerance
  (assert-text-geometry-rejected (th/create-profile* 1)
                                 #(update-in (omit-json-rect-corners %) ["points" 2 "y"] + 0.0011)
                                 :selrect))

(t/deftest import-v3-rejects-out-of-range-rectangle-inputs-through-file-validation
  (assert-text-geometry-rejected (th/create-profile* 1)
                                 #(-> %
                                      (omit-json-rect-corners)
                                      (assoc "x" Long/MAX_VALUE "width" 2)
                                      (update "selrect" assoc "x" Long/MAX_VALUE "width" 2))
                                 :selrect))

(t/deftest import-v3-does-not-repair-corners-with-a-nearly-identity-matrix
  (assert-text-geometry-rejected (th/create-profile* 1)
                                 #(assoc (omit-json-rect-corners %) "transformInverse" [1 0 0 1 0.0005 0])
                                 :selrect))

(t/deftest import-v3-does-not-repair-corners-on-a-rotated-text
  (assert-text-geometry-rejected (th/create-profile* 1) #(assoc (omit-json-rect-corners %) "rotation" 1) :selrect))

(t/deftest import-v3-does-not-repair-corners-on-a-flipped-text
  (assert-text-geometry-rejected (th/create-profile* 1) #(assoc (omit-json-rect-corners %) "flipY" true) :selrect))

(t/deftest import-v3-rolls-back-earlier-files-if-repair-leaves-another-schema-error
  (let [profile (th/create-profile* 1)
        valid   (prepare-page-geometry-file profile identity)
        paths   (assert-text-geometry-rejected profile
                                               #(assoc (omit-json-rect-corners %) "opacity" "invalid")
                                               :opacity
                                               :preceding-file valid)]
    (t/is (= #{[:pages-index geometry-page-id :objects geometry-text-id :opacity]} paths))))

(defn- prepare-geometry-component-bundle
  [source update-json]
  (let [control      (export-file source)
        component-id (uuid/custom 16 4)
        path         (str "files/" (:id source) "/components/" component-id ".json")
        text         (get-geometry-json control source geometry-text-id)
        component    {"id" (str component-id)
                      "name" "Geometry component"
                      "path" ""
                      "mainInstanceId" (str geometry-text-id)
                      "mainInstancePage" (str geometry-page-id)
                      "objects" {(str geometry-text-id) (update-json text)}}
        bundle       (rewrite-identity-zip control {} [[path (json/write-str component)]])]
    {:path bundle :component-id component-id}))

(t/deftest import-v3-decodes-matrix-vectors-in-component-objects
  (let [profile   (th/create-profile* 1)
        skew      [1 0 0.25 1 0 0]
        source    (prepare-page-geometry-file profile #(set-geometry-text-matrices % skew [1 0 -0.25 1 0 0]))
        {:keys [path component-id]}
        (prepare-geometry-component-bundle source #(assoc % "transform" skew))
        saved     (get-imported-geometry-file profile path)
        component (get-in saved [:data :components component-id :objects geometry-text-id])]
    (t/is (= (get-geometry-snapshot source) (get-geometry-snapshot saved)))
    (t/is (gmt/matrix? (:transform component)))
    (t/is (= (get-geometry-attrs (get (get-geometry-objects source) geometry-text-id))
             (get-geometry-attrs component)))))

(t/deftest import-v3-rejects-missing-text-corners-in-component-objects
  (let [profile        (th/create-profile* 1)
        source         (prepare-page-geometry-file profile identity)
        {:keys [path]} (prepare-geometry-component-bundle source omit-json-rect-corners)
        before         (get-project-file-ids profile)
        error          (try-import-files! (flow-import-cfg profile path))
        paths          (into #{} (map :in) (get-in error [:app.common.schema/explain :errors]))
        expected       (into #{} (map #(vector :objects geometry-text-id :selrect %))
                             [:x1 :y1 :x2 :y2])]
    (t/is (= :data-validation (:code error)))
    (t/is (= expected paths))
    (t/is (= before (get-project-file-ids profile)))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; FILES FROM BEFORE COMPONENTS V2
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- prepare-file-with-component
  "A simple file whose library holds a component, with the file's shape
  as its main."
  [profile idx]
  (let [file (prepare-simple-file profile idx)]
    (update-file!
     :file-id (:id file)
     :profile-id (:id profile)
     :revn 0
     :vern 0
     :changes
     [{:type :add-component
       :id (uuid/custom 5 3)
       :name "component"
       :path ""
       :main-instance-id (uuid/custom 2 1)
       :main-instance-page (uuid/custom 1 1)}])
    file))

(defn- drop-components-v2
  "Store the file without the `components/v2` feature, as a file from
  before components v2."
  [file-id]
  (th/db-exec! ["UPDATE file SET features = array_remove(features, 'components/v2') WHERE id = ?"
                file-id]))

(defn- export-package
  "A package of one file in the given binfile version."
  [version file-id]
  (let [output (tmp/tempfile :suffix ".penpot")]
    (case version
      1 (v1/export-files! (-> th/*system*
                              (assoc ::bfc/file-ids #{file-id})
                              (assoc ::bfc/embed-assets false)
                              (assoc ::bfc/include-libraries false))
                          output)
      3 (v3/export-files! (-> th/*system*
                              (assoc ::bfc/file-ids #{file-id})
                              (assoc ::bfc/export-type :detach-libraries)
                              (assoc ::bfc/output (io/output-stream output)))))
    output))

(defn- import-file
  "Import a package of the given binfile version into the default
  project of the profile; returns the ids of the imported files."
  [version profile input]
  (let [cfg (-> th/*system*
                (assoc ::bfc/project-id (:default-project-id profile))
                (assoc ::bfc/profile-id (:id profile))
                (assoc ::bfc/team-id (:default-team-id profile))
                (assoc ::bfc/input input))]
    (case version
      1 (:file-ids (v1/import-files! cfg))
      3 (:file-ids (v3/import-files! cfg)))))

(defn- import-error
  "The data of the error an import raises, or nil when it succeeds."
  [version profile input]
  (try
    (import-file version profile input)
    nil
    (catch clojure.lang.ExceptionInfo cause
      (ex-data cause))))

(defn- imported-features
  [file-id]
  (:features (bfc/get-file th/*system* file-id)))

(defn- check-import-of-components-v1-files
  [version]
  (let [profile (th/create-profile* 1)]

    (t/testing "a file without components/v2 that has a component is rejected"
      (let [file    (prepare-file-with-component profile 1)
            _       (drop-components-v2 (:id file))
            package (export-package version (:id file))
            before  (count (db/query th/*system* :file {:project-id (:default-project-id profile)}))
            error   (import-error version profile package)]
        (t/is (= :restriction (:type error)))
        (t/is (= :file-in-components-v1 (:code error)))
        (t/is (= before (count (db/query th/*system* :file {:project-id (:default-project-id profile)}))))))

    (t/testing "a file without components/v2 and without components is imported with it"
      (let [file    (prepare-simple-file profile 2)
            _       (drop-components-v2 (:id file))
            package (export-package version (:id file))
            [id]    (import-file version profile package)]
        (t/is (contains? (imported-features id) "components/v2"))))

    (t/testing "a file with components/v2 and a component is imported"
      (let [file    (prepare-file-with-component profile 3)
            package (export-package version (:id file))
            [id]    (import-file version profile package)]
        (t/is (contains? (imported-features id) "components/v2"))
        (t/is (some? (get-in (bfc/get-file th/*system* id :realize? true)
                             [:data :components (uuid/custom 5 3)])))))))

(t/deftest import-binfile-v1-rejects-components-v1-files
  (check-import-of-components-v1-files 1))

(t/deftest import-binfile-v3-rejects-components-v1-files
  (check-import-of-components-v1-files 3))

(t/deftest check-components-v2-looks-at-components-and-component-shapes
  (let [page-id  (uuid/custom 1 1)
        shape-id (uuid/custom 2 1)
        file     (fn [features shape components]
                   {:features features
                    :data {:pages [page-id]
                           :pages-index {page-id {:id page-id
                                                  :objects {shape-id (merge {:id shape-id} shape)}}}
                           :components components}})
        rejected? (fn [file]
                    (= :file-in-components-v1
                       (try
                         (bfc/check-components-v2 file)
                         nil
                         (catch clojure.lang.ExceptionInfo cause
                           (:code (ex-data cause))))))]

    (t/testing "a file without components/v2 is rejected when it has component data"
      (t/is (rejected? (file #{} {} {(uuid/custom 5 3) {:id (uuid/custom 5 3)}})))
      (t/is (rejected? (file #{} {:component-id (uuid/custom 5 3)} nil)))
      (t/is (rejected? (file #{} {:shape-ref (uuid/custom 2 2)} nil)))
      (t/is (rejected? (file #{} {:main-instance true} nil))))

    (t/testing "a file without components/v2 is rejected when it has graphics"
      (let [media-id (uuid/custom 6 1)]
        (t/is (rejected? (assoc-in (file #{} {} nil) [:data :media]
                                   {media-id {:id media-id :name "icon" :width 24 :height 24
                                              :mtype "image/svg+xml" :media-id (uuid/custom 6 2)}})))))

    (t/testing "a file without components/v2 and without component data takes the feature"
      (t/is (= #{"components/v2"}
               (:features (bfc/check-components-v2 (file #{} {} nil))))))

    (t/testing "a file with components/v2 is left as it is"
      (let [file (file #{"components/v2"} {:shape-ref (uuid/custom 2 2)} nil)]
        (t/is (= file (bfc/check-components-v2 file)))))))

(defn- swap-slot-library
  "A library, in the form files older than the `:swap-group` override
  have, whose :page main holds a copy of :card with its star swapped for
  :heart."
  []
  (-> (cthf/sample-file :library)
      (ctho/add-simple-component :star :star-main :star-rect)
      (ctho/add-simple-component :heart :heart-main :heart-rect)
      (ctho/add-simple-component :badge :badge-main :badge-rect)
      (ctho/add-frame :card-main)
      (cthc/instantiate-component :star :card-star :parent-label :card-main)
      (cthc/make-component :card :card-main)
      (ctho/add-frame :page-main)
      (cthc/instantiate-component :card :inner-copy
                                  :parent-label :page-main
                                  :children-labels [:inner-star])
      (cthc/make-component :page :page-main)
      (ctho/swap-component-in-shape :inner-star :heart :as-slot? true)))

(t/deftest import-converts-deferred-swap-slots-once-libraries-are-linked
  (cthi/reset-idmap!)
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        old-migs   (disj fmg/available-migrations "0045-convert-component-overrides")
        library    (swap-slot-library)
        ;; a file with a copy of :page whose star is swapped for :badge
        file       (-> (cthf/sample-file :file1)
                       (cthc/instantiate-component :page :outer-copy
                                                   :library library
                                                   :children-labels [:outer-inner :outer-star])
                       (ctho/swap-component-in-shape :outer-star :badge
                                                     :library library
                                                     :as-slot? true)
                       (assoc :project-id project-id)
                       (assoc :migrations old-migs))
        page-id    (-> file :data :pages first)]

    (db/tx-run! th/*system*
                (fn [cfg]
                  (binding [bfc/*state* (volatile! {:index {}})]
                    (bfc/insert-file! cfg (-> library
                                              (assoc :project-id project-id)
                                              (update :data cfcp/convert-swap-slots {})))

                    ;; the library is not linked yet: the swap is left as it is
                    (let [imported (bfc/process-imported-file cfg file)]
                      (bfc/insert-file! cfg imported)
                      (t/is (= #{(:id file)} (:deferred @bfc/*state*)))
                      (t/is (some? (-> imported :data :pages-index (get page-id) :objects
                                       (get (cthi/id :outer-star)) cfss/get-swap-slot))))

                    (db/insert! cfg :file-library-rel {:file-id (:id file)
                                                       :library-file-id (:id library)})
                    (bfc/convert-deferred-files cfg)

                    (let [head (-> (bfc/get-file cfg (:id file) :migrate? false :realize? true)
                                   :data :pages-index (get page-id) :objects
                                   (get (cthi/id :outer-star)))]
                      (t/is (= (cthi/id :inner-star) (:shape-ref head)))
                      (t/is (ctk/swapped? head))
                      (t/is (nil? (cfss/get-swap-slot head)))))))))

(t/deftest import-converts-deferred-old-swaps-and-flips-once-libraries-are-linked
  (cthi/reset-idmap!)
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        old-migs   (disj fmg/available-migrations
                         "0045-convert-component-overrides")
        library    (-> (cthf/sample-file :library)
                       (ctho/add-simple-component :star :star-main :star-rect)
                       (ctho/add-simple-component :heart :heart-main :heart-rect)
                       (ctho/add-frame :card-main)
                       (cthc/instantiate-component :star :card-star :parent-label :card-main)
                       (cthc/make-component :card :card-main))
        ;; a file with a copy of :card, with its own geometry, whose star is
        ;; swapped for :heart as files from before swap slots store it
        file       (-> (cthf/sample-file :file1)
                       (cthc/instantiate-component :card :copy
                                                   :library library
                                                   :children-labels [:copy-star])
                       (ctho/swap-component-in-shape :copy-star :heart :library library)
                       (cths/update-shape :copy-star :shape-ref (cthi/id :heart-main))
                       (cths/update-shape :copy-star :touched nil)
                       (cths/update-shape :copy :touched #{:geometry-group})
                       (assoc :project-id project-id)
                       (assoc :migrations old-migs))
        page-id    (-> file :data :pages first)
        state      (fn [file label]
                     (-> file :data :pages-index (get page-id) :objects (get (cthi/id label))
                         (select-keys [:shape-ref :touched])))]

    (db/tx-run! th/*system*
                (fn [cfg]
                  (binding [bfc/*state* (volatile! {:index {}})]
                    ;; stored in fragments, as the feature leaves it
                    (bfc/insert-file! cfg (-> library
                                              (assoc :project-id project-id)
                                              (update :features conj "fdata/pointer-map")))

                    ;; the library is not linked yet: the copy is left as it is
                    (let [imported (bfc/process-imported-file cfg file)]
                      (bfc/insert-file! cfg imported)
                      (t/is (= #{(:id file)} (:deferred @bfc/*state*)))
                      (t/is (= (state file :copy) (state imported :copy)))
                      (t/is (= (state file :copy-star) (state imported :copy-star))))

                    (db/insert! cfg :file-library-rel {:file-id (:id file)
                                                       :library-file-id (:id library)})
                    (bfc/convert-deferred-files cfg)

                    (let [file' (bfc/get-file cfg (:id file) :migrate? false :realize? true)]
                      (t/is (= {:shape-ref (cthi/id :card-star) :touched #{:swap-group}}
                               (state file' :copy-star)))
                      (t/is (= #{:geometry-group} (:touched (state file' :copy))))))))))

(t/deftest import-recomputes-deferred-text-overrides-once-libraries-are-linked
  (cthi/reset-idmap!)
  (let [profile    (th/create-profile* 1)
        project-id (:default-project-id profile)
        old-migs   (disj fmg/available-migrations "0045-convert-component-overrides")
        main       [[["Price: "] ["$10" {:weight 700}]]]
        library    (-> (cthf/sample-file :library)
                       (cthtx/add-text-component-with-copy main))
        ;; a file with a copy of the library's text, recolored, with the
        ;; style flag of older files
        file       (-> (cthf/sample-file :file1)
                       (cthc/instantiate-component :component1 :lib-copy
                                                   :library library
                                                   :children-labels [:lib-copy-text])
                       (cths/update-shape :lib-copy-text :content
                                          (cthtx/content [[["Price: " {:color :red}] ["$10" {:weight 700 :color :red}]]]))
                       (cths/update-shape :lib-copy-text :touched #{:content-group :text-content-attribute})
                       (assoc :project-id project-id)
                       (assoc :migrations old-migs))
        page-id    (-> file :data :pages first)
        touched    #(-> % :data :pages-index (get page-id) :objects (get (cthi/id :lib-copy-text)) :touched)]

    (db/tx-run! th/*system*
                (fn [cfg]
                  (binding [bfc/*state* (volatile! {:index {}})]
                    (bfc/insert-file! cfg (assoc library :project-id project-id))

                    ;; the library is not linked yet: the flag is left as it is
                    (let [imported (bfc/process-imported-file cfg file)]
                      (bfc/insert-file! cfg imported)
                      (t/is (= #{(:id file)} (:deferred @bfc/*state*)))
                      (t/is (= #{:content-group :text-content-attribute} (touched imported))))

                    (db/insert! cfg :file-library-rel {:file-id (:id file)
                                                       :library-file-id (:id library)})
                    (bfc/convert-deferred-files cfg)

                    (t/is (= #{:content-group :text-content-fills}
                             (touched (bfc/get-file cfg (:id file) :migrate? false :realize? true)))))))))

(defn- old-linked-files
  "A library and a file that uses it, as files from before the features of
  swaps, flips and text overrides store them. The file has a copy of :card
  with its own geometry and its star swapped with no slot, a copy of :page
  with its star swapped with a slot, and a recolored copy of :label."
  []
  (let [migrations (disj fmg/available-migrations
                         "0045-convert-component-overrides")
        named      (fn [file label]
                     (assoc-in file
                               [:data :pages-index (-> file :data :pages first)
                                :objects (cthi/id label) :name]
                               (name label)))
        old        (fn [file]
                     (-> file
                         (assoc :migrations migrations)))
        library    (-> (swap-slot-library)
                       (cthtx/add-text-component-with-copy [[["Price: "] ["$10" {:weight 700}]]])
                       (named :card-star)
                       (named :inner-star))
        file       (-> (cthf/sample-file :file1)
                       (cthc/instantiate-component :card :card-copy
                                                   :library library
                                                   :children-labels [:no-slot-swap])
                       (ctho/swap-component-in-shape :no-slot-swap :heart :library library)
                       (cths/update-shape :no-slot-swap :shape-ref (cthi/id :heart-main))
                       (cths/update-shape :no-slot-swap :touched nil)
                       (cths/update-shape :card-copy :touched #{:geometry-group})
                       (cthc/instantiate-component :page :page-copy
                                                   :library library
                                                   :children-labels [:page-inner :slot-swap])
                       (ctho/swap-component-in-shape :slot-swap :badge
                                                     :library library
                                                     :as-slot? true)
                       (cthc/instantiate-component :component1 :label-copy
                                                   :library library
                                                   :children-labels [:label-text])
                       (cths/update-shape :label-text :content
                                          (cthtx/content [[["Price: " {:color :red}] ["$10" {:weight 700 :color :red}]]]))
                       (cths/update-shape :label-text :touched #{:content-group :text-content-attribute})
                       (named :card-copy)
                       (named :no-slot-swap)
                       (named :slot-swap)
                       (named :label-text))]
    {:library (assoc (old library) :name "Library")
     :file (assoc (old file) :name "File")
     :migrations migrations}))

(defn- insert-old-linked-files
  [profile library-project-id]
  (cthi/reset-idmap!)
  (let [{:keys [library file] :as files} (old-linked-files)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (bfc/insert-file! cfg (assoc library :project-id library-project-id :is-shared true))
                  (bfc/insert-file! cfg (assoc file :project-id (:default-project-id profile)))
                  (db/insert! cfg :file-library-rel {:file-id (:id file)
                                                     :library-file-id (:id library)})))
    files))

(t/deftest ordinary-migration-uses-a-marked-library-without-migrating-it
  (let [profile   (th/create-profile* 1)
        {:keys [library file]} (insert-old-linked-files profile (:default-project-id profile))
        migration "0045-convert-component-overrides"]
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
    (t/is (empty? (th/db-query :file-migration {:file-id (:id file) :name migration})))
    (let [result (bfc/get-file th/*system* (:id file) :realize? true)
          page   (first (get-in result [:data :pages]))]
      (t/is (= #{:content-group :text-content-fills}
               (get-in result [:data :pages-index page :objects (cthi/id :label-text) :touched]))))
    (t/is (seq (th/db-query :file-migration {:file-id (:id file) :name migration})))
    (t/is (empty? (th/db-query :file-migration {:file-id (:id library) :name migration})))))

(defn- get-stored-migration-state
  [file-id]
  (db/tx-run! th/*system*
              (fn [cfg]
                {:data (db/exec! cfg ["SELECT id, encode(data, 'hex') AS data, storage_object_id
                                         FROM file_data WHERE file_id = ? ORDER BY id" file-id])
                 :migrations (db/exec! cfg ["SELECT * FROM file_migration WHERE file_id = ? ORDER BY name"
                                            file-id])})))

(t/deftest ordinary-migration-aborts-when-a-marked-library-changes-team
  (let [profile (th/create-profile* 1)
        project (th/create-project* 2 {:profile-id (:id profile) :team-id (:default-team-id profile)})
        team    (th/create-team* 2 {:profile-id (:id profile)})
        {:keys [library file]} (insert-old-linked-files profile (:id project))
        before  (get-stored-migration-state (:id file))
        resolve bfc/get-resolved-file-libraries]
    (th/db-update! :file {:deleted-at (ct/now)} {:id (:id library)})
    (t/is (seq (:data before)))
    (t/is (not-any? #(= "0045-convert-component-overrides" (:name %)) (:migrations before)))
    (with-redefs [bfc/get-resolved-file-libraries
                  (fn [cfg source]
                    (let [libs (resolve cfg source)]
                      (t/is (= "read committed" (:transaction-isolation
                                                 (db/exec-one! cfg ["SHOW transaction_isolation"]))))
                      (th/command-raw! {::th/type :move-project
                                        ::rpc/profile-id (:id profile)
                                        :project-id (:id project)
                                        :team-id (:id team)})
                      libs))]
      (t/is (thrown? java.sql.SQLTransientException (bfc/get-file th/*system* (:id file)))))
    (t/is (= (:id team) (:team-id (th/db-get :project {:id (:id project)}))))
    (t/is (empty? (th/db-query :file-library-rel {:file-id (:id file)})))
    (t/is (= before (get-stored-migration-state (:id file))))))

(t/deftest import-package-of-old-linked-files-converts-their-overrides
  (let [profile    (th/create-profile* 1)
        {:keys [library file migrations]} (insert-old-linked-files profile (:default-project-id profile))
        ;; written by a version that does not know the newer migrations
        package    (with-redefs [fmg/available-migrations migrations]
                     (export-file file :include-libraries true))
        file-ids   (import-bundle profile package)
        imported   (into {}
                         (map (fn [id]
                                (let [file (bfc/get-file th/*system* id :migrate? false :realize? true)]
                                  [(:name file) file])))
                         file-ids)
        file'      (get imported (:name file))
        library'   (get imported (:name library))
        shapes     (fn [file]
                     (-> file :data :pages-index vals first :objects vals))
        shape      (fn [name]
                     (d/seek #(= name (:name %)) (shapes file')))
        main-name  (fn [shape]
                     (:name (d/seek #(= (:shape-ref shape) (:id %)) (shapes library'))))]

    (t/is (= 2 (count imported)))
    (t/is (not= (:id file) (:id file')))
    (t/is (= [(:id library')]
             (map :library-file-id (th/db-query :file-library-rel {:file-id (:id file')}))))

    (t/testing "a swap with no slot is marked and points at the main it replaces"
      (t/is (= #{:swap-group} (:touched (shape "no-slot-swap"))))
      (t/is (= "card-star" (main-name (shape "no-slot-swap")))))

    (t/testing "a swap with a slot is marked and points at the main it replaces"
      (t/is (ctk/swapped? (shape "slot-swap")))
      (t/is (nil? (cfss/get-swap-slot (shape "slot-swap"))))
      (t/is (= "inner-star" (main-name (shape "slot-swap")))))

    (t/testing "a copy with its own geometry gets no flip override"
      (t/is (= #{:geometry-group} (:touched (shape "card-copy")))))

    (t/testing "a recolored text overrides its fills only"
      (t/is (= #{:content-group :text-content-fills} (:touched (shape "label-text")))))

    (t/testing "the files are valid"
      (t/is (empty? (cfv/validate-file file' {(:id library') library'})))
      (t/is (empty? (cfv/validate-file library' {}))))))

(defn- v1-rels-input
  "Build a minimal :v1/rels section body with the same writer the exporter
  uses."
  [rels]
  (let [baos (java.io.ByteArrayOutputStream.)
        out  (io/data-output-stream baos)]
    (binding [v1/*position* (atom 0)]
      (v1/write-obj! out rels))
    (io/input-stream (.toByteArray baos))))

(defn- read-v1-rels
  "Run the :v1/rels import section over `rels` with the package file ids
  and index already in the state."
  [rels files index]
  (let [input (v1-rels-input rels)]
    (db/tx-run! th/*system*
                (fn [system]
                  (let [cfg (assoc system
                                   ::bfc/timestamp (ct/now)
                                   ::bfc/input (io/data-input-stream input)
                                   ::v1/section :v1/rels)]
                    (binding [bfc/*state* (volatile! {:files files
                                                      :index index})
                              v1/*position* (atom 0)]
                      (v1/read-section cfg)))))))

(t/deftest import-v1-ignores-self-library-relation
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared true})
        id      (:id file)]
    (read-v1-rels [{:file-id id :library-file-id id}] [id] {id id})
    (t/is (empty? (th/db-query :file-library-rel {:file-id id})))
    (t/is (empty? (th/db-query :file-library-sync {:file-id id})))))

(t/deftest import-binfile-v1-ignores-unknown-relation-fields
  ;; Package maps can carry arbitrary keys. The v1 importer must choose
  ;; the columns of the insert, not accept them from the package.
  (let [profile        (th/create-profile* 1)
        file           (th/create-file* 1 {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)})
        library        (th/create-file* 2 {:profile-id (:id profile)
                                           :project-id (:default-project-id profile)
                                           :is-shared true})
        synced-at      (java.time.Instant/parse "2024-01-01T00:00:00Z")
        old-file-id    (uuid/random)
        old-library-id (uuid/random)]
    (read-v1-rels [{:file-id old-file-id
                    :library-file-id old-library-id
                    :synced-at synced-at
                    :unknown-field "ignored"
                    ["no_such_column" :injected] "ignored"}]
                  [old-file-id old-library-id]
                  {old-file-id (:id file)
                   old-library-id (:id library)})
    (let [rels (th/db-query :file-library-rel {:file-id (:id file)})]
      (t/is (= 1 (count rels)))
      (t/is (= (:id library) (:library-file-id (first rels))))
      (let [syncs (th/db-query :file-library-sync {:file-id (:id file)})]
        (t/is (= [[(:id library) synced-at]] (mapv (juxt :library-file-id :synced-at) syncs)))))))

(t/deftest import-binfile-v1-ignores-relation-file-outside-package
  ;; A relation whose file id is not part of the package must be ignored
  ;; even when its library id belongs to the package.
  (let [profile     (th/create-profile* 1)
        file        (th/create-file* 1 {:profile-id (:id profile)
                                        :project-id (:default-project-id profile)
                                        :is-shared true})
        [_ victim]  (prepare-victim-file 2)
        old-library-id (uuid/random)]
    (read-v1-rels [{:file-id (:id victim)
                    :library-file-id old-library-id
                    :synced-at (ct/now)}]
                  [old-library-id]
                  {old-library-id (:id file)})
    (t/is (empty? (th/db-query :file-library-rel {:file-id (:id victim)})))
    (t/is (empty? (th/db-query :file-library-rel {:library-file-id (:id file)})))
    (t/is (empty? (th/db-query :file-library-sync {:file-id (:id victim)})))))

(t/deftest import-binfile-v1-ignores-relation-library-outside-package
  ;; A relation whose library id is not part of the package must be ignored
  ;; even when its file id belongs to the package.
  (let [profile     (th/create-profile* 1)
        file        (th/create-file* 1 {:profile-id (:id profile)
                                        :project-id (:default-project-id profile)})
        [_ victim]  (prepare-victim-file 2)
        old-file-id (uuid/random)]
    (th/db-update! :file {:is-shared true} {:id (:id victim)})
    (read-v1-rels [{:file-id old-file-id
                    :library-file-id (:id victim)
                    :synced-at (ct/now)}]
                  [old-file-id]
                  {old-file-id (:id file)})
    (t/is (empty? (th/db-query :file-library-rel {:file-id (:id file)})))
    (t/is (empty? (th/db-query :file-library-rel {:library-file-id (:id victim)})))
    (t/is (empty? (th/db-query :file-library-sync {:file-id (:id file)})))
    (t/is (empty? (th/db-query :file-library-sync {:library-file-id (:id victim)})))))

(t/deftest import-binfile-v1-ignores-unknown-media-fields
  ;; Package maps can carry arbitrary keys. The v1 importer must choose
  ;; the columns of the insert, not accept them from the package.
  (let [profile     (th/create-profile* 1)
        file        (th/create-file* 1 {:profile-id (:id profile)
                                        :project-id (:default-project-id profile)})
        old-file-id (uuid/random)
        storage-id  (uuid/random)
        media-id    (uuid/random)
        media-item  {:id media-id
                     :file-id old-file-id
                     :deleted-at (ct/now)
                     :name "sample"
                     :width 10
                     :height 20
                     :mtype "image/png"
                     :is-local true
                     :media-id storage-id
                     :unknown-field "ignored"
                     ["no_such_column" :injected] "ignored"}]
    (read-v1-sobjects [{:id storage-id
                        :meta {:content-type "image/png"}
                        :blob (.getBytes "image" "UTF-8")}]
                      [media-item]
                      []
                      {old-file-id (:id file)})
    (let [row (first (th/db-query :file-media-object {:file-id (:id file)}))]
      (t/is (= media-id (:id row)))
      (t/is (= "sample" (:name row)))
      (t/is (= 10 (:width row)))
      (t/is (= 20 (:height row)))
      (t/is (nil? (:deleted-at row)))
      (t/is (some? (:media-id row))))))

(t/deftest import-binfile-v1-ignores-unknown-thumbnail-fields
  ;; Package maps can carry arbitrary keys. The v1 importer must choose
  ;; the columns of the insert, not accept them from the package.
  (let [profile     (th/create-profile* 1)
        file        (th/create-file* 1 {:profile-id (:id profile)
                                        :project-id (:default-project-id profile)})
        storage-id  (uuid/random)
        object-id   (str (:id file) "/" (uuid/random) "/" (uuid/random) "/frame")
        thumbnail   {:file-id (:id file)
                     :object-id object-id
                     :tag "frame"
                     :media-id storage-id
                     :unknown-field "ignored"
                     ["no_such_column" :injected] "ignored"}]
    (read-v1-sobjects [{:id storage-id
                        :meta {:content-type "image/png"}
                        :blob (.getBytes "image" "UTF-8")}]
                      []
                      [thumbnail]
                      {})
    (let [row (first (th/db-query :file-tagged-object-thumbnail {:file-id (:id file)}))]
      (t/is (= object-id (:object-id row)))
      (t/is (= "frame" (:tag row)))
      (t/is (some? (:media-id row))))))
