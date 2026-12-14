;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.po
  "Gettext catalogs: experiment translations are appended to core's.

  Only what the weaver needs: entries are blocks separated by blank
  lines, and an entry's key is its single-line `msgid`."
  (:require
   [clojure.string :as str]))

(defn- get-entries
  [text]
  (->> (str/split (str/trim text) #"\n[ \t]*\n")
       (remove str/blank?)))

(defn- get-entry-key
  [entry]
  (some->> (str/split-lines entry)
           (some #(second (re-matches #"msgid \"(.*)\"" %)))))

(defn- header?
  [entry]
  (= "" (get-entry-key entry)))

(defn get-keys
  "Returns the translation keys of the catalog, in order."
  [text]
  (into [] (comp (remove header?) (keep get-entry-key)) (get-entries text)))

(defn append-entries
  "Returns `core-text` followed by the entries of `experiment-text`,
  without its header."
  [core-text experiment-text]
  (let [entries (remove header? (get-entries experiment-text))]
    (if (empty? entries)
      core-text
      (str (str/trimr core-text) "\n\n" (str/join "\n\n" entries) "\n"))))
