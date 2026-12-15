;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.kitchen-test
  "Turning Kitchen experiments on and off writes the user's
  `:experiments` profile prop."
  (:require
   [app.main.data.kitchen :as dk]
   [app.main.data.profile :as du]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.kitchen :as kitchen]
   [potok.v2.core :as ptk]))

(defn- state-with-experiments
  [experiments]
  {:profile {:props {:experiments experiments}}})

(defn- ^:async apply-event
  "Runs `event` against `state` and returns the state after the props
  update it emits. The RPC call of that update is not run."
  [event state]
  (let [events (atom [])
        done   (async/observe (ptk/watch event state (rx/subject))
                              :on-next #(swap! events conj %))]
    (await done)
    (t/is (= [::du/update-profile-props] (map ptk/type @events)))
    (reduce #(ptk/update %2 %1) state @events)))

(defn- get-experiments
  [state]
  (get-in state [:profile :props :experiments]))

(t/deftest ^:async enable-experiment-adds-it-to-the-profile
  (let [state (await (kitchen/with-installed
                       #(apply-event (dk/enable-experiment :viewer-board-link)
                                     (state-with-experiments nil))))]
    (t/is (= {:viewer-board-link {}} (get-experiments state)))))

(t/deftest ^:async disable-experiment-removes-it-from-the-profile
  (let [state (await (apply-event (dk/disable-experiment :viewer-board-link)
                                  (state-with-experiments {:viewer-board-link {}
                                                           :font-change {}})))]
    (t/is (= {:font-change {}} (get-experiments state)))))

(t/deftest ^:async select-experiment-variant-stores-it-in-the-profile
  (let [state (await (kitchen/with-installed
                       #(apply-event (dk/select-experiment-variant :double-click-last-shape :last-size)
                                     (state-with-experiments nil))))]
    (t/is (= {:double-click-last-shape {:variant :last-size}} (get-experiments state)))))

(t/deftest ^:async enable-experiment-adds-what-it-requires
  (let [state (await (kitchen/with-installed
                       #(apply-event (dk/enable-experiment :notes-list)
                                     (state-with-experiments nil))))]
    (t/is (= {:notes-list {} :shape-notes {}} (get-experiments state)))))

(t/deftest ^:async disable-experiment-removes-what-requires-it
  (let [state (await (kitchen/with-installed
                       #(apply-event (dk/disable-experiment :shape-notes)
                                     (state-with-experiments {:notes-list {}
                                                              :shape-notes {}
                                                              :font-change {}}))))]
    (t/is (= {:font-change {}} (get-experiments state)))))

(t/deftest active-experiments-come-from-the-profile
  (kitchen/with-installed
    (fn []
      (t/is (= {:double-click-last-shape :last-size}
               (dk/get-active-experiments
                (state-with-experiments {:double-click-last-shape {:variant :last-size}
                                         :not-installed {}})))))))

(t/deftest no-experiment-is-active-when-none-is-installed
  (t/is (= {} (dk/get-active-experiments
               (state-with-experiments {:double-click-last-shape {:variant :last-size}})))))
