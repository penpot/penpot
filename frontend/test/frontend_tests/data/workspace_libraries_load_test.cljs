;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-libraries-load-test
  "Tests for loading and unpublishing workspace libraries."
  (:require
   [app.common.uuid :as uuid]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.errors :as errors]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.util.i18n :as i18n]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(defn- error-of-type
  [type]
  (ex-info "http error" {:type type}))

(t/deftest broken-library-error-only-for-backend-errors
  ;; the backend failed to load the library file
  (t/is (true? (dwl/broken-library-error? (error-of-type :server-error))))
  ;; transient or transport errors never disconnect a library
  (doseq [type [:network :offline :bad-gateway :service-unavailable
                :gateway-error :rate-limit nil]]
    (t/is (false? (dwl/broken-library-error? (error-of-type type)))
          (str "type " type)))
  (t/is (false? (dwl/broken-library-error? (js/Error. "boom")))))

(defn- watch-events
  "Synchronously collects the events the watch of `event` emits."
  [event state]
  (let [events (atom [])]
    (->> (ptk/watch event state (rx/empty))
         (rx/subs! #(swap! events conj %)))
    @events))

(t/deftest library-load-failed-disconnects-a-direct-library
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        library    {:id library-id :name "Broken" :is-indirect false}
        events     (watch-events (dwl/library-load-failed file-id library (error-of-type :server-error))
                                 {})]
    ;; the library is unlinked from the file and the user is told
    (t/is (= [::dwl/detach-library :app.main.data.notifications/show]
             (mapv ptk/type events)))))

(t/deftest library-load-failed-drops-an-indirect-library
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        other-id   (uuid/next)
        library    {:id library-id :name "Broken" :is-indirect true}
        state      {:files {library-id {:id library-id}
                            other-id   {:id other-id}}}
        events     (watch-events (dwl/library-load-failed file-id library (error-of-type :server-error))
                                 state)]
    ;; an indirect library is not linked to the file: only drop it from the state
    (t/is (= 1 (count events)))
    (t/is (= {other-id {:id other-id}}
             (:files (ptk/update (first events) state))))))

(t/deftest ^:async blocked-unpublish-keeps-the-workspace-library-published
  (let [file-id (uuid/next)
        file    {:id file-id :is-shared true}
        store   (ptk/store {:state {:files {file-id file}}
                            :on-error errors/on-error})
        answer  (rx/subject)
        sent    (atom nil)]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [command params]
                             (reset! sent [command params])
                             (->> answer (rx/take 1) (rx/observe-on :async))))
        st/emit! (mock/stub #(ptk/emit! store %))
        i18n/tr (fn ([key] key) ([key & _] key))}
       (ptk/emit! store (dwl/set-file-shared file-id false))
       (await (async/wait-for #(some? @sent) "the workspace unpublish request"))
       (t/is (= [:set-file-shared {:id file-id :is-shared false}] @sent))
       (t/is (= file (get-in @store [:files file-id])))

       (rx/error! answer (ex-info "Cutover operation is paused"
                                  {:type :restriction :code :cutover-operation-paused}))
       (await (async/wait-for #(:notification @store) "the blocked unpublish warning"))
       (t/is (= file (get-in @store [:files file-id])))
       (t/is (= :warning (get-in @store [:notification :level])))
       (t/is (= "errors.cutover-operation-paused" (get-in @store [:notification :content])))
       (t/is (nil? (:exception @store)))))))

(t/deftest ^:async invalid-library-response-does-not-detach-the-library
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        library    {:id library-id :name "Linked library" :is-indirect false}
        failure    (ex-info "invalid get-file response"
                            {:type :internal :code :invalid-get-file-response})
        caught     (atom nil)
        events     (atom [])
        cmd        (fn [command _]
                     (->> (case command
                            :get-file-libraries (rx/of [library])
                            :get-file (rx/throw failure)
                            :get-file-object-thumbnails (rx/of {})
                            (throw (ex-info "Unexpected library request" {:command command})))
                          (rx/observe-on :async)))]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub cmd)}
       (await (async/observe (ptk/watch (#'dw/fetch-libraries file-id #{}) {} (rx/empty))
                             :on-next #(swap! events conj (ptk/type %))
                             :on-error #(reset! caught %)))))
    (t/is (identical? failure @caught))
    (t/is (not (some #{::dwl/library-load-failed ::dwl/detach-library} @events)))))
