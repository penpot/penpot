;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files-migrations-0041-test
  (:require
   [app.common.files.migrations :as cfm]
   [app.common.types.file :as ctf]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(def ^:private migration-id "0041-normalize-page-flows")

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

(t/deftest pending-55-recovers-a-legacy-list-with-0041-already-applied
  (let [{:keys [file path legacy]} (sample)
        file   (-> file
                   (update :migrations disj "legacy-55")
                   (update :migrations conj migration-id)
                   (assoc-in (conj path :options :flows) [legacy]))
        result (cfm/migrate-file file {})]
    (t/is (= {(:id legacy) legacy} (get-in result (conj path :flows))))
    (t/is (= #{"legacy-55"} (::cfm/migrated (meta result))))))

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

(t/deftest rejects-invalid-canonical-with-valid-deprecated-copy
  (let [{:keys [file path legacy canonical]} (sample)
        file (-> file
                 (update :migrations disj "legacy-55")
                 (assoc-in (conj path :flows) [(assoc canonical :starting-frame (uuid/next))])
                 (assoc-in (conj path :options :flows) [legacy]))]
    (t/is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                            #"invalid file data"
                            (cfm/migrate-file file {})))))

(t/deftest rejects-duplicate-legacy-flow-id-with-55-pending
  (let [{:keys [file path legacy canonical]} (sample)
        file (-> file
                 (update :migrations disj "legacy-55")
                 (assoc-in (conj path :options :flows) [legacy canonical]))]
    (t/is (thrown-with-msg? #?(:clj Exception :cljs js/Error)
                            #"invalid file data"
                            (cfm/migrate-file file {})))))
