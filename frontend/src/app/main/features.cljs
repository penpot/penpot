;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.features
  "A thin, frontend centric abstraction layer and collection of
  helpers for `app.common.features` namespace."
  (:require
   [app.common.data.macros :as dm]
   [app.common.features :as cfeat]
   [app.common.kitchen :as kitchen]
   [app.common.kitchen.installed :as installed]
   [app.common.logging :as log]
   [app.config :as cf]
   [app.main.data.helpers :as dsh]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.render-wasm :as wasm]
   [clojure.set :as set]
   [cuerdas.core :as str]
   [okulary.core :as l]
   [potok.v2.core :as ptk]
   [rumext.v2 :as mf]))

(def global-enabled-features
  (cfeat/get-enabled-features cf/flags))

(defn setup-wasm-features
  [features state]
  (let [wasm-override (-> (rt/get-params state)
                          (get :wasm))

        ;; When the :render-switch feature flag is active, read the user's
        ;; preferred renderer from their profile settings (default :svg).
        renderer      (when (contains? cf/flags :render-switch)
                        (dm/get-in state [:profile :props :renderer] :svg))

        features      (cond
                        ;; Priority 1 — URL query param (?wasm=true|false)
                        ;; overrides everything: user profile and team flags.
                        (= "true" wasm-override)
                        (conj features "render-wasm/v1")

                        (= "false" wasm-override)
                        (disj features "render-wasm/v1")

                        ;; Priority 2 — User profile preference.
                        ;; If renderer is non-nil, the :render-switch flag is
                        ;; active and profile data has loaded. Respect the
                        ;; user's saved choice (:wasm or :svg).
                        (some? renderer)
                        (if (= :wasm renderer)
                          (conj features "render-wasm/v1")
                          (disj features "render-wasm/v1"))

                        ;; Priority 3 — Fall back to the team-level
                        ;; feature set unchanged (no override).
                        :else
                        features)]

    ;; The WASM renderer uses the WASM text editor; classic uses v1.
    (if (contains? features "render-wasm/v1")
      (conj features "text-editor-wasm/v1")
      (disj features "text-editor-wasm/v1"))))

;; ---- Kitchen: the wasm renderer for rendering experiments
;;
;; A Kitchen experiment that changes how files draw (`:renders`) only
;; works with the wasm renderer. While one is active, the wasm renderer
;; is on, whatever the user and the team chose. Switching renderers
;; needs a reload once a file is open, so the workspace and the viewer
;; force it with the file's Kitchen data before the file loads.

(def ^:private wasm-features
  #{"render-wasm/v1" "text-editor-wasm/v1"})

(defn- needs-wasm-renderer?
  "True when the active set needs the wasm renderer, given the user's
  experiments in `state` and the Kitchen data of the file, `kitchen`."
  [state kitchen]
  (kitchen/needs-wasm-renderer?
   installed/experiments
   (kitchen/get-active-experiments installed/experiments
                                   {:user (dm/get-in state [:profile :props :experiments])
                                    :file kitchen
                                    :disabled (dm/get-in state [:kitchen :status :disabled])})))

(defn- set-features
  "Stores `features` in `state`, with the wasm renderer forced on when
  the active set needs it. `kitchen` is the file's Kitchen data."
  [state features kitchen]
  (let [added (if (and (not (contains? features "render-wasm/v1"))
                       (needs-wasm-renderer? state kitchen))
                (set/difference wasm-features features)
                #{})]
    (assoc state
           :features (set/union features added)
           ::kitchen-added added)))

(defn- get-unforced-features
  "Returns the features of `state` without those Kitchen forced on."
  [state]
  (set/difference (or (get state :features) #{})
                  (get state ::kitchen-added #{})))

(defn- get-current-kitchen
  [state]
  (dm/get-in state [:files (:current-file-id state) :kitchen]))

(defn- initialize-renderer
  [state]
  (if (contains? (get state :features) "render-wasm/v1")
    (wasm/initialize true)
    (wasm/initialize false)))

(defn use-file-experiments
  "Turns the wasm renderer on before the file with the Kitchen data
  `kitchen` loads, when an experiment active in it needs it. With nil,
  outside a file, only the user's experiments count."
  [kitchen]
  (ptk/reify ::use-file-experiments
    ptk/UpdateEvent
    (update [_ state]
      (set-features state (get-unforced-features state) kitchen))

    ptk/EffectEvent
    (effect [_ state _]
      (when (seq (::kitchen-added state))
        (log/inf :hint "wasm renderer on for a rendering experiment"))
      (initialize-renderer state))))

(defn get-enabled-features
  "An explicit lookup of enabled features for the current team"
  [state team-id]
  (let [team (dsh/lookup-team state team-id)]
    (-> global-enabled-features
        (set/union (get state :features-runtime #{}))
        (set/intersection cfeat/no-migration-features)
        (set/union (get team :features))
        (setup-wasm-features state))))

(defn active-feature?
  "Given a state and feature, check if feature is enabled.
  Relies on the pre-computed :features set in state, which already
  incorporates URL overrides, user profile preferences, team flags,
  and runtime toggles via setup-wasm-features."
  [state feature]
  (assert (contains? cfeat/supported-features feature)
          "feature not supported")
  (contains? (:features state) feature))

(defn get-active-renderer
  "Name of the renderer active in `state`, for telemetry: `wasm` (WebGL) or
  `svg`, or nil before the features are initialized."
  [state]
  (when (contains? state :features)
    (if (active-feature? state "render-wasm/v1") "wasm" "svg")))

(defn active-features?
  "Given a state and a set of features, check if the features are all enabled."
  ([state a]
   (js/console.warn "Please, use active-feature? instead")
   (active-feature? state a))
  ([state a b]
   (and ^boolean (active-feature? state a)
        ^boolean (active-feature? state b)))
  ([state a b c]
   (and ^boolean (active-feature? state a)
        ^boolean (active-feature? state b)
        ^boolean (active-feature? state c)))
  ([state a b c & others]
   (and ^boolean (active-feature? state a)
        ^boolean (active-feature? state b)
        ^boolean (active-feature? state c)
        ^boolean (every? #(active-feature? state %) others))))

(def ^:private features-ref
  (l/derived (l/key :features) st/state))

(defn use-feature
  "A react hook that checks if feature is currently enabled.
  Uses the pre-computed :features set from state — the same set that
  setup-wasm-features has already resolved."
  [feature]
  (let [enabled-features (mf/deref features-ref)]
    (contains? enabled-features feature)))

(defn toggle-feature
  "An event constructor for runtime feature toggle.

  Warning: if a feature is active globally or by team, it can't be
  disabled."
  [feature]
  (ptk/reify ::toggle-feature
    ptk/UpdateEvent
    (update [_ state]
      (assert (contains? cfeat/supported-features feature) "not supported feature")
      (-> state
          (update :features-runtime (fn [features]
                                      (if (contains? features feature)
                                        (do
                                          (log/trc :hint "feature disabled" :feature feature)
                                          (disj features feature))
                                        (do
                                          (log/trc :hint "feature enabled" :feature feature)
                                          (conj features feature)))))
          (update :features-runtime set/intersection cfeat/no-migration-features)))))

(defn enable-feature
  [feature]
  (ptk/reify ::enable-feature
    ptk/UpdateEvent
    (update [_ state]
      (assert (contains? cfeat/supported-features feature) "not supported feature")
      (if (active-feature? state feature)
        state
        (do
          (log/trc :hint "feature enabled" :feature feature)
          (-> state
              (update :features-runtime (fnil conj #{}) feature)
              (update :features-runtime set/intersection cfeat/no-migration-features)))))))

(defn initialize
  [features]
  (ptk/reify ::initialize
    ptk/UpdateEvent
    (update [_ state]
      (let [features (-> global-enabled-features
                         (set/union (get state :features-runtime #{}))
                         (set/union features)
                         (setup-wasm-features state))]
        (set-features state features (get-current-kitchen state))))

    ptk/EffectEvent
    (effect [_ state _]
      (let [features (get state :features)]
        (if (contains? features "render-wasm/v1")
          (wasm/initialize true)
          (wasm/initialize false))

        (log/inf :hint "initialized"
                 :enabled (str/join " " features))))))

(defn recompute-features
  []
  (ptk/reify ::recompute-features
    ptk/UpdateEvent
    (update [_ state]
      (set-features state
                    (setup-wasm-features (get-unforced-features state) state)
                    (get-current-kitchen state)))

    ptk/EffectEvent
    (effect [_ state _]
      (let [features (get state :features)]
        (if (contains? features "render-wasm/v1")
          (wasm/initialize true)
          (wasm/initialize false))

        (log/inf :hint "recomputed features"
                 :enabled (str/join " " features))))))
