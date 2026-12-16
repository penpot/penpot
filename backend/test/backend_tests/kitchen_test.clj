;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.kitchen-test
  "Files require the Kitchen experiments whose data they hold."
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.v3 :as v3]
   [app.common.features :as cfeat]
   [app.common.kitchen.fallbacks :as fallbacks]
   [app.common.kitchen.installed :as installed]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.kitchen :as kitchen]
   [app.rpc :as-alias rpc]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)

(def ^:private experiments
  [{:id :notes
    :variants [{:id :plain} {:id :rich}]}
   {:id :notes-list
    :variants [{:id :default}]
    :requires [:notes]}])

(defn- with-installed
  [f]
  (with-redefs [installed/experiments experiments]
    (f)))

(t/use-fixtures :each (fn [f] (th/database-reset #(with-installed f))))

(defn- setup
  "A profile and a file of theirs, with the id of its first page."
  []
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        data    (-> (th/command! {::th/type :get-file
                                  ::rpc/profile-id (:id profile)
                                  :id (:id file)})
                    (get-in [:result :data]))]
    {:profile profile
     :file    file
     :page-id (first (:pages data))}))

(defn- rect-with
  "A change that adds a rect carrying `attrs`."
  [page-id attrs]
  (-> (th/add-rect-change page-id (uuid/next))
      (update :obj merge attrs)))

(defn- save
  [{:keys [profile file]} changes & {:as params}]
  (th/command! (merge {::th/type :update-file
                       ::rpc/profile-id (:id profile)
                       :id (:id file)
                       :session-id (uuid/next)
                       :revn 0
                       :vern 0
                       :features cfeat/supported-features
                       :changes changes}
                      params)))

(defn- get-kitchen
  [{:keys [profile file]}]
  (-> (th/command! {::th/type :get-file
                    ::rpc/profile-id (:id profile)
                    :id (:id file)})
      (get-in [:result :kitchen])))

(defn- set-kitchen
  [{:keys [file]} kitchen]
  (db/update! th/*pool* :file
              {:kitchen (bfc/encode-kitchen kitchen)}
              {:id (:id file)}))

;; ---- Requirements on save

(t/deftest saving-core-data-requires-nothing
  (let [ctx (setup)
        out (save ctx [(th/add-rect-change (:page-id ctx) (uuid/next))])]
    (t/is (nil? (:error out)))
    (t/is (nil? (get-kitchen ctx)))))

(t/deftest saving-experiment-data-requires-the-experiment
  (let [ctx (setup)
        out (save ctx [(rect-with (:page-id ctx) {:exp.notes/note "Hello"})])]
    (t/is (nil? (:error out)))
    (t/is (= {:required {:notes {:variant :plain}}} (get-kitchen ctx)))))

;; Scenario: a session saves the first data of an experiment.
;; Proves: the answer carries the file's new Kitchen data, which the
;; websocket doesn't send back to the session that saved.
(t/deftest the-save-answer-carries-new-requirements
  (let [ctx (setup)
        out (save ctx [(rect-with (:page-id ctx) {:exp.notes/note "Hello"})])]
    (t/is (= {:required {:notes {:variant :plain}}} (get-in out [:result :kitchen])))))

;; Scenario: a save that doesn't change what the file requires.
;; Proves: the answer carries no Kitchen data.
(t/deftest the-save-answer-omits-unchanged-requirements
  (let [ctx (setup)
        out (save ctx [(th/add-rect-change (:page-id ctx) (uuid/next))])]
    (t/is (not (contains? (:result out) :kitchen)))))

(t/deftest the-requirement-records-the-client-variant
  (let [ctx (setup)]
    (save ctx [(rect-with (:page-id ctx) {:exp.notes/note "Hello"})]
          :experiments {:notes :rich})
    (t/is (= {:required {:notes {:variant :rich}}} (get-kitchen ctx)))))

(t/deftest the-requirement-keeps-its-first-variant
  (let [ctx (setup)]
    (save ctx [(rect-with (:page-id ctx) {:exp.notes/note "Hello"})]
          :experiments {:notes :rich})
    (save ctx [(rect-with (:page-id ctx) {:exp.notes/note "Again"})]
          :revn 1 :experiments {:notes :plain})
    (t/is (= {:required {:notes {:variant :rich}}} (get-kitchen ctx)))))

(t/deftest the-requirement-includes-what-the-experiment-requires
  (let [ctx (setup)]
    (save ctx [(rect-with (:page-id ctx) {:exp.notes-list/pinned true})])
    (t/is (= {:required {:notes {:variant :plain}
                         :notes-list {:variant :default}}}
             (get-kitchen ctx)))))

(t/deftest data-of-an-unknown-experiment-is-rejected
  (let [ctx (setup)
        out (save ctx [(rect-with (:page-id ctx) {:exp.gone/note "Hello"})])]
    (t/is (= :restriction (th/ex-type (:error out))))
    (t/is (= :kitchen-experiment-not-allowed (th/ex-code (:error out))))
    (t/is (nil? (get-kitchen ctx)))
    (t/is (= 0 (:revn (th/db-get :file {:id (get-in ctx [:file :id])}))))))

(t/deftest data-of-a-disabled-experiment-is-rejected
  (let [ctx (setup)]
    (with-redefs [cf/config (assoc cf/config :disabled-experiments #{"notes"})]
      (let [out (save ctx [(rect-with (:page-id ctx) {:exp.notes/note "Hello"})])]
        (t/is (= :kitchen-experiment-not-allowed (th/ex-code (:error out))))))
    (t/is (nil? (get-kitchen ctx)))))

(t/deftest data-of-an-excluded-experiment-is-rejected
  (let [ctx (setup)]
    (set-kitchen ctx {:excluded #{:notes}})
    (let [out (save ctx [(rect-with (:page-id ctx) {:exp.notes/note "Hello"})])]
      (t/is (= :kitchen-experiment-not-allowed (th/ex-code (:error out))))
      (t/is (= {:excluded #{:notes}} (get-kitchen ctx))))))

;; ---- Versions and export

(defn- create-snapshot
  [{:keys [profile file]} label]
  (th/command! {::th/type :create-file-snapshot
                ::rpc/profile-id (:id profile)
                :file-id (:id file)
                :label label}))

(defn- get-snapshot-id
  [{:keys [profile file]} label]
  (->> (:result (th/command! {::th/type :get-file-snapshots
                              ::rpc/profile-id (:id profile)
                              :file-id (:id file)}))
       (filter #(= label (:label %)))
       (first)
       (:id)))

(defn- restore-snapshot
  [{:keys [profile file]} id]
  (th/command! {::th/type :restore-file-snapshot
                ::rpc/profile-id (:id profile)
                :file-id (:id file)
                :id id}))

(t/deftest restoring-a-version-restores-its-requirements
  (let [ctx (setup)]
    (create-snapshot ctx "before")
    (save ctx [(rect-with (:page-id ctx) {:exp.notes/note "Hello"})])
    (t/is (some? (get-kitchen ctx)))
    (t/is (nil? (:error (restore-snapshot ctx (get-snapshot-id ctx "before")))))
    (t/is (nil? (get-kitchen ctx)))))

(t/deftest a-version-keeps-the-requirements-it-was-taken-with
  (let [ctx (setup)]
    (save ctx [(rect-with (:page-id ctx) {:exp.notes/note "Hello"})])
    (create-snapshot ctx "with-notes")
    (set-kitchen ctx {:excluded #{:notes}})
    (t/is (nil? (:error (restore-snapshot ctx (get-snapshot-id ctx "with-notes")))))
    (t/is (= {:required {:notes {:variant :plain}}} (get-kitchen ctx)))))

(t/deftest a-duplicate-keeps-the-requirements
  (let [ctx  (setup)
        _    (save ctx [(rect-with (:page-id ctx) {:exp.notes/note "Hello"})]
                   :experiments {:notes :rich})
        out  (th/command! {::th/type :duplicate-file
                           ::rpc/profile-id (get-in ctx [:profile :id])
                           :file-id (get-in ctx [:file :id])
                           :name "copy"})
        copy (assoc ctx :file (:result out))]
    (t/is (nil? (:error out)))
    (t/is (= {:required {:notes {:variant :rich}}} (get-kitchen copy)))))

(t/deftest binfile-keeps-the-kitchen-data
  (let [kitchen {:required {:notes {:variant :rich}} :excluded #{:notes-list}}
        file    {:id (uuid/next)
                 :name "file"
                 :revn 1
                 :vern 0
                 :version 1
                 :features #{}
                 :kitchen kitchen}]
    (t/is (= kitchen (:kitchen (v3/decode-file (v3/encode-file file)))))))

;; ---- Installed experiments

(t/deftest the-comparison-tells-new-restored-and-removed-apart
  (t/is (= {:added #{:fresh}
            :restored #{:back}
            :removed #{:dropped}}
           (kitchen/compare-experiments {:kept :installed
                                         :back :removed
                                         :dropped :installed
                                         :long-gone :removed}
                                        [:kept :back :fresh]))))

(defn- get-stored
  []
  (into {}
        (map (fn [{:keys [id state]}] [(keyword id) state]))
        (db/exec! th/*pool* ["SELECT id, state FROM kitchen_experiment"])))

(defn- sync-with
  [registered]
  (db/tx-run! th/*system* kitchen/sync-experiments registered))

(t/deftest startup-records-the-registry
  (sync-with [:notes :notes-list])
  (t/is (= {:notes "installed" :notes-list "installed"} (get-stored)))
  (sync-with [:notes])
  (t/is (= {:notes "installed" :notes-list "removed"} (get-stored)))
  (sync-with [:notes :notes-list])
  (t/is (= {:notes "installed" :notes-list "installed"} (get-stored))))

(t/deftest a-removed-experiment-is-turned-off-for-users
  (let [profile (th/create-profile* 1 {:is-active true})
        other   (th/create-profile* 2 {:is-active true})
        set-props
        (fn [profile props]
          (db/update! th/*pool* :profile
                      {:props (db/tjson props)}
                      {:id (:id profile)}))
        get-props
        (fn [profile]
          (-> (db/get th/*pool* :profile {:id (:id profile)})
              (:props)
              (db/decode-transit-pgobject)))]
    (set-props profile {:experiments {:notes {} :notes-list {:variant :default}}})
    (set-props other {:experiments {:notes {}}})
    (sync-with [:notes :notes-list])
    (sync-with [:notes])
    (t/is (= {:experiments {:notes {}}} (get-props profile)))
    (t/is (= {:experiments {:notes {}}} (get-props other)))))

(t/deftest a-removed-experiment-is-turned-off-with-what-requires-it
  ;; The registry drops :notes, so the build leaves :notes-list out
  ;; too: only `left-out` says it requires :notes
  (with-redefs [installed/experiments [{:id :other :variants [{:id :default}]}]
                installed/left-out    [{:id :notes-list :name "Notes list" :requires [:notes]}]]
    (let [profile (th/create-profile* 1 {:is-active true})]
      (db/update! th/*pool* :profile
                  {:props (db/tjson {:experiments {:notes {} :notes-list {} :other {}}})}
                  {:id (:id profile)})
      (sync-with [:notes :notes-list :other])
      (sync-with [:notes-list :other])
      (t/is (= {:experiments {:other {}}}
               (-> (db/get th/*pool* :profile {:id (:id profile)})
                   (:props)
                   (db/decode-transit-pgobject)))))))

(t/deftest the-status-lists-disabled-and-removed-experiments
  (sync-with [:notes :notes-list])
  (sync-with [:notes])
  (with-redefs [cf/config (assoc cf/config :disabled-experiments #{"notes"})]
    (let [out (th/command! {::th/type :get-kitchen-status})]
      (t/is (nil? (:error out)))
      (t/is (= {:disabled #{:notes} :removed #{:notes-list}} (:result out))))))

;; ---- Pages without a user

(t/deftest the-status-gives-the-file-own-set
  (let [ctx (setup)]
    (save ctx [(rect-with (:page-id ctx) {:exp.notes-list/pinned true})]
          :experiments {:notes :rich})
    (let [out (th/command! {::th/type :get-kitchen-status
                            ::rpc/profile-id (get-in ctx [:profile :id])
                            :file-id (get-in ctx [:file :id])})]
      (t/is (nil? (:error out)))
      (t/is (= {:notes :rich :notes-list :default} (get-in out [:result :experiments])))
      (t/is (= {:required {:notes {:variant :rich} :notes-list {:variant :default}}}
               (get-in out [:result :kitchen]))))
    (with-redefs [cf/config (assoc cf/config :disabled-experiments #{"notes"})]
      (let [out (th/command! {::th/type :get-kitchen-status
                              ::rpc/profile-id (get-in ctx [:profile :id])
                              :file-id (get-in ctx [:file :id])})]
        (t/is (= {} (get-in out [:result :experiments])))))))

(t/deftest the-file-set-needs-read-access
  (let [ctx   (setup)
        other (th/create-profile* 2 {:is-active true})
        out   (th/command! {::th/type :get-kitchen-status
                            ::rpc/profile-id (:id other)
                            :file-id (get-in ctx [:file :id])})]
    (t/is (= :not-found (th/ex-type (:error out))))))

(t/deftest thumbnail-data-carries-the-file-own-set
  (let [ctx (setup)]
    (save ctx [(rect-with (:page-id ctx) {:exp.notes/note "Hello"})])
    (let [out (th/command! {::th/type :get-file-data-for-thumbnail
                            ::rpc/profile-id (get-in ctx [:profile :id])
                            :file-id (get-in ctx [:file :id])})]
      (t/is (nil? (:error out)))
      (t/is (= {:notes :plain} (get-in out [:result :experiments]))))))

;; ---- Removing experiments from a file

(defn- get-objects
  [{:keys [profile file page-id]}]
  (-> (th/command! {::th/type :get-file
                    ::rpc/profile-id (:id profile)
                    :id (:id file)})
      (get-in [:result :data :pages-index page-id :objects])))

(defn- remove-experiments
  [{:keys [profile file]} ids & {:as params}]
  (th/command! (merge {::th/type :remove-file-experiments
                       ::rpc/profile-id (:id profile)
                       :file-id (:id file)
                       :ids ids}
                      params)))

(t/deftest removal-deletes-the-data-and-excludes-the-experiments
  (let [ctx (setup)
        id  (uuid/next)]
    (save ctx [(-> (th/add-rect-change (:page-id ctx) id)
                   (update :obj assoc :exp.notes/note "Hello" :exp.notes-list/pinned true))])
    (let [vern (:vern (th/db-get :file {:id (get-in ctx [:file :id])}))
          out  (remove-experiments ctx #{:notes})]
      (t/is (nil? (:error out)))
      (t/is (= #{:notes :notes-list} (get-in out [:result :ids])))
      (let [shape (get (get-objects ctx) id)]
        (t/is (= "rect" (:name shape)))
        (t/is (not (contains? shape :exp.notes/note)))
        (t/is (not (contains? shape :exp.notes-list/pinned))))
      (t/is (= {:required {} :excluded #{:notes :notes-list}} (get-kitchen ctx)))
      (t/is (not= vern (:vern (th/db-get :file {:id (get-in ctx [:file :id])})))))))

(defn- put-shape-type
  "Gives the shape `id` the type `type` straight in the database: core's
  schema doesn't take a type an experiment adds."
  [{:keys [file page-id]} id type]
  (db/tx-run! th/*system*
              (fn [cfg]
                (let [file (bfc/get-file cfg (:id file) :realize? true)]
                  (bfc/update-file! cfg (update-in file [:data :pages-index page-id :objects id]
                                                   assoc :type type))))))

(t/deftest removal-turns-shapes-of-a-type-into-what-the-fallback-makes
  (let [ctx (setup)
        id  (uuid/next)]
    (save ctx [(-> (th/add-rect-change (:page-id ctx) id)
                   (update :obj assoc :exp.notes/note "Hello"))])
    (put-shape-type ctx id :exp.notes/sticker)
    (with-redefs [fallbacks/fallbacks {:exp.notes/sticker (fn [shape _] (assoc shape :type :rect :name "fallen back"))}]
      (t/is (nil? (:error (remove-experiments ctx #{:notes})))))
    (let [shape (get (get-objects ctx) id)]
      (t/is (= :rect (:type shape)))
      (t/is (= "fallen back" (:name shape)))
      (t/is (not (contains? shape :exp.notes/note))))))

(t/deftest removal-deletes-shapes-of-a-type-without-a-fallback
  (let [ctx (setup)
        id  (uuid/next)]
    (save ctx [(th/add-rect-change (:page-id ctx) id)])
    (put-shape-type ctx id :exp.notes/sticker)
    (t/is (nil? (:error (remove-experiments ctx #{:notes}))))
    (t/is (not (contains? (get-objects ctx) id)))))

(t/deftest removal-takes-a-snapshot-first
  (let [ctx (setup)]
    (save ctx [(rect-with (:page-id ctx) {:exp.notes/note "Hello"})])
    (remove-experiments ctx #{:notes})
    (t/is (some? (get-snapshot-id ctx "Before removing notes")))))

(t/deftest the-file-keeps-out-a-removed-experiment
  (let [ctx (setup)]
    (save ctx [(rect-with (:page-id ctx) {:exp.notes/note "Hello"})])
    (remove-experiments ctx #{:notes})
    (let [revn (:revn (th/db-get :file {:id (get-in ctx [:file :id])}))
          out  (save ctx [(rect-with (:page-id ctx) {:exp.notes/note "Again"})]
                     :revn revn
                     :vern (:vern (th/db-get :file {:id (get-in ctx [:file :id])})))]
      (t/is (= :kitchen-experiment-not-allowed (th/ex-code (:error out)))))))

(t/deftest removal-without-exclusion-only-drops-the-requirement
  (let [ctx (setup)]
    (save ctx [(rect-with (:page-id ctx) {:exp.notes/note "Hello"})])
    (remove-experiments ctx #{:notes} :exclude false)
    (t/is (= {:required {}} (get-kitchen ctx)))))

(t/deftest an-exclusion-can-be-lifted
  (let [ctx (setup)]
    (set-kitchen ctx {:excluded #{:notes}})
    (let [out (th/command! {::th/type :include-file-experiment
                            ::rpc/profile-id (get-in ctx [:profile :id])
                            :file-id (get-in ctx [:file :id])
                            :id :notes})]
      (t/is (nil? (:error out)))
      (t/is (= {:excluded #{}} (get-kitchen ctx))))))

(t/deftest removal-needs-edit-access
  (let [ctx   (setup)
        other (th/create-profile* 2 {:is-active true})
        out   (remove-experiments (assoc ctx :profile other) #{:notes})]
    (t/is (some? (:error out)))
    (t/is (not= :restriction (th/ex-type (:error out))))))
