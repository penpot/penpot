;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.runtime.modifiers
  "Syntax for modifier sequences in benchmark cases."
  (:refer-clojure :exclude [sequence]))

(defmacro sequence
  "Runs thread-first steps in interactive modifier mode.

  Awaits each step, then evaluates the next with the resulting context.
  Returns a Promise of the final context after leaving modifier mode.
  With a leading `:auto-commit`, commits any applied preview after each step
  before moving on. This can include a preview left by earlier work.

  Enter with modifier mode off. A nested sequence can end the outer
  interaction early. A rejected step or commit skips the normal mode exit."
  [rtx & forms]
  (let [option (when (keyword? (first forms)) (first forms))
        steps  (if option (rest forms) forms)]
    (when (and option (not= option :auto-commit))
      (throw (ex-info "unknown modifier sequence option" {:option option})))
    (when-not (seq steps)
      (throw (ex-info "modifier sequence requires a step" {:form &form})))
    (let [current    (gensym "rtx")
          accept     (when (= option :auto-commit)
                       [current `(if (applied-preview? ~current)
                                   (cljs.core/await (commit ~current))
                                   ~current)])
          bindings   (into [current `(cljs.core/await (start ~rtx))]
                           (mapcat (fn [step]
                                     (into [current `(cljs.core/await (-> ~current ~step))]
                                           accept)))
                           steps)]
      `((^:async fn []
          (let ~bindings
            (end ~current)))))))
