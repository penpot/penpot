;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-newer-copies-test
  "Actions on copies whose overrides were written by a newer version only warn
  the user."
  (:require
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.time :as ct]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as dps]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.repo :as rp]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.pages :as thp]
   [frontend-tests.helpers.state :as ths]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before thp/reset-idmap!})

(defn- setup-file
  "A component with a copy that has the override `group`."
  [group]
  (let [file (-> (cthf/sample-file :file1 :page-label :page1)
                 (ctho/add-simple-component :other :other-main :other-child)
                 (ctho/add-simple-component-with-copy :card :card-main :card-child :copy))]
    (assoc-in file
              [:data :pages-index (cthf/current-page-id file) :objects (cthi/id :copy) :touched]
              #{group})))

(defn- event-types
  "The types of the events that `event` emits on a workspace with `file`
  open and the copy selected."
  [file event]
  (let [state  @(ths/setup-store file)
        state  (assoc-in state [:workspace-local :selected] #{(cthi/id :copy)})
        events (atom [])]
    (rx/sub! (ptk/watch event state (rx/empty))
             #(when (some? %) (swap! events conj (ptk/type %))))
    @events))

(t/deftest reset-warns-on-a-newer-copy
  (let [file (setup-file :flip-group)]
    (t/is (= [::ntf/show] (event-types file (dwl/reset-component (cthi/id :copy)))))))

(t/deftest detach-warns-on-a-newer-copy
  (let [file (setup-file :flip-group)]
    (t/is (= [::ntf/show] (event-types file (dwl/detach-component (cthi/id :copy)))))))

(t/deftest detach-selected-warns-on-a-newer-copy
  (let [file (setup-file :flip-group)]
    (t/is (= [::ntf/show] (event-types file dwl/detach-selected-components)))))

(t/deftest update-main-warns-on-a-newer-copy
  (let [file (setup-file :flip-group)]
    (t/is (= [::ntf/show]
             (event-types file (dwl/update-component-sync (cthi/id :copy) (:id file)))))))

(t/deftest swap-warns-on-a-newer-copy
  (let [file (setup-file :flip-group)]
    (t/is (= [::ntf/show]
             (event-types file (dwl/component-swap (cths/get-shape file :copy)
                                                   (:id file)
                                                   (:id (cthc/get-component file :other))
                                                   false))))))

(defn- setup-nested-file
  "A copy of an outer main whose nested card has the override `group`."
  [group]
  (let [file (-> (cthf/sample-file :file1 :page-label :page1)
                 (ctho/add-simple-component :other :other-main :other-child)
                 (ctho/add-simple-component :card :card-main :card-child)
                 (ctho/add-frame :outer-main)
                 (cthc/instantiate-component :card :outer-card :parent-label :outer-main)
                 (cthc/make-component :outer :outer-main)
                 (cthc/instantiate-component :outer :outer-copy :children-labels [:nested-card]))]
    (assoc-in file
              [:data :pages-index (cthf/current-page-id file) :objects (cthi/id :outer-card) :touched]
              #{group})))

(defn- swap-nested-card
  [file keep-touched?]
  (event-types file (dwl/component-swap (cths/get-shape file :nested-card)
                                        (:id file)
                                        (:id (cthc/get-component file :other))
                                        keep-touched?)))

(t/deftest variant-switch-warns-on-newer-overrides-of-an-outer-main
  (t/is (= [::ntf/show] (swap-nested-card (setup-nested-file :flip-group) true))))

(t/deftest swap-works-on-newer-overrides-of-an-outer-main
  (let [types (swap-nested-card (setup-nested-file :flip-group) false)]
    (t/is (seq types))
    (t/is (not-any? #{::ntf/show} types))))

(t/deftest variant-switch-works-on-overrides-of-this-version-in-an-outer-main
  (let [types (swap-nested-card (setup-nested-file :fill-group) true)]
    (t/is (seq types))
    (t/is (not-any? #{::ntf/show} types))))

(defn- setup-swapped-file
  "An outer copy with the override `group` whose nested card was swapped by this
  version."
  [group]
  (let [file (-> (setup-nested-file :fill-group)
                 (ctho/swap-component-in-shape :nested-card :other :new-shape-label :nested-other))]
    (assoc-in file
              [:data :pages-index (cthf/current-page-id file) :objects (cthi/id :outer-copy) :touched]
              #{group})))

(t/deftest reset-of-a-swap-warns-inside-a-newer-copy
  (t/is (= [::ntf/show] (event-types (setup-swapped-file :flip-group)
                                     (dwl/reset-component (cthi/id :nested-other))))))

(t/deftest reset-of-a-swap-works-inside-a-copy-of-this-version
  (let [types (event-types (setup-swapped-file :fill-group)
                           (dwl/reset-component (cthi/id :nested-other)))]
    (t/is (seq types))
    (t/is (not-any? #{::ntf/show} types))))

(t/deftest reset-works-on-a-copy-of-this-version
  (let [types (event-types (setup-file :fill-group)
                           (dwl/reset-component (cthi/id :copy)))]
    (t/is (seq types))
    (t/is (not-any? #{::ntf/show} types))))

(t/deftest detach-works-on-a-copy-of-this-version
  (let [types (event-types (setup-file :fill-group)
                           (dwl/detach-component (cthi/id :copy)))]
    (t/is (seq types))
    (t/is (not-any? #{::ntf/show} types))))

;; Scenario: a sync of a whole library skips a copy and its save ends well.
;; Proves: the library isn't marked as synced and its sync date stays, so its
;; update is offered again once the copy can be synced.
(t/deftest ^:async a-sync-that-skips-a-copy-leaves-the-library-pending
  (let [library   (-> (cthf/sample-file :library :is-shared true)
                      (ctho/add-simple-component :card :card-main :card-child))
        file      (-> (cthf/sample-file :file1 :page-label :page1)
                      (cthc/instantiate-component :card :copy :library library))
        file      (assoc-in file
                            [:data :pages-index (cthf/current-page-id file)
                             :objects (cthi/id :copy) :touched]
                            #{:flip-group})
        synced-at (ct/inst 1000)
        library   (assoc library :library-of (:id file) :synced-at synced-at)
        store     (ths/setup-store file {:libraries [library]})
        waited    (atom false)
        commands  (atom [])]
    (await
     (mock/with-mocks*
       {rx/timer           (mock/stub (fn [& _] (rx/of 0)))
        dps/wait-persisted (mock/stub (fn [& _]
                                        (reset! waited true)
                                        (rx/of :saved)))
        rp/cmd!            (mock/stub (fn [cmd _]
                                        (swap! commands conj cmd)
                                        (rx/of nil)))}
       (ptk/emit! store (dwl/sync-file (:id file) (:id library)))
       (await (async/wait-for #(deref waited) "the sync waits for its save"))
       (await (async/settle))
       (t/is (not-any? #{:update-file-library-sync-status} @commands))
       (t/is (= synced-at (get-in @store [:files (:id library) :synced-at])))))))
