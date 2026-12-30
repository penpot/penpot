;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.tokens.export.modal
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.json :as json]
   [app.common.types.tokens-lib :as ctob]
   [app.main.data.event :as ev]
   [app.main.data.modal :as modal]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.components.code-block :refer [code-block*]]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.foundations.assets.icon :refer [icon*] :as i]
   [app.main.ui.ds.foundations.typography.text :refer [text*]]
   [app.main.ui.ds.layout.modal :refer [modal-content* modal-footer*]]
   [app.main.ui.ds.layout.tab-switcher :refer [tab-switcher*]]
   [app.util.dom :as dom]
   [app.util.i18n :refer [tr]]
   [app.util.webapi :as wapi]
   [app.util.zip :as zip]
   [rumext.v2 :as mf]))

(defn- single-file-json
  "The tokens of the file as one JSON file. Its active themes and sets are
  the ones activated in this file, not the ones stored in the library."
  [tokens-lib tokens-status]
  (when (and tokens-lib tokens-status)
    (some-> (ctob/export-dtcg-json tokens-lib tokens-status)
            (json/encode :key-fn identity :indent 2))))

(defn- multi-file-entries
  "The tokens of the file as one JSON file per set, plus the themes and
  the metadata, with the active themes and sets of `single-file-json`."
  [tokens-lib tokens-status]
  (when (and tokens-lib tokens-status)
    (ctob/export-dtcg-multi-file tokens-lib tokens-status)))

(defn download-tokens-zip! [multi-file-entries]
  (let [writer (-> (zip/blob-writer {:mtype "application/zip"})
                   (zip/writer))]
    (doseq [[path content] multi-file-entries]
      (zip/add writer path (json/encode content :key-fn identity :indent 2)))
    (-> (zip/close writer)
        (.then #(dom/trigger-download "tokens.zip" %)))))

(mf/defc export-preview*
  {::mf/private true}
  [{:keys [is-disabled children]}]
  [:div {:class (stl/css :export-preview)}
   (when-not is-disabled
     [:> text* {:as "span" :typography "body-medium" :class (stl/css :preview-label)}
      (tr "workspace.tokens.export.preview")])
   (if is-disabled
     [:div {:class (stl/css :disabled-message)}
      (tr "workspace.tokens.export.no-tokens-themes-sets")]
     children)])

(mf/defc single-file-tab*
  {::mf/private true}
  [{:keys [tokens-json]}]
  [:> export-preview* {:is-disabled (nil? tokens-json)}
   [:div {:class (stl/css :json-preview)}
    [:> code-block* {:code tokens-json
                     :type "json"
                     :class (stl/css :json-preview-code)}]]])

(mf/defc multi-file-tab*
  {::mf/private true}
  [{:keys [files]}]
  (let [is-disabled (or (empty? files)
                        (every? (fn [[_ v]] (empty? v)) files))]
    [:> export-preview* {:is-disabled is-disabled}
     [:div {:class (stl/css :preview-container)}
      [:ul {:class (stl/css :file-list)}
       (for [[path] files]
         [:li {:key path
               :class (stl/css :file-item)}
          [:div {:class (stl/css :file-icon)}
           [:> icon* {:icon-id i/document}]]
          [:div {:class (stl/css :file-name) :title path}
           path]])]]]))

(mf/defc export-modal-body*
  {::mf/private true}
  []
  (let [selected-tab*  (mf/use-state "single")
        selected-tab   (deref selected-tab*)
        single?        (= selected-tab "single")
        tokens-lib     (deref refs/tokens-lib)
        tokens-status  (deref refs/tokens-status)
        tokens-json    (when single?
                         (single-file-json tokens-lib tokens-status))
        files          (when-not single?
                         (multi-file-entries tokens-lib tokens-status))
        is-disabled    (if single?
                         (nil? tokens-json)
                         (or (empty? files)
                             (every? (fn [[_ v]] (empty? v)) files)))

        on-change-tab
        (mf/use-fn #(reset! selected-tab* %))

        on-export
        (mf/use-fn
         (mf/deps single? tokens-json files)
         (fn []
           (if single?
             (when tokens-json
               (st/emit! (ev/event {::ev/name "export-tokens" :type "single"}))
               (->> (wapi/create-blob (or tokens-json "{}") "application/json")
                    (dom/trigger-download "tokens.json")))
             (do
               (st/emit! (ev/event {::ev/name "export-tokens" :type "multiple"}))
               (download-tokens-zip! files)))))

        tabs
        (mf/with-memo []
          [{:label (tr "workspace.tokens.export.single-file")
            :id "single"}
           {:label (tr "workspace.tokens.export.multiple-files")
            :id "multiple"}])]

    [:*
     [:> modal-content* {:class (stl/css :modal-content)}
      [:> tab-switcher* {:tabs tabs
                         :selected selected-tab
                         :on-change on-change-tab}
       (if single?
         [:> single-file-tab* {:tokens-json tokens-json}]
         [:> multi-file-tab* {:files files}])]]

     [:> modal-footer* {}
      [:> button* {:variant "secondary"
                   :type "button"
                   :on-click modal/hide!}
       (tr "labels.cancel")]
      [:> button* {:variant "primary"
                   :type "button"
                   :disabled is-disabled
                   :on-click on-export}
       (tr "workspace.tokens.export")]]]))
