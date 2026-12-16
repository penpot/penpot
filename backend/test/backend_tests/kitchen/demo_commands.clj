;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.kitchen.demo-commands
  "Commands of a demo experiment, for the tests of the Kitchen
  conformance checks."
  (:require
   [app.common.schema :as sm]
   [app.util.services :as sv]))

(sv/defmethod ::demo-echo
  {::sm/params [:map [:text [:string {:min 1 :max 10}]]]}
  [_ {:keys [text]}]
  {:text text})
