;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.viewer-test
  (:require
   [app.common.features :as cfeat]
   [app.common.transit :as tr]
   [app.common.uuid :as uuid]
   [app.main.data.notifications :as ntf]
   [app.main.data.viewer :as dv]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [beicon.v2.core :as rx]
   [cljs.test :as t]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(def ^:private page-id
  (uuid/custom 1 1))

(defn- base-state
  "Build a minimal viewer state with the given frames and query-params."
  [{:keys [frames index]}]
  {:route {:params {:query {:page-id (str page-id)
                            :index   (str index)}}}
   :viewer {:pages {page-id {:frames frames}}}
   :viewer-local {:viewport-size {:width 1000 :height 800}}})

(t/deftest zoom-to-fit-clamps-out-of-bounds-index
  (t/testing "index exceeds frame count"
    (let [state (base-state {:frames [{:selrect {:width 100 :height 100}}]
                             :index  1})
          result (ptk/update dv/zoom-to-fit state)]
      (t/is (= (get-in result [:viewer-local :zoom-type]) :fit))
      (t/is (number? (get-in result [:viewer-local :zoom])))))

  (t/testing "index is zero with single frame (normal case)"
    (let [state (base-state {:frames [{:selrect {:width 100 :height 100}}]
                             :index  0})
          result (ptk/update dv/zoom-to-fit state)]
      (t/is (= (get-in result [:viewer-local :zoom-type]) :fit))
      (t/is (number? (get-in result [:viewer-local :zoom])))))

  (t/testing "index within valid range with multiple frames"
    (let [state (base-state {:frames [{:selrect {:width 100 :height 100}}
                                      {:selrect {:width 200 :height 200}}]
                             :index  1})
          result (ptk/update dv/zoom-to-fit state)]
      (t/is (= (get-in result [:viewer-local :zoom-type]) :fit))
      (t/is (number? (get-in result [:viewer-local :zoom]))))))

(t/deftest zoom-to-fill-clamps-out-of-bounds-index
  (t/testing "index exceeds frame count"
    (let [state (base-state {:frames [{:selrect {:width 100 :height 100}}]
                             :index  1})
          result (ptk/update dv/zoom-to-fill state)]
      (t/is (= (get-in result [:viewer-local :zoom-type]) :fill))
      (t/is (number? (get-in result [:viewer-local :zoom])))))

  (t/testing "index is zero with single frame (normal case)"
    (let [state (base-state {:frames [{:selrect {:width 100 :height 100}}]
                             :index  0})
          result (ptk/update dv/zoom-to-fill state)]
      (t/is (= (get-in result [:viewer-local :zoom-type]) :fill))
      (t/is (number? (get-in result [:viewer-local :zoom])))))

  (t/testing "index within valid range with multiple frames"
    (let [state (base-state {:frames [{:selrect {:width 100 :height 100}}
                                      {:selrect {:width 200 :height 200}}]
                             :index  1})
          result (ptk/update dv/zoom-to-fill state)]
      (t/is (= (get-in result [:viewer-local :zoom-type]) :fill))
      (t/is (number? (get-in result [:viewer-local :zoom]))))))

(defn ^:async watch-events
  "Collect the events a watch emits, waiting for its stream to terminate."
  [event state]
  (let [out (atom [])]
    (await (async/observe (or (ptk/watch event state nil) (rx/empty))
                          :on-next #(swap! out conj %)))
    @out))

(defn- watch-events-after-update
  "Collect the events an event's watch emits, with the state the store
   would hand it: the store runs `update` first, so `watch` sees the
   result of the event's own update."
  [event state]
  (let [state (if (ptk/update? event) (ptk/update event state) state)]
    (watch-events event state)))

(defn- zoom-state
  "Build a viewer state with the given `:zoom` query param and zoom type."
  [zoom-param zoom-type]
  {:route {:params {:query (cond-> {:page-id (str page-id) :index "0"}
                             (some? zoom-param)
                             (assoc :zoom zoom-param))}}
   :viewer-local (cond-> {}
                   (some? zoom-type)
                   (assoc :zoom-type zoom-type))})

(t/deftest ^:async update-zoom-querystring-does-not-navigate-when-url-already-matches
  (t/testing "zoom type already described by the query string"
    (t/is (empty? (await (watch-events dv/update-zoom-querystring
                                       (zoom-state "fit" :fit))))))

  (t/testing "no zoom type and no zoom query param"
    (t/is (empty? (await (watch-events dv/update-zoom-querystring
                                       (zoom-state nil nil)))))))

(t/deftest ^:async update-zoom-querystring-navigates-when-zoom-changes
  (t/testing "zoom type differs from the query string"
    (let [events (await (watch-events dv/update-zoom-querystring
                                      (zoom-state "fit" :fill)))
          {:keys [id params options]} (some-> (first events) deref)]
      (t/is (= 1 (count events)))
      (t/is (= :viewer id))
      (t/is (= :fill (:zoom params)))
      (t/is (true? (::rt/replace options)))))

  (t/testing "zoom query param absent, other params preserved"
    (let [events (await (watch-events dv/update-zoom-querystring
                                      (zoom-state nil :fit)))
          {:keys [params]} (some-> (first events) deref)]
      (t/is (= 1 (count events)))
      (t/is (= :fit (:zoom params)))
      (t/is (= (str page-id) (:page-id params)))
      (t/is (= "0" (:index params)))))

  (t/testing "zoom type cleared drops the query param"
    (let [events (await (watch-events dv/update-zoom-querystring
                                      (zoom-state "fit" nil)))
          {:keys [params]} (some-> (first events) deref)]
      (t/is (= 1 (count events)))
      (t/is (not (contains? params :zoom))))))

(t/deftest ^:async bundle-fetched-with-zoom-fill-url-does-not-navigate
  ;; Regression test for the React "maximum update depth exceeded"
  ;; error (2.18.0-RC5): loading the viewer with a URL that already
  ;; contains `zoom=fill` re-entered the cycle zoom-to-fill →
  ;; update-zoom-querystring → nav → navigated → zoom-to-fill…,
  ;; because update-zoom-querystring navigated unconditionally.
  ;; At HEAD the guard breaks the cycle, so a bundle fetch must not
  ;; emit any navigation.
  (let [state (as-> (base-state {:frames [{:selrect {:width 100 :height 100}}]
                                 :index  0}) state
                ;; The router stores the same query map under both keys.
                (let [query (assoc (rt/get-params state) :zoom "fill")]
                  (-> state
                      (assoc-in [:route :params :query] query)
                      (assoc-in [:route :query-params] query))))]
    (let [events (await (watch-events (dv/bundle-fetched
                                       {:file {:id page-id
                                               :data {:pages [page-id]
                                                      :pages-index {page-id {:objects {}}}}}
                                        :project {}
                                        :team {:features []}
                                        :share-links []
                                        :libraries []
                                        :users []
                                        :permissions {}
                                        :thumbnails {}})
                                      state))
          ;; `update-page-position-data` and `go-to-frame-auto` are part
          ;; of the normal init sequence; the navigation events are the
          ;; ones that can restart the zoom cycle.
          navigations (filter #(= :app.main.router/navigate (ptk/type %)) events)]
      (t/is (empty? navigations)))))

(defn- minimal-bundle
  [page-ids]
  {:file {:id (uuid/custom 2 2)
          :data {:pages (vec page-ids)
                 :pages-index (into {} (map (fn [id] [id {:objects {}}])) page-ids)}}
   :project {}
   :team {:features []}
   :share-links []
   :libraries []
   :users []
   :permissions {}
   :thumbnails {}})

(defn- route-without-page-id
  []
  (let [query {:file-id (str (uuid/custom 2 2)) :section "interactions" :index "0"}]
    {:route {:params {:query query} :query-params query}}))

(t/deftest ^:async initialize-without-page-id-fetches-the-bundle
  ;; The viewer route passes `:page-id nil` when the URL has none; the
  ;; params check used to reject it before any fetch.
  (let [events (await (watch-events (dv/initialize {:file-id (uuid/custom 2 2)
                                                    :page-id nil
                                                    :share-id nil})
                                    {}))]
    (t/is (= [::dv/fetch-bundle] (map ptk/type (remove nil? events))))))

(defn ^:async fetch-bundle-request
  [params]
  (let [calls  (atom [])
        events (await (watch-events (dv/initialize params) {}))
        fetch  (first (filter #(= ::dv/fetch-bundle (ptk/type %)) events))]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [command params]
                             (swap! calls conj [command params])
                             (rx/of (minimal-bundle []))))}
       (await (watch-events fetch {}))))
    @calls))

(t/deftest ^:async member-viewer-requests-preserved-libraries
  (let [file-id (uuid/custom 2 2)]
    (t/is (= [[:get-view-only-bundle {:file-id file-id
                                      :features cfeat/supported-features
                                      :include-deleted-libraries true}]]
             (await (fetch-bundle-request {:file-id file-id :page-id page-id}))))))

(t/deftest ^:async share-link-viewer-requests-preserved-libraries
  (let [file-id  (uuid/custom 2 2)
        share-id (uuid/custom 4 4)]
    (t/is (= [[:get-view-only-bundle {:file-id file-id
                                      :share-id share-id
                                      :features cfeat/supported-features
                                      :include-deleted-libraries true}]]
             (await (fetch-bundle-request {:file-id file-id
                                           :page-id page-id
                                           :share-id share-id}))))))

(t/deftest ^:async member-viewer-resolves-linked-library-fragments-in-state
  (let [file-id    (uuid/custom 2 2)
        active-id  (uuid/custom 5 1)
        marked-id  (uuid/custom 5 2)
        fragment   (uuid/custom 6 1)
        lib-page   (uuid/custom 7 1)
        calls      (atom [])
        bundle     (assoc (minimal-bundle [])
                          :permissions {:type :membership}
                          :libraries [{:id active-id
                                       :data {:components (tr/->Pointer fragment {})
                                              :pages-index {lib-page (tr/->Pointer fragment {})}}}
                                      {:id marked-id
                                       :deleted-at "marked"
                                       :data {:components (tr/->Pointer fragment {})
                                              :pages-index {lib-page (tr/->Pointer fragment {})}}}])
        events     (await (watch-events (dv/initialize {:file-id file-id}) {}))
        fetch      (first (filter #(= ::dv/fetch-bundle (ptk/type %)) events))
        emitted    (await
                    (mock/with-mocks*
                      {rp/cmd! (mock/stub
                                (fn [command params]
                                  (swap! calls conj [command params])
                                  (case command
                                    :get-view-only-bundle (rx/of bundle)
                                    :get-linked-library-fragment (rx/of {:data {:objects {}}})
                                    (rx/throw (ex-info "unexpected command" {:command command})))))}
                      (await (watch-events fetch {}))))
        event      (first (filter #(= ::dv/bundle-fetched (ptk/type %)) emitted))
        state      (ptk/update event {})]
    (t/is (= #{active-id marked-id}
             (set (map (comp :library-id second)
                       (filter #(= :get-linked-library-fragment (first %)) @calls)))))
    (t/is (every? #(= file-id (get-in % [1 :file-id]))
                  (filter #(= :get-linked-library-fragment (first %)) @calls)))
    (t/is (= {:objects {}} (get-in state [:files active-id :data :components])))
    (t/is (= {:objects {}} (get-in state [:viewer :libraries marked-id :data :pages-index lib-page])))
    (t/is (= {:objects {}} (get-in state [:viewer :libraries active-id :data :pages-index lib-page])))
    (t/is (= {:objects {}} (get-in state [:files marked-id :data :components])))))

(t/deftest ^:async member-viewer-rejects-when-a-library-fragment-fails
  (let [file-id  (uuid/custom 2 2)
        lib-id   (uuid/custom 5 1)
        fragment (uuid/custom 6 1)
        failure  (ex-info "fragment unavailable" {})
        bundle   (assoc (minimal-bundle [])
                        :permissions {:type :membership}
                        :libraries [{:id lib-id :deleted-at "marked"
                                     :data {:components (tr/->Pointer fragment {})
                                            :pages-index {}}}])
        events   (await (watch-events (dv/initialize {:file-id file-id}) {}))
        fetch    (first (filter #(= ::dv/fetch-bundle (ptk/type %)) events))
        emitted  (atom [])
        caught   (atom nil)]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [command _]
                             (case command
                               :get-view-only-bundle (rx/of bundle)
                               :get-linked-library-fragment (rx/throw failure))))}
       (await (async/observe (ptk/watch fetch {} nil)
                             :on-next #(swap! emitted conj %)
                             :on-error #(reset! caught %)))))
    (t/is (= failure @caught))
    (t/is (not-any? #(= ::dv/bundle-fetched (ptk/type %)) @emitted))))

(t/deftest ^:async share-link-viewer-keeps-trimmed-libraries-without-fragment-requests
  (let [file-id  (uuid/custom 2 2)
        share-id (uuid/custom 4 4)
        lib-id   (uuid/custom 5 1)
        library  {:id lib-id :data {:components {:visible {}} :pages [] :pages-index {}}}
        bundle   (assoc (minimal-bundle []) :permissions {:type :share-link} :libraries [library])
        calls    (atom [])
        events   (await (watch-events (dv/initialize {:file-id file-id :share-id share-id}) {}))
        fetch    (first (filter #(= ::dv/fetch-bundle (ptk/type %)) events))
        emitted  (await
                  (mock/with-mocks*
                    {rp/cmd! (mock/stub (fn [command params]
                                          (swap! calls conj [command params])
                                          (if (= :get-view-only-bundle command)
                                            (rx/of bundle)
                                            (rx/throw (ex-info "unexpected command" {:command command})))))}
                    (await (watch-events fetch {}))))
        event    (first (filter #(= ::dv/bundle-fetched (ptk/type %)) emitted))
        state    (ptk/update event {})]
    (t/is (= [:get-view-only-bundle] (mapv first @calls)))
    (t/is (= library (get-in state [:viewer :libraries lib-id])))))

(t/deftest ^:async bundle-fetched-without-page-id-names-the-first-page
  (t/testing "the route is replaced by one naming the first page"
    (let [first-page (uuid/custom 3 1)
          events     (await (watch-events (dv/bundle-fetched
                                           (minimal-bundle [first-page (uuid/custom 3 2)]))
                                          (route-without-page-id)))
          {:keys [id params options]} (some-> (first events) deref)]
      (t/is (= 1 (count events)))
      (t/is (= :viewer id))
      (t/is (= first-page (:page-id params)))
      (t/is (= "interactions" (:section params)))
      (t/is (true? (::rt/replace options)))))

  (t/testing "a file without pages keeps the route"
    (let [events      (await (watch-events (dv/bundle-fetched (minimal-bundle []))
                                           (route-without-page-id)))
          navigations (filter #(= :app.main.router/navigate (ptk/type %)) events)]
      (t/is (empty? navigations)))))

;; --- Frame navigation ------------------------------------------------------
;; The viewer arrows emit `close-thread` and a navigation to the next or
;; previous index, and nothing at the ends of the sequence.

(t/deftest ^:async select-next-frame-navigates-to-the-next-frame
  (let [events (await (watch-events dv/select-next-frame
                                    (base-state {:frames [{} {} {}] :index 1})))
        {:keys [id params]} (some-> (second events) deref)]
    (t/is (= 2 (count events)))
    (t/is (= :app.main.data.comments/close-comment-thread (ptk/type (first events))))
    (t/is (= :viewer id))
    (t/is (= 2 (:index params)))
    (t/is (= (str page-id) (:page-id params)))))

(t/deftest ^:async select-next-frame-stays-on-the-last-frame
  (t/is (empty? (await (watch-events dv/select-next-frame
                                     (base-state {:frames [{} {} {}] :index 2}))))))

(t/deftest ^:async select-prev-frame-navigates-to-the-previous-frame
  (let [events (await (watch-events dv/select-prev-frame
                                    (base-state {:frames [{} {} {}] :index 1})))
        {:keys [id params]} (some-> (second events) deref)]
    (t/is (= 2 (count events)))
    (t/is (= :app.main.data.comments/close-comment-thread (ptk/type (first events))))
    (t/is (= :viewer id))
    (t/is (= 0 (:index params)))
    (t/is (= (str page-id) (:page-id params)))))

(t/deftest ^:async select-prev-frame-stays-on-the-first-frame
  (t/is (empty? (await (watch-events dv/select-prev-frame
                                     (base-state {:frames [{} {} {}] :index 0}))))))

(defn- route-with-page-id
  "A share-link route whose `page-id` query value is `raw-page-id`."
  [raw-page-id]
  (let [query {:file-id (str (uuid/custom 2 2))
               :share-id (str (uuid/custom 4 1))
               :page-id raw-page-id
               :frame-id (str (uuid/custom 5 1))
               :index "0"}]
    {:route {:params {:query query} :query-params query}}))

(t/deftest ^:async bundle-fetched-with-decoded-section-recovers-the-route
  ;; Some tools decode `&section=` in a shared link as the HTML entity
  ;; `&sect;`, so the section arrives inside the page-id value.
  (let [page   (uuid/custom 3 2)
        bundle (minimal-bundle [(uuid/custom 3 1) page])]
    (doseq [section ["interactions" "inspect" "comments"]]
      (t/testing (str "section " section)
        (let [events (await (watch-events (dv/bundle-fetched bundle)
                                          (route-with-page-id
                                           (str page "§ion=" section))))
              {:keys [id params options]} (some-> (first events) deref)]
          (t/is (= 1 (count events)))
          (t/is (= :viewer id))
          (t/is (= page (:page-id params)))
          (t/is (= section (:section params)))
          (t/is (= (str (uuid/custom 5 1)) (:frame-id params)))
          (t/is (= "0" (:index params)))
          (t/is (true? (::rt/replace options)))))))

  (t/testing "an unknown section is not restored"
    (let [page   (uuid/custom 3 2)
          events (await (watch-events (dv/bundle-fetched
                                       (minimal-bundle [(uuid/custom 3 1) page]))
                                      (route-with-page-id (str page "§ion=bogus"))))
          {:keys [params]} (some-> (first events) deref)]
      (t/is (= 1 (count events)))
      (t/is (= page (:page-id params)))
      (t/is (not (contains? params :section)))))

  (t/testing "an unrecoverable value names the first page"
    (let [first-page (uuid/custom 3 1)
          events     (await (watch-events (dv/bundle-fetched
                                           (minimal-bundle [first-page (uuid/custom 3 2)]))
                                          (route-with-page-id "not-a-uuid")))
          {:keys [params options]} (some-> (first events) deref)]
      (t/is (= 1 (count events)))
      (t/is (= first-page (:page-id params)))
      (t/is (true? (::rt/replace options))))))

(t/deftest toggle-chrome-hidden-hides-the-chrome-and-closes-thumbnails
  (let [state {:viewer-local {:chrome-hidden? false
                              :show-thumbnails true}}
        result (ptk/update dv/toggle-chrome-hidden state)]
    (t/is (true? (get-in result [:viewer-local :chrome-hidden?])))
    (t/is (false? (get-in result [:viewer-local :show-thumbnails])))))

(t/deftest toggle-chrome-hidden-toggles-back-and-defaults-to-visible
  (t/testing "a hidden chrome is shown again"
    (let [result (ptk/update dv/toggle-chrome-hidden
                             {:viewer-local {:chrome-hidden? true}})]
      (t/is (false? (get-in result [:viewer-local :chrome-hidden?])))))

  (t/testing "a viewer-local state without the key starts visible"
    (let [result (ptk/update dv/toggle-chrome-hidden {:viewer-local {}})]
      (t/is (true? (get-in result [:viewer-local :chrome-hidden?]))))))

(t/deftest ^:async toggle-chrome-hidden-hints-only-when-the-chrome-disappears
  (t/testing "hiding emits the hint"
    (let [events (await (watch-events-after-update dv/toggle-chrome-hidden
                                                   {:viewer-local {:chrome-hidden? false}}))]
      (t/is (= 1 (count events)))
      (t/is (ptk/type? ::ntf/show (first events)))))

  (t/testing "showing emits nothing"
    (t/is (empty? (await (watch-events-after-update dv/toggle-chrome-hidden
                                                    {:viewer-local {:chrome-hidden? true}}))))))

(t/deftest toggle-chrome-hidden-does-nothing-in-the-inspect-section
  (let [state {:route {:query-params {:section "inspect"}}
               :viewer-local {:chrome-hidden? false}}]
    (t/is (= state (ptk/update dv/toggle-chrome-hidden state)))))

(t/deftest ^:async toggle-chrome-hidden-in-the-inspect-section-emits-no-hint
  ;; A chrome hidden in another section stays hidden in the state when
  ;; the route changes; the inspect section shows no chrome, so the
  ;; shortcut must not hint there either.
  (let [state {:route {:query-params {:section "inspect"}}
               :viewer-local {:chrome-hidden? true}}]
    (t/is (empty? (await (watch-events-after-update dv/toggle-chrome-hidden state))))))

(t/deftest show-chrome-only-acts-when-the-chrome-is-hidden
  (t/testing "visible chrome: escape leaves the state untouched"
    (let [state {:viewer-local {:chrome-hidden? false}}]
      (t/is (= state (ptk/update dv/show-chrome state)))))

  (t/testing "hidden chrome: escape brings it back"
    (let [result (ptk/update dv/show-chrome {:viewer-local {:chrome-hidden? true}})]
      (t/is (false? (get-in result [:viewer-local :chrome-hidden?]))))))

(t/deftest show-chrome-does-nothing-in-the-inspect-section
  (let [state {:route {:query-params {:section "inspect"}}
               :viewer-local {:chrome-hidden? true}}]
    (t/is (= state (ptk/update dv/show-chrome state)))))

(t/deftest initialize-resets-chrome-hidden
  (t/testing "a new viewer visit starts with the chrome visible"
    (let [state {:viewer-local {:chrome-hidden? true}}
          event (dv/initialize {:file-id page-id})
          result (ptk/update event state)]
      (t/is (false? (get-in result [:viewer-local :chrome-hidden?]))))))
