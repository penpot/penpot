;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.rpc.commands.viewer
  (:require
   [app.binfile.common :as bfc]
   [app.common.data :as d]
   [app.common.exceptions :as ex]
   [app.common.features :as cfeat]
   [app.common.files.helpers :as cfh]
   [app.common.files.tokens :as cfo]
   [app.common.schema :as sm]
   [app.common.types.file :as ctf]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.teams :as teams]
   [app.rpc.cond :as-alias cond]
   [app.rpc.doc :as-alias doc]
   [app.rpc.helpers :as rph]
   [app.rpc.permissions :as perms]
   [app.util.services :as sv]
   [cuerdas.core :as str]))

;; --- QUERY: View Only Bundle

(def ^:private view-only-data-keys
  "Minimal `:data` keys a view-only bundle exposes, for the primary file
   and for each linked library alike. Keep both scopes on this single
   definition so they cannot drift apart."
  [:id :options :pages :pages-index :components])

(defn- remove-not-allowed-pages
  [data allowed]
  (-> data
      (update :pages (fn [pages] (filterv #(contains? allowed %) pages)))
      (update :pages-index select-keys allowed)))

(defn- same-file-component-ref?
  "Whether `shape` references a component of this same file. A reference
   missing `:component-file` means a same-file reference."
  [file-id shape]
  (and (associative? shape)
       (some? (:component-id shape))
       (or (nil? (:component-file shape))
           (= file-id (:component-file shape)))))

(defn- find-library-refs
  "Return `{lib-id #{component-id}}` referenced by the given shapes.
   Counterpart of `same-file-refs`, kept for the library side: this one
   requires a non-nil `:component-file`; same-file references are none."
  [shapes]
  (reduce (fn [acc shape]
            (if (and (map? shape)
                     (some? (:component-file shape))
                     (some? (:component-id shape)))
              (update acc (:component-file shape) (fnil conj #{}) (:component-id shape))
              acc))
          {}
          shapes))

(defn- component-shapes
  "Shapes owned by a library component: the subtree rooted at its main
   instance. Stored components carry no `:objects`; they point at the main
   instance through `:main-instance-id`/`:main-instance-page` instead. Looks
   the page up in the component's own library first and in any other loaded
   library as fallback (cloned or moved components); ties break by library
   id order so the fallback is deterministic. Returns nil when the main
   instance cannot be resolved."
  [libs-by-id lib-id {:keys [main-instance-id main-instance-page]}]
  (when (and (some? main-instance-id) (some? main-instance-page))
    (let [objects (or (get-in libs-by-id [lib-id :data :pages-index main-instance-page :objects])
                      (some (fn [[_ lib]]
                              (get-in lib [:data :pages-index main-instance-page :objects]))
                            (sort-by key libs-by-id)))]
      (when (and (some? objects) (some? (get objects main-instance-id)))
        (cfh/get-children-with-self objects main-instance-id)))))

(defn- collect-used-library-components
  "Walk the objects of the primary file data the view-only bundle emits,
   and of the referenced library components themselves, and return a map
   of `{lib-id #{component-id}}` with every library component the emitted
   data needs. The caller passes that data: pages scoped to the link and
   the already trimmed components map, so deleted components are never
   walked. Follows nested references to a fixpoint so trimming never
   drops a component that is only reached through another component."
  [primary-data libs-by-id]
  (let [root-shapes (concat (mapcat (comp vals :objects) (vals (:pages-index primary-data)))
                            (mapcat (comp vals :objects) (vals (:components primary-data))))]
    (loop [seen {}]
      (let [nested (mapcat (fn [[lib-id comp-ids]]
                             (mapcat #(component-shapes libs-by-id lib-id
                                                        (get-in libs-by-id [lib-id :data :components %]))
                                     comp-ids))
                           seen)
            merged (merge-with into seen (find-library-refs (concat root-shapes nested)))]
        (if (= merged seen)
          seen
          (recur merged))))))

(defn- trim-library-data
  "Reduce a linked library to the minimum a share-link viewer needs: keep
   the narrow `:data` keys, drop the library's own pages (a share link
   never grants pages of a library), and keep only the components
   referenced by the allowed pages of the primary file. Envelope metadata
   outside `:data` (name, project, sync state) is intentionally preserved:
   the viewer client needs it and it carries no design content."
  [used-refs {:keys [id] :as lib}]
  (-> lib
      (update :data select-keys view-only-data-keys)
      (assoc-in [:data :pages] [])
      (assoc-in [:data :pages-index] {})
      (update-in [:data :components] select-keys (get used-refs id #{}))))

(defn- same-file-refs
  "Return the ids of this file's components referenced by `shapes`.
   Counterpart of `find-library-refs`, which handles the library side.
   A reference missing `:component-file` means a same-file reference;
   library references are handled by `trim-library-data` and skipped."
  [file-id shapes]
  (into #{}
        (keep (fn [shape]
                (when (same-file-component-ref? file-id shape)
                  (:component-id shape))))
        shapes))

(defn- referenced-component-ids
  "Return the ids of the primary file's live components a share-link
   viewer of `allowed` pages must receive: every live component referenced
   transitively from those pages. A referenced component that is deleted
   is neither emitted nor expanded; the bundle never carries stored
   shapes of deleted components. References are traced through the full
   realized data — a component's subtree may live on an excluded page —
   but only the ids are returned; the emitted bundle carries the trimmed
   map inline. Terminates on cycles."
  [realized-file allowed]
  (let [file-id    (:id realized-file)
        seed-shapes (->> (vals (select-keys (:pages-index (:data realized-file)) allowed))
                         (mapcat (comp vals :objects)))]
    (loop [seen    #{}
           pending (vec (same-file-refs file-id seed-shapes))]
      (if (empty? pending)
        seen
        (let [comp-id   (peek pending)
              pending'  (pop pending)]
          (if (contains? seen comp-id)
            (recur seen pending')
            (let [component (get-in realized-file [:data :components comp-id])
                  live?     (and (some? component) (not (:deleted component)))
                  extra     (when live?
                              (same-file-refs file-id
                                              (ctf/get-component-shapes (:data realized-file)
                                                                        component)))]
              (recur (if live? (conj seen comp-id) seen)
                     (into pending' extra)))))))))

(defn get-share-link-scope
  "Filter file and libraries to the content exposed by a share-link bundle.
  The caller must authorize the source and supply its current dependencies.
  Realization can cross excluded pages to resolve component references."
  [cfg file libs pages]
  (let [realized (fdata/realize-pointers cfg file)
        file     (-> file
                     (update :data remove-not-allowed-pages pages)
                     (assoc-in [:data :components]
                               (select-keys (get-in realized [:data :components])
                                            (referenced-component-ids realized pages)))
                     (update :data select-keys view-only-data-keys))
        allowed  (-> realized
                     (update :data remove-not-allowed-pages pages)
                     (assoc-in [:data :components] (get-in file [:data :components])))
        libs     (mapv (fn [lib]
                         (update-in (fdata/realize-pointers cfg lib)
                                    [:data :components]
                                    #(into {} (remove (comp :deleted val)) %)))
                       libs)
        used     (collect-used-library-components (:data allowed) (d/index-by :id libs))]
    {:file file
     :libraries (mapv #(trim-library-data used %) libs)}))

(defn obfuscate-email
  "Obfuscate the `email` for share-link members so the viewer only sees a
   partially redacted address. Accepts any string shape (including nil,
   missing `@`, or a domain with no `.`) and falls back to a fully-masked
   result rather than throwing — the function is called while building the
   view-only bundle for anonymous viewers, so an NPE here would abort the
   entire share-link response."
  [email]
  (let [[name domain]
        (str/split (or email "") "@" 2)

        [_ rest]
        (str/split (or domain "") "." 2)

        name
        (if (> (count name) 3)
          (str (subs name 0 1) (apply str (take (dec (count name)) (repeat "*"))))
          "****")]

    (str name "@****" (when rest (str "." rest)))))

(defn anonymize-member
  [member]
  (-> (select-keys member [:id :email :name :fullname :photo-id])
      (update :email obfuscate-email)
      (assoc :can-read true)))

(defn- get-view-only-bundle
  [{:keys [::db/conn] :as cfg} {:keys [profile-id file-id share-id include-deleted-libraries ::perms] :as params}]
  (let [;; The storage pointer is internal bookkeeping: this bundle is an RPC
        ;; response and must not expose it.
        file    (-> (bfc/get-file cfg file-id :read-only? include-deleted-libraries)
                    (bfc/file->response))

        project (db/get conn :project
                        {:id (:project-id file)}
                        {:columns [:id :name :team-id]})

        team    (-> (db/get conn :team {:id (:team-id project)})
                    (teams/decode-row))

        share-link? (= :share-link (:type perms))

        members    (cond->> (teams/get-team-members conn (:team-id project))
                     share-link? (mapv anonymize-member))

        member-ids (into #{} (map :id) members)

        perms   (assoc perms :in-team (contains? member-ids profile-id))

        _       (-> (cfeat/get-team-enabled-features cf/flags team)
                    (cfeat/check-client-features! (:features params))
                    (cfeat/check-file-features! (:features file)))

        libs    (->> (if include-deleted-libraries
                       (bfc/get-file-library-dependencies conn file-id)
                       (bfc/get-legacy-viewer-libraries conn file-id))
                     (mapv (fn [{:keys [id] :as lib}]
                             (cond-> (merge lib (bfc/get-file cfg id
                                                              :read-only? include-deleted-libraries
                                                              :include-deleted? include-deleted-libraries))
                               include-deleted-libraries
                               (assoc :deleted-at (:deleted-at lib))

                               :always
                               (bfc/file->response)))))

        ;; A share link never grants pages of a linked library, so trim
        ;; each library to the components the emitted bundle references:
        ;; pages are scoped to the link and the components map already
        ;; dropped deleted components, so neither of them seeds library
        ;; references. Membership bundles keep the full libraries.
        scope   (if share-link?
                  (get-share-link-scope cfg file libs (:pages perms))
                  {:file (update file :data select-keys view-only-data-keys)
                   :libraries libs})

        ;; Use the scoped pages and the same dependency snapshot as the
        ;; bundle. The untrimmed data supplies activation and definitions,
        ;; but only a share link's permitted pages can select tokens.
        [tokens page-names]
        (fdata/with-pointers cfg
          (let [data   (:data file)
                pages  (get-in scope [:file :data :pages-index])
                names  (d/update-vals pages :name)
                tokens (when (bfc/token-values? file)
                         (let [source-id (cfo/get-tokens-source data)
                               lib       (if (or (nil? source-id) (= source-id file-id))
                                           (cfo/get-tokens-lib data)
                                           (some-> (d/seek #(= source-id (:id %)) libs)
                                                   :data
                                                   cfo/get-tokens-lib))]
                           (if share-link?
                             (cfo/get-pages-tokens data lib (vals pages))
                             (cfo/get-active-tokens data lib))))]
            [tokens names]))

        decode-link
        (fn [row]
          (-> row
              (update :pages db/decode-pgarray #{})
              ;; NOTE: the flags are deprecated but are still present
              ;; on the table on old rows. The flags are pgarray and
              ;; for avoid decoding it (because they are no longer used
              ;; on frontend) we just dissoc the column attribute from
              ;; row.
              (dissoc :flags)))

        ;; NOTE: on the share-link path we fetch at most the caller's own
        ;; row with a composite (id, file-id) predicate, so sibling tokens
        ;; never leave postgres. The membership path keeps the full list
        ;; the share-management UI needs. A nil share-id never falls back
        ;; to the full query; it simply resolves to an empty vector.
        links   (if share-link?
                  (if-some [row (db/get* conn :share-link {:id share-id :file-id file-id})]
                    [(decode-link row)]
                    [])
                  (mapv decode-link (db/query conn :share-link {:file-id file-id})))

        fonts   (db/query conn :team-font-variant
                          {:team-id (:id team)
                           :deleted-at nil})]

    {:users members
     :profiles members
     :fonts fonts
     :tokens tokens
     :page-names page-names
     :project project
     :share-links links
     :libraries (:libraries scope)
     :file (:file scope)
     :team (assoc team :permissions perms)
     :permissions perms}))

(def schema:get-view-only-bundle
  [:map {:title "get-view-only-bundle"}
   [:file-id ::sm/uuid]
   [:share-id {:optional true} ::sm/uuid]
   [:include-deleted-libraries {:optional true} ::sm/boolean]
   [:features {:optional true} ::cfeat/features]])

(defn- run-legacy-viewer-read
  [cfg f]
  (db/tx-run! cfg
              (fn [cfg]
                (db/exec-one! cfg ["SET TRANSACTION ISOLATION LEVEL REPEATABLE READ"])
                (f (assoc cfg ::bfc/legacy-viewer-read true)))))

(sv/defmethod ::get-view-only-bundle
  {::rpc/auth false
   ::doc/added "1.17"
   ::sm/params schema:get-view-only-bundle}
  [system {:keys [::rpc/profile-id file-id share-id include-deleted-libraries] :as params}]
  (let [run-read (if include-deleted-libraries bfc/run-linked-library-read run-legacy-viewer-read)]
    (run-read system
              (fn [system]
                (let [perms  (perms/get-file-read-permissions system profile-id file-id share-id)
                      params (assoc params ::perms perms :profile-id profile-id)]

                  ;; A share link cannot read a file with a deleted
                  ;; ancestor. The membership check already requires
                  ;; a live hierarchy.
                  (when (or (not perms)
                            (and (= :share-link (:type perms))
                                 (not (perms/resolve-team-id system {:file-id file-id}))))
                    (ex/raise :type :not-found
                              :code :object-not-found
                              :hint "object not found"))

                  (cond-> (get-view-only-bundle system params)
                    include-deleted-libraries
                    (rph/with-header "cache-control" "no-store")))))))
