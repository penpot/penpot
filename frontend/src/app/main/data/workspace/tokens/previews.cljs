;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.tokens.previews
  "The shapes the component previews of the assets panel draw: the mains of
  the pages not opened yet, and the ones of the libraries, can be out of
  date with their tokens (the `token-values/v1` feature), so they are set to
  the current values first, as readers do."
  (:require
   [app.common.files.tokens :as cfo]
   [app.common.logging :as l]
   [app.common.logic.tokens-propagation :as cltp]
   [app.common.logic.tokens-resolution :as ctr]
   [app.common.types.file :as ctf]
   [app.config :as cf]
   [app.main.data.helpers :as dsh]
   [promesa.core :as p]))

(defn main-objects
  "Objects of `container`, the page of the main whose root is `root-id`, with
  the shapes that may change it set to `resolved`, the resolved tokens; the
  stored ones without them or when they can't be set."
  [container root-id resolved fonts]
  (if (or (empty? resolved) (nil? container))
    (:objects container)
    (try
      (cltp/correct-objects container resolved fonts :ids [root-id])
      (catch :default cause
        (l/wrn :hint "unable to set the token values of a component preview"
               :root-id (str root-id) :cause cause)
        (:objects container)))))

;; --- Libraries

(defn- library-tokens-lib
  "Tokens lib of the library of `data`: its own, or the one of its tokens
  source when it is loaded."
  [state data]
  (let [source-id (cfo/get-effective-tokens-source data)]
    (if (= source-id (:id data))
      (cfo/get-tokens-lib data)
      (cfo/get-tokens-lib (dsh/lookup-file-data state source-id)))))

(defn- library-source
  "What the resolution of the tokens of the library `file-id` depends on;
  nil when its shapes don't keep the values of their tokens, so they are
  never out of date."
  [state file-id]
  (let [file (dsh/lookup-file state file-id)
        data (:data file)]
    (when (contains? (:features file) "token-values/v1")
      {:data         data
       :tokens-lib   (library-tokens-lib state data)
       :tokenscript? (contains? cf/flags :tokenscript)})))

(defn- same-source?
  [a b]
  (and (identical? (:data a) (:data b))
       (identical? (:tokens-lib a) (:tokens-lib b))
       (= (:tokenscript? a) (:tokenscript? b))))

;; Library id to `{:source :promise :resolved}`, the last resolution of its tokens.
(defonce ^:private library-resolutions (atom {}))

(defn library-resolution
  "The resolved tokens of the library `file-id` when they are resolved for
  its current tokens; nil otherwise."
  [state file-id]
  (let [source (library-source state file-id)
        entry  (get @library-resolutions file-id)]
    (when (and (some? source) (same-source? source (:source entry)))
      (:resolved entry))))

(defn- resolve-source
  [{:keys [data tokens-lib tokenscript?]}]
  (ctr/resolve-for-reader (cfo/get-pages-tokens data tokens-lib (vals (:pages-index data)))
                          {:tokenscript? tokenscript?
                           :base-font-size (ctf/get-base-font-size data)}))

(defn resolve-library
  "Promise of the resolved tokens of the library `file-id`, the tokens its
  pages apply, kept until its tokens change; nil when its shapes don't keep
  the values of their tokens."
  [state file-id]
  (if-let [source (library-source state file-id)]
    (let [entry (get @library-resolutions file-id)]
      (if (same-source? source (:source entry))
        (:promise entry)
        (let [promise (p/then (resolve-source source)
                              (fn [resolved]
                                (swap! library-resolutions
                                       (fn [resolutions]
                                         (cond-> resolutions
                                           (identical? source (get-in resolutions [file-id :source]))
                                           (assoc-in [file-id :resolved] resolved))))
                                resolved))]
          (swap! library-resolutions assoc file-id {:source source :promise promise})
          promise)))
    (p/resolved nil)))
