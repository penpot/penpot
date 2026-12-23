;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.tokens.logic.token-change-propagation-test
  "Creating, editing or deleting a token, or changing the sets of an
  active theme, updates the shapes that use the tokens, whoever emits
  the event (the Tokens panel and its forms, or the Plugin API)."
  (:require
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.test-helpers.tokens :as tho]
   [app.common.types.shape.motion :as ctsm]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.main.data.workspace.thumbnails :as dwt]
   [app.main.data.workspace.tokens.library-edit :as dwtl]
   [app.main.data.workspace.tokens.propagation :as dwtp]
   [app.main.data.workspace.undo :as dwu]
   [app.main.store :as st]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [clojure.string :as str]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.pages :as thp]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]
   [frontend-tests.tokens.helpers.state :as tohs]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before (fn []
             (thp/reset-idmap!)
             (thw/setup-wasm-mocks!))
   :after  thw/teardown-wasm-mocks!})

(defn- setup-file
  "The active sets `base` and `override` (later, so it wins). `base`
  defines `radius` as 8; `override` defines it as 16 when
  `override-radius?`. A rect has `radius` applied."
  [override-radius?]
  (-> (tho/sample-file-with-tokens
       :lib-fn #(cond-> (-> %
                            (ctob/add-set (ctob/make-token-set :id (thi/new-id! :set-base)
                                                               :name "base"))
                            (ctob/add-set (ctob/make-token-set :id (thi/new-id! :set-override)
                                                               :name "override"))
                            (ctob/add-token (thi/id :set-base)
                                            (ctob/make-token {:id (thi/new-id! :radius-base)
                                                              :name "radius"
                                                              :value "8"
                                                              :type :border-radius})))
                  override-radius?
                  (ctob/add-token (thi/id :set-override)
                                  (ctob/make-token {:id (thi/new-id! :radius-override)
                                                    :name "radius"
                                                    :value "16"
                                                    :type :border-radius})))
       :status-fn #(ctos/set-tokens-status % #{} #{(thi/id :set-base) (thi/id :set-override)}))
      (ctho/add-rect :rect-1 :applied-tokens {:r1 "radius"})))

(defn- radius-of
  [store]
  (:r1 (cths/get-shape (ths/get-file-from-state @store) :rect-1)))

(defn- ^:async start-store
  "Propagates the tokens of the file once, so `rect-1` has `radius`, and
  starts recording undo entries from there."
  [store radius]
  (st/emit! (tohs/watch-undo-stack)
            (dwtp/propagate-workspace-tokens))
  (await (async/wait-for-store store #(= radius (radius-of store)) "file propagated"))
  (st/emit! dwu/reinitialize-undo))

(defn- ^:async check-propagates
  "Emits `event` on a store of `(setup-file override-radius?)` and waits
  for `rect-1` to take `expected`."
  [override-radius? event expected]
  (let [store (ths/setup-store (setup-file override-radius?))]
    (await
     (mock/with-mocks* {st/state store st/stream (ptk/input-stream store)}
       (await (start-store store (if override-radius? 16 8)))
       (st/emit! (event))
       (await (async/wait-for-store store #(= expected (radius-of store)) "propagated"))
       (t/is (= expected (radius-of store)))))
    (rx/dispose! store)))

(t/deftest ^:async test-editing-a-token-updates-its-shapes
  (await (check-propagates false
                           #(dwtl/update-token (thi/id :set-base) (thi/id :radius-base) {:value "12"})
                           12)))

(t/deftest ^:async test-creating-an-overriding-token-updates-its-shapes
  (await (check-propagates false
                           #(dwtl/create-token (thi/id :set-override)
                                               (ctob/make-token {:name "radius"
                                                                 :value "16"
                                                                 :type :border-radius}))
                           16)))

(t/deftest ^:async test-deleting-an-overriding-token-updates-its-shapes
  (await (check-propagates true
                           #(dwtl/delete-token (thi/id :set-override) (thi/id :radius-override))
                           8)))

(t/deftest ^:async test-deleting-an-overriding-group-updates-its-shapes
  (await (check-propagates true
                           #(dwtl/bulk-delete-tokens (thi/id :set-override) [(thi/id :radius-override)])
                           8)))

(defn- setup-file-with-theme
  "The theme `platform`, active, holds the set `base`, which defines
  `radius` as 8. The set `override`, outside the theme and inactive,
  defines it as 16. A rect has `radius` applied."
  []
  (-> (tho/sample-file-with-tokens
       :lib-fn #(-> %
                    (ctob/add-set (ctob/make-token-set :id (thi/new-id! :set-base)
                                                       :name "base"))
                    (ctob/add-set (ctob/make-token-set :id (thi/new-id! :set-override)
                                                       :name "override"))
                    (ctob/add-token (thi/id :set-base)
                                    (ctob/make-token {:name "radius"
                                                      :value "8"
                                                      :type :border-radius}))
                    (ctob/add-token (thi/id :set-override)
                                    (ctob/make-token {:name "radius"
                                                      :value "16"
                                                      :type :border-radius}))
                    (ctob/add-theme (ctob/make-token-theme :id (thi/new-id! :platform)
                                                           :name "platform"
                                                           :sets #{"base"})))
       :status-fn #(ctos/set-tokens-status % #{(thi/id :platform)} #{(thi/id :set-base)}))
      (ctho/add-rect :rect-1 :applied-tokens {:r1 "radius"})))

(t/deftest ^:async test-adding-a-set-to-an-active-theme-updates-its-shapes
  (let [store (ths/setup-store (setup-file-with-theme))]
    (await
     (mock/with-mocks* {st/state store st/stream (ptk/input-stream store)}
       (await (start-store store 8))
       (let [theme (ctob/get-theme (tho/get-tokens-lib (ths/get-file-from-state @store))
                                   (thi/id :platform))]
         (st/emit! (dwtl/update-token-theme (thi/id :platform)
                                            (ctob/enable-set theme "override"))))
       (await (async/wait-for-store store #(= 16 (radius-of store)) "propagated"))
       (t/is (= 16 (radius-of store)))))
    (rx/dispose! store)))

(t/deftest ^:async test-undo-token-edit-at-once
  (t/testing "one undo brings back the token value and the values it propagated"
    (let [store (ths/setup-store (setup-file false))
          value #(:value (ctob/get-token (tho/get-tokens-lib (ths/get-file-from-state @store))
                                         (thi/id :set-base)
                                         (thi/id :radius-base)))]
      (await
       (mock/with-mocks* {st/state store st/stream (ptk/input-stream store)}
         (await (start-store store 8))
         (st/emit! (dwtl/update-token (thi/id :set-base) (thi/id :radius-base) {:value "12"}))
         (await (async/wait-for-store store #(and (= 12 (radius-of store))
                                                  (empty? (get-in @store [:workspace-undo :actions])))
                                      "edited"))
         (st/emit! dwu/undo)
         (await (async/wait-for-store store #(= 8 (radius-of store)) "undone"))
         (t/is (= "8" (value)))))
      (rx/dispose! store))))

(defn- setup-file-with-boards
  "The set `base` defines `radius` as 8. On the first page, `rect-1`, in
  `board-1`, has `radius` applied. A second page has `board-2` with
  `text-2`, which use no tokens."
  []
  (let [file   (-> (tho/sample-file-with-tokens
                    :lib-fn #(-> %
                                 (ctob/add-set (ctob/make-token-set :id (thi/new-id! :set-base)
                                                                    :name "base"))
                                 (ctob/add-token (thi/id :set-base)
                                                 (ctob/make-token {:id (thi/new-id! :radius-base)
                                                                   :name "radius"
                                                                   :value "8"
                                                                   :type :border-radius})))
                    :status-fn #(ctos/set-tokens-status % #{} #{(thi/id :set-base)}))
                   (ctho/add-frame-with-child :board-1 :rect-1
                                              :child-params {:applied-tokens {:r1 "radius"}}))
        page-1 (cthf/current-page-id file)]
    (-> file
        (cthf/add-sample-page :page-2)
        (ctho/add-frame-with-text :board-2 :text-2 "Hello")
        (vary-meta assoc :current-page-id page-1))))

(t/deftest ^:async test-token-change-leaves-shapes-without-tokens
  (t/testing "only the boards with shapes that use tokens lose their thumbnail"
    (let [store   (ths/setup-store (setup-file-with-boards))
          cleared (atom [])
          cleared? (fn [label]
                     (some #(str/includes? % (str (thi/id label))) @cleared))]
      (await
       (mock/with-mocks* {st/state store st/stream (ptk/input-stream store)}
         (await (start-store store 8))
         (let [sub (->> (ptk/input-stream store)
                        (rx/filter (ptk/type? ::dwt/clear-thumbnail))
                        (rx/subs! #(swap! cleared conj (deref %))))]
           (st/emit! (dwtl/update-token (thi/id :set-base) (thi/id :radius-base) {:value "12"}))
           (await (async/wait-for-store store #(= 12 (radius-of store)) "propagated"))
           (rx/dispose! sub))
         (t/is (cleared? :board-1))
         (t/is (not (cleared? :board-2)))))
      (rx/dispose! store))))

(defn- setup-file-with-motions
  "Two rects with a hover that lasts as long as the token `time`."
  []
  (let [motion (-> (ctsm/default-motion :hover (thi/new-id! :target))
                   (ctsm/set-token :duration {:name "time" :resolved-value 200}))]
    (-> (tho/sample-file-with-tokens
         :lib-fn #(-> %
                      (ctob/add-set (ctob/make-token-set :id (thi/new-id! :set-base)
                                                         :name "base"))
                      (ctob/add-token (thi/id :set-base)
                                      (ctob/make-token {:id (thi/new-id! :time)
                                                        :name "time"
                                                        :value "200ms"
                                                        :type :duration})))
         :status-fn #(ctos/set-tokens-status % #{} #{(thi/id :set-base)}))
        (ctho/add-rect :rect-1 :motions [motion])
        (ctho/add-rect :rect-2 :motions [motion]))))

(defn- durations-of
  [store]
  (let [file (ths/get-file-from-state @store)]
    (mapv #(get-in (cths/get-shape file %) [:motions 0 :duration]) [:rect-1 :rect-2])))

(t/deftest ^:async test-editing-a-token-updates-the-motions
  (let [store (ths/setup-store (setup-file-with-motions))]
    (await
     (mock/with-mocks* {st/state store st/stream (ptk/input-stream store)}
       (st/emit! (tohs/watch-undo-stack)
                 dwu/reinitialize-undo
                 (dwtl/update-token (thi/id :set-base) (thi/id :time) {:value "300ms"}))
       (await (async/wait-for-store store #(and (= [300 300] (durations-of store))
                                                (empty? (get-in @store [:workspace-undo :actions])))
                                    "propagated"))
       (st/emit! dwu/undo)
       (await (async/wait-for-store store #(= [200 200] (durations-of store)) "undone"))
       (t/is (= [200 200] (durations-of store)))))
    (rx/dispose! store)))
