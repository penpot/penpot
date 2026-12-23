;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.types.typography
  (:require
   [app.common.data :as d]
   [app.common.schema :as sm]
   [app.common.time :as-alias ct]
   [app.common.types.plugins :as ctpg]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [cuerdas.core :as str]))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SCHEMA
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def schema:typography
  [:map {:title "Typography"}
   [:id ::sm/uuid]
   [:name :string]
   [:font-id :string]
   [:font-family :string]
   [:font-variant-id :string]
   [:font-size :string]
   [:font-weight :string]
   [:font-style :string]
   [:line-height :string]
   [:letter-spacing :string]
   [:text-transform :string]
   [:modified-at {:optional true} ::ct/inst]
   [:path {:optional true} [:maybe :string]]
   [:plugin-data {:optional true} ctpg/schema:plugin-data]])

(def check-typography
  (sm/check-fn schema:typography))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; HELPERS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn make-typography
  [{:keys [id name path font-id font-family font-variant-id font-size
           font-weight font-style line-height letter-spacing text-transform]}]
  (-> {:id (or id (uuid/next))
       :name (or name "Typography 1")
       :path path
       :font-id (or font-id "sourcesanspro")
       :font-family (or font-family "sourcesanspro")
       :font-variant-id (or font-variant-id "regular")
       :font-size (or font-size "14")
       :font-weight (or font-weight "480")
       :font-style (or font-style "normal")
       :line-height (or line-height "1.2")
       :letter-spacing (or letter-spacing "0")
       :text-transform (or text-transform "none")}
      (d/without-nils)))


;; FIXME: this function should not be here it belongs to shape and not typography
(defn uses-library-typographies?
  "Check if the shape uses any typography in the given library."
  [shape library-id]
  (and (= (:type shape) :text)
       (->> shape
            :content
            ;; Check if any node in the content has a reference for the library
            (txt/node-seq
             #(and (some? (:typography-ref-id %))
                   (= (:typography-ref-file %) library-id))))))

;; FIXME: this function should not be here it belongs to shape and not typography
(defn uses-library-typography?
  "Check if the shape uses the given library typography."
  [shape library-id typography-id]
  (and (= (:type shape) :text)
       (->> shape
            :content
            ;; Check if any node in the content has a reference for the library
            (txt/node-seq
             #(and (= (:typography-ref-id %) typography-id)
                   (= (:typography-ref-file %) library-id))))))

(defn remap-typographies
  "Change the shape so that any use of the given typography now points to
  the given library."
  [shape library-id typography]
  (let [remap-typography #(assoc % :typography-ref-file library-id)]

    (update shape :content
            (fn [content]
              (txt/transform-nodes #(= (:typography-ref-id %) (:id typography))
                                   remap-typography
                                   content)))))

(defn remove-typography-from-node
  "Remove the typography reference from a node."
  [node]
  (dissoc node :typography-ref-file :typography-ref-id))

(defn remove-external-typographies
  "Change the shape so that any use of a typography that isn't available
  in the given file-id or set of libraries now is removed"
  [shape valid-file-ids]
  (update shape :content
          (fn [content]
            (txt/transform-nodes #(not (contains? valid-file-ids (:typography-ref-file %)))
                                 remove-typography-from-node
                                 content))))

(defn find-font-family
  "Case insensitive lookup in `fonts` (a collection of fonts) by family,
  then by display name: the built-in font has family `sourcesanspro` but
  name `Source Sans Pro`, which is what users type in a font family token."
  [fonts family]
  (let [family (str/lower family)]
    (or (d/seek #(= family (str/lower (:family %))) fonts)
        (d/seek #(= family (some-> (:name %) str/lower)) fonts))))

(defn closest-variant
  "The variant of `variants` closest to `target-weight`, preferring
  `target-style`. When exactly between two weights, the higher one."
  [variants target-weight target-style]
  (when-let [target-weight (d/parse-integer target-weight)]
    (let [result
          (reduce
           (fn [closest-match variant]
             (let [weight (d/parse-integer (:weight variant))
                   distance (abs (- target-weight weight))
                   matches-style? (= target-style (:style variant))
                   current {:variant variant
                            :weight weight
                            :distance distance}]
               (cond
                 ;; Exact match found
                 (and (zero? distance)
                      (if target-style matches-style? true))
                 (reduced current)

                 (nil? closest-match) current

                 ;; Update best match if this variant is closer or equal distance but higher weight
                 (or (< distance (:distance closest-match))
                     (and (= distance (:distance closest-match))
                          (> weight (:weight closest-match))))
                 current

                 ;; Same weight as the `closest-match` but the style matches `target-style`
                 (and (= weight (:weight closest-match)) matches-style?)
                 current

                 :else
                 closest-match)))
           nil
           variants)]
      (:variant result))))
