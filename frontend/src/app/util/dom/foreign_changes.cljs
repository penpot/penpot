;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.util.dom.foreign-changes
  "Keeps React working when browser extensions change the DOM it owns.

  Page translators (Chrome Translate wraps text nodes in `<font>`) and
  writing assistants move nodes that React rendered. When React later
  removes one of those nodes, or inserts before it, from the parent it
  remembers, the browser throws NotFoundError and the whole UI falls into
  the internal error screen. The guard turns those calls into a no-op
  with a console warning, the usual workaround described in
  facebook/react#11538."
  (:require
   [app.common.logging :as log]))

(log/set-level! :warn)

(defn- foreign-node?
  "True when `node` is no longer a child of `parent`."
  [^js parent ^js node]
  (not (identical? (.-parentNode node) parent)))

(defn guard
  "Patch `removeChild` and `insertBefore` of `proto` (Node.prototype in
  the app) so that a node someone else moved is left alone instead of
  throwing. Patching the same prototype again does nothing."
  [^js proto]
  (when-not (unchecked-get proto "penpotForeignChangesGuard")
    (let [remove-child  (.-removeChild proto)
          insert-before (.-insertBefore proto)]
      (unchecked-set proto "penpotForeignChangesGuard" true)
      (set! (.-removeChild proto)
            (fn [child]
              (this-as ^js self
                       (if (foreign-node? self child)
                         (do
                           (log/wrn :hint "removeChild of a node moved by another script; skipped")
                           child)
                         (.call remove-child self child)))))
      (set! (.-insertBefore proto)
            (fn [node reference]
              (this-as ^js self
                       (if (and (some? reference) (foreign-node? self reference))
                         (do
                           (log/wrn :hint "insertBefore a node moved by another script; skipped")
                           node)
                         (.call insert-before self node reference))))))))

(defn init
  []
  (when (exists? js/Node)
    (guard (.-prototype js/Node))))
