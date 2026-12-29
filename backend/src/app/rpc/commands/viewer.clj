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
   [app.common.schema :as sm]
   [app.common.types.file :as ctf]
   [app.common.types.text :as txt]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.teams :as teams]
   [app.rpc.cond :as-alias cond]
   [app.rpc.doc :as-alias doc]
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

(defn- font-attr-value?
  [value]
  (and (some? value) (not= "" value)))

(defn- select-font-attrs
  [obj]
  (cond-> {}
    (font-attr-value? (:font-id obj))         (assoc :font-id (:font-id obj))
    (font-attr-value? (:font-family obj))     (assoc :font-family (:font-family obj))
    (font-attr-value? (:font-variant-id obj)) (assoc :font-variant-id (:font-variant-id obj))
    (font-attr-value? (:font-weight obj))     (assoc :font-weight (:font-weight obj))
    (font-attr-value? (:font-style obj))      (assoc :font-style (:font-style obj))))

(defn- font-weight-value
  [value]
  (or (some-> value str parse-long) 400))

(defn- font-style-value
  [value]
  (if (and (string? value) (not= "" value))
    (str/lower value)
    "normal"))

(defn- family-match?
  [a b]
  (and (string? a)
       (string? b)
       (= (str/lower a) (str/lower b))))

(defn- custom-font-id?
  [font-id]
  (and (string? font-id)
       (str/starts-with? font-id "custom-")))

(defn- custom-font-name
  [row]
  (str "custom-" (:font-id row)))

(defn- font-variant-id
  [row]
  (str (:font-style row) "-" (:font-weight row)))

(defn- weight-style-match?
  [selector row]
  (and (= (font-weight-value (:font-weight selector))
          (font-weight-value (:font-weight row)))
       (= (font-style-value (:font-style selector))
          (font-style-value (:font-style row)))))

(defn- default-variant-rows
  [rows]
  (when (seq rows)
    (let [sorted    (sort-by (juxt #(font-weight-value (:font-weight %))
                                   #(if (= "normal" (font-style-value (:font-style %)))
                                      0
                                      1))
                             rows)
          first-row (first sorted)
          weight    (font-weight-value (:font-weight first-row))
          style     (font-style-value (:font-style first-row))]
      (filterv #(and (= weight (font-weight-value (:font-weight %)))
                     (= style (font-style-value (:font-style %))))
               sorted))))

(defn- matching-variants
  [variants selector]
  (let [font-id    (:font-id selector)
        variant-id (:font-variant-id selector)]
    (cond
      (custom-font-id? font-id)
      (let [font-variants (filterv #(= (custom-font-name %) font-id) variants)]
        (or (when (some? variant-id)
              (seq (filterv #(and (= variant-id (font-variant-id %))
                                  (= font-id (custom-font-name %)))
                            font-variants)))
            (seq (filterv #(weight-style-match? selector %) font-variants))
            (seq (default-variant-rows font-variants))))

      (and (nil? font-id) (some? (:font-family selector)))
      (seq (filterv #(and (family-match? (:font-family selector) (:font-family %))
                          (weight-style-match? selector %))
                    variants))

      :else
      nil)))

(defn- text-node-selectors
  [attrs content]
  (letfn [(walk [attrs node]
            (let [attrs    (merge attrs (select-font-attrs node))
                  children (:children node)]
              (if (txt/is-text-node? node)
                [attrs]
                (mapcat #(walk attrs %) children))))]
    (if (map? content)
      (walk attrs content)
      [])))

(defn- text-shape-selectors
  [shape]
  (when (and (= :text (:type shape))
             (map? (:content shape)))
    (text-node-selectors (select-font-attrs shape) (:content shape))))

(defn- scope-shapes
  [{:keys [file realized-data libs-by-id used-refs]}]
  (let [allowed-pages  (set (:pages (:data file)))
        pages          (select-keys (:pages-index (:data realized-data)) allowed-pages)
        page-shapes    (mapcat (comp vals :objects) (vals pages))
        primary-shapes (mapcat (fn [component]
                                 (when (some? component)
                                   (ctf/get-component-shapes (:data realized-data) component)))
                               (vals (:components (:data file))))
        library-shapes (mapcat (fn [[lib-id component-ids]]
                                 (mapcat (fn [component-id]
                                           (when-let [component (get-in libs-by-id
                                                                        [lib-id :data :components component-id])]
                                             (component-shapes libs-by-id lib-id component)))
                                         component-ids))
                               used-refs)]
    (concat page-shapes primary-shapes library-shapes)))

(defn filter-used-font-variants
  "Return only the team font variant rows used by text shapes in the
   share-link view-only content `content`."
  [variants content]
  (let [selectors (->> (scope-shapes content)
                       (mapcat text-shape-selectors)
                       (into []))
        used-ids  (into #{}
                        (comp (mapcat #(matching-variants variants %))
                              (keep :id))
                        selectors)]
    (filterv #(contains? used-ids (:id %)) variants)))

(defn get-share-link-content
  "Return the share-link view-only content scope: scoped file data,
   trimmed libraries and the realized structures used to derive them."
  [{:keys [::db/conn] :as cfg} file perms]
  (let [;; The share-link bundle carries the primary file's components
        ;; too: reuse the realization the library trim already needs and
        ;; keep the emitted map inline. The walk may cross onto excluded
        ;; pages (a retained component's subtree can live there), so the
        ;; whole file is realized on each share-link bundle request.
        ;; Pointer-map is operator-enabled and not active in production;
        ;; revisit if it ships.
        file-id       (:id file)
        realized-data (fdata/realize-pointers cfg file)
        scoped-file   (-> file
                          (update :data remove-not-allowed-pages (:pages perms))
                          (assoc-in [:data :components]
                                    (select-keys (:components (:data realized-data))
                                                 (referenced-component-ids realized-data (:pages perms))))
                          (update :data select-keys view-only-data-keys))
        libs          (->> (bfc/get-file-libraries conn file-id)
                           (mapv (fn [{:keys [id] :as lib}]
                                   (-> (merge lib (bfc/get-file cfg id))
                                       (bfc/file->response)))))
        libs'         (mapv #(fdata/realize-pointers cfg %) libs)
        libs-by-id    (d/index-by :id libs')
        allowed-data  (-> realized-data
                          (update :data remove-not-allowed-pages (:pages perms))
                          (assoc-in [:data :components]
                                    (get-in scoped-file [:data :components])))
        used-refs     (collect-used-library-components (:data allowed-data) libs-by-id)
        trimmed-libs  (mapv #(trim-library-data used-refs %) libs')]
    {:file scoped-file
     :libraries trimmed-libs
     :realized-data realized-data
     :libs-by-id libs-by-id
     :used-refs used-refs}))

(defn- get-view-only-bundle
  [{:keys [::db/conn] :as cfg} {:keys [profile-id file-id share-id ::perms] :as params}]
  (let [;; The storage pointer is internal bookkeeping: this bundle is an RPC
        ;; response and must not expose it.
        file    (-> (bfc/get-file cfg file-id)
                    (bfc/file->response))

        project (db/get conn :project
                        {:id (:project-id file)}
                        {:columns [:id :name :team-id]})

        team    (-> (db/get conn :team {:id (:team-id project)})
                    (teams/decode-row))

        members    (cond->> (teams/get-team-members conn (:team-id project))
                     (= :share-link (:type perms))
                     (mapv anonymize-member))

        member-ids (into #{} (map :id) members)

        perms   (assoc perms :in-team (contains? member-ids profile-id))

        _       (-> (cfeat/get-team-enabled-features cf/flags team)
                    (cfeat/check-client-features! (:features params))
                    (cfeat/check-file-features! (:features file)))

        content (when (= :share-link (:type perms))
                  (get-share-link-content cfg file perms))

        file    (if content
                  (:file content)
                  (update file :data select-keys view-only-data-keys))

        libs    (if content
                  (:libraries content)
                  (->> (bfc/get-file-libraries conn file-id)
                       (mapv (fn [{:keys [id] :as lib}]
                               (-> (merge lib (bfc/get-file cfg id))
                                   (bfc/file->response))))))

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
        ;; never leave postgres. A nil share-id never falls back to the
        ;; full query; it simply resolves to an empty vector. On the
        ;; membership path only callers with edit permission receive the
        ;; share-link list the share-management UI needs; read-only
        ;; members get an empty vector.
        links   (if (= :share-link (:type perms))
                  (if-some [row (db/get* conn :share-link {:id share-id :file-id file-id})]
                    [(decode-link row)]
                    [])
                  (if (:can-edit perms)
                    (mapv decode-link (db/query conn :share-link {:file-id file-id}))
                    []))

        fonts   (let [fonts (db/query conn :team-font-variant
                                      {:team-id (:id team)
                                       :deleted-at nil})]
                  (if content
                    (filter-used-font-variants fonts content)
                    fonts))]

    {:users members
     :profiles members
     :fonts fonts
     :project project
     :share-links links
     :libraries libs
     :file file
     :team (assoc team :permissions perms)
     :permissions perms}))

(def schema:get-view-only-bundle
  [:map {:title "get-view-only-bundle"}
   [:file-id ::sm/uuid]
   [:share-id {:optional true} ::sm/uuid]
   [:features {:optional true} ::cfeat/features]])

(sv/defmethod ::get-view-only-bundle
  {::rpc/auth false
   ::doc/added "1.17"
   ::sm/params schema:get-view-only-bundle}
  [system {:keys [::rpc/profile-id file-id share-id] :as params}]
  (db/run! system
           (fn [system]
             (let [perms  (perms/get-file-read-permissions system profile-id file-id share-id)
                   params (-> params
                              (assoc ::perms perms)
                              (assoc :profile-id profile-id))]

               ;; When we have neither profile nor share, we just return a not
               ;; found response to the user.
               (when-not perms
                 (ex/raise :type :not-found
                           :code :object-not-found
                           :hint "object not found"))

               (get-view-only-bundle system params)))))
