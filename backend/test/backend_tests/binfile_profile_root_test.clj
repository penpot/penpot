;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.binfile-profile-root-test
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.v3 :as v3]
   [app.common.features :as cfeat]
   [app.common.files.changes-builder :as pcb]
   [app.common.time :as ct]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.nitrate :as nitrate]
   [app.rpc :as-alias rpc]
   [app.storage.tmp :as tmp]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [datoteka.io :as io]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- assert-hidden-tokens-source-rejected
  [organization-owner?]
  (let [owner   (th/create-profile* 1 {:is-active true})
        reader  (if organization-owner? (th/create-profile* 2 {:is-active true}) owner)
        source  (th/create-file* 1 {:profile-id (:id owner) :project-id (:default-project-id owner)})
        file    (th/create-file* 2 {:profile-id (:id reader) :project-id (:default-project-id reader)})
        changes (-> (pcb/empty-changes nil)
                    (pcb/with-library-data (:data file))
                    (pcb/set-tokens-source (:id source))
                    :redo-changes)
        update  (th/command! {::th/type :update-file-v2 ::rpc/profile-id (:id reader)
                              :id (:id file) :session-id (uuid/random)
                              :revn 0 :vern 0 :features cfeat/supported-features
                              :commits [(th/editor-commit changes)]})
        output  (tmp/tempfile :suffix ".zip")]
    (t/is (th/success? update))
    (th/db-update! :profile {:deleted-at (ct/now)} {:id (:id owner)})
    (t/is (some? (:deleted-at (th/db-get :profile {:id (:id owner)} {::db/remove-deleted false}))))
    (t/is (nil? (:deleted-at (th/db-get :team {:id (:default-team-id owner)} {::db/remove-deleted false}))))
    (let [error (with-redefs [nitrate/organization-owner-of-team? (constantly organization-owner?)]
                  (try
                    (v3/export-files! (assoc th/*system*
                                             ::bfc/file-ids #{(:id file)}
                                             ::bfc/profile-id (:id reader)
                                             ::bfc/export-type :link-later
                                             ::bfc/output (io/output-stream output)))
                    nil
                    (catch clojure.lang.ExceptionInfo cause cause)))]
      (t/is (= :not-found (:type (ex-data error)))))))

(t/deftest export-rejects-hidden-tokens-source-for-member
  (assert-hidden-tokens-source-rejected false))

(t/deftest export-rejects-hidden-tokens-source-for-organization-owner
  (assert-hidden-tokens-source-rejected true))

(t/deftest merge-libraries-ignores-invalid-legacy-edges
  (let [owner   (th/create-profile* 1 {:is-active true})
        other   (th/create-profile* 2 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id owner) :project-id (:default-project-id owner)})
        valid   (th/create-file* 2 {:profile-id (:id owner) :project-id (:default-project-id owner) :is-shared true})
        private (th/create-file* 3 {:profile-id (:id owner) :project-id (:default-project-id owner)})
        foreign (th/create-file* 4 {:profile-id (:id other) :project-id (:default-project-id other) :is-shared true})
        page-id (first (get-in file [:data :pages]))
        assets  (mapv (fn [library name] {:library library :name name
                                          :color-id (uuid/random) :shape-id (uuid/random)})
                      [valid private foreign] ["Valid" "Private" "Foreign"])
        output  (tmp/tempfile :suffix ".zip")]
    (doseq [{:keys [library name color-id]} assets]
      (let [result (th/command! {::th/type :update-file-v2 ::rpc/profile-id
                                 (if (= (:id library) (:id foreign)) (:id other) (:id owner))
                                 :id (:id library) :session-id (uuid/random)
                                 :revn 0 :vern 0 :features cfeat/supported-features
                                 :commits [(th/editor-commit [{:type :add-color
                                                               :color {:id color-id :name name :color "#abcdef" :opacity 1}}])]})]
        (t/is (th/success? result)))
      (db/insert! th/*system* :file-library-rel
                  {:file-id (:id file) :library-file-id (:id library)}))
    (let [changes (mapv (fn [{:keys [library color-id shape-id]}]
                          {:type :add-obj :page-id page-id :id shape-id
                           :parent-id uuid/zero :frame-id uuid/zero :components-v2 true
                           :obj (cts/setup-shape
                                 {:id shape-id :name "Rect" :frame-id uuid/zero
                                  :parent-id uuid/zero :type :rect
                                  :fills [{:fill-color "#abcdef" :fill-opacity 1
                                           :fill-color-ref-id color-id
                                           :fill-color-ref-file (:id library)}]})})
                        assets)
          result  (th/command! {::th/type :update-file-v2 ::rpc/profile-id (:id owner)
                                :id (:id file) :session-id (uuid/random)
                                :revn 0 :vern 0 :features cfeat/supported-features
                                :commits [(th/editor-commit changes)]})]
      (t/is (th/success? result)))
    (v3/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                             ::bfc/profile-id (:id owner)
                             ::bfc/export-type :merge-libraries
                             ::bfc/output (io/output-stream output)))
    (let [result   (v3/import-files! (assoc th/*system*
                                            ::bfc/project-id (:default-project-id owner)
                                            ::bfc/team-id (:default-team-id owner)
                                            ::bfc/profile-id (:id owner)
                                            ::bfc/input output))
          imported (bfc/get-file th/*system* (first (:file-ids result)) :realize? true)
          names    (into #{} (map :name) (vals (get-in imported [:data :colors])))]
      (t/is (= #{"Valid"} names))
      (doseq [{:keys [library shape-id]} (rest assets)]
        (t/is (= (:id library)
                 (get-in imported [:data :pages-index page-id :objects shape-id
                                   :fills 0 :fill-color-ref-file])))))
    (doseq [{:keys [library]} assets]
      (t/is (some? (th/db-get :file-library-rel
                              {:file-id (:id file) :library-file-id (:id library)}))))))

(t/deftest merge-libraries-does-not-traverse-invalid-intermediates
  (let [owner       (th/create-profile* 1 {:is-active true})
        other       (th/create-profile* 2 {:is-active true})
        file        (th/create-file* 1 {:profile-id (:id owner) :project-id (:default-project-id owner)})
        private     (th/create-file* 2 {:profile-id (:id owner) :project-id (:default-project-id owner)})
        foreign     (th/create-file* 3 {:profile-id (:id other) :project-id (:default-project-id other) :is-shared true})
        local-leaf  (th/create-file* 4 {:profile-id (:id owner) :project-id (:default-project-id owner) :is-shared true})
        remote-leaf (th/create-file* 5 {:profile-id (:id other) :project-id (:default-project-id other) :is-shared true})
        page-id     (first (get-in file [:data :pages]))
        branches    [{:middle private :leaf local-leaf :profile owner :name "Private descendant"
                      :color-id (uuid/random) :shape-id (uuid/random)}
                     {:middle foreign :leaf remote-leaf :profile other :name "Foreign descendant"
                      :color-id (uuid/random) :shape-id (uuid/random)}]
        output      (tmp/tempfile :suffix ".zip")]
    (doseq [{:keys [middle leaf profile name color-id]} branches]
      (let [result (th/command! {::th/type :update-file-v2 ::rpc/profile-id (:id profile)
                                 :id (:id leaf) :session-id (uuid/random)
                                 :revn 0 :vern 0 :features cfeat/supported-features
                                 :commits [(th/editor-commit [{:type :add-color
                                                               :color {:id color-id :name name :color "#abcdef" :opacity 1}}])]})]
        (t/is (th/success? result)))
      (db/insert! th/*system* :file-library-rel
                  {:file-id (:id file) :library-file-id (:id middle)})
      (db/insert! th/*system* :file-library-rel
                  {:file-id (:id middle) :library-file-id (:id leaf)})
      (t/is (contains? (:file-ids (bfc/get-export-graph th/*system* #{(:id middle)}))
                       (:id leaf))))
    (let [changes (mapv (fn [{:keys [leaf color-id shape-id]}]
                          {:type :add-obj :page-id page-id :id shape-id
                           :parent-id uuid/zero :frame-id uuid/zero :components-v2 true
                           :obj (cts/setup-shape
                                 {:id shape-id :name "Rect" :frame-id uuid/zero
                                  :parent-id uuid/zero :type :rect
                                  :fills [{:fill-color "#abcdef" :fill-opacity 1
                                           :fill-color-ref-id color-id
                                           :fill-color-ref-file (:id leaf)}]})})
                        branches)
          result  (th/command! {::th/type :update-file-v2 ::rpc/profile-id (:id owner)
                                :id (:id file) :session-id (uuid/random)
                                :revn 0 :vern 0 :features cfeat/supported-features
                                :commits [(th/editor-commit changes)]})]
      (t/is (th/success? result)))
    (v3/export-files! (assoc th/*system* ::bfc/file-ids #{(:id file)}
                             ::bfc/profile-id (:id owner)
                             ::bfc/export-type :merge-libraries
                             ::bfc/output (io/output-stream output)))
    (let [result   (v3/import-files! (assoc th/*system*
                                            ::bfc/project-id (:default-project-id owner)
                                            ::bfc/team-id (:default-team-id owner)
                                            ::bfc/profile-id (:id owner)
                                            ::bfc/input output))
          imported (bfc/get-file th/*system* (first (:file-ids result)) :realize? true)]
      (t/is (empty? (get-in imported [:data :colors])))
      (doseq [{:keys [leaf shape-id]} branches]
        (t/is (= (:id leaf)
                 (get-in imported [:data :pages-index page-id :objects shape-id
                                   :fills 0 :fill-color-ref-file])))))))
