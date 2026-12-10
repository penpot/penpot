;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.logic.library-swap-test
  (:require
   [app.common.data :as d]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.validate :as cfv]
   [app.common.logic.library-swap :as cll]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as ths]
   [app.common.test-helpers.tokens :as tht]
   [app.common.types.component :as ctk]
   [app.common.types.text :as txt]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(defn- label
  [prefix name]
  (keyword (str prefix "-" name)))

(defn- setup-library
  "A library with a Button that contains an Icon, with all its labels prefixed."
  [prefix & {:keys [button-name background-name background-color heart?]
             :or {button-name "Button" background-name "background" background-color "#000000"}}]
  ;; {:<prefix>-icon-main} [:name Icon]        # [Component :<prefix>-icon]
  ;;     :<prefix>-glyph [:name glyph]
  ;;
  ;; {:<prefix>-button-main} [:name Button]    # [Component :<prefix>-button]
  ;;     :<prefix>-nested [:name Icon]         @--> [Component :<prefix>-icon]
  ;;         <no-label> [:name glyph]
  ;;     :<prefix>-background [:name background]
  ;;
  ;; With `heart?`, another icon:
  ;; {:<prefix>-heart-main} [:name Heart]      # [Component :<prefix>-heart]
  ;;     :<prefix>-heart-glyph [:name glyph]
  (let [l (partial label prefix)]
    (-> (thf/sample-file (l "library"))
        (tho/add-simple-component (l "icon") (l "icon-main") (l "glyph")
                                  :root-params {:name "Icon"}
                                  :child-params {:name "glyph"})
        (cond-> heart?
          (tho/add-simple-component (l "heart") (l "heart-main") (l "heart-glyph")
                                    :root-params {:name "Heart"}
                                    :child-params {:name "glyph"}))
        (tho/add-frame (l "button-main") :name button-name)
        (thc/instantiate-component (l "icon") (l "nested") :parent-label (l "button-main"))
        (ths/add-sample-shape (l "background") :type :rect :name background-name
                              :fills [{:fill-color background-color :fill-opacity 1}]
                              :parent-label (l "button-main"))
        (thc/make-component (l "button") (l "button-main")))))

(defn- setup-file
  "A file with a copy of the Button and another of the Icon."
  [library]
  (-> (thf/sample-file :file)
      (thc/instantiate-component :old-button :copy-button :library library)
      (thc/instantiate-component :old-icon :copy-icon :library library)))

(defn- by-id
  [file]
  {(:id file) file})

(defn- replacements
  "The safe replacements of `items`, those ticked at first."
  [items]
  (into {} (comp (filter cll/safe-replacement?) (map (juxt :component-id :replacement))) items))

(defn- generate-swap
  "The changes that replace the library `source` by `target` in `file`. With
  `loaded?`, the old library is there."
  [file source target & {:keys [loaded? candidates]}]
  (let [candidates (or candidates [target])
        items      (cll/find-replacements file (by-id source) (:id source) candidates)
        file'      (cll/replace-library file (:id source) candidates (replacements items) nil
                                        (when loaded? source))]
    (cll/generate-changes (pcb/empty-changes)
                          file
                          (cll/repair file file' (into {} (map (juxt :id identity)) candidates)))))

(defn- swap
  [file source target & {:as options}]
  (thf/apply-changes file (generate-swap file source target options) :validate? false))

(defn- reasons
  [items]
  (into #{} (map (comp :reason :replacement)) items))

(t/deftest missing-libraries-are-listed
  (let [source (setup-library "old")
        file   (setup-file source)]
    (t/is (= [{:id (:id source) :name nil :copies 2 :components 2 :colors 0 :typographies 0}]
             (map #(dissoc % :shapes) (cll/get-missing-libraries file {}))))
    (t/is (= #{(thi/id :copy-button) (thi/id :copy-icon)}
             (into #{} (map :id) (:shapes (first (cll/get-missing-libraries file {}))))))))

(t/deftest linked-libraries-are-not-missing
  (let [source (setup-library "old")
        file   (setup-file source)]
    (t/is (= [] (cll/get-missing-libraries file (by-id source))))))

(t/deftest same-component-is-found-by-id
  (let [source (setup-library "old")
        file   (setup-file source)
        items  (cll/find-replacements file {} (:id source) [source])]
    (t/is (= #{:id} (reasons items)))))

(t/deftest component-with-other-id-is-found-by-its-layers
  (let [source (setup-library "old")
        file   (-> (setup-file source)
                   (ths/update-shape :copy-button :component-id (thi/new-id! :unknown)))
        items  (cll/find-replacements file {} (:id source) [source])
        item   (first (filter #(= (thi/id :unknown) (:component-id %)) items))]
    (t/is (= :layers (get-in item [:replacement :reason])))
    (t/is (= (thi/id :old-button) (get-in item [:replacement :component-id])))))

(t/deftest component-of-unrelated-library-is-found-by-name
  (let [source (setup-library "old")
        target (setup-library "new")
        file   (setup-file source)
        items  (cll/find-replacements file {} (:id source) [target])]
    (t/is (= #{:name} (reasons items)))
    (t/is (= {(thi/id :old-button) (thi/id :new-button)
              (thi/id :old-icon)   (thi/id :new-icon)}
             (into {} (map (juxt :component-id (comp :component-id :replacement))) items)))))

(t/deftest renamed-component-is-suggested-by-structure
  (let [source (setup-library "old")
        target (setup-library "new" :button-name "Action")
        file   (setup-file source)
        item   (->> (cll/find-replacements file {} (:id source) [target])
                    (filter #(= (thi/id :old-button) (:component-id %)))
                    (first))]
    (t/is (= :structure (get-in item [:replacement :reason])))
    (t/is (= (thi/id :new-button) (get-in item [:replacement :component-id])))
    (t/is (not (cll/safe-replacement? item)))))

(t/deftest name-is-searched-in-the-libraries-in-order
  (let [source (setup-library "old")
        target (setup-library "new")
        other  (setup-library "other")
        file   (setup-file source)
        items  (cll/find-replacements file {} (:id source) [target other])]
    (t/is (= #{:name} (reasons items)))
    (t/is (= #{(:id target)} (into #{} (map (comp :library-id :replacement)) items)))))

(t/deftest unknown-component-has-no-replacement
  (let [source (setup-library "old")
        target (-> (thf/sample-file :other)
                   (tho/add-component-with-many-children :menu :menu-main [:a :b :c :d :e :f :g]
                                                         :root-params {:name "Menu"}))
        file   (setup-file source)
        items  (cll/find-replacements file {} (:id source) [target])]
    (t/is (= #{nil} (reasons items)))))

(t/deftest swap-links-the-copies-to-the-new-library
  (let [source (setup-library "old")
        target (setup-library "new")
        file   (swap (setup-file source) source target)
        page   (thf/current-page file)
        button (ths/get-shape file :copy-button)
        shapes (map #(get-in page [:objects %]) (:shapes button))]
    (t/is (= (thi/id :new-button) (:component-id button)))
    (t/is (= (:id target) (:component-file button)))
    (t/is (= (thi/id :new-button-main) (:shape-ref button)))
    (t/is (= #{(thi/id :new-nested) (thi/id :new-background)} (into #{} (map :shape-ref) shapes)))
    (t/is (= #{(thi/id :new-icon)} (into #{} (keep :component-id) shapes)))
    (t/is (= [] (cll/get-missing-libraries file (by-id target))))))

(t/deftest swap-gives-a-valid-file
  (let [source (setup-library "old")
        target (setup-library "new")
        file   (swap (setup-file source) source target)]
    (t/is (empty? (cfv/validate-file file (by-id target))))))

(t/deftest swap-gives-a-valid-file-when-a-layer-was-renamed
  (let [source (setup-library "old")
        target (setup-library "new" :background-name "surface")
        file   (swap (setup-file source) source target)]
    (t/is (= (thi/id :new-button) (:component-id (ths/get-shape file :copy-button))))
    (t/is (empty? (cfv/validate-file file (by-id target))))))

(t/deftest swap-keeps-the-look-and-overrides-of-the-copies
  (let [source (setup-library "old")
        target (setup-library "new")
        file   (-> (setup-file source)
                   (ths/update-shape :copy-button :opacity 0.5)
                   (ths/update-shape :copy-button :touched #{:layer-effects-group}))
        button (ths/get-shape (swap file source target) :copy-button)]
    (t/is (= 0.5 (:opacity button)))
    (t/is (= #{:layer-effects-group} (:touched button)))))

(t/deftest swap-can-be-undone
  (let [source  (setup-library "old")
        target  (setup-library "new")
        file    (setup-file source)
        changes (generate-swap file source target)
        file'   (-> file
                    (thf/apply-changes changes :validate? false)
                    (thf/apply-changes {:redo-changes (vec (:undo-changes changes))} :validate? false))]
    (t/is (= (:objects (thf/current-page file))
             (:objects (thf/current-page file'))))))

(t/deftest swap-leaves-the-components-without-replacement
  (let [source (setup-library "old")
        target (setup-library "new")
        file   (setup-file source)
        items  (->> (cll/find-replacements file {} (:id source) [target])
                    (filter #(= (thi/id :old-icon) (:component-id %))))
        file'  (cll/replace-library file (:id source) [target] (replacements items))]
    (t/is (= (thi/id :old-button) (:component-id (ths/get-shape file' :copy-button))))
    (t/is (= (thi/id :new-icon) (:component-id (ths/get-shape file' :copy-icon))))))

(defn- detach-all
  "Remove the links of all the shapes of the page, as if detached."
  [file]
  (reduce (fn [file id]
            (update-in file [:data :pages-index (thf/current-page-id file) :objects id]
                       dissoc :component-id :component-file :component-root :shape-ref :touched))
          file
          (keys (:objects (thf/current-page file)))))

(defn- attach-all
  [file library]
  (cll/attach-copies file [library] (cll/find-detached-copies file [library])))

(t/deftest detached-copies-are-found
  (let [library (setup-library "old")
        file    (detach-all (setup-file library))
        items   (cll/find-detached-copies file [library])]
    (t/is (= #{[(thi/id :copy-button) (thi/id :old-button)]
               [(thi/id :copy-icon) (thi/id :old-icon)]}
             (into #{} (map (juxt :shape-id (comp :component-id :replacement))) items)))))

(t/deftest copies-are-not-suggested-as-detached
  (let [library (setup-library "old")]
    (t/is (= [] (cll/find-detached-copies (setup-file library) [library])))))

(t/deftest detached-copies-are-attached
  (let [library (setup-library "old")
        file    (attach-all (detach-all (setup-file library)) library)
        button  (ths/get-shape file :copy-button)]
    (t/is (= (thi/id :old-button) (:component-id button)))
    (t/is (= (thi/id :old-button-main) (:shape-ref button)))
    (t/is (true? (:component-root button)))
    (t/is (empty? (:touched button)))
    (t/is (empty? (cfv/validate-file file (by-id library))))))

(t/deftest differences-of-attached-copies-are-overrides
  (let [library (setup-library "old")
        file    (-> (detach-all (setup-file library))
                    (ths/update-shape :copy-button :opacity 0.5)
                    (attach-all library))
        button  (ths/get-shape file :copy-button)]
    (t/is (= 0.5 (:opacity button)))
    (t/is (= #{:layer-effects-group} (:touched button)))))

(defn- copy-child
  "The child of the copy `copy-label` that refers to the shape `ref-label`."
  [file copy-label ref-label]
  (let [page (thf/current-page file)]
    (->> (:shapes (ths/get-shape file copy-label))
         (map #(get-in page [:objects %]))
         (filter #(= (thi/id ref-label) (:shape-ref %)))
         (first))))

(defn- swap-and-sync
  "Swap, then sync the replaced copies with their new components."
  [file source target & {:as options}]
  (let [items     (cll/find-replacements file (by-id source) (:id source) [target])
        copies    (cll/replaced-copies file
                                       (cll/replace-library file (:id source) [target] (replacements items))
                                       (:id source))
        file'     (swap file source target options)
        libraries (merge (by-id target) (by-id file'))]
    (thf/apply-changes file'
                       (cll/generate-sync-changes (pcb/empty-changes) file' libraries copies)
                       :validate? false)))

(t/deftest replaced-copies-are-the-top-copies
  (let [source (setup-library "old")
        target (setup-library "new")
        file   (setup-file source)
        items  (cll/find-replacements file (by-id source) (:id source) [target])
        file'  (cll/replace-library file (:id source) [target] (replacements items))]
    (t/is (= #{(thi/id :copy-button) (thi/id :copy-icon)}
             (into #{} (map :id) (cll/replaced-copies file file' (:id source)))))))

(t/deftest sync-after-swap-gives-the-new-look
  (let [source (setup-library "old")
        target (setup-library "new" :background-color "#FF0000")
        file   (swap-and-sync (setup-file source) source target)]
    (t/is (= "#FF0000" (-> (copy-child file :copy-button :new-background) :fills first :fill-color)))))

(t/deftest sync-after-swap-keeps-the-overrides
  (let [source     (setup-library "old")
        target     (setup-library "new" :background-color "#FF0000")
        file       (setup-file source)
        background (copy-child file :copy-button :old-background)
        file       (-> file
                       (ths/update-shape-by-id (:id background) :fills [{:fill-color "#0000FF" :fill-opacity 1}])
                       (ths/update-shape-by-id (:id background) :touched #{:fill-group}))
        file       (swap-and-sync file source target)]
    (t/is (= "#0000FF" (-> (copy-child file :copy-button :new-background) :fills first :fill-color)))))

(t/deftest sync-after-swap-keeps-the-overrides-of-a-renamed-layer
  (let [source     (setup-library "old")
        target     (setup-library "new" :background-name "surface" :background-color "#FF0000")
        file       (setup-file source)
        background (copy-child file :copy-button :old-background)
        file       (-> file
                       (ths/update-shape-by-id (:id background) :fills [{:fill-color "#0000FF" :fill-opacity 1}])
                       (ths/update-shape-by-id (:id background) :touched #{:fill-group}))
        file       (swap-and-sync file source target)
        background' (copy-child file :copy-button :new-background)]
    ;; The same layer, not a new one
    (t/is (= (:id background) (:id background')))
    (t/is (= "#0000FF" (-> background' :fills first :fill-color)))))

(defn- setup-swapped-file
  "A file with a copy of the Button whose Icon was swapped for the Heart."
  [library]
  (let [file   (thc/instantiate-component (thf/sample-file :file) :old-button :copy-button :library library)
        nested (copy-child file :copy-button :old-nested)
        file   (thc/instantiate-component file :old-heart :copy-heart :library library :parent-label :copy-button)
        heart  (thi/id :copy-heart)]
    (update-in file [:data :pages-index (thf/current-page-id file) :objects]
               (fn [objects]
                 (-> (apply dissoc objects (:id nested) (:shapes nested))
                     (update heart ctk/set-swap-slot (thi/id :old-nested))
                     (update-in [(thi/id :copy-button) :shapes]
                                (fn [shapes]
                                  (into []
                                        (comp (remove #{heart})
                                              (map #(if (= % (:id nested)) heart %)))
                                        shapes))))))))

(defn- heart-of
  "The child of the copy of the Button that is a copy of `heart-label`."
  [file heart-label]
  (let [page (thf/current-page file)]
    (->> (:shapes (ths/get-shape file :copy-button))
         (map #(get-in page [:objects %]))
         (filter #(= (thi/id heart-label) (:component-id %)))
         (first))))

(t/deftest swap-keeps-the-swapped-copies
  (doseq [loaded? [true false]]
    (let [source (setup-library "old" :heart? true)
          target (setup-library "new" :heart? true)
          file   (swap-and-sync (setup-swapped-file source) source target :loaded? loaded?)
          heart  (heart-of file :new-heart)]
      (t/is (some? heart))
      (t/is (= (thi/id :new-nested) (ctk/get-swap-slot heart)))
      (t/is (nil? (heart-of file :new-icon)))
      (t/is (= 2 (count (:shapes (ths/get-shape file :copy-button))))))))

(t/deftest swap-keeps-the-swapped-copies-without-replacement
  (let [source (setup-library "old" :heart? true)
        target (setup-library "new")
        file   (swap-and-sync (setup-swapped-file source) source target)
        heart  (heart-of file :old-heart)]
    (t/is (some? heart))
    (t/is (= (thi/id :new-nested) (ctk/get-swap-slot heart)))
    (t/is (nil? (heart-of file :new-icon)))))

(t/deftest copies-in-copies-not-replaced-stay
  (let [source (setup-library "old")
        target (setup-library "new")
        file   (setup-file source)
        items  (->> (cll/find-replacements file (by-id source) (:id source) [target])
                    (filter #(= (thi/id :old-icon) (:component-id %))))
        file'  (cll/replace-library file (:id source) [target] (replacements items))]
    (t/is (= (thi/id :old-icon) (:component-id (copy-child file' :copy-button :old-nested))))
    (t/is (= (thi/id :new-icon) (:component-id (ths/get-shape file' :copy-icon))))))

(t/deftest uses-library-until-all-is-replaced
  (let [source (setup-library "old")
        target (setup-library "new")
        file   (setup-file source)
        items  (cll/find-replacements file (by-id source) (:id source) [target])
        icon   (filter #(= (thi/id :old-icon) (:component-id %)) items)]
    (t/is (cll/uses-library? file (:id source)))
    (t/is (cll/uses-library? (cll/replace-library file (:id source) [target] (replacements icon))
                             (:id source)))
    (t/is (not (cll/uses-library? (cll/replace-library file (:id source) [target] (replacements items))
                                  (:id source))))))

;; --- Colors and typographies

(defn- setup-styles-library
  "A library with a color and a typography, with their labels prefixed."
  [prefix & {:keys [color-name color typography-name font-size]
             :or {color-name "Primary" color "#111111" typography-name "Title" font-size "24"}}]
  (let [l (partial label prefix)]
    (-> (thf/sample-file (l "library"))
        (ths/add-sample-library-color (l "color") :name color-name :color color)
        (ths/add-sample-typography (l "typography") :name typography-name :font-size font-size))))

(defn- text-content
  [typography-id library-id]
  {:type "root"
   :children [{:type "paragraph-set"
               :children [{:type "paragraph"
                           :children [{:text "Hello"
                                       :typography-ref-id typography-id
                                       :typography-ref-file library-id
                                       :font-id "sourcesanspro"
                                       :font-family "sourcesanspro"
                                       :font-variant-id "regular"
                                       :font-size "24"
                                       :font-weight "400"
                                       :font-style "normal"
                                       :line-height "1.2"
                                       :letter-spacing "0"
                                       :text-transform "none"
                                       :fills [{:fill-color "#000000" :fill-opacity 1}]}]}]}]})

(defn- setup-styles-file
  "A file with a rectangle of the color and a text of the typography of the
  library of `prefix`."
  [prefix]
  (let [library-id (thi/id (label prefix "library"))]
    (-> (thf/sample-file :file)
        (ths/add-sample-shape :rect :fills [{:fill-color "#111111"
                                             :fill-opacity 1
                                             :fill-color-ref-id (thi/id (label prefix "color"))
                                             :fill-color-ref-file library-id}])
        (ths/add-sample-shape :text :type :text :content (text-content (thi/id (label prefix "typography"))
                                                                       library-id)))))

(defn- text-node
  [file]
  (->> (:content (ths/get-shape file :text))
       (txt/node-seq)
       (some #(when (some? (:text %)) %))))

(defn- asset-replacements
  [items]
  (into {} (map (juxt :id :replacement)) items))

(t/deftest assets-found-by-name
  (let [source (setup-styles-library "old")
        target (setup-styles-library "new" :color "#222222" :font-size "32")
        file   (setup-styles-file "old")
        found  (cll/find-asset-replacements file (by-id source) (:id source) [target])]
    (t/is (= [:name] (map (comp :reason :replacement) (:colors found))))
    (t/is (= [:name] (map (comp :reason :replacement) (:typographies found))))
    (t/is (= [1] (map :uses (:colors found))))))

(t/deftest assets-of-a-missing-library-found-by-value
  (let [source (setup-styles-library "old")
        target (setup-styles-library "new" :color-name "Blue" :typography-name "Heading")
        file   (setup-styles-file "old")
        found  (cll/find-asset-replacements file {} (:id source) [target])]
    (t/is (= [:value] (map (comp :reason :replacement) (:colors found))))
    (t/is (= [:value] (map (comp :reason :replacement) (:typographies found))))
    (t/is (= [nil] (map :name (:colors found))))))

(t/deftest replaced-assets-take-the-new-look
  (let [source (setup-styles-library "old")
        target (setup-styles-library "new" :color "#222222" :font-size "32")
        file   (setup-styles-file "old")
        found  (cll/find-asset-replacements file (by-id source) (:id source) [target])
        file'  (cll/replace-library file (:id source) [target] {}
                                    {:colors (asset-replacements (:colors found))
                                     :typographies (asset-replacements (:typographies found))})
        fill   (-> (ths/get-shape file' :rect) :fills first)
        node   (text-node file')]
    (t/is (= "#222222" (:fill-color fill)))
    (t/is (= (thi/id :new-color) (:fill-color-ref-id fill)))
    (t/is (= (:id target) (:fill-color-ref-file fill)))
    (t/is (= "32" (:font-size node)))
    (t/is (= (thi/id :new-typography) (:typography-ref-id node)))
    (t/is (= (:id target) (:typography-ref-file node)))
    (t/is (not (cll/uses-library? file' (:id source))))))

(t/deftest unticked-assets-stay
  (let [source (setup-styles-library "old")
        target (setup-styles-library "new" :color "#222222")
        file   (setup-styles-file "old")
        file'  (cll/replace-library file (:id source) [target] {} {:colors {} :typographies {}})]
    (t/is (= "#111111" (-> (ths/get-shape file' :rect) :fills first :fill-color)))
    (t/is (cll/uses-library? file' (:id source)))))

(t/deftest missing-libraries-count-colors-and-typographies
  (let [source  (setup-styles-library "old")
        file    (setup-styles-file "old")
        missing (cll/get-missing-libraries file {})]
    (t/is (= [{:id (:id source) :copies 0 :colors 1 :typographies 1}]
             (map #(select-keys % [:id :copies :colors :typographies]) missing)))
    (t/is (= 2 (count (:shapes (first missing)))))))

(t/deftest tokens-source-is-a-use-of-the-library
  (let [file (-> (thf/sample-file :file)
                 (assoc-in [:data :tokens-source] (thi/new-id! :tokens-library)))]
    (t/is (cll/uses-library? file (thi/id :tokens-library)))
    (t/is (= [{:id (thi/id :tokens-library) :tokens? true}]
             (map #(select-keys % [:id :tokens?]) (cll/get-missing-libraries file {}))))))

;; Colors and typographies that lost their library

(defn- setup-detached-file
  "A file with a rectangle and a text that have the values of the color and
  the typography of a library, without coming from it."
  []
  (-> (thf/sample-file :file)
      (ths/add-sample-shape :rect :fills [{:fill-color "#111111" :fill-opacity 1}])
      (ths/add-sample-shape :text :type :text :content (text-content nil nil))))

(defn- attached-assets
  [found]
  (update-vals found #(into {} (map (juxt :key :replacement)) %)))

(t/deftest detached-assets-found-by-value
  (let [library (setup-styles-library "lib")
        found   (cll/find-detached-assets (setup-detached-file) [library])]
    (t/is (= [(thi/id :lib-color)] (map (comp :id :replacement) (:colors found))))
    (t/is (= [(thi/id :lib-typography)] (map (comp :id :replacement) (:typographies found))))
    (t/is (= [1] (map :uses (:colors found))))
    (t/is (= [false] (map :ambiguous? (:colors found))))))

(t/deftest detached-assets-need-the-same-value
  (let [library (setup-styles-library "lib" :color "#222222" :font-size "32")
        found   (cll/find-detached-assets (setup-detached-file) [library])]
    (t/is (= {:colors [] :typographies []} found))))

(t/deftest detached-assets-with-several-matches-are-ambiguous
  (let [first-library  (setup-styles-library "first")
        second-library (setup-styles-library "second")
        found          (cll/find-detached-assets (setup-detached-file) [first-library second-library])]
    (t/is (= [true] (map :ambiguous? (:colors found))))
    (t/is (= [(:id first-library)] (map (comp :library-id :replacement) (:colors found))))))

(t/deftest attached-assets-keep-their-look
  (let [library (setup-styles-library "lib")
        file    (setup-detached-file)
        file'   (cll/attach-assets file (attached-assets (cll/find-detached-assets file [library])))
        fill    (-> (ths/get-shape file' :rect) :fills first)
        node    (text-node file')]
    (t/is (= "#111111" (:fill-color fill)))
    (t/is (= (thi/id :lib-color) (:fill-color-ref-id fill)))
    (t/is (= (:id library) (:fill-color-ref-file fill)))
    (t/is (= "24" (:font-size node)))
    (t/is (= (thi/id :lib-typography) (:typography-ref-id node)))
    (t/is (cll/uses-library? file' (:id library)))))

;; Tokens

(defn- tokens-library
  "A library of color tokens, with a theme for each set of `sets`, a vector of
  set names and their tokens. The theme of the first set is active."
  [label sets]
  (let [ids (mapv (fn [[set-name]] [(thi/new-id! (keyword (str label "-" set-name "-set")))
                                    (thi/new-id! (keyword (str label "-" set-name "-theme")))])
                  sets)
        lib (reduce (fn [lib [[set-name tokens] [set-id theme-id]]]
                      (-> (reduce (fn [lib [name value]]
                                    (ctob/add-token lib set-id (ctob/make-token {:name name :value value :type :color})))
                                  (ctob/add-set lib (ctob/make-token-set :id set-id :name set-name))
                                  tokens)
                          (ctob/add-theme (ctob/make-token-theme :id theme-id :name set-name :group "" :sets #{set-name}))))
                    (ctob/make-tokens-lib)
                    (map vector sets ids))
        [set-id theme-id] (first ids)]
    {:lib lib
     :status (ctos/make-tokens-status :active-theme-ids #{theme-id} :active-set-ids #{set-id})}))

(defn- resolve-raw
  "Resolves tokens to their raw values, the later sets first."
  [entries]
  (reduce (fn [result [_ tokens]]
            (merge result (update-vals tokens #(assoc % :resolved-value (:value %)))))
          {}
          entries))

(defn- setup-tokens-file
  []
  (-> (thf/sample-file :file)
      (ths/add-sample-shape :primary :fills [{:fill-color "#000091" :fill-opacity 1}])
      (ths/add-sample-shape :secondary :fills [{:fill-color "#e1000f" :fill-opacity 1}])
      (ths/add-sample-shape :other :fills [{:fill-color "#00ff00" :fill-opacity 1}])
      (tht/apply-token-to-shape :primary "color.primary" #{:fill} #{:fill} "#000091")
      (tht/apply-token-to-shape :secondary "color.secondary" #{:fill} #{:fill} "#e1000f")
      (tht/apply-token-to-shape :other "color.other" #{:fill} #{:fill} "#00ff00")))

(defn- token-matches
  [found]
  (into {} (map (juxt :name (comp #(when % [(:name %) (:reason %)]) :replacement))) found))

(t/deftest tokens-found-by-name-then-by-value
  (let [source (tokens-library "old" [["light" [["color.primary" "#000091"] ["color.secondary" "#e1000f"] ["color.other" "#00ff00"]]]])
        target (tokens-library "new" [["light" [["color.primary" "#1212ff"] ["color.accent" "#e1000f"]]]])
        found  (cll/find-token-replacements (setup-tokens-file) source target resolve-raw)]
    (t/is (= {"color.primary" ["color.primary" :name]
              "color.secondary" ["color.accent" :value]
              "color.other" nil}
             (token-matches found)))
    (t/is (= "color.other" (:name (first found))))
    (t/is (= "#000091" (:value (d/seek #(= "color.primary" (:name %)) found))))
    (t/is (= [false] (keep (comp :ambiguous? :replacement) found)))))

(t/deftest tokens-with-another-value-in-a-theme-are-ambiguous
  (let [source (tokens-library "old" [["light" [["color.secondary" "#e1000f"]]]
                                      ["dark" [["color.secondary" "#ff5655"]]]])
        target (tokens-library "new" [["light" [["color.accent" "#e1000f"]]]
                                      ["dark" [["color.accent" "#ffffff"]]]])
        found  (cll/find-token-replacements (setup-tokens-file) source target resolve-raw)]
    (t/is (= ["color.accent" :value] (get (token-matches found) "color.secondary")))
    (t/is (= [true] (keep (comp :ambiguous? :replacement) found)))))

(t/deftest tokens-of-a-missing-library-found-by-name-only
  (let [target (tokens-library "new" [["light" [["color.primary" "#1212ff"] ["color.accent" "#e1000f"]]]])
        found  (cll/find-token-replacements (setup-tokens-file) nil target resolve-raw)]
    (t/is (= #{"color.primary"} (into #{} (comp (filter :replacement) (map :name)) found)))))

(t/deftest replaced-tokens-are-renamed-or-removed
  (let [file' (cll/replace-tokens (setup-tokens-file) {"color.primary" "color.primary"
                                                       "color.secondary" "color.accent"})]
    (t/is (= {:fill "color.primary"} (:applied-tokens (ths/get-shape file' :primary))))
    (t/is (= {:fill "color.accent"} (:applied-tokens (ths/get-shape file' :secondary))))
    (t/is (= {} (:applied-tokens (ths/get-shape file' :other))))
    (t/is (= "#00ff00" (-> (ths/get-shape file' :other) :fills first :fill-color)))))
