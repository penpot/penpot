;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.logic.wasm-modifiers-rotation-test
  "The rotation and flips that `apply-wasm-modifiers` stores."
  (:require
   [app.common.files.helpers :as cfh]
   [app.common.geom.shapes :as gsh]
   [app.common.math :as mth]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.modifiers :as ctm]
   [app.main.data.workspace.modifiers :as dwm]
   [app.render-wasm.api :as wasm.api]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]))

(t/use-fixtures :each
  {:before (fn []
             (cthi/reset-idmap!)
             (thw/setup-wasm-mocks!)
             nil)
   :after  (fn []
             (thw/teardown-wasm-mocks!))})

(defn- ^:async rotate-copy
  "The root and the child of a component copy after `angle` degrees of
  rotation of the root."
  [angle]
  (let [file    (-> (cthf/sample-file :file1)
                    (ctho/add-simple-component-with-copy :component1 :main-root :main-child :copy-root))
        root    (cths/get-shape file :copy-root)
        objects (:objects (cthf/current-page file))
        ids     (cfh/get-children-ids-with-self objects (:id root))]
    ;; the renderer moves the children with the matrix of the root
    (set! wasm.api/propagate-modifiers
          (fn [entries _snap-pixel? _snap-ignore-axis]
            (let [transform (-> entries first second :transform)]
              (mapv #(vector % transform) ids))))
    (let [modifiers (ctm/rotation-modifiers root (gsh/shape->center root) angle)
          state     (await (ths/run-store-promise
                            (ths/setup-store file)
                            [(dwm/apply-wasm-modifiers {(:id root) {:modifiers modifiers}}
                                                       {:ignore-snap-pixel true})]))
          objects'  (:objects (cthf/current-page (ths/get-file-from-state state)))]
      (mapv #(get objects' %) ids))))

;; Scenario: a copy is rotated with the WASM renderer. Proves: the turn is
;; stored as rotation only, with no flips and no flip override.
(t/deftest ^:async a-rotation-stores-no-flips
  (doseq [angle [90 135 180 225]]
    (let [shapes (await (rotate-copy angle))]
      (t/is (= 2 (count shapes)))
      (doseq [shape shapes]
        (t/testing (str angle " degrees, " (:name shape))
          (t/is (mth/close? angle (:rotation shape)))
          (t/is (not (:flip-x shape)))
          (t/is (not (:flip-y shape)))
          (t/is (not (contains? (:touched shape) :flip-group))))))))
