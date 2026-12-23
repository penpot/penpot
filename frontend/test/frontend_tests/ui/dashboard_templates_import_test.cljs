;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.dashboard-templates-import-test
  "The project page shows its loading state while the project file count
  differs from the files in the store. Importing a template from that page
  must leave both in sync."
  (:require
   [app.common.uuid :as uuid]
   [app.main.data.modal :as modal]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.ui.dashboard.templates :as templates]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(defn- import-template
  "Launches the import of a template and returns the callback that the
  import dialog runs when it finishes."
  [emitted team-id project-id default-project-id]
  (#'templates/import-template! {:id "template" :name "Template"}
                                team-id project-id default-project-id "files")
  (let [show  (some #(when (= ::modal/show-modal (ptk/type %)) %) @emitted)
        state (ptk/update show {})]
    (reset! emitted [])
    (get-in state [::modal/modal :props :on-finish-import])))

(t/deftest ^:async import-from-project-page-syncs-the-file-count
  (let [team-id    (uuid/next)
        project-id (uuid/next)
        file       {:id (uuid/next) :project-id project-id :name "Template"}
        emitted    (atom [])
        requests   (atom [])
        store      (ptk/store {:state {:projects {project-id {:id project-id :count 0}}
                                       :files {}}
                               :on-error (fn [cause] (throw cause))})]
    (await
     (mock/with-mocks*
       {st/emit! (mock/stub (fn [& events] (swap! emitted into (filter some? events))))
        rp/cmd!  (mock/stub (fn [cmd & [params]]
                              (swap! requests conj [cmd params])
                              (->> (rx/of (case cmd
                                            (:get-project-files :get-team-recent-files) [file]
                                            nil))
                                   (rx/observe-on :async))))}
       (let [on-finish (import-template emitted team-id project-id (uuid/next))]
         (on-finish)
         (doseq [event @emitted
                 :when (not= :app.main.data.event/event (ptk/type event))]
           (ptk/emit! store event))
         (await (async/wait-for #(= 1 (get-in @store [:projects project-id :count]))
                                "the project file count to include the new file"))
         (t/is (= [(:id file)] (keys (:files @store))))
         (t/is (some #{[:get-project-files {:project-id project-id}]} @requests)))))))

(t/deftest ^:async import-from-projects-page-goes-to-the-recent-files
  (let [emitted (atom [])]
    (await
     (mock/with-mocks*
       {st/emit! (mock/stub (fn [& events] (swap! emitted into (filter some? events))))}
       (let [on-finish (import-template emitted (uuid/next) nil (uuid/next))
             _         (on-finish)
             types     (into #{} (map ptk/type) @emitted)]
         (t/is (contains? types :app.main.data.common/go-to-dashboard-recent))
         (t/is (not (contains? types :app.main.data.project/fetch-files))))))))
