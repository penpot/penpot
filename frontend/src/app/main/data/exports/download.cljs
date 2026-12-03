;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.exports.download
  (:require
   [app.util.http :as http]))

(defn response-blob
  [{:keys [status body] :as response}]
  (if (http/success? response)
    body
    (throw (ex-info "Export artifact request failed"
                    {:type :http :status status}))))
