;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-pending-pages-test
  (:require
   [app.common.transit :as t-transit]
   [app.common.uuid :as uuid]
   [app.main.data.workspace.pending-pages :as dwpp]
   [app.main.features.pointer-map :as fpmap]
   [app.main.repo :as rp]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(def file-id (uuid/next))
(def page-a (uuid/next))
(def page-b (uuid/next))

(t/deftest initial-page-is-the-requested-one
  (let [data {:pages [page-a page-b]
              :pages-index {page-a :a page-b :b}}]
    (t/is (= page-b (dwpp/initial-page-id data page-b)))
    (t/is (= page-b (dwpp/initial-page-id data (str page-b))))
    (t/is (= page-a (dwpp/initial-page-id data "not-a-uuid")))
    (t/is (= page-a (dwpp/initial-page-id data nil)))
    (t/is (= page-a (dwpp/initial-page-id data (uuid/next))))))

(t/deftest pending-pages-keep-the-workspace-read-only
  (let [state (dwpp/start {} file-id [page-b])
        msg   {:type :file-change}
        state (ptk/update (dwpp/queue-change file-id msg) state)]
    (t/is (dwpp/loading? state file-id))
    (t/is (dwpp/pending-page? state file-id page-b))
    (t/is (true? (get-in state [:workspace-global :read-only?])))
    (t/is (= [msg] (get-in state [:workspace-pending-pages :changes])))

    (let [state (ptk/update (dwpp/page-loaded file-id page-b {:id page-b}) state)]
      (t/is (not (dwpp/loading? state file-id)))
      (t/is (= {:id page-b}
               (get-in state [:files file-id :data :pages-index page-b])))
      (t/is (nil? (get-in (dwpp/finish state) [:workspace-global :read-only?]))))))

(t/deftest nothing-pending-leaves-state-untouched
  (t/is (= {} (dwpp/start {} file-id []))))

(t/deftest version-preview-stays-read-only
  (let [state {:workspace-global {:read-only? true :preview-id (uuid/next)}}]
    (t/is (true? (get-in (dwpp/finish state) [:workspace-global :read-only?])))))

(t/deftest ^:async resolve-file-fetches-only-requested-pages
  (let [pointer-a (t-transit/->Pointer (uuid/next) {})
        pointer-b (t-transit/->Pointer (uuid/next) {})
        requested (atom [])
        file      {:id file-id
                   :data {:pages [page-a page-b]
                          :pages-index {page-a pointer-a
                                        page-b pointer-b}}}]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [_ {:keys [fragment-id]}]
                             (swap! requested conj fragment-id)
                             (rx/of {:data {:id page-a}})))}
       (await
        (async/->promise
         (->> (fpmap/resolve-file file [page-a])
              (rx/tap (fn [file]
                        (t/is (= [@pointer-a] @requested))
                        (t/is (= {:id page-a}
                                 (get-in file [:data :pages-index page-a])))
                        ;; A pointer left behind would reach the UI as a page
                        (t/is (not (contains? (get-in file [:data :pages-index])
                                              page-b))))))))))))
