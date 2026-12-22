;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.clipboard
  "User feedback for clipboard writes: the caller's success callback
  runs only once the write resolves, and a failed write shows an error
  toast."
  (:require
   [app.common.logging :as log]
   [app.main.data.notifications :as ntf]
   [app.main.store :as st]
   [app.util.clipboard :as clipboard]
   [app.util.i18n :refer [tr]]))

(log/set-level! :warn)

(defn copy-error
  "Error toast event for a failed clipboard write."
  [cause]
  (let [message (clipboard/error-message cause)]
    (when-not message
      (log/error :hint "unable to copy to the clipboard" :cause cause))
    (ntf/error (or message (tr "errors.clipboard-copy-failed"))
               {:timeout ntf/default-timeout})))

(defn copy-text
  "Write `text` to the clipboard. Call `on-copied` only once the write
  resolves; show `copy-error` when it rejects. An exception thrown by
  `on-copied` is not a clipboard failure: it rejects the returned
  Promise instead."
  ([text] (copy-text text nil))
  ([text on-copied]
   (-> (clipboard/to-clipboard text)
       (.then (fn [_] (when (fn? on-copied) (on-copied)))
              (fn [cause] (st/emit! (copy-error cause)))))))
