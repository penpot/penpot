;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.static-test
  (:require
   [app.common.uuid :as uuid]
   [app.main.router :as rt]
   [app.main.ui.static :as static]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [potok.v2.core :as ptk]))

(t/deftest screen-kind-classifies-known-screens
  ;; Regression test (penpot/penpot#11224): the exception page shows the
  ;; REQUEST ACCESS modal only when it recognizes the screen the failing
  ;; URL belongs to. The `screen` query param carries the route name, so
  ;; the viewer is "viewer" and every team dashboard is "dashboard-*".
  (t/testing "workspace"
    (t/is (= :workspace (static/screen-kind {:screen "workspace"}))))

  (t/testing "bare dashboard prefix also classifies"
    ;; No such route exists (routes are always "dashboard-*"), and the
    ;; modal still needs loaded team/file info, so this is harmless and
    ;; matches the prefix convention used in routes.cljs.
    (t/is (= :dashboard (static/screen-kind {:screen "dashboard"}))))

  (t/testing "viewer"
    (t/is (= :viewer (static/screen-kind {:screen "viewer"}))))

  (t/testing "dashboard variants"
    (doseq [screen ["dashboard-recent"
                    "dashboard-members"
                    "dashboard-files"
                    "dashboard-settings"]]
      (t/is (= :dashboard (static/screen-kind {:screen screen}))
            (str "screen: " screen)))))

(t/deftest screen-kind-ignores-unknown-screens
  ;; Unknown, missing, or auth screens are not request-access candidates:
  ;; the exception page must keep showing the plain not-found page.
  (doseq [params [nil
                  {}
                  {:screen "auth-login"}
                  {:screen "settings-profile"}
                  ;; The "view" literal never was a real screen name; the
                  ;; exception page compared against it before the fix.
                  {:screen "view"}]]
    (t/is (nil? (static/screen-kind params))
          (str "params: " (pr-str params)))))

(t/deftest screen-kind-tolerates-duplicate-screen-params
  ;; A repeated query param arrives as a vector; the classifier reads the
  ;; scalar the same way the router does instead of crashing on it.
  (t/is (= :dashboard
           (static/screen-kind {:screen ["dashboard-recent" "dashboard-recent"]}))))

;; --- Error page header (penpot/penpot#13141)

(defn- workspace-state
  "A slice of the store an error inside a file leaves behind: the
  workspace route names the team that owns the file, and the profile
  has another team as its default."
  [route-team-id default-team-id]
  {:profile {:id (uuid/next) :default-team-id default-team-id}
   :route   {:data {:name :workspace}
             :params {:path {} :query {:team-id (str route-team-id)}}
             :query-params {:team-id (str route-team-id)}}})

(defn- ^:async dashboard-team-id
  "Runs the header's navigation event against `state` and returns the
  team of the dashboard it navigates to."
  [event state]
  (let [events (atom [])]
    (await (async/observe (ptk/watch event state (rx/subject))
                          :on-next #(swap! events conj %)))
    (some->> @events
             (filter #(= ::rt/navigate (ptk/type %)))
             (last)
             (deref)
             (:params)
             (:team-id))))

(t/deftest ^:async internal-error-header-goes-to-the-team-of-the-file
  (let [route-team-id   (uuid/next)
        default-team-id (uuid/next)
        state           (workspace-state route-team-id default-team-id)
        event           (static/go-back-event (:profile state) true)]
    (t/is (= route-team-id (await (dashboard-team-id event state))))))

(t/deftest ^:async other-error-headers-go-to-the-default-team
  ;; The not-found and no-permission pages keep the personal team: the
  ;; team on screen may be the one the user cannot open.
  (let [default-team-id (uuid/next)
        state           (workspace-state (uuid/next) default-team-id)
        event           (static/go-back-event (:profile state) false)]
    (t/is (= default-team-id (await (dashboard-team-id event state))))))

(t/deftest error-header-without-profile-goes-to-the-root
  (doseq [is-team-scoped [true false]]
    (t/is (= ::rt/nav-root (ptk/type (static/go-back-event nil is-team-scoped)))
          (str "is-team-scoped: " is-team-scoped))))
