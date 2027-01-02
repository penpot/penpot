;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.helpers.state
  (:require
   [app.common.pprint :refer [pprint]]
   [app.common.schema :as sm]
   [app.common.test-helpers.files :as cthf]
   [app.common.uuid :as uuid]
   [app.main.data.workspace.layout :as layout]
   [app.main.data.workspace.thumbnails :as dwth]
   [app.main.features :as features]
   [beicon.v2.core :as rx]
   [cljs.test :as t]
   [potok.v2.core :as ptk]))

(def ^private initial-state
  {:workspace-layout layout/default-layout
   :workspace-global layout/default-global
   :current-file-id nil
   :current-page-id nil
   :features-team #{"components/v2"}
   ;; With :render-switch enabled by default, render-wasm/v1 follows the
   ;; profile renderer preference instead of the global feature flag alone.
   :profile {:props {:renderer :wasm}}})

(defn- report-error
  [cause]
  (js/console.error "STORE ERROR" (.-stack cause))
  (t/do-report {:type :error :message "Store error" :actual cause})
  (when-let [data (some-> cause ex-data ::sm/explain)]
    (pprint (sm/humanize-explain data))))

(defn setup-store
  ([file] (setup-store file nil))
  ([file {:keys [renderer libraries on-error] :or {on-error report-error} :as _opts}]
   (let [load-id (when (seq libraries) (uuid/next))
         linked  (fn [library]
                   (merge {:library-of (:id file) :library-link-id [load-id (uuid/next)]}
                          library))
         state   (-> initial-state
                     (cond-> load-id (assoc :workspace-load-id load-id))
                     (assoc :current-file-id (:id file)
                            :current-page-id (cthf/current-page-id file)
                            :permissions {:can-edit true}
                            :files (into {(:id file) file}
                                         (map (juxt :id linked))
                                         libraries))
                     (cond-> (some? renderer)
                       (assoc-in [:profile :props :renderer] renderer)))
         store   (ptk/store {:state state :on-error on-error})]
     ;; Unit tests skip team/workspace bootstrap; mirror team init so
     ;; :features is populated the same way as features/initialize does in app.
     (ptk/emit! store (features/initialize #{}))
     store)))

(defonce ^:private thumbnail-originals (atom nil))

(defn- noop-thumbnail-event
  []
  (ptk/reify ::noop-thumbnail
    ptk/WatchEvent
    (watch [_ _ _] (rx/empty))))

(defonce ^:private thumbnail-rendering-original (atom nil))

(defn stub-thumbnail-rendering
  "Replaces `dwth/update-thumbnail` with a no-op event for the whole test
  process. The thumbnail queue is global and deferred, so work enqueued in
  one test can render in another one; rendering needs a DOM that the headless
  runner lacks. Installed once by the test runner before any test runs."
  []
  (when (nil? @thumbnail-rendering-original)
    (reset! thumbnail-rendering-original dwth/update-thumbnail)
    (set! dwth/update-thumbnail (fn [& _] (noop-thumbnail-event)))))

(defn get-original-update-thumbnail
  "Returns the real event constructor for tests that stub the render queue."
  []
  (or @thumbnail-rendering-original dwth/update-thumbnail))

(defn- noop-update-thumbnail
  [_file-id _page-id _frame-id _tag _requester]
  (noop-thumbnail-event))

(defn- noop-clear-thumbnail
  ([_file-id _page-id _frame-id _tag]
   (noop-thumbnail-event))
  ([_file-id _object-id]
   (noop-thumbnail-event)))

(defn stub-thumbnails
  "Replaces `dwth/update-thumbnail` and `dwth/clear-thumbnail` with no-op
  events, so no thumbnail render or timer outlives a test: rendering needs a
  DOM that the headless runner lacks. Undo with `restore-thumbnails`."
  []
  (when (nil? @thumbnail-originals)
    (reset! thumbnail-originals {:update dwth/update-thumbnail
                                 :clear  dwth/clear-thumbnail})
    (set! dwth/update-thumbnail noop-update-thumbnail)
    (set! dwth/clear-thumbnail noop-clear-thumbnail)))

(defn restore-thumbnails
  "Restores the functions saved by `stub-thumbnails`."
  []
  (when-let [{:keys [update clear]} @thumbnail-originals]
    (set! dwth/update-thumbnail update)
    (set! dwth/clear-thumbnail clear)
    (reset! thumbnail-originals nil)))

(defn run-store
  "Run `events` through `store` until it terminates.

  `done` is called once when the run finishes, on success or on a stream
  error, so `t/async` tests can complete. `completed-cb` receives the final
  state just before a successful completion."
  ([store done events completed-cb]
   (run-store store done events completed-cb nil))
  ([store done events completed-cb stopper]
   (let [stream    (ptk/input-stream store)
         stopper-s (if (fn? stopper)
                     (stopper stream)
                     (rx/filter #(= :the/end %) stream))]

     (->> stream
          (rx/take-until stopper-s)
          (rx/last)
          (rx/tap (fn [_]
                    (completed-cb @store)))
          (rx/subs! (fn [_] nil)
                    (fn [cause]
                      (done)
                      (js/console.error "[error]:" cause)
                      (t/do-report {:type :error :message "Stream error" :actual cause}))
                    (fn [_]
                      (done)
                      #_(js/console.debug "[complete]"))))

     (doseq [event events]
       (ptk/emit! store event))

     (ptk/emit! store :the/end))))

(defn run-store-promise
  "Like `run-store`, but resolves with the final state and rejects on stream
  errors. Intended for `^:async` tests that await instead of using `done`."
  [store events]
  (js/Promise.
   (fn [resolve reject]
     ;; `run-store` calls `done` on success too, and calls `completed-cb`
     ;; before it. Track the resolved state so only a real stream error
     ;; rejects the promise.
     (let [resolved? (volatile! false)]
       (run-store store
                  (fn []
                    (when-not @resolved?
                      (reject (js/Error. "Store stream error"))))
                  events
                  (fn [state]
                    (vreset! resolved? true)
                    (resolve state)))))))

(defn get-file-from-state
  [state]
  (let [file-id (:current-file-id state)]
    (get-in state [:files file-id])))
