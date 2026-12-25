;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns backend-tests.file-revision-test
  "The canonical commits stored for each revision written by a save.

  A revision keeps its metadata row in `file_change` and its content in a
  `file_data` row of type `revision` that shares the id and the deletion
  schedule. The payload holds the accepted commits without inverses;
  `file_change.changes` keeps their flat redo for the readers deployed today."
  (:require
   [app.common.features :as cfeat]
   [app.common.files.revision-commits :as rc]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.http.errors :as errors]
   [app.msgbus :as mbus]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.files-update :as files-update]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [yetti.response :as yres]))

(defn- with-validation
  [f]
  (with-redefs [cf/flags (conj cf/flags :file-validation :file-schema-validation)]
    (f)))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset with-validation)

(defn- update-file
  [type profile-id file-id params]
  (th/command! (merge {::th/type type
                       ::rpc/profile-id profile-id
                       :id file-id
                       :session-id (uuid/random)
                       :revn 0
                       :vern 0
                       :features cfeat/supported-features}
                      params)))

(defn- add-page-commit
  [page-id name]
  (th/editor-commit [{:type :add-page :id page-id :name name}]))

(defn- stored-commit
  [{:keys [commit-id base-revn undo-group tags changes] :or {tags []}}]
  {:id commit-id :base-revn base-revn :undo-group undo-group :tags tags :redo-changes changes})

(defn- set-parent
  [page-id shape-id parent-id]
  {:type :mod-obj
   :page-id page-id
   :id shape-id
   :operations [{:type :set :attr :parent-id :val parent-id}]})

(defn- revision-rows
  [file-id]
  (th/db-query :file-change {:file-id file-id :kind 2} {::db/remove-deleted false}))

(defn- revision-row
  [file-id revn]
  (th/db-get :file-change {:file-id file-id :branch-id uuid/zero :kind 2 :revn revn}
             {::db/remove-deleted false}))

(defn- payload-row
  [file-id revision-id]
  (th/db-get :file-data
             {:file-id file-id :id revision-id :type "revision"}
             {::db/remove-deleted false}))

(defn- get-payload
  [row]
  (blob/decode (:data (payload-row (:file-id row) (:id row)))))

(defn- assert-projection
  [row expected-redo]
  (let [projected (into [] (mapcat :redo-changes) (:commits (get-payload row)))]
    (t/is (= expected-redo projected (blob/decode (:changes row))))
    (t/is (= (vec (blob/encode expected-redo)) (vec (:changes row))))))

(defn- create-file
  []
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    [profile file]))

(defn- assert-no-revision
  [file-id]
  (let [revisions (revision-rows file-id)
        payloads  (th/db-query :file-data {:file-id file-id :type "revision"}
                               {::db/remove-deleted false})]
    (t/is (= [0] (mapv :revn revisions)))
    (t/is (= (mapv :id revisions) (mapv :id payloads)))
    (t/is (= 0 (:revn (th/db-get :file {:id file-id}))))))

(t/deftest invalid-internal-revision-aborts-the-save-without-exposing-the-payload
  (let [[profile file] (create-file)
        file-id        (:id file)
        commit         (add-page-commit (uuid/next) "Private page name")
        build-commit   @#'files-update/revision-commit
        messages       (atom [])
        out            (with-redefs-fn
                         {#'files-update/revision-commit (fn [params]
                                                           (assoc (build-commit params) :extra true))
                          #'mbus/pub! (fn [_ & {:keys [message]}]
                                        (swap! messages conj message))}
                         #(update-file :update-file-v2 (:id profile) file-id
                                       {:commits [commit]}))
        error          (:error out)]
    (t/is (= {:type :internal
              :code :invalid-revision-payload
              :hint "Invalid file revision payload"}
             (ex-data error)))
    (when error
      (let [response (errors/handle error {})]
        (t/is (= 500 (::yres/status response)))
        (t/is (= {:type :server-error
                  :code :invalid-revision-payload
                  :hint "Invalid file revision payload"}
                 (::yres/body response)))))
    (t/is (empty? @messages))
    (assert-no-revision file-id)))
(t/deftest stores-the-original-bases-and-commit-metadata-without-an-inverse
  (let [[profile file] (create-file)
        _              (update-file :update-file-v2 (:id profile) (:id file)
                                    {:commits [(add-page-commit (uuid/next) "initial")]})
        commit-1       (assoc (add-page-commit (uuid/next) "one")
                              :undo-group (uuid/next) :tags rc/editor-tags)
        ;; The string is coerced as usual for RPC integers; this base is
        ;; newer than the cursor but not newer than the locked file.
        commit-2       (assoc (add-page-commit (uuid/next) "two") :base-revn "1")
        out            (update-file :update-file-v2 (:id profile) (:id file)
                                    {:commits [commit-1 commit-2]})
        revision       (revision-row (:id file) 2)
        payload        (payload-row (:id file) (:id revision))
        redo           (into (:changes commit-1) (:changes commit-2))]

    (t/is (nil? (:error out)))
    (t/is (= uuid/zero (:branch-id revision)))
    (t/is (some? payload))

    (t/testing "the payload shares the id of the revision and carries no date"
      (t/is (= (:id revision) (:id payload)))
      (t/is (nil? (:deleted-at revision)))
      (t/is (nil? (:deleted-at payload))))

    (t/is (= {:commits (mapv stored-commit [commit-1 (assoc commit-2 :base-revn 1)])}
             (blob/decode (:data payload))))
    (assert-projection revision redo)))

(t/deftest stores-only-the-accepted-prefix-in-a-partial-save
  (let [[profile file] (create-file)
        file-id        (:id file)
        page-id        (first (get-in file [:data :pages]))
        shape-a        (uuid/next)
        shape-b        (uuid/next)
        commit-1       (assoc (th/editor-commit [(th/add-rect-change page-id shape-a)
                                                 (th/add-rect-change page-id shape-b)])
                              :tags [:derived/reflow] :undo-group (uuid/next))
        commit-2       (add-page-commit (uuid/next) "accepted page")
        commit-3       (th/editor-commit [(set-parent page-id shape-a (uuid/next))])
        ;; The same id on both sides of the cut must not affect the selection.
        commit-4       (assoc (add-page-commit (uuid/next) "rejected page")
                              :commit-id (:commit-id commit-1))
        out            (update-file :update-file-v2 (:id profile) file-id
                                    {:commits [commit-1 commit-2 commit-3 commit-4]})
        rejected       (-> out :result :rejected)
        revision       (revision-row file-id 1)
        redo           (into (:changes commit-1) (:changes commit-2))]
    (t/is (th/success? out))
    (t/is (= [(:commit-id commit-3) (:commit-id commit-4)] (:commit-ids rejected)))
    (t/is (= :referential-integrity (get-in rejected [:error :code])))
    (t/is (= {:commits (mapv stored-commit [commit-1 commit-2])} (get-payload revision)))
    (assert-projection revision redo)
    (t/is (every? #(not= (:id revision) (:commit-id %)) [commit-1 commit-2]))))

(t/deftest stores-all-commits-when-a-later-commit-corrects-an-earlier-one
  (let [[profile file] (create-file)
        file-id        (:id file)
        page-id        (first (get-in file [:data :pages]))
        shape-id       (uuid/next)
        commit-1       (th/editor-commit [(th/add-rect-change page-id shape-id)
                                          (set-parent page-id shape-id (uuid/next))])
        commit-2       (th/editor-commit [(set-parent page-id shape-id uuid/zero)])
        out            (update-file :update-file-v2 (:id profile) file-id
                                    {:commits [commit-1 commit-2]})
        revision       (revision-row file-id 1)]
    (t/is (th/success? out))
    (t/is (nil? (get-in out [:result :rejected])))
    (t/is (= {:commits (mapv stored-commit [commit-1 commit-2])} (get-payload revision)))
    (assert-projection revision (into (:changes commit-1) (:changes commit-2)))))

(t/deftest writes-no-revision-when-the-first-commit-is-rejected
  (let [[profile file] (create-file)
        file-id        (:id file)
        page-id        (first (get-in file [:data :pages]))
        shape-id       (uuid/next)
        commit-1       (th/editor-commit [(th/add-rect-change page-id shape-id)
                                          (set-parent page-id shape-id (uuid/next))])
        commit-2       (add-page-commit (uuid/next) "rejected page")
        messages       (atom [])
        out            (with-redefs [mbus/pub! (fn [_ & {:keys [message]}]
                                                 (swap! messages conj message))]
                         (update-file :update-file-v2 (:id profile) file-id
                                      {:commits [commit-1 commit-2]}))
        rejected       (-> out :result :rejected)]
    (t/is (th/success? out))
    (t/is (= [(:commit-id commit-1) (:commit-id commit-2)] (:commit-ids rejected)))
    (t/is (= :referential-integrity (get-in rejected [:error :code])))
    (t/is (empty? @messages))
    (assert-no-revision file-id)))
