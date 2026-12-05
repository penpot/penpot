;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns backend-tests.rpc-file-branch-update-undo-test
  "The undo of an update of a branch from its source
  (`undo-file-branch-update`): the branch comes back with the document,
  the merge base, the op log, and the counts it had before the update."
  (:require
   [app.common.features :as cfeat]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.rpc :as-alias rpc]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [clojure.walk :as walk]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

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

(defn- add-color
  [id name]
  {:type :add-color :color {:id id :name name :color "#123456" :opacity 1}})

(defn- update*
  [profile branch-id]
  (th/command! {::th/type :update-file-branch-from-source
                ::rpc/profile-id (:id profile)
                :branch-id branch-id}))

(defn- undo*
  [profile branch-id]
  (th/command! {::th/type :undo-file-branch-update
                ::rpc/profile-id (:id profile)
                :branch-id branch-id}))

(defn- branch-data
  "The branch's document as plain maps and without the `:modified-at`
  stamps a replay puts on library assets at read time, so two reads of
  the same state compare equal."
  [profile branch-file-id]
  (->> (th/command! {::th/type :get-file
                     ::rpc/profile-id (:id profile)
                     :id branch-file-id})
       :result
       :data
       (walk/postwalk (fn [x]
                        (cond-> x
                          (record? x) (->> (into {}))
                          (map? x)    (dissoc :modified-at))))))

(defn- branch-info
  [profile branch-file-id]
  (:result (th/command! {::th/type :get-file-branch-info
                         ::rpc/profile-id (:id profile)
                         :file-id branch-file-id})))

(defn- base-row
  [branch-id]
  (-> (th/db-get :file-branch {:id branch-id})
      (select-keys [:base-snapshot-id :base-source-revn :base-branch-revn])))

(defn- live-log
  "The branch's op log as the derive reads it: `[id revn]` of every row
  not set aside."
  [branch-id]
  (->> (th/db-query :file-branch-change {:branch-id branch-id})
       (remove :deleted-at)
       (map (juxt :id :revn))
       (sort-by second)
       (vec)))

(defn- pinned?
  [snapshot-id]
  (let [row (first (th/db-query :file-change {:id snapshot-id}))]
    (not (ct/is-before? (:deleted-at row) (ct/in-future {:days 400})))))

(defn- setup*
  "A source file and a branch of it that holds work of its own (one
  color), with one more color added on the source after the cut."
  []
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        create  (:result (th/command! {::th/type :create-file-branch
                                       ::rpc/profile-id (:id profile)
                                       :file-id (:id file)
                                       :name "undo"}))
        own-id  (uuid/random)
        src-id  (uuid/random)]
    (t/is (nil? (:error (save* profile (:branch-file-id create) (add-color own-id "Own")))))
    (t/is (nil? (:error (save* profile (:id file) (add-color src-id "Source")))))
    {:profile profile
     :file file
     :branch-id (:id create)
     :branch-file-id (:branch-file-id create)
     :own-id own-id
     :src-id src-id}))

(t/deftest undo-restores-the-branch-as-it-was
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile branch-id branch-file-id own-id src-id]} (setup*)
          data   (branch-data profile branch-file-id)
          base   (base-row branch-id)
          log    (live-log branch-id)
          info   (branch-info profile branch-file-id)
          counts (select-keys info [:ahead :behind :conflicts])]
      (t/is (= 1 (count log)))
      (t/is (false? (:update-undoable info)))

      (t/testing "the update moves the base and squashes the log"
        (t/is (= :updated (-> (update* profile branch-id) :result :status)))
        (t/is (contains? (:colors (branch-data profile branch-file-id)) src-id))
        (t/is (not= base (base-row branch-id)))
        (t/is (not= log (live-log branch-id)))
        (t/is (true? (:update-undoable (branch-info profile branch-file-id)))))

      (let [updated-base (:base-snapshot-id (base-row branch-id))
            revn         (:revn (th/db-get :file {:id branch-file-id}))
            out          (undo* profile branch-id)]
        (t/is (nil? (:error out)))
        (t/is (= :undone (-> out :result :status)))

        (t/testing "the document, the base, and the op log are as before"
          (let [restored (branch-data profile branch-file-id)]
            (t/is (= data restored))
            (t/is (contains? (:colors restored) own-id))
            (t/is (not (contains? (:colors restored) src-id))))
          (t/is (= base (base-row branch-id)))
          (t/is (= log (live-log branch-id))))

        (t/testing "the counts are as before, and nothing is left to undo"
          (let [info (branch-info profile branch-file-id)]
            (t/is (= counts (select-keys info [:ahead :behind :conflicts])))
            (t/is (false? (:update-undoable info)))))

        (t/testing "the old base is pinned again and the update's base released"
          (t/is (pinned? (:base-snapshot-id base)))
          (t/is (not (pinned? updated-base))))

        (t/testing "the branch moves to a new revision"
          (t/is (= (inc revn) (-> out :result :revn)))
          (t/is (= (inc revn) (:revn (th/db-get :file {:id branch-file-id})))))))))

(t/deftest undo-after-a-save-on-the-branch-is-refused
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile branch-id branch-file-id]} (setup*)]
      (t/is (= :updated (-> (update* profile branch-id) :result :status)))
      (t/is (nil? (:error (save* profile branch-file-id (add-color (uuid/random) "Later")))))
      (t/is (false? (:update-undoable (branch-info profile branch-file-id))))
      (let [base (base-row branch-id)
            out  (undo* profile branch-id)]
        (t/is (th/ex-of-code? (:error out) :update-undo-stale))
        (t/is (= base (base-row branch-id)))))))

(t/deftest undo-after-a-second-update-undoes-only-the-last
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile file branch-id branch-file-id src-id]} (setup*)
          second-id (uuid/random)]
      (t/is (= :updated (-> (update* profile branch-id) :result :status)))
      (let [data (branch-data profile branch-file-id)
            base (base-row branch-id)
            log  (live-log branch-id)]
        (t/is (nil? (:error (save* profile (:id file) (add-color second-id "Second")))))
        (t/is (= :updated (-> (update* profile branch-id) :result :status)))

        (t/testing "the undo returns to the state the first update left"
          (t/is (= :undone (-> (undo* profile branch-id) :result :status)))
          (let [restored (branch-data profile branch-file-id)]
            (t/is (= data restored))
            (t/is (contains? (:colors restored) src-id))
            (t/is (not (contains? (:colors restored) second-id))))
          (t/is (= base (base-row branch-id)))
          (t/is (= log (live-log branch-id))))

        (t/testing "a second undo finds nothing to undo"
          (t/is (th/ex-of-code? (:error (undo* profile branch-id)) :no-update-to-undo)))))))

(t/deftest undo-of-a-branch-never-updated-is-refused
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile branch-id]} (setup*)]
      (t/is (th/ex-of-code? (:error (undo* profile branch-id)) :no-update-to-undo)))))

(t/deftest undo-past-the-deletion-delay-is-refused
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile file branch-id]} (setup*)
          old-base (:base-snapshot-id (base-row branch-id))]
      (t/is (= :updated (-> (update* profile branch-id) :result :status)))
      ;; the deletion delay of the base the update released has run out
      (th/db-exec! ["UPDATE file_change SET deleted_at = ? WHERE file_id = ? AND id = ?"
                    (ct/in-past {:minutes 1}) (:id file) old-base])
      (let [base (base-row branch-id)]
        (t/is (th/ex-of-code? (:error (undo* profile branch-id)) :update-undo-expired))
        (t/is (= base (base-row branch-id)))))))

(t/deftest undo-needs-edition-permissions-on-the-branch
  (with-redefs [cf/flags (conj cf/flags :branching)]
    (let [{:keys [profile branch-id]} (setup*)
          other (th/create-profile* 2 {:is-active true})]
      (t/is (= :updated (-> (update* profile branch-id) :result :status)))
      (let [base (base-row branch-id)
            out  (undo* other branch-id)]
        (t/is (th/ex-of-type? (:error out) :not-found))
        (t/is (= base (base-row branch-id)))))))
