;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-libraries-load-test
  "Tests for opening a file and its linked libraries."
  (:require
   [app.common.transit :as transit]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.persistence :as dps]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.repo :as rp]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.persistence :as thp]
   [potok.v2.core :as ptk]))

(t/deftest ^:async opening-without-catch-up-still-loads-two-fresh-resolved-bases
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        page-id    (uuid/next)
        reads      (atom {})
        pending    {:file-id library-id :file-vern 0
                    :redo-changes [{:type :mod-page :id page-id :name "Buffered"}]}
        store      (ptk/store {:state {:current-file-id file-id :workspace-load-id (uuid/next)
                                       :persistence {:buffer [pending]}}
                               :on-error #(t/is false (str %))})
        request    (fn [cmd {:keys [id file-id] :as params}]
                     (case cmd
                       :get-file-libraries (rx/of [{:id library-id :is-indirect false}])
                       :get-file-object-thumbnails (rx/of {})
                       :get-file-fragment (rx/of {:data {:id page-id :name (str file-id)}})
                       :get-file
                       (do
                         (swap! reads assoc id (::rp/cache (meta params)))
                         (rx/of {:id id :vern 0 :revn 4
                                 :data {:pages-index {page-id (transit/->Pointer (uuid/next) {})}}}))))]
    (try
      (await
       (mock/with-mocks*
         {cf/flags #{} rp/cmd! (mock/stub request)}
         (ptk/emit! store (#'dw/fetch-bundle file-id #{} nil) (#'dw/fetch-libraries file-id #{}))
         (await (async/wait-for-store store #(get-in @store [:files library-id :data])
                                      "the library fragments have resolved"))
         (let [files (:files @store)
               order (get-in @store [:persistence :file-order])]
           (t/is (= {file-id "no-store" library-id "no-store"} @reads))
           (t/is (= (str file-id) (get-in files [file-id :data :pages-index page-id :name])))
           (t/is (= "Buffered" (get-in files [library-id :data :pages-index page-id :name])))
           (t/is (= page-id (get-in files [library-id :data :pages-index page-id :id])))
           (t/is (= file-id (get-in files [library-id :library-of])))
           (t/is (every? #(true? (::dps/fresh-file-read (meta %))) (vals files)))
           (t/is (= 4 (get-in order [file-id :covered]) (get-in order [library-id :covered])))
           (t/is (every? :incremental-base (vals order))))))
      (finally (rx/dispose! store)))))

(t/deftest a-reload-cancels-outstanding-file-and-library-reads
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        stream     (rx/subject)
        reads      (rx/subject)
        events     (atom [])
        request    (fn [cmd _]
                     (case cmd
                       :get-file-libraries (rx/of [{:id library-id}])
                       :get-file-object-thumbnails (rx/of {})
                       :get-file reads))]
    (with-redefs [rp/cmd! (mock/stub request)]
      (let [file      (ptk/watch (#'dw/fetch-bundle file-id #{} nil) {} stream)
            libraries (ptk/watch (#'dw/fetch-libraries file-id #{}) {} stream)
            sub       (->> (rx/merge file libraries)
                           (rx/subs! #(swap! events conj (ptk/type %))))]
        (try
          (t/is (some #{::dwl/libraries-fetched} @events))
          (rx/push! stream (dw/initialize-workspace (uuid/next) file-id))
          (rx/push! reads {:id file-id :revn 0 :vern 0 :data {}})
          (t/is (not-any? #{::dw/bundle-fetched ::dps/linked-library-loaded} @events))
          (finally (rx/dispose! sub)))))))

(t/deftest a-library-detached-during-its-read-stays-detached
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        load-id    (uuid/next)
        scope      {:library-consumer file-id :load-id load-id :library-link-id (uuid/next)}
        library    {:id library-id :vern 0 :revn 2 :data {}}
        state      {:current-file-id file-id :workspace-load-id load-id :files {}}]
    (t/is (= state (ptk/update (dps/linked-library-loaded scope library) state)))))

(t/deftest reopening-finishes-queued-component-effects-before-a-buffered-deletion
  (let [file-id      (uuid/next)
        page-id      (uuid/next)
        shape-id     (uuid/next)
        frame-id     (uuid/next)
        component-id (uuid/next)
        frame        (cts/setup-shape {:id frame-id :type :frame :shapes [shape-id]
                                       :component-id component-id :component-file file-id
                                       :component-root true :main-instance true})
        data         (-> (thp/file-data page-id shape-id "Child" :parent-id frame-id :frame-id frame-id)
                         (assoc-in [:pages-index page-id :objects uuid/zero :shapes] [frame-id])
                         (assoc-in [:pages-index page-id :objects frame-id] frame)
                         (assoc-in [:components component-id] {:id component-id :main-instance-id frame-id}))
        file         {:id file-id :vern 0 :revn 0 :data data}
        entry-id     (uuid/next)
        confirmed-id (uuid/next)
        confirmed    {:type :mod-page :id page-id :name "Already saved"}
        edit         (thp/set-attr page-id shape-id :opacity 0.5)
        deletion     {:type :del-obj :page-id page-id :id shape-id}
        pending      {:queue [confirmed-id entry-id]
                      :index {confirmed-id {:file-id file-id :file-vern 0 :confirmed true
                                            :commits [{:redo-changes [confirmed]}]}
                              entry-id {:file-id file-id :file-vern 0 :commits [{:redo-changes [edit]}]}}
                      :buffer [{:file-id file-id :file-vern 0 :redo-changes [deletion]}]}
        loaded       (ptk/update (#'dw/bundle-fetched {:file file :file-id file-id :thumbnails {}})
                                 {:persistence pending})
        restored     (get-in loaded [:files file-id :data])]
    (t/is (= "Page" (get-in restored [:pages-index page-id :name]))
          "the confirmed prefix cannot overwrite a later page name")
    (t/is (some? (get-in restored [:components component-id :modified-at]))
          "the edit marks its component while the child still exists")
    (t/is (nil? (get-in restored [:pages-index page-id :objects shape-id])))))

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
