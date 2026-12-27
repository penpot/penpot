;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.svg.path
  #?(:clj
     (:import app.common.svg.path.Parser
              app.common.svg.path.Parser$Segment))
  (:require
   #?(:clj [app.common.exceptions :as ex])
   #?(:cljs ["./path/parser.js" :as parser])))

(defn arc->beziers
  "A function for convert Arcs to Beziers, used only for testing
  purposes."
  [x1 y1 x2 y2 fa fs rx ry phi]
  #?(:clj (Parser/arcToBeziers (double x1)
                               (double y1)
                               (double x2)
                               (double y2)
                               (double fa)
                               (double fs)
                               (double rx)
                               (double ry)
                               (double phi))
     :cljs (parser/arcToBeziers x1 y1 x2 y2 fa fs rx ry phi)))

(defn parse
  [path-str]
  (if (empty? path-str)
    path-str
    #?(:clj
       ;; Invalid path data comes from the client, not from a Penpot
       ;; failure: it is a validation error (400 on the backend)
       (try
         (into []
               (map (fn [segment]
                      (.toPersistentMap ^Parser$Segment segment)))
               (Parser/parse path-str))
         (catch IllegalArgumentException cause
           (ex/raise :type :validation
                     :code :invalid-path-data
                     :hint (ex-message cause))))
       :cljs
       (into []
             (map (fn [segment]
                    (.toPersistentMap ^js segment)))
             (parser/parse path-str)))))
