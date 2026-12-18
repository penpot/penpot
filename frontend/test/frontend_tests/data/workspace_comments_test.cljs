;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-comments-test
  (:require
   [app.common.geom.point :as gpt]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dwc]
   [app.main.data.comments :as dcmt]
   [app.main.data.persistence :as-alias dps]
   [app.main.data.workspace.comments :as dwcm]
   [app.main.data.workspace.edition :as dwe]
   [app.main.errors :as errors]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.store :as st]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(defn- position-fixture
  []
  (let [file-id (uuid/next)
        page-id (uuid/next)
        frame-id (uuid/next)
        thread {:id (uuid/next) :page-id page-id :file-id file-id
                :project-id (uuid/next) :owner-id (uuid/next) :file-name "File"
                :seqn 1 :content "Note" :participants #{} :created-at (ct/now)
                :modified-at (ct/now) :position (gpt/point 1 2) :frame-id frame-id}
        page {:id page-id :objects {} :comment-thread-positions
              {(:id thread) {:position (gpt/point 3 4) :frame-id frame-id}}}]
    {:thread thread
     :state {:current-file-id file-id :current-page-id page-id
             :files {file-id {:data {:pages-index {page-id page}}}}
             :comment-threads {(:id thread) thread}}}))

(defn- sso-error
  []
  (ex-info "SSO" {:type :authentication :code :nitrate-sso-required
                  :organization-id (uuid/next) :team-id (uuid/next)}))

(defn- ^:async observe-position-error
  [event state cause]
  (let [events (atom [])
        errors (atom [])
        calls (atom [])]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [cmd params]
                             (swap! calls conj [cmd params])
                             (->> (rx/throw cause) (rx/observe-on :async))))}
       (await (async/observe (ptk/watch event state nil)
                             :on-next #(swap! events conj %)
                             :on-error #(swap! errors conj %)))))
    {:events @events :errors @errors :calls @calls}))

(defn- ^:async sync-event
  [trigger state]
  (let [events (atom [])
        watcher (dwcm/watch-comment-thread-position-changes (rx/empty))]
    (await (async/observe (ptk/watch watcher state (rx/of trigger))
                          :on-next #(swap! events conj %)))
    (first @events)))

(t/deftest ^:async dragging-preserves-sso-and-optimistic-position
  (let [{:keys [thread state]} (position-fixture)
        cause (sso-error)
        event (dwcm/update-comment-thread-position thread [3 4] (:frame-id thread))
        result (await (observe-position-error event state cause))
        updated (ptk/update (first (:events result)) state)]
    (t/is (identical? cause (first (:errors result))))
    (t/is (= (gpt/point 3 4) (get-in updated [:comment-threads (:id thread) :position])))
    (t/is (= 2 (count (:events result))))
    (t/is (= 1 (count (:calls result))))))

(t/deftest ^:async dragging-keeps-generic-position-error
  (let [{:keys [thread state]} (position-fixture)
        event (dwcm/update-comment-thread-position thread [3 4] (:frame-id thread))
        result (await (observe-position-error event state (ex-info "failure" {})))]
    (t/is (= [{:type :update-comment-thread-position}] (:errors result)))))

(t/deftest ^:async undo-position-sync-preserves-sso-and-local-position
  (let [{:keys [thread state]} (position-fixture)
        position (gpt/point 3 4)
        trigger (ptk/data-event ::dwc/commit
                                {:origin :app.main.data.workspace.undo/undo
                                 :redo-changes [{:type :set-comment-thread-position
                                                 :comment-thread-id (:id thread)
                                                 :frame-id (:frame-id thread)
                                                 :position position}]})
        event (await (sync-event trigger state))
        updated (ptk/update event state)
        cause (sso-error)
        result (await (observe-position-error event updated cause))]
    (t/is (= position (get-in updated [:comment-threads (:id thread) :position])))
    (t/is (identical? cause (first (:errors result))))
    (t/is (= 1 (count (:calls result))))))

(t/deftest ^:async rollback-position-sync-keeps-generic-error
  (let [{:keys [thread state]} (position-fixture)
        trigger (ptk/data-event ::dps/rolled-back {:comment-thread-ids #{(:id thread)}
                                                   :shape-ids #{}})
        restore (await (sync-event trigger state))
        events (atom [])]
    (await (async/observe (ptk/watch restore state nil) :on-next #(swap! events conj %)))
    (let [event (first @events)
          updated (ptk/update event state)
          result (await (observe-position-error event updated (ex-info "failure" {})))]
      (t/is (= (gpt/point 3 4) (get-in updated [:comment-threads (:id thread) :position])))
      (t/is (= [{:type :update-comment-thread-position}] (:errors result))))))

(t/deftest ^:async rollback-position-sync-preserves-sso
  (let [{:keys [thread state]} (position-fixture)
        trigger (ptk/data-event ::dps/rolled-back {:comment-thread-ids #{(:id thread)}
                                                   :shape-ids #{}})
        restore (await (sync-event trigger state))
        events (atom [])
        cause (sso-error)]
    (await (async/observe (ptk/watch restore state nil) :on-next #(swap! events conj %)))
    (let [result (await (observe-position-error (first @events) state cause))]
      (t/is (identical? cause (first (:errors result))))
      (t/is (= 1 (count (:calls result)))))))

(t/deftest ^:async concurrent-position-challenges-start-one-renewal-without-replay
  (let [{:keys [thread state]} (position-fixture)
        cause (sso-error)
        event (dwcm/update-comment-thread-position thread [3 4] (:frame-id thread))
        first-result (await (observe-position-error event state cause))
        second-result (await (observe-position-error event state cause))
        answer (rx/subject)
        calls (atom [])]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [cmd params]
                             (swap! calls conj [cmd params])
                             (->> answer (rx/take 1) (rx/observe-on :async))))
        rt/get-current-query-string (constantly "")
        rt/get-current-href (constantly "https://penpot.example.com/")
        st/emit! mock/noop}
       (errors/on-error (ex-data (first (:errors first-result))))
       (errors/on-error (ex-data (first (:errors second-result))))
       (t/is (= [:check-nitrate-sso] (mapv first @calls)))
       (rx/push! answer {:authorized true :reason :sso-satisfied})
       (rx/end! answer)
       (await (async/settle))
       (t/is (= [:check-nitrate-sso] (mapv first @calls)))))))

(t/deftest test-handle-interrupt-draft
  (t/async
    done
    (let [event  (dwcm/handle-interrupt)
          state  {:comments-local {:draft {:id "draft-id"}}}
          result (ptk/watch event state (rx/empty))]
      (->> result
           (rx/subs!
            (fn [evt]
              (t/is (= ::dcmt/close-comment-thread (ptk/type evt))))
            (fn [err]
              (done)
              (js/console.error err)
              (t/do-report {:type :error :message "Stream error" :actual err}))
            (fn [_]
              (done)))))))

(t/deftest test-handle-interrupt-open
  (t/async
    done
    (let [event  (dwcm/handle-interrupt)
          state  {:comments-local {:open {:id "thread-id"}}}
          result (ptk/watch event state (rx/empty))]
      (->> result
           (rx/subs!
            (fn [evt]
              (t/is (= ::dcmt/close-comment-thread (ptk/type evt))))
            (fn [err]
              (done)
              (js/console.error err)
              (t/do-report {:type :error :message "Stream error" :actual err}))
            (fn [_]
              (done)))))))

(t/deftest test-handle-interrupt-comments-mode
  (t/async
    done
    (let [event  (dwcm/handle-interrupt)
          state  {:workspace-drawing {:tool :comments}}
          result (ptk/watch event state (rx/empty))]
      (->> result
           (rx/subs!
            (fn [evt]
              (t/is (= ::dwe/clear-edition-mode (ptk/type evt))))
            (fn [err]
              (done)
              (js/console.error err)
              (t/do-report {:type :error :message "Stream error" :actual err}))
            (fn [_]
              (done)))))))

(t/deftest test-handle-interrupt-noop
  (t/async
    done
    (let [event    (dwcm/handle-interrupt)
          state    {}
          result   (ptk/watch event state (rx/empty))
          emitted? (atom false)]
      (->> result
           (rx/subs!
            (fn [_]
              (reset! emitted? true))
            (fn [err]
              (done)
              (js/console.error err)
              (t/do-report {:type :error :message "Stream error" :actual err}))
            (fn [_]
              (t/is (false? @emitted?) "should not emit any events")
              (done)))))))
