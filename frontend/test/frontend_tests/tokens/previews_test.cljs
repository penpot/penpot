;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.tokens.previews-test
  "The component previews of the assets panel show the mains set to the
  current values of their tokens (`app.main.data.workspace.tokens.previews`)."
  (:require
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.test-helpers.tokens :as ctht]
   [app.common.types.components-list :as ctkl]
   [app.common.types.file :as ctf]
   [app.common.types.tokens-lib :as ctob]
   [app.config :as cf]
   [app.main.data.helpers :as dsh]
   [app.main.data.workspace.tokens.correction :as dwtc]
   [app.main.data.workspace.tokens.library-edit :as dwtl]
   [app.main.data.workspace.tokens.previews :as dwtpv]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.pages :as thp]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]
   [frontend-tests.tokens.helpers.propagation :as tohp]
   [frontend-tests.tokens.helpers.state :as tohs]
   [frontend-tests.tokens.helpers.tokens :as toht]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before (fn []
             (thp/reset-idmap!)
             (thw/setup-wasm-mocks!)
             (tohp/enable-token-values!))
   :after  (fn []
             (thw/teardown-wasm-mocks!)
             (tohp/restore-features!))})

(def ^:private stop-on-ready
  (tohs/stop-on ::dwtc/tokens-ready))

(defn- with-stale-main
  "`file` with a main component on the page `:page2` whose root applies the
  token `radius` and keeps 10, a previous value of it."
  [file]
  (let [first-page-id (cthf/current-page-id file)]
    (-> file
        (cthf/add-sample-page :page2)
        (ctho/add-simple-component :component1 :main-root :main-child)
        (ctht/apply-token-to-shape :main-root "radius" [:r1] [:r1] 10)
        (cths/update-shape :main-root :token-values {:r1 10})
        (vary-meta assoc :current-page-id first-page-id))))

(defn- main-radius
  "Radius of the root of the main `:component1` of `file-id` in `state`,
  drawn with `resolved`."
  [state file-id resolved]
  (let [data      (dsh/lookup-file-data state file-id)
        component (ctkl/get-component data (cthi/id :component1))
        container (ctf/get-component-page data component)
        root-id   (:main-instance-id component)]
    (get-in (dwtpv/main-objects container root-id resolved {}) [root-id :r1])))

(t/deftest a-local-main-of-another-page-shows-the-values-of-the-workspace
  (t/async
    done
    (let [file  (with-stale-main (toht/radius-file))
          store (ths/setup-store file)]
      (tohs/run-store
       store done [(dwtc/check-page {:opening? true})]
       (fn [state]
         (let [resolved (dwtc/current-resolution state)]
           (t/is (some? resolved) "the workspace keeps its resolution")
           (t/is (= 10 (main-radius state (:id file) nil)) "the stored value without one")
           (t/is (= 50 (main-radius state (:id file) resolved)))))
       stop-on-ready))))

;; Scenario: the page is checked when opened, and then this session changes
;; the token, which sets only the current page. Proves: the workspace keeps
;; the new resolution, so the main of the other page shows the new value.
(t/deftest ^:async a-local-change-of-the-tokens-shows-in-the-mains-of-other-pages
  (await
   (mock/with-mocks* {cf/flags (disj cf/flags :lazy-token-propagation-drain)}
     (let [file  (with-stale-main (toht/radius-file))
           store (ths/setup-store file)
           token (ctob/get-token (ctht/get-tokens-lib file) (cthi/id :set) (cthi/id :radius))]
       (ptk/emit! store (dwtc/initialize (:id file)))
       (await (tohs/run-store* store [(dwtc/check-page {:opening? true})] stop-on-ready))
       (let [state    (await (tohs/run-store*
                              store [(dwtl/update-token (cthi/id :set) (cthi/id :radius) (assoc token :value 70))]
                              (tohs/stop-on-propagations-done store)))
             resolved (dwtc/current-resolution state)]
         (t/is (= 70 (get-in resolved ["radius" :resolved-value])) "the resolution is current")
         (t/is (= 10 (main-radius state (:id file) nil)) "the other page is not set")
         (t/is (= 70 (main-radius state (:id file) resolved))))
       (ptk/emit! store (dwtc/finalize))
       (rx/dispose! store)))))

(defn- library-state
  "State with the library of `with-stale-main` and `features`."
  [features]
  (let [library (-> (toht/radius-file)
                    (with-stale-main)
                    (assoc :features features))]
    [(:id library) {:files {(:id library) library}}]))

(t/deftest ^:async a-library-main-shows-the-values-of-the-library-tokens
  (let [[library-id state] (library-state #{"token-values/v1"})]
    (t/is (nil? (dwtpv/library-resolution state library-id)) "nothing resolved yet")
    (let [resolved (await (dwtpv/resolve-library state library-id))]
      (t/is (= 50 (main-radius state library-id resolved)))
      (t/is (identical? resolved (dwtpv/library-resolution state library-id))
            "kept while the library doesn't change")
      (t/is (identical? (dwtpv/resolve-library state library-id)
                        (dwtpv/resolve-library state library-id))
            "resolved once"))))

(t/deftest ^:async a-library-without-token-values-is-drawn-as-stored
  (let [[library-id state] (library-state #{})
        resolved           (await (dwtpv/resolve-library state library-id))]
    (t/is (nil? resolved))
    (t/is (= 10 (main-radius state library-id resolved)))))

(t/deftest ^:async a-new-version-of-a-library-resolves-again
  (let [[library-id state] (library-state #{"token-values/v1"})
        _                  (await (dwtpv/resolve-library state library-id))
        state'             (update-in state [:files library-id :data :options] assoc :base-font-size "20px")]
    (t/is (nil? (dwtpv/library-resolution state' library-id)))
    (t/is (= 50 (main-radius state' library-id (await (dwtpv/resolve-library state' library-id)))))))
