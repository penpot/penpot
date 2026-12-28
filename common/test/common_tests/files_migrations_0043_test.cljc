;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files-migrations-0043-test
  (:require
   [app.common.files.changes :as cpc]
   [app.common.files.changes-json :as changes-json]
   [app.common.files.migrations :as cfm]
   [app.common.types.file :as ctf]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(def ^:private migration-id "0043-normalize-page-flows")

(defn- sample
  []
  (let [file    (ctf/make-file {:name "Legacy flows"})
        page-id (first (get-in file [:data :pages]))
        path    [:data :pages-index page-id]
        board-a (uuid/next)
        board-b (uuid/next)
        flow-id (uuid/next)
        first-flow {:id flow-id :name "Legacy" :starting-frame board-a}
        next-flow  {:id flow-id :name "Canonical" :starting-frame board-b}
        file    (-> file
                    (assoc :migrations (disj cfm/available-migrations migration-id))
                    (assoc-in (conj path :objects board-a) (cts/setup-shape {:id board-a :type :frame}))
                    (assoc-in (conj path :objects board-b) (cts/setup-shape {:id board-b :type :frame})))]
    {:file file :path path :legacy first-flow :canonical next-flow}))

(t/deftest migrates-vector-when-legacy-55-was-already-applied
  (let [{:keys [file path canonical]} (sample)
        file    (assoc-in file (conj path :flows) [canonical])
        result  (cfm/migrate-file file {})]
    (t/is (cfm/need-migration? file))
    (t/is (contains? (:migrations result) migration-id))
    (t/is (= {(:id canonical) canonical} (get-in result (conj path :flows))))
    (t/is (= result (cfm/migrate-file result {})))))

(t/deftest pending-legacy-55-cannot-overwrite-canonical-flows
  (let [{:keys [file path legacy canonical]} (sample)
        file   (-> file
                   (update :migrations disj "legacy-55")
                   (assoc-in (conj path :flows) [canonical])
                   (assoc-in (conj path :options) {:flows [legacy] :background "#123456"}))
        result (cfm/migrate-file file {})]
    (t/is (= {(:id canonical) canonical} (get-in result (conj path :flows))))
    (t/is (= {:background "#123456"} (get-in result (conj path :options))))
    (t/is (= "#123456" (get-in result (conj path :background))))))

(t/deftest migrates-only-legacy-flows-when-55-is-pending
  (let [{:keys [file path legacy]} (sample)
        file   (-> file
                   (update :migrations disj "legacy-55")
                   (assoc-in (conj path :options :flows) [legacy]))
        result (cfm/migrate-file file {})]
    (t/is (= {(:id legacy) legacy} (get-in result (conj path :flows))))
    (t/is (not (contains? (get-in result path) :options)))))

(t/deftest does-not-restore-a-deprecated-copy-when-55-was-already-applied
  (let [{:keys [file path legacy]} (sample)
        file   (assoc-in file (conj path :options :flows) [legacy])
        result (cfm/migrate-file file {})]
    (t/is (identical? (get-in file path) (get-in result path)))
    (t/is (not (contains? (get-in result path) :flows)))))

(t/deftest does-not-validate-a-deprecated-copy-when-55-was-already-applied
  (let [{:keys [file path legacy]} (sample)
        file   (assoc-in file (conj path :options :flows) [(assoc legacy :starting-frame (uuid/next))])
        result (cfm/migrate-file file {})]
    (t/is (identical? (get-in file path) (get-in result path)))
    (t/is (contains? (:migrations result) migration-id))))

(t/deftest pending-55-recovers-a-legacy-list-with-0043-already-applied
  (let [{:keys [file path legacy]} (sample)
        file   (-> file
                   (update :migrations disj "legacy-55")
                   (update :migrations conj migration-id)
                   (assoc-in (conj path :options :flows) [legacy]))
        result (cfm/migrate-file file {})]
    (t/is (= {(:id legacy) legacy} (get-in result (conj path :flows))))
    (t/is (= #{"legacy-55"} (::cfm/migrated (meta result))))))

(t/deftest deferred-flow-recovery-emits-the-installed-content
  (let [{:keys [file path legacy]} (sample)
        file   (-> file
                   (update :migrations disj "legacy-55")
                   (update :migrations conj migration-id)
                   (assoc-in (conj path :options :flows) [legacy]))
        result (cfm/migrate-file file {})
        redo   (-> (cfm/get-emitted-changes result)
                   (changes-json/encode-changes)
                   (changes-json/decode-changes))
        replay (cpc/process-file-changes file redo :exact)]
    (t/is (= {(:id legacy) legacy} (get-in replay (conj path :flows))))
    (t/is (= (:data result) (:data replay)))))

(t/deftest detects-pending-55-in-the-old-numeric-version
  (let [{:keys [file path legacy]} (sample)
        file   (-> file
                   (dissoc :migrations)
                   (assoc-in (conj path :options :flows) [legacy]))]
    (t/is (= {(:id legacy) legacy}
             (get-in (cfm/migrate-file (assoc file :version 54) (delay {})) (conj path :flows))))
    (t/is (not (contains? (get-in (cfm/migrate-file (assoc file :version 55) (delay {})) path) :flows)))))

(t/deftest recorded-55-takes-precedence-over-the-old-numeric-version
  (let [{:keys [file path legacy]} (sample)
        file   (-> file
                   (assoc :version 54)
                   (assoc-in (conj path :options :flows) [legacy]))
        result (cfm/migrate-file file {})]
    (t/is (identical? (get-in file path) (get-in result path)))))

(t/deftest skips-legacy-lists-on-pages-removed-by-57
  (let [{:keys [file]} (sample)
        file   (-> file
                   (update :migrations disj "legacy-55" "legacy-57")
                   (update-in [:data :pages] conj nil)
                   (assoc-in [:data :pages-index nil] {:options {:flows [nil]}}))
        result (cfm/migrate-file file {})]
    (t/is (not (contains? (get-in result [:data :pages-index]) nil)))
    (t/is (not-any? nil? (get-in result [:data :pages])))))

(t/deftest does-not-restore-deprecated-copy-after-removing-invalid-canonical-flow
  (let [{:keys [file path legacy canonical]} (sample)
        file (-> file
                 (update :migrations disj "legacy-55")
                 (assoc-in (conj path :flows) [(assoc canonical :starting-frame (uuid/next))])
                 (assoc-in (conj path :options :flows) [legacy]))
        result (cfm/migrate-file file {})]
    (t/is (= {} (get-in result (conj path :flows))))
    (t/is (not (contains? (get-in result path) :options)))))

(t/deftest repairs-duplicate-legacy-flow-id-with-55-pending
  (let [{:keys [file path legacy canonical]} (sample)
        file (-> file
                 (update :migrations disj "legacy-55")
                 (assoc-in (conj path :options :flows) [legacy canonical]))
        flows-a (get-in (cfm/migrate-file file {}) (conj path :flows))
        flows-b (get-in (cfm/migrate-file file {}) (conj path :flows))]
    (t/is (= flows-a flows-b))
    (t/is (= 2 (count flows-a)))
    (t/is (= legacy (get flows-a (:id legacy))))
    (t/is (= #{"Legacy" "Canonical"} (into #{} (map :name) (vals flows-a))))))

(t/deftest migration-drops-flows-with-missing-boards
  (let [{:keys [file path canonical]} (sample)
        missing (assoc canonical :id (uuid/next) :starting-frame (uuid/next))
        result  (cfm/migrate-file (assoc-in file (conj path :flows) [canonical missing]) {})]
    (t/is (= {(:id canonical) canonical} (get-in result (conj path :flows))))))

(t/deftest migration-preserves-flows-sharing-a-board
  (let [{:keys [file path canonical]} (sample)
        other  (assoc canonical :id (uuid/next) :name "Other")
        result (cfm/migrate-file (assoc-in file (conj path :flows) [canonical other]) {})]
    (t/is (= {(:id canonical) canonical (:id other) other}
             (get-in result (conj path :flows))))))

(t/deftest migration-drops-incomplete-flow-entries
  (let [{:keys [file path canonical]} (sample)
        flows  [nil (dissoc canonical :name) (assoc canonical :id "invalid")
                (assoc canonical :starting-frame nil) canonical]
        result (cfm/migrate-file (assoc-in file (conj path :flows) flows) {})]
    (t/is (= {(:id canonical) canonical} (get-in result (conj path :flows))))))

(t/deftest migration-corrects-mismatched-map-flow-id
  (let [{:keys [file path canonical]} (sample)
        key-id (uuid/next)
        flows  {key-id canonical}
        result (cfm/migrate-file (assoc-in file (conj path :flows) flows) {})]
    (t/is (= {key-id (assoc canonical :id key-id)}
             (get-in result (conj path :flows))))))

(t/deftest repair-migration-reaches-files-with-0043-already-recorded
  (let [{:keys [file path canonical]} (sample)
        key-id (uuid/next)
        file   (-> file
                   (update :migrations conj migration-id)
                   (update :migrations disj "0044-repair-stored-page-flows")
                   (assoc-in (conj path :flows) {key-id canonical}))
        result (cfm/migrate-file file {})]
    (t/is (= {key-id (assoc canonical :id key-id)}
             (get-in result (conj path :flows))))
    (t/is (contains? (:migrations result) "0044-repair-stored-page-flows"))
    (t/is (= result (cfm/migrate-file result {})))))

(t/deftest migration-does-not-resurrect-invalid-flow-containers
  (let [{:keys [file path legacy]} (sample)
        file   (-> file
                   (update :migrations disj "legacy-55")
                   (assoc-in (conj path :flows) nil)
                   (assoc-in (conj path :options :flows) [legacy]))
        result (cfm/migrate-file file {})]
    (t/is (not (contains? (get-in result path) :flows)))
    (t/is (not (contains? (get-in result path) :options)))))
