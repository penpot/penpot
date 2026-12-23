;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.tokens.missing-tokens-status-test
  "Some files have a tokens library but no tokens status. Reading the
  status must give an empty one, so the tokens sidebar can show the
  themes as inactive instead of crashing the workspace."
  (:require
   [app.common.files.tokens :as cfo]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [app.main.data.helpers :as dsh]
   [cljs.test :as t :include-macros true]))

(defn- state-with
  [data]
  (let [file-id (uuid/next)]
    {:current-file-id file-id
     :files {file-id {:id file-id :data (assoc data :id file-id)}}}))

(t/deftest a-tokens-lib-without-status-reads-as-an-empty-status
  (let [lib    (-> (ctob/make-tokens-lib)
                   (ctob/add-theme (ctob/make-token-theme :name "Dark" :group "")))
        state  (state-with {:tokens-lib lib})
        status (dsh/lookup-tokens-status state)]
    (t/is (ctos/tokens-status? status))
    (t/is (empty? (cfo/get-active-themes status (dsh/lookup-tokens-lib state))))))

(t/deftest a-missing-status-reads-as-the-same-value-every-time
  ;; The tokens-status ref compares by identity: a new value on every read
  ;; would notify its subscribers on every store update
  (let [state (state-with {:tokens-lib (ctob/make-tokens-lib)})]
    (t/is (identical? (dsh/lookup-tokens-status state)
                      (dsh/lookup-tokens-status state)))))

(t/deftest a-file-without-tokens-has-no-status
  (t/is (nil? (dsh/lookup-tokens-status (state-with {})))))
