;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.font-fixtures
  (:require
   [app.common.uuid :as uuid]))

(defn filename?
  "Checks for a single TrueType fixture filename."
  [file]
  (and (string? file) (some? (re-matches #"[^/\\:\u0000-\u001f]+\.ttf" file))))

(defn digest?
  "Checks for a lowercase SHA-256 digest in hexadecimal."
  [value]
  (and (string? value) (some? (re-matches #"[0-9a-f]{64}" value))))

(def schema:fixtures
  [:vector
   [:map {:closed true}
    [:file [:fn filename?]]
    [:family-id [:and uuid? [:not [:= uuid/zero]]]]
    [:weight [:int {:min 1 :max 1000}]]
    [:style [:enum :normal :italic]]]])

(defn get-filenames
  "Returns the fixture filenames declared by the case."
  [definition]
  (map :file (get-in definition [:params :font-fixtures])))
