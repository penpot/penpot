;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.clipboard
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.features :as cfeat]
   [app.common.files.changes :as cfc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.files.repair :as cfr]
   [app.common.files.variant :as cfv]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes :as gsh]
   [app.common.geom.shapes.grid-layout :as gslg]
   [app.common.logging :as log]
   [app.common.logic.duplicate :as cld]
   [app.common.logic.shapes :as cls]
   [app.common.schema :as sm]
   [app.common.svg :as csvg]
   [app.common.transit :as t]
   [app.common.types.component :as ctk]
   [app.common.types.container :as ctn]
   [app.common.types.fills :as types.fills]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctst]
   [app.common.types.shape.layout :as ctl]
   [app.common.types.shape.text :as types.text]
   [app.common.types.text :as txt]
   [app.common.types.typography :as ctt]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.changes :as dch]
   [app.main.data.clipboard :as dclp]
   [app.main.data.event :as ev]
   [app.main.data.exports.assets :as de]
   [app.main.data.exports.wasm :as wasm.exports]
   [app.main.data.helpers :as dsh]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as dps]
   [app.main.data.workspace.media :as dwm]
   [app.main.data.workspace.path.clipboard :as path-cp]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.texts :as dwtxt]
   [app.main.data.workspace.undo :as dwu]
   [app.main.data.workspace.wasm-text :as dwwt]
   [app.main.errors]
   [app.main.features :as features]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.streams :as ms]
   [app.render-wasm.text-paste :as text-paste]
   [app.util.clipboard :as clipboard]
   [app.util.code-gen.markup-svg :as svg]
   [app.util.code-gen.markup-svg-wasm :as svg.wasm]
   [app.util.code-gen.style-css :as css]
   [app.util.globals :as ug]
   [app.util.http :as http]
   [app.util.i18n :as i18n :refer [tr]]
   [app.util.text.clipboard :as text-clipboard]
   [app.util.webapi :as wapi]
   [beicon.v2.core :as rx]
   [clojure.set :as set]
   [cognitect.transit :as transit]
   [cuerdas.core :as str]
   [potok.v2.core :as ptk]
   [promesa.core :as p]))

(defn advance-copies
  "When copying an instance that is nested inside another one, we need to
   advance the shape refs to one or more levels of remote mains."
  [file libraries page selected data]
  (update data :objects #(cld/advance-copied-objects file page libraries % selected)))

(defn- write-text
  "Write `text` to the clipboard. The stream emits only the error toast,
  when the write fails: the stream form of `dclp/copy-text`."
  [text]
  (->> (rx/from (clipboard/to-clipboard text))
       (rx/ignore)
       (rx/catch #(rx/of (dclp/copy-error %)))))

(defn copy-selected
  []
  (letfn [(sort-selected [state data]
            (let [selected (dsh/lookup-selected state)
                  objects  (dsh/lookup-page-objects state)

                  ;; Narrow the objects map so it contains only relevant data for
                  ;; selected and its parents
                  objects  (cfh/selected-subtree objects selected)
                  selected (->> (ctst/sort-z-index objects selected)
                                (reverse)
                                (into (d/ordered-set)))]

              (assoc data :selected selected)))

          (fetch-image [entry]
            (let [url (cf/resolve-file-media entry)]
              (->> (http/send! {:method :get
                                :uri url
                                :response-type :blob})
                   (rx/map :body)
                   (rx/mapcat wapi/read-file-as-data-url)
                   (rx/map #(assoc entry :data %)))))

          ;; Prepare the shape object. Mainly needed for image shapes
          ;; for retrieve the image data and convert it to the
          ;; data-url.
          (prepare-object [objects parent-frame-id obj]
            (let [obj     (maybe-translate obj objects parent-frame-id)
                  ;; Texts can have different fills for pieces of the text
                  imgdata (concat
                           (->> (or (:position-data obj) [obj])
                                (mapcat :fills)
                                (keep :fill-image))
                           (->> (:strokes obj)
                                (keep :stroke-image))
                           (when (cfh/image-shape? obj)
                             [(:metadata obj)])
                           (when (:fill-image obj)
                             [(:fill-image obj)]))]

              (if (seq imgdata)
                (->> (rx/from imgdata)
                     (rx/mapcat fetch-image)
                     (rx/reduce conj [])
                     (rx/map (fn [images]
                               (assoc obj ::images images))))
                (rx/of obj))))

          (collect-variants [state shape]
            (let [page-id (:current-page-id state)
                  data    (dsh/lookup-file-data state)
                  objects (-> (dsh/get-page data page-id)
                              (get :objects))]
              (cfv/collect-variant-properties data objects shape)))


          ;; Collects all the items together and split images into a
          ;; separated data structure for a more easy paste process.
          ;; Also collects the variant properties of the copied variants


          (collect-data [state result {:keys [id ::images] :as item}]
            (cond-> result
              :always
              (update :objects assoc id (dissoc item ::images))

              (some? images)
              (update :images into images)

              (or (ctk/is-variant-container? item)
                  (ctk/is-variant-main? item))
              (update :variant-properties merge (collect-variants state item))))

          (maybe-translate [shape objects parent-frame-id]
            (if (= parent-frame-id uuid/zero)
              shape
              (let [frame (get objects parent-frame-id)]
                (gsh/translate-to-frame shape frame))))

          (advance-copies-from-state [state selected data]
            (advance-copies (dsh/lookup-file state)
                            (:files state)
                            ;; FIXME
                            (dsh/lookup-page state)
                            selected
                            data))

          (on-copy-error [cause]
            (rx/of (dclp/copy-error cause)))]

    (ptk/reify ::copy-selected
      ptk/WatchEvent
      (watch [_ state _]
        (let [text (wapi/get-current-selected-text)]
          (if-not (str/empty? text)
            (write-text text)

            (let [objects  (dsh/lookup-page-objects state)
                  selected (->> (dsh/lookup-selected state)
                                (cfh/clean-loops objects))
                  features (-> (get state :features)
                               (set/difference cfeat/frontend-only-features))

                  file-id  (:current-file-id state)
                  frame-id (cfh/common-parent-frame objects selected)
                  file     (dsh/lookup-file state file-id)
                  version  (get file :version)

                  geometry (dwtxt/copied-text-geometry state objects selected)

                  initial  (cond-> {:type :copied-shapes
                                    :features features
                                    :version version
                                    :file-id file-id
                                    :team-id (:current-team-id state)
                                    :selected selected
                                    :objects {}
                                    :images #{}}
                             (some? geometry)
                             (assoc :text-geometry geometry))

                  shapes   (->> (cfh/selected-with-children objects selected)
                                (keep (d/getf objects)))]

              ;; The clipboard API doesn't handle well asynchronous calls because it expects to use
              ;; the clipboard in an user interaction. If you do an async call the callback is outside
              ;; the thread of the UI and so Safari blocks the copying event.
              ;; We use the API `ClipboardItem` that allows promises to be passed and so the event
              ;; will wait for the promise to resolve and everything should work as expected.
              ;; This only works in the current versions of the browsers.
              (if (some? (unchecked-get ug/global "ClipboardItem"))
                (let [resolve-data-promise
                      (p/create
                       (fn [resolve reject]
                         (->> (rx/from shapes)
                              (rx/merge-map (partial prepare-object objects frame-id))
                              (rx/reduce (partial collect-data state) initial)
                              (rx/map (partial sort-selected state))
                              (rx/map (partial advance-copies-from-state state selected))
                              (rx/map #(t/encode-str % {:type :json-verbose}))
                              (rx/map #(wapi/create-blob % "text/plain"))
                              (rx/subs! resolve reject))))]
                  (->> (rx/from (clipboard/to-clipboard-promise "text/plain" resolve-data-promise))
                       (rx/ignore)
                       (rx/catch on-copy-error)))

                ;; FIXME: this is to support Firefox versions below 116 that don't support
                ;; `ClipboardItem` after the version 116 is less common we could remove this.
                ;; https://caniuse.com/?search=ClipboardItem
                (->> (rx/from shapes)
                     (rx/merge-map (partial prepare-object objects frame-id))
                     (rx/reduce (partial collect-data state) initial)
                     (rx/map (partial sort-selected state))
                     (rx/map (partial advance-copies-from-state state selected))
                     (rx/map #(t/encode-str % {:type :json-verbose}))
                     (rx/mapcat clipboard/to-clipboard)
                     (rx/ignore)
                     (rx/catch on-copy-error))))))))))

(defn remember-cut
  "Record the selected shapes as cut, with the undo group of their delete,
  so that their paste can join it (see `cut-undo-group`)."
  [undo-group]
  (ptk/reify ::remember-cut
    ptk/UpdateEvent
    (update [_ state]
      (let [objects (dsh/lookup-page-objects state)]
        (assoc state ::cut {:undo-group undo-group
                            :file-id (:current-file-id state)
                            :ids (set (cfh/clean-loops objects (dsh/lookup-selected state)))})))))

(defn- cut-undo-group
  "The undo group of the cut that `pdata` pastes, while that cut is still the
  last step of the undo history."
  [state pdata]
  (let [{:keys [undo-group file-id ids]} (get state ::cut)
        {:keys [items index]} (:workspace-undo state)
        last-step (get items (or index (dec (count items))))]
    (when (and (some? undo-group)
               (= file-id (:file-id pdata))
               (= ids (set (:selected pdata)))
               (= undo-group (:undo-group last-step)))
      undo-group)))

(declare ^:private paste-transit-shapes)
(declare ^:private paste-transit-props)
(declare ^:private paste-html-text)
(declare ^:private paste-text)
(declare ^:private paste-image)
(declare ^:private paste-svg-text)
(declare ^:private paste-prepared-shapes)

(defn- v3-html-paste?
  [state]
  (and (features/active-feature? state "text-editor-wasm/v1")
       (features/active-feature? state "text-editor-wasm/v1-html-paste")))

(defn- decode-clipboard-transit
  "Reads fills as plain vectors so paste can discard derived data and validate
  the remaining paints before encoding them for WASM."
  [text]
  (let [decode-fills (fn [value]
                       (if (array? value)
                         (vec value)
                         value))
        handlers     (assoc @t/read-handler-map "penpot/fills" decode-fills)]
    (transit/read (transit/reader :json {:handlers handlers}) text)))

(defn- clipboard-options
  [state]
  #js {:decodeTransit decode-clipboard-transit
       :allowHTMLPaste (v3-html-paste? state)})

(defn- html->text
  "The words of clipboard `html`: those of the text copied in Penpot it carries,
   else its visible text; nil when it has none."
  [html]
  (or (some-> (text-clipboard/html->payload html) :content txt/content->text)
      (some-> (text-clipboard/html->fragment html) text-paste/fragment->text)))

(defn- create-paste-from-blob
  "Paste handler for a clipboard blob. With `without-formatting`, text is pasted
   as a new text in the style new texts take."
  [in-viewport? {:keys [replace? without-formatting]}]
  (fn [blob]
    (let [type (.-type blob)]
      (cond
        (= type "image/svg+xml")
        (->> (rx/from (.text blob))
             (rx/map paste-svg-text))

        (some #(= type %) clipboard/image-types)
        (rx/of (paste-image blob))

        (and (= type "text/html") without-formatting)
        (->> (rx/from (.text blob))
             (rx/mapcat #(if-let [text (html->text %)]
                           (rx/of (paste-text text :without-formatting true))
                           (rx/empty))))

        (= type "text/html")
        (->> (rx/from (.text blob))
             (rx/map paste-html-text))

        (= type "application/transit+json")
        (->> (rx/from (.text blob))
             (rx/map decode-clipboard-transit)
             (rx/filter map?)
             (rx/map
              (fn [pdata]
                (-> pdata
                    (assoc :in-viewport in-viewport?)
                    (assoc :replace replace?))))
             (rx/mapcat
              (fn [pdata]
                (case (:type pdata)
                  :copied-props        (rx/of (paste-transit-props pdata))
                  :copied-shapes       (rx/of (paste-transit-shapes pdata))
                  :copied-path-content (rx/of (path-cp/paste-nodes-as-shape (:content pdata)))
                  (rx/empty)))))

        :else
        (->> (rx/from (.text blob))
             (rx/map #(paste-text % :without-formatting without-formatting)))))))

(defn- on-clipboard-permission-error
  [cause]
  (if-let [message (clipboard/error-message cause)]
    (rx/of (ntf/show {:content message
                      :type :toast
                      :level :warning
                      :timeout 5000}))
    (rx/throw cause)))

(defn- page-ready?
  "Check the page objects are loaded enough for paste operations: the
   root shape exists and carries its children list. Pastes arriving
   before that (e.g. right after opening the workspace) are ignored."
  [objects]
  (and (map? objects)
       (some? (get objects uuid/zero))
       (some? (:shapes (get objects uuid/zero)))))

(defn paste-from-clipboard
  "Paste from the Clipboard API. `replace?` swaps the selected shapes;
   `without-formatting` gives pasted text the new-text style (v3 editor only)."
  ([] (paste-from-clipboard nil))
  ([{:keys [replace? without-formatting]}]
   (ptk/reify ::paste-from-clipboard
     ptk/WatchEvent
     (watch [_ state _]
       (if (page-ready? (dsh/lookup-page-objects state))
         (->> (clipboard/from-navigator (clipboard-options state))
              (rx/mapcat (create-paste-from-blob
                          false
                          {:replace?           (boolean replace?)
                           :without-formatting (and (boolean without-formatting)
                                                    (features/active-feature? state "text-editor-wasm/v1"))}))
              (rx/take 1)
              (rx/catch on-clipboard-permission-error))
         (rx/empty))))))

(defn paste-from-event
  "Perform a `paste` operation from user emmited event."
  [event in-viewport?]
  (ptk/reify ::paste-from-event
    ptk/WatchEvent
    (watch [_ state _]
      (let [objects     (dsh/lookup-page-objects state)
            edit-id     (dm/get-in state [:workspace-local :edition])
            is-editing? (and edit-id (= :text (get-in objects [edit-id :type])))]

        ;; Some paste events can be fired while we're editing a text
        ;; we forbid that scenario so the default behaviour is executed.
        ;; Pastes arriving before the page is loaded are ignored as well.
        (if (or is-editing? (not (page-ready? objects)))
          (rx/empty)
          (->> (clipboard/from-synthetic-clipboard-event event (clipboard-options state))
               (rx/mapcat (create-paste-from-blob in-viewport? nil))))))))

(defn copy-selected-svg
  []
  (ptk/reify ::copy-selected-svg
    ptk/EffectEvent
    (effect [_ state _]
      (let [objects         (dsh/lookup-page-objects state)
            selected        (->> (dsh/lookup-selected state)
                                 (ctst/sort-z-index objects)
                                 (mapv (d/getf objects)))
            parent-frame-id (cfh/common-parent-frame objects selected)

            maybe-translate
            #(if (= parent-frame-id uuid/zero) %
                 (gsh/translate-to-frame % (get objects parent-frame-id)))

            shapes          (mapv maybe-translate selected)
            ;; With render-wasm active, never call classic SVG codegen.
            svg-formatted   (if (features/active-feature? state "render-wasm/v1")
                              (svg.wasm/get-formatted-svg-markup (mapv :id shapes))
                              (svg/generate-formatted-markup objects shapes))]
        (-> (clipboard/to-clipboard-multi
             {"image/svg+xml" svg-formatted
              "text/plain"    svg-formatted})
            (p/catch (fn [cause]
                       (js/console.error "clipboard error:" cause))))))))

(defn copy-selected-css
  []
  (ptk/reify ::copy-selected-css
    ptk/WatchEvent
    (watch [_ state _]
      (let [objects (dsh/lookup-page-objects state)
            selected (->> (dsh/lookup-selected state) (mapv (d/getf objects)))
            css (css/generate-style objects selected selected {:with-prelude? false})]
        (write-text css)))))

(defn copy-selected-css-nested
  []
  (ptk/reify ::copy-selected-css-nested
    ptk/WatchEvent
    (watch [_ state _]
      (let [objects (dsh/lookup-page-objects state)
            selected (->> (dsh/lookup-selected state)
                          (cfh/selected-with-children objects)
                          (mapv (d/getf objects)))
            css (css/generate-style objects selected selected {:with-prelude? false})]
        (write-text css)))))

(defn copy-selected-text
  []
  (ptk/reify ::copy-selected-text
    ptk/WatchEvent
    (watch [_ state _]
      (let [selected (dsh/lookup-selected state)
            objects  (dsh/lookup-page-objects state)

            text-shapes
            (->> (cfh/selected-with-children objects selected)
                 (keep (d/getf objects))
                 (filter cfh/text-shape?))

            selected (into (d/ordered-set) (map :id) text-shapes)

            ;; Narrow the objects map so it contains only relevant data for
            ;; selected and its parents
            objects  (cfh/selected-subtree objects selected)
            selected (->> (ctst/sort-z-index objects selected)
                          (into (d/ordered-set)))

            text
            (->> selected
                 (map
                  (fn [id]
                    (let [shape (get objects id)]
                      (-> shape :content txt/content->text))))
                 (str/join "\n"))]

        (write-text text)))))

(defn copy-selected-props
  []
  (ptk/reify ::copy-selected-props
    ptk/WatchEvent
    (watch [_ state _]
      (letfn [(fetch-image [entry]
                (let [url (cf/resolve-file-media entry)]
                  (->> (http/send! {:method :get
                                    :uri url
                                    :response-type :blob})
                       (rx/map :body)
                       (rx/mapcat wapi/read-file-as-data-url)
                       (rx/map #(assoc entry :data %)))))

              (resolve-images [data]
                (let [images
                      (concat
                       (->> data :props :fills (keep :fill-image))
                       (->> data :props :strokes (keep :stroke-image)))]

                  (if (seq images)
                    (->> (rx/from images)
                         (rx/mapcat fetch-image)
                         (rx/reduce conj #{})
                         (rx/map #(assoc data :images %)))
                    (rx/of data))))

              (on-copy-error [cause]
                (rx/of (dclp/copy-error cause)))]

        (let [selected (dsh/lookup-selected state)]
          (if (> (count selected) 1)
            ;; If multiple items are selected don't do anything
            (rx/empty)

            (let [selected (->> (dsh/lookup-selected state) first)
                  objects  (dsh/lookup-page-objects state)]
              (when-let [shape (get objects selected)]
                (let [props (cts/extract-props shape)
                      features (-> (get state :features)
                                   (set/difference cfeat/frontend-only-features))
                      version  (-> (dsh/lookup-file state)
                                   (get :version))

                      copy-data {:type :copied-props
                                 :features features
                                 :version version
                                 :props props
                                 :images #{}}]

                  ;; The clipboard API doesn't handle well asynchronous calls because it expects to use
                  ;; the clipboard in an user interaction. If you do an async call the callback is outside
                  ;; the thread of the UI and so Safari blocks the copying event.
                  ;; We use the API `ClipboardItem` that allows promises to be passed and so the event
                  ;; will wait for the promise to resolve and everything should work as expected.
                  ;; This only works in the current versions of the browsers.
                  (if (some? (unchecked-get ug/global "ClipboardItem"))
                    (let [resolve-data-promise
                          (p/create
                           (fn [resolve reject]
                             (->> (rx/of copy-data)
                                  (rx/mapcat resolve-images)
                                  (rx/map #(t/encode-str % {:type :json-verbose}))
                                  (rx/map #(wapi/create-blob % "text/plain"))
                                  (rx/subs! resolve reject))))]

                      (->> (rx/from (clipboard/to-clipboard-promise "text/plain" resolve-data-promise))
                           (rx/ignore)
                           (rx/catch on-copy-error)))
                    ;; FIXME: this is to support Firefox versions below 116 that don't support
                    ;; `ClipboardItem` after the version 116 is less common we could remove this.
                    ;; https://caniuse.com/?search=ClipboardItem
                    (->> (rx/of copy-data)
                         (rx/mapcat resolve-images)
                         (rx/mapcat #(clipboard/to-clipboard (t/encode-str % {:type :json-verbose})))
                         (rx/ignore)
                         (rx/catch on-copy-error))))))))))))

(defn paste-selected-props
  []
  (ptk/reify ::paste-selected-props
    ptk/WatchEvent
    (watch [_ state _]
      (when-not (-> state :workspace-global :read-only?)
        (letfn [(decode-entry [entry]
                  (-> entry decode-clipboard-transit paste-transit-props))

                (on-error [cause]
                  (if-let [message (clipboard/error-message cause)]
                    (rx/of (ntf/show {:content message
                                      :type :toast
                                      :level :warning
                                      :timeout 5000}))
                    (if (:not-implemented (ex-data cause))
                      (rx/of (ntf/warn (tr "errors.clipboard-not-implemented")))
                      (do
                        (js/console.error "Clipboard error:" cause)
                        (rx/empty)))))]

          (if (page-ready? (dsh/lookup-page-objects state))
            (->> (clipboard/from-navigator (clipboard-options state))
                 (rx/mapcat #(.text %))
                 (rx/map decode-entry)
                 (rx/take 1)
                 (rx/catch on-error))
            (rx/empty)))))))

(defn- selected-frame? [state]
  (let [selected (dsh/lookup-selected state)
        objects  (dsh/lookup-page-objects state)]

    (and (= 1 (count selected))
         (= :frame (get-in objects [(first selected) :type])))))

(defn- get-tree-root-shapes [tree]
  ;; This fn gets a map of shapes and finds what shapes are parent of the rest
  (let [shapes-in-tree (vals tree)
        shape-ids (keys tree)
        parent-ids (set (map #(:parent-id %) shapes-in-tree))]
    (->> shape-ids
         (filter #(contains? parent-ids %)))))

(defn- get-append-index
  "Index of the sibling after which the pasted shapes must be inserted to be
  shown at the end of the parent. Flex layouts keep their children in reverse
  visual order unless their direction is reversed, so the end of the layout is
  the beginning of the shapes list."
  [parent]
  (if (and (ctl/flex-layout? parent) (not (ctl/reverse? parent)))
    -1
    (dec (count (:shapes parent)))))

(defn- any-same-frame-from-selected? [state frame-ids]
  (let [selected (first (dsh/lookup-selected state))]
    (< 0 (count (filter #(= % selected) frame-ids)))))

(defn- frame-same-size?
  [paste-obj frame-obj]
  (and
   (= (:height (:selrect (first (vals paste-obj))))
      (:height (:selrect frame-obj)))
   (= (:width (:selrect (first (vals paste-obj))))
      (:width (:selrect frame-obj)))))

(def ^:private
  schema:paste-data-shapes
  [:map {:title "paste-data-shapes"}
   [:type [:= :copied-shapes]]
   [:features ::sm/set-of-strings]
   [:version :int]
   [:file-id ::sm/uuid]
   [:team-id {:optional true} ::sm/uuid]
   [:selected ::sm/set-of-uuid]
   [:objects
    [:map-of ::sm/uuid :map]]
   [:images [:set :map]]
   [:text-geometry {:optional true} [:map-of ::sm/uuid :map]]
   [:position {:optional true} ::gpt/point]])

(def ^:private
  schema:paste-data-props
  [:map {:title "paste-data-props"}
   [:type [:= :copied-props]]
   [:features ::sm/set-of-strings]
   [:version :int]
   [:props
    [:and
     [:map-of :keyword :any]
     [:map
      ;; Check each fill even when Transit decoded the collection as binary Fills.
      [:fills {:optional true}
       [:maybe
        [:or
         [:vector types.fills/schema:fill]
         [:and [:fn types.fills/fills?] [:sequential types.fills/schema:fill]]]]]
      [:strokes {:optional true} [:maybe [:vector cts/schema:stroke]]]]]]])

(def schema:paste-data
  [:multi {:title "paste-data" :dispatch :type}
   [:copied-shapes schema:paste-data-shapes]
   [:copied-props schema:paste-data-props]])

(def paste-data-valid?
  (sm/lazy-validator schema:paste-data))

(defn- prepare-pasted-shapes
  [pdata]
  (try
    (update pdata :objects d/update-vals
            (fn [shape]
              ;; Position data is regenerated for the pasted shape.
              (cts/check-shape-gradients (dissoc shape :position-data))))
    (catch :default cause
      (if (= :data-validation (:code (ex-data cause)))
        nil
        (throw cause)))))

(defn- invalid-paste-data-notice
  []
  (ntf/show {:content (tr "errors.paste-data-validation")
             :type :toast
             :level :error
             :timeout 3000}))

(defn- paste-transit-shapes
  [pdata]
  (letfn [(upload-media [file-id imgpart]
            (->> (http/send! {:uri (:data imgpart)
                              :response-type :blob
                              :method :get})
                 (rx/map :body)
                 (rx/map
                  (fn [blob]
                    {:name (:name imgpart)
                     :file-id file-id
                     :content blob
                     :is-local true}))
                 (rx/mapcat (partial rp/cmd! :upload-file-media-object))
                 (rx/map #(assoc % :prev-id (:id imgpart)))))]

    (ptk/reify ::paste-transit-shapes
      ptk/WatchEvent
      (watch [_ state _]
        (let [file-id  (:current-file-id state)
              features (get state :features)]

          (if-not (paste-data-valid? pdata)
            (rx/of (invalid-paste-data-notice))
            (do
              (cfeat/check-paste-features! features (:features pdata))
              (if (and (= :copied-shapes (:type pdata))
                       (page-ready? (dsh/lookup-page-objects state)))
                (if-let [{:keys [images] :as prepared} (prepare-pasted-shapes pdata)]
                  (if (= file-id (:file-id prepared))
                    (rx/of (paste-prepared-shapes (assoc prepared :images [])))
                    (->> (rx/from images)
                         (rx/merge-map (partial upload-media file-id))
                         (rx/reduce conj [])
                         (rx/map #(assoc prepared :images %))
                         (rx/map paste-prepared-shapes)))
                  (rx/of (invalid-paste-data-notice)))
                (rx/empty)))))))))

(defn- paste-transit-props
  [pdata]

  (letfn [(upload-media [file-id imgpart]
            (->> (http/send! {:uri (:data imgpart)
                              :response-type :blob
                              :method :get})
                 (rx/map :body)
                 (rx/map
                  (fn [blob]
                    {:name (:name imgpart)
                     :file-id file-id
                     :content blob
                     :is-local true}))
                 (rx/mapcat (partial rp/cmd! :upload-file-media-object))
                 (rx/map #(vector (:id imgpart) %))))

          (update-image-data
            [pdata media-map]
            (update
             pdata :props
             (fn [props]
               (-> props
                   (d/update-when
                    :fills
                    (fn [fills]
                      (mapv (fn [fill]
                              (cond-> fill
                                (some? (:fill-image fill))
                                (update-in [:fill-image :id] #(get media-map % %))))
                            fills)))
                   (d/update-when
                    :strokes
                    (fn [strokes]
                      (mapv (fn [stroke]
                              (cond-> stroke
                                (some? (:stroke-image stroke))
                                (update-in [:stroke-image :id] #(get media-map % %))))
                            strokes)))))))

          (upload-images
            [file-id pdata]
            (->> (rx/from (:images pdata))
                 (rx/merge-map (partial upload-media file-id))
                 (rx/reduce conj {})
                 (rx/map (partial update-image-data pdata))))]

    (ptk/reify ::paste-transit-props
      ptk/WatchEvent
      (watch [_ state _]
        (let [features (get state :features)
              objects  (dsh/lookup-page-objects state)
              selected (dsh/lookup-selected state)

              ;; With WASM, pasted props change the text content but not the
              ;; selrect, so auto-grow text shapes need an explicit relayout.
              text-ids (into []
                             (comp (filter #(cfh/text-shape? (get objects %)))
                                   (filter #(not= :fixed (:grow-type (get objects %)))))
                             selected)]

          (if-not (paste-data-valid? pdata)
            (rx/empty)
            (do
              (cfeat/check-paste-features! features (:features pdata))
              (case (:type pdata)
                :copied-props
                ;; Wrap in a single undo transaction so the async wasm text
                ;; resize is bundled with the props change (one undo step).
                (let [undo-id       (js/Symbol)
                      resize-texts? (and (features/active-feature? state "render-wasm/v1")
                                         (seq text-ids))]
                  (rx/concat
                   (rx/of (dwu/start-undo-transaction undo-id))
                   (->> (rx/of pdata)
                        (rx/mapcat (partial upload-images (:current-file-id state)))
                        (rx/map
                         #(dwsh/update-shapes
                           selected
                           (fn [shape objects] (cts/patch-props shape (:props pdata) objects))
                           {:with-objects? true})))
                   (rx/of (ptk/data-event :layout/update {:ids selected}))
                   (if resize-texts?
                     (rx/of (dwwt/resize-wasm-text-all text-ids {:undo-id undo-id}))
                     (rx/of (dwu/commit-undo-transaction undo-id)))))
                (rx/empty)))))))))

(defn- paste-prepared-shapes
  [{in-viewport? :in-viewport :as pdata}]
  (letfn [(translate-media [mdata media-idx attr]
            (let [id   (-> (get mdata attr) :id)
                  mobj (get media-idx id)]
              (if mobj
                (update mdata attr assoc :id (:id mobj))
                mdata)))

          (add-obj? [chg]
            (= (:type chg) :add-obj))

          (process-rchange-shape [obj media-idx]
            (let [translate-fill-image   #(translate-media % media-idx :fill-image)
                  translate-stroke-image #(translate-media % media-idx :stroke-image)
                  translate-fills        #(mapv translate-fill-image %)
                  translate-strokes      #(mapv translate-stroke-image %)
                  process-text-node      #(d/update-when % :fills translate-fills)]

              (-> obj
                  (update :fills translate-fills)
                  (update :strokes translate-strokes)
                  (cond-> (cfh/image-shape? obj)
                    (translate-media media-idx :metadata))
                  (d/update-when :content #(txt/transform-nodes process-text-node %))
                  ;; Removes the position-data so it's regenerated
                  (dissoc :position-data))))

          ;; Analyze the rchange and replace staled media and
          ;; references to the new uploaded media-objects.
          (process-rchange [media-idx change]
            (if (add-obj? change)
              (update change :obj process-rchange-shape media-idx)
              change))

          (calculate-paste-position [state pobjects selected position replace-id]
            (let [page-objects         (dsh/lookup-page-objects state)
                  selected-objs        (map (d/getf pobjects) selected)
                  first-selected-obj   (first selected-objs)
                  page-selected        (dsh/lookup-selected state)
                  wrapper              (gsh/shapes->rect selected-objs)
                  orig-pos             (gpt/point (:x1 wrapper) (:y1 wrapper))
                  frame-id             (first page-selected)
                  frame-object         (get page-objects frame-id)
                  base                 (cfh/get-base-shape page-objects page-selected)
                  index                (cfh/get-position-on-parent page-objects (:id base))
                  tree-root            (get-tree-root-shapes pobjects)
                  only-one-root-shape? (and
                                        (< 1 (count pobjects))
                                        (= 1 (count tree-root)))
                  replaced             (some->> replace-id (get page-objects))]

              (cond
                ;; Paste in place: center pasted content on the replaced shape and
                ;; reparent to its container. The replaced shape is deleted below
                ;; so the new content takes its z-index slot.
                (some? replaced)
                (let [delta        (gpt/subtract (gsh/shape->center replaced)
                                                 (grc/rect->center wrapper))
                      parent-id    (:parent-id replaced)
                      target-index (cfh/get-position-on-parent page-objects replace-id)]
                  [parent-id delta target-index])

                ;; No selection, or selection without a base shape that is
                ;; not exactly the single root: paste at the pointer
                ;; position. Selecting the root itself (uuid/zero) is a
                ;; valid workflow handled by the frame branches below.
                (or (empty? page-selected)
                    (and (nil? base)
                         (not (= #{uuid/zero} page-selected))))
                (let [frame-id (ctst/top-nested-frame page-objects position)
                      delta    (gpt/subtract position orig-pos)]
                  [frame-id delta])

                ;; Paste next to selected frame, if selected is itself or of the same size as the copied
                (and (selected-frame? state)
                     (or (any-same-frame-from-selected? state (keys pobjects))
                         (and only-one-root-shape?
                              (frame-same-size? pobjects (first tree-root)))))
                (let [selected-frame-obj (get page-objects (first page-selected))
                      parent-id          (:parent-id base)
                      paste-x            (+ (:width selected-frame-obj) (:x selected-frame-obj) 50)
                      paste-y            (:y selected-frame-obj)
                      delta              (gpt/subtract (gpt/point paste-x paste-y) orig-pos)]

                  [parent-id delta index])

                ;; Paste inside selected frame otherwise
                (selected-frame? state)
                (let [selected-frame-obj (get page-objects (first page-selected))
                      origin-frame-id (:frame-id first-selected-obj)
                      origin-frame-object (get page-objects origin-frame-id)

                      margin-x (-> (- (:width origin-frame-object) (+ (:x wrapper) (:width wrapper)))
                                   (min (- (:width frame-object) (:width wrapper))))

                      margin-y  (-> (- (:height origin-frame-object) (+ (:y wrapper) (:height wrapper)))
                                    (min (- (:height frame-object) (:height wrapper))))

                      ;; Pasted objects mustn't exceed the selected frame x limit
                      paste-x (if (> (+ (:width wrapper) (:x1 wrapper)) (:width frame-object))
                                (+ (- (:x frame-object) (:x orig-pos)) (- (:width frame-object) (:width wrapper) margin-x))
                                (:x frame-object))

                      ;; Pasted objects mustn't exceed the selected frame y limit
                      paste-y (if (> (+ (:height wrapper) (:y1 wrapper)) (:height frame-object))
                                (+ (- (:y frame-object) (:y orig-pos)) (- (:height frame-object) (:height wrapper) margin-y))
                                (:y frame-object))

                      delta (if (= origin-frame-id uuid/zero)
                              ;; When the origin isn't in a frame the result is pasted in the center.
                              (gpt/subtract (gsh/shape->center frame-object) (grc/rect->center wrapper))
                              ;; When pasting from one frame to another frame the object
                              ;; position must be limited to container boundaries. If
                              ;; the pasted object doesn't fit we try to:
                              ;;
                              ;; - Align it to the limits on the x and y axis
                              ;; - Respect the distance of the object to the right
                              ;;   and bottom in the original frame
                              (gpt/point paste-x paste-y))

                      target-index
                      (get-append-index selected-frame-obj)]
                  [frame-id delta target-index])

                :else
                (let [parent-id (:parent-id base)
                      parent    (get page-objects parent-id)
                      delta     (if in-viewport?
                                  (gpt/subtract position orig-pos)
                                  (gpt/subtract (gpt/point (:selrect base)) orig-pos))]
                  [parent-id delta (if (ctl/flex-layout? parent)
                                     (get-append-index parent)
                                     index)]))))

          ;; Change the indexes of the pasted shapes
          (change-add-obj-index [objects selected index change]
            (let [;; if there is no current element selected, we want
                  ;; the first (inc index) to be 0
                  index (d/nilv index -1)
                  set-index (fn [[result index] id]
                              [(assoc result id index) (inc index)])

                  ;; FIXME: optimize ???
                  map-ids
                  (->> selected
                       (map #(get-in objects [% :id]))
                       (reduce set-index [{} (inc index)])
                       first)]

              (if (and (add-obj? change)
                       (contains? map-ids (:old-id change)))
                (assoc change :index (get map-ids (:old-id change)))
                change)))

          ;; Pasted copies can carry validation errors from a main whose
          ;; sync was lost. The backend rejects them on a clean page, so
          ;; the paste repairs them before it commits.
          (repair-pasted-copies [changes file page-id libraries objects]
            (if (some #(or (:shape-ref %) (:component-id %)) (vals objects))
              (let [added    (into [] (filter add-obj?) (:redo-changes changes))
                    ids      (into #{} (map :id) added)
                    root-ids (into [] (comp (remove #(contains? ids (:parent-id %)))
                                            (map :id))
                                   added)
                    file'    (update file :data cfc/process-changes (:redo-changes changes))
                    repair   (cfr/repair-shapes file' page-id root-ids libraries)]
                (if (seq repair)
                  (do
                    (log/wrn :hint "repair pasted copies" :changes (count repair))
                    ;; Repairs must apply before the validation changes,
                    ;; which check the pasted shapes.
                    (update changes :redo-changes
                            (fn [redo-changes]
                              (let [[before validate]
                                    (split-with #(not= :validate-shapes (:type %)) redo-changes)]
                                (into (vec before) (concat repair validate))))))
                  changes))
              changes))

          (process-shape [valid-file-ids other-team? frame-id parent-id shape]
            (cond-> shape
              :always
              (assoc :frame-id frame-id :parent-id parent-id)

              (and (or (cfh/group-shape? shape)
                       (cfh/bool-shape? shape))
                   (nil? (:shapes shape)))
              (assoc :shapes [])

              (cfh/text-shape? shape)
              (ctt/remove-external-typographies valid-file-ids)

              ;; Custom font ids differ between teams.
              (and other-team? (cfh/text-shape? shape))
              (update :content text-clipboard/replace-custom-fonts)))]

    (ptk/reify ::paste-shapes
      ptk/WatchEvent
      (watch [it state _]
        (let [;; Clipboard data skips the file migrations: shapes copied
              ;; from an older version can hold camelCase svg attrs that
              ;; the closed schema rejects, which would cancel the paste.
              pdata        (update pdata :objects d/update-vals
                                   (comp cts/convert-image-shape csvg/normalize-shape))
              file-id      (:current-file-id state)
              page-id      (:current-page-id state)
              page         (dsh/lookup-page state file-id page-id)
              page-objects (:objects page)]
          (if (page-ready? page-objects)
            (let [media-idx    (->> (:images pdata)
                                    (d/index-by :prev-id))

                  selected     (:selected pdata)

                  objects      (:objects pdata)

                  variant-props (:variant-properties pdata)

                  ;; Before the pointer has been over the viewport there is
                  ;; no mouse position, so the paste goes to its center.
                  position     (or (deref ms/mouse-position)
                                   (dsh/get-viewport-center state))

                  ;; Replace mode is only valid with a single selected shape.
                  ;; In that case we drop the pasted content at its position and
                  ;; delete it in the same transaction.
                  page-selected (dsh/lookup-selected state)
                  replace-id    (when (and (:replace pdata) (= 1 (count page-selected)))
                                  (first page-selected))

                  ;; Calculate position for the pasted elements
                  [candidate-parent-id
                   delta
                   index]      (calculate-paste-position state objects selected position replace-id)

                  libraries    (dsh/lookup-libraries state)
                  ldata        (dsh/lookup-file-data state file-id)

                  [parent-id
                   frame-id]   (ctn/find-valid-parent-and-frame-ids candidate-parent-id page-objects (vals objects) true libraries)

                  parent       (get page-objects parent-id)

                  index        (if (= candidate-parent-id parent-id)
                                 index
                                 (get-append-index parent))

                  index        (if (some? index)
                                 index
                                 (get-append-index parent))

                  selected     (if (and (ctl/flex-layout? page-objects parent-id) (not (ctl/reverse? page-objects parent-id)))
                                 (into (d/ordered-set) (reverse selected))
                                 selected)

                  valid-file-ids (conj (set (keys libraries)) file-id)

                  ;; Shapes copied before the team was recorded count as same team.
                  other-team?  (and (some? (:team-id pdata))
                                    (not= (:team-id pdata) (:current-team-id state)))

                  objects      (update-vals objects (partial process-shape valid-file-ids other-team? frame-id parent-id))

                  all-objects  (merge page-objects objects)

                  drop-cell    (when (ctl/grid-layout? all-objects parent-id)
                                 (gslg/get-drop-cell frame-id all-objects position))

                  ;; Pasting what was just cut joins its undo step
                  cut-group    (cut-undo-group state pdata)

                  changes      (-> (pcb/empty-changes it)
                                   (cond-> (some? cut-group) (pcb/set-undo-group cut-group))
                                   (cld/generate-duplicate-changes all-objects page selected delta
                                                                   libraries ldata file-id {:variant-props variant-props})
                                   (pcb/amend-changes (partial process-rchange media-idx))
                                   (pcb/amend-changes (partial change-add-obj-index objects selected index)))

                  ;; Adds a resize-parents operation so the groups are
                  ;; updated. We add all the new objects
                  changes      (->> (:redo-changes changes)
                                    (filter add-obj?)
                                    (map :id)
                                    (pcb/resize-parents changes))

                  changes      (if (some? replace-id)
                                 (second (cls/generate-delete-shapes changes #{replace-id} {}))
                                 changes)

                  orig-shapes  (map (d/getf all-objects) selected)

                  children-after (-> (pcb/get-objects changes)
                                     (dm/get-in [parent-id :shapes])
                                     set)

                  ;; At the end of the process, we want to select the new created shapes
                  ;; that are a direct child of the shape parent-id
                  selected     (into (d/ordered-set)
                                     (comp
                                      (filter add-obj?)
                                      (map (comp :id :obj))
                                      (filter #(contains? children-after %)))
                                     (:redo-changes changes))

                  changes      (cond-> changes
                                 (some? drop-cell)
                                 (pcb/update-shapes [parent-id]
                                                    #(ctl/add-children-to-cell % selected all-objects drop-cell)))

                  ;; A hug parent cannot give room to a pasted fill shape
                  changes      (pcb/update-shapes changes selected
                                                  #(ctl/fix-child-sizing %2 {} %1)
                                                  {:with-objects? true})

                  changes      (repair-pasted-copies changes (dsh/lookup-file state file-id)
                                                     page-id libraries objects)

                  add-component-to-variant? (ctn/head-into-variant? page-objects parent-id orig-shapes)
                  undo-id      (js/Symbol)]

              (rx/concat
               (->> (rx/from orig-shapes)
                    (rx/map (fn [shape]
                              (let [parent-type   (cfh/get-shape-type all-objects (:parent-id shape))
                                    external-lib? (not= file-id (:component-file shape))
                                    component     (ctn/get-component-from-shape shape libraries)
                                    origin        "workspace:paste"]

                                ;; NOTE: we don't emit the create-shape event all the time for
                                ;; avoid send a lot of events (that are not necessary); this
                                ;; decision is made explicitly by the responsible team.
                                (if (ctk/instance-head? shape)
                                  (ev/event {::ev/name "use-library-component"
                                             ::ev/origin origin
                                             :is-external-library external-lib?
                                             :type (get shape :type)
                                             :parent-type parent-type
                                             :is-variant (ctk/is-variant? component)})
                                  (if (cfh/has-layout? objects (:parent-id shape))
                                    (ev/event {::ev/name "layout-add-element"
                                               ::ev/origin origin
                                               :type (get shape :type)
                                               :parent-type parent-type})
                                    (ev/event {::ev/name "create-shape"
                                               ::ev/origin origin
                                               :type (get shape :type)
                                               :parent-type parent-type})))))))

               (rx/of #(dissoc % ::cut)
                      (dwu/start-undo-transaction undo-id)
                      (dch/commit-changes changes)
                      (dws/select-shapes selected)
                      (ptk/data-event :layout/update {:ids [frame-id]})
                      (dwu/commit-undo-transaction undo-id)
                      (when add-component-to-variant?
                        (ev/event {::ev/name "add-component-to-variant"})))))
            (rx/empty)))))))

(defn paste-shapes
  [pdata]
  (if-let [prepared (prepare-pasted-shapes pdata)]
    (paste-prepared-shapes prepared)
    (invalid-paste-data-notice)))

(defn- as-content
  [text attrs]
  (let [paragraphs (->> (str/lines text)
                        (map str/trim)
                        (mapv #(hash-map :type "paragraph"
                                         :children [(merge attrs {:text %})])))]
    ;; if text is composed only by line breaks paragraphs is an empty list and should be nil
    (when (d/not-empty? paragraphs)
      {:type "root"
       :children [{:type "paragraph-set" :children paragraphs}]})))

(defn- calculate-paste-position [state]
  (cond
    ;; Pasting inside a frame
    (selected-frame? state)
    (let [page-selected (dsh/lookup-selected state)
          page-objects  (dsh/lookup-page-objects state)
          frame-id (first page-selected)
          frame-object (get page-objects frame-id)]
      (gsh/shape->center frame-object))

    :else
    (or (deref ms/mouse-position)
        (dsh/get-viewport-center state))))

(defn- paste-html-text
  [html]
  (assert (string? html))
  (ptk/reify ::paste-html-text
    ptk/WatchEvent
    (watch [_ state  _]
      (let [payload (when (v3-html-paste? state)
                      (text-clipboard/html->payload html))
            [text content]
            (if (some? payload)
              (let [content (dwtxt/payload-content state payload)]
                [(txt/content->text content) content])
              (when-let [fragment (some-> (text-clipboard/html->fragment html)
                                          (text-clipboard/without-overrides))]
                [(text-paste/fragment->text fragment)
                 (text-paste/fragment->content fragment (txt/get-default-text-attrs))]))]
        (when (and (some? content) (types.text/valid-content? content))
          (let [id            (uuid/next)
                width         (max 8 (min (* 7 (count text)) 700))
                height        16
                {:keys [x y]} (calculate-paste-position state)
                skip-edition? (features/active-feature? state "text-editor-wasm/v1")

                shape {:id id
                       :type :text
                       :name (txt/generate-shape-name text)
                       :x x
                       :y y
                       :width width
                       :height height
                       :grow-type (if (> (count text) 100) :auto-height :auto-width)
                       :content content}
                undo-id (js/Symbol)]
            (rx/concat
             (rx/of (dwu/start-undo-transaction undo-id)
                    (dwsh/create-and-add-shape :text x y shape
                                               (when skip-edition? {:skip-edition? true})))
             (if skip-edition?
               (rx/of (dwtxt/move-new-text-fills id payload)
                      (dwwt/resize-wasm-text-debounce id {:undo-group id
                                                          :undo-id undo-id}))
               (rx/of (dwu/commit-undo-transaction undo-id))))))))))

(defn- paste-text
  "Paste `text` as a new text shape, in the default text style, or with
   `without-formatting` in the style new texts take."
  [text & {:keys [without-formatting]}]
  (dm/assert! (string? text))
  (ptk/reify ::paste-text
    ptk/WatchEvent
    (watch [_ state _]
      (let [id            (uuid/next)
            attrs         (if without-formatting
                            (dwtxt/get-new-text-attrs state)
                            (txt/get-default-text-attrs))
            width         (max 8 (min (* 7 (count text)) 700))
            height        16
            {:keys [x y]} (calculate-paste-position state)
            skip-edition? (features/active-feature? state "text-editor-wasm/v1")

            shape {:id id
                   :type :text
                   :name (txt/generate-shape-name text)
                   :x x
                   :y y
                   :width width
                   :height height
                   :grow-type (if (> (count text) 100) :auto-height :auto-width)
                   :content (as-content text attrs)}
            undo-id (js/Symbol)]

        (rx/concat
         (rx/of (dwu/start-undo-transaction undo-id)
                (dwsh/create-and-add-shape :text x y shape
                                           (when skip-edition? {:skip-edition? true})))
         (if skip-edition?
           (rx/of (dwwt/resize-wasm-text-debounce id {:undo-group id
                                                      :undo-id undo-id}))
           (rx/of (dwu/commit-undo-transaction undo-id))))))))

;; TODO: why not implement it in terms of upload-media-workspace?
(defn- paste-svg-text
  [text]
  (dm/assert! (string? text))
  (ptk/reify ::paste-svg-text
    ptk/WatchEvent
    (watch [_ state _]
      (let [position (calculate-paste-position state)
            file-id  (:current-file-id state)]
        (->> (dwm/svg->clj ["svg" text])
             (rx/map #(dwm/svg-uploaded % file-id position)))))))

(defn- paste-image
  [image]
  (ptk/reify ::paste-image
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id  (:current-file-id state)
            position (calculate-paste-position state)
            params   {:file-id file-id
                      :blobs [image]
                      :position position}]
        (rx/of (dwm/upload-media-workspace params))))))

(defn copy-link-to-clipboard
  "Copy a link to the clipboard. When one or more boards are part of the
  current selection, the link deep-links to those boards through their
  ids (`board-id` route param), which are stable across renames and
  reordering. Otherwise it falls back to the current location."
  []
  (ptk/reify ::copy-link-to-clipboard
    ptk/WatchEvent
    (watch [_ state _]
      (let [board-ids (dws/selected-board-ids (dsh/lookup-page-objects state)
                                              (dsh/lookup-selected state))
            link      (or (when (some? board-ids)
                            (rt/resolve-uri (:router state)
                                            (rt/lookup-name state)
                                            (-> (rt/get-params state)
                                                (assoc :board-id (mapv str board-ids)))))
                          (rt/get-current-href))]
        (write-text link)))))

(defn copy-id-to-clipboard
  [id]
  (ptk/reify ::copy-id-to-clipboard
    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rx/from (clipboard/to-clipboard id))
           (rx/map (fn [_]
                     (ntf/info (tr "workspace.clipboard.id-copied"))))
           (rx/catch #(rx/of (dclp/copy-error %)))))))

(defn copy-as-image
  []
  (ptk/reify ::copy-as-image
    ptk/WatchEvent
    (watch [_ state _]
      (let [file-id  (:current-file-id state)
            page-id  (:current-page-id state)
            selected (first (dsh/lookup-selected state))

            export (de/normalize-export {:file-id file-id
                                         :page-id page-id
                                         :object-id selected
                                         ;; webp would be preferrable, but PNG is the most supported image MIME type by clipboard APIs.
                                         :type :png
                                         ;; Always use 2 to ensure good enough quality for wireframes.
                                         :scale 2
                                         :suffix ""
                                         :enabled true
                                         :name ""})

            ;; Create a deferred promise immediately, before any async operations.
            ;; Registering the clipboard write NOW preserves the user-gesture security
            ;; context; the actual blob is supplied asynchronously once the export finishes.
            deferred      (p/deferred)
            write-promise (clipboard/to-clipboard-promise "image/png" deferred)]

        (rx/concat
         ;; Ensure current state persisted before exporting.
         (dps/force-persist-and-wait 400)

         ;; Exporting itself can take its time, better to notify that we are busy.
         (rx/of (ntf/info (tr "workspace.clipboard.copying")))

         ;; Call exporter to get image URI, then fetch blob and resolve the deferred.
         (->> (if (features/active-feature? state "render-wasm/v1")
                (rx/of {:uri (wasm.exports/export-image-uri export)})
                (rp/cmd! :export
                         {:exports [export]
                          :profile-id (:profile-id state)
                          :cmd :export-shapes
                          :wait true}))

              (rx/mapcat (fn [{:keys [uri]}]
                           (http/send! {:method :get
                                        :uri uri
                                        :response-type :blob})))
              (rx/map :body)
              (rx/mapcat (fn [blob]
                           ;; Resolve the deferred with the fetched blob; the browser
                           ;; will now complete the clipboard write it started earlier.
                           (p/resolve deferred blob)
                           (rx/from write-promise)))
              (rx/map (fn [_]
                        (ntf/success (tr "workspace.clipboard.image-copied"))))
              (rx/catch (fn [e]
                          (js/console.error "clipboard error:" e)
                          ;; Reject the deferred in case the error occurred before the
                          ;; blob was fetched, so the pending clipboard write is cancelled.
                          (p/reject deferred e)
                          (rx/of (ntf/error (tr "workspace.clipboard.image-copy-failed")))))))))))
