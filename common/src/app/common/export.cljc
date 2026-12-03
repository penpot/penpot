;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.export
  "The shapes of an asset export job, shared by its producer (the
  backend, which freezes them in the job row) and its consumer (the
  exporter worker, which renders them).

  One source of truth on purpose: the row stores plain JSON (every id
  and enum a string) and each side decodes with the repo transformer
  (`sm/json-transformer`), so a drift between what the backend writes
  and what the exporter reads fails in tests instead of in production."
  (:require
   [app.common.schema :as sm]))

(def schema:export-item
  "One thing to render: where it lives (file, page, object), what to
  produce of it (type, scale) and what to call it. The same item shape
  the legacy `/api/export` surface received, frozen in the params of
  the job; the optional `share-id` marks the item as coming from a
  public share."
  [:map {:title "export-item" :closed true}
   [:file-id   ::sm/uuid]
   [:page-id   ::sm/uuid]
   [:object-id ::sm/uuid]
   [:type      [::sm/one-of #{:png :jpeg :webp :svg :pdf}]]
   [:name      ::sm/text]
   ;; a plain string on purpose, empty included: the export form sends
   ;; `""` when the user types no suffix, and the legacy `/api/export`
   ;; surface took it that way; the worker concatenates it as-is
   [:suffix    :string]
   [:scale     ::sm/number]
   [:share-id  {:optional true} ::sm/uuid]])

(def schema:export-items
  "The items of one assets run, as the exporter validates them after
  normalizing the claim."
  [:vector {:min 1} schema:export-item])

(def schema:params
  "Business params of an asset export: the items to render, frozen when
  the job was created, plus the options that shape the output. There is
  no `wait` here: a job is followed by its id, not waited on. The
  optional `kind` declares the export the caller asked for (`:frames`
  joins pages into one pdf); absent it is a shapes export. The worker
  reads it as declared instead of inferring it from the items."
  [:map {:title "export-assets-params" :closed true}
   [:exports        schema:export-items]
   [:kind           {:optional true} [::sm/one-of #{:shapes :frames}]]
   [:name           {:optional true} ::sm/text]
   [:skip-children  {:optional true} ::sm/boolean]
   [:force-multiple {:optional true} ::sm/boolean]
   [:is-wasm        {:optional true} ::sm/boolean]])

(def schema:internal-params
  "Stored asset-export params, including the server-owned public base URI.
  Legacy scope is removed by the backend decoder before validation."
  (conj schema:params [:public-uri {:optional true} ::sm/text]))
