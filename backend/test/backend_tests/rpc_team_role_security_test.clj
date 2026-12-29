;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-team-role-security-test
  (:require
   [app.rpc :as-alias rpc]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(t/deftest demoted-file-creator-keeps-read-but-loses-edit
  (let [owner  (th/create-profile* 1 {:is-active true})
        editor (th/create-profile* 2 {:is-active true})
        team   (th/create-team* 1 {:profile-id (:id owner)})]

    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})

    (let [project (th/create-project* 1 {:profile-id (:id owner)
                                         :team-id (:id team)})
          file    (th/create-file* 1 {:profile-id (:id editor)
                                      :project-id (:id project)})]

      (t/testing "the creator can rename the file before demotion"
        (let [out (th/command! {::th/type :rename-file
                                ::rpc/profile-id (:id editor)
                                :id (:id file)
                                :name "renamed"})]
          (t/is (th/success? out))))

      (t/testing "demote the creator to viewer"
        (let [out (th/command! {::th/type :update-team-member-role
                                ::rpc/profile-id (:id owner)
                                :team-id (:id team)
                                :member-id (:id editor)
                                :role :viewer})]
          (t/is (th/success? out))))

      (t/testing "the demoted creator keeps read access with viewer permissions"
        (let [out (th/command! {::th/type :get-file-summary
                                ::rpc/profile-id (:id editor)
                                :id (:id file)})]
          (t/is (th/success? out)))
        (let [out (th/command! {::th/type :get-file
                                ::rpc/profile-id (:id editor)
                                :id (:id file)
                                :components-v2 true})]
          (t/is (th/success? out))
          (t/is (= {:is-owner false
                    :is-admin false
                    :can-edit false
                    :can-read true}
                   (select-keys (get-in out [:result :permissions])
                                [:is-owner :is-admin :can-edit :can-read])))))

      (t/testing "the demoted creator cannot edit or delete the file"
        (let [out   (th/command! {::th/type :rename-file
                                  ::rpc/profile-id (:id editor)
                                  :id (:id file)
                                  :name "renamed-again"})
              error (:error out)]
          (t/is (th/ex-info? error))
          (t/is (th/ex-of-type? error :not-found)))
        (let [out   (th/command! {::th/type :delete-file
                                  ::rpc/profile-id (:id editor)
                                  :id (:id file)})
              error (:error out)]
          (t/is (th/ex-info? error))
          (t/is (th/ex-of-type? error :not-found))))

      (t/testing "the creator row keeps its owner flags after demotion"
        (let [rows (th/db-query :file-profile-rel
                                {:file-id (:id file)
                                 :profile-id (:id editor)})
              row  (first rows)]
          (t/is (= 1 (count rows)))
          (t/is (true? (:is-owner row)))
          (t/is (true? (:is-admin row)))
          (t/is (true? (:can-edit row)))))

      (t/testing "promoting the member back to editor restores the edit"
        (let [out (th/command! {::th/type :update-team-member-role
                                ::rpc/profile-id (:id owner)
                                :team-id (:id team)
                                :member-id (:id editor)
                                :role :editor})]
          (t/is (th/success? out)))
        (let [out (th/command! {::th/type :rename-file
                                ::rpc/profile-id (:id editor)
                                :id (:id file)
                                :name "renamed-again"})]
          (t/is (th/success? out)))
        (let [out (th/command! {::th/type :get-file
                                ::rpc/profile-id (:id editor)
                                :id (:id file)
                                :components-v2 true})]
          (t/is (th/success? out))
          (t/is (= {:is-owner true
                    :is-admin true
                    :can-edit true}
                   (select-keys (get-in out [:result :permissions])
                                [:is-owner :is-admin :can-edit]))))))))

(t/deftest demoted-project-creator-cannot-edit-project-or-project-files
  (let [owner  (th/create-profile* 1 {:is-active true})
        editor (th/create-profile* 2 {:is-active true})
        team   (th/create-team* 1 {:profile-id (:id owner)})]

    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})

    (let [project (th/create-project* 1 {:profile-id (:id editor)
                                         :team-id (:id team)})
          file    (th/create-file* 1 {:profile-id (:id owner)
                                      :project-id (:id project)})]

      (t/testing "the creator can rename the project and the file before demotion"
        (let [out (th/command! {::th/type :rename-project
                                ::rpc/profile-id (:id editor)
                                :id (:id project)
                                :name "renamed-project"})]
          (t/is (th/success? out)))
        (let [out (th/command! {::th/type :rename-file
                                ::rpc/profile-id (:id editor)
                                :id (:id file)
                                :name "renamed-file"})]
          (t/is (th/success? out))))

      (t/testing "demote the creator to viewer"
        (let [out (th/command! {::th/type :update-team-member-role
                                ::rpc/profile-id (:id owner)
                                :team-id (:id team)
                                :member-id (:id editor)
                                :role :viewer})]
          (t/is (th/success? out))))

      (t/testing "the demoted creator keeps read access"
        (let [out (th/command! {::th/type :get-project
                                ::rpc/profile-id (:id editor)
                                :id (:id project)})]
          (t/is (th/success? out)))
        (let [out (th/command! {::th/type :get-file-summary
                                ::rpc/profile-id (:id editor)
                                :id (:id file)})]
          (t/is (th/success? out))))

      (t/testing "the demoted creator cannot edit or delete the project"
        (let [out   (th/command! {::th/type :rename-project
                                  ::rpc/profile-id (:id editor)
                                  :id (:id project)
                                  :name "renamed-again"})
              error (:error out)]
          (t/is (th/ex-info? error))
          (t/is (th/ex-of-type? error :not-found)))
        (let [out   (th/command! {::th/type :delete-project
                                  ::rpc/profile-id (:id editor)
                                  :id (:id project)})
              error (:error out)]
          (t/is (th/ex-info? error))
          (t/is (th/ex-of-type? error :not-found))))

      (t/testing "the demoted creator cannot edit files or create files in the project"
        (let [out   (th/command! {::th/type :rename-file
                                  ::rpc/profile-id (:id editor)
                                  :id (:id file)
                                  :name "renamed-file-again"})
              error (:error out)]
          (t/is (th/ex-info? error))
          (t/is (th/ex-of-type? error :not-found)))
        (let [out   (th/command! {::th/type :create-file
                                  ::rpc/profile-id (:id editor)
                                  :project-id (:id project)
                                  :name "new-file"
                                  :is-shared false})
              error (:error out)]
          (t/is (th/ex-info? error))
          (t/is (th/ex-of-type? error :not-found))))

      (t/testing "the creator row keeps its owner flags after demotion"
        (let [rows (th/db-query :project-profile-rel
                                {:project-id (:id project)
                                 :profile-id (:id editor)})
              row  (first rows)]
          (t/is (= 1 (count rows)))
          (t/is (true? (:is-owner row)))
          (t/is (true? (:is-admin row)))
          (t/is (true? (:can-edit row)))))

      (t/testing "promoting the member back to editor restores the edit"
        (let [out (th/command! {::th/type :update-team-member-role
                                ::rpc/profile-id (:id owner)
                                :team-id (:id team)
                                :member-id (:id editor)
                                :role :editor})]
          (t/is (th/success? out)))
        (let [out (th/command! {::th/type :rename-project
                                ::rpc/profile-id (:id editor)
                                :id (:id project)
                                :name "renamed-again"})]
          (t/is (th/success? out)))))))

(t/deftest demotion-removes-created-project-from-editable-lists
  (let [owner  (th/create-profile* 1 {:is-active true})
        editor (th/create-profile* 2 {:is-active true})
        team   (th/create-team* 1 {:profile-id (:id owner)})]

    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})

    (let [project (th/create-project* 1 {:profile-id (:id editor)
                                         :team-id (:id team)})
          file    (th/create-file* 1 {:profile-id (:id owner)
                                      :project-id (:id project)
                                      :name "demotion-searchable-file"})]

      (t/testing "before demotion the project and file are listed as editable"
        (let [out (th/command! {::th/type :get-all-projects
                                ::rpc/profile-id (:id editor)})]
          (t/is (th/success? out))
          (t/is (some #(= (:id project) (:id %)) (:result out))))
        (let [out (th/command! {::th/type :search-files
                                ::rpc/profile-id (:id editor)
                                :team-id (:id team)
                                :search-term "demotion-searchable"})]
          (t/is (th/success? out))
          (t/is (some #(= (:id file) (:id %)) (:result out)))))

      (t/testing "demote the creator to viewer"
        (let [out (th/command! {::th/type :update-team-member-role
                                ::rpc/profile-id (:id owner)
                                :team-id (:id team)
                                :member-id (:id editor)
                                :role :viewer})]
          (t/is (th/success? out))))

      (t/testing "the project and file disappear from editable lists"
        (let [out (th/command! {::th/type :get-all-projects
                                ::rpc/profile-id (:id editor)})]
          (t/is (th/success? out))
          (t/is (not-any? #(= (:id project) (:id %)) (:result out))))
        (let [out (th/command! {::th/type :search-files
                                ::rpc/profile-id (:id editor)
                                :team-id (:id team)
                                :search-term "demotion-searchable"})]
          (t/is (th/success? out))
          (t/is (empty? (:result out))))))))
