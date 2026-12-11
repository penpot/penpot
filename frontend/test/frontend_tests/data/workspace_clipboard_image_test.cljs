;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-clipboard-image-test
  (:require
   [app.common.files.changes :as cpc]
   [app.common.geom.point :as gpt]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as-alias dch]
   [app.main.data.workspace :as dw]
   [app.main.streams :as ms]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.pages :as thp]
   [frontend-tests.helpers.state :as ths]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before thp/reset-idmap!})

(defn- image-metadata
  [mtype & {:as extra}]
  (merge {:width 128 :height 64 :mtype mtype :id (uuid/next)} extra))

(defn- setup-image-file
  [metadata]
  (-> (cthf/sample-file :file1 :page-label :page-1)
      (cths/add-sample-shape :legacy-image :type :image :name "Legacy image" :metadata metadata)))

(defn- collect-commit-changes
  [store]
  (let [commits (atom [])]
    (->> (ptk/input-stream store)
         (rx/filter #(= ::dch/commit-changes (ptk/type %)))
         (rx/tap #(swap! commits conj (.-params %)))
         (rx/subs! (fn [_] nil)))
    commits))

(defn- paste-changes
  [commits]
  (->> @commits
       (mapcat :redo-changes)
       (filter #(= :add-obj (:type %)))))

(defn- ^:async run-paste
  [file & {:keys [images]}]
  (let [page     (cthf/current-page file)
        shape    (cths/get-shape file :legacy-image)
        pdata    (cond-> (thp/simulate-copy-shape #{(:id shape)}
                                                  (:objects page)
                                                  {(:id file) file}
                                                  page file #{} 67)
                   (some? images) (assoc :images images))
        store    (ths/setup-store file)
        commits  (collect-commit-changes store)]

    (rx/push! ms/mouse-position (gpt/point 100 100))

    (await (ths/run-store-promise store [(dw/paste-shapes pdata)]))

    (rx/push! ms/mouse-position nil)

    (let [changes (paste-changes commits)]
      (cpc/check-changes changes)
      (first changes))))

(t/deftest ^:async paste-converts-legacy-image-shape
  (let [metadata (image-metadata "image/png")
        file     (setup-image-file metadata)
        obj      (:obj (await (run-paste file)))]
    (t/is (= :rect (:type obj)))
    (t/is (nil? (:metadata obj)))
    (t/is (= (:id metadata)
             (get-in obj [:fills 0 :fill-image :id])))))

(t/deftest ^:async paste-relinks-image-fill-to-uploaded-media
  (let [metadata (image-metadata "image/jpeg")
        file     (setup-image-file metadata)
        new-id   (uuid/next)
        images   [{:prev-id (:id metadata) :id new-id}]
        obj      (:obj (await (run-paste file :images images)))]
    (t/is (= new-id (get-in obj [:fills 0 :fill-image :id])))))

(t/deftest ^:async paste-keeps-rect-shape-unchanged
  (let [file (-> (cthf/sample-file :file1 :page-label :page-1)
                 (cths/add-sample-shape :legacy-image :name "Plain rect"
                                        :fills (cths/sample-fills-color :fill-color "#B1B2B5")))
        obj  (:obj (await (run-paste file)))]
    (t/is (= :rect (:type obj)))
    (t/is (= 1 (count (:fills obj))))))

(t/deftest ^:async paste-keeps-image-shape-without-mtype
  (let [metadata (image-metadata nil)
        file     (setup-image-file metadata)
        obj      (:obj (await (run-paste file)))]
    (t/is (= :image (:type obj)))
    (t/is (= metadata (:metadata obj)))))

(t/deftest ^:async paste-keeps-image-shape-with-blank-mtype
  (let [metadata (image-metadata "   ")
        file     (setup-image-file metadata)
        obj      (:obj (await (run-paste file)))]
    (t/is (= :image (:type obj)))))

(t/deftest ^:async paste-keeps-image-shape-with-missing-mtype
  (let [metadata (dissoc (image-metadata "image/png") :mtype)
        file     (setup-image-file metadata)
        obj      (:obj (await (run-paste file)))]
    (t/is (= :image (:type obj)))
    (t/is (= metadata (:metadata obj)))))

(t/deftest ^:async paste-keeps-image-shape-with-invalid-name
  (let [metadata (image-metadata "image/png" :name "")
        file     (setup-image-file metadata)
        obj      (:obj (await (run-paste file)))]
    (t/is (= :image (:type obj)))
    (t/is (= metadata (:metadata obj)))))

(t/deftest ^:async paste-relinks-unconverted-image-to-uploaded-media
  (let [metadata (image-metadata "image/png" :name "")
        file     (setup-image-file metadata)
        new-id   (uuid/next)
        images   [{:prev-id (:id metadata) :id new-id}]
        obj      (:obj (await (run-paste file :images images)))]
    (t/is (= :image (:type obj)))
    (t/is (= (assoc metadata :id new-id) (:metadata obj)))))

(t/deftest ^:async paste-keeps-unconverted-image-media-without-remapping
  (let [metadata (image-metadata "image/png" :name "")
        file     (setup-image-file metadata)
        obj      (:obj (await (run-paste file :images [])))]
    (t/is (= :image (:type obj)))
    (t/is (= metadata (:metadata obj)))))

(t/deftest ^:async paste-filters-extra-metadata-keys
  (let [metadata (image-metadata "image/png" :legacy-extra true)
        file     (setup-image-file metadata)
        obj      (:obj (await (run-paste file)))]
    (t/is (= :rect (:type obj)))
    (t/is (nil? (:legacy-extra (get-in obj [:fills 0 :fill-image]))))))
