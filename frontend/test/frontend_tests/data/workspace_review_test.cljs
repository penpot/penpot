;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-review-test
  "The area tool of the review tools: where it applies and the thread it
  starts, in a branch review or in the compare mode out of one."
  (:require
   [app.common.uuid :as uuid]
   [app.main.data.comments :as dcmt]
   [app.main.data.workspace.review :as dwrv]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as hva]
   [potok.v2.core :as ptk]))

(def ^:private file-id (uuid/custom 2 1))
(def ^:private page-id (uuid/custom 2 2))
(def ^:private review-id (uuid/custom 2 3))

(def ^:private area-tool-in-use
  "The area tool chosen and the clicks of the canvas given to it."
  {:current-file-id file-id
   :current-page-id page-id
   :workspace-drawing {:tool :comments}
   :workspace-review-local {:tool :comment-area}})

(def ^:private comparing
  (assoc area-tool-in-use :workspace-compare {:phase :compare}))

(def ^:private reviewing
  (assoc area-tool-in-use :workspace-pr-preview {:pr-id review-id}))

(t/deftest the-area-tool-applies-where-the-toolbar-offers-it
  (t/is (dwrv/area-tool? reviewing))
  (t/is (dwrv/area-tool? comparing))
  (t/is (not (dwrv/area-tool? area-tool-in-use))
        "out of both modes the tool chosen in them does not apply")
  (t/is (not (dwrv/area-tool? (assoc comparing :workspace-drawing {})))
        "with the clicks given back to the canvas, nothing draws"))

(defn- ^:async area-draft
  "The draft the area tool starts with `state`."
  [state]
  (let [seen (atom [])]
    (await (hva/observe (ptk/watch (dwrv/create-area-draft {:x 10 :y 20 :width 100 :height 50})
                                   state
                                   (rx/empty))
                        {:on-next #(swap! seen conj %)}))
    (t/is (= [::dcmt/create-draft] (map ptk/type @seen)))
    (get-in (ptk/update (first @seen) {}) [:comments-local :draft])))

(t/deftest ^:async an-area-out-of-a-review-starts-a-thread-of-the-file
  (let [draft (await (area-draft comparing))]
    (t/is (= {:type :area :area {:x 10 :y 20 :width 100 :height 50}} (:anchor draft)))
    (t/is (not (contains? draft :review-id))
          "the server takes no review for a thread that has none")))

(t/deftest ^:async an-area-in-a-review-starts-a-thread-of-the-review
  (let [draft (await (area-draft reviewing))]
    (t/is (= :area (get-in draft [:anchor :type])))
    (t/is (= review-id (:review-id draft)))))
