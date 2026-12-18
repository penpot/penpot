;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-comments-test
  (:require
   [app.common.geom.point :as gpt]
   [app.common.uuid :as uuid]
   [app.main.data.comments :as dcmt]
   [app.main.data.workspace.comments :as dwcm]
   [app.main.data.workspace.edition :as dwe]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as hva]
   [potok.v2.core :as ptk]))

(def ^:private handle-comment-layer-click @#'dwcm/handle-comment-layer-click)

(def ^:private area-tool-chosen
  "The comments tool in use, with the area tool chosen in the toolbar of
  a read-only mode."
  {:current-file-id (uuid/custom 3 1)
   :current-page-id (uuid/custom 3 2)
   :workspace-drawing {:tool :comments}
   :workspace-review-local {:tool :comment-area}})

(defn- ^:async click-events
  "What a click on the comments layer emits with `state`."
  [state]
  (let [seen (atom [])]
    (await (hva/observe (ptk/watch (handle-comment-layer-click (gpt/point 10 20)) state (rx/empty))
                        {:on-next #(swap! seen conj (ptk/type %))}))
    @seen))

(t/deftest ^:async a-click-with-the-area-tool-in-the-compare-mode-starts-nothing
  (t/is (= [] (await (click-events (assoc area-tool-chosen :workspace-compare {:phase :compare}))))
        "the area tool draws with the pointer; a click is no comment"))

(t/deftest ^:async a-click-out-of-the-modes-of-the-area-tool-starts-a-comment
  (t/is (= [::dcmt/create-draft] (await (click-events area-tool-chosen)))
        "the area tool chosen in a mode left behind does not apply"))

(t/deftest test-handle-interrupt-draft
  (t/async
    done
    (let [event  (dwcm/handle-interrupt)
          state  {:comments-local {:draft {:id "draft-id"}}}
          result (ptk/watch event state (rx/empty))]
      (->> result
           (rx/subs!
            (fn [evt]
              (t/is (= ::dcmt/close-comment-thread (ptk/type evt))))
            (fn [err]
              (done)
              (js/console.error err)
              (t/do-report {:type :error :message "Stream error" :actual err}))
            (fn [_]
              (done)))))))

(t/deftest test-handle-interrupt-open
  (t/async
    done
    (let [event  (dwcm/handle-interrupt)
          state  {:comments-local {:open {:id "thread-id"}}}
          result (ptk/watch event state (rx/empty))]
      (->> result
           (rx/subs!
            (fn [evt]
              (t/is (= ::dcmt/close-comment-thread (ptk/type evt))))
            (fn [err]
              (done)
              (js/console.error err)
              (t/do-report {:type :error :message "Stream error" :actual err}))
            (fn [_]
              (done)))))))

(t/deftest test-handle-interrupt-comments-mode
  (t/async
    done
    (let [event  (dwcm/handle-interrupt)
          state  {:workspace-drawing {:tool :comments}}
          result (ptk/watch event state (rx/empty))]
      (->> result
           (rx/subs!
            (fn [evt]
              (t/is (= ::dwe/clear-edition-mode (ptk/type evt))))
            (fn [err]
              (done)
              (js/console.error err)
              (t/do-report {:type :error :message "Stream error" :actual err}))
            (fn [_]
              (done)))))))

(t/deftest test-handle-interrupt-noop
  (t/async
    done
    (let [event    (dwcm/handle-interrupt)
          state    {}
          result   (ptk/watch event state (rx/empty))
          emitted? (atom false)]
      (->> result
           (rx/subs!
            (fn [_]
              (reset! emitted? true))
            (fn [err]
              (done)
              (js/console.error err)
              (t/do-report {:type :error :message "Stream error" :actual err}))
            (fn [_]
              (t/is (false? @emitted?) "should not emit any events")
              (done)))))))
