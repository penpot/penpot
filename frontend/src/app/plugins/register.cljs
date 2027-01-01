;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.plugins.register
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.schema :as sm]
   [app.common.types.plugins :as ctp]
   [app.common.uri :as u]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.repo :as rp]
   [app.main.data.workspace.pending-pages :as dwpp]
   [app.main.store :as st]
   [app.util.object :as obj]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [promesa.core :as p]))

;; Needs to be here because moving it to `app.main.data.workspace.mcp` will
;; cause a circular dependency
(def mcp-plugin-id "96dfa740-005d-8020-8007-55ede24a2bae")

(def mcp-permissions
  #{"user:read" "library:read" "library:write"
    "comment:read" "comment:write" "content:read" "content:write"
    "allow:global" "manage:projects" "manage:teams" "manage:delete"
    ;; Keeps the rollbacks not reported yet across reloads
    "allow:localstorage"})

;; Permissions only granted to plugins that pass `global-allowed?`
(def global-permissions
  #{"allow:global" "manage:projects" "manage:teams" "manage:delete"})

;; Loopback hosts that may serve global plugins over any scheme
(def ^:private trusted-hosts
  #{"localhost" "127.0.0.1" "[::1]" "::1"})

;; Domains whose https subdomains may serve global plugins
(def ^:private trusted-domains
  #{"penpot.dev" "penpot.app"})

(defn- trusted-url?
  "True when the url host is one of `trusted-hosts`, or the url uses
  https and its host is a subdomain of one of `trusted-domains`. Hosts
  are compared ignoring case and a trailing dot."
  [url]
  (let [uri  (some-> url u/uri)
        host (some-> uri :host str/lower (str/rtrim "."))]
    (or (contains? trusted-hosts host)
        (and (= "https" (some-> uri :scheme str/lower))
             (some? host)
             (boolean (some #(str/ends-with? host (str "." %)) trusted-domains))))))

(defn global-requested?
  "True when the plugin asks for global scope or a management permission."
  [{:keys [scope permissions]}]
  (or (= "global" scope)
      (boolean (some global-permissions permissions))))

(defn global-allowed?
  "True when the plugin may run with global scope and use the management
  API. The feature is still in progress, so only the bundled MCP plugin
  and plugins served from a trusted url get it."
  [{:keys [plugin-id host]}]
  (or (= plugin-id mcp-plugin-id)
      (trusted-url? host)))

;; Promise that resolves when plugins runtime is initialized.
;; Lives here to avoid circular dependency: workspace.mcp -> app.plugins -> app.plugins.api -> workspace
(defonce ^:private runtime-ready-promise (p/deferred))

(defn wait-for-runtime
  "Returns a promise that resolves when plugins runtime is initialized."
  []
  runtime-ready-promise)

(defn signal-runtime-ready
  "Signals that plugins runtime has been initialized. Called by app.plugins/init-plugins-runtime."
  []
  (when (p/pending? runtime-ready-promise)
    (p/resolve runtime-ready-promise true)))

;; Stores the installed plugins information
(defonce ^:private registry (atom {}))

(defn plugins-list
  "Retrieves the plugin data as an ordered list of plugin elements"
  []
  (->> (:ids @registry)
       (mapv #(dm/get-in @registry [:data %]))))

(defn get-plugin
  [id]
  (dm/get-in @registry [:data id]))

(defn parse-manifest
  "Build a registry entry from a plugin manifest. Keep the original URL
  reference, but derive the resource base from the resolved absolute URL."
  ([plugin-url manifest]
   (parse-manifest plugin-url plugin-url manifest))
  ([plugin-url resolved-url ^js manifest]
   (let [name  (obj/get manifest "name")
         desc  (obj/get manifest "description")
         code  (obj/get manifest "code")
         icon  (obj/get manifest "icon")
         vers  (d/nilv (obj/get manifest "version") 1)
         scope (obj/get manifest "scope")

         permissions (into #{} (obj/get manifest "permissions" []))
         permissions
         (cond-> permissions
           ;; Global plugins must be explicitly allowed by the user
           (= "global" scope)
           (conj "allow:global")

           (contains? permissions "content:write")
           (conj "content:read")

           (contains? permissions "library:write")
           (conj "library:read")

           (contains? permissions "comment:write")
           (conj "comment:read")

           (contains? permissions "clipboard:write")
           (conj "clipboard:read"))

         resolved-uri
         (u/uri resolved-url)

         origin
         (if (= vers 1)
           (-> resolved-uri
               (assoc :path "")
               (str))
           (-> resolved-uri
               (u/join ".")
               (str)))

         prev-plugin
         (->> (:data @registry)
              (vals)
              (d/seek (fn [plugin]
                        (and (= name (:name plugin))
                             (= origin (:host plugin))))))

         plugin-id
         (d/nilv (:plugin-id prev-plugin) (str (uuid/next)))

         manifest
         (d/without-nils
          {:plugin-id plugin-id
           :url (str plugin-url)
           :version vers
           :scope scope
           :name name
           :description desc
           :host origin
           :code code
           :icon icon
           :permissions (into #{} (map str) permissions)})]
     (cond
       (not (sm/validate ctp/schema:registry-entry manifest))
       (.error js/console (clj->js (sm/explain ctp/schema:registry-entry manifest)))

       (and (global-requested? manifest)
            (not (global-allowed? manifest)))
       (throw (ex-info "Global plugins are not allowed from this host"
                       {:type ::global-not-allowed
                        :host origin}))

       :else
       manifest))))

(defn subscribe-registry!
  "Subscribes f, called with no arguments on every registry change.
  Returns f."
  [f]
  (add-watch registry f (fn [_ _ old new]
                          (when-not (identical? old new)
                            (f))))
  f)

(defn unsubscribe-registry!
  [f]
  (remove-watch registry f)
  nil)

(defn load-from-store
  []
  (reset! registry (get-in @st/state [:profile :props :plugins] {})))

(defn init
  []
  (load-from-store))

(declare remove-plugin!)

;; Plugin ids with a persist in flight; install/remove calls on them are skipped
(defonce ^:private in-flight (atom #{}))

(defonce ^:private in-flight-listeners (atom #{}))

(defn subscribe-in-flight!
  "Subscribes f, called with the in-flight id set on every change.
  Calls f immediately with the current set. Returns f."
  [f]
  (swap! in-flight-listeners conj f)
  (f @in-flight)
  f)

(defn unsubscribe-in-flight!
  [f]
  (swap! in-flight-listeners disj f)
  nil)

(defn- notify-in-flight!
  []
  (let [ids @in-flight]
    (doseq [f @in-flight-listeners]
      (f ids))))

(defn- track!
  [plugin-id]
  (swap! in-flight conj plugin-id)
  (notify-in-flight!))

(defn- release!
  [plugin-id]
  (swap! in-flight disj plugin-id)
  (notify-in-flight!))

(defn- validation-error?
  [err]
  (= :validation (:type (ex-data err))))

(defn- drop-local!
  [{:keys [plugin-id]}]
  (swap! registry #(-> %
                       (update :ids (fn [ids] (vec (remove (partial = plugin-id) ids))))
                       (update :data dissoc plugin-id))))

(defn- insert-at
  [ids idx id]
  (let [v   (vec ids)
        idx (max 0 (min idx (count v)))]
    (vec (concat (subvec v 0 idx) [id] (subvec v idx)))))

(defn- restore-local!
  "Puts the stored plugin back into the registry at position idx."
  [{:keys [plugin-id] :as plugin} idx]
  (swap! registry #(-> %
                       (update :ids (fn [ids]
                                      (insert-at (remove (partial = plugin-id) ids)
                                                 idx
                                                 plugin-id)))
                       (assoc-in [:data plugin-id] plugin))))

(defn install-plugin!
  [plugin]
  (let [plugin-id (:plugin-id plugin)
        previous  (get-plugin plugin-id)
        prev-idx  (.indexOf (vec (:ids @registry)) plugin-id)]
    (when-not (contains? @in-flight plugin-id)
      (track! plugin-id)
      (letfn [(update-ids [ids]
                (conj
                 (->> ids (remove #(= % (:plugin-id plugin))))
                 (:plugin-id plugin)))]
        (swap! registry #(-> %
                             (update :ids update-ids)
                             (update :data assoc (:plugin-id plugin) plugin)))
        (->> (rp/cmd! :add-profile-plugin {:plugin plugin})
             (rx/subs! (fn [_]
                         (release! plugin-id))
                       (fn [err]
                         (release! plugin-id)
                         ;; Restore the previous version in place, else drop it
                         (if previous
                           (restore-local! previous prev-idx)
                           (drop-local! plugin))
                         ;; Other failures may have reached the server: undo it
                         ;; once by re-saving the previous version or removing
                         ;; the new entry, without further rollback.
                         (when-not (validation-error? err)
                           (->> (if previous
                                  (rp/cmd! :add-profile-plugin {:plugin previous})
                                  (rp/cmd! :remove-profile-plugin {:plugin-id plugin-id}))
                                (rx/subs! (fn [_] nil)
                                          (fn [err2]
                                            (.error js/console "Rollback failed:" err2)))))
                         (.error js/console "Failed to install plugin:" err))))))))

(defn remove-plugin!
  [{:keys [plugin-id]}]
  (let [stored   (get-plugin plugin-id)
        prev-idx (.indexOf (vec (:ids @registry)) plugin-id)]
    (when-not (contains? @in-flight plugin-id)
      (track! plugin-id)
      (letfn [(update-ids [ids]
                (->> ids
                     (remove #(= % plugin-id))))]
        (swap! registry #(-> %
                             (update :ids update-ids)
                             (update :data dissoc plugin-id)))
        (->> (rp/cmd! :remove-profile-plugin {:plugin-id plugin-id})
             (rx/subs! (fn [_]
                         (release! plugin-id))
                       (fn [err]
                         (release! plugin-id)
                         (when stored
                           ;; Restore in place; validation errors keep it server-side
                           (restore-local! stored prev-idx)
                           ;; Other failures: re-save it once, without further rollback
                           (when-not (validation-error? err)
                             (->> (rp/cmd! :add-profile-plugin {:plugin stored})
                                  (rx/subs! (fn [_] nil)
                                            (fn [err2]
                                              (.error js/console "Rollback install failed:" err2))))))
                         (.error js/console "Failed to remove plugin:" err))))))))

(defn has-permission?
  "True when the plugin was granted `permission`. The permissions in
  `global-permissions` also need the plugin to pass `global-allowed?`."
  [plugin-id permission]
  (cond
    (= plugin-id "00000000-0000-0000-0000-000000000000") true
    (= plugin-id mcp-plugin-id) (contains? mcp-permissions permission)
    :else (let [{:keys [permissions] :as plugin} (dm/get-in @registry [:data plugin-id])]
            (and (contains? permissions permission)
                 (or (not (contains? global-permissions permission))
                     (global-allowed? plugin))))))

(defn- read-only-reason
  "Why plugin writes must fail in `state`, or nil when they can go ahead.
  The read-only flag alone is not a reason: the Inspect tab sets it too,
  and it only hides the editing tools."
  [state file-id]
  (let [wglobal (:workspace-global state)]
    (cond
      (some? (:persistence-lock wglobal))
      "because changes cannot be saved right now"

      (not (dm/get-in state [:permissions :can-edit]))
      "because you cannot edit this file"

      (dwpp/loading? state (:current-file-id state))
      "while the file is still loading"

      (some? (:preview-id wglobal))
      "while a version is being previewed"

      (and (some? file-id) (dch/restore-edit-blocked? state file-id))
      "while a version is being restored"

      (dm/get-in state [:render-state :lost])
      "because the canvas stopped rendering")))

(defn check-writable
  "Throws when the workspace cannot accept a plugin write. An explicit
  target scopes the direct-restore gate; the other reasons apply to the
  workspace. Passing nil skips only the direct-restore gate."
  ([] (check-writable (:current-file-id @st/state)))
  ([file-id]
   (when-let [reason (read-only-reason @st/state file-id)]
     (throw (ex-info (str "[PENPOT PLUGIN] The workspace is read-only " reason)
                     {:type ::read-only})))))

(def ^:private write-permissions
  #{"content:write" "library:write"})

(defn check-file-permission
  "Check a permission for a write that targets an explicit file."
  [plugin-id permission file-id]
  (when (contains? write-permissions permission)
    (check-writable file-id))
  (has-permission? plugin-id permission))

(defn check-permission
  "True when the plugin was granted `permission`. A write permission also
  runs `check-writable`, which throws while the workspace is read-only."
  [plugin-id permission]
  (check-file-permission plugin-id permission (:current-file-id @st/state)))

(defn check-version-restore-permission
  "The restore coordinator can accept a plugin restore without taking
  ownership of a direct restore's edit gate."
  [plugin-id]
  (check-file-permission plugin-id "content:write" nil))

(defn get-plugin-data
  [state plugin-id]
  (get-in state [:profile :props :plugins :data plugin-id]))
