;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.util.modules
  (:refer-clojure :exclude [import])
  (:require-macros [app.util.modules])
  (:require
   [app.config :as cf]
   [cuerdas.core :as str]
   [promesa.core :as p]
   [shadow.esm :as esm :refer [dynamic-import]]))

(defn import
  "Dynamic esm module import import"
  [path]
  (dynamic-import (str path)))

(def ^:private fetch-error-prefixes
  "Messages the browsers give to a dynamic import whose fetch failed."
  ["Failed to fetch dynamically imported module"
   "error loading dynamically imported module"
   "Importing a module script failed"])

(def ^:private retry-delays
  "Milliseconds to wait before each retry of a failed module fetch."
  [500 1500])

(defn module-fetch-error?
  "True when `cause` is the `TypeError` of a dynamic import whose module
  could not be fetched."
  [cause]
  (and (instance? js/TypeError cause)
       (let [message (.-message cause)]
         (boolean (some #(str/starts-with? message %) fetch-error-prefixes)))))

(defn- load-with-retry
  "Call `(import-fn attempt)` until it resolves or `delays` run out. Only
  fetch failures are retried; the last one rejects with a `:module-load`
  error and any other error rejects unchanged."
  [import-fn delays module]
  (letfn [(attempt [n delays]
            (-> (p/do (import-fn n))
                (p/catch
                 (fn [cause]
                   (cond
                     (not (module-fetch-error? cause))
                     (throw cause)

                     (empty? delays)
                     (throw (ex-info "unable to load app module"
                                     {:type :module-load
                                      :hint "unable to load app module"
                                      :uri (str "js/" module ".js")}
                                     cause))

                     :else
                     (-> (p/delay (first delays))
                         (p/then #(attempt (inc n) (rest delays)))))))))]
    (attempt 0 delays)))

(defn load-by-name
  "Load the lazy module that holds `the-name`, retrying failed fetches.
  Returns a promise of the accessor of `the-name`. Retries import the
  module under a URL the import map does not know, so the browser fetches
  it again instead of reusing the failed request."
  [the-name]
  (let [loadable (unchecked-get esm/loadables (str the-name))
        module   (some-> loadable (unchecked-get "module"))
        import-fn
        (fn [n]
          (if (zero? n)
            (esm/load-by-name the-name)
            (-> (dynamic-import (str "./" module ".js?version=" cf/version-tag "&retry=" n))
                (p/then (fn [_] (unchecked-get loadable "get"))))))]
    (load-with-retry import-fn retry-delays module)))
