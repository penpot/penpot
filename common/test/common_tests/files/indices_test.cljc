;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files.indices-test
  (:require
   [app.common.files.indices :as cfi]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

(def ^:private board-id (uuid/custom 2 1))
(def ^:private group-id (uuid/custom 2 2))
(def ^:private mask-id (uuid/custom 2 3))
(def ^:private bool-id (uuid/custom 2 4))
(def ^:private leaf-id (uuid/custom 2 5))

(def ^:private objects
  "A board that holds a masked group, whose mask comes first and whose
  other child is a bool that holds a leaf"
  {uuid/zero {:id uuid/zero :type :frame :parent-id uuid/zero :shapes [board-id]}
   board-id  {:id board-id :type :frame :parent-id uuid/zero :shapes [group-id]}
   group-id  {:id group-id :type :group :parent-id board-id :masked-group true
              :shapes [mask-id bool-id]}
   mask-id   {:id mask-id :type :rect :parent-id group-id}
   bool-id   {:id bool-id :type :bool :parent-id group-id :shapes [leaf-id]}
   leaf-id   {:id leaf-id :type :rect :parent-id bool-id}})

(defn- clip-parent-ids
  [objects shape-id]
  (mapv :id (cfi/get-clip-parents objects shape-id)))

(t/deftest clip-parents-are-the-bools-masks-and-boards-above
  (t/is (= [bool-id mask-id board-id] (clip-parent-ids objects leaf-id))))

(t/deftest a-board-that-shows-its-content-does-not-clip
  (t/is (= [bool-id mask-id]
           (-> objects
               (assoc-in [board-id :show-content] true)
               (clip-parent-ids leaf-id)))))

(t/deftest the-root-does-not-clip
  (t/is (= [] (clip-parent-ids objects board-id))))
