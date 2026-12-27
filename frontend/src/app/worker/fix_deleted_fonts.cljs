;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.worker.fix-deleted-fonts
  "Worker entry that finds text shapes needing a deleted-font remap.
  Returns shape ids only; the main thread applies remaps to the live
  page content so concurrent edits are not overwritten."
  (:require
   [app.common.files.fix-deleted-fonts :as cff]
   [app.worker.impl :as impl]))

(defmethod impl/handler :fonts/fix-deleted-page
  [{:keys [page fonts]}]
  {:shape-ids (cff/find-page-shape-ids-needing-fix page fonts)})
