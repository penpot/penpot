;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.quantities
  "Portable descriptions of raw measured quantities.")

(def schema:description
  [:map {:closed true}
   [:unit keyword?]
   [:description {:optional true} string?]])

(def descriptions
  {:command/elapsed
   {:unit :ms :description "Command core start through its completion endpoint."}
   :renderer/call-elapsed
   {:unit :ms :description "Elapsed time of each synchronous renderer call."}
   :renderer/cache-call-elapsed
   {:unit :ms :description "Elapsed time of each synchronous cached renderer call."}
   :modifier/update-elapsed
   {:unit :ms :description "Per-pose time from propagation start through renderer return."}
   :modifier/propagate-elapsed
   {:unit :ms :description "Per-pose time to resolve modifier transforms."}
   :modifier/apply-preview-elapsed
   {:unit :ms :description "Per-pose time to apply preview transforms."}
   :camera/finalization-to-full
   {:unit :ms :description "Camera finalization through the renderer return at Full."}})
