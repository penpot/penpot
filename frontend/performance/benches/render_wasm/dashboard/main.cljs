;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.dashboard.main
  (:require
   [benches.render-wasm.dashboard.loader :as loader]
   [benches.render-wasm.result :as result]))

(defn- show-run
  [^js status ^js cases run]
  (doseq [{:keys [id]} (get-in run [:plan :cases])]
    (let [item (.createElement js/document "li")]
      (set! (.-textContent item) (result/case-name id))
      (.append cases item)))
  (set! (.-textContent status) (str "Run " (:run-id run))))

(defn- ^:async open-run
  [^js status ^js cases ^js select request read-text]
  (let [request-id (swap! request inc)]
    (.replaceChildren cases)
    (set! (.-textContent status) "Reading run...")
    (try
      (let [text (await (read-text))]
        (when (= request-id @request)
          (show-run status cases (loader/decode-run text))))
      (catch :default _
        (when (= request-id @request)
          (set! (.-value select) "")
          (set! (.-textContent status) "Could not load this renderer benchmark run."))))))

(defn- ^:async show-saved-runs
  [^js select ^js status]
  (try
    (let [{:keys [runs failed-checks]} (await (loader/fetch-runs))]
      (doseq [{:keys [home saved-at]} runs]
        (.add select (js/Option. (if saved-at (str saved-at " | " home) home) home)))
      (set! (.-disabled select) (empty? runs))
      (set! (.-textContent status)
            (cond
              (pos? failed-checks) "The workspace run list is incomplete. Reload to try again."
              (empty? runs) "No workspace runs found."
              :else "")))
    (catch :default _
      (set! (.-textContent status) "Could not read the workspace run list."))))

(defn init
  "Opens a renderer benchmark run from the workspace or a browser file picker."
  []
  (let [input       (.getElementById js/document "run-file")
        select      (.getElementById js/document "saved-run")
        list-status (.getElementById js/document "run-list-status")
        status      (.getElementById js/document "run-status")
        cases       (.getElementById js/document "run-cases")
        request     (atom 0)]
    (.addEventListener
     select "change"
     (fn [_]
       (let [home (.-value select)]
         (open-run status cases select request #(loader/fetch-run-text home)))))
    (.addEventListener
     input "change"
     (fn [_]
       (when-let [file (.item (.-files input) 0)]
         (set! (.-value input) "")
         (set! (.-value select) "")
         (open-run status cases select request #(.text file)))))
    (show-saved-runs select list-status)))
