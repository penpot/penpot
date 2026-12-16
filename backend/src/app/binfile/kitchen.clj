;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.binfile.kitchen
  "Experiment file data in binfile v3 exports.

  Each file data attribute an experiment declares (`:file-attrs` in its
  contribution) travels as one entry, `files/<file-id>/exp/<namespace>/
  <name>.json`, encoded with the attribute's schema. Core's import skips
  entries it doesn't know, so older builds ignore them.

  In the woven tree, the weaver extends `get-file`, `export-file` and
  `read-file-data` of `app.binfile.v3` with the functions here. Core
  never calls this namespace."
  (:require
   [app.binfile.common :as bfc]
   [app.common.kitchen.open :as open]
   [app.common.schema :as sm]))

(defn get-entry-path
  "Returns the path of the entry that holds the file data attribute
  `attr` of the file `file-id`."
  [file-id attr]
  (str "files/" file-id "/exp/" (namespace attr) "/" (name attr) ".json"))

(defn extend-get-file
  "Extends `get-file`: remembers the experiment attributes of the file
  data in the export state, for `export-file` to write."
  ([core]
   (extend-get-file core (open/get-file-attrs)))
  ([core attrs]
   (fn [cfg file-id]
     (let [file (core cfg file-id)]
       (vswap! bfc/*state* assoc-in [::files file-id]
               (select-keys (:data file) (keys attrs)))
       file))))

(defn extend-export-file
  "Extends `export-file`: writes, with `write-entry`, an entry for each
  experiment attribute `get-file` found in the file data."
  ([core write-entry]
   (extend-export-file core write-entry (open/get-file-attrs)))
  ([core write-entry attrs]
   (fn [cfg]
     (let [result  (core cfg)
           ;; The keys of `app.binfile.v3`, which can't be required here:
           ;; it loads this namespace
           file-id (:app.binfile.v3/file-id cfg)
           output  (:app.binfile.v3/output cfg)]
       (doseq [[attr value] (get-in @bfc/*state* [::files file-id])]
         (let [encode (sm/encoder (get-in attrs [attr :schema]) sm/json-transformer)]
           (write-entry output (get-entry-path file-id attr) (encode value))))
       result))))

(defn extend-read-file-data
  "Extends `read-file-data`: adds to the file data each experiment
  attribute the bundle holds an entry for, decoded and checked with its
  schema. `get-entry` and `read-entry` are binfile's own."
  ([core get-entry read-entry]
   (extend-read-file-data core get-entry read-entry (open/get-file-attrs)))
  ([core get-entry read-entry attrs]
   (fn [cfg file-id tokens-source]
     (let [input (::bfc/input cfg)]
       (reduce-kv (fn [data attr {:keys [schema]}]
                    (if-let [entry (get-entry input (get-entry-path file-id attr))]
                      (let [decode (sm/decoder schema sm/json-transformer)
                            check  (sm/check-fn schema :hint "invalid experiment file data")]
                        (assoc data attr (check (decode (read-entry cfg input entry)))))
                      data))
                  (core cfg file-id tokens-source)
                  attrs)))))
