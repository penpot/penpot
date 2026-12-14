;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.manifest
  "Reads and checks an experiment's `experiment.yaml`.

  A manifest names the experiment, its variants in order (the first is
  the default) and, for each lazy frontend module it adds code to, the
  namespace that holds its contribution."
  (:require
   [clj-yaml.core :as yaml]
   [clojure.string :as str]))

(def areas
  "Lazy frontend modules an experiment can add code to."
  #{:dashboard :workspace :viewer :settings})

(def ^:private id-pattern
  #"[a-z][a-z0-9]*(-[a-z0-9]+)*")

(defn valid-id?
  [id]
  (and (string? id) (some? (re-matches id-pattern id))))

(defn get-namespace-prefix
  "Returns the prefix every namespace of the experiment must start with."
  [id]
  (str "exp." id "."))

(defn get-source-dir
  "Returns the folder, relative to a source root, that holds the
  experiment's namespaces."
  [id]
  (str "exp/" (str/replace id "-" "_") "/"))

(defn get-translation-prefix
  "Returns the prefix every translation key of the experiment must
  start with."
  [id]
  (str "exp." id "."))

(defn get-namespace-paths
  "Returns the source paths, relative to a source root, where the
  namespace `ns-name` can live."
  [ns-name]
  (let [base (-> ns-name (str/replace "-" "_") (str/replace "." "/"))]
    [(str base ".cljs") (str base ".cljc")]))

(defn parse
  "Parses the text of an `experiment.yaml` into a manifest map."
  [text]
  (let [data (yaml/parse-string text)]
    {:id          (some-> (:id data) str)
     :name        (:name data)
     :description (:description data)
     :variants    (mapv (fn [variant]
                          {:id   (some-> (:id variant) str)
                           :name (:name variant)})
                        (:variants data))
     :entries     (into (sorted-map)
                        (map (fn [[area ns-name]]
                               [(keyword (name area)) (str ns-name)]))
                        (get-in data [:frontend :entries]))}))

(defn- blank?
  [value]
  (or (not (string? value)) (str/blank? value)))

(defn get-problems
  "Returns the problems that keep the experiment out of the build, as
  sentences; empty when the manifest is valid. `expected-id` is the id
  the registry gives the experiment."
  [{:keys [id name description variants entries]} expected-id]
  (let [variant-ids (map :id variants)]
    (cond-> []
      (not (valid-id? id))
      (conj (str "id " (pr-str id) " must be lowercase words separated by hyphens"))

      (and (valid-id? id) (not= id expected-id))
      (conj (str "id " (pr-str id) " differs from the registry id " (pr-str expected-id)))

      (blank? name)
      (conj "name is missing")

      (blank? description)
      (conj "description is missing")

      (empty? variants)
      (conj "it needs at least one variant")

      (some (complement valid-id?) variant-ids)
      (conj "every variant id must be lowercase words separated by hyphens")

      (not= (count variant-ids) (count (distinct variant-ids)))
      (conj "variant ids must be unique")

      (some (comp blank? :name) variants)
      (conj "every variant needs a name")

      (some (complement areas) (keys entries))
      (conj (str "entries can only use the areas "
                 (str/join ", " (map clojure.core/name (sort areas)))))

      (and (valid-id? id)
           (some #(not (str/starts-with? % (get-namespace-prefix id))) (vals entries)))
      (conj (str "entry namespaces must start with " (get-namespace-prefix id))))))
