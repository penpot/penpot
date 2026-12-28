;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.event-test
  (:require
   [app.common.transit :as transit]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.dashboard :as dashboard]
   [app.main.data.event :as ev]
   [app.main.data.persistence :as persistence]
   [app.main.data.workspace.libraries :as libraries]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.util.globals :refer [global]]
   [app.util.http :as http]
   [app.util.object :as obj]
   [app.util.storage :as storage]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(defn- with-event-callbacks
  "Install a fresh penpotEventCallbacks Map for the body, then restore."
  [setup-fn body-fn]
  (let [prev-map (obj/get global "penpotEventCallbacks")
        m        (js/Map.)]
    (setup-fn m)
    (obj/set! global "penpotEventCallbacks" m)
    (try
      (body-fn)
      (finally
        (if (some? prev-map)
          (obj/set! global "penpotEventCallbacks" prev-map)
          (obj/unset! global "penpotEventCallbacks"))))))

(t/deftest run-event-callbacks-invokes-matching-name
  (let [calls (atom [])]
    (with-event-callbacks
      (fn [m]
        (.set m "disable-webgl-rendering"
              #js [(fn [e] (swap! calls conj e))]))
      (fn []
        (#'ev/run-event-callbacks {:name "disable-webgl-rendering"
                                   :type "action"
                                   :props {:origin "settings"}})
        (t/is (= 1 (count @calls)))
        (let [payload (first @calls)]
          (t/is (= "disable-webgl-rendering" (unchecked-get payload "name")))
          (t/is (= "action" (unchecked-get payload "type")))
          (t/is (= "settings" (unchecked-get (unchecked-get payload "props") "origin"))))))))

(t/deftest run-event-callbacks-ignores-unknown-name
  (let [calls (atom [])]
    (with-event-callbacks
      (fn [m]
        (.set m "disable-webgl-rendering"
              #js [(fn [e] (swap! calls conj e))]))
      (fn []
        (#'ev/run-event-callbacks {:name "enable-webgl-rendering"
                                   :type "action"
                                   :props {}})
        (t/is (empty? @calls))))))

(t/deftest run-event-callbacks-swallows-callback-errors
  (let [calls (atom [])]
    (with-event-callbacks
      (fn [m]
        (.set m "disable-webgl-rendering"
              #js [(fn [_] (throw (js/Error. "host boom")))
                   (fn [e] (swap! calls conj e))]))
      (fn []
        (#'ev/run-event-callbacks {:name "disable-webgl-rendering"
                                   :type "action"
                                   :props {}})
        (t/is (= 1 (count @calls)))
        (t/is (= "disable-webgl-rendering"
                 (unchecked-get (first @calls) "name")))))))

(t/deftest add-event-callback-registers-on-global-map
  (with-event-callbacks
    (fn [_m])
    (fn []
      (let [calls (atom [])]
        (cf/add-event-callback "navigate" (fn [e] (swap! calls conj e)))
        (#'ev/run-event-callbacks {:name "navigate" :type "action" :props {}})
        (t/is (= 1 (count @calls)))
        (t/is (= "navigate" (unchecked-get (first @calls) "name")))))))

(t/deftest prepared-event-does-not-infer-file-team
  (let [file-id (uuid/next)]
    (with-redefs [st/state (atom {:current-team-id (uuid/next)})]
      (t/is (= {:file-id file-id}
               (:props (#'ev/make-event (uuid/next)
                                        (ev/event {::ev/name "open-file"
                                                   :file-id file-id}))))))))

(t/deftest prepared-event-preserves-explicit-team
  (let [dest (uuid/next)]
    (t/is (= dest (get-in (#'ev/make-event (uuid/next)
                                           (ev/event {::ev/name "action"
                                                      :project-id (uuid/next)
                                                      :team-id dest}))
                          [:props :team-id])))))

(t/deftest delayed-save-failure-omits-uncaptured-team
  (let [file-id  (uuid/next)
        event    (#'persistence/save-failed-event {:code :error} file-id {})
        prepared (#'ev/make-event (uuid/next) event)]
    (t/is (= file-id (get-in prepared [:props :file-id])))
    (t/is (not (contains? (:props prepared) :team-id)))))

(t/deftest ^:async delayed-library-usage-events-do-not-inherit-another-team
  (let [previous  @st/state
        file-id   (uuid/next)
        library   (uuid/next)
        project   (uuid/next)
        usage     (rx/subject)
        requested (atom false)
        events    (atom [])
        state     {:current-file-id file-id
                   :current-team-id (uuid/next)
                   :files {file-id {:id file-id :project-id project}}
                   :projects {project {:team-id (uuid/next)}}
                   :shared-files {library {:library-summary {:variants [1]
                                                             :tokens-count 1}}}}
        store     (ptk/store {:state state})
        sub       (rx/sub! (->> (ptk/input-stream store)
                                (rx/filter ptk/data-event?))
                           #(swap! events conj %))]
    (try
      (reset! st/state {:current-team-id (uuid/next) :current-file-id file-id})
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [command _]
                     (case command
                       :link-file-to-library (rx/of [])
                       :get-file-libraries (rx/of [])
                       :get-library-usage (do (reset! requested true) usage))))}
         (ptk/emit! store (libraries/link-file-to-library file-id library))
         (await (async/wait-for #(deref requested) "library usage requested"))
         (reset! st/state {:current-team-id (uuid/next) :current-file-id (uuid/next)})
         (rx/push! usage {:used-in 1})
         (rx/end! usage)
         (await (async/wait-for #(= 2 (count @events)) "library usage events emitted"))))
      (let [prepared (->> @events
                          (filter ptk/data-event?)
                          (map #(#'ev/make-event (uuid/next) %)))]
        (t/is (= #{"link-file-to-library-variants" "link-file-to-library-tokens"}
                 (set (map :name prepared))))
        (t/is (every? #(not (contains? (:props %) :team-id)) prepared)))
      (finally
        (rx/dispose! sub)
        (rx/dispose! store)
        (reset! st/state previous)))))

(t/deftest prepared-move-event-uses-only-explicit-team
  (let [source (uuid/next)
        dest   (uuid/next)
        params {:ids #{(uuid/next)} :project-id (uuid/next)}
        props  (:props (#'ev/make-event (uuid/next)
                                        (dashboard/move-files
                                         (assoc params :team-id dest :source-team-id source))))]
    (t/is (nil? (get-in (#'ev/make-event (uuid/next) (dashboard/move-files params))
                        [:props :team-id])))
    (t/is (= dest (:team-id props)))
    (t/is (= dest (:dest-team-id props)))
    (t/is (= source (:source-team-id props)))))

(t/deftest ^:async selected-files-moves-preserve-team-scope-in-the-collector-buffer
  (let [previous @st/state
        source (uuid/next)
        dest (uuid/next)
        origin (uuid/next)
        target (uuid/next)
        unknown-target (uuid/next)
        state {:current-team-id source
               :selected-files #{(uuid/next)}
               :selected-project origin
               :projects {origin {:team-id source}
                          target {:team-id dest}}}
        stream (rx/subject)
        persisted (atom [])]
    (try
      (reset! st/state state)
      (await
       (mock/with-mocks*
         {storage/user (atom {:profile {:id (uuid/next)}})
          rp/cmd! (mock/stub (fn [_] (rx/of {:flags #{:audit-log}})))
          http/send! (mock/stub (fn [_] (rx/of {:status 204})))
          st/emit! (mock/stub (fn [event]
                                (when (= ::ev/chunk-persisted (ptk/type event))
                                  (swap! persisted into (:chunk @event)))))}
         (ptk/effect (ev/initialize) state stream)
         (let [known (await (async/->promise
                             (ptk/watch (dashboard/move-selected-files {:project-id target})
                                        state (rx/empty))))
               unknown (await (async/->promise
                               (ptk/watch (dashboard/move-selected-files {:project-id unknown-target})
                                          state (rx/empty))))]
           (rx/push! stream known)
           (rx/push! stream unknown)
           (rx/push! stream ::ev/force-persist)
           (await (async/wait-for #(= 2 (count @persisted)) "moves buffered and persisted"))
           (let [known-props (:props (first @persisted))
                 unknown-props (:props (second @persisted))]
             (t/is (= ["move-files" "move-files"] (mapv :name @persisted)))
             (t/is (= target (:project-id known-props)))
             (t/is (= unknown-target (:project-id unknown-props)))
             (t/is (= dest (:team-id known-props)))
             (t/is (= source (:source-team-id known-props)))
             (t/is (= dest (:dest-team-id known-props)))
             (t/is (= source (:source-team-id unknown-props)))
             (t/is (not (contains? unknown-props :team-id)))
             (t/is (not (contains? unknown-props :dest-team-id)))))
         (rx/push! stream (ev/initialize))
         (rx/end! stream)))
      (finally (reset! st/state previous)))))

(t/deftest ^:async navigation-event-uses-destination-team
  (let [previous @st/state
        source   (uuid/next)
        dest     (uuid/next)
        match    (rt/match #{:workspace}
                   (str "?screen=workspace&team-id=" dest))
        route    (rt/navigated match true)]
    (try
      (reset! st/state {:current-team-id source})
      (let [event (await (async/->promise (ptk/watch route @st/state (rx/empty))))
            prepared (#'ev/make-event (uuid/next) event)]
        (t/is (= dest (get-in prepared [:props :team-id]))))
      (finally (reset! st/state previous)))))

(t/deftest ^:async viewer-navigation-does-not-trust-a-url-team-or-share-only-cache
  (let [previous @st/state
        file-id  (uuid/next)
        team-id  (uuid/next)
        share-id (uuid/next)
        match    (rt/match #{:viewer}
                   (str "?screen=viewer&file-id=" file-id
                        "&team-id=" team-id "&share-id=" share-id))
        route    (rt/navigated match true)
        state    {:current-file-id file-id
                  :current-team-id team-id}]
    (try
      (reset! st/state (ptk/update route state))
      (let [event (await (async/->promise (ptk/watch route @st/state (rx/empty))))
            prepared (#'ev/make-event (uuid/next) event)]
        (t/is (not (contains? (:props prepared) :team-id)))
        (t/is (not (contains? (:props prepared) :share-id)))
        (t/is (= (str share-id) (get-in @st/state [:route :query-params :share-id]))))
      (finally (reset! st/state previous)))))

(t/deftest ^:async share-route-collector-buffers-navigation-without-the-share-id
  (let [previous @st/state
        profile-id (uuid/next)
        share-id (uuid/next)
        file-id (uuid/next)
        match (rt/match #{:viewer} (str "?screen=viewer&file-id=" file-id "&share-id=" share-id))
        route (rt/navigated match true)
        stream (rx/subject)
        persisted (atom [])]
    (try
      (reset! st/state (ptk/update route {}))
      (await
       (mock/with-mocks*
         {storage/user (atom {:profile {:id profile-id}})
          rp/cmd! (mock/stub (fn [_] (rx/of {:flags #{:audit-log}})))
          http/send! (mock/stub (fn [_] (rx/of {:status 204})))
          st/emit! (mock/stub (fn [event]
                                (when (= ::ev/chunk-persisted (ptk/type event))
                                  (swap! persisted into (:chunk @event)))))}
         (ptk/effect (ev/initialize) @st/state stream)
         (let [event (await (async/->promise (ptk/watch route @st/state (rx/empty))))]
           (rx/push! stream event)
           (rx/push! stream ::ev/force-persist)
           (await (async/wait-for #(seq @persisted) "navigate buffered and persisted"))
           (let [navigate (first (filter #(= "navigate" (:name %)) @persisted))]
             (t/is (some? navigate))
             (t/is (= (str file-id) (get-in navigate [:props :file-id])))
             (t/is (not (contains? (:props navigate) :share-id)))
             (t/is (= (str share-id) (get-in @st/state [:route :query-params :share-id])))))
         (rx/push! stream (ev/initialize))
         (rx/end! stream)))
      (finally (reset! st/state previous)))))

(t/deftest ^:async navigation-to-unresolved-file-omits-previous-team
  (let [previous @st/state
        match    (rt/match #{:workspace}
                   (str "?screen=workspace&file-id=" (uuid/next)))]
    (try
      (reset! st/state {:current-team-id (uuid/next)})
      (let [event (await (async/->promise
                          (ptk/watch (rt/navigated match true) @st/state (rx/empty))))
            prepared (#'ev/make-event (uuid/next) event)]
        (t/is (nil? (get-in prepared [:props :team-id]))))
      (finally (reset! st/state previous)))))

(t/deftest ^:async navigation-with-invalid-team-omits-it
  (let [previous @st/state
        file-id  (uuid/next)
        match    (rt/match #{:workspace}
                   (str "?screen=workspace&team-id=invalid&file-id=" file-id))]
    (try
      (reset! st/state {:current-team-id (uuid/next)})
      (let [event (await (async/->promise
                          (ptk/watch (rt/navigated match true) @st/state (rx/empty))))
            prepared (#'ev/make-event (uuid/next) event)
            received (transit/decode-str (transit/encode-str prepared))]
        (t/is (not (contains? (:props prepared) :team-id)))
        (t/is (not (contains? (:props received) :team-id)))
        (t/is (= (str file-id) (get-in received [:props :file-id]))))
      (finally (reset! st/state previous)))))

(t/deftest ^:async navigation-with-repeated-team-omits-it
  (let [source   (uuid/next)
        dest     (uuid/next)
        file-id  (uuid/next)
        match    (rt/match #{:workspace}
                   (str "?screen=workspace&team-id=" source "&team-id=" dest "&file-id=" file-id))
        event    (await (async/->promise
                         (ptk/watch (rt/navigated match true)
                                    {:current-team-id source} (rx/empty))))
        prepared (#'ev/make-event (uuid/next) event)
        received (transit/decode-str (transit/encode-str prepared))]
    (t/is (not (contains? (:props prepared) :team-id)))
    (t/is (not (contains? (:props received) :team-id)))
    (t/is (= (str file-id) (get-in prepared [:props :file-id])))))

(t/deftest ^:async navigation-without-destination-ids-does-not-inherit-current-team
  (let [previous @st/state
        match    (rt/match #{:auth-login} "?screen=auth-login")]
    (try
      (reset! st/state {:current-team-id (uuid/next)})
      (let [event (await (async/->promise
                          (ptk/watch (rt/navigated match true) @st/state (rx/empty))))
            prepared (#'ev/make-event (uuid/next) event)]
        (t/is (nil? (get-in prepared [:props :team-id]))))
      (finally (reset! st/state previous)))))

(t/deftest events-enabled?-truth-table
  (t/testing "enabled when audit-log is present"
    (t/is (true? (ev/events-enabled? #{:audit-log}))))
  (t/testing "enabled when telemetry is present"
    (t/is (true? (ev/events-enabled? #{:telemetry}))))
  (t/testing "enabled when both are present"
    (t/is (true? (ev/events-enabled? #{:audit-log :telemetry}))))
  (t/testing "disabled when no event flag is present"
    (t/is (false? (ev/events-enabled? #{})))
    (t/is (false? (ev/events-enabled? #{:graph})))))

(t/deftest ^:async fetch-environment-data-uses-get-environment-data
  (let [data (await
              (mock/with-mocks*
                {rp/cmd! (mock/stub
                          (fn [cmd]
                            (t/is (= :get-environment-data cmd))
                            (rx/of {:deployment "saas"
                                    :flags #{:audit-log}})))}
                (await (async/->promise (ev/fetch-environment-data)))))]
    (t/is (= {:deployment "saas" :flags #{:audit-log}} data))))

(t/deftest ^:async fetch-environment-data-falls-back-to-telemetry-on-error
  (let [data (await
              (mock/with-mocks*
                {rp/cmd! (mock/stub (fn [_cmd] (rx/throw (ex-info "boom" {}))))}
                (await (async/->promise (ev/fetch-environment-data)))))]
    (t/is (= {:flags #{:telemetry}} data))))

(t/deftest snapshot-performance-info-counts-libraries
  (let [file-id  (uuid/next)
        lib-id   (uuid/next)
        other-id (uuid/next)
        unlinked (uuid/next)
        sized    (fn [n] (zipmap (repeatedly n uuid/next) (repeat {})))
        data     (fn [components colors typographies]
                   {:components   (sized components)
                    :colors       (sized colors)
                    :typographies (sized typographies)})
        state    {:files
                  {file-id  {:id file-id
                             :data (-> (data 1 1 1)
                                       (assoc :pages-index (zipmap (repeatedly 2 uuid/next)
                                                                   [{:objects (sized 4)}
                                                                    {:objects (sized 2)}])))}
                   lib-id   {:id lib-id
                             :library-of file-id
                             :data (data 2 3 1)}
                   other-id {:id other-id
                             :library-of file-id
                             :data (data 1 2 2)}
                   unlinked {:id unlinked
                             :library-of (uuid/next)
                             :data (data 3 3 3)}}}
        state'   (ptk/update (#'ev/snapshot-performance-info {:file-id file-id}) state)
        counters (get-in state' [:performance-info :counters])]

    (t/testing "counts shapes of the current file"
      (t/is (= 6 (:total-shapes counters))))

    (t/testing "sums the data of the file and its libraries, not other files"
      (t/is (= 4 (:total-components counters)))
      (t/is (= 6 (:total-colors counters)))
      (t/is (= 4 (:total-typographies counters))))))
