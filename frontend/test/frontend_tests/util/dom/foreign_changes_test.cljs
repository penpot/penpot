;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.util.dom.foreign-changes-test
  "The runner has no DOM: a fake prototype with a parent check like the
  browser's stands for Node.prototype."
  (:require
   [app.util.dom.foreign-changes :as fc]
   [cljs.test :as t :include-macros true]))

(defn- fake-proto
  "Methods that throw like the browser when the node is not a child."
  [calls]
  #js {:removeChild
       (fn [child]
         (this-as self
                  (when-not (identical? (.-parentNode child) self)
                    (throw (js/Error. "NotFoundError: not a child of this node")))
                  (swap! calls conj :remove)
                  child))
       :insertBefore
       (fn [node reference]
         (this-as self
                  (when (and (some? reference)
                             (not (identical? (.-parentNode reference) self)))
                    (throw (js/Error. "NotFoundError: not a child of this node")))
                  (swap! calls conj :insert)
                  node))})

(defn- parent-with
  [proto]
  (js/Object.create proto))

(t/deftest a-node-moved-by-an-extension-is-left-alone
  ;; Chrome Translate wrapped the text node in a <font>: its parent is no
  ;; longer the element React rendered it in
  (let [calls  (atom [])
        proto  (fake-proto calls)
        _      (fc/guard proto)
        parent (parent-with proto)
        font   #js {}
        moved  #js {:parentNode font}
        node   #js {}]
    (t/is (identical? moved (.removeChild parent moved)))
    (t/is (identical? node (.insertBefore parent node moved)))
    (t/is (empty? @calls))))

(t/deftest an-own-child-is-still-removed-and-inserted
  (let [calls  (atom [])
        proto  (fake-proto calls)
        _      (fc/guard proto)
        parent (parent-with proto)
        child  #js {:parentNode parent}
        node   #js {}]
    (.removeChild parent child)
    (.insertBefore parent node child)
    (.insertBefore parent node nil)
    (t/is (= [:remove :insert :insert] @calls))))

(t/deftest guarding-twice-wraps-once
  (let [calls  (atom [])
        proto  (fake-proto calls)
        _      (fc/guard proto)
        once   (.-removeChild proto)
        _      (fc/guard proto)]
    (t/is (identical? once (.-removeChild proto)))))
