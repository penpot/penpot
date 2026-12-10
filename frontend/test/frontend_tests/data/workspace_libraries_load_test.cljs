;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-libraries-load-test
  "Tests for a library of the open file that fails to load."
  (:require
   [app.common.uuid :as uuid]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.libraries :as dwl]
   [app.util.http :as http]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as a]
   [frontend-tests.helpers.http :as h]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(defn- error-of-type
  [type]
  (ex-info "http error" {:type type}))

(defn- invalid-response-error
  []
  (ex-info "invalid get-file response"
           {:type :internal :code :invalid-get-file-response}))

(t/deftest broken-library-error-only-for-backend-errors
  ;; the backend failed to load the library file
  (t/is (true? (dwl/broken-library-error? (error-of-type :server-error))))
  ;; transient or transport errors never disconnect a library
  (doseq [type [:network :offline :bad-gateway :service-unavailable
                :gateway-error :rate-limit nil]]
    (t/is (false? (dwl/broken-library-error? (error-of-type type)))
          (str "type " type)))
  (t/is (false? (dwl/broken-library-error? (js/Error. "boom")))))

(t/deftest invalid-response-error-only-for-the-validator-code
  ;; the get-file response validator rejected the reply
  (t/is (true? (dwl/invalid-response-error? (invalid-response-error))))
  ;; a backend failure is not an unreadable reply
  (t/is (false? (dwl/invalid-response-error? (error-of-type :server-error))))
  (t/is (false? (dwl/invalid-response-error? (error-of-type :gateway-error))))
  (t/is (false? (dwl/invalid-response-error? (js/Error. "boom")))))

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

(t/deftest library-load-failed-keeps-an-unreadable-direct-library-linked
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        other-id   (uuid/next)
        library    {:id library-id :name "Linked library" :is-indirect false}
        state      {:files {library-id {:id library-id}
                            other-id   {:id other-id}}}
        events     (watch-events (dwl/library-load-failed file-id library (invalid-response-error))
                                 state)]
    ;; the reply does not prove the library is broken: drop it, tell the
    ;; user, and never unlink it
    (t/is (= [::dwl/drop-library :app.main.data.notifications/show]
             (mapv ptk/type events)))
    (t/is (not-any? (ptk/type? ::dwl/detach-library) events))
    (t/is (= :warning
             (get-in (ptk/update (second events) {}) [:notification :level])))
    (t/is (= {other-id {:id other-id}}
             (:files (ptk/update (first events) state))))))

(t/deftest library-load-failed-warns-about-an-unreadable-indirect-library
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        library    {:id library-id :name "Indirect library" :is-indirect true}
        events     (watch-events (dwl/library-load-failed file-id library (invalid-response-error))
                                 {})]
    ;; an indirect library is dropped silently when the backend fails, but
    ;; an unreadable reply is reported: its assets are missing from the file
    (t/is (= [::dwl/drop-library :app.main.data.notifications/show]
             (mapv ptk/type events)))))

(t/deftest ^:async library-load-failed-only-drops-an-unknown-cause
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        other-id   (uuid/next)
        library    {:id library-id :name "Library" :is-indirect false}
        state      {:files {library-id {:id library-id}
                            other-id   {:id other-id}}}
        events     (atom [])]
    (await (a/observe (ptk/watch (dwl/library-load-failed file-id library (error-of-type :network))
                                 state (rx/empty))
                      :on-next #(swap! events conj %)))
    (t/is (= [::dwl/drop-library] (mapv ptk/type @events)))
    (when (= [::dwl/drop-library] (mapv ptk/type @events))
      (t/is (= {other-id {:id other-id}}
               (:files (ptk/update (first @events) state)))))))

(t/deftest ^:async invalid-library-response-does-not-detach-the-library
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        other-file (uuid/next)
        library    {:id library-id :name "Linked library" :is-indirect false
                    :modified-at 1 :synced-at 1}
        ;; the library reply is a well-formed 200 that does not validate:
        ;; its id is not the requested one
        respond    (fn [request]
                     (let [cmd (h/url->cmd (str (:uri request)))]
                       (case cmd
                         :get-file-libraries (h/make-transit-response [library])
                         :get-file-object-thumbnails (h/make-transit-response {})
                         :get-file (h/make-transit-response {:id other-file :data {}})
                         (throw (ex-info "unexpected request" {:cmd cmd})))))
        caught     (atom nil)
        events     (atom [])]
    (await
     (mock/with-mocks*
       {http/fetch (mock/stub
                    (fn [request]
                      (->> (rx/of (respond request))
                           (rx/observe-on :async))))}
       (await (a/observe (ptk/watch (#'dw/fetch-libraries file-id #{}) {} (rx/empty))
                         :on-next #(swap! events conj %)
                         :on-error #(reset! caught %)))))

    ;; the broken library does not stop the file: nothing throws, the
    ;; library fails to load and the workspace keeps going
    (let [types (mapv ptk/type @events)]
      (t/is (nil? @caught))
      (t/is (some #{::dwl/library-load-failed} types))
      (t/is (not-any? #{::dwl/detach-library} types))
      (t/is (some #{::dw/all-libraries-resolved} types)))

    ;; the library is dropped from the state with a warning, still linked
    (let [failed (some #(when (ptk/type? ::dwl/library-load-failed %) %) @events)
          state  {:files {library-id {:id library-id}
                          other-file {:id other-file}}}
          nested (watch-events failed state)]
      (t/is (= [::dwl/drop-library :app.main.data.notifications/show]
               (mapv ptk/type nested)))
      (t/is (= :warning
               (get-in (ptk/update (second nested) {}) [:notification :level])))
      (t/is (= {other-file {:id other-file}}
               (:files (ptk/update (first nested) state)))))))
