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
   [app.main.data.workspace.libraries :as dwl]
   [cljs.test :as t :include-macros true]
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

;; Scenario: another session saves the shared library open here, so its
;; change comes as a file change and again as a library change. Proves:
;; the library change leaves the open file to the file change, which
;; already applied it under the edits of this session not saved yet.
(t/deftest the-change-of-the-open-library-leaves-its-data
  (let [file-id (uuid/next)
        file    (named-root file-id "local edit")
        state   {:current-file-id file-id
                 :files {file-id file}}
        event   (dwl/ext-library-changed file-id (ct/now) 9 (rename-root file "peer edit"))
        state'  (ptk/update event state)]
    (t/is (= "local edit" (root-name state' file-id)))
    (t/is (= 7 (get-in state' [:files file-id :revn])))))

;; Scenario: another session saves a library of the open file. Proves:
;; the library takes the change and its revision.
(t/deftest the-change-of-another-library-is-applied
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        library    (named-root library-id "before")
        state      {:current-file-id file-id
                    :files {file-id (named-root file-id "file")
                            library-id library}}
        event      (dwl/ext-library-changed library-id (ct/now) 9 (rename-root library "after"))
        state'     (ptk/update event state)]
    (t/is (= "after" (root-name state' library-id)))
    (t/is (= 9 (get-in state' [:files library-id :revn])))))
