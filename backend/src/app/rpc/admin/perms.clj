;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.admin.perms
  (:require
   [app.util.services :as sv]))

(defn method-perm
  [mdata]
  (str "admin:" (::sv/name mdata)))

(defn grantable-perms
  "Derive token permissions from the same method entries the router registers."
  [methods]
  (into #{}
        (comp (map second)
              (remove ::session-only)
              (map method-perm))
        methods))
