;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.node.catalog.entry
  "Exports the scene and case catalogue compiled for Node.

  The `:bench-render-wasm-catalog` build in `frontend/shadow-cljs.edn` names
  this namespace as its compilation entry. The exports use Transit-encoded
  strings at the Node boundary.

  Requiring this namespace loads the benchmark scene declarations. Each build's
  `cases.js` artifact has its own scene registry and compiled identity; load
  the artifact of the build being queried."
  (:require
   [app.common.schema :as sm]
   [app.common.transit :as transit]
   [benches.render-wasm.cases :as cases]
   [benches.render-wasm.codec :as codec]
   [benches.render-wasm.errors :as errors]
   [benches.render-wasm.identity :as identity]))


(defn- encode-response
  [result-key get-result]
  (let [response (try
                   {result-key (get-result)}
                   (catch :default cause
                     (let [data       (ex-data cause)
                           validation (some-> (::sm/explain data) sm/simplify pr-str)]
                       {:error (cond-> (assoc (select-keys data [:type :locations])
                                              :message (errors/message-of cause))
                                 validation (assoc :validation validation))})))]
    (codec/encode-str (assoc response :build-id identity/build-id))))

(defn collect-cases
  "Collects the benchmark cases selected from this build.

  Args:
    encoded-selection: A Transit-encoded map with a uint32 :master-seed and
      either a case ID substring under :filter or ordered IDs under :case-ids.

  Returns:
    A Transit-encoded response with :build-id and either :cases, a
    nonempty vector of validated descriptors, or :error with a diagnostic."
  [encoded-selection]
  (encode-response :cases #(cases/collect-cases (transit/decode-str encoded-selection))))

(defn list-scenes
  "Returns a Transit response with the validated catalogue or its error."
  []
  (encode-response :scenes #(cases/collect-catalog {:master-seed 42})))

(defn build-identity
  "Returns the identity compiled into this build.

  Returns:
    A Transit-encoded string. Decoding it yields a map with :build-id, the
    identifier compiled into this artifact, defaulting to `unprepared`, and
    :cljs-profile-marks, a boolean that records whether renderer profiling
    marks were enabled at compile time."
  []
  (codec/encode-str (identity/data)))
