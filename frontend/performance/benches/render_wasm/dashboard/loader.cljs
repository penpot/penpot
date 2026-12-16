;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.dashboard.loader
  (:require
   [benches.render-wasm.result :as result]))

(defn decode-run
  "Returns the validated renderer benchmark run from Transit text."
  [text]
  (let [record (result/decode text)]
    (when-not (= :run-record (:type record))
      (throw (ex-info "Expected a saved run record." {:record-type (:type record)})))
    record))

(defn get-run-homes
  "Returns the directory names from the run index."
  [entries]
  (into [] (comp (filter #(= "directory" (:type %))) (map :name)) entries))

(defn- run-url
  [home]
  (str "./runs/" (js/encodeURIComponent home) "/run.transit"))

(defn- ^:async fetch-run-entry
  [home]
  (let [response (await (js/fetch (run-url home) #js {:method "HEAD"}))]
    (cond
      (.-ok response)
      {:home home :saved-at (.get (.-headers response) "Last-Modified")}

      (#{403 404} (.-status response))
      nil

      :else
      (throw (ex-info "Could not read the saved run metadata." {:home home})))))

(defn ^:async fetch-runs
  "Returns available runs in save order, newest first, and a count of failed checks."
  []
  (let [response (await (js/fetch "./runs/"))]
    (cond
      (= 404 (.-status response)) {:runs [] :failed-checks 0}
      (not (.-ok response)) (throw (ex-info "Could not read the run index." {}))
      :else
      (let [index   (await (.json response))
            entries (js->clj index :keywordize-keys true)
            homes   (get-run-homes entries)
            checks  (into-array (map fetch-run-entry homes))
            settled (await (js/Promise.allSettled checks))
            results (array-seq settled)]
        {:runs (->> results
                    (keep #(.-value ^js %))
                    (sort-by #(js/Date.parse (or (:saved-at %) "1970-01-01")) >)
                    (vec))
         :failed-checks (count (filter #(= "rejected" (.-status ^js %)) results))}))))

(defn ^:async fetch-run-text
  "Returns the Transit text of a saved run home."
  [home]
  (let [response (await (js/fetch (run-url home)))]
    (when-not (.-ok response)
      (throw (ex-info "Could not read the saved run." {:home home})))
    (await (.text response))))
