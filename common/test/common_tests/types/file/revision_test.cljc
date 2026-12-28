;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns common-tests.types.file.revision-test
  (:require
   [app.common.files.revision-commits :as rc]
   [app.common.types.file.revision :refer [valid-payload?]]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(def ^:private page-id (uuid/next))

(defn- entry
  [& {:as overrides}]
  (merge {:id (uuid/next)
          :base-revn 0
          :undo-group (uuid/next)
          :tags []
          :redo-changes [{:type :mod-page :id page-id :name "Renamed"}]}
         overrides))

(t/deftest accepts-editor-and-system-commits
  (t/is (valid-payload? {:commits [(entry :undo-group nil :tags [:derived/repair])
                                   (entry :tags rc/editor-tags)
                                   (entry :undo-group nil :tags [:derived/media-relink])]})))

(t/deftest accepts-legacy-empty-redo-and-unknown-base
  (t/is (valid-payload? {:commits [(entry :base-revn nil :undo-group nil :redo-changes [])]})))

(t/deftest legacy-replacement-markers-use-the-signed-version-range
  (let [payload {:replacement {:vern -2147483648 :file-media-ids #{}}}]
    (t/is (valid-payload? payload))
    (t/is (not (valid-payload? (assoc-in payload [:replacement :vern] 2147483648))))
    (t/is (not (valid-payload? (assoc payload :commits [(entry)]))))))

(t/deftest accepts-the-shape-validation-marker
  (t/is (valid-payload? {:commits [(entry :redo-changes [{:type :validate-shapes
                                                          :page-id page-id
                                                          :shape-ids [(uuid/next)]
                                                          :context "Test"}])]})))

(t/deftest requires-a-closed-envelope-and-nonempty-commit-vector
  (t/is (not (valid-payload? {})))
  (t/is (not (valid-payload? {:commits []})))
  (t/is (not (valid-payload? {:commits (list (entry))})))
  (t/is (not (valid-payload? {:commits [(entry)] :extra true}))))

(t/deftest requires-all-commit-fields-and-rejects-extra-keys
  (t/is (not (valid-payload? {:commits [(dissoc (entry) :base-revn)]})))
  (t/is (not (valid-payload? {:commits [(dissoc (entry) :undo-group)]})))
  (t/is (not (valid-payload? {:commits [(entry :inverse [])]}))))

(t/deftest rejects-invalid-commit-field-values
  (t/is (not (valid-payload? {:commits [(entry :id "not-a-uuid")]})))
  (t/is (not (valid-payload? {:commits [(entry :base-revn -1)]})))
  (t/is (not (valid-payload? {:commits [(entry :base-revn "0")]})))
  (t/is (not (valid-payload? {:commits [(entry :undo-group 0)]})))
  (t/is (not (valid-payload? {:commits [(entry :tags #{:derived/reflow})]})))
  (t/is (not (valid-payload? {:commits [(entry :tags [:unknown])]})))
  (t/is (not (valid-payload? {:commits [(entry :tags [:derived/reflow :derived/reflow])]})))
  (t/is (not (valid-payload? {:commits [(entry :redo-changes (list {:type :mod-page :id page-id :name "Renamed"}))]})))
  (t/is (not (valid-payload? {:commits [(entry :redo-changes [{:type :mod-page :id "not-a-uuid"}])]}))))
