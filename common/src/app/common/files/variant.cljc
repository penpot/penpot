;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL
(ns app.common.files.variant
  (:require
   [app.common.data.macros :as dm]
   [app.common.files.changes-builder :as pcb]
   [app.common.path-names :as cpn]
   [app.common.types.component :as ctk]
   [app.common.types.components-list :as ctkl]
   [app.common.types.variant :as ctv]))

(defn find-variant-components
  "Find the components that belong to the variant container identified by `variant-id`,
   preserving the order defined by the container's shapes.

   Example return:
   (<component1> <component2> ...)"
  ([data variant-id]
   (let [page-id (->> data
                      :components
                      vals
                      (filter #(= (:variant-id %) variant-id))
                      first
                      :main-instance-page)
         objects (dm/get-in data [:pages-index page-id :objects])]
     (find-variant-components data objects variant-id)))
  ([data objects variant-id]
   (assert (or (uuid? variant-id) (nil? variant-id)))
   ;; We can't simply filter components, because we need to maintain the order
   (let [container (get objects variant-id)]
     (if (ctv/variant-container? container)
       (->> (:shapes container)
            (map #(dm/get-in objects [% :component-id]))
            (map #(ctkl/get-component data % true))
            reverse)
       []))))

(defn collect-variant-properties
  "Map of component-id → variant-properties for clipboard copy.
   Variant container: every related component. Variant main: that
   component only. Anything else: empty map."
  [data objects shape]
  (cond
    (ctk/is-variant-container? shape)
    (into {}
          (map (juxt :id :variant-properties))
          (find-variant-components data objects (:id shape)))

    (ctk/is-variant-main? shape)
    (if-let [component (ctkl/get-component data (:component-id shape) true)]
      {(:id component) (:variant-properties component)}
      {})

    :else
    {}))

(defn extract-properties-names
  "Get the names of the properties of the component of which this shape
   is main instance."
  [data main-instance]
  (if (and (ctk/main-instance? main-instance)
           (ctv/variant-shape? main-instance))
    (->> main-instance
         (#(ctkl/get-component data (:component-id %) true))
         :variant-properties
         (map :name))
    []))

(defn extract-properties-values
  "Get a map of variant property names to their distinct possible values,
   collected from all components that belong to the variant container.

   Example return:
   [{:name 'Property 1' :value ('Value1' 'Value2')}]"
  [data objects variant-id]
  (assert (or (uuid? variant-id) (nil? variant-id)))
  (->> (find-variant-components data objects variant-id)
       (mapcat :variant-properties)
       (ctv/group-properties-by-name)
       (mapv (fn [[k v]]
               (let [mdata (reduce merge {} (map meta v))]
                 (with-meta {:name k
                             :value (->> v (map :value) distinct)}
                   mdata))))))

(defn- get-variant-mains
  "Return the ids of the main instance shapes of the variant this component belongs to,
   in the order they appear in the container.

   Example return:
   [<main-shape-a-id> <main-shape-b-id>]"
  [data component]
  (assert (ctv/valid-variant-component? component) "expected valid component variant")
  (when-let [variant-id (:variant-id component)]
    (let [page-id (:main-instance-page component)
          objects (-> (dm/get-in data [:pages-index page-id])
                      (get :objects))]
      (dm/get-in objects [variant-id :shapes]))))

(defn is-secondary-variant?
  "Return true if the component is a secondary variant in its variant container.
   The primary variant is the last one in the container's children list.
   Return false if the component is the primary variant or if it's not part of a variant."
  [data component]
  (let [shapes (get-variant-mains data component)]
    (and (seq shapes)
         (not= (:main-instance-id component) (last shapes)))))

(defn generate-detach-variant
  "Add to `changes` the edits that turn the variant main `shape` into a
   plain component main named `new-name`: drop the variant fields from the
   shape and its component, and take the component's path and name from
   `new-name`."
  [changes shape new-name]
  (let [[cpath cname] (cpn/split-group-name new-name)]
    (-> changes
        (pcb/update-component (:component-id shape)
                              #(-> (dissoc % :variant-id :variant-properties)
                                   (assoc :name cname :path cpath))
                              {:apply-changes-local-library? true})
        (pcb/update-shapes [(:id shape)]
                           #(-> (dissoc % :variant-id :variant-name)
                                (assoc :name new-name))))))

(defn get-primary-variant
  "Return the main instance of the primary variant (the last one) in the variant container."
  [data component]
  (when component
    (let [page-id (:main-instance-page component)
          objects (-> (dm/get-in data [:pages-index page-id])
                      (get :objects))]
      (->> (get-variant-mains data component)
           peek
           (get objects)))))

(defn get-primary-component
  [data component-id]
  (when-let [component (ctkl/get-component data component-id)]
    (if (ctk/is-variant? component)
      (->> component
           (get-primary-variant data)
           :component-id
           (ctkl/get-component data))
      component)))

(defn- variant-main-shape-path
  "Path in file data to the main shape of `component`: inside the
   component `:objects` when it is deleted, or on its page. Nil when the
   component has no main."
  [component]
  (let [main-id (:main-instance-id component)
        page-id (:main-instance-page component)]
    (cond
      (and (:deleted component) main-id)
      [:components (:id component) :objects main-id]

      (and page-id main-id)
      [:pages-index page-id :objects main-id]

      :else
      nil)))

(defn get-variant-main-shape
  "Return the main shape map for `component`, or nil when it is absent."
  [data component]
  (some->> (variant-main-shape-path component)
           (get-in data)))

(defn variant-main-label-changed?
  "True when the main shape exists and its :variant-name is not
   `properties-to-name` of `props`."
  [data component props]
  (let [shape (get-variant-main-shape data component)]
    (and (map? shape)
         (not= (ctv/properties-to-name props)
               (:variant-name shape)))))

(defn variant-props-changed?
  "True when the stored `:variant-properties` of `component` differ from
   `props`. A missing property list counts as empty."
  [component props]
  (not= (vec (or (:variant-properties component) []))
        (vec props)))

(defn- qualifying-variant-member
  [data objects container child-id]
  (when-let [child (get objects child-id)]
    (let [component (get-in data [:components (:component-id child)])]
      (when (and (ctk/is-variant? child)
                 (= (:id container) (:variant-id child))
                 (some? component)
                 (= (:id container) (:variant-id component)))
        {:component    component
         :component-id (:id component)}))))

(defn qualifying-variant-members
  "Return qualifying members of `container` in `:shapes` order.
   Each member is {:component component :component-id id}."
  [data objects container]
  (into []
        (keep #(qualifying-variant-member data objects container %))
        (:shapes container)))

(defn update-variant-properties
  "Apply `f` to the `:variant-properties` of `component` and write the
   result to `data`. Also refresh the `:variant-name` of its main shape
   when it no longer matches. Return `data` unchanged when nothing differs."
  [data component f]
  (let [old-props (vec (or (:variant-properties component) []))
        props     (f old-props)
        data      (if (= old-props props)
                    data
                    (assoc-in data [:components (:id component) :variant-properties] props))]
    (if (variant-main-label-changed? data component props)
      (assoc-in data
                (conj (variant-main-shape-path component) :variant-name)
                (ctv/properties-to-name props))
      data)))

(defn get-variant-members-props
  "Return the qualifying members of `container` in layers-panel order
   (top first, the reverse of `:shapes`). Each member also gets `:props`,
   its vector in the result of `f` over all their property vectors. `f`
   takes and returns a vector of property vectors."
  [data objects container f]
  (let [members   (vec (rseq (qualifying-variant-members data objects container)))
        props-seq (f (mapv #(vec (or (get-in % [:component :variant-properties]) []))
                           members))]
    (mapv #(assoc %1 :props %2) members props-seq)))

(defn update-variant-container-properties
  "Apply `f` to the property vectors of the members of `container`, in
   layers-panel order, and write each result with
   `update-variant-properties`. See `get-variant-members-props`."
  [data objects container f]
  (reduce (fn [data {:keys [component props]}]
            (update-variant-properties data component (constantly props)))
          data
          (get-variant-members-props data objects container f)))

(defn sanitize-variant-component
  "Sanitize the properties of one variant component on its own."
  [data component]
  (update-variant-properties data component ctv/sanitize-properties))

(defn sanitize-variant-container
  "Sanitize the properties of every member of `container` as one set."
  [data objects container]
  (update-variant-container-properties data objects container ctv/sanitize-properties-set))
