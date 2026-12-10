;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns benches.render-wasm.node.esm
  "Loads ES modules from absolute filesystem paths."
  (:require
   ["url" :as url]
   [shadow.esm :refer [dynamic-import]]))

(defn ^:async import-module
  "Imports the ES module at `path` and returns its namespace.

  `path` must be an absolute filesystem path; it is converted to a file URL
  before the import."
  [path]
  (let [module-url (str (url/pathToFileURL path))]
    (await (dynamic-import module-url))))
