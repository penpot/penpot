;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.kitchen.rpc
  "Kitchen in the RPC layer. Core never calls this namespace: in the
  woven tree, the weaver extends definitions of `app.rpc` with the
  functions here (see `kitchen.open-sets`), so the RPC layer also
  serves the experiments' commands, binds each request's active set and
  keeps the params experiments add to core's commands."
  (:require
   [app.common.exceptions :as ex]
   [app.common.kitchen :as ckit]
   [app.common.kitchen.runtime :as ckr]
   [app.common.logging :as l]
   [app.common.schema :as sm]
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

;; ---- Params experiments add to core's commands

(defn get-command-params
  "Returns the params experiments add to the command `method`, from the
  `:rpc-params` of their data contributions (see
  `app.common.kitchen.data`), as `[experiment key schema]`. A key
  outside its experiment's namespace is left out."
  [contributions method]
  (for [{:keys [experiment data]} contributions
        [key schema] (get-in data [:rpc-params method])
        :when (or (= (namespace key) (str "exp." (name experiment)))
                  (l/err :hint "kitchen: rpc param left out, it is outside its experiment's namespace"
                         :experiment (name experiment)
                         :param (str key)))]
    [experiment key schema]))

(defn- get-experiment-params
  "Returns the params of `extra` the request holds, decoded, for the
  experiments active in it."
  [decode extra params]
  (let [request (-> params meta :app.http/request :params decode)
        active  (ckr/get-active-experiments)]
    (into {}
          (keep (fn [[experiment key _]]
                  (when (and (contains? active experiment) (contains? request key))
                    [key (get request key)])))
          extra)))

(defn extend-params-validation
  "Returns core's `wrap-params-validation` that also validates the
  params experiments add to a command, as optional keys, and passes
  those of active experiments to it. Core drops every qualified key a
  client sends; server keys never use an `exp.` namespace, so they stay
  out."
  [wrap-params-validation contributions]
  (fn [cfg f mdata]
    (let [method (keyword (::sv/name mdata))
          extra  (get-command-params contributions method)
          schema (::sm/params mdata)]
      (if (and (seq extra) (some? schema))
        (let [schema (reduce (fn [schema [_ key value]]
                               (sm/merge schema [:map [key {:optional true} value]]))
                             schema
                             extra)
              decode (sm/decoder schema sm/json-transformer)]
          (wrap-params-validation cfg
                                  (fn [cfg params]
                                    (f cfg (merge params (get-experiment-params decode extra params))))
                                  (assoc mdata ::sm/params schema)))
        (wrap-params-validation cfg f mdata)))))
