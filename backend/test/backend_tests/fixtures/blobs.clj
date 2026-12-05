;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.fixtures.blobs
  (:import java.util.Base64))

(defn retired-blob
  [version]
  ;; v1 and v3 encode {:simple "data"} with the previous codec.
  ;; v2 only has a header because it had no codec.
  (.decode (Base64/getUrlDecoder)
           ^String (case version
                     1 "AAEAAAAY8AlbIl4gIiwifjpzaW1wbGUiLCJkYXRhIl0"
                     2 "AAIAAAAA"
                     3 "AAMAAAAYKLUv_SAYwQAAWyJeICIsIn46c2ltcGxlIiwiZGF0YSJd")))
