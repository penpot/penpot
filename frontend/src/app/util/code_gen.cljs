;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.util.code-gen
  (:require
   [app.util.code-beautify :as cb]
   [app.util.code-gen.markup-html :as html]
   [app.util.code-gen.markup-svg :as svg]
   [app.util.code-gen.script-motion :as script]
   [app.util.code-gen.style-css :as css]
   [app.util.code-gen.style-motion :as motion]
   [cuerdas.core :as str]))

(defn generate-markup-code
  [objects type shapes]
  (let [generate-markup
        (case type
          "html" html/generate-markup
          "svg"  svg/generate-markup)]
    (generate-markup objects shapes)))

(defn generate-formatted-markup-code
  [objects type shapes]
  (let [markup (generate-markup-code objects type shapes)]
    (cb/format-code markup type)))

(defn generate-style-code
  ([objects type root-shapes all-shapes]
   (generate-style-code objects type root-shapes all-shapes nil))
  ([objects type root-shapes all-shapes options]
   (let [generate-style
         (case type
           "css" css/generate-style)
         options (assoc options :root-shapes (into #{} (map :id) root-shapes))]
     (->> [(generate-style objects root-shapes all-shapes options)
           (motion/generate-style objects all-shapes options)]
          (remove str/blank?)
          (str/join "\n\n")))))

(defn generate-script-code
  "The script of the motions that the css can't play, or nil if there is none."
  [objects all-shapes]
  (script/generate-script objects all-shapes))

(defn prelude
  [type]
  (case type
    "css" css/prelude))
