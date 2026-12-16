;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.kitchen-assets-test
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.kitchen.asset-sync :as asset-sync]
   [app.common.kitchen.assets :as assets]
   [app.common.logic.libraries :as cll]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.time :as ct]
   [app.common.types.file :as ctf]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(def ^:private asset-types
  {:exp.notes/styles {:schema :any
                      :ref :exp.notes/style
                      :sync (fn [shape style] (assoc shape :name (:name style)))
                      :change-types #{:exp.notes/set-style}}})

(defn- setup
  "A library with the style `:style`, changed at `modified-at`, and a
  file whose `:rect` uses it."
  [& {:keys [modified-at] :or {modified-at (ct/inst "2026-02-01T00:00:00Z")}}]
  (let [library (-> (thf/sample-file :library)
                    (assoc-in [:data :exp.notes/styles (thi/new-id! :style)]
                              {:id (thi/id :style) :name "Styled" :modified-at modified-at}))
        file    (-> (thf/sample-file :file)
                    (tho/add-rect :rect)
                    (tho/add-rect :other)
                    (ths/update-shape :rect :exp.notes/style {:id (thi/id :style)
                                                              :file-id (:id library)}))]
    {:library library :file file}))

(defn- get-style-ref
  [file label]
  (:exp.notes/style (ths/get-shape file label)))

;; ---- Needs sync

(t/deftest a-file-needs-sync-with-an-asset-changed-after-the-last
  (let [{:keys [library file]} (setup)
        changed (assets/extend-used-assets-changed-since (constantly [:core]) asset-types)]
    (t/is (= [:core
              {:shape-id (thi/id :rect)
               :asset-id (thi/id :style)
               :asset-type :exp.notes/styles
               :container-id (thf/current-page-id file)}]
             (changed (:data file) library (ct/inst "2026-01-01T00:00:00Z"))))
    (t/is (= [:core] (changed (:data file) library (ct/inst "2026-03-01T00:00:00Z"))))))

(t/deftest a-sync-date-can-be-zero
  (let [{:keys [library file]} (setup)
        changed (assets/extend-used-assets-changed-since (constantly []) asset-types)]
    (t/is (= 1 (count (changed (:data file) library 0))))))

(t/deftest an-asset-of-another-library-needs-no-sync
  (let [{:keys [file]} (setup)
        other   (thf/sample-file :other-library)
        changed (assets/extend-used-assets-changed-since (constantly []) asset-types)]
    (t/is (empty? (changed (:data file) other 0)))))

;; ---- Sync

(defn- sync-file
  [{:keys [library file]} asset-type]
  (let [sync      (asset-sync/extend-sync-file-changes cll/generate-sync-file-changes asset-types)
        libraries {(:id file) file (:id library) library}
        changes   (sync (pcb/empty-changes) nil asset-type (:id file) nil (:id library) libraries (:id file))]
    (thf/apply-changes file changes)))

(t/deftest sync-gives-the-shape-the-asset-values
  (let [ctx    (setup)
        synced (sync-file ctx nil)]
    (t/is (= "Styled" (:name (ths/get-shape synced :rect))))
    (t/is (not= "Styled" (:name (ths/get-shape synced :other))))))

(t/deftest sync-of-the-asset-type-alone
  (let [ctx (setup)]
    (t/is (= "Styled" (:name (ths/get-shape (sync-file ctx :exp.notes/styles) :rect))))
    (t/is (not= "Styled" (:name (ths/get-shape (sync-file ctx :colors) :rect))))))

(t/deftest sync-undo-puts-the-old-values-back
  (let [{:keys [library file]} (setup)
        sync      (asset-sync/extend-sync-file-changes cll/generate-sync-file-changes asset-types)
        libraries {(:id file) file (:id library) library}
        changes   (sync (pcb/empty-changes) nil nil (:id file) nil (:id library) libraries (:id file))
        undone    (thf/apply-undo-changes (thf/apply-changes file changes) changes)]
    (t/is (= (ths/get-shape file :rect) (ths/get-shape undone :rect)))))

(t/deftest the-check-before-sync-stops-at-the-first-change
  (let [{:keys [library file]} (setup)
        sync      (asset-sync/extend-sync-file-changes cll/generate-sync-file-changes asset-types)
        libraries {(:id file) file (:id library) library}]
    (t/is (= 1 (count (:redo-changes (sync (pcb/empty-changes) nil nil (:id file) nil (:id library)
                                           libraries (:id file) true)))))))

;; ---- Absorb and detach

(t/deftest absorb-copies-the-asset-and-points-the-shape-at-the-file
  (let [{:keys [library file]} (setup)
        absorb (assets/extend-absorb-assets ctf/absorb-assets asset-types)
        data   (absorb (:data file) (:data library))]
    (t/is (= (get-in library [:data :exp.notes/styles (thi/id :style)])
             (get-in data [:exp.notes/styles (thi/id :style)])))
    (t/is (= {:id (thi/id :style) :file-id (:id file)}
             (get-style-ref (assoc file :data data) :rect)))))

(t/deftest absorb-leaves-assets-of-other-libraries
  (let [{:keys [file]} (setup)
        absorb (assets/extend-absorb-assets ctf/absorb-assets asset-types)
        data   (absorb (:data file) (:data (thf/sample-file :other-library)))]
    (t/is (nil? (:exp.notes/styles data)))
    (t/is (= (get-style-ref file :rect) (get-style-ref (assoc file :data data) :rect)))))

(t/deftest detach-drops-references-to-other-files
  (let [{:keys [file]} (setup)
        detach (assets/extend-detach-external-references ctf/detach-external-references asset-types)
        file'  (detach file (:id file))]
    (t/is (not (contains? (ths/get-shape file' :rect) :exp.notes/style)))
    (t/is (= (:name (ths/get-shape file :rect)) (:name (ths/get-shape file' :rect))))))

(t/deftest detach-keeps-references-to-the-file-itself
  (let [{:keys [file]} (setup)
        own    (ths/update-shape file :rect :exp.notes/style {:id (thi/id :style) :file-id (:id file)})
        detach (assets/extend-detach-external-references ctf/detach-external-references asset-types)]
    (t/is (= (get-style-ref own :rect) (get-style-ref (detach own (:id file)) :rect)))))

;; ---- What a library's users hear about

(t/deftest library-changes-include-the-asset-change-types
  (let [library-change? (assets/extend-library-change #(= :mod-color (:type %)) asset-types)]
    (t/is (library-change? {:type :mod-color}))
    (t/is (library-change? {:type :exp.notes/set-style}))
    (t/is (not (library-change? {:type :exp.notes/other})))))

(t/deftest the-sync-takes-the-asset-types
  (t/is (= #{:colors :exp.notes/styles}
           (assets/extend-asset-type-keys #{:colors} asset-types))))
