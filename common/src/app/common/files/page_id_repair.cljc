;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.common.files.page-id-repair
  (:require
   #?(:cljs [goog.crypt :as crypt])
   #?(:cljs [goog.crypt.Sha256])
   [app.common.data :as d]
   [app.common.types.page :as ctp]
   [app.common.uuid :as uuid])
  #?(:clj
     (:import
      java.nio.charset.StandardCharsets
      java.security.MessageDigest
      java.util.HexFormat)))

(defn- digest
  [text]
  #?(:clj
     (let [hash (.digest (MessageDigest/getInstance "SHA-256")
                         (.getBytes ^String text StandardCharsets/UTF_8))]
       (.formatHex (HexFormat/of) hash))
     :cljs
     (let [hash (goog.crypt.Sha256.)]
       (.update hash (crypt/stringToUtf8ByteArray text))
       (crypt/byteArrayToHex (.digest hash)))))

(defn- get-unused-id
  [file-id purpose occupied]
  ;; A read-only open and a persisted repair must agree on the new identity.
  (loop [attempt 0]
    (let [hex (digest (str "penpot/nil-page/" file-id "/" purpose "/" attempt))
          id  (uuid/uuid (str (subs hex 0 8) "-" (subs hex 8 12) "-8" (subs hex 13 16)
                              "-8" (subs hex 17 20) "-" (subs hex 20 32)))]
      (if (contains? occupied id)
        (recur (inc attempt))
        id))))

(defn- canonical-value
  [value]
  ;; Read, save and snapshot preview can expose the same objects through
  ;; different map implementations and iteration orders.
  (cond
    (map? value)
    [:map (->> value
               (map (fn [[k v]] [(canonical-value k) (canonical-value v)]))
               (sort-by (comp pr-str first))
               (vec))]

    (set? value)
    [:set (->> value (map canonical-value) (sort-by pr-str) (vec))]

    (sequential? value)
    [:seq (mapv canonical-value value)]

    :else value))

(defn- discardable-page?
  [page]
  (or (nil? page)
      (and (map? page)
           (or (empty? page)
               (and (= 1 (count page))
                    (map? (:objects page))
                    (zero? (count (:objects page))))))))

(defn- recover-object
  [objects file-id]
  (if (contains? objects nil)
    (let [shape   (get objects nil)
          objects (dissoc objects nil)]
      (if (nil? shape)
        objects
        (let [id    (:id shape)
              id    (if (and (uuid? id) (not (contains? objects id)))
                      id
                      (get-unused-id file-id "object" objects))
              shape (cond-> (assoc shape :id id)
                      (nil? (:parent-id shape)) (assoc :parent-id uuid/zero)
                      (nil? (:frame-id shape)) (assoc :frame-id uuid/zero))
              parent-id (:parent-id shape)]
          (cond-> (assoc objects id shape)
            (and (not= id parent-id) (contains? objects parent-id))
            (update-in [parent-id :shapes]
                       (fn [ids]
                         (into [] (comp (map #(if (nil? %) id %)) (distinct))
                               (conj (vec ids) id))))))))
    objects))

(defn- recover-page
  [page file-id id]
  (let [objects (recover-object (or (:objects page) {}) file-id)
        objects (d/update-vals objects
                               (fn [shape]
                                 (d/update-when shape :page-id
                                                #(if (or (nil? %) (= (:id page) %)) id %))))
        objects (if (contains? objects uuid/zero)
                  objects
                  (assoc objects uuid/zero (ctp/make-root-shape objects)))]
    (cond-> (assoc page :id id :objects objects)
      (nil? (:name page)) (assoc :name "Recovered page"))))

(defn- get-page-order
  [pages pages-index recovered-ids]
  (let [unlisted-recovered (remove (set pages) recovered-ids)
        gap-id             (when (and (= 1 (count unlisted-recovered))
                                      (= 1 (count (filter #(nil? (first %)) (partition-by nil? pages)))))
                             (first unlisted-recovered))
        ordered            (into []
                                 (comp (map #(if (nil? %) gap-id %))
                                       (filter #(and (uuid? %) (contains? pages-index %)))
                                       (distinct))
                                 pages)
        listed             (set ordered)
        ordered            (into ordered
                                 (comp (remove listed) (remove recovered-ids) (filter uuid?))
                                 (sort-by str (keys pages-index)))]
    (into ordered (remove #{gap-id}) (sort-by str unlisted-recovered))))

(defn- relink-main-instances
  [data file-id recovered-ids]
  (let [pages-index (:pages-index data)]
    (d/update-when data :components d/update-vals
                   (fn [{:keys [id main-instance-page main-instance-id deleted] :as component}]
                     (if (or deleted (not (uuid? main-instance-id)))
                       component
                       (let [main-at?      (fn [pid]
                                             (let [shape (get-in pages-index [pid :objects main-instance-id])]
                                               (and (= main-instance-id (:id shape))
                                                    (true? (:main-instance shape))
                                                    (= id (:component-id shape))
                                                    (= file-id (:component-file shape)))))
                             recovered-id (d/seek main-at? recovered-ids)]
                         ;; A valid current destination on another page also counts as a match.
                         (if (and recovered-id
                                  (not= recovered-id main-instance-page)
                                  (not-any? #(and (not= recovered-id %) (main-at? %)) (keys pages-index)))
                           (assoc component :main-instance-page recovered-id)
                           component)))))))

(defn repair
  "Recover page data before any legacy migration can discard nil entries."
  [{:keys [pages pages-index] :as data} file-id reserved-page-ids]
  (let [missing-ids (into #{}
                          (keep (fn [[pid page]]
                                  (when (and (uuid? pid) (map? page) (nil? (:id page)))
                                    pid)))
                          pages-index)]
    (if (or (some nil? pages) (contains? pages-index nil) (seq missing-ids)
            (and (empty? pages) (empty? pages-index)))
      (let [orphan        (get pages-index nil)
            pages-index   (reduce (fn [index pid]
                                    (update index pid recover-page file-id pid))
                                  (dissoc pages-index nil) missing-ids)
            claimed       (into (set (keys pages-index)) (keep :id) (vals pages-index))
            occupied      (conj (into claimed pages) (:id orphan))
            recovered     (when-not (discardable-page? orphan)
                            ;; A UUID claimed only by the orphan cannot prove
                            ;; which historical page its share grants refer to.
                            (let [pid (get-unused-id file-id
                                                     (digest (pr-str (canonical-value orphan)))
                                                     (into occupied (some-> reserved-page-ids deref)))]
                              (recover-page orphan file-id pid)))
            pages-index   (cond-> pages-index
                            recovered (assoc (:id recovered) recovered))
            recovered-ids (cond-> missing-ids
                            recovered (conj (:id recovered)))
            order         (get-page-order pages pages-index recovered-ids)]
        (if (seq order)
          (cond-> (assoc data :pages order :pages-index pages-index)
            (seq recovered-ids) (relink-main-instances file-id recovered-ids))
          (let [pid (get-unused-id file-id "default-page" (into occupied (some-> reserved-page-ids deref)))]
            (assoc data :pages [pid] :pages-index
                   (assoc pages-index pid (ctp/make-empty-page {:id pid}))))))
      data)))
