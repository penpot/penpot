;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-d-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.files.validate :as val]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.rpc.commands.files-update :as save]
   [app.util.blob :as blob]
   [backend-tests.helpers :as th]
   [clojure.test :refer [deftest is]]
   [save-validation-d :as d]
   [save-validation-equivalence :as eq]))

(def ^:private page @#'eq/page-id)
(def ^:private leaf @#'eq/rect-b)

(defn- request
  [profile id revn value]
  {::th/type :update-file-v2 :app.rpc/profile-id (:id profile)
   :id id :revn revn :vern 0 :session-id (uuid/next) :features cfeat/supported-features
   :commits [(th/editor-commit [(#'eq/set-attr page leaf :name value)] revn)]})

(defn- attempt
  [params proof & {:keys [variant bindings] :or {variant :guarded-both bindings {}}}]
  (let [issued (volatile! nil)
        path   (volatile! nil)
        hooks  (d/hooks bindings variant proof issued path false)
        reply  (with-redefs-fn hooks #(th/command! params))]
    {:reply reply :proof @issued :path @path}))

(defn- setup
  []
  (let [profile (#'eq/create-profile)
        id      (#'eq/seed-file profile {})
        first   (attempt (request profile id 0 "Strict") nil)]
    (is (= 1 (get-in first [:reply :result :saved-revn])))
    (is (= :new (:path first)))
    (is (some? (:proof first)))
    [(request profile id 1 "Next") (:proof first)]))

(deftest strict-save-issues-evidence-for-the-exact-next-base
  (let [[params proof] (setup)
        next           (attempt params proof)
        last           (attempt (-> params (assoc :revn 2)
                                    (assoc-in [:commits 0 :base-revn] 2)
                                    (assoc-in [:commits 0 :changes 0 :operations 0 :val] "Third"))
                                (:proof next) :variant :guarded-ref)]
    (is (= :both (:path next)))
    (is (= 2 (get-in next [:reply :result :saved-revn])))
    (is (not= (:fragment proof) (:fragment (:proof next))))
    (is (= :ref (:path last)))
    (is (= 3 (get-in last [:reply :result :saved-revn])))))

(defn- check-stored-rename
  [variant expected-path]
  (let [[{:keys [id commits] :as params} proof] (setup)
        before                                 (#'eq/get-state id)
        {:keys [reply path]}                   (attempt params proof :variant variant)
        after                                  (#'eq/get-state id)
        revision                               (get-in reply [:result :written 0 :id])
        payload                                (first (th/db-query :file-data {:file-id id :id revision :type "revision"}))]
    (is (= expected-path path))
    (is (= 2 (get-in reply [:result :saved-revn])))
    (is (= {:commits (mapv #'eq/stored-commit commits)} (blob/decode (:data payload))))
    (is (= (-> (:stored before)
               (assoc :revn 2)
               (assoc-in [:data :pages-index page :objects leaf :name] "Next"))
           (:stored after)))
    (is (= (inc (count (:fragments before))) (count (:fragments after))))))

(deftest selective-referential-save-persists-only-the-rename
  (check-stored-rename :guarded-ref :ref))

(deftest selective-schema-save-persists-only-the-rename
  (check-stored-rename :guarded-both :both))

(deftest interposed-writer-invalidates-the-actual-base-despite-stale-client-revision
  (let [[params proof] (setup)
        write          (th/command! (assoc-in params [:commits 0 :changes 0 :operations 0 :val] "Other"))
        next           (attempt params proof)]
    (is (= 2 (get-in write [:result :saved-revn])))
    (is (= :stale (:path next)))
    (is (= 3 (get-in next [:reply :result :saved-revn])))))

(defn- replace-data
  [id change]
  (let [file (bfc/get-file th/*system* id :realize? true)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (fdata/with-tracked-pointers cfg
                    (bfc/update-file! cfg (update file :data change)))))))

(deftest same-revision-different-fragment-still-repairs-unrelated-damage
  (let [[params proof] (setup)]
    (replace-data (:id params) #(assoc-in % [:pages-index page :objects @#'eq/rect-a :frame-id] (uuid/next)))
    (let [{:keys [reply path proof]} (attempt params proof)]
      (is (= :stale path))
      (is (= :before-edit (get-in reply [:result :repair :position])))
      (is (nil? proof)))))

(deftest schema-damage-outside-the-leaf-must-reject-the-edit
  (let [[params proof] (setup)]
    (replace-data (:id params) #(assoc-in % [:pages-index page :name] 42))
    (let [result (attempt params proof)]
      (is (= :stale (:path result)))
      (is (some? (get-in result [:reply :result :rejected])))
      (is (nil? (:proof result))))))

(defn- check-stale
  [k]
  (let [[params proof] (setup)]
    (is (contains? proof k))
    (is (= :stale (:path (attempt params (dissoc proof k)))))))

(deftest rules-change-invalidates-evidence (check-stale :rules))
(deftest features-change-invalidates-evidence (check-stale :features))
(deftest restore-epoch-invalidates-evidence (check-stale :vern))
(deftest dependency-change-invalidates-evidence (check-stale :dependencies))
(deftest main-data-change-invalidates-evidence (check-stale :main))

(deftest linked-libraries-disable-the-shortcut
  (let [[params proof] (setup)
        library        (#'eq/seed-file (#'eq/create-profile) {})]
    (th/db-insert! :file-library-rel {:file-id (:id params) :library-file-id library})
    (let [result (attempt params proof)]
      (is (= :unsupported (:path result)))
      (is (nil? (:proof result))))))

(deftest changed-library-does-not-enable-the-shortcut
  (let [[params proof] (setup)
        profile        (#'eq/create-profile)
        library        (#'eq/seed-file profile {})]
    (th/db-insert! :file-library-rel {:file-id (:id params) :library-file-id library})
    (is (= 1 (get-in (th/command! (request profile library 0 "Library")) [:result :saved-revn])))
    (is (= :unsupported (:path (attempt params proof))))))

(deftest migration-is-never-a-proven-base
  (is (false? (d/strict-context? {::save/save-version :v2 ::save/file-migrated true} false))))

(deftest non-name-operation-keeps-normal-validation
  (let [[params proof] (setup)
        result         (attempt (assoc-in params [:commits 0 :changes 0]
                                          (#'eq/set-attr page leaf :opacity 0.5)) proof)]
    (is (= :ineligible (:path result)))
    (is (= 2 (get-in result [:reply :result :saved-revn])))
    (is (nil? (:proof result)))))

(deftest assumed-evidence-cannot-authorize-a-guarded-save
  (let [[params proof] (setup)
        next           (attempt params (-> proof (dissoc :dependencies :main) (assoc :assumed true))
                                :variant :assumed-both)
        result         (attempt (assoc params :revn 2) (:proof next))]
    (is (= :both (:path next)))
    (is (= :stale (:path result)))))

(deftest failure-reading-evidence-aborts-instead-of-rejecting-the-edit
  (let [[params proof] (setup)
        fail           (fn [& _] (throw (java.sql.SQLException. "Read failed")))
        result         (attempt params proof :bindings {#'d/get-evidence fail})]
    (is (some? (get-in result [:reply :error])))
    (is (nil? (:proof result)))
    (is (= 1 (:revn (bfc/get-file th/*system* (:id params)))))))

(deftest bypassed-validation-cannot-create-evidence
  (let [[params proof] (setup)
        result         (attempt (assoc params :skip-validate true) proof)]
    (is (nil? (:proof result)))
    (is (not (#{:ref :both} (:path result))))))

(deftest derived-writes-outside-the-leaf-force-full-validation
  (let [[params proof] (setup)
        apply-redo     @#'save/apply-redo-changes
        altered        (fn [cfg file changes]
                         (assoc-in (apply-redo cfg file changes)
                                   [:data :pages-index page :objects @#'eq/rect-a :frame-id] (uuid/next)))
        result         (attempt params proof :bindings {#'save/apply-redo-changes altered})]
    (is (= :effect (:path result)))
    (is (some? (get-in result [:reply :result :rejected])))
    (is (nil? (:proof result)))))

(deftest additional-top-level-nil-is-not-a-rename-only-effect
  (let [[params proof] (setup)
        apply-redo     @#'save/apply-redo-changes
        altered        (fn [cfg file changes]
                         (assoc-in (apply-redo cfg file changes) [:data :extra] nil))]
    (is (= :effect (:path (attempt params proof :bindings {#'save/apply-redo-changes altered}))))))

(deftest retry-of-eligible-prefix-still-runs-both-checks
  (let [[params proof] (setup)
        broken         (#'eq/set-attr page leaf :frame-id (uuid/next))
        calls          (volatile! 0)
        check          val/validate-file-schema-affected!
        observe        (fn [file changes] (vswap! calls inc) (check file changes))
        result         (attempt (update params :commits conj (th/editor-commit [broken] 1)) proof
                                :bindings {#'val/validate-file-schema-affected! observe})]
    (is (= :batch (:path result)))
    (is (pos? @calls))
    (is (= 2 (get-in result [:reply :result :saved-revn])))
    (is (some? (get-in result [:reply :result :rejected])))
    (is (nil? (:proof result)))))

(deftest failure-before-validation-cannot-authorize-a-retry
  (let [[params proof] (setup)
        apply-redo     @#'save/apply-redo-changes
        calls          (volatile! 0)
        fail-first     (fn [cfg file changes]
                         (if (= 1 (vswap! calls inc))
                           (throw (ex-info "First attempt failed" {:type :validation}))
                           (apply-redo cfg file changes)))
        result         (attempt params proof :bindings {#'save/apply-redo-changes fail-first})]
    (is (= :retry (:path result)))
    (is (nil? (:proof result)))))

(deftest rollback-discards-evidence-even-after-persistence
  (let [[params proof] (setup)
        persist        save/persist-file!
        issued         (volatile! nil)
        hooks          (d/hooks {} :guarded-both proof issued (volatile! nil) false)
        abort          (fn [cfg file]
                         ((get hooks #'save/persist-file! persist) cfg file)
                         (throw (java.io.IOException. "Abort transaction")))
        result         (with-redefs-fn (assoc hooks #'save/persist-file! abort) #(th/command! params))]
    (is (some? (:error result)))
    (is (nil? @issued))
    (is (= 1 (:revn (bfc/get-file th/*system* (:id params)))))))
