;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.node.cli.shared
  "Value constraints and option groups shared by benchmark commands."
  (:require
   [app.common.schema :as sm]
   [benches.render-wasm.features.selection :as selection]
   [benches.render-wasm.node.settings :as settings]
   [benches.render-wasm.node.storage.artifacts :as artifacts]
   [benches.render-wasm.random :as random]
   [benches.render-wasm.result :as result]
   [clojure.string :as str]))

(def schema:nonnegative-count
  [:int {:min 0 :max js/Number.MAX_SAFE_INTEGER}])

(def schema:positive-count
  [:int {:min 1 :max js/Number.MAX_SAFE_INTEGER}])

(def schema:timeout-ms
  "Positive integer milliseconds within Node's timer range."
  [:int {:min 1 :max 2147483647}])

(def schema:seed
  [:fn {:error/message "expected a uint32 seed"} random/seed?])

(def schema:build-id
  [:fn {:error/message "expected a benchmark artifact ID"} artifacts/valid-id?])

(def schema:feature
  [:fn {:error/message "expected a Cargo feature name"} selection/feature-name?])

(def schema:browser
  [:enum :chromium :firefox])

(def schema:browsers
  [:and
   [:vector {:min 1 :max 2} schema:browser]
   [:fn {:error/message "pass each browser at most once"}
    #(and (vector? %) (apply distinct? %))]])

(def schema:measurement
  [:map {:closed true}
   [:browsers {:default [settings/default-browser]} schema:browsers]
   [:seed {:default 42} schema:seed]
   [:filter {:default nil} [:maybe :string]]
   [:case-ids {:optional true} [:vector {:min 1} ::sm/text]]
   [:warmups {:default (:warmups result/default-run-plan)} schema:nonnegative-count]
   [:repetitions {:default (:repetitions result/default-run-plan)} schema:positive-count]
   [:timeout-ms {:default (get-in result/default-run-plan [:timeout-policy :case-ms])} schema:timeout-ms]
   [:startup-timeout-ms {:default settings/default-startup-timeout-ms} schema:timeout-ms]
   [:output-dir {:default nil} [:maybe ::sm/text]]
   [:screenshots {:default false} :boolean]
   [:memory {:default (:memory result/default-run-plan)} :boolean]
   [:require-gpu {:default false} :boolean]])

(def schema:comparison-permissions
  [:map {:closed true}
   [:allow-build-differences {:default false} :boolean]
   [:allow-scene-differences {:default false} :boolean]
   [:allow-all-differences {:default false} :boolean]])

(defn parse-feature-list
  [text]
  (:features (selection/feature-selection {:features (mapv str/trim (str/split text #"," -1))})))

(defn- parse-number
  [text]
  (if (str/blank? text) js/NaN (js/Number text)))

(defn number-option
  "Declares a numeric option with the given value constraint.
  Values accept JavaScript number syntax, including exponents, radix prefixes
  and surrounding whitespace."
  [flag description schema message]
  [nil flag description
   :parse-fn parse-number
   :validate [(sm/validator schema) message]])

(def output-option
  [nil "--output-dir DIR" "Explicit output home; must not exist"
   :validate [(sm/validator ::sm/text) "must be a nonblank path"]])

(def measurement-options
  [[nil "--browser ENGINE" "Browser engine: chromium or firefox; repeat for both"
    :id :browsers :parse-fn keyword :update-fn (fnil conj []) :multi true
    :validate [(sm/validator schema:browser) "must be chromium or firefox"]]
   (number-option "--seed N" "Master scene seed" schema:seed
                  "must be a uint32 integer")
   [nil "--filter SUBSTR" "Select cases whose ID contains SUBSTR"]
   [nil "--case SCENE/NAME" "Select an exact ID; repeat in execution order instead of --filter"
    :id :case-ids :update-fn (fnil conj []) :multi true
    :validate [sm/valid-text? "expected a nonblank case ID"]]
   (number-option "--warmups N" "Warmup attempts per case" schema:nonnegative-count
                  "must be a nonnegative JavaScript-safe integer")
   (number-option "--repetitions N" "Measured attempts per case" schema:positive-count
                  "must be a positive JavaScript-safe integer")
   (number-option "--timeout-ms MS" "Case deadline including setup, attempts and diagnostics" schema:timeout-ms
                  "must be a positive integer within Node's timer range")
   (number-option "--startup-timeout-ms MS" "Host/browser readiness deadline" schema:timeout-ms
                  "must be a positive integer within Node's timer range")
   output-option
   [nil "--screenshots" "Capture one screenshot per case"]
   [nil "--memory" "Collect WASM memory snapshots at phase ends and case checkpoints"]
   [nil "--require-gpu" "Fail when GPU rendering is unavailable"]])

(def comparison-options
  [[nil "--allow-build-differences" "Allow recorded build differences"]
   [nil "--allow-scene-differences" "Allow scene inputs and fingerprint content differences"]
   [nil "--allow-all-differences" "Allow all comparison compatibility differences"]])

(defn build-timeout-option
  "Declares a preparation deadline with the given description."
  [description]
  (number-option "--build-timeout-ms MS" description schema:timeout-ms
                 "must be a positive integer within Node's timer range"))

(defn check-case-selection
  "Rejects duplicate exact IDs and combinations of exact and substring selectors."
  [{:keys [filter case-ids]}]
  (when (seq case-ids)
    (when (some? filter)
      (throw (ex-info "--case cannot be combined with --filter" {:type ::invalid-args})))
    (when-not (apply distinct? case-ids)
      (throw (ex-info "pass each --case ID at most once" {:type ::invalid-args})))))

(defn check-arguments
  "Checks the number of positional arguments."
  [arguments expected]
  (when-not (= expected (count arguments))
    (throw (ex-info (str "expected " expected " positional "
                         (if (= expected 1) "argument" "arguments")
                         ", received " (count arguments))
                    {:type ::invalid-args :arguments arguments}))))
