;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.uri
  (:refer-clojure :exclude [uri?])
  (:require
   [app.common.data.macros :as dm]
   [cuerdas.core :as str]
   [lambdaisland.uri :as u]
   [lambdaisland.uri.normalize :as un])
  #?(:clj
     (:import lambdaisland.uri.URI)))

(dm/export u/join)
(dm/export u/parse)
(dm/export u/query-encode)
(dm/export un/percent-encode)
(dm/export u/uri?)

(defn uri
  [o]
  (cond
    (u/uri? o)
    o

    (map? o)
    (u/map->URI o)

    (nil? o)
    o

    :else
    (u/parse o)))

(defn redact-userinfo
  "Return the URI as a string without its user and password parts, for
   logging. Accepts a URI record or a string."
  [value]
  (-> (uri value)
      (assoc :user nil :password nil)
      str))

(defn query-string->map
  [s]
  (u/query-string->map s))

#?(:clj
   (defn raw-query
     "Return the raw query component of `s` when `s` is a valid absolute URI
      with a scheme and a query, or nil otherwise. The host is not required.
      The query keeps its original encoding."
     [s]
     (when (string? s)
       (try
         (let [uri   (java.net.URI. s)
               query (.getRawQuery uri)]
           (when (and (.isAbsolute uri)
                      (not (str/blank? query)))
             query))
         (catch Exception _ nil)))))

(defn default-encode-value
  [v]
  (if (keyword? v) (name v) v))

(defn get-domain
  [{:keys [host port] :as uri}]
  (cond-> host
    port (str ":" port)))

(defn map->query-string
  ([params] (map->query-string params nil))
  ([params {:keys [value-fn key-fn]
            :or {value-fn default-encode-value
                 key-fn identity}}]
   (->> params
        (into {} (comp
                  (remove #(nil? (second %)))
                  (map (fn [[k v]] [(key-fn k) (value-fn v)]))))
        (u/map->query-string))))

(defn ensure-path-slash
  [u]
  (update (uri u) :path
          (fn [path]
            (if (str/ends-with? path "/")
              path
              (str path "/")))))

(defn add-query-param
  "Add or replace a parameter in the HTTP query, preserving the fragment.
  String and keyword keys identify the same parameter (e.g. \"q\" and :q).
  Returns a URI, or nil when the URL is nil. A nil value removes the parameter."
  [url key value]
  (let [key (if (string? key) (keyword key) key)]
    (some-> (uri url)
            (update :query #(-> (query-string->map (or % ""))
                                (assoc key value)
                                map->query-string)))))

(defn remove-query-param
  "Remove a parameter from the HTTP query, preserving the fragment.
  Returns a URI, or nil when the URL is nil."
  [url key]
  (add-query-param url key nil))

#?(:clj
   (defmethod print-method lambdaisland.uri.URI [^URI this ^java.io.Writer writer]
     (.write writer "#")
     (.write writer (str u/edn-tag))
     (.write writer " ")
     (.write writer (pr-str (.toString this))))

   :cljs
   (extend-type u/URI
     IPrintWithWriter
     (-pr-writer [this writer _opts]
       (write-all writer "#" (str u/edn-tag) " " (pr-str (.toString this))))))
