;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.viewer-test
  (:require
   [app.common.features :as cfeat]
   [app.common.logic.tokens-propagation :as cltp]
   [app.common.math :as mth]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.transit :as tr]
   [app.common.uuid :as uuid]
   [app.main.data.notifications :as ntf]
   [app.main.data.viewer :as dv]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.render-wasm.api :as wasm.api]
   [app.render-wasm.reader-texts :as rtx]
   [app.util.browser-history :as bhistory]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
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

(t/deftest zoom-to-fit-and-fill-keep-the-zoom-on-a-page-without-boards
  (let [state (-> (base-state {:frames [] :index 0})
                  (assoc-in [:viewer-local :zoom] 1))]
    (t/is (= state (ptk/update dv/zoom-to-fit state)))
    (t/is (= state (ptk/update dv/zoom-to-fill state)))))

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

(def ^:private first-board (uuid/custom 4 1))
(def ^:private second-board (uuid/custom 4 2))
(def ^:private third-board (uuid/custom 4 3))
(def ^:private hidden-board (uuid/custom 4 4))
(def ^:private missing-board (uuid/custom 4 5))

(defn- make-flow
  [frame-id]
  {:id (uuid/next) :name "Prototype flow" :starting-frame frame-id})

(defn- bundle-with-flows
  [starting-frames legacy-start]
  (let [boards  [hidden-board third-board second-board first-board]
        objects (into {uuid/zero {:id uuid/zero :type :frame :shapes boards}}
                      (map (fn [id]
                             [id {:id id :type :frame :parent-id uuid/zero
                                  :hide-in-viewer (= id hidden-board)}]))
                      boards)
        page    (cond-> {:objects objects}
                  (some? starting-frames)
                  (assoc :flows (into {}
                                      (map-indexed (fn [index frame-id]
                                                     (let [id (uuid/custom 5 (inc index))]
                                                       [id {:id id
                                                            :name (str "Flow " index)
                                                            :starting-frame frame-id}])))
                                      starting-frames))

                  (some? legacy-start)
                  (assoc :options {:flows [(make-flow legacy-start)]}))]
    (assoc-in (minimal-bundle [page-id]) [:file :data :pages-index page-id] page)))

(defn- ^:async get-initial-frame-index
  [bundle params]
  (let [routes #{:viewer}
        query  (assoc params :page-id (str page-id))
        route  (rt/match routes (rt/resolve routes :viewer query))
        store  (ptk/store {:state {:router routes :route route}
                           :on-error #(t/is false (str %))})
        token  (atom nil)]
    (await
     (mock/with-mocks*
       {bhistory/set-token! (mock/stub (fn [_ value] (reset! token value)))}
       (ptk/emit! store (dv/bundle-fetched bundle))
       (await (async/wait-for #(some? @token) "the viewer route receives a frame index"))))
    (some-> (rt/match routes @token) :query-params :index parse-long)))

(t/deftest ^:async opens-first-canonical-flow-instead-of-legacy-flow
  (let [bundle (bundle-with-flows [third-board first-board] second-board)
        index  (await (get-initial-frame-index bundle {}))]
    (t/is (= 2 index))))

(t/deftest ^:async opens-first-navigable-flow-by-name-then-key
  (let [bundle (bundle-with-flows [] nil)
        ids    (mapv #(uuid/custom 8 %) (range 1 11))
        names  ["Same" "Same" "A hidden" "Zulu" "Z1" "Z2" "Z3" "Z4" "Z5" "Z6"]
        boards [second-board third-board hidden-board first-board first-board
                first-board first-board first-board first-board first-board]
        flows  (into {} (reverse (mapv (fn [id name board]
                                         [id {:id id :name name :starting-frame board}])
                                       ids names boards)))
        bundle (assoc-in bundle [:file :data :pages-index page-id :flows] flows)
        index  (await (get-initial-frame-index bundle {}))]
    (t/is (= 1 index))))

(t/deftest ^:async opens-first-flow-in-natural-name-order
  (let [bundle (bundle-with-flows [] nil)
        id-a   (uuid/custom 8 1)
        id-b   (uuid/custom 8 2)
        flows  {id-a {:id id-a :name "Flow 10" :starting-frame third-board}
                id-b {:id id-b :name "Flow 2" :starting-frame second-board}}
        bundle (assoc-in bundle [:file :data :pages-index page-id :flows] flows)
        index  (await (get-initial-frame-index bundle {}))]
    (t/is (= 1 index))))

(t/deftest ^:async skips-hidden-and-missing-flow-starts
  (let [bundle (bundle-with-flows [hidden-board missing-board second-board] nil)
        index  (await (get-initial-frame-index bundle {}))]
    (t/is (= 1 index))))

(t/deftest ^:async opens-index-zero-when-all-canonical-flow-starts-are-unavailable
  (let [bundle (bundle-with-flows [hidden-board missing-board] second-board)
        index  (await (get-initial-frame-index bundle {}))]
    (t/is (= 0 index))))

(t/deftest ^:async opens-index-zero-when-only-a-legacy-flow-exists
  (let [bundle (bundle-with-flows nil second-board)
        index  (await (get-initial-frame-index bundle {}))]
    (t/is (= 0 index))))

(t/deftest ^:async opens-explicit-frame-id-over-index-and-flow
  (let [bundle (bundle-with-flows [third-board] nil)
        index  (await (get-initial-frame-index bundle {:frame-id (str second-board) :index "0"}))]
    (t/is (= 1 index))))

(t/deftest ^:async opens-explicit-index-over-flow
  (let [bundle (bundle-with-flows [third-board] nil)
        index  (await (get-initial-frame-index bundle {:index "1"}))]
    (t/is (= 1 index))))

;; --- Pointer-mapped files: each page in its own fragment

(def ^:private pm-file-id (uuid/custom 6 0))
(def ^:private page-one (uuid/custom 6 1))
(def ^:private page-two (uuid/custom 6 2))
(def ^:private page-names {page-one "One" page-two "Two"})

(defn- fragment-page
  "The page `id` its fragment holds; the id of the fragment is the page's."
  [id]
  {:id id :name (get page-names id) :objects {}})

(defn- pointer-bundle
  []
  {:file {:id pm-file-id
          :data {:pages [page-one page-two]
                 :pages-index {page-one (tr/->Pointer page-one {})
                               page-two (tr/->Pointer page-two {})}}}
   :page-names page-names
   :project {}
   :team {:features []}
   :share-links []
   :libraries []
   :users []
   :permissions {}
   :thumbnails {}})

(defn- route-on
  [page-id]
  (let [query {:file-id (str pm-file-id) :page-id (str page-id) :section "interactions" :index "0"}]
    {:route {:params {:query query} :query-params query}}))

(defn- fragment-stub
  "Stub of `rp/cmd!` answering the bundle and the fragments, and keeping in
  `fetched` the ids of the fragments asked for."
  [fetched]
  (mock/stub
   (fn [command & [params]]
     (case command
       :get-view-only-bundle (rx/of (pointer-bundle))
       :get-file-fragment    (do (swap! fetched conj (:fragment-id params))
                                 (rx/of {:data (fragment-page (:fragment-id params))}))))))

(t/deftest ^:async a-pointer-mapped-file-fetches-only-the-page-it-shows
  (let [fetched (atom [])
        events  (atom [])]
    (await
     (mock/with-mocks*
       {rp/cmd! (fragment-stub fetched)}
       (await (async/observe (ptk/watch (#'dv/fetch-bundle {:file-id pm-file-id :page-id page-two}) {} nil)
                             :on-next #(swap! events conj %)))))
    (let [state (ptk/update (last @events) (route-on page-two))
          index (get-in state [:viewer :file :data :pages-index])]
      (t/is (= [page-two] @fetched))
      (t/is (= (fragment-page page-two) (get index page-two)))
      (t/is (= {:id page-one :name "One"} (get index page-one))
            "the other pages keep their names until they are fetched")
      (t/is (= #{page-two} (set (keys (get-in state [:viewer :pages]))))))))

(t/deftest ^:async a-page-is-fetched-the-first-time-it-is-shown
  (let [fetched (atom [])
        state   (merge (route-on page-two)
                       {:current-file-id pm-file-id
                        :viewer {:file {:id pm-file-id
                                        :data {:pages [page-one page-two]
                                               :pages-index {page-one (fragment-page page-one)
                                                             page-two (#'dv/page-placeholder page-two (tr/->Pointer page-two {}) "Two")}}}
                                 :pages {page-one {}}
                                 :page-id page-one}})
        show    (dv/show-page {:page-id page-two})
        events  (atom [])]
    (t/is (= state (ptk/update show state)) "it keeps showing the page it shows until it comes")
    (await
     (mock/with-mocks*
       {rp/cmd! (fragment-stub fetched)}
       (await (async/observe (ptk/watch show state nil)
                             :on-next #(swap! events conj %)))))
    (t/is (= [page-two] @fetched))
    (let [[page-fetched] @events
          state' (ptk/update page-fetched state)]
      (t/is (= (fragment-page page-two) (get-in state' [:viewer :file :data :pages-index page-two])))
      (t/is (= [::dv/show-page] (map ptk/type (await (watch-events page-fetched state'))))
            "it is shown when the route still asks for it")
      (t/is (empty? (await (watch-events page-fetched (merge state' (route-on page-one)))))
            "and not when the route moved on")
      (t/is (= page-two (get-in (ptk/update show state') [:viewer :page-id]))))))

;; --- Texts left without position data by the token correction

(def ^:private stored-data
  [{:x 0 :y 19 :width 42 :height 19 :text "Hello"}])

(defn- text-state
  "Viewer state, on the viewer route of the page, of a page with a hug
  board holding a text that lost its position data, with the position data
  it had kept in the page."
  []
  (cthi/reset-idmap!)
  (let [file    (-> (cthf/sample-file :file)
                    (ctho/add-frame :board :x 0 :y 0 :width 52 :height 30
                                    :layout :flex
                                    :layout-flex-dir :row
                                    :layout-item-h-sizing :auto
                                    :layout-padding-type :multiple
                                    :layout-padding {:p1 0 :p2 0 :p3 0 :p4 0}
                                    :layout-gap {:row-gap 0 :column-gap 0})
                    (cths/add-sample-shape :sibling :parent-label :board :x 42 :y 0 :width 10 :height 10)
                    (cths/add-sample-shape :text :parent-label :board :type :text :grow-type :auto-width
                                           :x 0 :y 0 :width 42 :height 19))
        file-id (:id file)
        page-id (cthf/current-page-id file)
        file    (assoc-in file [:data :pages-index page-id ::dv/stale-position-data]
                          {(cthi/id :text) stored-data})
        query   {:file-id (str file-id) :page-id (str page-id)}]
    {:route {:data {:name :viewer} :params {:query query} :query-params query}
     :current-file-id file-id
     :files {file-id file}
     :viewer {:file file
              :pages {page-id (get-in file [:data :pages-index page-id])}}}))

(defn- ^:async page-position-data
  "State after the events of `update-page-position-data`."
  [state]
  (let [file-id (:current-file-id state)
        page-id (-> state :viewer :pages keys first)
        events  (atom [])]
    (await (async/observe (ptk/watch (dv/update-page-position-data file-id page-id) state (rx/subject))
                          :on-next #(swap! events conj %)))
    (reduce #(ptk/update %2 %1) state @events)))

(defn- shown-objects
  [state]
  (-> state :viewer :pages vals first :objects))

(t/deftest layout-changes-set-the-attributes-that-differ
  (let [id      (uuid/next)
        page-id (uuid/next)
        objects {id {:id id :type :text :x 0 :width 42}}]
    (t/is (= [{:type :mod-obj
               :id id
               :page-id page-id
               :operations [{:type :set :attr :width :val 82 :ignore-touched true :ignore-geometry true}
                            {:type :set :attr :position-data :val stored-data :ignore-touched true :ignore-geometry true}]}]
             (dv/layout-changes objects
                                (update objects id assoc :width 82 :position-data stored-data)
                                page-id)))
    (t/is (empty? (dv/layout-changes objects objects page-id)))))

(t/deftest ^:async the-viewer-shows-the-texts-laid-out-by-the-renderer
  (let [state   (text-state)
        text-id (cthi/id :text)
        layout  (fn [_ objects _ _]
                  (rx/of (-> (cltp/resize-texts objects {text-id {:width 82 :height 38}})
                             (assoc-in [text-id :position-data] stored-data))))
        result  (atom nil)
        _       (await (mock/with-mocks*
                         {rtx/layout-reader-texts (mock/stub layout)}
                         (reset! result (await (page-position-data state)))))
        objects (shown-objects @result)
        text    (get objects text-id)]
    (t/is (mth/close? 82 (:width text)))
    (t/is (mth/close? 82 (get-in text [:selrect :width])))
    (t/is (mth/close? 82 (:x (nth (:points text) 1))))
    (t/is (= stored-data (:position-data text)))
    (t/is (mth/close? 82 (:x (get objects (cthi/id :sibling)))) "the layout follows the text")
    (t/is (mth/close? 92 (:width (get objects (cthi/id :board)))))))

(t/deftest ^:async the-viewer-drops-the-layout-of-a-page-it-no-longer-shows
  (let [state   (assoc-in (text-state) [:route :data :name] :workspace)
        text-id (cthi/id :text)
        layout  (fn [_ objects _ _]
                  (rx/of (assoc-in objects [text-id :position-data] stored-data)))
        result  (atom nil)
        _       (await (mock/with-mocks*
                         {rtx/layout-reader-texts (mock/stub layout)}
                         (reset! result (await (page-position-data state)))))]
    (t/is (nil? (:position-data (get (shown-objects @result) text-id))))))

(t/deftest ^:async without-the-renderer-the-viewer-keeps-the-position-data
  (let [state   (text-state)
        result  (atom nil)
        _       (await (mock/with-mocks*
                         {wasm.api/module (delay (js/Promise.resolve false))}
                         (reset! result (await (page-position-data state)))))
        text    (get (shown-objects @result) (cthi/id :text))]
    (t/is (= stored-data (:position-data text)))
    (t/is (mth/close? 42 (:width text)))))

(defn- corrected-text-state
  "Viewer state of a page with a fixed text set to `resolved`, the resolved
  values of the tokens `applied-tokens` it applies."
  [applied-tokens resolved]
  (cthi/reset-idmap!)
  (let [file    (-> (cthf/sample-file :file)
                    (ctho/add-text :text "Hello" :text-params {:grow-type :fixed
                                                               :x 0 :y 0 :width 42 :height 19
                                                               :position-data stored-data})
                    (cths/update-shape :text :applied-tokens applied-tokens)
                    (cths/update-shape :text :token-values {}))
        file-id (:id file)
        page-id (cthf/current-page-id file)
        file    (update file :data #'dv/set-token-values page-id resolved)
        query   {:file-id (str file-id) :page-id (str page-id)}]
    {:route {:data {:name :viewer} :params {:query query} :query-params query}
     :current-file-id file-id
     :files {file-id file}
     :viewer {:file file
              :pages {page-id (get-in file [:data :pages-index page-id])}}}))

(defn- ^:async shown-text-without-renderer
  [state]
  (let [result (atom nil)]
    (await (mock/with-mocks*
             {wasm.api/module (delay (js/Promise.resolve false))}
             (reset! result (await (page-position-data state)))))
    (get (shown-objects @result) (cthi/id :text))))

(t/deftest ^:async without-the-renderer-the-viewer-shows-a-text-resized-by-a-token
  (let [state (corrected-text-state {:font-size "size" :width "width"}
                                    {"size"  {:name "size" :type :font-size :resolved-value 32}
                                     "width" {:name "width" :type :sizing :resolved-value 82}})
        _     (t/is (nil? (:position-data (get (shown-objects state) (cthi/id :text)))))
        text  (await (shown-text-without-renderer state))]
    (t/is (mth/close? 82 (:width text)))
    (t/is (= stored-data (:position-data text)))))

(t/deftest ^:async without-the-renderer-the-viewer-shows-a-text-moved-by-a-token
  (let [state (corrected-text-state {:font-size "size" :x "x"}
                                    {"size" {:name "size" :type :font-size :resolved-value 32}
                                     "x"    {:name "x" :type :dimensions :resolved-value 100}})
        _     (t/is (nil? (:position-data (get (shown-objects state) (cthi/id :text)))))
        text  (await (shown-text-without-renderer state))
        data  (first (:position-data text))]
    (t/is (mth/close? 100 (:x text)))
    (t/is (= "Hello" (:text data)))
    (t/is (mth/close? 100 (:x data)) "the position data follows the box")
    (t/is (mth/close? 19 (:y data)))))
