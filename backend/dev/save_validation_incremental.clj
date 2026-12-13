;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-incremental
  "Experimental first-attempt referential check. No cross-request shape cache."
  (:require
   [app.common.files.changes :as cpc]
   [app.common.files.validate :as val]
   [app.features.fdata :as fdata]
   [app.rpc.commands.files-update :as save]
   [save-validation-d :as d]
   [save-validation-delta :as delta]))

(defn- get-evidence
  [cfg file page-id]
  (when-let [stamp (d/get-evidence cfg file page-id false)]
    (assoc stamp :rules :incremental-rename-v1)))

(defn- rename-only?
  [before after {:keys [id page-id operations]}]
  (let [path   [:pages-index page-id :objects id :name]
        result (delta/detect (:data before) (:data after) page-id)]
    (and (= :delta (:mode result))
         (empty? (:added result))
         (empty? (:removed result))
         (= {id #{:name}} (:modified result))
         (string? (get-in (:data before) path))
         (= (:val (first operations)) (get-in (:data after) path))
         (= (inc (:revn before)) (:revn after))
         (= (dissoc before :data :revn) (dissoc after :data :revn)))))

(defn- decide
  [proof cfg before after {:keys [page-id id] :as change}]
  (fdata/with-untracked
    ;; Use get-expected-rename only as an operation and ancestry guard. The
    ;; processor already read the ancestors on the result. The delta must
    ;; prove they are unchanged and check the requested value independently.
    (let [objects (when (#'save/get-expected-rename (:data after) change)
                    (get-in after [:data :pages-index page-id :objects]))]
      (cond
        (not (and objects (empty? (:media-refs @cpc/*state*))
                  (d/ordinary-leaf? objects (get objects id))))
        :ineligible

        (not (rename-only? before after change))
        :effect

        :else
        (let [stamp (get-evidence cfg before page-id)]
          (cond
            (nil? stamp) :unsupported
            (nil? proof) :new
            (not= proof stamp) :stale
            :else :ref))))))

(defn hooks
  "Only a verified rename can skip the page walk. All attempts keep the
  ordinary schema check. An unproven base must pass both checks first."
  [bindings proof issued path]
  (d/attempt-hooks bindings issued path (partial decide proof)
                   (fn [_ file _ changes _]
                     (val/validate-file-schema-affected! file changes))
                   (fn [cfg file page-id result]
                     (when (:written result)
                       (get-evidence cfg file page-id)))))
