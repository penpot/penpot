;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.files-migrations-middle-replay-test
  (:require
   [app.common.files.change-patches :as patches]
   [app.common.files.migrations :as cfm]
   [app.common.files.revision-replay :as replay]
   [app.common.transit :as transit]
   [app.common.types.file :as ctf]
   [app.common.types.shape :as cts]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [clojure.datafy :refer [datafy]]
   [clojure.test :as t]))

(defn- make-base
  [steps]
  (ctf/make-file {:name "Historical file" :migrations (apply disj cfm/available-migrations steps)}))

(defn- replay-with-transit
  [base redo]
  (->> {:commits [{:redo-changes redo}]}
       (transit/encode-str)
       (transit/decode-str)
       (replay/apply-revision base)))

(defn- unexpected-call
  [& _]
  (throw (ex-info "Revision replay must use the recorded effect" {})))

(t/deftest token-migration-redo-retains-typed-status-order-and-the-generated-id
  (let [dedup      "0014-fix-tokens-lib-duplicate-ids"
        prune      "0023-repair-token-themes-with-inexistent-sets-v2"
        split      "0027-separate-tokens-status"
        id         (uuid/next)
        new-id     (uuid/next)
        theme      (uuid/next)
        calls      (atom 0)
        dedup-sets ctob/fix-duplicate-token-set-ids
        library    (-> (ctob/make-tokens-lib)
                       (ctob/add-set (ctob/make-token-set :id id :name "base"))
                       (ctob/add-set (ctob/make-token-set :id id :name "nested/tokens"))
                       (ctob/add-theme (ctob/make-token-theme :id theme :name "product"
                                                              :sets #{"base" "nested/tokens" "removed"}))
                       (datafy)
                       (assoc :active-themes #{"/product"})
                       (ctob/map->tokens-lib))
        base       (assoc-in (make-base [dedup prune split]) [:data :tokens-lib] library)
        after      (with-redefs [ctob/fix-duplicate-token-set-ids
                                 (fn [lib]
                                   (with-redefs [uuid/next (fn [] (swap! calls inc) new-id)]
                                     (dedup-sets lib)))]
                     (cfm/migrate-file base (delay (unexpected-call))))
        emitted    (cfm/get-emitted-changes after)
        result     (with-redefs [cfm/emit-migration unexpected-call uuid/next unexpected-call]
                     (let [{:keys [redo-changes]} (replay/complete-migration base after emitted)]
                       (replay-with-transit base redo-changes)))
        library    (get-in result [:data :tokens-lib])
        status     (get-in result [:data :tokens-status])]
    (t/is (= 1 @calls))
    (t/is (= [#{:tokens-lib} #{:tokens-lib} #{:tokens-status}]
             (mapv #(set (keys (:set %))) emitted)))
    (t/is (= ["base" "nested/tokens"] (ctob/get-set-names library)))
    (t/is (= [id new-id] (mapv ctob/get-id (ctob/get-sets library))))
    (t/is (= #{"base" "nested/tokens"} (:sets (ctob/get-theme library theme))))
    (t/is (ctos/tokens-status? status))
    (t/is (= #{theme} (ctos/get-active-theme-ids status)))
    (t/is (= #{id new-id} (ctos/get-active-set-ids status)))
    (t/is (= (vec (:migrations after)) (vec (:migrations result))))
    (t/is (patches/same-data? (:data after) (:data result)))
    (t/is (= [] (cfm/emit-migration (:data result) dedup)))
    (t/is (= [] (cfm/emit-migration (:data result) prune)))
    (t/is (= [] (cfm/emit-migration (:data result) split)))))

(t/deftest component-cleanup-replays-removed-fields-and-distinct-objects-states
  (let [remove-nils   "0014-clear-components-nil-objects"
        store-deleted "0018-remove-unneeded-objects-from-components"
        live-id       (uuid/next)
        deleted-id    (uuid/next)
        live          {:id live-id :name "Live" :type :component :objects {} "obsolete" nil}
        deleted       {:id deleted-id :name "Deleted" :deleted true :objects nil :path nil}
        base          (assoc-in (make-base [remove-nils store-deleted]) [:data :components]
                                {live-id live deleted-id deleted})
        after         (cfm/migrate-file base (delay (unexpected-call)))
        changes       (cfm/get-emitted-changes after)
        expected      {live-id (dissoc live :objects :type "obsolete")
                       deleted-id (-> deleted (dissoc :path) (assoc :objects {}))}
        result        (replay-with-transit base changes)]
    (t/is (= [{:type :patch-entry :section :components :id live-id :op :replace
               :value (dissoc live "obsolete")}]
             (filterv #(= :replace (:op %)) changes)))
    (t/is (some #(= :absent (:objects-state %)) changes))
    (t/is (some #(= :map (:objects-state %)) changes))
    (t/is (= expected (get-in after [:data :components]) (get-in result [:data :components])))
    (t/is (= [] (cfm/emit-migration (:data result) remove-nils)))
    (t/is (= [] (cfm/emit-migration (:data result) store-deleted)))))

(t/deftest svg-id-coercion-replays-the-intermediate-dangling-child
  (let [coerce    "0026-fix-svg-raw-shapes-uuids"
        repair    "0033-normalize-main-instance-names-v3"
        id        (uuid/next)
        child     (uuid/next)
        base      (make-base [coerce repair])
        page      (first (get-in base [:data :pages]))
        objects   [:data :pages-index page :objects]
        svg       (assoc (cts/setup-shape {:id id :type :svg-raw :name "Old SVG"
                                           :parent-id uuid/zero :frame-id uuid/zero})
                         :shapes [(str child)])
        base      (-> base
                      (assoc-in (conj objects id) svg)
                      (assoc-in (conj objects uuid/zero :shapes) [id]))
        changes   (cfm/emit-migration (:data base) coerce)
        interim   (replay-with-transit base changes)
        repaired (cfm/migrate-file base nil)]
    (t/is (= [{:type :patch-entry :page-id page :id id :op :replace
               :value (assoc svg :shapes [child])}]
             changes))
    (t/is (= [child] (get-in interim (conj objects id :shapes))))
    (t/is (not (replay/projection-matches? base interim changes)))
    (t/is (= [] (get-in repaired (conj objects id :shapes))))
    (t/is (replay/projection-matches? base (assoc base :data (:data repaired)) (cfm/get-emitted-changes repaired)))
    (t/is (= [coerce repair] (vec (::cfm/migrated (meta repaired)))))))

(t/deftest migration-redo-preserves-vector-repairs-when-elements-are-unchanged
  (let [text     "0015-fix-text-attrs-blank-strings"
        shadows  "0015-clean-shadow-color"
        caps     "0024b-fix-stroke-cap-placement"
        spans    "0025-repair-empty-text-content"
        rect-id  (uuid/next)
        text-id  (uuid/next)
        base     (make-base [text shadows caps spans])
        page     (first (get-in base [:data :pages]))
        objects  [:data :pages-index page :objects]
        shadow   {:id (uuid/next) :style :drop-shadow :offset-x 0 :offset-y 0
                  :blur 2 :spread 0 :hidden false :color {:color "#123456"}}
        stroke   {:stroke-color "#123456" :stroke-width 2 :stroke-cap-start :round}
        rect     (assoc (cts/setup-shape {:id rect-id :type :rect :parent-id uuid/zero :frame-id uuid/zero})
                        :shadow (list shadow) :strokes (list stroke) :stroke-cap-start :round)
        fragment {:x 0 :y 0 :width 1 :height 1 :fills []}
        shape    (assoc (cts/setup-shape {:id text-id :type :text :parent-id uuid/zero :frame-id uuid/zero})
                        :position-data (list fragment)
                        :content {:type "root" :vertical-align "top"
                                  :children (list {:type "paragraph-set"
                                                   :children [{:type "paragraph"
                                                               :children [{:text "" :fills [{:fill-color "#000000"
                                                                                             :fill-opacity 1}]}]}]})})
        base     (-> base
                     (assoc-in (conj objects rect-id) rect)
                     (assoc-in (conj objects text-id) shape)
                     (assoc-in (conj objects uuid/zero :shapes) [rect-id text-id]))
        after    (cfm/migrate-file base nil)
        changes  (cfm/get-emitted-changes after)
        result   (replay-with-transit base changes)]
    (t/is (= [#{:position-data} #{:shadow} #{:strokes} #{:content}]
             (mapv #(set (keys (:set %))) changes)))
    (t/is (vector? (get-in result (conj objects rect-id :shadow))))
    (t/is (vector? (get-in result (conj objects rect-id :strokes))))
    (t/is (vector? (get-in result (conj objects text-id :position-data))))
    (t/is (vector? (get-in result (conj objects text-id :content :children))))
    (t/is (= (:data after) (:data result)))))
