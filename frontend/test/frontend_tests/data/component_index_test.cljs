;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.component-index-test
  "The component index the browser keeps between edits: read without decoding
  the shapes, and carried over each commit."
  (:require
   [app.common.files.component-index :as cfci]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.objects-map :as omap]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.pages :as dwpg]
   [app.main.data.workspace.undo :as dwu]
   [app.main.store :as st]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.pages :as thp]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before (fn []
             (thp/reset-idmap!)
             (thw/setup-wasm-mocks!))
   :after  thw/teardown-wasm-mocks!})

(defn- sample-file
  []
  (-> (cthf/sample-file :file1)
      (ctho/add-simple-component-with-copy :component1 :main-root :main-child :copy-root)))

(defn- get-objects
  [file]
  (:objects (cthf/current-page file)))

(defn- found-copies
  "The ids of the instances of :component1 the index of `file` finds."
  [file]
  (into #{}
        (comp (mapcat second) (map :id))
        (cfci/get-instances (cfci/build-index (:data file)) (:data file)
                            (:id file) (cthi/id :component1))))

(defn- with-objects
  [file objects]
  (assoc-in file [:data :pages-index (cthf/current-page-id file) :objects] objects))

(defn- add-copy-change
  "The change that adds to the page of `file` a copy with the id `id`, as
  :copy-root is."
  [file id]
  {:type :add-obj :id id :page-id (cthf/current-page-id file)
   :parent-id uuid/zero :frame-id uuid/zero
   :obj (assoc (cths/get-shape file :copy-root) :id id :shapes [])})

(defn- delete-change
  [file id]
  {:type :del-obj :id id :page-id (cthf/current-page-id file)})

(t/deftest encoded-shapes-are-indexed-without-decoding-them
  (let [file    (sample-file)
        objects (omap/create (omap/wrap (get-objects file)))
        index   (cfci/build-index (:data (with-objects file objects)))]
    (t/is (= #{(cthi/id :main-root) (cthi/id :copy-root)}
             (set (get-in index [:instances (cthf/current-page-id file) (cthi/id :component1)]))))
    (t/is (every? #(string? (omap/get-encoded objects %)) (keys objects)))))

(t/deftest a-text-that-looks-like-a-component-id-is-not-one
  (let [file    (sample-file)
        text    (str "\"~:component-id\",\"~u" (cthi/id :component1) "\"")
        objects (-> (get-objects file)
                    (assoc-in [(cthi/id :main-child) :name] text)
                    (omap/wrap)
                    (omap/create))]
    (t/is (= #{(cthi/id :main-root) (cthi/id :copy-root)}
             (found-copies (with-objects file objects))))))

(t/deftest an-instance-that-also-names-the-attribute-is-found
  (let [file    (sample-file)
        objects (-> (get-objects file)
                    (assoc-in [(cthi/id :copy-root) :name] "component-id")
                    (omap/wrap)
                    (omap/create))]
    (t/is (= #{(cthi/id :main-root) (cthi/id :copy-root)}
             (found-copies (with-objects file objects))))))

(t/deftest a-page-is-not-read-again-after-a-commit
  ;; The new shapes have a copy that no change tells of, so only a new read
  ;; of the page would find it
  (let [file        (sample-file)
        page-id     (cthf/current-page-id file)
        [told untold] [(uuid/next) (uuid/next)]
        copy        (cths/get-shape file :copy-root)
        objects     (get-objects file)
        objects'    (assoc objects told (assoc copy :id told) untold (assoc copy :id untold))]
    (found-copies file)
    (cfci/advance-page page-id objects objects' [(add-copy-change file told)])
    (t/is (= #{(cthi/id :main-root) (cthi/id :copy-root) told}
             (found-copies (with-objects file objects'))))))

(t/deftest a-page-is-read-again-after-an-unknown-change
  (let [file     (sample-file)
        page-id  (cthf/current-page-id file)
        id       (uuid/next)
        objects  (get-objects file)
        objects' (assoc objects id (assoc (cths/get-shape file :copy-root) :id id))]
    (found-copies file)
    (cfci/advance-page page-id objects objects' [{:type :a-new-type :page-id page-id}])
    (t/is (= #{(cthi/id :main-root) (cthi/id :copy-root) id}
             (found-copies (with-objects file objects'))))))

(defn- ^:async copies-after
  "The copies the kept index finds after each of `steps`, functions of the
  file to an event, in a live store. `added` is the id of the copy they add."
  [added steps]
  (let [file   (sample-file)
        store  (ths/setup-store file)
        found  (atom [])]
    (await
     (mock/with-mocks* {st/state store}
       (ptk/emit! store (dw/initialize-edit-watchers))
       (found-copies (ths/get-file-from-state @store))
       (doseq [step steps]
         (ptk/emit! store (step file))
         (await (async/settle))
         (swap! found conj (contains? (found-copies (ths/get-file-from-state @store)) added)))
       (ptk/emit! store
                  (dw/finalize-edit-watchers)
                  (dwpg/finalize-page (:id file) (cthf/current-page-id file)))
       (await (async/settle))))
    @found))

(t/deftest ^:async a-copy-added-undone-and-redone-is-followed
  (let [id (uuid/next)]
    (t/is (= [true false true]
             (await (copies-after id [(fn [file]
                                        (dch/commit-changes {:redo-changes [(add-copy-change file id)]
                                                             :undo-changes [(delete-change file id)]}))
                                      (constantly dwu/undo)
                                      (constantly dwu/redo)]))))))

(t/deftest ^:async a-copy-another-user-adds-is-found
  (let [id (uuid/next)]
    (t/is (= [true]
             (await (copies-after id [(fn [file]
                                        (dch/commit {:source :remote :file-id (:id file)
                                                     :redo-changes [(add-copy-change file id)]
                                                     :undo-changes []}))]))))))

(t/deftest ^:async a-copy-a-rebase-brings-and-takes-is-followed
  (let [id (uuid/next)]
    (t/is (= [true false]
             (await (copies-after id [(fn [file]
                                        (dch/rebase-commits (:id file) {:undo [] :redo []
                                                                        :remote [(add-copy-change file id)]}))
                                      (fn [file]
                                        (dch/rebase-commits (:id file) {:undo [] :redo []
                                                                        :remote [(delete-change file id)]}))]))))))
