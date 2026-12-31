;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.comments-unsent-test
  "The text of a reply or an edition stays until it is sent or discarded."
  (:require
   [app.common.geom.point :as gpt]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.main.data.comments :as dcmt]
   [app.main.repo :as rp]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(def ^:private thread
  {:id (uuid/next)
   :page-id (uuid/next)
   :file-id (uuid/next)
   :project-id (uuid/next)
   :owner-id (uuid/next)
   :file-name "file"
   :seqn 1
   :content "hello"
   :participants #{}
   :created-at (ct/now)
   :modified-at (ct/now)
   :position (gpt/point 0 0)})

(def ^:private comment-1
  {:id (uuid/next)
   :thread-id (:id thread)
   :file-id (:file-id thread)
   :owner-id (:owner-id thread)
   :created-at (ct/now)
   :modified-at (ct/now)
   :content "hello"})

(defn- unsent
  [state id]
  (get-in state [:comments-unsent id]))

(defn- ^:async run-events
  "Emits the events one after the other, with `respond` as the backend, and
  returns the last state and the errors."
  [respond & events]
  (let [errors (atom [])
        store  (ptk/store {:state {:comment-threads {(:id thread) thread}
                                   :comments {(:id thread) {(:id comment-1) comment-1}}}
                           :on-error #(swap! errors conj %)})]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub respond)}
       (doseq [event events]
         (ptk/emit! store event)
         (await (async/settle)))))
    {:state @store :errors @errors}))

(defn- answer
  [cmd _]
  (case cmd
    :create-comment      (rx/of (assoc comment-1 :id (uuid/next) :content "reply"))
    :get-comment-thread  (rx/of thread)
    :get-comment-threads (rx/of [thread])
    :update-comment      (rx/of nil)))

(defn- fail
  [_ _]
  (rx/throw (ex-info "offline" {:type :offline})))

(t/deftest ^:async an-unsent-text-survives-closing-and-opening-the-thread
  (let [other-id        (uuid/next)
        {:keys [state]} (await (run-events answer
                                           (dcmt/open-thread thread)
                                           (dcmt/update-unsent (:id thread) "half a rep")
                                           (dcmt/update-unsent other-id "another")
                                           (dcmt/close-thread)
                                           (dcmt/open-thread thread)))]
    (t/is (= "half a rep" (unsent state (:id thread))))
    (t/is (= "another" (unsent state other-id)))))

(t/deftest ^:async a-discarded-text-goes-away
  (let [{:keys [state]} (await (run-events answer
                                           (dcmt/update-unsent (:id thread) "half a rep")
                                           (dcmt/discard-unsent (:id thread))))]
    (t/is (nil? (unsent state (:id thread))))))

(t/deftest ^:async a-blank-text-is-dropped-when-the-thread-opens-again
  (let [blank           (js/String.fromCharCode 8203)
        {:keys [state]} (await (run-events answer
                                           (dcmt/open-thread thread)
                                           (dcmt/update-unsent (:id thread) blank)
                                           (dcmt/close-thread)
                                           (dcmt/open-thread thread)))]
    (t/is (= {} (:comments-unsent state)))))

(t/deftest ^:async sending-a-text-clears-it
  (let [{:keys [state errors]}
        (await (run-events answer
                           (dcmt/update-unsent (:id thread) "reply")
                           (dcmt/update-unsent (:id comment-1) "edited")
                           (dcmt/add-comment thread "reply")
                           (dcmt/update-comment (assoc comment-1 :content "edited"))))]
    (t/is (= {} (:comments-unsent state)))
    (t/is (= [] errors))))

(t/deftest ^:async a-text-that-could-not-be-sent-comes-back
  (let [{:keys [state errors]}
        (await (run-events fail
                           (dcmt/update-unsent (:id thread) "reply")
                           (dcmt/update-unsent (:id comment-1) "edited")
                           (dcmt/add-comment thread "reply")
                           (dcmt/update-comment (assoc comment-1 :content "edited"))))]
    (t/is (= "reply" (unsent state (:id thread))))
    (t/is (= "edited" (unsent state (:id comment-1))))
    (t/is (pos? (count errors)) "the user is still told about the failure")))

(t/deftest ^:async a-failed-send-does-not-overwrite-a-newer-text
  (let [response        (rx/subject)
        {:keys [state]} (await (run-events (fn [cmd _]
                                             (if (= cmd :create-comment) response (rx/of thread)))
                                           (dcmt/update-unsent (:id thread) "first")
                                           (dcmt/add-comment thread "first")
                                           (dcmt/update-unsent (:id thread) "second")
                                           (fn [state]
                                             (rx/error! response (ex-info "offline" {}))
                                             state)))]
    (t/is (= "second" (unsent state (:id thread))))))
