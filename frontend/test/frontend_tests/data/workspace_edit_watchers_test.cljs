;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-edit-watchers-test
  "Tests the workspace edit watchers (`dw/initialize-edit-watchers`).

  Their lifecycle: starting them again, as a file reload does, replaces the
  running ones instead of adding a second set. Checked through the undo
  stack watcher, the one whose double would show in the entries an edit
  adds.

  Their load: an edit can start thousands of commits, as the sync of a
  main used all over a file does."
  (:require
   [app.common.test-helpers.composable.comp.setups :as setup]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.main.data.changes :as dch]
   [app.main.data.helpers :as dsh]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.store :as st]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.composable-tests.interpreter :as ftm]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.state :as fths]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each ftm/fixture)

(defn- undo-entries-for-an-edit
  "Install a component with a copy, start the edit watchers `starts` times,
  edit the main child and resolve with the number of undo entries added."
  [starts]
  (ftm/install-situation (setup/simple-component-with-labeled-copy))
  (dotimes [_ (dec starts)]
    (st/emit! (dw/initialize-edit-watchers)))
  (swap! st/state dissoc :workspace-undo)
  (-> (ftm/await-step
       [(dwsh/update-shapes #{(thi/id :main-child)}
                            #(assoc % :fills (ths/sample-fills-color :fill-color "#ff0000")))])
      (.then (fn [_]
               (count (get-in @st/state [:workspace-undo :items]))))))

(t/deftest ^:async restarted-edit-watchers-record-each-commit-once
  (let [once  (await (undo-entries-for-an-edit 1))
        twice (await (undo-entries-for-an-edit 2))]
    (t/is (pos? once))
    (t/is (= once twice))))

(defn- rename-page
  "Commits a rename of the page `page-id`, with `params` for
  `commit-changes`."
  [page-id name & {:as params}]
  (dch/commit-changes (merge {:redo-changes [{:type :mod-page :id page-id :name name}]
                              :undo-changes [{:type :mod-page :id page-id :name "Page 1"}]}
                             params)))

;; Scenario: the watcher that syncs components reacts to an edit with
;; thousands of commits, all of them emitted while that edit is still being
;; recorded. Proves: every commit is recorded and the store goes on, so the
;; next edit applies and gets its undo entry. Before, the recorder queued
;; those commits and ran each one inside the end of the one before; the call
;; stack overflowed and the store stopped with no error, so nothing after it
;; was ever saved.
(t/deftest ^:async thousands-of-commits-started-by-an-edit-leave-the-store-running
  (let [file      (cthf/sample-file :file1 :page-label :page1)
        page-id   (cthf/current-page-id file)
        store     (fths/setup-store file {:renderer :svg})
        total     3000
        recorded  (atom 0)
        page-name #(:name (dsh/lookup-page @store page-id))]
    (try
      (ptk/emit! store (dw/initialize-edit-watchers))
      (->> (ptk/input-stream store)
           (rx/filter dch/changes-recorded?)
           (rx/subs! #(swap! recorded inc)))
      (->> (ptk/input-stream store)
           (rx/filter dch/changes-recorded?)
           (rx/take 1)
           (rx/subs! (fn [_]
                       (dotimes [i total]
                         (ptk/emit! store (rename-page page-id (str "Derived " i)
                                                       :save-undo? false))))))

      (ptk/emit! store (rename-page page-id "Edited"))
      (await (async/settle))
      (t/is (= (inc total) @recorded) "the edit and every commit it started are recorded")

      (ptk/emit! store (rename-page page-id "Edited again"))
      (await (async/settle))
      (t/is (= "Edited again" (page-name)) "the next edit applies")
      (t/is (= ["Edited" "Edited again"]
               (->> (get-in @store [:workspace-undo :items])
                    (mapv (comp :name first :redo-changes))))
            "each edit has its undo entry, in order")
      (finally
        (rx/dispose! store)))))
