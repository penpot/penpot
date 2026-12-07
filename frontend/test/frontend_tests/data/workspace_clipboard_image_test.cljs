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

(defn- run-paste
  [file metadata done assert-fn & {:keys [images]}]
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
    (ths/run-store
     store done
     [(dw/paste-shapes pdata)]
     (fn [new-state]
       (let [changes (paste-changes commits)]
         (rx/push! ms/mouse-position nil)
         (cpc/check-changes changes)
         (assert-fn (first changes) new-state))))))

(t/deftest paste-converts-legacy-image-shape
  (t/async
    done
    (let [metadata (image-metadata "image/png")
          file     (setup-image-file metadata)]
      (run-paste
       file metadata done
       (fn [change _state]
         (let [obj (:obj change)]
           (t/is (= :rect (:type obj)))
           (t/is (nil? (:metadata obj)))
           (t/is (= (:id metadata)
                    (get-in obj [:fills 0 :fill-image :id])))))))))

(t/deftest paste-relinks-image-fill-to-uploaded-media
  (t/async
    done
    (let [metadata (image-metadata "image/jpeg")
          file     (setup-image-file metadata)
          new-id   (uuid/next)]
      (run-paste
       file metadata done
       (fn [change _state]
         (t/is (= new-id (get-in (:obj change) [:fills 0 :fill-image :id]))))
       :images [{:prev-id (:id metadata) :id new-id}]))))

(t/deftest paste-keeps-rect-shape-unchanged
  (t/async
    done
    (let [file (-> (cthf/sample-file :file1 :page-label :page-1)
                   (cths/add-sample-shape :legacy-image :name "Plain rect"
                                          :fills (cths/sample-fills-color :fill-color "#B1B2B5")))]
      (run-paste
       file nil done
       (fn [change _state]
         (t/is (= :rect (:type (:obj change))))
         (t/is (= 1 (count (:fills (:obj change))))))))))

(t/deftest paste-keeps-image-shape-without-mtype
  (t/async
    done
    (let [metadata (image-metadata nil)
          file     (setup-image-file metadata)]
      (run-paste
       file metadata done
       (fn [change _state]
         (t/is (= :image (:type (:obj change))))
         (t/is (= metadata (:metadata (:obj change)))))))))

(t/deftest paste-keeps-image-shape-with-blank-mtype
  (t/async
    done
    (let [metadata (image-metadata "   ")
          file     (setup-image-file metadata)]
      (run-paste
       file metadata done
       (fn [change _state]
         (t/is (= :image (:type (:obj change)))))))))

(t/deftest paste-keeps-image-shape-with-missing-mtype
  (t/async
    done
    (let [metadata (dissoc (image-metadata "image/png") :mtype)
          file     (setup-image-file metadata)]
      (run-paste
       file metadata done
       (fn [change _state]
         (t/is (= :image (:type (:obj change))))
         (t/is (= metadata (:metadata (:obj change)))))))))

(t/deftest paste-keeps-image-shape-with-invalid-name
  (t/async
    done
    (let [metadata (image-metadata "image/png" :name "")
          file     (setup-image-file metadata)]
      (run-paste
       file metadata done
       (fn [change _state]
         (let [obj (:obj change)]
           (t/is (= :image (:type obj)))
           (t/is (= metadata (:metadata obj)))))))))

(t/deftest paste-relinks-unconverted-image-to-uploaded-media
  (t/async
    done
    (let [metadata (image-metadata "image/png" :name "")
          file     (setup-image-file metadata)
          new-id   (uuid/next)]
      (run-paste
       file metadata done
       (fn [change _state]
         (let [obj (:obj change)]
           (t/is (= :image (:type obj)))
           (t/is (= (assoc metadata :id new-id) (:metadata obj)))))
       :images [{:prev-id (:id metadata) :id new-id}]))))

(t/deftest paste-keeps-unconverted-image-media-without-remapping
  (t/async
    done
    (let [metadata (image-metadata "image/png" :name "")
          file     (setup-image-file metadata)]
      (run-paste
       file metadata done
       (fn [change _state]
         (let [obj (:obj change)]
           (t/is (= :image (:type obj)))
           (t/is (= metadata (:metadata obj)))))
       :images []))))

(t/deftest paste-filters-extra-metadata-keys
  (t/async
    done
    (let [metadata (image-metadata "image/png" :legacy-extra true)
          file     (setup-image-file metadata)]
      (run-paste
       file metadata done
       (fn [change _state]
         (let [obj (:obj change)]
           (t/is (= :rect (:type obj)))
           (t/is (nil? (:legacy-extra (get-in obj [:fills 0 :fill-image]))))))))))
