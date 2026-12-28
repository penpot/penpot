;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-libraries-change-test
  "Tests for applying the change of another session to a loaded library."
  (:require
   [app.common.time :as ct]
   [app.common.types.file :as ctf]
   [app.common.uuid :as uuid]
   [app.main.data.workspace.notifications :as dwntf]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [potok.v2.core :as ptk]))

(defn- named-root
  "File `file-id` at revision 7, whose root frame is called `root-name`."
  [file-id root-name]
  (let [data    (ctf/make-file-data file-id)
        page-id (first (get-in data [:pages]))]
    {:id file-id
     :revn 7
     :data (assoc-in data [:pages-index page-id :objects uuid/zero :name] root-name)}))

(defn- rename-root
  "Changes of another session that rename the root frame of `file`."
  [file new-name]
  (let [page-id (first (get-in file [:data :pages]))]
    [{:type :mod-obj
      :id uuid/zero
      :page-id page-id
      :operations [{:type :set :attr :name :val new-name}]}]))

(defn- root-name
  [state file-id]
  (let [data    (get-in state [:files file-id :data])
        page-id (first (:pages data))]
    (get-in data [:pages-index page-id :objects uuid/zero :name])))

(defn- library-change
  [file new-name]
  (dwntf/handle-library-change
   {:type :library-change :file-id (:id file) :modified-at (ct/now)
    :profile-id (uuid/next) :session-id (uuid/next) :revn 9
    :changes (rename-root file new-name)}))

;; Scenario: another session saves the shared library open here, so its
;; change comes as a file change and again as a library change. Proves:
;; the library change leaves the open file to the file change, which
;; already applied it under the edits of this session not saved yet.
(t/deftest ^:async the-change-of-the-open-library-leaves-its-data
  (let [file-id (uuid/next)
        file    (named-root file-id "local edit")
        store   (ptk/store {:state {:current-file-id file-id :files {file-id file}}})]
    (try
      (ptk/emit! store (library-change file "peer edit"))
      (await (async/settle))
      (t/is (= "local edit" (root-name @store file-id)))
      (t/is (= 7 (get-in @store [:files file-id :revn])))
      (finally
        (rx/dispose! store)))))

;; Scenario: another session saves a library of the open file. Proves:
;; the library takes the change and its revision.
(t/deftest ^:async the-change-of-another-library-is-applied
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        library    (assoc (named-root library-id "before") :library-of file-id)
        store      (ptk/store {:state {:current-file-id file-id
                                       :files {file-id (named-root file-id "file") library-id library}}})]
    (try
      (ptk/emit! store (library-change library "after"))
      (await (async/wait-for-store store #(= 9 (get-in @store [:files library-id :revn]))
                                   "the linked library delta installs"))
      (t/is (= "after" (root-name @store library-id)))
      (finally
        (rx/dispose! store)))))
