;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-clipboard-copy-test
  "The workspace copy events turn a rejected clipboard write into an
  error toast instead of dropping it (#12648). The tests cover the
  outcome of the write, not the copied content: an empty selection is
  enough."
  (:require
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.main.data.notifications :as ntf]
   [app.main.data.workspace.clipboard :as dwcp]
   [app.main.router :as rt]
   [app.util.clipboard :as clipboard]
   [app.util.i18n :refer [tr]]
   [app.util.webapi :as wapi]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.state :as ths]
   [potok.v2.core :as ptk]))

(def ^:private current-href "https://penpot.test/#/workspace")

(defn- reject-write
  []
  (js/Promise.reject (js/Error. "Clipboard API is unavailable. (stub)")))

(defn- resolve-write
  []
  (js/Promise.resolve nil))

(defn- ^:async run-copy
  "Runs the watch of `event` with every clipboard write returning
  `(write)`. Resolves to the events it emits and the texts written.

  Options: `:selected-text`, the text selected in the page (default
  \"selected text\"); `:select-rect`, select a rectangle; and
  `:clipboard-item`, expose a `ClipboardItem` so the shape and props
  copies take their `clipboard.write` branch instead of the fallback."
  [event write & {:keys [selected-text select-rect clipboard-item]
                  :or {selected-text "selected text"}}]
  (let [file    (-> (cthf/sample-file :file1)
                    (cths/add-sample-shape :rect1))
        store   (ths/setup-store file)
        state   (cond-> @store
                  select-rect
                  (assoc-in [:workspace-local :selected] #{(cthi/id :rect1)}))
        emitted (atom [])
        written (atom [])]
    (when clipboard-item
      (unchecked-set js/globalThis "ClipboardItem" (fn [])))
    (try
      (await (mock/with-mocks*
               {clipboard/to-clipboard (mock/stub (fn [text]
                                                    (swap! written conj text)
                                                    (write)))
                clipboard/to-clipboard-promise (mock/stub (fn [_mime _promise]
                                                            (swap! written conj :clipboard-item)
                                                            (write)))
                rt/get-current-href (mock/stub (constantly current-href))
                wapi/get-current-selected-text (mock/stub (constantly selected-text))}
               (await (async/observe (ptk/watch event state (rx/empty))
                                     :on-next #(swap! emitted conj %)))))
      (finally
        (when clipboard-item
          (js-delete js/globalThis "ClipboardItem"))))
    {:events @emitted :written @written}))

(defn- error-toast?
  [event]
  (and (= ::ntf/show (ptk/type event))
       (= :error (get-in (ptk/update event {}) [:notification :level]))))

(t/deftest ^:async a-rejected-copy-id-shows-an-error
  (let [{:keys [events]} (await (run-copy (dwcp/copy-id-to-clipboard "id") reject-write))]
    (t/is (= 1 (count events)))
    (t/is (error-toast? (first events)))))

(t/deftest ^:async a-copied-id-shows-the-translated-info
  (let [{:keys [events written]} (await (run-copy (dwcp/copy-id-to-clipboard "id") resolve-write))
        notification (:notification (ptk/update (first events) {}))]
    (t/is (= ["id"] written))
    (t/is (= 1 (count events)))
    (t/is (= :info (:level notification)))
    (t/is (= (tr "workspace.clipboard.id-copied") (:content notification)))))

(t/deftest ^:async a-rejected-copy-link-shows-an-error
  (let [{:keys [events]} (await (run-copy (dwcp/copy-link-to-clipboard) reject-write))]
    (t/is (= 1 (count events)))
    (t/is (error-toast? (first events)))))

(t/deftest ^:async a-copied-link-emits-nothing
  (let [{:keys [events written]} (await (run-copy (dwcp/copy-link-to-clipboard) resolve-write))]
    (t/is (= [current-href] written))
    (t/is (empty? events))))

(t/deftest ^:async a-rejected-copy-as-css-shows-an-error
  (let [{:keys [events]} (await (run-copy (dwcp/copy-selected-css) reject-write))]
    (t/is (= 1 (count events)))
    (t/is (error-toast? (first events)))))

(t/deftest ^:async a-copied-css-emits-nothing
  (let [{:keys [events written]} (await (run-copy (dwcp/copy-selected-css) resolve-write))]
    (t/is (= 1 (count written)))
    (t/is (empty? events))))

(t/deftest ^:async a-rejected-copy-as-text-shows-an-error
  (let [{:keys [events]} (await (run-copy (dwcp/copy-selected-text) reject-write))]
    (t/is (= 1 (count events)))
    (t/is (error-toast? (first events)))))

(t/deftest ^:async a-copied-text-emits-nothing
  (let [{:keys [events written]} (await (run-copy (dwcp/copy-selected-text) resolve-write))]
    (t/is (= 1 (count written)))
    (t/is (empty? events))))

(t/deftest ^:async a-rejected-copy-of-a-text-selection-shows-an-error
  (let [{:keys [events written]} (await (run-copy (dwcp/copy-selected) reject-write))]
    (t/is (= ["selected text"] written))
    (t/is (= 1 (count events)))
    (t/is (error-toast? (first events)))))

(t/deftest ^:async a-copied-text-selection-emits-nothing
  (let [{:keys [events written]} (await (run-copy (dwcp/copy-selected) resolve-write))]
    (t/is (= ["selected text"] written))
    (t/is (empty? events))))

(t/deftest ^:async a-rejected-copy-of-shapes-shows-an-error
  ;; Without `ClipboardItem`: the fallback writes the encoded shapes
  (let [{:keys [events written]}
        (await (run-copy (dwcp/copy-selected) reject-write
                         :selected-text "" :select-rect true))]
    (t/is (= 1 (count written)))
    (t/is (string? (first written)))
    (t/is (= 1 (count events)))
    (t/is (error-toast? (first events)))))

(t/deftest ^:async a-copied-shape-selection-emits-nothing
  (let [{:keys [events written]}
        (await (run-copy (dwcp/copy-selected) resolve-write
                         :selected-text "" :select-rect true))]
    (t/is (= 1 (count written)))
    (t/is (empty? events))))

(t/deftest ^:async a-rejected-clipboard-item-copy-of-shapes-shows-an-error
  (let [{:keys [events written]}
        (await (run-copy (dwcp/copy-selected) reject-write
                         :selected-text "" :select-rect true :clipboard-item true))]
    (t/is (= [:clipboard-item] written))
    (t/is (= 1 (count events)))
    (t/is (error-toast? (first events)))))

(t/deftest ^:async a-rejected-copy-of-props-shows-an-error
  ;; Without `ClipboardItem`: the fallback writes the encoded props
  (let [{:keys [events written]}
        (await (run-copy (dwcp/copy-selected-props) reject-write :select-rect true))]
    (t/is (= 1 (count written)))
    (t/is (string? (first written)))
    (t/is (= 1 (count events)))
    (t/is (error-toast? (first events)))))

(t/deftest ^:async copied-props-emit-nothing
  (let [{:keys [events written]}
        (await (run-copy (dwcp/copy-selected-props) resolve-write :select-rect true))]
    (t/is (= 1 (count written)))
    (t/is (empty? events))))

(t/deftest ^:async a-rejected-clipboard-item-copy-of-props-shows-an-error
  (let [{:keys [events written]}
        (await (run-copy (dwcp/copy-selected-props) reject-write
                         :select-rect true :clipboard-item true))]
    (t/is (= [:clipboard-item] written))
    (t/is (= 1 (count events)))
    (t/is (error-toast? (first events)))))
