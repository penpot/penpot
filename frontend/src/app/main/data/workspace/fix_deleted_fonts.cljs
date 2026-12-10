;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.fix-deleted-fonts
  "The texts of a file can use fonts that are not available. This happens
  when:

  - Exporting/importing files to different teams or penpot instances
  - Moving files from one team to another in the same instance
  - Custom fonts are explicitly deleted in the team area
  - A font provider is disabled, or a font leaves its catalog

  When the file opens, those fonts are relinked to the fonts of the team with
  the same family and variant, as the import does. For the others, the user
  adds them to the team, chooses a font to use instead, or keeps them
  missing."
  (:require
   [app.common.files.fonts :as cff]
   [app.common.files.helpers :as cfh]
   [app.main.data.changes :as dch]
   [app.main.data.fonts :as df]
   [app.main.data.helpers :as dsh]
   [app.main.data.modal :as modal]
   [app.main.fonts :as fonts]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

(defn- team-fonts
  "The custom fonts of the team: the only ones a missing font is relinked
  to, as on import."
  []
  (into {}
        (comp (filter #(= :custom (:backend %)))
              (map (fn [{:keys [id family variants]}]
                     [id {:family family :variants variants}])))
        (vals @fonts/fontsdb)))

(defn- known-font-fn
  "Any font that is not available is missing, whatever its provider."
  []
  (let [db @fonts/fontsdb]
    #(contains? db %)))

(defn- missing-fonts?
  [known-font? object]
  (some #(cff/missing-font? known-font? %) (cff/get-fonts object)))

(defn- text-shapes
  [known-font? container]
  (-> (select-keys container [:id])
      (assoc :objects (into {}
                            (filter (fn [[_ shape]]
                                      (and (cfh/text-shape? shape)
                                           (missing-fonts? known-font? shape))))
                            (:objects container)))))

(defn- fonts-data
  "The parts of `data` (a file data) that use missing fonts."
  [data known-font?]
  {:pages-index (update-vals (:pages-index data) (partial text-shapes known-font?))
   :components (update-vals (:components data) (partial text-shapes known-font?))
   :typographies (into {}
                       (filter #(missing-fonts? known-font? (val %)))
                       (:typographies data))})

(defn- container-changes
  [container-key old new]
  (for [[id shape] (:objects new)
        :when (not= (:content shape) (get-in old [:objects id :content]))]
    {:type :mod-obj
     :id id
     container-key (:id new)
     ;; the same font for the main and its copies: not an override
     :operations [{:type :set :attr :content :val (:content shape) :ignore-touched true}
                  {:type :set :attr :position-data :val nil :ignore-touched true}]}))

(defn- data-changes
  [old new]
  (vec (concat
        (mapcat (fn [[id page]]
                  (container-changes :page-id (get-in old [:pages-index id]) page))
                (:pages-index new))
        (mapcat (fn [[id component]]
                  (container-changes :component-id (get-in old [:components id]) component))
                (:components new))
        (for [[id typography] (:typographies new)
              :when (not= typography (get-in old [:typographies id]))]
          {:type :mod-typography :typography typography}))))

(defn- commit-fonts
  [origin changes & {:as options}]
  (dch/commit-changes
   (merge {:origin origin
           :redo-changes changes
           :undo-changes []
           :save-undo? false}
          options)))

(defn- show-modal
  "Show the missing fonts once no other modal is open, so it does not
  replace one."
  [state stream props]
  (let [show (modal/show :missing-fonts props)]
    (if (some? (::modal/modal state))
      (->> stream
           (rx/filter (ptk/type? ::modal/hide-modal))
           (rx/take 1)
           (rx/map (constantly show))
           (rx/take-until (rx/filter (ptk/type? :app.main.data.workspace/finalize-workspace) stream)))
      (rx/of show))))

(defn check-missing-fonts
  "Relink the missing fonts of the file by family, then ask the user about
  the others, unless they chose to keep them."
  [file-id]
  (ptk/reify ::check-missing-fonts
    ptk/WatchEvent
    (watch [it state stream]
      (when (get-in state [:permissions :can-edit])
        (let [known-font? (known-font-fn)
              data        (fonts-data (dsh/lookup-file-data state file-id) known-font?)
              fonts       (team-fonts)
              relinked    (cff/relink-fonts data fonts :known-font? known-font?)
              changes     (data-changes data relinked)
              dismissed   (df/dismissed-fonts file-id)
              missing     (->> (cff/get-missing-fonts relinked fonts :known-font? known-font?)
                               (remove #(contains? dismissed (:font-id %)))
                               (not-empty))]
          (rx/concat
           (if (seq changes)
             ;; as the relinking it replaces: on open, updating the renderer
             ;; while it loads the shapes races with it
             (rx/of (commit-fonts it changes :ignore-wasm? true))
             (rx/empty))
           (if missing
             (show-modal state stream {:fonts (vec missing) :file file-id})
             (rx/empty))))))))

(defn fix-missing-fonts
  "Apply the `replacements` the user chose for the missing fonts of the
  file, and relink those the user added to the team."
  [file-id replacements]
  (ptk/reify ::fix-missing-fonts
    ptk/WatchEvent
    (watch [it state _]
      (let [known-font? (known-font-fn)
            data        (fonts-data (dsh/lookup-file-data state file-id) known-font?)
            fixed       (-> data
                            (cff/replace-fonts replacements)
                            (cff/relink-fonts (team-fonts) :known-font? known-font?))
            changes     (data-changes data fixed)]
        (if (seq changes)
          (rx/of (commit-fonts it changes))
          (rx/empty))))))
