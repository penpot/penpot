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
   [app.features.file-branches :as fbranches]
   [app.features.file-changes :as fchanges]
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

(defn- legacy-group
  [{:keys [commit-id changes]}]
  {:commit-id commit-id :changes changes :hint-origin :workspace/rename})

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
  "The unlabeled rows are revisions, not snapshots."
  [file-id]
  (->> (th/db-query :file-change {:file-id file-id} {::db/remove-deleted false})
       (filter #(nil? (:label %)))))

(defn- revision-row
  [file-id revn]
  (->> (revision-rows file-id)
       (filter #(= revn (:revn %)))
       (first)))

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
  (t/is (empty? (revision-rows file-id)))
  (t/is (empty? (th/db-query :file-data {:file-id file-id :type "revision"}
                             {::db/remove-deleted false})))
  (t/is (= 0 (:revn (th/db-get :file {:id file-id})))))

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
        _              (update-file :update-file (:id profile) (:id file) {:changes []})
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
    (t/is (= fbranches/default-branch-id (:branch-id revision)))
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
    (t/is (= (:commit-id commit-3) (:failed-commit-id rejected)))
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
    (t/is (= (:commit-id commit-1) (:failed-commit-id rejected)))
    (t/is (= :referential-integrity (get-in rejected [:error :code])))
    (t/is (empty? @messages))
    (assert-no-revision file-id)))

(defn- assert-legacy-synthetic-commit
  [row redo]
  (let [payload (get-payload row)
        id      (-> payload :commits first :id)]
    (t/is (uuid? id))
    (t/is (not= (:id row) id))
    (t/is (= {:commits [(stored-commit {:commit-id id :changes redo})]} payload))
    (assert-projection row redo)
    id))

(t/deftest v1-flat-save-uses-one-synthetic-commit-without-an-inverse
  (let [[profile file] (create-file)
        page-id        (uuid/next)
        redo           [{:type :add-page :id page-id :name "page"}]
        out            (update-file :update-file (:id profile) (:id file)
                                    {:changes redo
                                     :undo-changes [{:type :del-page :id page-id}]})]
    (t/is (th/success? out))
    (assert-legacy-synthetic-commit (revision-row (:id file) 1) redo)))

(t/deftest v1-lagged-returns-only-default-branch-revisions
  (let [[profile file] (create-file)
        file-id        (:id file)
        profile-id     (:id profile)
        branch-id      (uuid/next)
        first-redo     (:changes (add-page-commit (uuid/next) "First edit"))
        next-redo      (:changes (add-page-commit (uuid/next) "Next edit"))
        branch-redo    (:changes (add-page-commit (uuid/next) "Other branch"))]
    (th/db-insert! :file-branch {:file-id file-id :id branch-id :name "Other" :revn 0 :vern 0})
    (th/insert-history {:file-id file-id :branch-id branch-id
                        :revn 1 :kind fchanges/revision-kind
                        :changes (blob/encode branch-redo)})
    (let [first-out (update-file :update-file profile-id file-id {:changes first-redo})
          next-out  (update-file :update-file profile-id file-id {:changes next-redo})
          rows      (get-in next-out [:result :lagged])]
      (t/is (= 0 (get-in first-out [:result :revn])))
      (t/is (= 1 (get-in next-out [:result :revn])))
      (t/is (= [[1 first-redo] [2 next-redo]]
               (mapv (juxt :revn :changes) (sort-by :revn rows))))
      (t/is (not-any? #(contains? % :branch-id) rows)))))

(t/deftest v1-grouped-save-stores-the-ids-of-its-accepted-prefix
  (let [[profile file] (create-file)
        file-id        (:id file)
        page-id        (first (get-in file [:data :pages]))
        shape-id       (uuid/next)
        first-group    (legacy-group (th/editor-commit [(th/add-rect-change page-id shape-id)]))
        second-group   (legacy-group (add-page-commit (uuid/next) "second"))
        rejected-group (legacy-group (th/editor-commit [(set-parent page-id shape-id (uuid/next))]))
        out            (update-file :update-file (:id profile) file-id
                                    {:changes-with-metadata [first-group second-group rejected-group]})
        row            (revision-row file-id 1)
        redo           (into (:changes first-group) (:changes second-group))]
    (t/is (th/success? out))
    (t/is (= [(:commit-id rejected-group)] (get-in out [:result :rejected :commit-ids])))
    (t/is (= {:commits (mapv stored-commit [first-group second-group])} (get-payload row)))
    (t/is (= [redo] (mapv :changes (get-in out [:result :lagged]))))
    (assert-projection row redo)))

(t/deftest v1-groups-with-an-absent-id-use-one-synthetic-commit
  (let [[profile file] (create-file)
        file-id        (:id file)
        first-group    (legacy-group (add-page-commit (uuid/next) "first"))
        second-group   (dissoc (legacy-group (add-page-commit (uuid/next) "second")) :commit-id)
        out            (update-file :update-file (:id profile) file-id
                                    {:changes-with-metadata [first-group second-group]})
        redo           (into (:changes first-group) (:changes second-group))]
    (t/is (th/success? out))
    (t/is (not= (:commit-id first-group)
                (assert-legacy-synthetic-commit (revision-row file-id 1) redo)))))

(t/deftest v1-complete-empty-save-writes-one-synthetic-commit
  (let [[profile file] (create-file)
        file-id        (:id file)
        out            (update-file :update-file (:id profile) file-id {:changes []})]
    (t/is (th/success? out))
    (t/is (= [[]] (mapv :changes (get-in out [:result :lagged]))))
    (assert-legacy-synthetic-commit (revision-row file-id 1) [])))

(t/deftest v1-partial-save-with-no-accepted-redo-does-not-write
  (let [[profile file] (create-file)
        file-id        (:id file)
        page-id        (first (get-in file [:data :pages]))
        shape-id       (uuid/next)
        empty-group    (legacy-group (th/editor-commit []))
        rejected-group (legacy-group (th/editor-commit [(th/add-rect-change page-id shape-id)
                                                        (set-parent page-id shape-id (uuid/next))]))
        out            (update-file :update-file (:id profile) file-id
                                    {:changes-with-metadata [empty-group rejected-group]})]
    (t/is (th/success? out))
    (t/is (= [] (get-in out [:result :lagged])))
    (t/is (= [(:commit-id rejected-group)] (get-in out [:result :rejected :commit-ids])))
    (assert-no-revision file-id)))
