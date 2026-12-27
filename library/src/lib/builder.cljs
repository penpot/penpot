;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns lib.builder
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.files.builder :as fb]
   [app.common.json :as json]
   [app.common.schema :as sm]
   [app.common.types.page :as ctp]
   [app.common.types.tokens-lib :refer [read-multi-set-dtcg]]
   [app.common.uuid :as uuid]
   [app.util.object :as obj]))

(def BuilderError
  (obj/class
   :name "BuilderError"
   :extends js/Error
   :constructor
   (fn [this type code hint cause]
     (.call js/Error this hint)
     (set! (.-name this) (str "Exception: " hint))
     (set! (.-type this) type)
     (set! (.-code this) code)
     (set! (.-hint this) hint)

     (when (exists? js/Error.captureStackTrace)
       (.captureStackTrace js/Error this))

     (obj/add-properties!
      this
      {:name "cause"
       :enumerable true
       :this false
       :get (fn [] cause)}
      {:name "explain"
       :enumerable true
       :this false
       :get (fn []
              (let [data (ex-data cause)]
                (when-let [explain (::sm/explain data)]
                  (json/->js (sm/simplify explain)))))}))))

(defn ->builder-error
  [cause]
  (let [data (ex-data cause)]
    (new BuilderError
         (d/name (get data :type :unknown))
         (d/name (get data :code :unknown))
         (or (get data :hint) (ex-message cause))
         cause)))

(defn- handle-exception
  [cause]
  (throw (->builder-error cause)))

(defn- decode-params
  [params]
  (if (obj/plain-object? params)
    (json/->clj params)
    params))

(defn- check-matrix-array
  [field value]
  (when (and (array? value)
             (not (and (= (alength value) 6)
                       (every? #(obj/contains? value %) (range 6)))))
    (ex/raise :type :assertion
              :code :data-validation
              :hint "matrix arrays must have six own coefficient positions"
              :field field)))

(defn- decode-shape-params
  [params shape-type]
  (let [params (if (obj/plain-object? params)
                 ;; Recursive conversion skips holes and reads inherited indices.
                 (let [params (json/->clj params :recursive false)]
                   (check-matrix-array :transform (:transform params))
                   (check-matrix-array :transform-inverse (:transform-inverse params))
                   (update-vals params json/->clj))
                 params)]
    (fb/decode-shape (assoc params :type shape-type))))

(defn- decode-flows
  [flows]
  (cond
    (obj/plain-object? flows)
    (->> (js-keys flows)
         (map (fn [id]
                (let [flow (obj/get flows id)]
                  (when-not (obj/plain-object? flow)
                    (ex/raise :type :assertion
                              :code :data-validation
                              :hint "page flow entries must be plain objects"
                              :field :flows
                              :reason :invalid-flow))
                  (ctp/check-flow-keys (js-keys flow))
                  [id (json/->clj flow)])))
         (ctp/decode-flow-map))

    (map? flows)
    (ctp/decode-flow-map flows)

    :else
    (ex/raise :type :assertion
              :code :data-validation
              :hint "page flows must be a map"
              :field :flows
              :reason :invalid-flow-map)))

(defn- decode-page-params
  [params]
  ;; Preserve the original flow keys until their collisions can be checked.
  (let [js-params? (obj/plain-object? params)
        _          (when js-params?
                     (ctp/check-flow-keys (filter #(= :flows (json/read-kebab-key %))
                                                  (js-keys params))))
        params     (if js-params? (json/->clj params :recursive false) params)
        flows?     (and (map? params) (contains? params :flows))
        page       (cond-> params
                     flows? (dissoc :flows)
                     (and js-params? (map? params)) (update-vals json/->clj))]
    (cond-> (fb/decode-page page)
      flows? (assoc :flows (decode-flows (:flows params))))))

(defn- get-current-page-id
  [state]
  (dm/str (get state ::fb/current-page-id)))

(defn- get-last-id
  [state]
  (dm/str (get state ::fb/last-id)))

(defn- create-builder-api
  [state]
  (obj/reify {:name "BuildContext"}
    :currentFileId
    {:get #(dm/str (get @state ::fb/current-file-id))}

    :currentFrameId
    {:get #(dm/str (get @state ::fb/current-frame-id))}

    :currentPageId
    {:get #(get-current-page-id @state)}

    :lastId
    {:get #(get-last-id @state)}

    :addFile
    (fn [params]
      (try
        (let [params (-> params decode-params fb/decode-file)]
          (-> (swap! state fb/add-file params)
              (get ::fb/current-file-id)
              (dm/str)))
        (catch :default cause
          (handle-exception cause))))

    :closeFile
    (fn []
      (swap! state fb/close-file)
      nil)

    :addPage
    (fn [params]
      (try
        (let [params (decode-page-params params)]
          (-> (swap! state fb/add-page params)
              (get-current-page-id)))

        (catch :default cause
          (handle-exception cause))))

    :closePage
    (fn []
      (swap! state fb/close-page)
      nil)

    :addBoard
    (fn [params]
      (try
        (let [params (decode-shape-params params :frame)]
          (-> (swap! state fb/add-board params)
              (get-last-id)))
        (catch :default cause
          (handle-exception cause))))

    :closeBoard
    (fn []
      (swap! state fb/close-board)
      nil)

    :addGroup
    (fn [params]
      (try
        (let [params (decode-shape-params params :group)]
          (-> (swap! state fb/add-group params)
              (get-last-id)))
        (catch :default cause
          (handle-exception cause))))

    :closeGroup
    (fn []
      (try
        (swap! state fb/close-group)
        nil
        (catch :default cause
          (handle-exception cause))))

    :addBool
    (fn [params]
      (try
        (let [params (-> (decode-params params)
                         (fb/decode-add-bool))]
          (-> (swap! state fb/add-bool params)
              (get-last-id)))
        (catch :default cause
          (handle-exception cause))))

    :addRect
    (fn [params]
      (try
        (let [params (decode-shape-params params :rect)]
          (-> (swap! state fb/add-shape params)
              (get-last-id)))
        (catch :default cause
          (handle-exception cause))))

    :addCircle
    (fn [params]
      (try
        (let [params (decode-shape-params params :circle)]
          (-> (swap! state fb/add-shape params)
              (get-last-id)))
        (catch :default cause
          (handle-exception cause))))

    :addPath
    (fn [params]
      (try
        (let [params (decode-shape-params params :path)]
          (-> (swap! state fb/add-shape params)
              (get-last-id)))
        (catch :default cause
          (handle-exception cause))))

    :addText
    (fn [params]
      (try
        (let [params (decode-shape-params params :text)]
          (-> (swap! state fb/add-shape params)
              (get-last-id)))
        (catch :default cause
          (handle-exception cause))))

    :addLibraryColor
    (fn [params]
      (try
        (let [params (-> (decode-params params)
                         (fb/decode-library-color)
                         (d/without-nils))]
          (-> (swap! state fb/add-library-color params)
              (get-last-id)))
        (catch :default cause
          (handle-exception cause))))

    :addLibraryTypography
    (fn [params]
      (try
        (let [params (-> (decode-params params)
                         (fb/decode-library-typography)
                         (d/without-nils))]
          (-> (swap! state fb/add-library-typography params)
              (get-last-id)))
        (catch :default cause
          (handle-exception cause))))

    :addComponent
    (fn [params]
      (try
        (let [params (-> (decode-params params)
                         (fb/decode-add-component))]
          (-> (swap! state fb/add-component params)
              (get-last-id)))
        (catch :default cause
          (handle-exception cause))))

    :addFileMedia
    (fn [params blob]

      (when-not (instance? js/Blob blob)
        (throw (BuilderError. "validation"
                              "invalid-media"
                              "only Blob instance are soported")))
      (try
        (let [blob (fb/map->BlobWrapper
                    {:size (.-size ^js blob)
                     :mtype (.-type ^js blob)
                     :blob blob})
              params
              (-> (decode-params params)
                  (fb/decode-add-file-media))]

          (-> (swap! state fb/add-file-media params blob)
              (get-last-id)))

        (catch :default cause
          (handle-exception cause))))

    :getMediaAsImage
    (fn [id]
      (let [id (uuid/parse id)]
        (when-let [fmedia (get-in @state [::fb/file-media id])]
          (let [image {:id (get fmedia :id)
                       :width (get fmedia :width)
                       :height (get fmedia :height)
                       :name (get fmedia :name)
                       :mtype (get fmedia :mtype)}]
            (json/->js (d/without-nils image))))))

    :addTokensLib
    (fn [data]
      (try
        (let [tlib (read-multi-set-dtcg data)]
          (swap! state fb/add-tokens-lib tlib)
          nil)
        (catch :default cause
          (handle-exception cause))))

    :addRelation
    (fn [file-id library-id]
      (let [file-id    (uuid/parse file-id)
            library-id (uuid/parse library-id)]
        (if (and file-id library-id)
          (do
            (swap! state update :relations assoc file-id library-id)
            true)
          false)))

    :genId
    (fn []
      (dm/str (uuid/next)))

    :getInternalState
    (fn []
      (json/->js @state))))

(def ^:private schema:context-options
  [:map {:title "ContextOptions"}
   [:referer {:optional true} ::sm/text]])

(def ^:private decode-context-options
  (sm/decoder schema:context-options sm/json-transformer))

(defn create-build-context
  "Create an empty builder state context."
  [options]
  (let [options (some-> options decode-params decode-context-options)
        state   (atom {:options options})
        api     (create-builder-api state)]

    (specify! api
      cljs.core/IDeref
      (-deref [_] @state))))
