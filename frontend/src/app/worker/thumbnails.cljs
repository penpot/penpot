;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.worker.thumbnails
  (:require
   ["react-dom/server" :as rds]
   [app.common.geom.rect :as grc]
   [app.common.geom.shapes.bounds :as gsb]
   [app.common.logging :as log]
   [app.common.logic.tokens-propagation :as cltp]
   [app.common.logic.tokens-resolution :as ctr]
   [app.common.render-wasm.wasm :as wasm]
   [app.common.types.color :as cc]
   [app.common.uri :as u]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.fonts :as fonts]
   [app.main.render :as render]
   [app.render-wasm.api :as wasm.api]
   [app.render-wasm.reader-texts :as rtx]
   [app.util.http :as http]
   [app.worker.impl :as impl]
   [app.worker.wasm :as wwasm]
   [beicon.v2.core :as rx]
   [okulary.core :as l]
   [promesa.core :as p]
   [rumext.v2 :as mf]))

(log/set-level! :trace)

(def ^:private ^:const thumbnail-aspect-ratio (/ 2 3))

(defn- handle-response
  [{:keys [body status] :as response}]
  (cond
    (http/success? response)
    (rx/of (:body response))

    (= status 413)
    (rx/throw {:type :validation
               :code :request-body-too-large
               :hint "request body too large"})

    (and (http/client-error? response)
         (map? body))
    (rx/throw body)

    :else
    (rx/throw {:type :unexpected-error
               :code :unhandled-http-response
               :http-status status
               :http-body body})))

(defn- fetch-data-for-thumbnail
  [file-id revn strip-frames-with-thumbnails]
  (let [path    "api/main/methods/get-file-data-for-thumbnail"
        params   {:file-id file-id
                  :revn revn
                  :strip-frames-with-thumbnails strip-frames-with-thumbnails}
        request  {:method :get
                  :uri (u/join cf/public-uri path)
                  :credentials "include"
                  :query params}]
    (->> (http/send! request)
         (rx/map http/conditional-decode-transit)
         (rx/mapcat handle-response))))

(defn correct-page
  "Set the shapes of the thumbnail page to `resolved`, the resolved values of
  their tokens (only the ones that may change the board of the thumbnail
  when the page has one), and its background to its background token.
  `:stale-position-data` keeps the position data its texts lose
  (`cltp/dropped-position-data`)."
  [{:keys [page] :as data} resolved]
  (let [background (cltp/page-background page resolved)
        objects    (cltp/correct-objects page resolved @fonts/fontsdb
                                         :ids (some-> (:thumbnail-frame-id page) vector))
        stale      (cltp/dropped-position-data (:objects page) objects)]
    (-> data
        (assoc-in [:page :objects] objects)
        (cond-> (seq stale) (assoc :stale-position-data stale))
        (cond-> (some? background) (assoc-in [:page :background] background)))))

(defn- layout-texts
  "Observable of `data` with the texts of its page without position data
  laid out by the renderer (`rtx/layout-reader-texts`), in a job of the
  wasm queue unless `queued?`, when it already runs in one."
  [{:keys [page stale-position-data] :as data} queued?]
  (let [objects (:objects page)]
    (if (empty? (rtx/texts-without-position-data objects))
      (rx/of data)
      (let [layout #(->> (rtx/layout-reader-texts @wwasm/module objects stale-position-data)
                         (rx/map (fn [objects] (assoc-in data [:page :objects] objects))))]
        (if queued?
          (layout)
          (wwasm/submit layout))))))

(defn- request-data-for-thumbnail
  "Observable of the data of the thumbnail of the file, with the shapes set
  to the current values of their tokens. The tokens resolve with
  tokenscript when `tokenscript` is true, as in the main thread: the worker
  doesn't have its flags."
  [file-id revn strip-frames-with-thumbnails tokenscript]
  (->> (fetch-data-for-thumbnail file-id revn strip-frames-with-thumbnails)
       (rx/mapcat
        (fn [{:keys [page] :as data}]
          (->> (rx/from (ctr/resolve-page-for-reader page (boolean tokenscript)))
               (rx/map #(correct-page data %)))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SVG RENDERING (LEGACY RENDER)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- render-thumbnail
  [{:keys [page file-id revn] :as params}]
  (try
    (binding [fonts/loaded-hints (l/atom #{})]
      (let [objects  (:objects page)
            frame    (some->> page :thumbnail-frame-id (get objects))
            background-color (:background page)
            element  (if frame
                       (mf/element render/frame-svg #js
                                                     {:objects objects
                                                      :frame frame
                                                      :use-thumbnails true
                                                      :background-color background-color
                                                      :aspect-ratio (/ 2 3)})

                       (mf/element render/page-svg #js
                                                    {:data page
                                                     :use-thumbnails true
                                                     :embed true
                                                     :aspect-ratio (/ 2 3)}))
            data     (rds/renderToStaticMarkup element)]
        {:data data
         :fonts @fonts/loaded-hints
         :file-id file-id
         :revn revn}))
    (catch :default cause
      (js/console.error "unexpected error on rendering thumbnail" cause)
      nil)))

(defmethod impl/handler :thumbnails/generate-for-file
  [{:keys [file-id revn tokenscript] :as message} _]
  (fonts/register-custom-fonts (:custom-fonts message))
  (->> (request-data-for-thumbnail file-id revn true tokenscript)
       (rx/mapcat #(layout-texts % false))
       (rx/map render-thumbnail)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; WASM RENDERING
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- render-thumbnail-with-wasm
  [{:keys [file-id revn width tokenscript] :as _message}]
  (->> (rx/from @wwasm/module)
       (rx/mapcat #(request-data-for-thumbnail file-id revn false tokenscript))
       (rx/mapcat #(layout-texts % true))
       (rx/mapcat
        (fn [{:keys [page] :as _file}]
          (rx/create
           (fn [subs]
             (let [bgcolor (or (:background page) cc/canvas)
                   height  (* width thumbnail-aspect-ratio)
                   canvas  (js/OffscreenCanvas. width height)
                   init?   (wasm.api/init-canvas-context canvas)]
               (if init?
                 (let [objects (:objects page)
                       frame   (some->> page :thumbnail-frame-id (get objects))
                       vbox    (if frame
                                 (-> (gsb/get-object-bounds objects frame)
                                     (grc/fix-aspect-ratio thumbnail-aspect-ratio))
                                 (render/calculate-dimensions objects thumbnail-aspect-ratio))
                       zoom    (/ width (:width vbox))]

                   (reset! wasm/disable-request-render? true)
                   (wasm.api/initialize-viewport
                    objects zoom vbox
                    :background bgcolor
                    :force-sync true
                    :on-render
                    (fn []
                      (if frame
                        (wasm.api/render-sync-shape (:id frame))
                        (wasm.api/render-sync))

                      (->> (.convertToBlob ^js canvas #js {:type "image/png"})
                           (p/fnly (fn [blob cause]
                                     (wasm.api/clear-canvas)
                                     (if cause
                                       (rx/error! subs cause)
                                       (rx/push! subs
                                                 {:blob blob
                                                  :file-id file-id
                                                  :revn revn}))
                                     (rx/end! subs)))))))
                 (rx/error! subs (ex-info "unable to init wasm canvas" {:file-id file-id})))
               nil)))))))

(defmethod impl/handler :thumbnails/generate-for-file-wasm
  [message _]
  (fonts/register-custom-fonts (:custom-fonts message))
  (wwasm/submit (uuid/next) (:file-id message) #(render-thumbnail-with-wasm message)))
