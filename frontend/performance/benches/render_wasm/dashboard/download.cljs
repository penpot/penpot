;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.dashboard.download
  (:require
   [benches.render-wasm.codec :as codec]
   [benches.render-wasm.result :as result]
   [clojure.string :as str]))

(defn get-case-file
  "Returns a Transit file with the selected case's saved evidence and source facts."
  [run {:keys [definition preparations attempts outcome remaining]}]
  (let [id       (:id definition)
        slug     (str/replace (result/case-name id) #"[^a-zA-Z0-9._-]+" "-")
        failures (filterv #(= id (:case-id %)) (get-in run [:metadata :diagnostics :failures]))]
    {:filename (str "case-" slug ".transit")
     :text (codec/encode-str
            {:type :case-evidence
             :run-id (:run-id run)
             :run-termination (:termination run)
             :case definition
             :plan (dissoc (:plan run) :cases)
             :metadata (select-keys (:metadata run) [:git :build :environment :scored?])
             :quantities (:quantities run)
             :preparations preparations
             :attempts attempts
             :outcome outcome
             :remaining remaining
             :failures failures})}))

(defn save-transit
  "Downloads Transit text as a file in the browser."
  [{:keys [filename text]}]
  (let [link (.createElement js/document "a")
        blob (js/Blob. #js [text] #js {:type "application/transit+json;charset=utf-8"})
        url  (js/URL.createObjectURL blob)]
    (try
      (set! (.-href link) url)
      (set! (.-download link) filename)
      (set! (.-hidden link) true)
      (.append (.-body js/document) link)
      (.click link)
      (finally
        (.remove link)
        (js/setTimeout #(js/URL.revokeObjectURL url) 1000)))))
