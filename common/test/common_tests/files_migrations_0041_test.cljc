;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files-migrations-0041-test
  (:require
   [app.common.files.migrations :as cfm]
   [app.common.geom.matrix :as gmt]
   [app.common.geom.rect :as grc]
   [app.common.types.file :as ctf]
   [app.common.types.path :as path]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [clojure.test :as t]))

;; ======================================================================
;; 0041-reset-out-of-range-geometry
;; A transform that blew up can leave a shape with geometry far outside
;; the range the file schema accepts (e.g. :x 1.0E13), and then the whole
;; file fails to load. The migration rebuilds the box of such a shape
;; from its valid values and puts the rest back in a visible place.
;; ======================================================================

(def ^:private migration "0041-reset-out-of-range-geometry")

(def ^:private huge-x 1.0035795478641488E13)
(def ^:private huge-width 1.4526722678108398E11)

(defn- make-root
  [children]
  (cts/setup-shape {:id uuid/zero
                    :type :frame
                    :name "Root"
                    :shapes children}))

(defn- make-frame
  [{:keys [id x y width height children]}]
  (-> (cts/setup-shape {:id id :type :frame :name "Board"
                        :x x :y y :width width :height height
                        :frame-id uuid/zero :parent-id uuid/zero})
      (assoc :shapes (vec children))))

(defn- make-text
  [{:keys [id frame-id]}]
  (-> (cts/setup-shape {:id id :type :text :name "Text"
                        :x 10 :y 10574.01 :width 50 :height 20
                        :frame-id frame-id :parent-id frame-id})
      (assoc :position-data [{:x huge-x :y 10574.01 :width 50 :height 20
                              :text "Text"}])))

(defn- blow-up
  "Moves the box of `shape` to the out-of-range values of the report."
  [shape]
  (let [selrect (grc/make-rect huge-x (:y shape) huge-width (:height shape))]
    (assoc shape
           :x huge-x
           :width huge-width
           :selrect selrect
           :points (grc/rect->points selrect))))

(defn- page-data
  [page-id objects]
  {:pages-index {page-id {:id page-id :objects objects}}})

(defn- migrate-objects
  [page-id objects]
  (-> (page-data page-id objects)
      (cfm/migrate-data migration)
      (get-in [:pages-index page-id :objects])))

(defn- coherent-box?
  [shape]
  (let [selrect (grc/make-rect (:x shape) (:y shape) (:width shape) (:height shape))]
    (and (= selrect (:selrect shape))
         (= (grc/rect->points selrect) (:points shape)))))

(t/deftest resets-a-text-inside-a-valid-board
  (let [page-id  (uuid/next)
        frame-id (uuid/next)
        text-id  (uuid/next)
        frame    (make-frame {:id frame-id :x 300 :y 400 :width 500 :height 500
                              :children [text-id]})
        text     (blow-up (make-text {:id text-id :frame-id frame-id}))
        objects  (migrate-objects page-id {uuid/zero (make-root [frame-id])
                                           frame-id  frame
                                           text-id   text})
        text'    (get objects text-id)]

    (t/is (= 300 (:x text')) "the out-of-range x moves to the board x")
    (t/is (= 10574.01 (:y text')) "the valid y is kept")
    (t/is (= 100 (:width text')) "the out-of-range width gets a default")
    (t/is (= 20 (:height text')) "the valid height is kept")
    (t/is (coherent-box? text') "selrect and points match the new box")
    (t/is (= (gmt/matrix) (:transform text')) "the transform is reset")
    (t/is (not (contains? text' :position-data))
          "the position data is dropped so the text is laid out again")
    (t/is (cts/valid-shape? text') "the repaired text passes the schema")
    (t/is (= frame (get objects frame-id)) "the valid board is left alone")))

(t/deftest resets-a-board-and-its-text-to-the-origin
  (let [page-id  (uuid/next)
        frame-id (uuid/next)
        text-id  (uuid/next)
        frame    (blow-up (make-frame {:id frame-id :x 300 :y 400 :width 500 :height 500
                                       :children [text-id]}))
        text     (blow-up (make-text {:id text-id :frame-id frame-id}))
        objects  (migrate-objects page-id {uuid/zero (make-root [frame-id])
                                           frame-id  frame
                                           text-id   text})
        frame'   (get objects frame-id)
        text'    (get objects text-id)]

    (t/is (= [0 400 100 500]
             ((juxt :x :y :width :height) frame'))
          "the board at the root moves to the root origin")
    (t/is (coherent-box? frame') "the board box is coherent")
    (t/is (= [text-id] (:shapes frame')) "the board keeps its children")
    (t/is (cts/valid-shape? frame') "the repaired board passes the schema")
    (t/is (= 0 (:x text'))
          "a text whose board is also out of range moves to 0")
    (t/is (cts/valid-shape? text') "the repaired text passes the schema")))

(t/deftest leaves-valid-shapes-alone
  (let [page-id  (uuid/next)
        frame-id (uuid/next)
        text-id  (uuid/next)
        data     (page-data page-id
                            {uuid/zero (make-root [frame-id])
                             frame-id  (make-frame {:id frame-id :x 300 :y 400
                                                    :width 500 :height 500
                                                    :children [text-id]})
                             text-id   (make-text {:id text-id :frame-id frame-id})})]

    (t/is (= data (cfm/migrate-data data migration))
          "a page without out-of-range geometry is not modified")))

(t/deftest leaves-paths-alone
  (let [page-id (uuid/next)
        path-id (uuid/next)
        content (path/content [{:command :move-to :params {:x 0 :y 0}}
                               {:command :line-to :params {:x 10 :y 10}}])
        shape   (-> (cts/setup-shape {:id path-id :type :path :name "Path"
                                      :content content
                                      :frame-id uuid/zero :parent-id uuid/zero})
                    (assoc :x huge-x))
        data    (page-data page-id {uuid/zero (make-root [path-id])
                                    path-id   shape})]

    (t/is (= data (cfm/migrate-data data migration))
          "paths derive their box from their content and are not touched")))

(t/deftest repairs-the-shapes-of-a-component
  (let [component-id (uuid/next)
        frame-id     (uuid/next)
        frame        (blow-up (make-frame {:id frame-id :x 300 :y 400 :width 500 :height 500}))
        data         {:components {component-id {:id component-id
                                                 :objects {uuid/zero (make-root [frame-id])
                                                           frame-id  frame}}}}
        migrated     (cfm/migrate-data data migration)]

    (t/is (= 0 (get-in migrated [:components component-id :objects frame-id :x]))
          "the out-of-range board of a component is reset")))

(t/deftest file-with-out-of-range-geometry-passes-the-whole-migration
  (let [file-id  (uuid/next)
        page-id  (uuid/next)
        frame-id (uuid/next)
        text-id  (uuid/next)
        data     (-> (ctf/make-file-data file-id page-id)
                     (assoc-in [:pages-index page-id :objects uuid/zero]
                               (make-root [frame-id]))
                     (assoc-in [:pages-index page-id :objects frame-id]
                               (blow-up (make-frame {:id frame-id :x 300 :y 400
                                                     :width 500 :height 500
                                                     :children [text-id]})))
                     (assoc-in [:pages-index page-id :objects text-id]
                               (blow-up (make-text {:id text-id :frame-id frame-id}))))
        file     {:id file-id
                  :data data
                  :migrations (disj cfm/available-migrations migration)}]

    (t/is (thrown? #?(:clj Exception :cljs js/Error) (ctf/check-file-data data))
          "the file data fails the schema before the migration")

    (let [migrated (cfm/migrate-file file {})]
      (t/is (contains? (:migrations migrated) migration)
            "the migration is recorded as applied")
      (t/is (= 0 (get-in migrated [:data :pages-index page-id :objects frame-id :x]))
            "the board is repaired in the migrated file"))))
