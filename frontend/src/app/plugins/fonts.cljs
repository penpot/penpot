;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.plugins.fonts
  (:require
   [app.common.data :as d]
   [app.main.data.workspace.texts :as dwt]
   [app.main.fonts :as fonts]
   [app.main.store :as st]
   [app.plugins.format :as format]
   [app.plugins.register :as r]
   [app.plugins.shape :as shape]
   [app.plugins.text :as text]
   [app.plugins.utils :as u]
   [app.util.object :as obj]
   [cuerdas.core :as str]))

(defn font-variant-proxy? [p]
  (obj/type-of? p "FontVariantProxy"))

(defn font-variant-proxy [font-id name id weight style]
  (obj/reify {:name "FontVariantProxy"}
    :$font-id {:enumerable false :get (constantly font-id)}
    :name {:get (fn [] name)}
    :fontVariantId {:get (fn [] id)}
    :fontWeight {:get (fn [] weight)}
    :fontStyle {:get (fn [] style)}))

(defn font-proxy? [p]
  (obj/type-of? p "FontProxy"))

(defn font-proxy
  [plugin-id {:keys [id family name variants] :as font}]
  (when (some? font)
    (let [default-variant (fonts/get-default-variant font)]
      (obj/reify {:name "FontProxy"}
        :name {:get (fn [] name)}
        :fontId {:get (fn [] id)}
        :fontFamily {:get (fn [] family)}
        :fontStyle {:get (fn [] (:style default-variant))}
        :fontVariantId {:get (fn [] (:id default-variant))}
        :fontWeight {:get (fn [] (:weight default-variant))}

        :variants
        {:get
         (fn []
           (format/format-array
            (fn [{variant-id :id :keys [name style weight]}]
              (font-variant-proxy id name variant-id weight style))
            variants))}

        :applyToText
        (fn [text variant]
          (cond
            (not (shape/shape-proxy? text))
            (u/not-valid plugin-id :applyToText text)

            (not (r/check-permission (obj/get text "$plugin") "content:write"))
            (u/not-valid plugin-id :applyToText "Plugin doesn't have 'content:write' permission")

            (not (u/page-active? (obj/get text "$page")))
            (u/not-valid plugin-id :applyToText "Cannot modify a page that is not currently active")

            (and (some? variant)
                 (or (not (font-variant-proxy? variant))
                     (not= id (obj/get variant "$font-id"))))
            (u/not-valid plugin-id :applyToText variant)

            :else
            (let [text-id (obj/get text "$id")
                  values {:font-id id
                          :font-family family
                          :font-style (d/nilv (obj/get variant "fontStyle") (:style default-variant))
                          :font-variant-id (d/nilv (obj/get variant "fontVariantId") (:id default-variant))
                          :font-weight (d/nilv (obj/get variant "fontWeight") (:weight default-variant))}]
              (st/emit! (dwt/update-attrs text-id values)))))

        :applyToRange
        (fn [range variant]
          (cond
            (not (text/text-range-proxy? range))
            (u/not-valid plugin-id :applyToRange range)

            (not (r/check-permission (obj/get range "$plugin") "content:write"))
            (u/not-valid plugin-id :applyToRange "Plugin doesn't have 'content:write' permission")

            (not (u/page-active? (obj/get range "$page")))
            (u/not-valid plugin-id :applyToRange "Cannot modify a page that is not currently active")

            (and (some? variant)
                 (or (not (font-variant-proxy? variant))
                     (not= id (obj/get variant "$font-id"))))
            (u/not-valid plugin-id :applyToRange variant)

            :else
            (let [range-id (obj/get range "$id")
                  start (obj/get range "$start")
                  end   (obj/get range "$end")
                  values {:font-id id
                          :font-family family
                          :font-style (d/nilv (obj/get variant "fontStyle") (:style default-variant))
                          :font-variant-id (d/nilv (obj/get variant "fontVariantId") (:id default-variant))
                          :font-weight (d/nilv (obj/get variant "fontWeight") (:weight default-variant))}]
              (st/emit! (dwt/update-text-range range-id start end values)))))))))

;; The catalog has longer names that contain shorter ones ("Inter Tight" and
;; "Inter", "Roboto Mono" and "Roboto"), and its order is not defined, so the
;; first partial match is not the font that was asked for.
(defn- find-font
  "The font whose `attr` equals `value`, ignoring case; without one, the first
  font whose `attr` contains it."
  [attr value]
  (let [value (str/lower value)
        fonts (vals @fonts/fontsdb)]
    (or (d/seek #(= (str/lower (get % attr)) value) fonts)
        (d/seek #(str/includes? (str/lower (get % attr)) value) fonts))))

(defn fonts-subcontext
  [plugin-id]
  (obj/reify {:name "PenpotFontsSubcontext"}
    :$plugin {:name "" :enumerable false :get (constantly plugin-id)}

    :all
    {:get
     (fn []
       (format/format-array
        (partial font-proxy plugin-id)
        (vals @fonts/fontsdb)))}

    :findById
    (fn [id]
      (cond
        (not (string? id))
        (u/not-valid plugin-id :findbyId id)

        :else
        (font-proxy plugin-id (find-font :id id))))

    :findByName
    (fn [name]
      (cond
        (not (string? name))
        (u/not-valid plugin-id :findByName name)

        :else
        (font-proxy plugin-id (find-font :name name))))

    :findAllById
    (fn [id]
      (cond
        (not (string? id))
        (u/not-valid plugin-id :findAllById name)

        :else
        (format/format-array
         (fn [font]
           (when (str/includes? (str/lower (:id font)) (str/lower id))
             (font-proxy plugin-id font)))
         (vals @fonts/fontsdb))))

    :findAllByName
    (fn [name]
      (cond
        (not (string? name))
        (u/not-valid plugin-id :findAllByName name)

        :else
        (format/format-array
         (fn [font]
           (when (str/includes? (str/lower (:name font)) (str/lower name))
             (font-proxy plugin-id font)))
         (vals @fonts/fontsdb))))))
