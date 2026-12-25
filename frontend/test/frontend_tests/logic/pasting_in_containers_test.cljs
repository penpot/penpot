;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL
(ns frontend-tests.logic.pasting-in-containers-test
  (:require
   [app.common.data :as d]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.files.validate :as cfv]
   [app.common.geom.point :as gpt]
   [app.common.logic.instances :as cli]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.test-helpers.variants :as thv]
   [app.common.transit :as transit]
   [app.common.types.component :as ctk]
   [app.common.types.fills :as types.fills]
   [app.common.types.pages-list :as ctpl]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctst]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.notifications :as ntf]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.clipboard :as dwcp]
   [app.main.data.workspace.groups :as dwgr]
   [app.main.data.workspace.pages :as dwpg]
   [app.main.data.workspace.reflow :as wrf]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.svg-upload :as dwsvg]
   [app.main.data.workspace.undo :as dwu]
   [app.main.data.workspace.wasm-text :as dwwt]
   [app.main.streams :as ms]
   [app.main.worker :as mw]
   [app.render-wasm.api.fonts :as wasm.fonts]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [cognitect.transit :as tjson]
   [cuerdas.core :as str]
   [frontend-tests.helpers.async :as tha]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.pages :as thp]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]
   [frontend-tests.tokens.helpers.state :as tohs]
   [potok.v2.core :as ptk]))

(defonce ^:private original-navigator-clipboard
  (unchecked-get js/navigator "clipboard"))

(defn- restore-navigator-clipboard!
  []
  (unchecked-set js/navigator "clipboard" original-navigator-clipboard))

(defn- install-read-clipboard!
  "Install a `navigator.clipboard` stub serving `text` as a single
  text/plain item, so `from-navigator` resolves it through the usual
  transit decoding."
  [text]
  (unchecked-set
   js/navigator "clipboard"
   #js {:read (fn []
                (js/Promise.resolve
                 #js [#js {:types #js ["text/plain"]
                           :getType (fn [_mime]
                                      (js/Promise.resolve
                                       #js {:size (count text)
                                            :text (fn [] (js/Promise.resolve text))}))}]))}))

(t/use-fixtures :each
  {:before thp/reset-idmap!
   :after restore-navigator-clipboard!})

;; Related .penpot file: common/test/cases/remove-swap-slots.penpot
(defn- setup-file
  []
  ;; {:frame-red} [:name Frame1]                           # [Component :red]
  ;; {:frame-blue} [:name Frame1]                          # [Component :blue]
  ;; {:frame-green} [:name Frame1]                         # [Component :green]
  ;;     :red-copy-green [:name Frame1]                    @--> :frame-red
  ;; {:frame-b1} [:name Frame1]                            # [Component :b1]
  ;;     :blue1 [:name Frame1, :swap-slot-label :red-copy] @--> :frame-blue
  ;;     :frame-yellow [:name Frame1]
  ;;     :green-copy [:name Frame1]                        @--> :frame-green
  ;;         :blue-copy-in-green-copy [:name Frame1, :swap-slot-label :red-copy-green] @--> :frame-blue
  ;; {:frame-b2} [:name Frame1]                            # [Component :b2]
  (-> (cthf/sample-file :file1)
      (ctho/add-frame :frame-red {:name "frame-red"})
      (ctho/add-frame :frame-red {:name "frame-red"})
      (ctho/add-frame :frame-blue :name "frame-blue")
      (cthc/make-component :blue :frame-blue)
      (ctho/add-frame :frame-green :name "frame-green")
      (cthc/make-component :green :frame-green)
      (cthc/instantiate-component :red :red-copy-green :parent-label :frame-green)
      (ctho/add-frame :frame-b1)
      (cthc/make-component :b1 :frame-b1)
      (ctho/add-frame :frame-yellow :parent-label :frame-b1 :name "frame-yellow")
      (cthc/instantiate-component :red :red-copy :parent-label :frame-b1)
      (cthc/component-swap :red-copy :blue :blue1)
      (cthc/instantiate-component :green :green-copy :parent-label :frame-b1 :children-labels [:red-copy-in-green-copy])
      (cthc/component-swap :red-copy-in-green-copy :blue :blue-copy-in-green-copy)
      (ctho/add-frame :frame-b2)
      (cthc/make-component :b2 :frame-b2)))

(defn- find-copied-shape
  ([original-shape page parent-id]
   (find-copied-shape original-shape page parent-id false))
  ([original-shape page parent-id ignore-label?]
   ;; copied shape has the same name, is in the specified parent, and doesn't have a label
   ;; for restored components we can ignore the label part
   (->> (vals (:objects page))
        (filter #(and (= (:name %) (:name original-shape))
                      (= (:parent-id %) parent-id)
                      (or ignore-label?  (str/starts-with? (cthi/label (:id %)) "<no-label"))))
        first)))

(defn- flex-frame-file
  "Sample file with a flex frame holding two rects, plus two rects at the
  root to be copied. The flex frame is the only selection target."
  [flex-dir]
  (-> (cthf/sample-file :file1)
      (ctho/add-frame :frame-flex {:name "frame-flex"
                                   :layout :flex
                                   :layout-flex-dir flex-dir
                                   :layout-justify-content :start
                                   :layout-align-items :start
                                   :x 0 :y 0 :width 300 :height 100})
      (cths/add-sample-shape :child-a {:type :rect
                                       :name "child-a"
                                       :parent-label :frame-flex
                                       :x 0 :y 0 :width 50 :height 50})
      (cths/add-sample-shape :child-b {:type :rect
                                       :name "child-b"
                                       :parent-label :frame-flex
                                       :x 60 :y 0 :width 50 :height 50})
      (cths/add-sample-shape :pasted-x {:type :rect
                                        :name "pasted-x"
                                        :x 500 :y 500 :width 50 :height 50})
      (cths/add-sample-shape :pasted-y {:type :rect
                                        :name "pasted-y"
                                        :x 600 :y 500 :width 50 :height 50})))

(t/deftest paste-into-flex-layout-row-goes-to-the-end
  "Pasting into a row flex layout adds the shapes at the end of the visual
  list instead of at the beginning (issue #11814)."
  (t/async
    done
    (let [;; ==== Setup
          file     (flex-frame-file :row)
          store    (ths/setup-store file)

          ;; ==== Action
          page     (cthf/current-page file)
          frame    (cths/get-shape file :frame-flex)
          pasted-x (cths/get-shape file :pasted-x)
          pasted-y (cths/get-shape file :pasted-y)
          features #{}
          version  67

          pdata    (thp/simulate-copy-shape #{(:id pasted-x) (:id pasted-y)}
                                            (:objects page)
                                            {(:id file) file}
                                            page file features version)

          events
          [(dws/select-shape (:id frame))
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'    (ths/get-file-from-state new-state)
               frame'   (cths/get-shape file' :frame-flex)
               shapes'  (map #(cths/get-shape-by-id file' %) (:shapes frame'))]

           ;; ==== Check
           ;; Children are stored in reverse visual order in a row layout, so
           ;; the pasted shapes must be the first ones in the list to be
           ;; drawn at the end of the row.
           (t/is (= 4 (count shapes')))
           (t/is (= #{"pasted-x" "pasted-y"}
                    (into #{} (map :name) (take 2 shapes'))))))))))

(t/deftest paste-into-reverse-flex-layout-goes-to-the-end
  "Pasting into a reversed flex layout adds the shapes at the end of the
  visual list instead of at the beginning (issue #11814)."
  (t/async
    done
    (let [;; ==== Setup
          file     (flex-frame-file :row-reverse)
          store    (ths/setup-store file)

          ;; ==== Action
          page     (cthf/current-page file)
          frame    (cths/get-shape file :frame-flex)
          pasted   (cths/get-shape file :pasted-x)
          features #{}
          version  67

          pdata    (thp/simulate-copy-shape #{(:id pasted)}
                                            (:objects page)
                                            {(:id file) file}
                                            page file features version)

          events
          [(dws/select-shape (:id frame))
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'    (ths/get-file-from-state new-state)
               frame'   (cths/get-shape file' :frame-flex)
               shapes'  (map #(cths/get-shape-by-id file' %) (:shapes frame'))]

           ;; ==== Check
           ;; In a reversed layout children are drawn in list order, so the
           ;; pasted shape must be the last one in the list.
           (t/is (= 3 (count shapes')))
           (t/is (= "pasted-x" (:name (last shapes'))))))))))

(t/deftest copy-shape-to-frame
  "Coping a rect into a frame results in a copy of the rect inside the frame"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (ctho/add-frame :frame-red {:name "frame-red"})
                       (ctho/add-frame :frame-blue {:name "frame-blue"}))
          store    (ths/setup-store file)

          ;; ==== Action
          page       (cthf/current-page file)
          frame-red  (cths/get-shape file :frame-red)
          frame-blue (cths/get-shape file :frame-blue)
          features   #{}
          version    67

          pdata      (thp/simulate-copy-shape #{(:id frame-blue)} (:objects page) {(:id  file) file} page file features version)

          events
          [(dws/select-shape (:id frame-red))
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'         (ths/get-file-from-state new-state)
               page'         (cthf/current-page file')
               frame-red'    (cths/get-shape file' :frame-red)
               frame-blue'   (cths/get-shape file' :frame-blue)
               copied-blue1' (find-copied-shape frame-blue' page' (:id frame-red'))]

           ;; ==== Check
           (t/is (= (:parent-id copied-blue1') (:id frame-red')))))))))

(t/deftest paste-before-the-pointer-reaches-the-viewport-uses-its-center
  "With no mouse position yet, a paste with nothing selected lands at the
  center of the viewport."
  (t/async
    done
    (let [file     (-> (cthf/sample-file :file1)
                       (ctho/add-frame :frame-red {:name "frame-red"}))
          store    (ths/setup-store file)
          page     (cthf/current-page file)
          frame    (cths/get-shape file :frame-red)
          pdata    (thp/simulate-copy-shape #{(:id frame)} (:objects page) {(:id file) file} page file #{} 67)
          _        (rx/push! ms/mouse-position nil)
          events   [#(assoc-in % [:workspace-local :vbox] {:x 0 :y 0 :width 1000 :height 800})
                    (dws/deselect-all)
                    (dw/paste-shapes pdata)]]
      (ths/run-store
       store done events
       (fn [new-state]
         (let [page'  (cthf/current-page (ths/get-file-from-state new-state))
               copied (->> (vals (:objects page'))
                           (filter #(and (= "frame-red" (:name %)) (not= (:id frame) (:id %))))
                           first)]
           (t/is (some? copied))
           (t/is (= 500 (:x copied)))
           (t/is (= 400 (:y copied)))))))))

(t/deftest copy-shape-to-component
  "Coping a rect into a component results in a copy of the rect inside the component"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (ctho/add-frame :frame-red {:name "frame-red"})
                       (cthc/make-component :red :frame-red)
                       (ctho/add-frame :frame-blue {:name "frame-blue"}))
          store    (ths/setup-store file)

          ;; ==== Action
          page       (cthf/current-page file)
          frame-red  (cths/get-shape file :frame-red)
          frame-blue (cths/get-shape file :frame-blue)
          features   #{}
          version    67

          pdata      (thp/simulate-copy-shape #{(:id frame-blue)} (:objects page) {(:id  file) file} page file features version)

          events
          [(dws/select-shape (:id frame-red))
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'         (ths/get-file-from-state new-state)
               page'         (cthf/current-page file')
               frame-red'    (cths/get-shape file' :frame-red)
               frame-blue'   (cths/get-shape file' :frame-blue)
               copied-blue1' (find-copied-shape frame-blue' page' (:id frame-red'))]

           ;; ==== Check
           (t/is (= (:parent-id copied-blue1') (:id frame-red')))))))))

(t/deftest copy-component-to-frame
  "Coping a component c1 into a frame results in a copy of c1 inside the frame"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (ctho/add-frame :frame-red {:name "frame-red"})
                       (ctho/add-frame :frame-blue {:name "frame-blue"})
                       (cthc/make-component :blue :frame-blue))
          store    (ths/setup-store file)

          ;; ==== Action
          page       (cthf/current-page file)
          frame-red  (cths/get-shape file :frame-red)
          frame-blue (cths/get-shape file :frame-blue)
          features   #{}
          version    67

          pdata      (thp/simulate-copy-shape #{(:id frame-blue)} (:objects page) {(:id  file) file} page file features version)

          events
          [(dws/select-shape (:id frame-red))
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'         (ths/get-file-from-state new-state)
               page'         (cthf/current-page file')
               frame-red'    (cths/get-shape file' :frame-red)
               frame-blue'   (cths/get-shape file' :frame-blue)
               copied-blue1' (find-copied-shape frame-blue' page' (:id frame-red'))]

           ;; ==== Check
           (t/is (= (:parent-id copied-blue1') (:id frame-red')))))))))

(t/deftest copy-component-to-component
  "Coping a component c1 into the main of a component c2 results in a copy of c1 inside c2"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (ctho/add-frame :frame-red {:name "frame-red"})
                       (cthc/make-component :red :frame-red)
                       (ctho/add-frame :frame-blue {:name "frame-blue"})
                       (cthc/make-component :blue :frame-blue))
          store    (ths/setup-store file)

          ;; ==== Action
          page       (cthf/current-page file)
          frame-red  (cths/get-shape file :frame-red)
          frame-blue (cths/get-shape file :frame-blue)
          features   #{}
          version    67

          pdata      (thp/simulate-copy-shape #{(:id frame-blue)} (:objects page) {(:id  file) file} page file features version)

          events
          [(dws/select-shape (:id frame-red))
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'         (ths/get-file-from-state new-state)
               page'         (cthf/current-page file')
               frame-red'    (cths/get-shape file' :frame-red)
               frame-blue'   (cths/get-shape file' :frame-blue)
               copied-blue1' (find-copied-shape frame-blue' page' (:id frame-red'))]

           ;; ==== Check
           (t/is (not (ctk/main-instance? copied-blue1')))
           (t/is (= (:parent-id copied-blue1') (:id frame-red')))))))))

(t/deftest cut-paste-component-to-component
  "Cutting a component c1 and pasting it into the main of a component c2 results in a restored main of C1 on root,
   because its not allowed to have a main inside a main"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (ctho/add-frame :frame-red {:name "frame-red"})
                       (cthc/make-component :red :frame-red)
                       (ctho/add-frame :frame-blue {:name "frame-blue"})
                       (cthc/make-component :blue :frame-blue))
          store    (ths/setup-store file)

          ;; ==== Action
          page         (cthf/current-page file)
          frame-red    (cths/get-shape file :frame-red)
          frame-blue   (cths/get-shape file :frame-blue)
          features     #{}
          version      67

          pdata        (thp/simulate-copy-shape #{(:id frame-blue)} (:objects page) {(:id  file) file} page file features version)

          events
          [(dws/select-shape (:id frame-blue))
           (dw/delete-selected)
           (dws/select-shape (:id frame-red))
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'         (ths/get-file-from-state new-state)
               page'         (cthf/current-page file')
               frame-red'    (cths/get-shape file' :frame-red)
               frame-blue'   (cths/get-shape file' :frame-blue)
               copied-blue1' (find-copied-shape frame-blue' page' (:id frame-red'))
               copied-blue2' (find-copied-shape frame-blue' page' uuid/zero true)]

           ;; ==== Check
           (t/is (nil? copied-blue1'))
           (t/is (ctk/main-instance? copied-blue2'))
           (t/is (= (:parent-id copied-blue2') uuid/zero))))))))

(t/deftest copy-variant-container-into-component
  "Coping a variant container into the main of a component results in a new variant-container on root,
   because its not allowed to have a variant container inside a main"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (ctho/add-frame :frame-red {:name "frame-red"})
                       (cthc/make-component :red :frame-red)
                       (thv/add-variant :v01 :c01 :m01 :c02 :m02))

          store    (ths/setup-store file)

          ;; ==== Action
          page         (cthf/current-page file)
          root         (cths/get-shape-by-id file uuid/zero)
          frame-red    (cths/get-shape file :frame-red)
          v01          (cths/get-shape file :v01)

          features     #{}
          version      67

          pdata        (thp/simulate-copy-shape #{(:id v01)} (:objects page) {(:id  file) file} page file features version)

          events
          [(dws/select-shape (:id frame-red))
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'          (ths/get-file-from-state new-state)
               root'          (cths/get-shape-by-id file' uuid/zero)
               frame-red'     (cths/get-shape file' :frame-red)
               root-children' (->> (:shapes root')
                                   (map #(cths/get-shape-by-id file' %)))]

           ;; ==== Check
           ;; The main shape of the component have no children
           (t/is (= 0 (count (:shapes frame-red'))))
           ;; Root had two children, now have 3
           (t/is (= 2 (count (:shapes root))))
           (t/is (= 3 (count (:shapes root'))))
           ;; Two of the children of root are variant-containers
           (t/is (= 2 (count (filter ctk/is-variant-container? root-children'))))))))))

(t/deftest cut-paste-variant-container-into-component
  "Cuting and pasting a variant container into the main of a component results in a new variant-container on root,
   because its not allowed to have a variant container inside a main"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (ctho/add-frame :frame-red {:name "frame-red"})
                       (cthc/make-component :red :frame-red)
                       (thv/add-variant :v01 :c01 :m01 :c02 :m02))

          store    (ths/setup-store file)

          ;; ==== Action
          page         (cthf/current-page file)
          root         (cths/get-shape-by-id file uuid/zero)
          frame-red    (cths/get-shape file :frame-red)
          v01          (cths/get-shape file :v01)

          features     #{}
          version      67

          pdata        (thp/simulate-copy-shape #{(:id v01)} (:objects page) {(:id  file) file} page file features version)

          events
          [(dws/select-shape (:id v01))
           (dw/delete-selected)
           (dws/select-shape (:id frame-red))
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'          (ths/get-file-from-state new-state)
               root'          (cths/get-shape-by-id file' uuid/zero)
               frame-red'     (cths/get-shape file' :frame-red)
               root-children' (->> (:shapes root')
                                   (map #(cths/get-shape-by-id file' %)))]

           ;; ==== Check
           ;; The main shape of the component have no children
           (t/is (= 0 (count (:shapes frame-red'))))
           ;; Root had two children, now it still have two (because we have cutted one of them, and then created a new one)
           (t/is (= 2 (count (:shapes root))))
           (t/is (= 2 (count (:shapes root'))))
           ;; One of the children of root is a variant-container
           (t/is (= 1 (count (filter ctk/is-variant-container? root-children'))))))))))

(t/deftest copy-variant-into-different-variant-container
  "Coping a variant into a different variant-container creates a new variant inside that container"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (thv/add-variant :v01 :c01 :m01 :c02 :m02)
                       (thv/add-variant :v02 :c03 :m03 :c04 :m04))

          store    (ths/setup-store file)

          ;; ==== Action
          page         (cthf/current-page file)
          m01          (cths/get-shape file :m01)
          v02          (cths/get-shape file :v02)
          components   (cthc/get-components file)

          features     #{}
          version      67

          pdata        (thp/simulate-copy-shape #{(:id m01)} (:objects page) {(:id  file) file} page file features version)

          events
          [(dws/select-shape (:id v02))
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'          (ths/get-file-from-state new-state)
               v02'           (cths/get-shape file' :v02)
               components'    (cthc/get-components file')]

           ;; ==== Check
           ;; v02 had two children, now it have 3
           (t/is (= 2 (count (:shapes v02))))
           (t/is (= 3 (count (:shapes v02'))))

           ;;There was 4 components, now there are 5
           (t/is (= 4 (count components)))
           (t/is (= 5 (count components')))))))))

(t/deftest copy-variant-into-variant-another-container
  "Coping a variant into a variant of a different variant-container creates a copy of the variant inside"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (thv/add-variant :v01 :c01 :m01 :c02 :m02)
                       (thv/add-variant :v02 :c03 :m03 :c04 :m04))

          store    (ths/setup-store file)

          ;; ==== Action
          page         (cthf/current-page file)
          m01          (cths/get-shape file :m01)
          v02          (cths/get-shape file :v02)
          m03          (cths/get-shape file :m03)
          components   (cthc/get-components file)

          features     #{}
          version      67

          pdata        (thp/simulate-copy-shape #{(:id m01)} (:objects page) {(:id  file) file} page file features version)

          events
          [(dws/select-shape (:id m03))
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'          (ths/get-file-from-state new-state)
               v02'           (cths/get-shape file' :v02)
               m03'           (cths/get-shape file' :m03)
               components'    (cthc/get-components file')]

           ;; ==== Check
           ;; v02 had two children, now it have still 2
           (t/is (= 2 (count (:shapes v02))))
           (t/is (= 2 (count (:shapes v02'))))

           ;; m03 had no children, now it have 1
           (t/is (= 0 (count (:shapes m03))))
           (t/is (= 1 (count (:shapes m03'))))

           ;;There was 4 components, now there is still 4
           (t/is (= 4 (count components)))
           (t/is (= 4 (count components')))))))))

(t/deftest copy-variant-into-its-variant-container
  "Coping a variant into its own variant-container creates a new variant inside that container"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (thv/add-variant :v01 :c01 :m01 :c02 :m02))

          store    (ths/setup-store file)

          ;; ==== Action
          page         (cthf/current-page file)
          m01          (cths/get-shape file :m01)
          v01          (cths/get-shape file :v01)
          components   (cthc/get-components file)

          features     #{}
          version      67

          pdata        (thp/simulate-copy-shape #{(:id m01)} (:objects page) {(:id  file) file} page file features version)

          events
          [(dws/select-shape (:id v01))
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'          (ths/get-file-from-state new-state)
               v01'           (cths/get-shape file' :v01)
               components'    (cthc/get-components file')]

           ;; ==== Check
           ;; v01 had two children, now it have 3
           (t/is (= 2 (count (:shapes v01))))
           (t/is (= 3 (count (:shapes v01'))))

           ;;There was 2 components, now there are 3
           (t/is (= 2 (count components)))
           (t/is (= 3 (count components')))))))))

(t/deftest copy-variant-into-itself
  "Coping a variant into itself creates a new variant inside its container"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (thv/add-variant :v01 :c01 :m01 :c02 :m02))

          store    (ths/setup-store file)

          ;; ==== Action
          page         (cthf/current-page file)
          m01          (cths/get-shape file :m01)
          v01          (cths/get-shape file :v01)
          components   (cthc/get-components file)

          features     #{}
          version      67

          pdata        (thp/simulate-copy-shape #{(:id m01)} (:objects page) {(:id  file) file} page file features version)

          events
          [(dws/select-shape (:id m01))
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'          (ths/get-file-from-state new-state)
               v01'           (cths/get-shape file' :v01)
               components'    (cthc/get-components file')]

           ;; ==== Check
           ;; v01 had two children, now it have 3
           (t/is (= 2 (count (:shapes v01))))
           (t/is (= 3 (count (:shapes v01'))))

           ;;There was 2 components, now there are 3
           (t/is (= 2 (count components)))
           (t/is (= 3 (count components')))))))))

(t/deftest copy-variant-into-a-brother
  "Coping a variant into a brother variant creates a new variant inside its container"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (thv/add-variant :v01 :c01 :m01 :c02 :m02))

          store    (ths/setup-store file)

          ;; ==== Action
          page         (cthf/current-page file)
          m01          (cths/get-shape file :m01)
          m02          (cths/get-shape file :m02)
          v01          (cths/get-shape file :v01)
          components   (cthc/get-components file)

          features     #{}
          version      67

          pdata        (thp/simulate-copy-shape #{(:id m01)} (:objects page) {(:id  file) file} page file features version)

          events
          [(dws/select-shape (:id m02))
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'          (ths/get-file-from-state new-state)
               v01'           (cths/get-shape file' :v01)
               components'    (cthc/get-components file')]

           ;; ==== Check
           ;; v01 had two children, now it have 3
           (t/is (= 2 (count (:shapes v01))))
           (t/is (= 3 (count (:shapes v01'))))

           ;;There was 2 components, now there are 3
           (t/is (= 2 (count components)))
           (t/is (= 3 (count components')))))))))

(t/deftest copy-component-into-a-variant-container
  "Coping a component into a variant-container creates a new variant inside that container"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (ctho/add-frame :frame-red {:name "frame-red"})
                       (cthc/make-component :red :frame-red)
                       (thv/add-variant :v01 :c01 :m01 :c02 :m02))

          store    (ths/setup-store file)

          ;; ==== Action
          page         (cthf/current-page file)
          frame-red    (cths/get-shape file :frame-red)
          v01          (cths/get-shape file :v01)
          components   (cthc/get-components file)

          features     #{}
          version      67

          pdata        (thp/simulate-copy-shape #{(:id frame-red)} (:objects page) {(:id  file) file} page file features version)

          events
          [(dws/select-shape (:id v01))
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'          (ths/get-file-from-state new-state)
               v01'           (cths/get-shape file' :v01)
               components'    (cthc/get-components file')]

           ;; ==== Check
           ;; v01 had two children, now it have 3
           (t/is (= 2 (count (:shapes v01))))
           (t/is (= 3 (count (:shapes v01'))))

           ;;There was 3 components, now there are 4
           (t/is (= 3 (count components)))
           (t/is (= 4 (count components')))))))))

(t/deftest copy-component-into-a-variant
  "Coping a component into a variant creates a copy of the component inside the variant"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (ctho/add-frame :frame-red {:name "frame-red"})
                       (cthc/make-component :red :frame-red)
                       (thv/add-variant :v01 :c01 :m01 :c02 :m02))

          store    (ths/setup-store file)

          ;; ==== Action
          page         (cthf/current-page file)
          frame-red    (cths/get-shape file :frame-red)
          v01          (cths/get-shape file :v01)
          m01          (cths/get-shape file :m01)
          components   (cthc/get-components file)

          features     #{}
          version      67

          pdata        (thp/simulate-copy-shape #{(:id frame-red)} (:objects page) {(:id  file) file} page file features version)

          events
          [(dws/select-shape (:id m01))
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'          (ths/get-file-from-state new-state)
               v01'           (cths/get-shape file' :v01)
               m01'           (cths/get-shape file' :m01)
               components'    (cthc/get-components file')]

           ;; ==== Check
           ;; v01 had two children, now it have still 2
           (t/is (= 2 (count (:shapes v01))))
           (t/is (= 2 (count (:shapes v01'))))

           ;; m01 had no children, now it have 1
           (t/is (= 0 (count (:shapes m01))))
           (t/is (= 1 (count (:shapes m01'))))

           ;;There was 3 components, now there are still 3
           (t/is (= 3 (count components)))
           (t/is (= 3 (count components')))))))))

(t/deftest paste-with-unloaded-page-is-noop
  "Pasting while the page is not loaded (e.g. right after opening the workspace) is ignored instead of crashing"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (ctho/add-frame :frame-blue {:name "frame-blue"}))
          store    (ths/setup-store file)

          ;; ==== Action
          page       (cthf/current-page file)
          page-id    (cthf/current-page-id file)
          file-id    (:id file)
          frame-blue (cths/get-shape file :frame-blue)
          features   #{}
          version    67

          pdata      (thp/simulate-copy-shape #{(:id frame-blue)} (:objects page) {(:id  file) file} page file features version)

          drop-page  (ptk/reify ::drop-current-page
                       ptk/UpdateEvent
                       (update [_ state]
                         (update-in state [:files file-id :data :pages-index] dissoc page-id)))

          events
          [drop-page
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file' (ths/get-file-from-state new-state)
               page' (cthf/current-page file')]

           ;; ==== Check
           ;; The page is still not loaded and nothing was pasted anywhere
           (t/is (some? file'))
           (t/is (nil? page'))))))))

(t/deftest paste-with-detached-selection-pastes-by-position
  "Pasting with a selection of shapes detached from the shape tree falls back to pasting at the pointer position"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (ctho/add-frame :frame-red {:name "frame-red"})
                       (ctho/add-frame :frame-blue {:name "frame-blue"}))
          store    (ths/setup-store file)

          ;; ==== Action
          page       (cthf/current-page file)
          page-id    (cthf/current-page-id file)
          file-id    (:id file)
          frame-red  (cths/get-shape file :frame-red)
          frame-blue (cths/get-shape file :frame-blue)
          features   #{}
          version    67

          pdata      (thp/simulate-copy-shape #{(:id frame-blue)} (:objects page) {(:id  file) file} page file features version)

          ;; Detach the selected shape from the tree (it stays in the
          ;; objects map but is no longer reachable from the root)
          detach-and-select (ptk/reify ::detach-and-select
                              ptk/UpdateEvent
                              (update [_ state]
                                (-> state
                                    (update-in [:files file-id :data :pages-index page-id :objects uuid/zero :shapes]
                                               (fn [shapes] (vec (remove #(= % (:id frame-red)) shapes))))
                                    (assoc-in [:workspace-local :selected] #{(:id frame-red)}))))

          _          (rx/push! ms/mouse-position (gpt/point 1000 1000))

          events
          [detach-and-select
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (rx/push! ms/mouse-position nil)
         (let [;; ==== Get
               file'       (ths/get-file-from-state new-state)
               page'       (cthf/current-page file')
               frame-blue' (cths/get-shape file' :frame-blue)
               copied'     (find-copied-shape frame-blue' page' uuid/zero)]

           ;; ==== Check
           ;; The copy lands at the pointer position on the root
           (t/is (some? copied'))
           (t/is (= 1000 (:x copied')))
           (t/is (= 1000 (:y copied')))))))))

(t/deftest paste-with-root-plus-orphan-selection-pastes-by-position
  "Pasting with the root plus a shape orphaned from the objects map falls back to pasting at the pointer position"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (ctho/add-frame :frame-blue {:name "frame-blue" :x 0 :y 0 :width 500 :height 500})
                       (ctho/add-rect :rect1))
          store    (ths/setup-store file)

          ;; ==== Action
          page       (cthf/current-page file)
          page-id    (cthf/current-page-id file)
          file-id    (:id file)
          rect1      (cths/get-shape file :rect1)
          frame-blue (cths/get-shape file :frame-blue)
          features   #{}
          version    67

          pdata      (thp/simulate-copy-shape #{(:id frame-blue)} (:objects page) {(:id  file) file} page file features version)

          ;; Orphan the shape (parent missing from the objects map and
          ;; absent from the tree) and select it together with the root.
          ;; clean-loops cannot prune either id, so there is no base
          ;; shape and the frame branches cannot handle the selection.
          detach-and-select (ptk/reify ::detach-and-select-root
                              ptk/UpdateEvent
                              (update [_ state]
                                (-> state
                                    (update-in [:files file-id :data :pages-index page-id :objects]
                                               (fn [objects]
                                                 (-> objects
                                                     (update-in [uuid/zero :shapes]
                                                                (fn [shapes]
                                                                  (vec (remove #(= % (:id rect1)) shapes))))
                                                     (update (:id rect1) assoc :parent-id (uuid/custom 9 9)))))
                                    (assoc-in [:workspace-local :selected] #{uuid/zero (:id rect1)}))))

          _          (rx/push! ms/mouse-position (gpt/point 1000 1000))

          events
          [detach-and-select
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (rx/push! ms/mouse-position nil)
         (let [;; ==== Get
               file'       (ths/get-file-from-state new-state)
               page'       (cthf/current-page file')
               frame-blue' (cths/get-shape file' :frame-blue)
               copied'     (find-copied-shape frame-blue' page' uuid/zero)]

           ;; ==== Check
           ;; The copy lands at the pointer position on the root
           (t/is (some? copied'))
           (t/is (= 1000 (:x copied')))
           (t/is (= 1000 (:y copied')))))))))

(t/deftest paste-with-root-only-selection-stays-on-frame-path
  "Pasting with only the root selected keeps using the frame branches, not the pointer fallback"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (ctho/add-frame :frame-blue {:name "frame-blue" :x 0 :y 0 :width 500 :height 500}))
          store    (ths/setup-store file)

          ;; ==== Action
          page       (cthf/current-page file)
          frame-blue (cths/get-shape file :frame-blue)
          features   #{}
          version    67

          pdata      (thp/simulate-copy-shape #{(:id frame-blue)} (:objects page) {(:id  file) file} page file features version)

          select-root (ptk/reify ::select-root
                        ptk/UpdateEvent
                        (update [_ state]
                          (assoc-in state [:workspace-local :selected] #{uuid/zero})))

          ;; Push the pointer far away so a pointer fallback would be
          ;; observable: the frame path must not land the copy here.
          ;; (A naive plain `(nil? base)` fallback condition would.)
          _          (rx/push! ms/mouse-position (gpt/point 1000 1000))

          events
          [select-root
           (dw/paste-shapes pdata)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (rx/push! ms/mouse-position nil)
         (let [;; ==== Get
               file'       (ths/get-file-from-state new-state)
               page'       (cthf/current-page file')
               frame-blue' (cths/get-shape file' :frame-blue)
               copied'     (find-copied-shape frame-blue' page' uuid/zero)]

           ;; ==== Check
           ;; The copy lands under the root through the frame path,
           ;; away from the pointer position.
           (t/is (some? copied'))
           (t/is (= uuid/zero (:parent-id copied')))
           (t/is (not (= 1000 (:x copied'))))))))))

(t/deftest create-shape-with-detached-selection-uses-cursor-frame
  "Creating a shape with a selection detached from the shape tree falls back to the frame under the cursor"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (ctho/add-frame :frame-red {:name "frame-red" :x 1000 :y 1000 :width 100 :height 100})
                       (ctho/add-frame :frame-blue {:name "frame-blue" :x 0 :y 0 :width 500 :height 500})
                       (ctho/add-rect :rect1))
          store    (ths/setup-store file)

          ;; ==== Action
          page-id    (cthf/current-page-id file)
          file-id    (:id file)
          rect1      (cths/get-shape file :rect1)
          frame-blue (cths/get-shape file :frame-blue)

          ;; Detach the selected shape from the tree (it stays in the
          ;; objects map but is no longer reachable from the root)
          detach-and-select (ptk/reify ::detach-and-select
                              ptk/UpdateEvent
                              (update [_ state]
                                (-> state
                                    (update-in [:files file-id :data :pages-index page-id :objects uuid/zero :shapes]
                                               (fn [shapes] (vec (remove #(= % (:id rect1)) shapes))))
                                    (assoc-in [:workspace-local :selected] #{(:id rect1)}))))

          events
          [detach-and-select
           (dwsh/create-and-add-shape :rect 100 100 {:name "detached-rect"
                                                     :width 50 :height 50
                                                     :x 100 :y 100})]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'  (ths/get-file-from-state new-state)
               page'  (cthf/current-page file')
               created' (->> (vals (:objects page'))
                             (filter #(= (:name %) "detached-rect"))
                             first)]

           ;; ==== Check
           ;; The shape is created inside the frame under the cursor
           (t/is (some? created'))
           (t/is (= (:id frame-blue) (:parent-id created')))))))))

(t/deftest svg-upload-with-detached-selection-uses-cursor-frame
  "Uploading an SVG with a selection detached from the shape tree falls back to the frame under the cursor"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (ctho/add-frame :frame-red {:name "frame-red" :x 1000 :y 1000 :width 100 :height 100})
                       (ctho/add-frame :frame-blue {:name "frame-blue" :x 0 :y 0 :width 500 :height 500})
                       (ctho/add-rect :rect1))
          store    (ths/setup-store file)

          ;; ==== Action
          page-id    (cthf/current-page-id file)
          file-id    (:id file)
          rect1      (cths/get-shape file :rect1)
          frame-blue (cths/get-shape file :frame-blue)

          ;; Detach the selected shape from the tree (it stays in the
          ;; objects map but is no longer reachable from the root)
          detach-and-select (ptk/reify ::detach-and-select-svg
                              ptk/UpdateEvent
                              (update [_ state]
                                (-> state
                                    (update-in [:files file-id :data :pages-index page-id :objects uuid/zero :shapes]
                                               (fn [shapes] (vec (remove #(= % (:id rect1)) shapes))))
                                    (assoc-in [:workspace-local :selected] #{(:id rect1)}))))

          svg-data   {:name "test.svg"
                      :attrs {:width 100 :height 100}
                      :content [{:tag :rect
                                 :attrs {:x "10" :y "10" :width "20" :height "20"}}]}

          events
          [detach-and-select
           (dwsvg/add-svg-shapes nil svg-data (gpt/point 100 100) nil)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'  (ths/get-file-from-state new-state)
               page'  (cthf/current-page file')
               created' (->> (vals (:objects page'))
                             (filter #(= (:name %) "test"))
                             first)]

           ;; ==== Check
           ;; The shape is created inside the frame under the cursor
           (t/is (some? created'))
           (t/is (= (:id frame-blue) (:parent-id created')))))))))

(defn- svg-upload-in-group-events
  "Group `rect`, select it again inside the group and upload an SVG at
  `position`."
  [rect position]
  (let [svg-data {:name "test.svg"
                  :attrs {:width 100 :height 100}
                  :content [{:tag :rect
                             :attrs {:x "10" :y "10" :width "20" :height "20"}}]}]
    [(dws/select-shapes (d/ordered-set (:id rect)))
     (dwgr/group-selected)
     (dws/select-shapes (d/ordered-set (:id rect)))
     (dwsvg/add-svg-shapes nil svg-data position nil)]))

(defn- check-svg-in-group
  [new-state expected-frame-id]
  (let [file'   (ths/get-file-from-state new-state)
        objects (:objects (cthf/current-page file'))
        svg'    (->> (vals objects)
                     (filter #(= (:name %) "test"))
                     first)
        parent' (get objects (:parent-id svg'))]
    ;; The shape is created inside the group, with the group's frame
    (t/is (some? svg'))
    (t/is (= :group (:type parent')))
    (t/is (= expected-frame-id (:frame-id svg')))
    (t/is (= (:frame-id parent') (:frame-id svg')))
    (cthf/validate-file! file')))

(t/deftest svg-upload-in-group-inside-board-uses-group-frame
  "Uploading an SVG with a selection inside a grouped board child keeps the board as frame, even with the cursor outside it"
  (t/async
    done
    (let [;; ==== Setup
          file   (-> (cthf/sample-file :file1)
                     (ctho/add-frame :board {:name "board" :x 0 :y 0 :width 500 :height 500})
                     (cths/add-sample-shape :rect1 :parent-label :board
                                            :x 10 :y 10 :width 50 :height 50))
          store  (ths/setup-store file)

          ;; ==== Action
          events (svg-upload-in-group-events (cths/get-shape file :rect1)
                                             (gpt/point 2000 2000))]

      (ths/run-store
       store done events
       (fn [new-state]
         (check-svg-in-group new-state (:id (cths/get-shape file :board))))))))

(t/deftest svg-upload-in-group-at-root-uses-group-frame
  "Uploading an SVG with a selection inside a group at the root keeps the root as frame, even with the cursor over a board"
  (t/async
    done
    (let [;; ==== Setup
          file   (-> (cthf/sample-file :file1)
                     (ctho/add-frame :board {:name "board" :x 1000 :y 1000 :width 500 :height 500})
                     (cths/add-sample-shape :rect1 :x 10 :y 10 :width 50 :height 50))
          store  (ths/setup-store file)

          ;; ==== Action
          events (svg-upload-in-group-events (cths/get-shape file :rect1)
                                             (gpt/point 1200 1200))]

      (ths/run-store
       store done events
       (fn [new-state]
         (check-svg-in-group new-state uuid/zero))))))

(t/deftest svg-upload-in-board-keeps-parent-board
  "Uploading an SVG with a shape selected directly in a board keeps that board as frame, even with the cursor over another board"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (ctho/add-frame :board-a {:name "board-a" :x 0 :y 0 :width 500 :height 500})
                       (ctho/add-frame :board-b {:name "board-b" :x 1000 :y 1000 :width 500 :height 500})
                       (cths/add-sample-shape :rect1 :parent-label :board-a
                                              :x 10 :y 10 :width 50 :height 50))
          store    (ths/setup-store file)

          ;; ==== Action
          svg-data {:name "test.svg"
                    :attrs {:width 100 :height 100}
                    :content [{:tag :rect
                               :attrs {:x "10" :y "10" :width "20" :height "20"}}]}

          events   [(dws/select-shapes (d/ordered-set (:id (cths/get-shape file :rect1))))
                    (dwsvg/add-svg-shapes nil svg-data (gpt/point 1200 1200) nil)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'   (ths/get-file-from-state new-state)
               objects (:objects (cthf/current-page file'))
               svg'    (->> (vals objects)
                            (filter #(= (:name %) "test"))
                            first)
               board-a (cths/get-shape file :board-a)]

           ;; ==== Check
           (t/is (some? svg'))
           (t/is (= (:id board-a) (:frame-id svg')))
           (t/is (= (:id board-a) (:parent-id svg')))
           (cthf/validate-file! file')))))))

(def ^:private svg-test-data
  {:name "test.svg"
   :attrs {:width 100 :height 100}
   :content [{:tag :rect
              :attrs {:x "10" :y "10" :width "20" :height "20"}}]})

(defn- find-uploaded-svg
  [objects]
  (->> (vals objects)
       (filter #(= (:name %) "test"))
       first))

(defn- add-variants-for-svg-upload
  "Variant set whose board is 100x100 and whose variants leave free space
  inside it."
  [file]
  (let [file  (thv/add-variant file :v01 :c01 :m01 :c02 :m02
                               :variant1-params {:x 0 :y 0 :width 40 :height 40}
                               :variant2-params {:x 50 :y 0 :width 40 :height 40})
        page  (cthf/current-page file)
        board (cths/get-shape file :v01)
        board (cts/setup-shape (-> board
                                   (assoc :x 0 :y 0 :width 100 :height 100)
                                   (dissoc :selrect :points)))]
    (update file :data ctpl/update-page (:id page) #(ctst/set-shape % board))))

(defn- check-svg-outside-variant-board
  [new-state file]
  (let [file'    (ths/get-file-from-state new-state)
        objects  (:objects (cthf/current-page file'))
        svg'     (find-uploaded-svg objects)
        board-id (:id (cths/get-shape file :v01))
        board'   (get objects board-id)]
    (t/is (some? svg'))
    (t/is (= (:parent-id board') (:parent-id svg')))
    (t/is (= (:frame-id board') (:frame-id svg')))
    (t/is (= (set (:shapes board'))
             #{(:id (cths/get-shape file :m01)) (:id (cths/get-shape file :m02))}))
    (cthf/validate-file! file')))

(t/deftest svg-upload-with-variants-selected-skips-variant-board
  "Uploading an SVG with several variants selected places it outside the variant board"
  (t/async
    done
    (let [;; ==== Setup
          file   (-> (cthf/sample-file :file1)
                     (add-variants-for-svg-upload))
          store  (ths/setup-store file)

          ;; ==== Action
          events [(dws/select-shapes (d/ordered-set (:id (cths/get-shape file :m01))
                                                    (:id (cths/get-shape file :m02))))
                  (dwsvg/add-svg-shapes nil svg-test-data (gpt/point 1000 1000) nil)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (check-svg-outside-variant-board new-state file))))))

(t/deftest svg-upload-on-empty-variant-board-area-skips-variant-board
  "Uploading an SVG on an empty area of a variant board places it outside the board"
  (t/async
    done
    (let [;; ==== Setup
          file   (-> (cthf/sample-file :file1)
                     (add-variants-for-svg-upload))
          store  (ths/setup-store file)

          ;; ==== Action
          events [(dwsvg/add-svg-shapes nil svg-test-data (gpt/point 80 80) nil)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (check-svg-outside-variant-board new-state file))))))

(t/deftest svg-upload-inside-variant-keeps-variant
  "Uploading an SVG inside a variant keeps that variant as parent"
  (t/async
    done
    (let [;; ==== Setup
          file   (-> (cthf/sample-file :file1)
                     (add-variants-for-svg-upload))
          store  (ths/setup-store file)

          ;; ==== Action
          m01    (cths/get-shape file :m01)
          events [(dwsvg/add-svg-shapes nil svg-test-data (gpt/point 20 20) nil)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file' (ths/get-file-from-state new-state)
               svg'  (find-uploaded-svg (:objects (cthf/current-page file')))]

           ;; ==== Check
           (t/is (some? svg'))
           (t/is (= (:id m01) (:parent-id svg')))
           (t/is (= (:id m01) (:frame-id svg')))
           (cthf/validate-file! file')))))))

(t/deftest svg-upload-on-component-copy-skips-copy
  "Uploading an SVG on a component copy places it next to the copy"
  (t/async
    done
    (let [;; ==== Setup
          file   (-> (cthf/sample-file :file1)
                     (ctho/add-simple-component-with-copy
                      :c01 :main :main-child :copy
                      :main-root-params {:width 100 :height 100}))
          store  (ths/setup-store file)

          ;; ==== Action
          copy   (cths/get-shape file :copy)
          events [(dwsvg/add-svg-shapes nil svg-test-data
                                        (gpt/point (+ (:x copy) 5) (+ (:y copy) 5))
                                        nil)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'    (ths/get-file-from-state new-state)
               objects  (:objects (cthf/current-page file'))
               svg'     (find-uploaded-svg objects)
               copy'    (get objects (:id copy))
               inside   (cfh/get-children-ids objects (:id copy))]

           ;; ==== Check
           (t/is (some? svg'))
           (t/is (= (:parent-id copy') (:parent-id svg')))
           (t/is (not-any? #(= % (:id svg')) inside))
           (cthf/validate-file! file')))))))

(def ^:private single-stop-gradient
  {:type :linear :start-x 0 :start-y 0 :end-x 1 :end-y 1 :width 1
   :stops [{:offset 0 :color "#ff0000"}]})

(t/deftest ^:async shapes-paste-rejects-an-invalid-legacy-text-gradient
  (let [file     (-> (cthf/sample-file :file1)
                     (ctho/add-text :src "Pasted text"))
        store    (ths/setup-store file)
        shape    (cths/get-shape file :src)
        id       (:id shape)
        page     (cthf/current-page file)
        payload  (-> (thp/simulate-copy-shape #{id} (:objects page)
                                              {(:id file) file} page file (:features @store) 67)
                     (assoc :file-id (uuid/next))
                     (assoc-in [:objects id :content :children 0 :children 0 :children 0 :fill-color-gradient]
                               (assoc single-stop-gradient :stops [])))
        event    (#'dwcp/paste-transit-shapes payload)
        events   (atom [])]
    (await (tha/observe (ptk/watch event @store nil)
                        :on-next #(swap! events conj (ptk/type %))))
    (t/is (= [::ntf/show] @events))))

(t/deftest shapes-paste-ignores-invalid-gradients-in-discarded-position-data
  (t/async
    done
    (let [file    (-> (cthf/sample-file :file1)
                      (ctho/add-frame :board)
                      (ctho/add-text :src "Pasted text"))
          store   (ths/setup-store file)
          page    (cthf/current-page file)
          id      (cthi/id :src)
          payload (-> (thp/simulate-copy-shape #{id} (:objects page)
                                               {(:id file) file} page file #{} 67)
                      (assoc-in [:objects id :position-data]
                                [{:x 0 :y 0 :width 10 :height 10
                                  :fills [{:fill-color-gradient (assoc single-stop-gradient :stops [])}]}]))]
      (ths/run-store
       store done
       [(dws/select-shape (cthi/id :board))
        (dw/paste-shapes payload)]
       (fn [new-state]
         (let [file' (ths/get-file-from-state new-state)
               board (cths/get-shape file' :board)
               pasted (get-in (cthf/current-page file') [:objects (first (:shapes board))])]
           (t/is (= :text (:type pasted)))
           (t/is (nil? (:position-data pasted)))))))))

(defn- read-clipboard-paste
  [store payload]
  (install-read-clipboard! (transit/encode-str payload {:type :json-verbose}))
  (tha/->promise (ptk/watch (dw/paste-from-clipboard) @store nil)))

(t/deftest ^:async clipboard-paste-rejects-tagged-invalid-text-fills-instead-of-pasting-json
  (let [file     (-> (cthf/sample-file :file1)
                     (ctho/add-text :src "Pasted text"))
        store    (ths/setup-store file)
        page     (cthf/current-page file)
        id       (cthi/id :src)
        invalid  (tjson/tagged-value "penpot/fills"
                                     [{:fill-color-gradient (assoc single-stop-gradient :stops [])}])
        payload  (-> (thp/simulate-copy-shape #{id} (:objects page)
                                              {(:id file) file} page file (:features @store) 67)
                     (assoc-in [:objects id :content :children 0 :children 0 :children 0 :fills] invalid))
        paste    (await (read-clipboard-paste store payload))
        events   (atom [])]
    (await (tha/observe (ptk/watch paste @store nil)
                        :on-next #(swap! events conj (ptk/type %))))
    (t/is (= [::ntf/show] @events))))

(t/deftest ^:async clipboard-paste-discards-invalid-tagged-position-data-and-keeps-valid-fills
  (let [file          (-> (cthf/sample-file :file1)
                          (ctho/add-frame :board)
                          (ctho/add-text :src "Pasted text"))
        store         (ths/setup-store file)
        page          (cthf/current-page file)
        id            (cthi/id :src)
        fills         (types.fills/from-plain [{:fill-color-gradient single-stop-gradient}])
        invalid       (tjson/tagged-value "penpot/fills"
                                          [{:fill-color-gradient (assoc single-stop-gradient :stops [])}])
        payload       (-> (thp/simulate-copy-shape #{id} (:objects page)
                                                   {(:id file) file} page file (:features @store) 67)
                          (assoc-in [:objects id :content :children 0 :children 0 :children 0 :fills] fills)
                          (assoc-in [:objects id :position-data]
                                    [{:x 0 :y 0 :width 10 :height 10 :fills invalid}]))
        paste         (await (read-clipboard-paste store payload))
        get-pasted    (fn []
                        (let [file  (ths/get-file-from-state @store)
                              board (cths/get-shape file :board)]
                          (get-in (cthf/current-page file) [:objects (first (:shapes board))])))]
    (ptk/emit! store (dws/select-shape (cthi/id :board)) paste)
    (await (tha/wait-for #(some? (get-pasted)) "the pasted text to appear in the board"))
    (let [pasted (get-pasted)
          span   (get-in pasted [:content :children 0 :children 0 :children 0])]
      (t/is (= "Pasted text" (:text span)))
      (t/is (nil? (:position-data pasted)))
      (t/is (= (vec fills) (:fills span))))))

(defn- props-paste-data
  [props]
  {:type :copied-props
   :features #{"components/v2"}
   :version 67
   :props props
   :images []})

(defn- ^:async observe-props-paste
  [props]
  (let [file   (-> (cthf/sample-file :file1)
                   (ctho/add-rect :rect1))
        store  (ths/setup-store file)
        rect   (cths/get-shape file :rect1)
        state  (assoc-in @store [:workspace-local :selected] #{(:id rect)})
        event  (#'dwcp/paste-transit-props (props-paste-data props))
        events (atom [])]
    (await (tha/observe (ptk/watch event state nil) :on-next #(swap! events conj %)))
    @events))

(t/deftest ^:async props-paste-rejects-a-fill-gradient-without-stops
  (let [gradient (assoc single-stop-gradient :stops [])
        events   (await (observe-props-paste {:fills [{:fill-color-gradient gradient}]
                                              :opacity 0.5}))]
    (t/is (= [] events))))

(t/deftest ^:async props-paste-rejects-a-stroke-gradient-without-stops
  (let [gradient (assoc single-stop-gradient :stops [])
        stroke   {:stroke-color-gradient gradient :stroke-style :solid
                  :stroke-width 1 :stroke-alignment :inner}
        events   (await (observe-props-paste {:strokes [stroke]}))]
    (t/is (= [] events))))

(t/deftest props-paste-allows-binary-fills-with-one-gradient-stop
  (let [fills (types.fills/from-plain [{:fill-color-gradient single-stop-gradient}])]
    (t/is (dwcp/paste-data-valid? (props-paste-data {:fills fills})))))

(t/deftest props-paste-rejects-a-list-of-fills
  (t/is (not (dwcp/paste-data-valid?
              (props-paste-data {:fills (list {:fill-color-gradient single-stop-gradient})})))))

(t/deftest props-paste-rejects-a-list-of-strokes
  (let [stroke {:stroke-color-gradient single-stop-gradient :stroke-style :solid
                :stroke-width 1 :stroke-alignment :inner}]
    (t/is (not (dwcp/paste-data-valid? (props-paste-data {:strokes (list stroke)}))))))

(t/deftest props-paste-allows-omitting-or-clearing-paint
  (t/is (dwcp/paste-data-valid? (props-paste-data {:opacity 0.5})))
  (t/is (dwcp/paste-data-valid? (props-paste-data {:fills nil :strokes nil})))
  (t/is (dwcp/paste-data-valid? (props-paste-data {:fills [] :strokes []}))))

(t/deftest props-paste-with-unloaded-page-is-noop
  "Pasting props while the page is not loaded is ignored instead of crashing"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (ctho/add-rect :rect1))
          store    (ths/setup-store file)

          ;; ==== Action
          page-id    (cthf/current-page-id file)
          file-id    (:id file)
          rect1      (cths/get-shape file :rect1)

          props      {:fills (cths/sample-fills-color :fill-color "#ff0000")}
          payload    (transit/encode-str {:type :copied-props
                                          :features #{"components/v2"}
                                          :version 67
                                          :props props
                                          :images []})
          _          (install-read-clipboard! payload)

          select-rect (ptk/reify ::select-rect-props
                        ptk/UpdateEvent
                        (update [_ state]
                          (assoc-in state [:workspace-local :selected] #{(:id rect1)})))

          drop-page  (ptk/reify ::drop-current-page-props
                       ptk/UpdateEvent
                       (update [_ state]
                         (update-in state [:files file-id :data :pages-index] dissoc page-id)))

          ;; The clipboard read resolves asynchronously, after run-store
          ;; emits its events; settle the run on a timer so the paste
          ;; pipeline (or its absence) has completed either way.
          _          (js/setTimeout #(ptk/emit! store (ptk/data-event ::props-probe-done)) 250)
          stopper    (fn [stream] (rx/filter (ptk/type? ::props-probe-done) stream))

          events
          [select-rect
           drop-page
           (dw/paste-selected-props)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file' (ths/get-file-from-state new-state)
               page' (cthf/current-page file')]

           ;; ==== Check
           ;; The page is still not loaded and nothing was pasted anywhere
           (t/is (some? file'))
           (t/is (nil? page'))))
       stopper))))

(t/deftest props-paste-applies-props-on-loaded-page
  "Pasting props on a loaded page applies them to the selection"
  (t/async
    done
    (let [;; ==== Setup
          file     (-> (cthf/sample-file :file1)
                       (ctho/add-rect :rect1))
          store    (ths/setup-store file)

          ;; ==== Action
          rect1      (cths/get-shape file :rect1)

          props      {:fills (cths/sample-fills-color :fill-color "#ff0000")}
          payload    (transit/encode-str {:type :copied-props
                                          :features #{"components/v2"}
                                          :version 67
                                          :props props
                                          :images []})
          _          (install-read-clipboard! payload)

          select-rect (ptk/reify ::select-rect-props-ok
                        ptk/UpdateEvent
                        (update [_ state]
                          (assoc-in state [:workspace-local :selected] #{(:id rect1)})))

          _          (js/setTimeout #(ptk/emit! store (ptk/data-event ::props-probe-ok)) 250)
          stopper    (fn [stream] (rx/filter (ptk/type? ::props-probe-ok) stream))

          events
          [select-rect
           (dw/paste-selected-props)]]

      (ths/run-store
       store done events
       (fn [new-state]
         (let [;; ==== Get
               file'  (ths/get-file-from-state new-state)
               rect1' (cths/get-shape file' :rect1)]

           ;; ==== Check
           (t/is (= "#ff0000" (-> rect1' :fills first :fill-color)))))
       stopper))))

(defn- ^:async check-props-paste-resize
  [phase]
  (let [shared?  (= phase :shared)
        file     (cond-> (-> (cthf/sample-file :file :page-label :p1)
                             (cths/add-sample-shape :text :type :text :grow-type :auto-width
                                                    :width 50 :height 20 :content (txt/change-text nil "First")))
                   shared? (cths/add-sample-shape :other-text :type :text :grow-type :auto-width
                                                  :width 60 :height 20 :content (txt/change-text nil "Second"))
                   true (-> (cthf/add-sample-page :p2)
                            (ctho/add-rect :rect :name "Before")
                            (cthf/switch-to-page :p1)))
        store    (ths/setup-store file)
        file-id  (:id file)
        p1       (cthi/id :p1)
        p2       (cthi/id :p2)
        text-id  (cthi/id :text)
        rect-id  (cthi/id :rect)
        ids      (cond-> [text-id] shared? (conj (cthi/id :other-text)))
        fills    (cths/sample-fills-color :fill-color "#ff0000")
        shape    (fn [page id] (get-in @store [:files file-id :data :pages-index page :objects id]))
        color    (fn [] (-> (shape p1 text-id) :fills first :fill-color))
        width    (fn [] (-> (shape p1 text-id) :selrect :width))
        rect-name (fn [] (:name (shape p2 rect-id)))
        history  #(get-in @store [:workspace-undo :items])
        pending  #(get-in @store [:workspace-undo :transactions-pending])
        before   (color)
        retries  (atom [])
        ready    (atom false)
        commits  (atom [])
        measure$ (rx/subject)
        debounce rx/debounce
        delay    rx/delay
        undo-sub (rx/subs! #(ptk/emit! store %) (dwu/watch-commits (ptk/input-stream store)))
        sub      (->> (ptk/input-stream store)
                      (rx/filter dch/commit?)
                      (rx/map deref)
                      (rx/subs! #(swap! commits conj %)))]
    (install-read-clipboard!
     (transit/encode-str {:type :copied-props :features #{"components/v2"} :version 67
                          :props {:fills fills} :images []}))
    (thw/setup-wasm-mocks!)
    (try
      (await
       (mock/with-mocks*
         {rx/debounce (mock/stub (fn [ms events]
                                   (if (= ms dwwt/debounce-resize-text-time)
                                     (rx/buffer-until measure$ events)
                                     (debounce ms events))))
          rx/delay (mock/stub (fn [ms events]
                                (if (= ms 20)
                                  (rx/defer
                                   #(let [retry$ (rx/subject)]
                                      (swap! retries conj retry$)
                                      (rx/concat (rx/ignore (rx/take 1 retry$)) events)))
                                  (delay ms events))))
          wasm.fonts/get-content-fonts (mock/stub (constantly [{:font-id "sourcesanspro"}]))
          wasm.fonts/font-ready? (mock/stub (fn [_] @ready))
          mw/ask! (mock/stub (constantly (rx/empty)))
          mw/emit! (mock/stub (constantly nil))}
         (ptk/emit! store #(assoc-in % [:workspace-local :selected] (into (d/ordered-set) ids))
                    (dw/paste-selected-props))
         (await (tha/wait-for #(= (count ids) (count @retries))
                              "the paste delegated its resize and it is waiting for fonts"))
         (let [undo-id (first (keys (pending)))
               paste-group (:undo-group (first @commits))]
           (t/is (some? undo-id))
           (t/is (some? paste-group))
           (t/is (= "#ff0000" (color)))
           (t/is (= 50 (width)))
           (when (#{:batch :shared} phase)
             (reset! ready true)
             (rx/push! (first @retries) :ready))
           (if shared?
             (do
               (rx/push! measure$ :first)
               (t/is (= 100 (width)) "the first text has already been measured")
               (t/is (= #{undo-id} (set (keys (pending)))) "the other text still owns the transaction")
               (t/is (empty? (history)))
               (rx/push! (second @retries) :ready)
               (rx/push! measure$ :second)
               (t/is (= 100 (-> (shape p1 (second ids)) :selrect :width)))
               (t/is (empty? (pending)))
               (t/is (= [paste-group paste-group paste-group] (mapv :undo-group @commits)))
               (t/is (= 1 (count (history))) "the paste and both resizes have one history row"))
             (do
               (ptk/emit! store (dwpg/finalize-page file-id p1)
                          (dwpg/initialize-page file-id p2))
               (t/is (= p2 (:current-page-id @store)))
               (t/is (empty? (pending)) "the canceled resize no longer owns the transaction")
               (let [settled (atom false)]
                 (rx/dispose! (rx/subs! (fn [_] (reset! settled true)) (wrf/settled ids)))
                 (t/is (true? @settled) "reflow ends without measuring the old page"))
               (reset! ready true)
               (rx/push! (first @retries) :stale)
               (rx/push! measure$ :stale)
               (t/is (= 1 (count @commits)) "no stale geometry commit")
               (t/is (= 50 (width)))
               (ptk/emit! store (dwsh/update-shapes [rect-id] #(assoc % :name "After")))
               (t/is (= "After" (rect-name)))
               (t/is (not= paste-group (:undo-group (peek @commits))))
               (t/is (= 2 (count (history))))
               (when (= 2 (count (history)))
                 (let [[paste-row edit-row] (mapv :history-id (history))]
                   (ptk/emit! store dwu/undo)
                   (t/is (= ["Before" "#ff0000"] [(rect-name) (color)]))
                   (ptk/emit! store dwu/redo)
                   (t/is (= ["After" "#ff0000"] [(rect-name) (color)]))
                   (ptk/emit! store (dwu/undo-to-index -1))
                   (t/is (= ["Before" before] [(rect-name) (color)]))
                   (ptk/emit! store (dwu/undo-to-index 0 paste-row))
                   (t/is (= ["Before" "#ff0000"] [(rect-name) (color)]))
                   (ptk/emit! store (dwu/undo-to-index 1 edit-row))
                   (t/is (= ["After" "#ff0000"] [(rect-name) (color)]))))))
           (await (tha/->promise (wrf/settled ids))))))
      (finally
        (rx/dispose! undo-sub)
        (rx/dispose! sub)
        (rx/dispose! store)
        (rx/end! measure$)
        (run! rx/end! @retries)
        (thw/teardown-wasm-mocks!)))))

(t/deftest ^:async changing-pages-closes-the-paste-undo-while-a-font-is-pending
  (await (check-props-paste-resize :font)))

(t/deftest ^:async changing-pages-closes-the-paste-undo-after-the-resize-enters-the-batch
  (await (check-props-paste-resize :batch)))

(t/deftest ^:async a-paste-undo-stays-open-until-both-text-resizes-finish
  (await (check-props-paste-resize :shared)))

(defn- paste-fill-rect
  "Pastes a fill-width rect into a board built with `board-attrs` and
  calls `check` with the pasted rect and the board read back from the file."
  [board-attrs check]
  (t/async
    done
    (let [file     (-> (cthf/sample-file :file1)
                       (ctho/add-frame :board (merge {:x 0 :y 0 :width 100 :height 40}
                                                     board-attrs))
                       (cths/add-sample-shape :src
                                              :type :rect
                                              :x 300 :y 0 :width 32 :height 16
                                              :layout-item-h-sizing :fill
                                              :layout-item-v-sizing :fix))
          store    (ths/setup-store file)
          page     (cthf/current-page file)
          pdata    (thp/simulate-copy-shape #{(cthi/id :src)} (:objects page)
                                            {(:id file) file} page file #{} 67)]
      (ths/run-store
       store done
       [(dws/select-shape (cthi/id :board))
        (dw/paste-shapes pdata)]
       (fn [new-state]
         (let [file'   (ths/get-file-from-state new-state)
               board'  (cths/get-shape file' :board)
               pasted' (->> (:shapes board')
                            (map #(get-in (cthf/current-page file') [:objects %]))
                            first)]
           (check pasted' board')))))))

(t/deftest paste-fill-shape-into-hug-board-keeps-its-size
  (paste-fill-rect {:layout :flex
                    :layout-flex-dir :row
                    :layout-item-h-sizing :auto
                    :layout-item-v-sizing :fix}
                   (fn [pasted board]
                     (t/is (= :fix (:layout-item-h-sizing pasted)))
                     (t/is (= 32 (:width pasted)))
                     (t/is (= :auto (:layout-item-h-sizing board))))))

(t/deftest paste-fill-shape-into-fixed-board-keeps-fill
  (paste-fill-rect {:layout :flex
                    :layout-flex-dir :row
                    :layout-item-h-sizing :fix
                    :layout-item-v-sizing :fix}
                   (fn [pasted _board]
                     (t/is (= :fill (:layout-item-h-sizing pasted))))))

(t/deftest paste-fill-shape-into-board-without-layout-keeps-sizing
  (paste-fill-rect {}
                   (fn [pasted _board]
                     (t/is (= :fill (:layout-item-h-sizing pasted))))))

(defn- outer-copy-file
  "A file with a board `:dest` and a copy of Outer, which holds a nested
  copy of Inner. When `stale?`, the Inner head of the Outer main is
  detached without syncing the Outer copy."
  [stale?]
  (let [file (-> (cthf/sample-file :file1)
                 (ctho/add-frame :dest {:name "dest"})
                 (ctho/add-nested-component-with-copy :inner :inner-root :inner-child
                                                      :outer :outer-root :inner-head
                                                      :outer-copy))
        page (cthf/current-page file)]
    (if stale?
      (cthf/apply-changes
       file
       (cli/generate-detach-instance
        (-> (pcb/empty-changes nil)
            (pcb/with-page page)
            (pcb/with-objects (:objects page)))
        page
        {(:id file) file}
        (cthi/id :inner-head))
       :validate? false)
      file)))

(defn- paste-outer-copy
  "Copies the Outer copy of `file`, pastes it into `:dest` and calls `check`
  with the file after the paste. `extra-events` run after the paste."
  [file extra-events check]
  (t/async
    done
    (let [store (ths/setup-store file)
          page  (cthf/current-page file)
          pdata (thp/simulate-copy-shape #{(cthi/id :outer-copy)} (:objects page)
                                         {(:id file) file} page file #{} 67)]
      (ths/run-store
       store done
       (into [(tohs/watch-undo-stack)
              (dws/select-shape (cthi/id :dest))
              (dw/paste-shapes pdata)]
             extra-events)
       (fn [new-state]
         (check (ths/get-file-from-state new-state)))))))

(defn- pasted-outer-copy
  [file]
  (let [page  (cthf/current-page file)
        dest  (cths/get-shape file :dest)]
    (get-in page [:objects (first (:shapes dest))])))

(t/deftest paste-stale-copy-repairs-pasted-shapes
  (let [file (outer-copy-file true)]
    (t/is (seq (cfv/validate-shape (cthi/id :outer-copy) file (cthf/current-page file) {})))
    (paste-outer-copy
     file []
     (fn [file']
       (let [page'   (cthf/current-page file')
             pasted' (pasted-outer-copy file')]
         (t/is (some? pasted'))
         (t/is (empty? (cfv/validate-shape (:id pasted') file' page' {})))
         (t/is (= (cths/get-shape file :outer-copy) (cths/get-shape file' :outer-copy)))
         (t/is (= (cths/get-shape file :outer-root) (cths/get-shape file' :outer-root))))))))

(t/deftest paste-valid-copy-keeps-refs
  (let [file (outer-copy-file false)]
    (paste-outer-copy
     file []
     (fn [file']
       (let [page'     (cthf/current-page file')
             pasted'   (pasted-outer-copy file')
             original  (cths/get-shape file :outer-copy)
             ref-keys  (fn [shape] (select-keys shape [:shape-ref :component-id :component-file]))
             child-of  (fn [objects shape] (get objects (first (:shapes shape))))]
         (t/is (empty? (cfv/validate-shape (:id pasted') file' page' {})))
         (t/is (= (ref-keys original) (ref-keys pasted')))
         (t/is (= (ref-keys (child-of (:objects (cthf/current-page file)) original))
                  (ref-keys (child-of (:objects page') pasted')))))))))

(t/deftest paste-stale-copy-undo-removes-pasted-shapes
  (t/async
    done
    (let [file  (outer-copy-file true)
          store (ths/setup-store file)
          page  (cthf/current-page file)
          pdata (thp/simulate-copy-shape #{(cthi/id :outer-copy)} (:objects page)
                                         {(:id file) file} page file #{} 67)]
      (ths/run-store
       store identity
       [(tohs/watch-undo-stack)
        (dws/select-shape (cthi/id :dest))
        (dw/paste-shapes pdata)]
       (fn [new-state]
         (let [file'   (ths/get-file-from-state new-state)
               pasted' (pasted-outer-copy file')]
           (t/is (some? pasted'))
           (t/is (empty? (cfv/validate-shape (:id pasted') file' (cthf/current-page file') {}))))))

      (ths/run-store
       store done
       [dwu/undo]
       (fn [undone-state]
         (let [file' (ths/get-file-from-state undone-state)]
           (t/is (empty? (:shapes (cths/get-shape file' :dest))))
           (t/is (= (set (keys (:objects (cthf/current-page file))))
                    (set (keys (:objects (cthf/current-page file'))))))))
       (tohs/stop-on ::dwu/undo)))))
