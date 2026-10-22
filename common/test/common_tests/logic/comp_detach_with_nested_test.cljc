;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.logic.comp-detach-with-nested-test
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.logic.instances :as cli]
   [app.common.test-helpers.components :as thc]
   [app.common.test-helpers.compositions :as tho]
   [app.common.test-helpers.files :as thf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.normalize :as thn]
   [app.common.test-helpers.shapes :as ths]
   [app.common.types.component :as ctk]
   [clojure.test :as t]))

(t/use-fixtures :each thi/test-fixture)

(t/deftest undo-of-detach-restores-overrides-and-remote-sync-state
  (let [file (-> (thf/sample-file :file1)
                 (tho/add-simple-component-with-copy
                  :component1 :main-root :main-child :copy-root
                  :copy-root-params {:children-labels [:copy-child]})
                 (ths/update-shape :copy-root :opacity 0.4)
                 (ths/update-shape :copy-child :fills
                                   (ths/sample-fills-color :fill-color "#ff0000"))
                 (ths/update-shape :copy-child :remote-synced true))
        page (thf/current-page file)
        changes (cli/generate-detach-component (pcb/empty-changes)
                                               (thi/id :copy-root) (:data file)
                                               (:id page) {(:id file) file})
        detached (thf/apply-changes file changes)
        undone (thf/apply-changes detached {:redo-changes (:undo-changes changes)})]
    (t/is (nil? (:shape-ref (ths/get-shape detached :copy-root))))
    (t/is (nil? (:touched (ths/get-shape detached :copy-child))))
    (t/is (= (thn/normalize-file file) (thn/normalize-file undone)))))

;; Related .penpot file: common/test/cases/detach-with-nested.penpot
(defn- setup-file
  []
  ;; {:r-ellipse} [:name Ellipse, :type :frame]                         # [Component :c-ellipse]
  ;;     :ellipse [:name Ellipse, :type :circle] 
  ;; {:r-rectangle} [:name Rectangle, :type :frame]                     # [Component :c-rectangle]
  ;;     :rectangle [:name rectangle, :type :rect] 
  ;; {:board-with-ellipse} [:name Board with ellipse, :type :frame]     # [Component :c-board-with-ellipse]
  ;;     :nested-h-ellipse [:name Ellipse, :type :frame]                @--> :r-ellipse
  ;;         :nested-ellipse [:name Ellipse, :type :circle]             ---> :ellipse
  ;; {:board-with-rectangle} [:name Board with rectangle, :type :frame] # [Component :c-board-with-rectangle]
  ;;     :nested-h-rectangle [:name Rectangle, :type :frame]            @--> :r-rectangle
  ;;         :nested-rectangle [:name rectangle, :type :rect]           ---> :rectangle
  ;; {:big-board} [:name Big Board, :type :frame]                       # [Component :c-big-board]
  ;;     :h-board-with-ellipse [:name Board with ellipse, :type :frame] @--> :board-with-ellipse
  ;;         :nested2-h-ellipse [:name Ellipse, :type :frame]           @--> :nested-h-ellipse
  ;;             :nested2-ellipse [:name Ellipse, :type :circle]        ---> :nested-ellipse
  (-> (thf/sample-file :file1)

      (tho/add-simple-component :c-ellipse :r-ellipse :ellipse
                                :root-params {:name "Ellipse"}
                                :child-params {:name "Ellipse" :type :circle})

      (tho/add-simple-component :c-rectangle :r-rectangle :rectangle
                                :root-params {:name "Rectangle"}
                                :child-params {:name "rectangle" :type :rect})

      (tho/add-frame :board-with-ellipse :name "Board with ellipse")
      (thc/instantiate-component :c-ellipse :nested-h-ellipse :parent-label :board-with-ellipse
                                 :children-labels [:nested-ellipse])
      (thc/make-component :c-board-with-ellipse :board-with-ellipse)

      (tho/add-frame :board-with-rectangle :name "Board with rectangle")
      (thc/instantiate-component :c-rectangle :nested-h-rectangle :parent-label :board-with-rectangle
                                 :children-labels [:nested-rectangle])
      (thc/make-component :c-board-with-rectangle :board-with-rectangle)

      (tho/add-frame :big-board :name "Big Board")
      (thc/instantiate-component :c-board-with-ellipse
                                 :h-board-with-ellipse
                                 :parent-label :big-board
                                 :children-labels [:nested2-h-ellipse :nested2-ellipse])
      (thc/make-component :c-big-board :big-board)))

(t/deftest test-advance-when-not-swapped
  (let [;; ==== Setup
        file (-> (setup-file)
                 (thc/instantiate-component :c-big-board
                                            :copy-big-board
                                            :children-labels [:copy-h-board-with-ellipse
                                                              :copy-nested-h-ellipse
                                                              :copy-nested-ellipse]))

        page (thf/current-page file)

        ;; ==== Action
        changes (cli/generate-detach-instance (-> (pcb/empty-changes nil)
                                                  (pcb/with-page page)
                                                  (pcb/with-objects (:objects page)))
                                              page
                                              {(:id file) file}
                                              (thi/id :copy-big-board))
        file'   (thf/apply-changes file changes)

        ;; ==== Get
        copy-h-board-with-ellipse (ths/get-shape file' :copy-h-board-with-ellipse)
        copy-nested-h-ellipse     (ths/get-shape file' :copy-nested-h-ellipse)
        copy-nested-ellipse       (ths/get-shape file' :copy-nested-ellipse)]

    ;; ==== Check

    ;; In the normal case, children's ref (that pointed to the near main inside big-board)
    ;; are advanced to point to the new near main inside board-with-ellipse.
    (t/is (ctk/instance-root? copy-h-board-with-ellipse))
    (t/is (= (:shape-ref copy-h-board-with-ellipse) (thi/id :board-with-ellipse)))
    (t/is (not (ctk/swapped? copy-h-board-with-ellipse)))

    (t/is (ctk/instance-head? copy-nested-h-ellipse))
    (t/is (= (:shape-ref copy-nested-h-ellipse) (thi/id :nested-h-ellipse)))
    (t/is (not (ctk/swapped? copy-nested-h-ellipse)))

    (t/is (not (ctk/instance-head? copy-nested-ellipse)))
    (t/is (= (:shape-ref copy-nested-ellipse) (thi/id :nested-ellipse)))
    (t/is (not (ctk/swapped? copy-nested-ellipse)))))

(t/deftest test-advance-in-library
  (let [;; ==== Setup
        library (setup-file)
        file    (-> (thf/sample-file :file2)
                    (thc/instantiate-component :c-big-board
                                               :copy-big-board
                                               :library library
                                               :children-labels [:copy-h-board-with-ellipse
                                                                 :copy-nested-h-ellipse
                                                                 :copy-nested-ellipse]))
        page (thf/current-page file)

        ;; ==== Action
        changes (cli/generate-detach-instance (-> (pcb/empty-changes nil)
                                                  (pcb/with-page page)
                                                  (pcb/with-objects (:objects page)))
                                              page
                                              {(:id file) file
                                               (:id library) library}
                                              (thi/id :copy-big-board))
        file'   (thf/apply-changes file changes)

        ;; ==== Get
        copy-h-board-with-ellipse (ths/get-shape file' :copy-h-board-with-ellipse)
        copy-nested-h-ellipse     (ths/get-shape file' :copy-nested-h-ellipse)
        copy-nested-ellipse       (ths/get-shape file' :copy-nested-ellipse)]

    ;; ==== Check

    ;; It should the same as above, but in an external library.
    (t/is (ctk/instance-root? copy-h-board-with-ellipse))
    (t/is (= (:shape-ref copy-h-board-with-ellipse) (thi/id :board-with-ellipse)))
    (t/is (not (ctk/swapped? copy-h-board-with-ellipse)))

    (t/is (ctk/instance-head? copy-nested-h-ellipse))
    (t/is (= (:shape-ref copy-nested-h-ellipse) (thi/id :nested-h-ellipse)))
    (t/is (not (ctk/swapped? copy-nested-h-ellipse)))

    (t/is (not (ctk/instance-head? copy-nested-ellipse)))
    (t/is (= (:shape-ref copy-nested-ellipse) (thi/id :nested-ellipse)))
    (t/is (not (ctk/swapped? copy-nested-ellipse)))))

(t/deftest test-advance-in-broken-library
  (let [;; ==== Setup
        library (setup-file)
        file    (-> (thf/sample-file :file2)
                    (thc/instantiate-component :c-big-board
                                               :copy-big-board
                                               :library library
                                               :children-labels [:copy-h-board-with-ellipse
                                                                 :copy-nested-h-ellipse
                                                                 :copy-nested-ellipse]))
        page (thf/current-page file)

        ;; ==== Action
        changes (cli/generate-detach-instance (-> (pcb/empty-changes nil)
                                                  (pcb/with-page page)
                                                  (pcb/with-objects (:objects page)))
                                              page
                                              {(:id file) file}
                                              (thi/id :copy-big-board))
        file'   (thf/apply-changes file changes)

        ;; ==== Get
        copy-h-board-with-ellipse (ths/get-shape file' :copy-h-board-with-ellipse)
        copy-nested-h-ellipse     (ths/get-shape file' :copy-nested-h-ellipse)
        copy-nested-ellipse       (ths/get-shape file' :copy-nested-ellipse)]

    ;; ==== Check

    ;; If the main component cannot be found, because it's in a library that is
    ;; not available, the nested copies should be detached too.
    (t/is (not (ctk/in-component-copy? copy-h-board-with-ellipse)))
    (t/is (not (ctk/in-component-copy? copy-nested-h-ellipse)))
    (t/is (not (ctk/in-component-copy? copy-nested-ellipse)))))

(t/deftest test-dont-advance-when-swapped-copy
  (let [;; ==== Setup
        file (-> (setup-file)
                 (thc/instantiate-component :c-big-board
                                            :copy-big-board
                                            :children-labels [:copy-h-board-with-ellipse
                                                              :copy-nested-h-ellipse
                                                              :copy-nested-ellipse])
                 (thc/component-swap :copy-h-board-with-ellipse
                                     :c-board-with-rectangle
                                     :copy-h-board-with-rectangle
                                     :children-labels [:copy-nested-h-rectangle
                                                       :copy-nested-rectangle]))

        page (thf/current-page file)

        ;; ==== Action
        changes (cli/generate-detach-instance (-> (pcb/empty-changes nil)
                                                  (pcb/with-page page)
                                                  (pcb/with-objects (:objects page)))
                                              page
                                              {(:id file) file}
                                              (thi/id :copy-big-board))
        file'   (thf/apply-changes file changes)

        ;; ==== Get
        copy-h-board-with-rectangle (ths/get-shape file' :copy-h-board-with-rectangle)
        copy-nested-h-rectangle     (ths/get-shape file' :copy-nested-h-rectangle)
        copy-nested-rectangle       (ths/get-shape file' :copy-nested-rectangle)]

    ;; ==== Check

    ;; If the nested copy was swapped, there is no need to advance shape-refs,
    ;; as they already pointing to the near main inside board-with-rectangle.
    (t/is (ctk/instance-root? copy-h-board-with-rectangle))
    (t/is (= (:shape-ref copy-h-board-with-rectangle) (thi/id :board-with-rectangle)))
    (t/is (not (ctk/swapped? copy-h-board-with-rectangle)))

    (t/is (ctk/instance-head? copy-nested-h-rectangle))
    (t/is (= (:shape-ref copy-nested-h-rectangle) (thi/id :nested-h-rectangle)))
    (t/is (not (ctk/swapped? copy-nested-h-rectangle)))

    (t/is (not (ctk/instance-head? copy-nested-rectangle)))
    (t/is (= (:shape-ref copy-nested-rectangle) (thi/id :nested-rectangle)))
    (t/is (not (ctk/swapped? copy-nested-rectangle)))))

(t/deftest test-dont-advance-under-swapped-nested-copy
  (let [;; ==== Setup
        ;; :copy-big-board [:name Big Board]                                 #--> :big-board
        ;;     :copy-h-board-with-ellipse [:name Board with ellipse]         @--> :h-board-with-ellipse
        ;;         :copy-board-with-rectangle [:name Board with rectangle] @--> :nested2-h-ellipse (swapped)
        ;;             :copy-nested-h-rectangle [:name Rectangle]            @--> :nested-h-rectangle
        ;;                 :copy-nested-rectangle [:name rectangle]          ---> :nested-rectangle
        file (-> (setup-file)
                 (thc/instantiate-component :c-big-board
                                            :copy-big-board
                                            :children-labels [:copy-h-board-with-ellipse
                                                              :copy-nested-h-ellipse
                                                              :copy-nested-ellipse])
                 (thc/component-swap :copy-nested-h-ellipse
                                     :c-board-with-rectangle
                                     :copy-board-with-rectangle
                                     :children-labels [:copy-nested-h-rectangle
                                                       :copy-nested-rectangle]))

        page (thf/current-page file)

        ;; ==== Action
        changes (cli/generate-detach-instance (-> (pcb/empty-changes nil)
                                                  (pcb/with-page page)
                                                  (pcb/with-objects (:objects page)))
                                              page
                                              {(:id file) file}
                                              (thi/id :copy-big-board))
        file'   (thf/apply-changes file changes)

        ;; ==== Get
        copy-h-board-with-ellipse (ths/get-shape file' :copy-h-board-with-ellipse)
        copy-board-with-rectangle (ths/get-shape file' :copy-board-with-rectangle)
        copy-nested-h-rectangle   (ths/get-shape file' :copy-nested-h-rectangle)
        copy-nested-rectangle     (ths/get-shape file' :copy-nested-rectangle)]

    ;; ==== Check

    ;; The first level copy becomes a root copy and advances one level.
    (t/is (ctk/instance-root? copy-h-board-with-ellipse))
    (t/is (= (:shape-ref copy-h-board-with-ellipse) (thi/id :board-with-ellipse)))
    (t/is (not (ctk/swapped? copy-h-board-with-ellipse)))

    ;; The nested copy swapped in the detached copy advances by position and
    ;; stays swapped. Its children follow the main of board-with-rectangle,
    ;; so they must not advance.
    (t/is (= (:shape-ref copy-board-with-rectangle) (thi/id :nested-h-ellipse)))
    (t/is (ctk/swapped? copy-board-with-rectangle))

    (t/is (= (:shape-ref copy-nested-h-rectangle) (thi/id :nested-h-rectangle)))
    (t/is (= (:shape-ref copy-nested-rectangle) (thi/id :nested-rectangle)))))

(t/deftest test-dont-advance-under-deep-swapped-nested-copy
  (let [;; ==== Setup
        ;; {:huge-board} [:name Huge Board]                                  # [Component :c-huge-board]
        ;;     :big-board-in-huge [:name Big Board]                          @--> :big-board
        ;;         :h-board-in-huge [:name Board with ellipse]               @--> :h-board-with-ellipse
        ;;             :nested3-h-ellipse [:name Ellipse]                    @--> :nested2-h-ellipse
        ;;                 :nested3-ellipse [:name Ellipse]                  ---> :nested2-ellipse
        ;; :copy-huge-board [:name Huge Board]                               #--> :huge-board
        ;;     :copy-big-board [:name Big Board]                             @--> :big-board-in-huge
        ;;         :copy-h-board-with-ellipse [:name Board with ellipse]     @--> :h-board-in-huge
        ;;             :copy-board-with-rectangle [:name Board with rectangle] @--> :nested3-h-ellipse (swapped)
        ;;                 :copy-nested-h-rectangle [:name Rectangle]        @--> :nested-h-rectangle
        ;;                     :copy-nested-rectangle [:name rectangle]      ---> :nested-rectangle
        file (-> (setup-file)
                 (tho/add-frame :huge-board :name "Huge Board")
                 (thc/instantiate-component :c-big-board
                                            :big-board-in-huge
                                            :parent-label :huge-board
                                            :children-labels [:h-board-in-huge
                                                              :nested3-h-ellipse
                                                              :nested3-ellipse])
                 (thc/make-component :c-huge-board :huge-board)
                 (thc/instantiate-component :c-huge-board
                                            :copy-huge-board
                                            :children-labels [:copy-big-board
                                                              :copy-h-board-with-ellipse
                                                              :copy-nested-h-ellipse
                                                              :copy-nested-ellipse])
                 (thc/component-swap :copy-nested-h-ellipse
                                     :c-board-with-rectangle
                                     :copy-board-with-rectangle
                                     :children-labels [:copy-nested-h-rectangle
                                                       :copy-nested-rectangle]))

        page (thf/current-page file)

        ;; ==== Action
        changes (cli/generate-detach-instance (-> (pcb/empty-changes nil)
                                                  (pcb/with-page page)
                                                  (pcb/with-objects (:objects page)))
                                              page
                                              {(:id file) file}
                                              (thi/id :copy-huge-board))
        file'   (thf/apply-changes file changes)

        ;; ==== Get
        copy-big-board            (ths/get-shape file' :copy-big-board)
        copy-h-board-with-ellipse (ths/get-shape file' :copy-h-board-with-ellipse)
        copy-board-with-rectangle (ths/get-shape file' :copy-board-with-rectangle)
        copy-nested-h-rectangle   (ths/get-shape file' :copy-nested-h-rectangle)
        copy-nested-rectangle     (ths/get-shape file' :copy-nested-rectangle)]

    ;; ==== Check

    ;; The first level copy becomes a root copy and advances one level.
    (t/is (ctk/instance-root? copy-big-board))
    (t/is (= (:shape-ref copy-big-board) (thi/id :big-board)))
    (t/is (not (ctk/swapped? copy-big-board)))

    ;; The non-swapped nested copy under it advances one level too.
    (t/is (= (:shape-ref copy-h-board-with-ellipse) (thi/id :h-board-with-ellipse)))

    ;; The nested copy swapped two levels down advances by position and
    ;; stays swapped. Its children follow the main of board-with-rectangle,
    ;; so they must not advance.
    (t/is (= (:shape-ref copy-board-with-rectangle) (thi/id :nested2-h-ellipse)))
    (t/is (ctk/swapped? copy-board-with-rectangle))

    (t/is (= (:shape-ref copy-nested-h-rectangle) (thi/id :nested-h-rectangle)))
    (t/is (= (:shape-ref copy-nested-rectangle) (thi/id :nested-rectangle)))))

(t/deftest test-propagate-slot-when-swapped-main
  (let [;; ==== Setup
        file (-> (setup-file)
                 (thc/component-swap :nested2-h-ellipse
                                     :c-rectangle
                                     :nested2-h-rectangle
                                     :children-labels [:nested2-rectangle])
                 (thc/instantiate-component :c-big-board
                                            :copy-big-board
                                            :children-labels [:copy-h-board-with-ellipse
                                                              :copy-nested-h-rectangle
                                                              :copy-nested-rectangle]))

        page (thf/current-page file)

        ;; ==== Action
        changes (cli/generate-detach-instance (-> (pcb/empty-changes nil)
                                                  (pcb/with-page page)
                                                  (pcb/with-objects (:objects page)))
                                              page
                                              {(:id file) file}
                                              (thi/id :copy-big-board))
        file'   (thf/apply-changes file changes)

        ;; ==== Get
        copy-h-board-with-ellipse (ths/get-shape file' :copy-h-board-with-ellipse)
        copy-nested-h-rectangle   (ths/get-shape file' :copy-nested-h-rectangle)
        copy-nested-rectangle     (ths/get-shape file' :copy-nested-rectangle)]

    ;; ==== Check

    ;; This one is advanced normally, as it has not been swapped.
    (t/is (ctk/instance-root? copy-h-board-with-ellipse))
    (t/is (= (:shape-ref copy-h-board-with-ellipse) (thi/id :board-with-ellipse)))
    (t/is (not (ctk/swapped? copy-h-board-with-ellipse)))

    ;; If the nested copy has been swapped in the main, it advances by
    ;; position, and takes the swap of the near main.
    (t/is (ctk/instance-head? copy-nested-h-rectangle))
    (t/is (= (:shape-ref copy-nested-h-rectangle) (thi/id :nested-h-ellipse)))
    (t/is (ctk/swapped? copy-nested-h-rectangle))

    (t/is (not (ctk/instance-head? copy-nested-rectangle)))
    (t/is (= (:shape-ref copy-nested-rectangle) (thi/id :rectangle)))
    (t/is (not (ctk/swapped? copy-nested-rectangle)))))

(t/deftest test-propagate-touched
  (let [;; ==== Setup
        file (-> (setup-file)
                 (ths/update-shape :nested2-ellipse :fills (ths/sample-fills-color :fill-color "#fabada"))
                 (thc/instantiate-component :c-big-board
                                            :copy-big-board
                                            :children-labels [:copy-h-board-with-ellipse
                                                              :copy-nested2-h-ellipse
                                                              :copy-nested2-ellipse]))

        page                 (thf/current-page file)
        nested2-ellipse      (ths/get-shape file :nested2-ellipse)
        copy-nested2-ellipse (ths/get-shape file :copy-nested2-ellipse)

        ;; ==== Action
        changes (cli/generate-detach-instance (-> (pcb/empty-changes nil)
                                                  (pcb/with-page page)
                                                  (pcb/with-objects (:objects page)))
                                              page
                                              {(:id file) file}
                                              (thi/id :copy-big-board))
        file'   (thf/apply-changes file changes)

        ;; ==== Get
        nested2-ellipse'      (ths/get-shape file' :nested2-ellipse)
        copy-nested2-ellipse' (ths/get-shape file' :copy-nested2-ellipse)
        fills'                (:fills copy-nested2-ellipse')
        fill'                 (first fills')]

    ;; ==== Check

    ;; The touched group must be propagated to the copy, because now this copy
    ;; has the original ellipse component as near main, but its attributes have
    ;; been inherited from the ellipse inside big-board.
    (t/is (= (:touched nested2-ellipse) #{:fill-group}))
    (t/is (= (:touched copy-nested2-ellipse) nil))
    (t/is (= (:touched nested2-ellipse') #{:fill-group}))
    (t/is (= (:touched copy-nested2-ellipse') #{:fill-group}))
    (t/is (= (count fills') 1))
    (t/is (= (:fill-color fill') "#fabada"))
    (t/is (= (:fill-opacity fill') 1))))

(t/deftest test-merge-touched
  (let [;; ==== Setup
        file (-> (setup-file)
                 (ths/update-shape :nested2-ellipse :fills (ths/sample-fills-color :fill-color "#fabada"))
                 (thc/instantiate-component :c-big-board
                                            :copy-big-board
                                            :children-labels [:copy-h-board-with-ellipse
                                                              :copy-nested2-h-ellipse
                                                              :copy-nested2-ellipse])
                 (ths/update-shape :copy-nested2-ellipse :name "Modified name")
                 (ths/update-shape :copy-nested2-ellipse :fills (ths/sample-fills-color :fill-color "#abcdef")))

        page                 (thf/current-page file)
        nested2-ellipse      (ths/get-shape file :nested2-ellipse)
        copy-nested2-ellipse (ths/get-shape file :copy-nested2-ellipse)

        ;; ==== Action
        changes (cli/generate-detach-instance (-> (pcb/empty-changes nil)
                                                  (pcb/with-page page)
                                                  (pcb/with-objects (:objects page)))
                                              page
                                              {(:id file) file}
                                              (thi/id :copy-big-board))
        file'   (thf/apply-changes file changes)

        ;; ==== Get
        nested2-ellipse'      (ths/get-shape file' :nested2-ellipse)
        copy-nested2-ellipse' (ths/get-shape file' :copy-nested2-ellipse)
        fills'                (:fills copy-nested2-ellipse')
        fill'                 (first fills')]

    ;; ==== Check

    ;; If the copy have been already touched, merge the groups and preserve the modifications.
    (t/is (= (:touched nested2-ellipse) #{:fill-group}))
    (t/is (= (:touched copy-nested2-ellipse) #{:name-group :fill-group}))
    (t/is (= (:touched nested2-ellipse') #{:fill-group}))
    (t/is (= (:touched copy-nested2-ellipse') #{:name-group :fill-group}))
    (t/is (= (count fills') 1))
    (t/is (= (:fill-color fill') "#abcdef"))
    (t/is (= (:fill-opacity fill') 1))))

(t/deftest test-dont-propagete-touched-when-swapped-copy
  (let [;; ==== Setup
        file (-> (setup-file)
                 (ths/update-shape :nested-rectangle :fills (ths/sample-fills-color :fill-color "#fabada"))
                 (thc/instantiate-component :c-big-board
                                            :copy-big-board
                                            :children-labels [:copy-h-board-with-ellipse
                                                              :copy-nested2-h-ellipse
                                                              :copy-nested2-ellipse])
                 (thc/component-swap :copy-h-board-with-ellipse
                                     :c-board-with-rectangle
                                     :copy-h-board-with-rectangle
                                     :children-labels [:copy-nested2-h-rectangle
                                                       :copy-nested2-rectangle]))

        page (thf/current-page file)
        nested2-rectangle      (ths/get-shape file :nested2-rectangle)
        copy-nested2-rectangle (ths/get-shape file :copy-nested2-rectangle)

        ;; ==== Action
        changes (cli/generate-detach-instance (-> (pcb/empty-changes nil)
                                                  (pcb/with-page page)
                                                  (pcb/with-objects (:objects page)))
                                              page
                                              {(:id file) file}
                                              (thi/id :copy-big-board))
        file'   (thf/apply-changes file changes)

        ;; ==== Get
        nested2-rectangle'      (ths/get-shape file' :nested2-rectangle)
        copy-nested2-rectangle' (ths/get-shape file' :copy-nested2-rectangle)
        fills'                  (:fills copy-nested2-rectangle')
        fill'                   (first fills')]

    ;; ==== Check

    ;; If the copy has been swapped, there is nothing to propagate since it's already
    ;; pointing to the swapped near main.
    (t/is (= (:touched nested2-rectangle) nil))
    (t/is (= (:touched copy-nested2-rectangle) nil))
    (t/is (= (:touched nested2-rectangle') nil))
    (t/is (= (:touched copy-nested2-rectangle') nil))
    (t/is (= (count fills') 1))
    (t/is (= (:fill-color fill') "#fabada"))
    (t/is (= (:fill-opacity fill') 1))))

(t/deftest test-propagate-touched-when-swapped-main
  (let [;; ==== Setup
        file (-> (setup-file)
                 (thc/component-swap :nested2-h-ellipse
                                     :c-rectangle
                                     :nested2-h-rectangle
                                     :children-labels [:nested2-rectangle])
                 (ths/update-shape :nested2-rectangle :fills (ths/sample-fills-color :fill-color "#fabada"))
                 (thc/instantiate-component :c-big-board
                                            :copy-big-board
                                            :children-labels [:copy-h-board-with-ellipse
                                                              :copy-nested2-h-rectangle
                                                              :copy-nested2-rectangle]))

        page (thf/current-page file)
        nested2-rectangle      (ths/get-shape file :nested2-rectangle)
        copy-nested2-rectangle (ths/get-shape file :copy-nested2-rectangle)

        ;; ==== Action
        changes (cli/generate-detach-instance (-> (pcb/empty-changes nil)
                                                  (pcb/with-page page)
                                                  (pcb/with-objects (:objects page)))
                                              page
                                              {(:id file) file}
                                              (thi/id :copy-big-board))
        file'   (thf/apply-changes file changes)

        ;; ==== Get
        nested2-rectangle'      (ths/get-shape file' :nested2-rectangle)
        copy-nested2-rectangle' (ths/get-shape file' :copy-nested2-rectangle)
        fills'                  (:fills copy-nested2-rectangle')
        fill'                   (first fills')]

    ;; ==== Check

    ;; If the main has been swapped, there is no difference. It propagates the same as
    ;; if it were the original component.
    (t/is (= (:touched nested2-rectangle) #{:fill-group}))
    (t/is (= (:touched copy-nested2-rectangle) nil))
    (t/is (= (:touched nested2-rectangle') #{:fill-group}))
    (t/is (= (:touched copy-nested2-rectangle') #{:fill-group}))
    (t/is (= (count fills') 1))
    (t/is (= (:fill-color fill') "#fabada"))
    (t/is (= (:fill-opacity fill') 1))))

(t/deftest test-detach-copy-in-main
  (let [;; ==== Setup
        file (-> (setup-file)
                 (thc/instantiate-component :c-big-board
                                            :copy-big-board
                                            :children-labels [:copy-h-board-with-ellipse
                                                              :copy-nested-h-ellipse
                                                              :copy-nested-ellipse]))

        page (thf/current-page file)

        ;; ==== Action
        changes (cli/generate-detach-instance (-> (pcb/empty-changes nil)
                                                  (pcb/with-page page)
                                                  (pcb/with-objects (:objects page)))
                                              page
                                              {(:id file) file}
                                              (thi/id :nested-h-ellipse))
        file'   (-> (thf/apply-changes file changes :validate? false)
                    (tho/propagate-component-changes :c-board-with-ellipse)
                    (tho/propagate-component-changes :c-big-board)
                    (thf/validate-file!))

        ;; ==== Get
        nested2-h-ellipse (ths/get-shape file' :nested-h-ellipse)
        copy-nested2-h-ellipse (ths/get-shape file' :copy-nested-h-ellipse)]

    ;; ==== Check

    ;; When the nested copy inside the main is detached, their copies are unheaded.
    (t/is (not (ctk/subcopy-head? nested2-h-ellipse)))
    (t/is (not (ctk/subcopy-head? copy-nested2-h-ellipse)))))
