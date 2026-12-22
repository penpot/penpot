;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.dashboard-import-status-test
  "How the import wizard applies the messages of a running import to its
  entries. A file that failed its analysis has no file id, and the message
  that brings the resolution of the libraries has none either: such a
  message is about no entry. The analysis results replace the entries of
  the dropped files, and a file that failed its analysis stays listed
  with its error whatever result comes after it."
  (:require
   [app.common.uuid :as uuid]
   [app.main.ui.dashboard.import :as import]
   [cljs.test :as t :include-macros true]))

(def ^:private update-entry-status
  @#'import/update-entry-status)

(def ^:private update-with-analyze-result
  @#'import/update-with-analyze-result)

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

(defn- analyze
  "The entries after the analysis `results` arrive, in order, for the
  dropped `files`."
  [files results]
  (reduce update-with-analyze-result ((import/initialize-state files)) results))

(def ^:private dropped
  [{:uri "blob:good" :name "good.penpot"}
   {:uri "blob:broken" :name "broken.penpot"}])

(defn- failed
  [name]
  {:uri (str "blob:" name) :name name :status :error :error "cannot be read"})

(t/deftest a-file-that-failed-its-analysis-stays-after-a-later-result
  (let [file-id (uuid/next)
        result  (analyze dropped [(failed "broken.penpot")
                                  {:uri "blob:good" :name "good.penpot"
                                   :file-id file-id :status :success}])]
    (t/is (= [["broken.penpot" :analyze-error] ["good.penpot" :import-ready]]
             (mapv (juxt :name :status) result)))))

(t/deftest every-file-that-failed-its-analysis-keeps-its-own-entry
  (let [result (analyze dropped [(failed "broken.penpot") (failed "good.penpot")])]
    (t/is (= [["broken.penpot" :analyze-error] ["good.penpot" :analyze-error]]
             (mapv (juxt :name :status) result)))))

(t/deftest a-result-replaces-the-entries-still-being-analyzed
  (let [file-id (uuid/next)
        result  (analyze dropped [{:uri "blob:good" :name "good.penpot"
                                   :file-id file-id :status :success}])]
    (t/is (= [["good.penpot" :import-ready]]
             (mapv (juxt :name :status) result)))))
