;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.flags-test
  (:require
   [app.common.features :as features]
   [app.common.flags :as flags]
   [clojure.test :as t]))

(t/deftest audit-log-gc-default-can-be-disabled
  (t/is (contains? (flags/parse flags/default) :audit-log-gc))
  (t/is (not (contains? (flags/parse flags/default [:disable-audit-log-gc])
                        :audit-log-gc))))

(t/deftest page-encoding-is-opt-in-and-does-not-enable-file-features
  (let [defaults (flags/parse flags/default)
        enabled  (flags/parse flags/default [:enable-file-page-encoding-v4])]
    (t/is (contains? flags/varia :file-page-encoding-v4))
    (t/is (not (contains? defaults :file-page-encoding-v4)))
    (t/is (contains? enabled :file-page-encoding-v4))
    (t/is (= defaults (flags/parse flags/default [:enable-file-page-encoding-v4
                                                  :disable-file-page-encoding-v4])))
    (t/is (= (features/get-enabled-features defaults)
             (features/get-enabled-features enabled)))))
