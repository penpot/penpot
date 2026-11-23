;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-load-test
  (:require
   [app.common.transit :as transit]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.comments :as comments]
   [app.main.data.fonts :as fonts]
   [app.main.data.persistence :as persistence]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.pages :as pages]
   [app.main.data.workspace.versions :as versions]
   [app.main.repo :as rp]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [clojure.string :as str]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.http :as http-mock]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(defn- controlled-request
  []
  (let [subscriber (atom nil)
        stopped    (atom false)]
    {:stream (rx/create (fn [sub]
                          (reset! subscriber sub)
                          #(reset! stopped true)))
     :respond (fn [result]
                (.next ^js @subscriber result)
                (.complete ^js @subscriber))
     :fail (fn [cause] (.error ^js @subscriber cause))
     :stopped stopped}))

(defn- file-with-fragment
  [file-id page-id fragment-id vern]
  {:id file-id
   :revn 5
   :vern vern
   :data {:pages [page-id]
          :pages-index {page-id (transit/->Pointer fragment-id {})}}})

(defn- get-next
  [responses]
  (let [[before] (swap-vals! responses subvec 1)]
    (first before)))

(defn- request-command
  [url]
  (http-mock/url->cmd (first (str/split url #"\?" 2))))

(t/deftest repeated-file-load-unsubscribes-the-old-fragment-and-keeps-the-new-file
  (let [team-id  (uuid/next)
        file-id  (uuid/next)
        page-id  (uuid/next)
        old-id   (uuid/next)
        new-id   (uuid/next)
        commit   (uuid/next)
        edits    [{:redo-changes [{:type :mod-page :id page-id :name "Pending"}]}]
        old      (controlled-request)
        new      (controlled-request)
        files    (atom [(file-with-fragment file-id page-id old-id 1)
                        (file-with-fragment file-id page-id new-id 2)])
        thumbs   (atom [{"thumbnail" "old.svg"} {"thumbnail" "new.svg"}])
        caches   (atom [])
        errors   (atom [])
        loaded   (atom [])
        store    (ptk/store {:state {:current-file-id file-id
                                     :persistence {:queue [commit]
                                                   :index {commit {:id commit :file-id file-id :file-vern 2
                                                                   :commits edits}}}}
                             :on-error #(swap! errors conj %)
                             :on-event #(when (ptk/type? ::dw/bundle-fetched %)
                                          (swap! loaded conj (:vern (:file @%))))})]
    (with-redefs [cf/flags (conj cf/flags :file-catch-up)
                  rp/cmd! (mock/stub (fn [cmd params]
                                       (case cmd
                                         :get-file (do (swap! caches conj (::rp/cache (meta params)))
                                                       (rx/of (get-next files)))
                                         :get-file-object-thumbnails (rx/of (get-next thumbs))
                                         :get-file-fragment (:stream (if (= old-id (:fragment-id params)) old new)))))]
      (try
        (ptk/emit! store (dw/initialize-file team-id file-id))
        (ptk/emit! store (dw/initialize-file team-id file-id))
        (t/is (true? @(:stopped old)))
        ((:respond new) {:data {:id page-id :name "Current"}})
        ((:respond old) {:data {:id page-id :name "Old"}})
        (t/is (empty? @errors))
        (t/is (= [2] @loaded))
        (t/is (= 2 (get-in @store [:files file-id :vern])))
        (t/is (= "Pending" (get-in @store [:files file-id :data :pages-index page-id :name])))
        (t/is (= "new.svg" (get-in @store [:thumbnails "thumbnail" :uri])))
        (t/is (= ["no-store" "no-store"] @caches))
        (t/is (true? (get-in @store [:persistence :file-order file-id :incremental-base])))
        (t/is (= [(assoc (first edits) :undo-uncertain true)]
                 (get-in @store [:persistence :index commit :commits])))
        (finally
          (rx/dispose! store))))))

(t/deftest opening-the-workspace-cancels-an-active-thumbnail-before-fonts-are-ready
  (let [team-id   (uuid/next)
        file-id   (uuid/next)
        thumbnail (controlled-request)
        requests  (atom [])
        errors    (atom [])
        store     (ptk/store {:state {} :on-error #(swap! errors conj %)})]
    (with-redefs [rp/cmd! (mock/stub (fn [cmd _]
                                       (swap! requests conj cmd)
                                       (case cmd
                                         :get-file (rx/of {:id file-id :vern 1})
                                         :get-file-object-thumbnails (:stream thumbnail))))
                  fonts/fetch-fonts (constantly nil)
                  comments/fetch-profiles (constantly nil)
                  comments/retrieve-comment-threads (constantly nil)]
      (try
        (ptk/emit! store (dw/initialize-file team-id file-id))
        (ptk/emit! store (dw/initialize-workspace team-id file-id))
        (t/is (true? @(:stopped thumbnail)))
        (t/is (= [:get-file :get-file-object-thumbnails] @requests)
              "The new workspace must still wait for fonts")
        (t/is (empty? @errors))
        (finally
          (ptk/emit! store (ptk/data-event ::dw/finalize-workspace))
          (rx/dispose! store))))))

(defn- confirm-restore
  [store version-id]
  (ptk/emit! store (versions/enter-restore version-id))
  (ptk/emit! store (versions/confirm-restore (:token (versions/get-version-controls @store)))))

(defn- check-restore-with-a-superseded-outcome
  [deliver-old]
  (let [team-id   (uuid/next)
        file-id   (uuid/next)
        page-id   (uuid/next)
        old-id    (uuid/next)
        new-id    (uuid/next)
        preview   (uuid/next)
        old       (controlled-request)
        new       (controlled-request)
        files     (atom [(file-with-fragment file-id page-id old-id 1)
                         (file-with-fragment file-id page-id new-id 2)])
        errors    (atom [])
        loaded    (atom [])
        restored  (atom false)
        store-ref (atom nil)
        store     (ptk/store
                   {:state {:current-team-id team-id
                            :current-file-id file-id
                            :current-page-id page-id
                            :files {file-id {:id file-id :vern 1}}
                            :workspace-global {:read-only? true :preview-id preview}
                            :workspace-versions {:backup {:id file-id}}}
                    :on-error #(swap! errors conj %)
                    :on-event (fn [event]
                                (cond
                                  (and (ptk/type? ::dw/file-load-result event)
                                       (compare-and-set! restored false true))
                                  ;; The outcome has left the fetch pipeline, but has
                                  ;; not been handled by the store. Start the restore now.
                                  (confirm-restore @store-ref preview)

                                  (ptk/type? ::dw/bundle-fetched event)
                                  (swap! loaded conj (:vern (:file @event)))))})]
    (reset! store-ref store)
    (with-redefs [persistence/wait-persisted-or-error (mock/stub (fn [] (rx/of nil)))
                  rp/cmd! (mock/stub (fn [cmd params]
                                       (case cmd
                                         :restore-file-snapshot (rx/of nil)
                                         :get-file (rx/of (get-next files))
                                         :get-file-object-thumbnails (rx/of {})
                                         :get-file-fragment (:stream (if (= old-id (:fragment-id params)) old new)))))
                  pages/initialize-page (mock/stub (fn [_ _] identity))]
      (try
        (ptk/emit! store (dw/initialize-file team-id file-id))
        (deliver-old old)
        (t/is @restored)
        (t/is (empty? @loaded))
        (t/is (empty? @errors))
        (t/is (= :loading (:phase (versions/get-version-controls @store))))
        (t/is (= preview (get-in @store [:workspace-global :preview-id])))
        ((:respond new) {:data {:id page-id :name "Restored"}})
        (t/is (= [2] @loaded))
        (t/is (empty? @errors))
        (t/is (= 2 (get-in @store [:files file-id :vern])))
        (t/is (= "Restored" (get-in @store [:files file-id :data :pages-index page-id :name])))
        (t/is (nil? (get-in @store [:workspace-global :preview-id])))
        (t/is (nil? (get-in @store [:workspace-global :read-only?])))
        (t/is (nil? (get-in @store [:workspace-versions :backup])))
        (t/is (nil? (versions/get-version-controls @store)))
        (finally
          (rx/dispose! store))))))

(t/deftest superseded-success-cannot-complete-a-restore
  (check-restore-with-a-superseded-outcome #((:respond %) {:data {:name "Old"}})))

(t/deftest superseded-error-cannot-fail-a-restore
  (check-restore-with-a-superseded-outcome #((:fail %) (js/Error. "Old load failed"))))

(t/deftest a-newer-load-of-the-same-file-completes-a-restore
  (let [team-id  (uuid/next)
        file-id  (uuid/next)
        restored {:id file-id :vern 2 :data {:pages-index {}}}
        pending  (controlled-request)
        loads    (atom [(:stream pending) (rx/of restored)])
        store    (ptk/store {:state {:current-file-id file-id :current-team-id team-id}
                             :on-error #(t/is false (str %))})]
    (with-redefs [persistence/wait-persisted-or-error (mock/stub (fn [] (rx/of nil)))
                  rp/cmd! (mock/stub (fn [cmd _]
                                       (case cmd
                                         :restore-file-snapshot (rx/of nil)
                                         :get-file (get-next loads)
                                         :get-file-object-thumbnails (rx/of {}))))]
      (try
        (confirm-restore store (uuid/next))
        (t/is (= :loading (:phase (versions/get-version-controls @store))))
        (ptk/emit! store (dw/initialize-file team-id file-id))
        (t/is (true? @(:stopped pending)))
        (t/is (nil? (versions/get-version-controls @store)))
        (t/is (= restored (get-in @store [:files file-id])))
        (finally
          (rx/dispose! store))))))

(defn- check-restore-after-navigation
  [start-restore failure reopen]
  (let [team-id    (uuid/next)
        file-id    (uuid/next)
        other-id   (if reopen file-id (uuid/next))
        page-id    (uuid/next)
        preview-id (uuid/next)
        preview    {:read-only? true :preview-id preview-id}
        backup     {:id other-id :vern 4 :data {}}
        other-file (file-with-fragment other-id page-id (uuid/next) 5)
        version-id (uuid/next)
        restore    (controlled-request)
        fragment   (controlled-request)
        requests   (atom [])
        errors     (atom [])
        store      (ptk/store {:state {:current-team-id team-id
                                       :current-file-id file-id
                                       :workspace-load-id (uuid/next)
                                       :current-page-id page-id
                                       :profile {:props {:workspace-visited true}}
                                       :workspace-layout #{}}
                               :on-error #(swap! errors conj %)})]
    (with-redefs [persistence/wait-persisted-or-error (mock/stub (fn [] (rx/of nil)))
                  pages/initialize-page (mock/stub (fn [_ _] identity))
                  rp/cmd! (mock/stub (fn [cmd params]
                                       (case cmd
                                         :restore-file-snapshot (:stream restore)
                                         :get-file (do (swap! requests conj (:id params))
                                                       (rx/of other-file))
                                         :get-file-object-thumbnails (rx/of {})
                                         :get-file-fragment (:stream fragment))))]
      (try
        (start-restore store file-id version-id)
        (ptk/emit! store
                   (dw/finalize-workspace team-id file-id)
                   #(assoc % :current-file-id other-id
                           :workspace-load-id (uuid/next)
                           :workspace-global preview
                           :workspace-versions {:backup backup})
                   (dw/initialize-file team-id other-id))
        (if failure
          ((:fail restore) failure)
          ((:respond restore) nil))
        (t/is (= [other-id] @requests))
        (t/is (false? @(:stopped fragment)))
        ((:respond fragment) {:data {:id page-id :name "Current file"}})
        (t/is (= 5 (get-in @store [:files other-id :vern])))
        (t/is (= preview (:workspace-global @store)))
        (t/is (= backup (get-in @store [:workspace-versions :backup])))
        (t/is (empty? @errors))
        (finally
          (rx/dispose! store))))))

(t/deftest a-late-restore-success-does-not-reload-the-next-file
  (check-restore-after-navigation (fn [store _ id] (confirm-restore store id)) nil false))

(defn- start-plugin-restore
  [resolve store file-id id]
  (ptk/emit! store
             (versions/restore-version-from-plugin file-id id resolve #(t/is false (str %)))))

(t/deftest a-late-plugin-restore-success-does-not-reload-the-next-file
  (let [resolved (atom [])]
    (check-restore-after-navigation (partial start-plugin-restore #(swap! resolved conj %)) nil false)
    (t/is (= [1] @resolved))))

(t/deftest a-late-plugin-restore-success-does-not-reload-a-new-opening-of-the-same-file
  (let [resolved (atom [])]
    (check-restore-after-navigation (partial start-plugin-restore #(swap! resolved conj %)) nil true)
    (t/is (= [1] @resolved))))

(t/deftest a-late-restore-error-does-not-close-the-next-files-preview
  (check-restore-after-navigation (fn [store _ id] (confirm-restore store id))
                                  (js/Error. "Restore failed")
                                  false))

(t/deftest a-current-file-load-still-reports-its-error
  (let [file-id (uuid/next)
        cause   (js/Error. "File load failed")
        errors  (atom [])
        store   (ptk/store {:state {} :on-error #(swap! errors conj %)})]
    (with-redefs [rp/cmd! (mock/stub (fn [id _]
                                       (case id
                                         :get-file (rx/throw cause)
                                         :get-file-object-thumbnails (rx/of {}))))]
      (try
        (ptk/emit! store (dw/initialize-file (uuid/next) file-id))
        (t/is (= [cause] @errors))
        (t/is (nil? (get-in @store [:files file-id])))
        (finally
          (rx/dispose! store))))))

(t/deftest ^:async superseding-a-file-load-aborts-its-pending-fragment-fetch
  (let [team-id  (uuid/next)
        file-id  (uuid/next)
        page-id  (uuid/next)
        old-file (file-with-fragment file-id page-id (uuid/next) 1)
        new-file {:id file-id :vern 2 :data {}}
        files    (atom [old-file new-file])
        signal   (atom nil)
        errors   (atom [])
        store    (ptk/store {:state {} :on-error #(swap! errors conj %)})
        cmd      rp/cmd!
        original (http-mock/install-fetch-mock!
                  (fn [url ^js options]
                    (t/is (= :get-file-fragment (request-command url)))
                    (let [^js abort-signal (.-signal options)]
                      (reset! signal abort-signal)
                      (js/Promise.
                       (fn [_ reject]
                         (.addEventListener abort-signal "abort"
                                            #(reject (.-reason abort-signal))))))))]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub (fn [id params]
                               (case id
                                 :get-file (rx/of (get-next files))
                                 :get-file-object-thumbnails (rx/of {})
                                 (cmd id params))))}
         (ptk/emit! store (dw/initialize-file team-id file-id))
         (t/is (some? @signal))
         (let [^js abort-signal @signal]
           (t/is (false? (.-aborted abort-signal)))
           (ptk/emit! store (dw/initialize-file team-id file-id))
           (t/is (true? (.-aborted abort-signal))))
         (t/is (= 2 (get-in @store [:files file-id :vern])))))
      ;; Let the rejected native fetch settle before checking the store.
      (await (js/Promise.resolve nil))
      (t/is (empty? @errors))
      (finally
        (ptk/emit! store (ptk/data-event ::dw/finalize-workspace))
        (rx/dispose! store)
        (http-mock/restore-fetch! original)))))

(t/deftest ^:async superseding-a-file-load-stops-the-fragment-retry-timer
  (let [team-id  (uuid/next)
        file-id  (uuid/next)
        page-id  (uuid/next)
        old-file (file-with-fragment file-id page-id (uuid/next) 1)
        new-file {:id file-id :vern 2 :data {}}
        files    (atom [old-file new-file])
        requests (atom [])
        waiting  (atom false)
        errors   (atom [])
        timer    (controlled-request)
        store    (ptk/store {:state {} :on-error #(swap! errors conj %)})
        cmd      rp/cmd!
        original (http-mock/install-fetch-mock!
                  (fn [url _]
                    (swap! requests conj (request-command url))
                    (js/Promise.reject (js/TypeError. "Failed to fetch"))))]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub (fn [id params]
                               (case id
                                 :get-file (rx/of (get-next files))
                                 :get-file-object-thumbnails (rx/of {})
                                 (cmd id params))))
          rx/timer (mock/stub (fn [_]
                                (rx/defer (fn []
                                            (reset! waiting true)
                                            (:stream timer)))))}
         (ptk/emit! store (dw/initialize-file team-id file-id))
         (await (async/wait-for #(true? @waiting) "the fragment retry timer started"
                                {:signal (rx/from-atom waiting)}))
         (ptk/emit! store (dw/initialize-file team-id file-id))
         (t/is (true? @(:stopped timer)))
         ((:respond timer) nil)
         (t/is (= [:get-file-fragment] @requests))
         (t/is (= 2 (get-in @store [:files file-id :vern])))
         (t/is (empty? @errors))))
      (finally
        (ptk/emit! store (ptk/data-event ::dw/finalize-workspace))
        (rx/dispose! store)
        (http-mock/restore-fetch! original)))))
