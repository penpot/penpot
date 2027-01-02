;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.jobs.storage
  "Storage helpers for the objects a job owns through `job.resource_id`.

  A job resource lives in the `job-resource` bucket and belongs to the
  profile that owns the job, so only that profile can read it back (the
  asset route checks the owner, not just the session).

  The job row is what keeps the object alive: `storage-gc-touched`
  freezes it while a row references it and deletes it once no row does,
  and the jobs GC marks it as touched when it removes the row. The object
  carries no expiry of its own: `expired-at` is stored as `deleted_at`,
  which makes the object unreadable from birth, so the retention of the
  artifact is the retention of its job."
  (:require
   [app.common.time :as ct]
   [app.common.uri :as u]
   [app.config :as cf]
   [app.storage :as sto]))

(defn- resource-uri
  "The url a user downloads the artifact from. A string, because the
  descriptor ends up in the JSON result of the job. A base passed by the
  caller is bound as the effective public URI: the job runs outside the
  request that created it."
  [base id]
  (if (some? base)
    (binding [cf/config (cf/with-public-uri (u/uri base) cf/config)]
      (cf/get-public-uri "assets/by-id/" (str id)))
    (cf/get-public-uri "assets/by-id/" (str id))))

(defn put-resource
  "Store an artifact of a job in the `job-resource` bucket and return the
  descriptor that identifies it.

  Named options:

  - `:content`  the artifact, an `app.storage/content` value built from a
                temporary file or from bytes in memory
  - `:filename` the name the user will see
  - `:mtype`    the content type of the artifact
  - `:public-uri` the base for the download URI, captured when the job was
                  created (nil keeps the canonical base)

  `profile-id` identifies the job owner, who can download the artifact.

  The object is marked as touched right away, so an artifact that no job
  row ever references (a crash between the upload and the completion) is
  reclaimed by the storage GC instead of leaking; while a row references
  it, `storage-gc-touched` freezes it."
  [cfg profile-id {:keys [content filename mtype public-uri]}]
  (assert (uuid? profile-id) "expected the profile that owns the resource")
  (assert (string? mtype) "expected the content type of the resource")
  (let [storage (sto/resolve cfg)
        object  (sto/put-object! storage
                                 {::sto/content    content
                                  ::sto/touched-at (ct/now)
                                  :bucket          sto/job-resource-bucket
                                  :profile-id      profile-id
                                  :content-type    mtype})]
    {:resource-id  (:id object)
     :resource-uri (resource-uri public-uri (:id object))
     :filename     filename
     :mtype        mtype
     :size         (:size object)}))
