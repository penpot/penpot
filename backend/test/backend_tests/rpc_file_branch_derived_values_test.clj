;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns backend-tests.rpc-file-branch-derived-values-test
  "The backend cannot lay out a flex frame, so a merge, an apply, or an
  update that leaves a layout's children where one side placed them
  names the layout in its answer, for the editor to reflow."
  (:require
   [app.common.features :as cfeat]
   [app.common.files.branch-merge :as bm]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.rpc :as-alias rpc]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- update-file*
  [profile file-id changes]
  (let [f   (th/db-get :file {:id file-id})
        out (th/command! {::th/type :update-file
                          ::rpc/profile-id (:id profile)
                          :id file-id
                          :session-id (uuid/random)
                          :revn (:revn f)
                          :vern (:vern f)
                          :features cfeat/supported-features
                          :changes changes})]
    (t/is (nil? (:error out)))
    out))

(defn- add-child
  "The change adding a 30 px square at `x` to the flex frame `flex-id`."
  [page-id flex-id id x]
  {:type :add-obj :page-id page-id :id id :parent-id flex-id :frame-id flex-id
   :obj (cts/setup-shape {:id id :name (str "C" x) :type :rect
                          :x x :y 0 :width 30 :height 30
                          :parent-id flex-id :frame-id flex-id})})

(defn- setup*
  "A file holding a row flex frame with one child, and a branch of it."
  []
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        page-id (-> (th/command! {::th/type :get-file
                                  ::rpc/profile-id (:id profile)
                                  :id (:id file)})
                    :result :data :pages first)
        flex-id (uuid/random)]
    (update-file* profile (:id file)
                  [{:type :add-obj :page-id page-id :id flex-id
                    :parent-id uuid/zero :frame-id uuid/zero
                    :obj (cts/setup-shape {:id flex-id :name "F" :type :frame
                                           :x 0 :y 0 :width 200 :height 50
                                           :layout :flex :layout-flex-dir :row
                                           :layout-gap {:row-gap 0 :column-gap 10}
                                           :parent-id uuid/zero :frame-id uuid/zero})}
                   (add-child page-id flex-id (uuid/random) 0)])
    (let [branch (:result (th/command! {::th/type :create-file-branch
                                        ::rpc/profile-id (:id profile)
                                        :file-id (:id file)
                                        :name "layout"}))]
      {:profile profile :file file :page-id page-id :flex-id flex-id
       :branch-id (:id branch) :branch-file-id (:branch-file-id branch)})))

(t/deftest an-update-names-the-layout-both-sides-added-children-to
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile file page-id flex-id branch-id branch-file-id]} (setup*)]
      (update-file* profile (:id file) [(add-child page-id flex-id (uuid/random) 40)])
      (update-file* profile branch-file-id [(add-child page-id flex-id (uuid/random) 40)])
      (let [out (th/command! {::th/type :update-file-branch-from-source
                              ::rpc/profile-id (:id profile)
                              :branch-id branch-id})]
        (t/is (nil? (:error out)))
        (t/is (= :updated (-> out :result :status)))
        (t/is (= {page-id [flex-id]} (-> out :result :stale-layouts)))))))

(defn- two-children-one-left-out
  "The branch adds two children to the flex frame, and the exclusion set
  that leaves the first out."
  [{:keys [profile page-id flex-id branch-file-id]}]
  (let [left (uuid/random)]
    (update-file* profile branch-file-id [(add-child page-id flex-id left 40)
                                          (add-child page-id flex-id (uuid/random) 80)])
    #{(bm/change-key {:kind :shape :page-id page-id :id left})}))

(t/deftest a-merge-names-the-layout-an-exclusion-leaves-stale
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile page-id flex-id branch-id] :as setup} (setup*)
          excluded (two-children-one-left-out setup)
          out      (th/command! {::th/type :merge-file-branch
                                 ::rpc/profile-id (:id profile)
                                 :branch-id branch-id
                                 :excluded excluded})]
      (t/is (nil? (:error out)))
      (t/is (= :merged (-> out :result :status)))
      (t/is (= {page-id [flex-id]} (-> out :result :stale-layouts))))))

(t/deftest an-apply-names-the-layout-an-exclusion-leaves-stale
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile page-id flex-id branch-id] :as setup} (setup*)
          excluded (two-children-one-left-out setup)
          out      (th/command! {::th/type :apply-file-branch
                                 ::rpc/profile-id (:id profile)
                                 :branch-id branch-id
                                 :excluded excluded})]
      (t/is (nil? (:error out)))
      (t/is (= :applied (-> out :result :status)))
      (t/is (= {page-id [flex-id]} (-> out :result :stale-layouts))))))

(t/deftest a-merge-that-leaves-no-layout-stale-answers-without-the-key
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile page-id flex-id branch-id branch-file-id]} (setup*)]
      (update-file* profile branch-file-id [(add-child page-id flex-id (uuid/random) 40)])
      (let [out (th/command! {::th/type :merge-file-branch
                              ::rpc/profile-id (:id profile)
                              :branch-id branch-id})]
        (t/is (= :merged (-> out :result :status)))
        (t/is (not (contains? (:result out) :stale-layouts)))))))
