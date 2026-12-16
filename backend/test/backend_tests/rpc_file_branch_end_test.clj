;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-file-branch-end-test
  "Ending a branch: `end-file-branch`, which ends a branch with nothing
  left to apply as a merge ends it and deletes any other, and the job
  that ends an idle, fully applied branch by itself."
  (:require
   [app.common.features :as cfeat]
   [app.common.geom.point :as gpt]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.msgbus :as mbus]
   [app.rpc :as-alias rpc]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- flags
  []
  (conj cf/flags :branching :branch-stacking))

(defn- save*
  [profile file-id change]
  (let [f (th/db-get :file {:id file-id})]
    (th/command! {::th/type :update-file
                  ::rpc/profile-id (:id profile)
                  :id file-id
                  :session-id (uuid/random)
                  :revn (:revn f)
                  :vern (:vern f)
                  :features cfeat/supported-features
                  :changes [change]})))

(defn- add-color*
  [profile file-id color-id]
  (save* profile file-id {:type :add-color
                          :color {:id color-id :name "C" :color "#123456" :opacity 1}}))

(defn- create-branch*
  [profile file-id name]
  (:result (th/command! {::th/type :create-file-branch
                         ::rpc/profile-id (:id profile)
                         :file-id file-id
                         :name name})))

(defn- create-task*
  [profile file-id page-id title]
  (:result (th/command! {::th/type :create-task
                         ::rpc/profile-id (:id profile)
                         :file-id file-id
                         :page-id page-id
                         :frame-id uuid/zero
                         :position (gpt/point 0)
                         :title title})))

(defn- colors-of
  [profile file-id]
  (-> (th/command! {::th/type :get-file
                    ::rpc/profile-id (:id profile)
                    :id file-id})
      :result :data :colors keys set))

(defn- page-of
  [file]
  (first (get-in file [:data :pages])))

(defn- setup*
  "A file and a branch of it holding one color the file lacks."
  [name]
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        branch   (create-branch* profile (:id file) name)
        color-id (uuid/random)]
    (add-color* profile (:branch-file-id branch) color-id)
    {:profile profile :file file :branch branch :color-id color-id}))

(defn- apply*
  [profile branch]
  (th/command! {::th/type :apply-file-branch
                ::rpc/profile-id (:id profile)
                :branch-id (:id branch)}))

(defn- end*
  ([profile branch]
   (end* profile branch {}))
  ([profile branch params]
   (th/command! (merge {::th/type :end-file-branch
                        ::rpc/profile-id (:id profile)
                        :branch-id (:id branch)}
                       params))))

(t/deftest ending-a-fully-applied-branch-ends-it-as-a-merge
  (with-redefs [cf/flags (flags)]
    (let [{:keys [profile file branch]} (setup* "applied")
          task  (create-task* profile (:branch-file-id branch) (page-of file) "Check the contrast")
          child (create-branch* profile (:branch-file-id branch) "child")
          _     (t/is (= :applied (-> (apply* profile branch) :result :status)))
          out   (end* profile branch)]
      (t/is (nil? (:error out)))
      (t/is (= :merged (-> out :result :status)))
      (t/is (= [(:id task)] (-> out :result :moved-task-ids)))

      (t/testing "the branch ends as merged and its file goes after the deletion delay"
        (let [row (th/db-get :file-branch {:id (:id branch)} {::db/remove-deleted false})
              bf  (th/db-get :file {:id (:branch-file-id branch)} {::db/remove-deleted false})]
          (t/is (= "merged" (:status row)))
          (t/is (ct/is-after? (:deleted-at bf) (ct/now)))
          (t/is (= ["apply" "merge"]
                   (mapv :kind (sort-by :created-at (th/db-query :file-branch-merge {:file-branch-id (:id branch)})))))))

      (t/testing "the open task moves to main"
        (t/is (= (:id file) (:file-id (th/db-get :file-task {:id (:id task)})))))

      (t/testing "the child branch moves to main"
        (t/is (= (:id file) (:source-file-id (th/db-get :file-branch {:id (:id child)}))))))))

(t/deftest ending-a-branch-with-changes-not-in-main-deletes-it
  (with-redefs [cf/flags (flags)]
    (let [{:keys [profile file branch color-id]} (setup* "unapplied")
          task (create-task* profile (:branch-file-id branch) (page-of file) "Pick a colour")
          out  (end* profile branch)]
      (t/is (nil? (:error out)))
      (t/is (= :deleted (-> out :result :status)))

      (t/testing "the answer names what goes"
        (t/is (= [color-id] (mapv :id (-> out :result :changes))))
        (t/is (= [[(:id task) "Pick a colour" "open"]]
                 (mapv (juxt :id :title :status) (-> out :result :open-tasks)))))

      (t/testing "the branch is deleted as a delete does, and nothing reaches main"
        (let [row (th/db-get :file-branch {:id (:id branch)} {::db/remove-deleted false})]
          (t/is (= "open" (:status row)))
          (t/is (some? (:deleted-at row))))
        (t/is (empty? (th/db-query :file-branch-merge {:file-branch-id (:id branch)})))
        (t/is (= (:branch-file-id branch) (:file-id (th/db-get :file-task {:id (:id task)}))))
        (t/is (not (contains? (colors-of profile (:id file)) color-id)))))))

(t/deftest the-end-decides-inside-its-transaction
  ;; the dialog saw a fully applied branch, but an edit lands before the
  ;; end takes its locks: the end must see the edit and delete, naming it
  (with-redefs [cf/flags (flags)]
    (let [{:keys [profile branch]} (setup* "raced")
          late-id   (uuid/random)
          _         (t/is (= :applied (-> (apply* profile branch) :result :status)))
          orig-lock db/xact-lock!
          edited    (atom false)
          out       (with-redefs [db/xact-lock!
                                  (fn [conn id]
                                    (when (compare-and-set! edited false true)
                                      (t/is (nil? (:error (add-color* profile (:branch-file-id branch) late-id)))))
                                    (orig-lock conn id))]
                      (end* profile branch))]
      (t/is (true? @edited))
      (t/is (= :deleted (-> out :result :status)))
      (t/is (= [late-id] (mapv :id (-> out :result :changes)))))))

(t/deftest ending-with-changes-left-closes-and-announces-the-open-review
  (with-redefs [cf/flags (flags)]
    (let [{:keys [profile file branch]} (setup* "reviewed")
          branch-file-id (:branch-file-id branch)
          review         (:result (th/command! {::th/type :create-branch-review
                                                ::rpc/profile-id (:id profile)
                                                :branch-id (:id branch)
                                                :title "Look at this"}))
          seen           (atom [])
          out            (with-redefs [mbus/pub! (fn [_ & {:keys [topic message]}]
                                                   (swap! seen conj {:topic topic :message message}))]
                           (end* profile branch))]
      (t/is (= :deleted (-> out :result :status)))
      (t/is (= "closed" (:status (th/db-get :file-branch-review {:id (:id review)}))))
      (t/is (= #{[(:id file) (:id file)] [branch-file-id branch-file-id]}
               (into #{}
                     (comp (filter #(= :branch-review-closed (-> % :message :type)))
                           (filter #(= (:id review) (-> % :message :review-id)))
                           (map (juxt :topic (comp :file-id :message))))
                     @seen))))))

;; --- An end that follows an apply: it ends only what main holds whole

(t/deftest an-applied-only-end-keeps-a-branch-with-changes-main-lacks
  ;; the confirmation promised a lossless end, but the branch holds a
  ;; change main lacks: the end must keep the branch, not delete it
  (with-redefs [cf/flags (flags)]
    (let [{:keys [profile file branch color-id]} (setup* "kept")
          branch-file-id (:branch-file-id branch)
          task           (create-task* profile branch-file-id (page-of file) "Pick a colour")
          review         (:result (th/command! {::th/type :create-branch-review
                                                ::rpc/profile-id (:id profile)
                                                :branch-id (:id branch)
                                                :title "Look at this"}))
          seen           (atom [])
          out            (with-redefs [mbus/pub! (fn [_ & {:keys [topic message]}]
                                                   (swap! seen conj {:topic topic :message message}))]
                           (end* profile branch {:applied-only true}))]
      (t/is (nil? (:error out)))
      (t/is (= :kept (-> out :result :status)))

      (t/testing "the answer names what is left"
        (t/is (= [color-id] (mapv :id (-> out :result :changes))))
        (t/is (= [[(:id task) "Pick a colour" "open"]]
                 (mapv (juxt :id :title :status) (-> out :result :open-tasks)))))

      (t/testing "nothing is written"
        (let [row (th/db-get :file-branch {:id (:id branch)} {::db/remove-deleted false})
              bf  (th/db-get :file {:id branch-file-id} {::db/remove-deleted false})]
          (t/is (= "open" (:status row)))
          (t/is (nil? (:deleted-at row)))
          (t/is (nil? (:deleted-at bf))))
        (t/is (empty? (th/db-query :file-branch-merge {:file-branch-id (:id branch)})))
        (t/is (= [branch-file-id "open"]
                 ((juxt :file-id :status) (th/db-get :file-task {:id (:id task)}))))
        (t/is (= "open" (:status (th/db-get :file-branch-review {:id (:id review)}))))
        (t/is (not (contains? (colors-of profile (:id file)) color-id))))

      (t/testing "nothing is announced"
        (t/is (empty? @seen))))))

(t/deftest an-applied-only-end-keeps-a-branch-whose-only-work-conflicts
  (with-redefs [cf/flags (flags)]
    (let [profile (th/create-profile* 1 {:is-active true})
          file    (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)})
          cid     (uuid/random)
          brand   (fn [hex] {:id cid :name "Brand" :color hex :opacity 1})
          _       (save* profile (:id file) {:type :add-color :color (brand "#ff0000")})
          branch  (create-branch* profile (:id file) "conflicting")
          _       (save* profile (:id file) {:type :mod-color :color (brand "#00ff00")})
          _       (save* profile (:branch-file-id branch) {:type :mod-color :color (brand "#0000ff")})
          out     (end* profile branch {:applied-only true})]
      (t/is (nil? (:error out)))
      (t/is (= :kept (-> out :result :status)))
      (t/is (= [cid] (mapv :id (-> out :result :changes))))
      (let [row (th/db-get :file-branch {:id (:id branch)} {::db/remove-deleted false})]
        (t/is (= "open" (:status row)))
        (t/is (nil? (:deleted-at row)))))))

(t/deftest an-applied-only-end-ends-a-fully-applied-branch
  (with-redefs [cf/flags (flags)]
    (let [{:keys [profile branch]} (setup* "applied-only")
          _   (t/is (= :applied (-> (apply* profile branch) :result :status)))
          out (end* profile branch {:applied-only true})]
      (t/is (nil? (:error out)))
      (t/is (= :merged (-> out :result :status)))
      (t/is (= "merged" (:status (th/db-get :file-branch {:id (:id branch)}
                                            {::db/remove-deleted false})))))))

(t/deftest ending-refuses-a-branch-that-is-gone
  (with-redefs [cf/flags (flags)]
    (let [{:keys [profile branch]} (setup* "gone")]
      (t/is (nil? (:error (th/command! {::th/type :delete-file-branch
                                        ::rpc/profile-id (:id profile)
                                        :branch-id (:id branch)}))))
      (t/is (contains? #{:branch-not-found :branch-not-open}
                       (th/ex-code (:error (end* profile branch))))))))

;; --- The job that ends idle, fully applied branches

(defn- applied-branch*
  "A new file of `profile` with a branch an apply took whole into it."
  [profile n name]
  (let [file   (th/create-file* n {:profile-id (:id profile)
                                   :project-id (:default-project-id profile)})
        branch (create-branch* profile (:id file) name)]
    (add-color* profile (:branch-file-id branch) (uuid/random))
    (t/is (= :applied (-> (apply* profile branch) :result :status)))
    {:file file :branch branch}))

(defn- set-untouched-since
  [branch at]
  (th/db-update! :file {:modified-at at} {:id (:branch-file-id branch)})
  (th/db-update! :file-branch {:updated-at at} {:id (:id branch)}))

(t/deftest the-job-ends-only-idle-fully-applied-branches-without-open-tasks
  (with-redefs [cf/flags (flags)]
    (let [profile  (th/create-profile* 1 {:is-active true})
          long-ago (ct/in-past {:days 100})
          idle     (applied-branch* profile 1 "idle")
          tasked   (applied-branch* profile 2 "tasked")
          edited   (applied-branch* profile 3 "edited")
          recent   (applied-branch* profile 4 "recent")
          task     (create-task* profile (-> tasked :branch :branch-file-id) (page-of (:file tasked))
                                 "Still to check")]
      (add-color* profile (-> edited :branch :branch-file-id) (uuid/random))
      (run! #(set-untouched-since (:branch %) long-ago) [idle tasked edited])

      (t/is (= {:processed 1} (th/run-task! :end-idle-branches {})))

      (t/testing "the idle branch ends as a merge, in nobody's name"
        (let [row (th/db-get :file-branch {:id (-> idle :branch :id)} {::db/remove-deleted false})
              bf  (th/db-get :file {:id (-> idle :branch :branch-file-id)} {::db/remove-deleted false})]
          (t/is (= "merged" (:status row)))
          (t/is (nil? (:merged-by row)))
          (t/is (some? (:deleted-at bf)))))

      (t/testing "the others stay open"
        (doseq [{:keys [branch]} [tasked edited recent]]
          (let [row (th/db-get :file-branch {:id (:id branch)})]
            (t/is (= "open" (:status row)) (:name branch))))
        (t/is (= (-> tasked :branch :branch-file-id)
                 (:file-id (th/db-get :file-task {:id (:id task)}))))))))

;; --- Ending a branch keeps the source's saved versions

(defn- save-version*
  [profile file-id label]
  (:result (th/command! {::th/type :create-file-snapshot
                         ::rpc/profile-id (:id profile)
                         :file-id file-id
                         :label label})))

(defn- get-visible-versions
  [profile file-id]
  (:result (th/command! {::th/type :get-file-snapshots
                         ::rpc/profile-id (:id profile)
                         :file-id file-id})))

(t/deftest ending-a-branch-keeps-a-version-saved-at-its-base
  (with-redefs [cf/flags (flags)]
    (let [profile (th/create-profile* 1 {:is-active true})
          file    (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)})
          version (save-version* profile (:id file) "Client review")
          branch  (create-branch* profile (:id file) "checkout")
          out     (end* profile branch)]
      (t/is (nil? (:error out)))
      (t/is (contains? #{:merged :deleted} (-> out :result :status)))
      (let [row (some #(when (= (:id version) (:id %)) %)
                      (get-visible-versions profile (:id file)))]
        (t/is (some? row))
        (t/is (= "Client review" (:label row)))
        (t/is (= "user" (:created-by row)))))))

(t/deftest ending-a-branch-keeps-a-version-promoted-from-its-base
  (with-redefs [cf/flags (flags)]
    (let [profile (th/create-profile* 1 {:is-active true})
          file    (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:default-project-id profile)})
          branch  (create-branch* profile (:id file) "checkout")
          version (save-version* profile (:id file) "Client review")
          out     (end* profile branch)]
      (t/is (nil? (:error out)))
      (t/is (contains? #{:merged :deleted} (-> out :result :status)))
      (let [row (some #(when (= (:id version) (:id %)) %)
                      (get-visible-versions profile (:id file)))]
        (t/is (some? row))
        (t/is (= "Client review" (:label row)))
        (t/is (= "user" (:created-by row)))))))
