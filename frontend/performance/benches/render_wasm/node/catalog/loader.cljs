;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.node.catalog.loader
  "Reads scene listings and case descriptors from compiled catalogues."
  (:require
   [app.common.transit :as transit]
   [benches.render-wasm.codec :as codec]
   [benches.render-wasm.declarations :as declarations]
   [benches.render-wasm.identity :as identity]
   [benches.render-wasm.node.esm :as esm]))

(defn ^:async build-identity
  "Reads and validates the selected catalog's compiled build facts."
  [build]
  (let [^js catalog (await (esm/import-module (:cases-path build)))
        loaded      (transit/decode-str (.buildIdentity catalog))]
    (identity/check (:id build) loaded)
    loaded))

(defn- get-response-data
  [response result-key]
  (if-let [{:keys [message] :as data} (:error response)]
    (throw (ex-info message (dissoc data :message)))
    (get response result-key)))

(defn get-selection
  "Returns the master seed and case selectors for a run or feature comparison."
  [{:keys [seed filter case-ids]}]
  {:master-seed seed :filter filter :case-ids case-ids})

(defn ^:async collect
  "Collects validated cases from a build and checks both identity responses."
  [build selection]
  (let [^js catalog (await (esm/import-module (:cases-path build)))
        loaded      (transit/decode-str (.buildIdentity catalog))]
    (identity/check (:id build) loaded)
    (let [response (transit/decode-str
                    (.collectCases catalog (codec/encode-str selection)))]
      (identity/check (:id build) response)
      (let [cases (get-response-data response :cases)]
        (when-not (and (vector? cases) (seq cases))
          (throw (ex-info "renderer build returned an invalid case catalog"
                          {:type ::invalid-catalog
                           :build-id (:id build)})))
        (mapv declarations/check-collected-case cases)))))

(defn ^:async get-listing
  "Reads the scene and case listing from a compiled catalogue."
  [cases-path]
  (let [^js catalog (await (esm/import-module cases-path))
        response    (transit/decode-str (.listScenes catalog))
        scenes      (get-response-data response :scenes)]
    (when-not (vector? scenes)
      (throw (ex-info "invalid scene listing"
                      {:type ::invalid-catalog :path cases-path})))
    scenes))
