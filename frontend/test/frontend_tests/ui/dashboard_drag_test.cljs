;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.dashboard-drag-test
  "The dashboard drag token gates a file drop: only the token of the local
  gesture is accepted, and a token from a previous gesture is rejected while
  another gesture is active. The comparison must be by value, not only by
  presence."
  (:require
   [app.main.ui.dashboard.drag :as drag]
   [cljs.test :as t :include-macros true]))

(t/deftest active-drag-ignores-a-missing-token
  (drag/end-drag)
  (t/is (false? (drag/active-drag? nil)))
  (t/is (false? (drag/active-drag? "")))
  (t/is (false? (drag/active-drag? "not-a-local-token"))))

(t/deftest active-drag-rejects-a-previous-token
  (drag/end-drag)
  (let [token-a (drag/begin-drag)
        token-b (drag/begin-drag)]
    (t/is (not= token-a token-b))
    (t/is (false? (drag/active-drag? token-a))
          "the token of the previous gesture is not accepted")
    (t/is (true? (drag/active-drag? token-b))
          "the token of the active gesture is accepted")
    (drag/end-drag)
    (t/is (false? (drag/active-drag? token-a)))
    (t/is (false? (drag/active-drag? token-b)))))
