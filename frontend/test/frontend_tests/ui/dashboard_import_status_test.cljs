;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.dashboard-import-status-test
  "How the import wizard applies the messages of a running import to its
  entries. A file that failed its analysis has no file id, and the message
  that brings the resolution of the libraries has none either: such a
  message is about no entry."
  (:require
   [app.common.uuid :as uuid]
   [app.main.ui.dashboard.import :as import]
   [cljs.test :as t :include-macros true]))

(def ^:private update-entry-status
  @#'import/update-entry-status)

(defn- entries
  [file-id]
  [{:file-id file-id :name "card.penpot" :status :import-ready}
   {:name "broken.penpot" :status :analyze-error}])

(t/deftest a-message-updates-the-entry-of-its-file
  (let [file-id (uuid/next)]
    (t/is (= [:import-success :analyze-error]
             (mapv :status (update-entry-status (entries file-id)
                                                {:file-id file-id :status :finish}))))))

(t/deftest a-message-without-a-file-id-leaves-every-entry-alone
  (let [file-id (uuid/next)
        before  (entries file-id)]
    (t/is (= before (update-entry-status before {:libraries-resolution {}})))))
