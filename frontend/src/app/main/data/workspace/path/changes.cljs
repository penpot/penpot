;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.path.changes
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.types.path :as path]
   [app.common.types.text-path :as ctxp]
   [app.main.data.changes :as dch]
   [app.main.data.helpers :as dsh]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.undo :as dwu]
   [app.main.data.workspace.wasm-text :as dwwt]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

(defn- normalize-content
  "Normalizes path content for persistence."
  [content preserve-move-to]
  (-> (if (and (not preserve-move-to)
               (= (-> content last :command) :move-to))
        (take (dec (count content)) content)
        content)
      (path/close-loops)))

(defn finalize-path-content
  [id]
  (ptk/reify ::finalize-path-content
    ptk/WatchEvent
    (watch [it state _]
      (let [page-id      (:current-page-id state)
            objects      (dsh/lookup-page-objects state page-id)
            shape        (get objects id)
            old-content  (get-in state [:workspace-local :edit-path id :old-content])
            edit-content (get-in state [:workspace-drawing :object :content])
            new-content  (some-> edit-content (normalize-content false))]
        (cond
          ;; Ignore differences introduced only by normalization.
          (or (nil? shape)
              (nil? old-content)
              (nil? edit-content)
              (= old-content edit-content)
              (= (path/close-loops old-content) new-content))
          (rx/empty)

          ;; The curve of a text on path: an empty curve, or an envelope
          ;; left without its two edges, keeps the old one.
          (ctxp/has-text-path? shape)
          (if (or (empty? new-content)
                  (and (ctxp/envelope? shape)
                       (not (ctxp/envelope-curve? new-content))))
            (rx/empty)
            (let [undo-id (js/Symbol)]
              (rx/of (dwu/start-undo-transaction undo-id)
                     (dwsh/update-shapes [id] #(ctxp/set-content % new-content)
                                         {:reg-objects? true})
                     (dwwt/fit-text-path-box id)
                     (dwu/commit-undo-transaction undo-id))))

          (empty? new-content)
          (let [changes (-> (pcb/empty-changes it page-id)
                            (pcb/with-objects objects)
                            (pcb/remove-objects [id])
                            (pcb/resize-parents [id]))]
            (rx/of (dch/commit-changes changes)))

          :else
          (rx/of
           (dwsh/update-shapes
            [id]
            (fn [shape]
              (-> shape
                  (path/convert-to-path)
                  (assoc :content new-content)
                  (path/update-geometry)))
            {:reg-objects? true})))))))
