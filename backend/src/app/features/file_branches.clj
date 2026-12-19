;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.features.file-branches
  (:require
   [app.common.uuid :as uuid]))

(def default-branch-id
  "The default history branch within a file. Always pair it with the file ID."
  uuid/zero)
