;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.main.data.workspace.branches
  "Data layer for file branching: the branches of a file, the diff of a
  branch against main, applying it to main, updating it from main, and
  ending it. Mirrors the patterns in `app.main.data.workspace.versions`."
  (:require
   [app.common.data :as d]
   [app.config :as cf]
   [app.main.data.common :as dcm]
   [app.main.data.event :as ev]
   [app.main.data.helpers :as dsh]
   [app.main.data.modal :as modal]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as dwp]
   [app.main.data.workspace.branch-reviews :as dwbr]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [app.util.storage :as storage]
   [beicon.v2.core :as rx]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]))

;; --- What a command says when the file it ends on loads again
;;
;; Creating or ending a branch opens another file, and an apply or an
;; update can reload the window. Both take the toast away before anybody
;; reads it: a file that loads hides the notifications of the one before,
;; and a new window has none. The command keeps its toast for the file it
;; lands on, and the branch bar shows it once that file is on screen.

(def ^:private kept-toast-storage-key
  ::kept-toast)

(defn- keep-toast
  "Keep a toast of `level` that says `content` until the file `file-id`
  is on screen (`show-kept-toast`). It is kept in the browser session
  and written at once: a reload can come right after."
  [file-id level content]
  (ptk/reify ::keep-toast
    ptk/EffectEvent
    (effect [_ _ _]
      (binding [storage/*sync* true]
        (swap! storage/session assoc kept-toast-storage-key {:file-id file-id
                                                             :level level
                                                             :content content})))))

(defn show-kept-toast
  "Show the toast a command kept for the file `file-id`, once. One kept
  for another file is dropped: the user went somewhere else meanwhile."
  [file-id]
  (ptk/reify ::show-kept-toast
    ptk/WatchEvent
    (watch [_ _ _]
      (let [{:keys [level content] :as toast} (get @storage/session kept-toast-storage-key)]
        (when (some? toast)
          (binding [storage/*sync* true]
            (swap! storage/session dissoc kept-toast-storage-key)))
        (if (and (some? toast) (= file-id (:file-id toast)))
          (rx/of (if (= :warning level)
                   (ntf/warn content)
                   (ntf/success content)))
          (rx/empty))))))

;; --- A branch that ended leaves its file in the history of the browser
;;
;; The Back button, or a tab reopened, asks for a file that is gone. The
;; browser session remembers the branches this user ended and the file each
;; one came from, so the workspace goes there in place of an error page
;; (`check-ended-branch`).

(def ^:private ended-storage-key
  ::ended)

(defn- remember-ended
  "Remember that the branch file `file-id` is gone, and that it came from
  `source-file-id`."
  [file-id source-file-id]
  (ptk/reify ::remember-ended
    ptk/EffectEvent
    (effect [_ _ _]
      (when (and (uuid? file-id) (uuid? source-file-id))
        (binding [storage/*sync* true]
          (swap! storage/session assoc-in [ended-storage-key file-id] source-file-id))))))

(defn get-ended-source
  "The file the ended branch file `file-id` came from, nil for a file that
  is no branch this session ended."
  [file-id]
  (get-in @storage/session [ended-storage-key file-id]))

(defn check-ended-branch
  "Ask the server for the file `file-id` of a branch this session ended,
  before anything of the workspace asks for it. A file that is gone takes
  the user to the one it came from, in its place of the history. Any other
  answer calls `on-open`: the file may be back, restored from the
  dashboard, and other errors belong to the workspace."
  [file-id on-open]
  (ptk/reify ::check-ended-branch
    ptk/WatchEvent
    (watch [_ _ _]
      (let [open (fn [_] (on-open) (rx/empty))]
        (->> (rp/cmd! :get-file-info {:id file-id})
             (rx/mapcat open)
             (rx/catch (fn [cause]
                         (if (= :not-found (:type (ex-data cause)))
                           (rx/of (dcm/go-to-workspace :file-id (get-ended-source file-id)
                                                       ::rt/replace true))
                           (open cause)))))))))

(defn- reload-window
  []
  (ptk/reify ::reload-window
    ptk/EffectEvent
    (effect [_ _ _]
      (dom/reload-current-window))))

(defn- reload-file-window
  "Hard-reload the browser window so the open file is re-fetched from
  scratch. Used after an apply or an update from main, which rewrite the file
  server-side (including repair changes); a full reload is the most
  robust way to show the new state without local/server divergence. The
  toast of the command, the one in sight, is shown again after it."
  []
  (ptk/reify ::reload-file-window
    ptk/WatchEvent
    (watch [_ state _]
      (let [{:keys [type level content]} (:notification state)]
        (if (and (= :toast type)
                 (contains? #{:success :warning} level)
                 (string? content))
          (rx/of (keep-toast (:current-file-id state) level content)
                 (reload-window))
          (rx/of (reload-window)))))))

(declare open-branch)

(defn- set-branch-integration
  "Mark an update from main (`op` `:update`) or an apply (`op` `:apply`)
  of `branch-id` as in flight, so a second one is not sent meanwhile."
  [branch-id op]
  (ptk/reify ::set-branch-integration
    ptk/UpdateEvent
    (update [_ state]
      (assoc state :workspace-branch-integration {:branch-id branch-id :op op}))))

(defn- clear-branch-integration
  "End the in-flight mark of `set-branch-integration`: the command
  answered, was refused, or its save failed."
  []
  (ptk/reify ::clear-branch-integration
    ptk/UpdateEvent
    (update [_ state]
      (dissoc state :workspace-branch-integration))))

(defn- integration-running?
  "True while an update from main or an apply is in flight."
  [state]
  (contains? state :workspace-branch-integration))

(defonce default-state
  {:status :loading
   :data nil
   :limits nil})

(declare fetch-branches)
(declare fetch-branching-limits)
(declare fetch-branch-context)

(defn init-branches-state
  []
  (ptk/reify ::init-branches-state
    ptk/UpdateEvent
    (update [_ state]
      (assoc state :workspace-branches default-state))

    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (fetch-branches)
             (fetch-branching-limits)))))

(defn update-branches-state
  [branch-state]
  (ptk/reify ::update-branches-state
    ptk/UpdateEvent
    (update [_ state]
      (update state :workspace-branches merge branch-state))))

(defn- set-branch-count
  "Store the branch count of `file-id`: `{:file-id .. :count n}`, or
  `{:file-id .. :status :error}` when the count could not be loaded."
  [file-id count-state]
  (ptk/reify ::set-branch-count
    ptk/UpdateEvent
    (update [_ state]
      (assoc state :workspace-branch-count (assoc count-state :file-id file-id)))))

(defn fetch-branch-count
  "Load how many live branches the family of the open file has, archived
  ones included: the count the branch quota checks. The header reads it
  to decide whether to show its branch row, so it loads with the file; it
  compares nothing, unlike the listing, which loads only when a user opens
  the switcher or the all-branches dialog. A count belonging to ANOTHER
  file is dropped synchronously, as `fetch-branch-context` drops its own.
  A failure is kept as an error, which shows the row: a count that is
  unknown must not hide branches the file may have. With `listed`, the
  number of branches a listing just returned, a failure keeps that number
  instead: the listing is a lower bound of the family's count, which is
  all the header needs to show its row. The count lives under its own key
  because `init-branches-state` resets `:workspace-branches`."
  ([] (fetch-branch-count nil))
  ([listed]
   (ptk/reify ::fetch-branch-count
     ptk/UpdateEvent
     (update [_ state]
       (let [file-id (:current-file-id state)]
         (if (= file-id (get-in state [:workspace-branch-count :file-id]))
           state
           (dissoc state :workspace-branch-count))))

     ptk/WatchEvent
     (watch [_ state _]
       (when-let [file-id (:current-file-id state)]
         (->> (rp/cmd! :get-file-branch-count {:file-id file-id})
              (rx/map #(set-branch-count file-id {:count (:count %)}))
              (rx/catch (fn [_]
                          (rx/of (set-branch-count file-id (if (some? listed)
                                                             {:count listed}
                                                             {:status :error})))))))))))

(defn branch-count-failed?
  "True when the branch count of the open file could not be loaded."
  [state]
  (= :error (get-in state [:workspace-branch-count :status])))

(defn fetch-branches
  "Load the branch listing of the open file. A failure leaves the listing
  in `:error`, never in an empty list, so it cannot read as a file with no
  branches. A successful listing also reloads the branch count, so the
  header follows a delete or a materialize made from the listing. The
  count is reloaded rather than taken from the listing, which holds only
  the branches of one source while the count covers the family; the
  listing's size stands in only when that reload fails."
  []
  (ptk/reify ::fetch-branches
    ptk/WatchEvent
    (watch [_ state _]
      (when-let [file-id (:current-file-id state)]
        ;; the open file may itself be a branch; branches are listed by their
        ;; source (main), so resolve the source first (nil when on main) and
        ;; list siblings against it, so the panel is complete from a branch too
        (->> (rp/cmd! :get-file-branch-info {:file-id file-id})
             (rx/mapcat (fn [info]
                          (let [root (or (:source-file-id info) file-id)]
                            (rp/cmd! :get-file-branches {:file-id root :include-archived true}))))
             (rx/mapcat (fn [data]
                          (rx/of (update-branches-state {:status :loaded :data data})
                                 (fetch-branch-count (count data)))))
             (rx/catch (fn [_]
                         (rx/of (update-branches-state {:status :error})))))))))

(defn get-branch-by-name
  "The branch of `rows`, the listing of a file, that already goes by
  `name`, or nil when the name is free: every list tells the branches
  apart by name alone, so two of them cannot share it. An archived branch
  keeps its name, since restoring it would bring it back among the open
  ones. Case and the spaces around do not tell two names apart. `own-id`
  is the branch being renamed, whose own name is free."
  ([rows name] (get-branch-by-name rows name nil))
  ([rows name own-id]
   (let [normalize #(str/lower (str/trim (or % "")))
         wanted    (normalize name)]
     (d/seek #(and (not= own-id (:id %))
                   (= wanted (normalize (:name %))))
             rows))))

(defn- set-branch-merges
  [merges-state]
  (ptk/reify ::set-branch-merges
    ptk/UpdateEvent
    (update [_ state]
      (assoc state :workspace-branch-merges merges-state))))

(defn fetch-branch-merges
  "Load the merges into the open file's main, newest first, into
  `:workspace-branch-merges` (`{:status :loading|:loaded|:error}` plus
  `:data`): who merged each branch, when, and the comment left with it.
  The command resolves a branch to its main, so it is asked about the
  open file as is. A failure is kept as an error, never as an empty list,
  so it cannot read as a file with no merges."
  []
  (ptk/reify ::fetch-branch-merges
    ptk/UpdateEvent
    (update [_ state]
      (assoc state :workspace-branch-merges {:status :loading}))

    ptk/WatchEvent
    (watch [_ state _]
      (when-let [file-id (:current-file-id state)]
        (->> (rp/cmd! :get-file-branch-merges {:file-id file-id})
             (rx/map #(set-branch-merges {:status :loaded :data %}))
             (rx/catch (fn [_] (rx/of (set-branch-merges {:status :error})))))))))

(defn fetch-branching-limits
  "Load the size limits this instance refuses beyond, so the panel can
  state them before a user meets one. The numbers live in the backend
  config and are never restated here."
  []
  (ptk/reify ::fetch-branching-limits
    ptk/WatchEvent
    (watch [_ state _]
      (when (nil? (get-in state [:workspace-branches :limits]))
        (->> (rp/cmd! :get-branching-limits {})
             (rx/map #(update-branches-state {:limits %}))
             (rx/catch (fn [_] (rx/empty))))))))

(defn- refusal-code
  "The code of a branching refusal `cause`, or nil when the cause is a
  failed save of the open file before the command: the code a save
  failure carries is the save's, never a branching refusal."
  [cause]
  (let [{:keys [type code]} (ex-data cause)]
    (when (not= :persistence type)
      code)))

(defn- refusal-notification
  "The notification for a branching refusal, naming the limit it hit and
  what to do instead, or `fallback` when the cause is not one, as a
  failed save before the command is not. The number comes from the
  refusal itself: the copy never keeps its own copy of a limit, so it
  cannot drift from the config the gate reads."
  [cause fallback]
  (let [code  (refusal-code cause)
        limit (:limit (ex-data cause))]
    (case code
      :branching-shape-limit-exceeded
      (ntf/warn (tr "workspace.branches.limits.refuse-shapes" (str limit)))

      :branching-page-limit-exceeded
      (ntf/warn (tr "workspace.branches.limits.refuse-pages" (str limit)))

      :branching-oplog-limit-exceeded
      (ntf/warn (tr "workspace.branches.limits.refuse-changes" (str limit)))

      :cannot-branch-a-branch
      (ntf/warn (tr "workspace.branches.limits.refuse-nested"))

      :base-snapshot-missing
      (ntf/error (tr "workspace.branches.limits.refuse-base-missing"))

      ;; the branch changed state under an open panel: one line for the
      ;; whole family, because what the user does next is the same
      (:branch-not-found :branch-merged :branch-not-open)
      (ntf/warn (tr "workspace.branches.limits.refuse-stale"))

      ;; the branch to cut from, apply to, or update from is archived
      ;; or gone (`:branch-stacking`)
      :source-branch-not-open
      (ntf/warn (tr "workspace.branches.limits.refuse-source-not-open"))

      :invalid-branch-name
      (ntf/warn (tr "workspace.branches.limits.refuse-name"))

      ;; an apply needs the branch up to date with main
      :branch-behind-source
      (ntf/warn (tr "workspace.branches.apply.behind"))

      ;; the same refusal as the `:unsupported` update status, raised
      ;; while squashing an update, so it reads the same to a user
      :unsupported-update-squash
      (ntf/warn (tr "workspace.branches.update.unsupported"))

      ;; every change of the comparison was deselected: nothing to apply
      ;; or to update, and the branch stays as it is
      :nothing-to-merge
      (ntf/warn (tr "workspace.branches.merge.nothing-selected"))

      (ntf/error fallback))))

;; --- Dashboard popover (list a file's branches from the dashboard)

(defn- set-dashboard-branches
  [file-id rows]
  (ptk/reify ::set-dashboard-branches
    ptk/UpdateEvent
    (update [_ state]
      (assoc state :dashboard-branches {:file-id file-id :data rows}))))

(defn load-file-branches
  "Load the open and archived branches of `file-id` into
  `:dashboard-branches` as `{:file-id .. :data rows}` (used by the
  dashboard branches popover). These are the file's direct branches: the
  badge counts the whole family, so the two agree only while branches of
  branches are off. The previous list is cleared first, every list is
  tagged with its file, and the next load cancels this one, so a popover
  opened on another file never shows another file's entries."
  [file-id]
  (ptk/reify ::load-file-branches
    ptk/UpdateEvent
    (update [_ state]
      (assoc state :dashboard-branches {:file-id file-id :data []}))

    ptk/WatchEvent
    (watch [_ _ stream]
      (->> (rp/cmd! :get-file-branches {:file-id file-id :include-archived true})
           (rx/map #(set-dashboard-branches file-id %))
           (rx/catch (fn [_] (rx/of (set-dashboard-branches file-id []))))
           (rx/take-until (rx/filter (ptk/type? ::load-file-branches) stream))))))

(defn rename-branch
  [id name]
  (assert (uuid? id) "expected valid uuid for `id`")
  (ptk/reify ::rename-branch
    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rp/cmd! :update-file-branch-info {:branch-id id :name name})
           (rx/mapcat (fn [_] (rx/of (fetch-branches) (fetch-branch-context))))
           (rx/catch (fn [cause] (rx/of (refusal-notification cause (tr "workspace.branches.lifecycle.error")))))))))

(defn set-branch-description
  "Update a branch's free-text description (shown in the Branch info modal).
  Refreshes the panel and the on-branch banner so the new value is visible.
  `on-success` gets the description the server stored, and `on-error` is
  called after the refusal toast, so the dialog that asked can show the
  saved text or keep the user's draft."
  ([id description] (set-branch-description id description nil))
  ([id description {:keys [on-success on-error]}]
   (assert (uuid? id) "expected valid uuid for `id`")
   (ptk/reify ::set-branch-description
     ptk/WatchEvent
     (watch [_ _ _]
       (->> (rp/cmd! :update-file-branch-info {:branch-id id :description description})
            (rx/mapcat (fn [answer]
                         (when on-success
                           (on-success (:description answer)))
                         (rx/of (fetch-branches) (fetch-branch-context))))
            (rx/catch (fn [cause]
                        (when on-error
                          (on-error cause))
                        (rx/of (refusal-notification cause (tr "workspace.branches.lifecycle.error"))))))))))

(defn archive-branch
  "Archive a branch, or restore it with `archived?` false. The context
  refreshes as well, so the banner of the open branch follows its status."
  ([id] (archive-branch id true))
  ([id archived?]
   (assert (uuid? id) "expected valid uuid for `id`")
   (ptk/reify ::archive-branch
     ptk/WatchEvent
     (watch [_ _ _]
       (->> (rp/cmd! :archive-file-branch {:branch-id id :archived archived?})
            (rx/mapcat (fn [_] (rx/of (fetch-branches) (fetch-branch-context))))
            (rx/catch (fn [cause] (rx/of (refusal-notification cause (tr "workspace.branches.lifecycle.error"))))))))))

(defn delete-branch
  "Delete a branch. Deleting the open branch takes its file away, so the
  caller passes `open-file-id` (the file it comes from) to land there once
  the branch is gone; this session is not sent away by the deletion it
  made itself. Without `open-file-id`, deleting the open branch lands on
  the source its branch context names, as the banner does; deleting any
  other branch stays where the user is."
  ([id] (delete-branch id nil))
  ([id open-file-id]
   (assert (uuid? id) "expected valid uuid for `id`")
   (ptk/reify ::delete-branch
     ptk/WatchEvent
     (watch [_ state _]
       (let [ctx     (:workspace-branch-context state)
             land-on (or open-file-id
                         (when (and (= (:current-file-id state) (:file-id ctx))
                                    (= id (get-in ctx [:info :id])))
                           (get-in ctx [:info :source-file-id])))]
         (->> (rp/cmd! :delete-file-branch {:branch-id id})
              (rx/mapcat (fn [_] (rx/concat
                                  (rx/of (ntf/success (tr "workspace.branches.lifecycle.deleted"))
                                         (fetch-branches))
                                  ;; there is a file to land on only when
                                  ;; the branch deleted is the open file
                                  (if (uuid? land-on)
                                    (rx/of (remember-ended (:current-file-id state) land-on)
                                           (keep-toast land-on :success (tr "workspace.branches.lifecycle.deleted"))
                                           (open-branch land-on))
                                    (rx/empty)))))
              (rx/catch (fn [cause] (rx/of (refusal-notification cause (tr "workspace.branches.lifecycle.error")))))))))))

(defn materialize-branch
  "Turn a branch into an ordinary file: `branch-id` is the branch row id
  (the `:id` of a row of `get-file-branches`), and the command persists
  the branch's derived state as the file's own data payload, drops the op
  log and clears the branch marker, so every later read and write takes
  the ordinary route. The content stays; what goes is the branch itself,
  so the file can no longer be compared with main or merged into it. The
  branch row is soft-deleted, so refreshing the panel drops the row and
  refreshing the context drops the banner when the file that left the
  branch is the open one."
  [branch-id]
  (assert (uuid? branch-id) "expected valid uuid for `branch-id`")
  (ptk/reify ::materialize-branch
    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rp/cmd! :detach-file-branch {:branch-id branch-id})
           (rx/mapcat (fn [_] (rx/of (ntf/success (tr "workspace.branches.materialize.success"))
                                     (fetch-branches)
                                     (fetch-branch-context))))
           (rx/catch (fn [cause] (rx/of (refusal-notification cause (tr "workspace.branches.lifecycle.error")))))))))

(defn create-branch
  "Create a branch from the open file, force-persisting it first so the
  merge base captures the latest edits, and jump into the new branch.
  A save that fails creates no branch. Errors surface as a toast; the
  caller closes the dialog."
  [name description]
  (assert (string? name) "expected string for `name`")
  (ptk/reify ::create-branch
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id (:current-file-id state)]
        (rx/concat
         ;; Force-persist the open file first so the merge base captures
         ;; the latest edits. The ::force-persist event must be dispatched
         ;; at the top level (not piped into the mapcat below).
         (rx/of ::dwp/force-persist (ev/event {::ev/name "create-branch"}))
         ;; `wait-persisted-or-error` emits exactly one value, so the
         ;; branch is created exactly once, and raises when the save
         ;; fails, so a branch never misses the edits.
         (->> (dwp/wait-persisted-or-error)
              (rx/mapcat #(rp/cmd! :create-file-branch
                                   {:file-id file-id
                                    :name name
                                    :description description}))
              (rx/mapcat
               (fn [{:keys [branch-file-id]}]
                 ;; jump into the new branch; the branch switcher in the
                 ;; header shows where the user landed
                 (rx/of (keep-toast branch-file-id :success (tr "workspace.branches.create.success" name))
                        (open-branch branch-file-id))))
              (rx/catch
               (fn [cause]
                 (rx/of (refusal-notification cause (tr "workspace.branches.create.error")))))))))))

(defn toggle-branch-switcher
  "Open or close the branch switcher popover of the workspace header. With
  no argument it flips the current state; `open?` forces it."
  ([] (toggle-branch-switcher nil))
  ([open?]
   (ptk/reify ::toggle-branch-switcher
     ptk/UpdateEvent
     (update [_ state]
       (let [open? (if (some? open?)
                     (boolean open?)
                     (not (:workspace-branch-switcher state)))]
         (assoc state :workspace-branch-switcher open?))))))

(defn has-branches?
  "True when the open file takes part in branching: it is a branch, or it
  is main and has at least one branch (archived ones count, so they stay
  reachable). The header only shows the branch switcher then. It reads the
  branch count, never the listing, so a listing that fails or is still
  loading cannot hide the switcher. A count that failed shows the
  switcher too: opening it loads the listing, which settles the count."
  [state]
  (or (some? (get-in state [:workspace-branch-context :info]))
      (branch-count-failed? state)
      (pos? (get-in state [:workspace-branch-count :count] 0))))

(defn on-main?
  "True when the open file is known to be main: its context says that it
  is not a branch. While the context loads, or when it fails, nobody
  knows, so what only main offers must not show and go away."
  [state]
  (let [ctx (:workspace-branch-context state)]
    (and (some? (:current-file-id state))
         (= (:current-file-id state) (:file-id ctx))
         (true? (:loaded? ctx))
         (nil? (:info ctx)))))

(defn open-branch
  "Navigate to the branch file as a normal workspace file. The branch
  switcher and any open dialog close; once there, the header shows the
  branch."
  [branch-file-id]
  (assert (uuid? branch-file-id) "expected valid uuid for `branch-file-id`")
  (ptk/reify ::open-branch
    ptk/UpdateEvent
    (update [_ state]
      (assoc state :workspace-branch-switcher false))

    ptk/WatchEvent
    (watch [_ _ _]
      ;; the all-branches dialog may be the one that asked
      (rx/of (modal/hide)
             (dcm/go-to-workspace :file-id branch-file-id)))))

(defn show-branches
  "The entry point of the File menu and the Ctrl/Cmd+Alt+B shortcut. A
  file that has branches gets the branches dialog (the full list, the
  same the switcher's \"All branches\" opens, which shows this shortcut);
  one with none gets the create-branch dialog. No-op when the branching
  feature flag is disabled."
  []
  (ptk/reify ::show-branches
    ptk/WatchEvent
    (watch [_ state _]
      (when (contains? cf/flags :branching)
        (if (has-branches? state)
          (rx/of (toggle-branch-switcher false)
                 (modal/show :branches-list {}))
          (rx/of (modal/show :create-branch {})))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; COMPARE (read-only 3-way diff)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn item-key
  "The key a change or a conflict of a diff is chosen and marked as
  viewed by: its change key
  (`app.common.files.branch-merge/change-key`), or its kind and id for an
  entry that carries none."
  [item]
  (or (:key item) (str (name (:kind item)) ":" (:id item))))

(defn change-fingerprint
  "A digest of what the diff entry `item` is: what happened to it and the
  values it moved between. A review mark is kept with it, so a mark made
  on a change that later became another one no longer counts."
  [item]
  (str (hash [(:status item) (:changed-attrs item) (:shape item) (:source item) (:branch item)])))

(def ^:private left-out-storage-key
  ::left-out)

(defn get-left-out
  "The per-change selection kept for the branch `branch-id` in
  `direction`: the change keys the user left OUT of the merge or update.
  It is kept for the browser session, by branch, so it outlives the
  compare mode, a visit to another file and the reload an update ends
  with: an apply asked from any place leaves out the same changes. It is
  forgotten once the merge or update it was made for goes in
  (`forget-left-out`)."
  [branch-id direction]
  (get-in @storage/session [left-out-storage-key branch-id direction] #{}))

(defn- store-left-out
  "Keep `excluded`, the selection of `direction`, for `branch-id`. It is
  written at once: an update reloads the window right after."
  [branch-id direction excluded]
  (binding [storage/*sync* true]
    (swap! storage/session assoc-in [left-out-storage-key branch-id direction] excluded)))

;; The choices made on the conflicts of a branch are kept for the browser
;; session too: deciding them can take long, and a reload must not start it
;; over. Each one is kept with what its conflict was, so a conflict that
;; changed since asks again.

(def ^:private choices-storage-key
  ::conflict-choices)

(defn get-conflicts
  "The conflicts to resolve for the branch `branch-id`. The set an update
  from main returned (`attempt`, the `:workspace-branch-conflicts` entry)
  wins over the one of the diff: it is the very set the command matches
  the resolutions against, and the diff can list another one."
  [attempt diff-state branch-id]
  (if (and (= branch-id (:branch-id attempt)) (seq (:conflicts attempt)))
    (:conflicts attempt)
    (get-in diff-state [:diff :conflicts])))

(defn conflict-fingerprint
  "A digest of what the conflict `conflict` asks: the values of the two
  sides or, for one that is decided whole, the sides themselves. What the
  editor works out again by itself (the caches of the geometry and the
  place of the glyphs of a text) does not count: opening the page of a
  text already changes it."
  [{:keys [reason changed-attrs source branch]}]
  (let [authored #(cond-> % (map? %) (dissoc :selrect :points :position-data))
        attrs    (authored changed-attrs)]
    (str (hash (if (seq attrs)
                 [reason attrs]
                 [reason (authored source) (authored branch)])))))

(defn- get-kept-choices
  "The choices kept for the conflicts `conflicts` of the branch
  `branch-id`, as the `:resolutions` and `:by-hand` of the diff state. One
  made on a conflict that is another one now is not among them."
  [branch-id conflicts]
  (let [kept (get-in @storage/session [choices-storage-key branch-id])]
    (reduce (fn [choices {:keys [id] :as conflict}]
              (let [{:keys [fingerprint resolution by-hand]} (get kept id)]
                (if (and (some? fingerprint)
                         (= fingerprint (conflict-fingerprint conflict)))
                  (cond-> (assoc-in choices [:resolutions id] resolution)
                    (some? by-hand) (assoc-in [:by-hand id] by-hand))
                  choices)))
            {:resolutions {} :by-hand {}}
            conflicts)))

(defn- store-choices
  "Keep the choices `state` has for the conflicts `ids`. They are written
  at once: the window can go at any time."
  [state ids]
  (let [{:keys [branch-id resolutions by-hand] :as diff-st} (:workspace-branch-diff state)
        conflicts (get-conflicts (:workspace-branch-conflicts state) diff-st branch-id)
        entries   (into {}
                        (comp (filter #(contains? ids (:id %)))
                              (map (fn [{:keys [id] :as conflict}]
                                     [id (d/without-nils
                                          {:fingerprint (conflict-fingerprint conflict)
                                           :resolution  (get resolutions id)
                                           :by-hand     (get by-hand id)})])))
                        conflicts)]
    (when (and (uuid? branch-id) (seq entries))
      (binding [storage/*sync* true]
        (swap! storage/session update-in [choices-storage-key branch-id] merge entries)))))

(defn- forget-choices
  "Drop the choices made on the conflicts of the branch `branch-id`: the
  update they were made for went in."
  [branch-id]
  (ptk/reify ::forget-choices
    ptk/UpdateEvent
    (update [_ state]
      (if (= branch-id (get-in state [:workspace-branch-diff :branch-id]))
        (update state :workspace-branch-diff dissoc :resolutions :by-hand)
        state))

    ptk/EffectEvent
    (effect [_ _ _]
      (binding [storage/*sync* true]
        (swap! storage/session update choices-storage-key dissoc branch-id)))))

(declare fetch-diff-viewed)

(defn update-branch-diff
  [diff-state]
  (ptk/reify ::update-branch-diff
    ptk/UpdateEvent
    (update [_ state]
      (update state :workspace-branch-diff merge diff-state))))

(defn- set-loaded-diff
  "Store the answer `diff` of the diff that was loading. In the direction
  conflicts are resolved in, the choices kept for the conflicts it brings
  come with it (`get-kept-choices`)."
  [diff]
  (ptk/reify ::set-loaded-diff
    ptk/UpdateEvent
    (update [_ state]
      (let [diff-st   (assoc (:workspace-branch-diff state) :status :loaded :diff diff)
            branch-id (:branch-id diff-st)]
        (assoc state :workspace-branch-diff
               (if (= :source->branch (:direction diff-st))
                 (merge diff-st
                        (get-kept-choices branch-id
                                          (get-conflicts (:workspace-branch-conflicts state)
                                                         diff-st
                                                         branch-id)))
                 diff-st))))))

(defn fetch-branch-diff
  "Load the 3-way diff for `branch-id`. `direction` selects which side's
  changes to show: `:branch->source` (default, the branch's outgoing
  changes) or `:source->branch` (the source's incoming changes the branch
  lacks). A newer fetch cancels any previous in-flight one, so a stale
  response can never land over a direction/branch switch."
  ([branch-id] (fetch-branch-diff branch-id :branch->source))
  ([branch-id direction]
   (assert (uuid? branch-id) "expected valid uuid for `branch-id`")
   (ptk/reify ::fetch-branch-diff
     ptk/UpdateEvent
     (update [_ state]
       (let [prev  (:workspace-branch-diff state)
             same? (= branch-id (:branch-id prev))
             same-direction? (and same? (= direction (:direction prev)))]
         (assoc state :workspace-branch-diff
                {:status    :loading
                 :branch-id branch-id
                 :direction direction
                 ;; a refetch for the SAME branch keeps the per-change
                 ;; selection of each direction and the conflict choices
                 ;; (they name the same entities), so going from one
                 ;; direction to the other and back loses nothing; a
                 ;; different branch starts with the selection kept for it
                 :excluded  (if same?
                              (or (:excluded prev) {})
                              (get-in @storage/session [left-out-storage-key branch-id] {}))
                 ;; the review marks are the ones of the direction: they
                 ;; stay while it reloads, and load again with the diff
                 :viewed  (if same-direction? (or (:viewed prev) #{}) #{})
                 :resolutions (when same? (:resolutions prev))
                 :by-hand     (when same? (:by-hand prev))})))
     ptk/WatchEvent
     (watch [_ _ stream]
       (->> (rp/cmd! :get-file-branch-diff {:branch-id branch-id :direction direction})
            (rx/mapcat #(rx/of (set-loaded-diff %)
                               (fetch-diff-viewed)))
            (rx/catch (fn [_]
                        (rx/of (update-branch-diff {:status :error}))))
            (rx/take-until (rx/filter (ptk/type? ::fetch-branch-diff) stream)))))))

(defn diff-excluded
  "The per-change selection of `diff-state` (the `:workspace-branch-diff`
  entry) for the direction it shows: the change keys left OUT of the
  merge or update. Each direction keeps its own."
  [diff-state]
  (get-in diff-state [:excluded (:direction diff-state :branch->source)] #{}))

(defn toggle-diff-excluded
  "Toggle the per-change selection of the current diff, in the direction
  it shows. `change-keys` are change keys
  (`app.common.files.branch-merge/change-key`); a key the selection holds
  is left OUT of the merge or update, and a key it lacks travels.
  `include?` sets them all to that side instead of toggling (the group
  checkbox): nil flips the whole batch, which is what a single row
  checkbox needs too. The selection is kept for the branch
  (`get-left-out`)."
  ([change-keys] (toggle-diff-excluded change-keys nil))
  ([change-keys include?]
   (assert (set? change-keys) "expected a set of change keys")
   (ptk/reify ::toggle-diff-excluded
     ptk/UpdateEvent
     (update [_ state]
       (let [direction (get-in state [:workspace-branch-diff :direction] :branch->source)]
         (update-in state [:workspace-branch-diff :excluded direction]
                    (fn [excluded]
                      (let [excluded (or excluded #{})
                            include? (if (some? include?)
                                       include?
                                       (every? excluded change-keys))]
                        (if include?
                          (apply disj excluded change-keys)
                          (into excluded change-keys)))))))

     ptk/EffectEvent
     (effect [_ state _]
       (let [{:keys [branch-id direction] :as diff-st} (:workspace-branch-diff state)]
         (when (uuid? branch-id)
           (store-left-out branch-id (or direction :branch->source) (diff-excluded diff-st))))))))

(defn- diff-items
  "Every entry of the diff in `diff-state`, by its key (`item-key`)."
  [diff-state]
  (into {}
        (map (juxt item-key identity))
        (concat (get-in diff-state [:diff :changes])
                (get-in diff-state [:diff :conflicts]))))

(defn- set-diff-viewed
  "Keep `viewed` as the review marks of the diff of `branch-id` in
  `direction`, when that is still the one in the store."
  [branch-id direction viewed]
  (ptk/reify ::set-diff-viewed
    ptk/UpdateEvent
    (update [_ state]
      (let [diff-st (:workspace-branch-diff state)]
        (if (and (= branch-id (:branch-id diff-st))
                 (= direction (:direction diff-st)))
          (assoc-in state [:workspace-branch-diff :viewed] viewed)
          state)))))

(defn fetch-diff-viewed
  "Load the changes the profile marked as viewed in the comparison the
  store holds. A mark counts while its change is still what it was when
  it was marked (`change-fingerprint`): a layer that changed again asks
  to be viewed again. The marks are the profile's own and the same
  inside and outside a branch review. A failure leaves the marks as they
  are."
  []
  (ptk/reify ::fetch-diff-viewed
    ptk/WatchEvent
    (watch [_ state _]
      (let [{:keys [branch-id direction status] :as diff-st} (:workspace-branch-diff state)]
        (if (= :loaded status)
          (let [items (diff-items diff-st)]
            (->> (rp/cmd! :get-branch-change-marks {:branch-id branch-id :direction direction})
                 (rx/map (fn [marks]
                           (set-diff-viewed
                            branch-id direction
                            (into #{}
                                  (keep (fn [{:keys [change-key fingerprint]}]
                                          (when (= fingerprint
                                                   (some-> (get items change-key) change-fingerprint))
                                            change-key)))
                                  marks))))
                 (rx/catch (fn [_] (rx/empty)))))
          (rx/empty))))))

(defn toggle-diff-viewed
  "Mark the change `item-key` as viewed in the compare mode, or clear
  the mark. `viewed?` forces one side; nil flips it. The mark shows at
  once and is kept for the profile, with the fingerprint of the change
  as it stands; if it cannot be kept, the marks are read again. The
  marks only guide the review: the merge does not read them."
  ([item-key] (toggle-diff-viewed item-key nil))
  ([item-key viewed?]
   (ptk/reify ::toggle-diff-viewed
     ptk/UpdateEvent
     (update [_ state]
       (update-in state [:workspace-branch-diff :viewed]
                  (fn [viewed]
                    (let [viewed  (or viewed #{})
                          viewed? (if (some? viewed?)
                                    viewed?
                                    (not (contains? viewed item-key)))]
                      (if viewed?
                        (conj viewed item-key)
                        (disj viewed item-key))))))

     ptk/WatchEvent
     (watch [_ state _]
       (let [{:keys [branch-id direction viewed] :as diff-st} (:workspace-branch-diff state)
             item (get (diff-items diff-st) item-key)]
         ;; only a change of the diff has a mark to keep
         (if (and (some? item) (uuid? branch-id))
           (->> (rp/cmd! :set-branch-change-mark
                         {:branch-id branch-id
                          :direction direction
                          :change-key item-key
                          :fingerprint (change-fingerprint item)
                          :viewed (contains? viewed item-key)})
                (rx/ignore)
                (rx/catch (fn [_] (rx/of (fetch-diff-viewed)))))
           (rx/empty)))))))

(defn forget-left-out
  "Drop the per-change selection of the branch `branch-id` in
  `direction`: the merge or update it was made for went in."
  [branch-id direction]
  (assert (uuid? branch-id) "expected valid uuid for `branch-id`")
  (ptk/reify ::forget-left-out
    ptk/UpdateEvent
    (update [_ state]
      (if (= branch-id (get-in state [:workspace-branch-diff :branch-id]))
        (update-in state [:workspace-branch-diff :excluded] dissoc direction)
        state))

    ptk/EffectEvent
    (effect [_ _ _]
      (store-left-out branch-id direction #{}))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; BRANCH CONTEXT (banner when the open file is a branch)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- set-branch-context
  "Store the branch context of `file-id`. The state value is
  `{:file-id .. :loaded? true :info <row-or-nil>}`, so consumers can tell
  \"this file is not a branch\" (loaded, nil info) apart from \"not loaded
  yet\" — see `refs/branch-context` for the `:info` lens."
  [file-id info]
  (ptk/reify ::set-branch-context
    ptk/UpdateEvent
    (update [_ state]
      (assoc state :workspace-branch-context {:file-id file-id
                                              :loaded? true
                                              :info info}))))

(defn- set-branch-context-failed
  "Record that the branch context of `file-id` could not be loaded. A
  context of the same file stays as it was, so a network error never
  takes the banner away. Otherwise the context is stored as not loaded
  (`{:file-id .. :loaded? false}`), never as a loaded nil `:info`, which
  would cache the file as not a branch and stop every later fetch."
  [file-id]
  (ptk/reify ::set-branch-context-failed
    ptk/UpdateEvent
    (update [_ state]
      (if (= file-id (get-in state [:workspace-branch-context :file-id]))
        state
        (assoc state :workspace-branch-context {:file-id file-id :loaded? false})))))

(defn fetch-branch-context
  "Load branch metadata for the current file (nil when it is not a branch).
  A context belonging to ANOTHER file is dropped synchronously so the
  banner/header never show stale data while the RPC is in flight. If the
  file is already known NOT to be a branch the RPC is skipped entirely (a
  file cannot become a branch, and this event fires on every save/focus).
  A failed fetch keeps the context it had (`set-branch-context-failed`),
  and the next fetch cancels this one, so a superseded answer never lands.
  If `behind` grew since the loaded context of the SAME file (main
  advanced while working on the branch), surface a notification; the
  first fetch of a file only sets that baseline."
  []
  (ptk/reify ::fetch-branch-context
    ptk/UpdateEvent
    (update [_ state]
      (let [file-id (:current-file-id state)
            ctx     (:workspace-branch-context state)]
        (if (or (nil? ctx) (= file-id (:file-id ctx)))
          state
          (dissoc state :workspace-branch-context))))

    ptk/WatchEvent
    (watch [_ state stream]
      (when-let [file-id (:current-file-id state)]
        (let [ctx         (:workspace-branch-context state)
              same-file?  (= file-id (:file-id ctx))
              not-branch? (and same-file? (:loaded? ctx) (nil? (:info ctx)))
              prev-behind (when (and same-file? (:loaded? ctx))
                            (get-in ctx [:info :behind]))]
          (when-not not-branch?
            (->> (rp/cmd! :get-file-branch-info {:file-id file-id})
                 (rx/mapcat
                  (fn [info]
                    (rx/concat
                     (rx/of (set-branch-context file-id info))
                     (if (and (number? prev-behind)
                              (> (or (:behind info) 0) prev-behind))
                       (rx/of (ntf/info (tr "workspace.branches.main-advanced")))
                       (rx/empty)))))
                 (rx/catch (fn [_] (rx/of (set-branch-context-failed file-id))))
                 (rx/take-until (rx/filter (ptk/type? ::fetch-branch-context) stream)))))))))

(def ^:private source-check-interval
  "How often, in milliseconds, an open branch asks how it stands against
  main while nobody saves or comes back to the tab."
  30000)

(defn- window-in-sight?
  []
  (= "visible" (.-visibilityState ^js js/document)))

(defn watch-source
  "Ask how the open branch stands against main every `interval`
  milliseconds while the window is in sight (`in-sight?`), so the bar
  says that main moved on without a save or a return to the tab. The
  server answers from a cache while neither side changes. It stops with
  `stop-watching-source`, or when another watch starts."
  ([] (watch-source source-check-interval window-in-sight?))
  ([interval in-sight?]
   (ptk/reify ::watch-source
     ptk/WatchEvent
     (watch [_ _ stream]
       (->> (rx/interval interval)
            (rx/filter (fn [_] (in-sight?)))
            (rx/map (fn [_] (fetch-branch-context)))
            (rx/take-until (rx/filter #(or (ptk/type? ::stop-watching-source %)
                                           (ptk/type? ::watch-source %))
                                      stream)))))))

(defn stop-watching-source
  []
  (ptk/data-event ::stop-watching-source))

(defn open-conflict-resolutions
  "Seed the store with the conflicts of `branch` with main, to resolve on
  the branch. The compare mode reacts to this event and takes the user to
  resolve them in the direction of an update from main
  (`app.main.data.workspace.compare/watch-events`): the choices are
  applied to the branch, never merged straight into main, and the branch
  then merges or applies clean.

  `conflicts` is the set an update from main just returned, when there is
  one. Those conflicts are authoritative while they are resolved: they
  are the very ones the command's own `resolved?` matches against, while
  the diff the compare mode fetches on its own may list a different set.
  Without them the conflicts of that diff are the ones resolved.

  `source-revn` is the source's revn when the command computed those
  conflicts. It is stored with them because the diff fetch can still be in
  flight when the user applies; see `conflict-source-revn`. `excluded` is
  the per-change selection the attempt was made with: applying the
  resolutions sends it again."
  [{:keys [branch conflicts source-revn excluded]}]
  (ptk/reify ::open-conflict-resolutions
    ptk/UpdateEvent
    (update [_ state]
      (assoc state :workspace-branch-conflicts
             {:branch-id (:id branch)
              :branch branch
              :conflicts (vec conflicts)
              :source-revn source-revn
              :excluded excluded}))))

(defn resolve-on-branch
  "Take the user to resolve the conflicts `branch` has with main, on the
  branch itself: the branch file opens first when another file is open.
  An apply that meets conflicts sends the user here, since it does not
  resolve conflicts itself. The changes of main left out in the
  comparison stay out."
  [branch]
  (open-conflict-resolutions {:branch branch
                              :excluded (get-left-out (:id branch) :source->branch)}))

(defn close-conflict-resolutions
  "Forget the conflict set of the last attempt: the user left it
  unresolved."
  []
  (ptk/reify ::close-conflict-resolutions
    ptk/UpdateEvent
    (update [_ state]
      (dissoc state :workspace-branch-conflicts))))

(defn- conflict-source-revn
  "The source's revn when the server computed the conflict set stored for
  `branch-id`, or nil when the stored set belongs to another branch.

  Resolving fetches the diff in its own direction, and that fetch
  replaces the loaded diff with a loading state until it answers. The user
  can resolve every conflict and apply inside that window, so the update
  falls back to this revn: resolutions never leave without the token that
  lets the server refuse them when the source has moved
  (`:file-modified`)."
  [state branch-id]
  (let [conflicts-st (:workspace-branch-conflicts state)]
    (when (= branch-id (:branch-id conflicts-st))
      (:source-revn conflicts-st))))

(defn update-branch-from-main
  "Bring the source's changes into the branch (the reverse of an apply).
  `branch` is the branch row. With conflicts and no `resolutions`, hands
  them over to be resolved (`open-conflict-resolutions`); with
  resolutions, applies them.

  Options (`opts`): `:resolutions` `{entity-id (:source|:branch)}` as
  below, and `:excluded`, the per-change selection (change keys,
  `app.common.files.branch-merge/change-key`) naming the source's changes
  the user deselected, which the branch keeps its own value for.

  The open file is saved first, and a save that fails sends nothing.
  While an update or an apply is in flight a second one is not sent. The
  branch file reloads when it is the open file; any other open file only
  refreshes the listing and the branch context.

  When the user resolves conflicts, or the compare mode shows this
  branch, and the current diff in state is this branch's
  `:source->branch` diff, its source revn is sent as
  `expected-source-revn` so the server refuses to apply what the user
  saw in a stale diff (`:file-modified`); in that case the diff is
  re-fetched and the user is asked to review it again, as an apply does.
  A diff left in state outside the comparison is not what the user is
  looking at, so its revn does not travel. Resolutions sent before that
  diff has loaded carry the revn of the conflict answer instead
  (`conflict-source-revn`)."
  ([branch] (update-branch-from-main branch nil))
  ([branch {:keys [resolutions excluded]}]
   (ptk/reify ::update-branch-from-main
     ptk/WatchEvent
     (watch [_ state _]
       (if (integration-running? state)
         (rx/empty)
         (let [branch-id   (:id branch)
               diff-st     (:workspace-branch-diff state)
               compared?   (= branch-id (get-in state [:workspace-compare :branch :id]))
               source-revn (or (when (and (or (seq resolutions) compared?)
                                          (= branch-id (:branch-id diff-st))
                                          (= :source->branch (:direction diff-st)))
                                 (get-in diff-st [:diff :meta :source-revn]))
                               (when (seq resolutions)
                                 (conflict-source-revn state branch-id)))
               on-branch?  (= (:current-file-id state) (:branch-file-id branch))]
           (rx/concat
            (rx/of (set-branch-integration branch-id :update)
                   ::dwp/force-persist
                   (ev/event {::ev/name "update-branch-from-main"}))
            (->> (dwp/wait-persisted-or-error)
                 (rx/mapcat
                  (fn [_]
                    (rp/cmd! :update-file-branch-from-source
                             (cond-> {:branch-id branch-id}
                               (seq resolutions)   (assoc :resolutions resolutions)
                               (seq excluded)      (assoc :excluded excluded)
                               (some? source-revn) (assoc :expected-source-revn source-revn)))))
                 (rx/mapcat
                  (fn [{:keys [status conflicts] :as answer}]
                    (case status
                      ;; the branch file just changed server-side: hard-reload
                      ;; it when it is open so the pulled changes are shown;
                      ;; any other open file did not change
                      :updated     (if on-branch?
                                     (rx/of (forget-left-out branch-id :source->branch)
                                            (forget-choices branch-id)
                                            (ntf/success (tr "workspace.branches.update.success"))
                                            (reload-file-window))
                                     (rx/of (forget-left-out branch-id :source->branch)
                                            (forget-choices branch-id)
                                            (ntf/success (tr "workspace.branches.update.success"))
                                            (fetch-branches)
                                            (fetch-branch-context)))
                      ;; the returned conflicts are authoritative: they are the very
                      ;; ones the command computes `resolved?` against, and the diff
                      ;; fetched to compare is computed in another id space, which
                      ;; can disagree with them
                      :conflicts   (rx/of (open-conflict-resolutions {:branch branch
                                                                      :conflicts conflicts
                                                                      :source-revn (:source-revn answer)
                                                                      :excluded excluded}))
                      :unsupported (rx/of (ntf/warn (tr "workspace.branches.update.unsupported")))
                      (rx/of (ntf/error (tr "workspace.branches.update.error"))))))
                 (rx/catch
                  (fn [cause]
                    (if (= :file-modified (refusal-code cause))
                      ;; main moved under our feet: reload the diff so the
                      ;; user resolves against the current state (no
                      ;; update-specific "main moved" key exists, so this
                      ;; reuses the apply's)
                      (rx/of (ntf/warn (tr "workspace.branches.merge.main-moved"))
                             (fetch-branch-diff branch-id :source->branch))
                      (rx/of (refusal-notification cause (tr "workspace.branches.update.error")))))))
            (rx/of (clear-branch-integration)))))))))

(defn set-conflict-resolutions
  "Store several conflict resolutions at once, `{entity-id resolution}`,
  over the ones already chosen. A resolution is `:source`, `:branch` or a
  per-attr `{attr side}` map.

  `by-hand` says what the user picked one by one to get there, by id: a
  side for a whole conflict, or the `{attr side}` of the properties
  picked. Deciding the rest at once goes around them. Both are kept for
  the branch until the update goes in."
  ([resolutions] (set-conflict-resolutions resolutions nil))
  ([resolutions by-hand]
   (ptk/reify ::set-conflict-resolutions
     ptk/UpdateEvent
     (update [_ state]
       (-> state
           (update-in [:workspace-branch-diff :resolutions] merge resolutions)
           (update-in [:workspace-branch-diff :by-hand] merge by-hand)))

     ptk/EffectEvent
     (effect [_ state _]
       (store-choices state (into #{} (keys resolutions)))))))

(defn branch-applied
  "The marker of a branch applied to main that stays open. The compare
  mode leaves on it (`app.main.data.workspace.compare/watch-events`): the
  changes it showed are in main now."
  [branch-id]
  (ptk/data-event ::branch-applied {:branch-id branch-id}))

(defn end-branch
  "End `branch` (a branch row or context map with `:id`) as its state
  decides (`end-file-branch`). With nothing left to apply its open tasks
  and the threads written outside a review move to main, and
  `notify-assignees` tells their assignees. Otherwise it is deleted with
  what main lacks, unless `applied-only` is set: then the server writes
  nothing, the branch stays open, and the user is told why. The server
  decides under its locks, so an edit saved after the user saw the
  confirmation turns the end into a delete, or keeps the branch with
  `applied-only`, and the toast says which way it went. The open file is
  saved first, and a save that fails ends nothing.

  Ending the open branch takes its file away: `land-on` is the file to
  open once it is gone. `then` is an event to run instead when the user
  stays where they are: after an end without `land-on`, after an end
  that kept the branch, and after a refusal."
  ([branch] (end-branch branch nil))
  ([branch {:keys [notify-assignees land-on then applied-only]}]
   (assert (uuid? (:id branch)) "expected a branch row with a valid `:id`")
   (ptk/reify ::end-branch
     ptk/WatchEvent
     (watch [_ _ _]
       (let [stay (if (some? then) (rx/of then) (rx/empty))]
         (rx/concat
          (rx/of ::dwp/force-persist)
          (->> (dwp/wait-persisted-or-error)
               (rx/mapcat
                (fn [_]
                  (rp/cmd! :end-file-branch
                           (cond-> {:branch-id (:id branch)}
                             (some? notify-assignees) (assoc :notify-assignees (boolean notify-assignees))
                             applied-only             (assoc :applied-only true)))))
               (rx/mapcat
                (fn [{:keys [status]}]
                  (if (= :kept status)
                    ;; the branch holds changes main lacks: it stays open,
                    ;; and so does the user on it
                    (rx/concat
                     (rx/of (ntf/warn (tr "workspace.branches.end.kept"))
                            (fetch-branches)
                            (fetch-branch-context))
                     stay)
                    (let [deleted? (= :deleted status)
                          content  (if deleted?
                                     (tr "workspace.branches.end.deleted")
                                     (tr "workspace.branches.end.ended"))]
                      (rx/concat
                       (rx/of (if deleted?
                                (ntf/warn content)
                                (ntf/success content))
                              (remember-ended (:branch-file-id branch)
                                              (or land-on (:source-file-id branch)))
                              (fetch-branches))
                       (if (uuid? land-on)
                         (rx/of (keep-toast land-on (if deleted? :warning :success) content)
                                (open-branch land-on))
                         stay))))))
               (rx/catch
                (fn [cause]
                  (rx/concat
                   (rx/of (refusal-notification cause (tr "workspace.branches.end.error")))
                   stay))))))))))

(defn- show-apply-result
  "After applying a branch to main, show the file the user is on as it
  now stands. Main got the changes, so it reloads when it is the open
  file. The branch reloads only when the apply had to change it
  (`branch-revn` moved past the revn it holds); otherwise it stays as it
  is, and only what describes it is refreshed: its context, its reviews
  (the apply closed the open one), the diff loaded for it (it still
  counts the changes that went in), the compare mode and a review the
  apply completed. Any other branch open (the apply ran from the list of
  branches) keeps its compare mode, its review preview, and its diff:
  only its context, now behind main, and the reviews are refreshed."
  [{:keys [source-file-id branch-file-id branch-id branch-revn]}]
  (ptk/reify ::show-apply-result
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id (:current-file-id state)
            revn    (:revn (dsh/lookup-file state file-id))]
        (cond
          (= file-id source-file-id)
          (rx/of (reload-file-window))

          (and (= file-id branch-file-id)
               (some? branch-revn)
               (not= branch-revn revn))
          (rx/of (reload-file-window))

          (not= file-id branch-file-id)
          (rx/of (fetch-branch-context)
                 (dwbr/fetch-branch-reviews))

          :else
          (rx/concat
           (rx/of (branch-applied branch-id)
                  (fetch-branch-context)
                  (dwbr/fetch-branch-reviews))
           (if (= branch-id (get-in state [:workspace-branch-diff :branch-id]))
             (rx/of (fetch-branch-diff branch-id))
             (rx/empty))
           (if (get-in state [:workspace-pr-preview :pr-id])
             (rx/of (dwbr/exit-branch-review-preview))
             (rx/empty))))))))

(defn apply-branch-to-main
  "Apply `branch` (a branch row/context map with at least `:id`) to main
  and keep the branch open: main gets its changes, and the branch sits on
  top of the new main with only what was left out as its own work.

  The branch must be up to date with main (the server refuses with
  `:branch-behind-source` otherwise), so there are no conflicts to resolve
  and no resolutions to send.

  Options:
   - `:comment` — what the user says about the apply, kept with its
     record and shown in the reviews dialog.
   - `:excluded` — the per-change selection (change keys,
     `app.common.files.branch-merge/change-key`) naming the changes the
     user deselected, which stay on the branch.

  When the current diff in state belongs to this branch, its source revn
  is sent as `expected-source-revn`; a refusal for a stale diff
  re-fetches it.

  The open file is saved first, so an apply launched from the list of
  branches while main is open carries main's edits too, and a save that
  fails sends nothing. While an update or an apply is in flight a second
  one is not sent.

  `on-success` gets the answer of an apply that went in, so the dialog
  that asked can offer what comes next. `on-error` gets the cause of
  every other outcome (a refusal, a failed save, or an answer that is
  not `:applied`, as an `ex-info` with its `:code`), after which a toast
  says why. With `end`, the branch ends right after the apply
  (`end-branch`) when nothing is left on it that main lacks; that takes
  the user from it to main when it is the open file. An end that keeps
  the branch or is refused leaves the user where they are, with the
  result of the apply shown. `notify`, true unless it is false, tells
  the assignees of the open tasks that go to main with the end."
  ([branch] (apply-branch-to-main branch nil))
  ([branch {:keys [comment excluded on-success on-error end notify]}]
   (assert (uuid? (:id branch)) "expected a branch row with a valid `:id`")
   (ptk/reify ::apply-branch-to-main
     ptk/WatchEvent
     (watch [_ state _]
       (if (integration-running? state)
         (rx/empty)
         (let [branch-id   (:id branch)
               diff-st     (:workspace-branch-diff state)
               source-revn (when (= branch-id (:branch-id diff-st))
                             (get-in diff-st [:diff :meta :source-revn]))
               fail        (fn [cause]
                             (when on-error
                               (on-error cause)))]
           (rx/concat
            (rx/of (set-branch-integration branch-id :apply)
                   ::dwp/force-persist
                   (ev/event {::ev/name "apply-branch-to-main"}))
            (->> (dwp/wait-persisted-or-error)
                 (rx/mapcat
                  (fn [_]
                    (rp/cmd! :apply-file-branch
                             (cond-> {:branch-id branch-id}
                               (seq excluded)             (assoc :excluded excluded)
                               (not (str/blank? comment)) (assoc :comment (str/trim comment))
                               (some? source-revn)        (assoc :expected-source-revn source-revn)))))
                 (rx/mapcat
                  (fn [{:keys [status source-file-id branch-revn]}]
                    (case status
                      :applied     (do
                                     (when on-success
                                       (on-success {:status status
                                                    :source-file-id source-file-id
                                                    :branch-revn branch-revn}))
                                     (let [result     (show-apply-result {:source-file-id source-file-id
                                                                          :branch-file-id (:branch-file-id branch)
                                                                          :branch-id branch-id
                                                                          :branch-revn branch-revn})
                                           on-branch? (= (:current-file-id state) (:branch-file-id branch))]
                                       ;; the apply's toast comes first: an end that
                                       ;; goes through or keeps the branch replaces it
                                       ;; with its own
                                       (rx/of (forget-left-out branch-id :branch->source)
                                              (ntf/success (tr "workspace.branches.apply.success"))
                                              (if end
                                                ;; who is on the branch lands on main once it
                                                ;; is gone; anyone else, and anyone the end
                                                ;; leaves on the branch, sees the apply's result
                                                (end-branch branch {:applied-only true
                                                                    :notify-assignees (if (some? notify)
                                                                                        (boolean notify)
                                                                                        true)
                                                                    :land-on (when on-branch? source-file-id)
                                                                    :then result})
                                                result))))
                      :unsupported (do
                                     (fail (ex-info "The apply is not supported" {:code :unsupported}))
                                     (rx/of (ntf/warn (tr "workspace.branches.merge.unsupported"))))
                      (do
                        (fail (ex-info "Unexpected apply answer" {:code :unexpected-answer :status status}))
                        (rx/of (ntf/error (tr "workspace.branches.apply.error")))))))
                 (rx/catch
                  (fn [cause]
                    (fail cause)
                    (if (= :file-modified (refusal-code cause))
                      (rx/of (ntf/warn (tr "workspace.branches.merge.main-moved"))
                             (fetch-branch-diff branch-id))
                      (rx/of (refusal-notification cause (tr "workspace.branches.apply.error")))))))
            (rx/of (clear-branch-integration)))))))))
