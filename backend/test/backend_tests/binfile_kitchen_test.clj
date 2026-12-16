;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.binfile-kitchen-test
  "Experiment file data in binfile v3 exports. Core doesn't call
  `app.binfile.kitchen`: these tests put its extensions where the woven
  tree does."
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.kitchen :as bkitchen]
   [app.binfile.v3 :as v3]
   [app.common.kitchen.installed :as installed]
   [app.common.schema :as sm]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.storage.tmp :as tmp]
   [backend-tests.helpers :as th]
   [clojure.java.io :as io]
   [clojure.test :as t])
  (:import
   java.util.zip.ZipFile))

(t/use-fixtures :once th/state-init)

(def ^:private attrs
  {:exp.notes/settings {:schema [:map
                                 [:id ::sm/uuid]
                                 [:modified-at ::ct/inst]
                                 [:mode :keyword]
                                 [:tags [:vector :string]]]}})

(def ^:private settings
  {:id (uuid/next)
   :modified-at (ct/inst "2026-01-02T03:04:05Z")
   :mode :exp.notes/rich
   :tags ["a" "b"]})

(defn- with-extensions
  "Runs `f` with binfile v3 extended as the woven tree extends it, for
  the file data attributes `attrs`."
  [f]
  (let [get-file       @#'v3/get-file
        export-file    @#'v3/export-file
        read-file-data @#'v3/read-file-data]
    (with-redefs [installed/experiments [{:id :notes :variants [{:id :default}]}]
                  v3/get-file          (bkitchen/extend-get-file get-file attrs)
                  v3/export-file       (bkitchen/extend-export-file export-file @#'v3/write-entry! attrs)
                  v3/read-file-data    (bkitchen/extend-read-file-data read-file-data
                                                                       @#'v3/get-zip-entry*
                                                                       @#'v3/read-entry
                                                                       attrs)]
      (f))))

(t/use-fixtures :each (fn [f] (th/database-reset #(with-extensions f))))

(defn- setup
  "A profile and a file of theirs whose data holds `data`."
  [data]
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [file (bfc/get-file cfg (:id file) :realize? true)]
                    (bfc/update-file! cfg (update file :data merge data)))))
    {:profile profile :file file}))

(defn- export-file
  [file]
  (let [output (tmp/tempfile :suffix ".zip")]
    (v3/export-files!
     (-> th/*system*
         (assoc ::bfc/file-ids #{(:id file)})
         (assoc ::bfc/output (io/output-stream output))))
    output))

(defn- import-file
  [profile output]
  (let [result (-> th/*system*
                   (assoc ::bfc/project-id (:default-project-id profile))
                   (assoc ::bfc/profile-id (:id profile))
                   (assoc ::bfc/team-id (:default-team-id profile))
                   (assoc ::bfc/input output)
                   (v3/import-files!))]
    (bfc/get-file th/*system* (first (:file-ids result)) :realize? true)))

(defn- get-entry-names
  [output]
  (with-open [zip (ZipFile. (.toFile ^java.nio.file.Path output))]
    (into #{} (map #(.getName ^java.util.zip.ZipEntry %)) (enumeration-seq (.entries zip)))))

(t/deftest an-experiment-file-attribute-travels-as-its-own-entry
  (let [{:keys [file]} (setup {:exp.notes/settings settings})
        output         (export-file file)]
    (t/is (contains? (get-entry-names output)
                     (str "files/" (:id file) "/exp/exp.notes/settings.json")))))

(t/deftest an-experiment-file-attribute-survives-export-and-import
  (let [{:keys [profile file]} (setup {:exp.notes/settings settings})
        imported               (import-file profile (export-file file))]
    (t/is (not= (:id file) (:id imported)))
    (t/is (= settings (get-in imported [:data :exp.notes/settings])))))

(t/deftest a-file-without-experiment-data-writes-no-entry
  (let [{:keys [profile file]} (setup {})
        output                 (export-file file)]
    (t/is (not-any? #(re-find #"/exp/" %) (get-entry-names output)))
    (t/is (not (contains? (:data (import-file profile output)) :exp.notes/settings)))))

(t/deftest an-undeclared-attribute-stays-out
  (let [{:keys [profile file]} (setup {:exp.other/thing 1})
        imported               (import-file profile (export-file file))]
    (t/is (not (contains? (:data imported) :exp.other/thing)))))

(t/deftest an-invalid-entry-stops-the-import
  (let [read-entry (fn [_ _ _] {:id "not a uuid"})
        read       (bkitchen/extend-read-file-data (fn [_ _ _] {:pages []})
                                                   (fn [_ path] path)
                                                   read-entry
                                                   attrs)]
    (t/is (thrown? clojure.lang.ExceptionInfo (read {} (uuid/next) nil)))))
