;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.webgl-unavailable-modal-test
  "The WebGL modal shows a title, message and help section per renderer
  module load failure, and the WebGL unavailable text without one (#13980)."
  (:require
   [app.main.ui.workspace.webgl-unavailable-modal :as modal]
   [app.util.i18n :as i18n]
   [cljs.test :as t :include-macros true]))

(def ^:private guide
  "https://help.penpot.app/user-guide/first-steps/troubleshooting-webgl/")

(defn- get-content
  "`modal/get-content` with `tr` returning the key, so the test checks
  which translation each reason uses."
  [reason]
  (with-redefs [i18n/tr (fn ([code] code) ([code & _] code))]
    (modal/get-content reason)))

(t/deftest content-without-reason
  (t/is (= {:title       "webgl.modals.webgl-unavailable.title"
            :message     "webgl.modals.webgl-unavailable.message"
            :help-url    guide
            :help-before "webgl.modals.webgl-unavailable.troubleshooting.before"
            :help-link   "webgl.modals.webgl-unavailable.troubleshooting.link"
            :help-after  "webgl.modals.webgl-unavailable.troubleshooting.after"}
           (get-content nil))))

(t/deftest content-per-reason
  (doseq [[reason message anchor]
          [[:simd-unsupported "simd-unsupported" "#simd-unsupported"]
           [:out-of-memory    "out-of-memory"    "#out-of-memory"]
           [:download-failed  "download-failed"  "#download-failed"]
           [:unknown          "unknown"          "#canvas-could-not-start"]]]
    (t/testing (name reason)
      (t/is (= {:title       "webgl.modals.renderer-load-failed.title"
                :message     (str "webgl.modals.renderer-load-failed." message)
                :help-url    (str guide anchor)
                :help-before "webgl.modals.renderer-load-failed.help.before"
                :help-link   "webgl.modals.renderer-load-failed.help.link"
                :help-after  "webgl.modals.renderer-load-failed.help.after"}
               (get-content reason))))))
