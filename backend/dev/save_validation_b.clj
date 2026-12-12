;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns save-validation-b
  "Propagate component heads only along a verified page descent in the isolated runner."
  (:require
   [app.common.files.validate :as val]
   [app.common.types.component :as ctk]
   [app.common.types.container :as ctn]
   [app.common.uuid :as uuid]))

(defn- descend
  [parent page id]
  (let [shape (get (:objects page) id)
        pid   (:parent-id shape)]
    (when (and shape (= id (:id shape))
               (if parent
                 (and (identical? page (:page parent)) (= pid (:id (:shape parent))))
                 (and (= id uuid/zero) (or (nil? pid) (= pid id)))))
      {:shape shape :page page
       :heads (cond-> (:heads parent []) (ctk/instance-head? shape) (conj shape))})))

(defn hooks
  "The isolated RPC visits a single branch at a time. Restore the caller's
  immutable frame even on exceptions. Neither the page nor any resolved
  object survives the call. Leave the validator's own nil-aware cache intact."
  [work]
  (let [check-page  @#'val/check-page
        check-shape @#'val/check-shape
        lookup      @#'val/find-ref-shape*
        heads       ctn/get-parent-heads
        active      (volatile! nil)
        frame       (volatile! nil)
        resolving   (volatile! false)]
    {#'val/check-page
     (fn [file page libraries]
       (vreset! active page)
       (try
         (check-page file page libraries)
         (finally (vreset! active nil))))

     #'val/check-shape
     (fn [id file page libraries & opts]
       (let [parent @frame]
         ;; Only the page root starts a path. A nil frame below it disables
         ;; propagation for the entire inconsistent or orphan subtree.
         (vreset! frame (when (and (identical? page @active)
                                   (or parent (and (nil? opts) (= id uuid/zero))))
                          (descend parent page id)))
         (try
           (apply check-shape id file page libraries opts)
           (finally (vreset! frame parent)))))

     #'val/find-ref-shape*
     (fn [file page libraries shape]
       (vreset! resolving true)
       (try
         (lookup file page libraries shape)
         (finally (vreset! resolving false))))

     #'ctn/get-parent-heads
     (fn [objects shape]
       (let [current @frame
             reason  (cond
                       (not @resolving) :outside-lookup
                       (nil? current) :unverified-path
                       (not (identical? objects (:objects (:page current)))) :different-page
                       (not (identical? shape (:shape current))) :different-shape)]
         (if reason
           (do
             (when work (vswap! work update-in [:fallbacks reason] (fnil inc 0)))
             (heads objects shape))
           (do
             (when work (vswap! work update :propagated (fnil inc 0)))
             (:heads current)))))}))
