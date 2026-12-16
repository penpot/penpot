;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.kitchen.rpc
  "Kitchen in the RPC layer. Core never calls this namespace: in the
  woven tree, the weaver extends definitions of `app.rpc` with the
  functions here (see `kitchen.open-sets`), so the RPC layer also
  serves the experiments' commands."
  (:require
   [app.common.exceptions :as ex]
   [app.common.kitchen :as ckit]
   [app.common.kitchen.runtime :as ckr]
   [app.common.logging :as l]
   [app.kitchen :as kitchen]
   [app.util.services :as sv]
   [cuerdas.core :as str]
   [yetti.request :as yreq]))

(defn get-command-prefix
  "Returns the prefix the name of every command of the experiment `id`
  must start with, so it can't clash with core's or another
  experiment's."
  [id]
  (str (name id) "-"))

(defn- wrap-active-check
  "Returns `f`, a command of the experiment `id`, failing with
  `:experiment-not-active` while the experiment is off for the request."
  [id f]
  (fn [cfg params]
    (if (contains? (ckr/get-active-experiments) id)
      (f cfg params)
      (ex/raise :type :restriction
                :code :experiment-not-active
                :hint "the experiment of this command is not active"
                :experiment id))))

(defn get-experiment-methods
  "Returns the methods of the experiments' commands, as `resolve-methods`
  does for core's: `commands` lists `{:experiment :namespace}` (see
  `app.kitchen.backend`), `process-method` and `wrap` are core's. A
  command whose name lacks its experiment's prefix is left out."
  [cfg commands process-method wrap]
  (let [cfg (assoc cfg
                   :app.rpc/module "main"
                   :app.rpc/type "command"
                   :app.rpc/metrics-id :rpc-main-timing)]
    (into {}
          (comp (mapcat (fn [{:keys [experiment namespace]}]
                          (map (fn [[f mdata]] [experiment f mdata])
                               (sv/scan-ns namespace))))
                (filter (fn [[experiment _ mdata]]
                          (or (str/starts-with? (::sv/name mdata) (get-command-prefix experiment))
                              (l/err :hint "kitchen: command left out, its name lacks the experiment's prefix"
                                     :experiment (name experiment)
                                     :command (::sv/name mdata)))))
                (map (fn [[experiment f mdata]]
                       (process-method cfg wrap [(wrap-active-check experiment f) mdata]))))
          commands)))

(defn extend-resolve-methods
  "Returns `resolve-methods` serving the experiments' commands too.
  Core's command wins a name both have."
  [resolve-methods commands process-method wrap]
  (fn [cfg]
    (merge (get-experiment-methods cfg commands process-method wrap)
           (resolve-methods cfg))))

;; ---- The active set of a request

(defn get-request-experiments
  "Returns the active set for `request`: the client's, from its
  `x-penpot-experiments` header, as `app.kitchen` takes it on save. The
  client's set already holds what the open file requires."
  [cfg request]
  (let [client (some-> request
                       (yreq/get-header ckit/experiments-header)
                       (ckit/decode-active-experiments))]
    (kitchen/get-file-active-experiments cfg nil client)))

(defn extend-wrap
  "Returns core's `wrap` binding the request's active set around each
  call, so experiment commands and overrides of backend functions see
  it. A command that knows more, as `update-file` does, binds its own
  inside."
  [wrap]
  (fn [cfg f mdata]
    (let [f (wrap cfg f mdata)]
      (fn [cfg params]
        (binding [ckr/*active* (get-request-experiments cfg (-> params meta :app.http/request))]
          (f cfg params))))))
