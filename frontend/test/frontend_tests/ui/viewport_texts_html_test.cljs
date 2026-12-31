;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.viewport-texts-html-test
  "How the SVG renderer measures text shapes and commits the result."
  (:require
   ["jsdom" :refer [JSDOM]]
   ["react" :as react]
   ["react-dom" :as rd]
   ["react-dom/client" :as rdc]
   [app.common.geom.point :as gpt]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.workspace.notifications :as dwntf]
   [app.main.data.workspace.reflow :as wrf]
   [app.main.data.workspace.texts :as dwt]
   [app.main.data.workspace.undo :as dwu]
   [app.main.store :as st]
   [app.main.ui.shapes.text.html-text :as html]
   [app.main.ui.workspace.shapes.text.viewport-texts-html :as vth]
   [app.util.dom :as dom]
   [app.util.text-svg-position :as tsp]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.tokens.helpers.state :as tohs]
   [potok.v2.core :as ptk]
   [promesa.core :as p]
   [rumext.v2 :as mf]))

(def ^:private fixed-text
  {:id (uuid/next) :type :text :grow-type :fixed})

(defn- measure-text
  "Measure `shape` as the SVG renderer does and return the measurement
  promise. Kept out of the `^:async` test bodies: there, a call through the
  var compiles to an awaited wrapper that would wait for the measurement."
  ([shape]
   (measure-text shape nil nil))
  ([shape node phase]
   (#'vth/update-text-shape shape node phase)))

(defn- with-measurement
  "Run `f` with the text measurement mocked to `measurement`, a promise the
  test settles. Events emitted to the store are recorded in `emitted`."
  [measurement emitted f]
  (mock/with-mocks*
    {tsp/calc-position-data (mock/stub (constantly measurement))
     st/emit!               (mock/stub (fn [& events] (swap! emitted into events) nil))}
    (await (f))))

(t/deftest ^:async measurement-promise-settles-with-the-measurement
  (let [measurement (p/deferred)
        emitted     (atom [])
        settled?    (atom false)]
    (await
     (with-measurement
       measurement
       emitted
       (^:async fn []
         (let [result (p/finally (measure-text fixed-text)
                                 #(reset! settled? true))]
           (await (async/settle))
           (t/is (false? @settled?)
                 "the promise stays pending while the text is measured")
           (p/resolve measurement [])
           (await result)
           (t/is (true? @settled?)
                 "the promise settles once the measurement settles")
           (t/is (some #(= ::dwt/clean-text-modifier (ptk/type %)) @emitted)
                 "the measurement completes and cleans the text modifier")))))))

(t/deftest ^:async failed-measurement-resolves-to-nil
  (let [measurement (p/deferred)]
    (await
     (with-measurement
       measurement
       (atom [])
       (^:async fn []
         (let [result (measure-text fixed-text)]
           (p/reject measurement (ex-info "measure failed" {}))
           (t/is (nil? (await result))
                 "a failed measurement resolves to nil")))))))

(def ^:private fragment
  "A position-data fragment inside the box of `text`."
  {:x 0 :y 17 :width 100 :height 17 :text "label"})

(defn- text
  [grow-type touched]
  {:id (uuid/next) :type :text :grow-type grow-type :touched touched
   :x 0 :y 0 :width 200 :height 17
   :points [(gpt/point 0 0) (gpt/point 200 0) (gpt/point 200 17) (gpt/point 0 17)]
   :position-data [fragment]})

(defn- by-id
  [& shapes]
  (into {} (map (juxt :id identity)) shapes))

(defn- in-copy
  [shape]
  (assoc shape :shape-ref (uuid/next)))

(t/deftest copy-heal-phases-checks-auto-grow-texts-in-copies
  (let [fixed     (in-copy (text :fixed #{:content-group}))
        unknown   (in-copy (text nil #{:content-group}))
        main      (text :auto-height #{:content-group})
        untouched (in-copy (text :auto-height nil))
        geometry  (in-copy (text :auto-height #{:geometry-group}))
        override  (in-copy (text :auto-width #{:content-group}))]
    (t/is (= {(:id untouched) :check
              (:id geometry)  :check
              (:id override)  :check}
             (vth/copy-heal-phases (by-id fixed unknown main untouched geometry override)))
          (str "every auto-grow text in a copy is checked, also one nested in a "
               "main that overrides it, which has no touched flag of its own; "
               "texts of a main and fixed texts are not"))))

(t/deftest unchanged-copy-is-measured-in-the-check-phase
  (let [copy (text :auto-height #{:content-group})]
    (t/is (vth/text-changed? copy copy :check)
          "an unchanged copy waiting for its check is measured")
    (t/is (not (vth/text-changed? copy copy nil))
          "once checked, an unchanged copy is left alone")
    (t/is (not (vth/text-changed? copy copy :settle))
          "a copy waiting to settle is measured only once its heal resize changes it")))

(defn- measure-with-box
  "Measure `shape` in heal `phase` with its layout box measured at `width` x
  `height`. Resolves to the events emitted to the store and the next heal
  phase. The resize and position-data requests are recorded as `::resize`
  and `::position-data` events carrying their options."
  ([shape phase width height]
   (measure-with-box shape phase width height [fragment]))
  ([shape phase width height position-data]
   (let [emitted (atom [])
         record  (fn [type] (fn [& args] (ptk/data-event type {:opts (last args)})))]
     (->> (mock/with-mocks*
            {tsp/calc-position-data   (mock/stub (constantly (p/resolved position-data)))
             dom/query                (mock/stub (constantly #js {}))
             dom/get-bounding-rect    (mock/stub (constantly {:width width :height height}))
             dwt/resize-text          (mock/stub (record ::resize))
             dwt/update-position-data (mock/stub (record ::position-data))
             st/emit!                 (mock/stub (fn [& events] (swap! emitted into events) nil))}
            (await (measure-text shape #js {} phase)))
          (p/fmap (fn [next-phase] {:events @emitted :next next-phase}))))))

(defn- committed
  "Options of the `type` request among `events`, `::none` if there is none."
  [type events]
  (or (some #(when (= type (ptk/type %)) (or (:opts (deref %)) {})) events)
      ::none))

(def ^:private no-undo {:save-undo? false})

(t/deftest ^:async check-phase-heals-a-drifted-copy-without-undo
  (let [{:keys [events next]}
        (await (measure-with-box (text :auto-height #{:content-group}) :check 200 34))]
    (t/is (= no-undo (committed ::resize events))
          "a copy measured taller than its stored box is resized, with no undo step")
    (t/is (= no-undo (committed ::position-data events))
          "its position-data is written with the new layout, with no undo step")
    (t/is (= :settle next)
          "the measurement caused by the resize belongs to the heal")))

(t/deftest ^:async check-phase-leaves-a-matching-copy-alone
  (let [{:keys [events next]}
        (await (measure-with-box (text :auto-height #{:content-group}) :check 200 17.4))]
    (t/is (= ::none (committed ::resize events))
          "a copy that matches its stored box is not resized")
    (t/is (= ::none (committed ::position-data events))
          "nor is its position-data written back")
    (t/is (some #(= ::dwt/clean-text-modifier (ptk/type %)) events)
          "the measurement still completes")
    (t/is (nil? next)
          "the heal ends")))

(t/deftest ^:async check-phase-heals-a-copy-without-position-data
  (let [copy (assoc (text :auto-height #{:content-group}) :position-data nil)
        {:keys [events next]} (await (measure-with-box copy :check 200 17.4))]
    (t/is (= no-undo (committed ::position-data events))
          "a copy that lost its position-data in a sync gets it back, with no undo step")
    (t/is (= ::none (committed ::resize events))
          "a copy whose size did not drift is not resized")
    (t/is (nil? next)
          "nothing resizes it, so the heal ends")))

(t/deftest ^:async check-phase-heals-a-drifted-copy-without-position-data
  (let [copy (assoc (text :auto-height #{:content-group}) :position-data nil)
        {:keys [events next]} (await (measure-with-box copy :check 200 34))]
    (t/is (= no-undo (committed ::resize events))
          "a drifted copy without position-data is resized, with no undo step")
    (t/is (= no-undo (committed ::position-data events))
          "and gets its position-data back, with no undo step")
    (t/is (= :settle next)
          "the measurement caused by the resize belongs to the heal")))

(t/deftest ^:async check-phase-commits-nothing-when-it-cannot-measure
  (let [{:keys [events]}
        (await (measure-with-box (text :auto-height #{:content-group}) :check 0 0))]
    (t/is (= ::none (committed ::resize events))
          "an empty layout box is not a size")
    (t/is (= ::none (committed ::position-data events))
          "nothing is written for a text that could not be measured")))

(t/deftest ^:async settle-phase-commits-without-undo
  (let [{:keys [events next]}
        (await (measure-with-box (text :auto-height #{:content-group}) :settle 200 34))]
    (t/is (= no-undo (committed ::resize events))
          "the measurement after a heal resize records no undo step")
    (t/is (= no-undo (committed ::position-data events))
          "nor does its position-data")
    (t/is (nil? next)
          "the heal ends")))

(t/deftest ^:async no-phase-commits-as-usual
  (let [{:keys [events next]}
        (await (measure-with-box (text :auto-height nil) nil 200 17.4))]
    (t/is (= {} (committed ::resize events))
          "outside a heal, a size within 1px is still committed, with undo")
    (t/is (= {} (committed ::position-data events))
          "and so is the position-data")
    (t/is (nil? next))))

(def ^:private fallback-font-position-data
  "Position-data measured with a font that failed to load."
  (with-meta [fragment] {::tsp/font-failed true}))

(t/deftest font-failed-reads-the-measurement-mark
  (t/is (tsp/font-failed? fallback-font-position-data))
  (t/is (not (tsp/font-failed? [fragment]))))

(t/deftest ^:async check-phase-writes-no-size-from-a-fallback-font
  (let [{:keys [events next]}
        (await (measure-with-box (text :auto-height #{:content-group}) :check 200 34
                                 fallback-font-position-data))]
    (t/is (= ::none (committed ::resize events))
          "a size laid out with a fallback font is not written on page open")
    (t/is (= ::none (committed ::position-data events))
          "nor its position-data")
    (t/is (nil? next)
          "the heal ends")))

(t/deftest ^:async check-phase-restores-position-data-with-a-fallback-font
  (let [copy (assoc (text :auto-height #{:content-group}) :position-data nil)
        {:keys [events]}
        (await (measure-with-box copy :check 200 34 fallback-font-position-data))]
    (t/is (= no-undo (committed ::position-data events))
          "a copy without position-data still gets it, with no undo step")
    (t/is (= ::none (committed ::resize events))
          "but its size is not written")))

(t/deftest ^:async no-phase-commits-a-fallback-font-size-as-usual
  (let [{:keys [events]}
        (await (measure-with-box (text :auto-height nil) nil 200 34
                                 fallback-font-position-data))]
    (t/is (= {} (committed ::resize events))
          "outside a heal, the measured size is committed as before")))

;; The heal phases through the mounted renderer: a text is measured when it
;; mounts, and how often it mounts depends on its phase.

(def ^:private measured-text
  "Stands in for `html/text-shape*`: a node to measure, with no content."
  (react/forwardRef
   (fn [_props ref]
     (react/createElement "div" #js {:ref ref :className "measured-text"}))))

(defn- next-immediate
  "Resolves after the tasks React's scheduler queued with `setImmediate`
  so far have run."
  []
  (js/Promise. (fn [resolve] (js/setImmediate resolve))))

(defn- mount-text-changes
  "Mount `text-changes-renderer` in a jsdom document. Returns `:render`,
  which renders it with a map of text shapes, `:measuring`, the number of
  texts mounted to be measured, `:errors`, what React reported, and
  `:unmount`, which resolves once React's scheduler has run. react-dom
  reads the global `window`, so the jsdom one stays installed until then."
  []
  (let [errors    (atom [])
        on-error  (fn [error _info] (swap! errors conj error))
        window    (.-window (JSDOM. "<!doctype html><div id=\"root\"></div>"))
        container (.getElementById (.-document window) "root")
        root      (rdc/createRoot container #js {:onUncaughtError on-error
                                                 :onCaughtError on-error
                                                 :onRecoverableError on-error})
        previous  (.-window js/globalThis)]
    (set! (.-window js/globalThis) window)
    {:render    (fn [shapes]
                  (rd/flushSync
                   #(.render root (mf/element vth/text-changes-renderer
                                              #js {"text-shapes" shapes}))))
     :measuring #(.-length (.querySelectorAll container ".measured-text"))
     :errors    #(deref errors)
     :unmount   (fn []
                  (rd/flushSync #(.unmount root))
                  (p/finally (next-immediate)
                             #(set! (.-window js/globalThis) previous)))}))

(defn- with-text-changes
  "Run `(f mount counts)` with `text-changes-renderer` mounted and every
  text measured `height` px tall. `counts` returns the number of
  measurements so far and the options of each resize request. Resolves
  once `f` settles and the renderer is unmounted."
  [height f]
  (let [measures (atom 0)
        resizes  (atom [])]
    (mock/with-mocks*
      {tsp/calc-position-data   (mock/stub (fn [_id]
                                             (swap! measures inc)
                                             (p/resolved [fragment])))
       dom/query                (mock/stub (constantly #js {}))
       dom/get-bounding-rect    (mock/stub (constantly {:width 200 :height height}))
       dwt/resize-text          (mock/stub (fn [& args]
                                             (swap! resizes conj (last args))
                                             (ptk/data-event ::resize {})))
       dwt/update-position-data (mock/stub (fn [& _] (ptk/data-event ::position-data {})))
       wrf/run-pending!         (mock/stub (fn [_kind _ids f] (f)))
       html/text-shape*         measured-text
       st/emit!                 (mock/stub (constantly nil))}
      (let [mount  (mount-text-changes)
            counts (fn [] {:measures @measures :resizes @resizes})]
        (await (f mount counts))
        (await ((:unmount mount)))))))

(t/deftest ^:async drifted-copy-is-measured-once-to-check-and-once-to-settle
  (let [copy    (in-copy (text :auto-height nil))
        resized (assoc copy :height 34)]
    (await
     (with-text-changes
       34
       (^:async fn [{:keys [render measuring errors]} counts]
         (render (by-id copy))
         (await (async/wait-for #(zero? (measuring)) "the check measurement ends"))
         (t/is (= {:measures 1 :resizes [no-undo]} (counts))
               "the check measures the copy once and resizes it, with no undo step")

         (render (by-id resized))
         (await (async/wait-for #(zero? (measuring)) "the settle measurement ends"))
         (t/is (= {:measures 2 :resizes [no-undo no-undo]} (counts))
               "the heal resize measures it once more, with no undo step")

         (render (by-id resized))
         (await (async/settle))
         (t/is (= 2 (:measures (counts)))
               "once settled, the copy is not measured again")
         (t/is (empty? (errors))))))))

(t/deftest ^:async matching-copy-is-measured-once
  (let [copy (in-copy (text :auto-height nil))]
    (await
     (with-text-changes
       17.4
       (^:async fn [{:keys [render measuring errors]} counts]
         (render (by-id copy))
         (await (async/wait-for #(zero? (measuring)) "the check measurement ends"))
         (t/is (= {:measures 1 :resizes []} (counts))
               "the check measures the copy once and leaves its size alone")

         (render (by-id copy))
         (await (async/settle))
         (t/is (= 1 (:measures (counts)))
               "once checked, the copy is not measured again")
         (t/is (empty? (errors))))))))

(def ^:private measured
  "The position-data a browser saves for a text."
  [(assoc fragment :fills [])])

;; Which client measures a text two of them have open. Each browser may lay
;; the same text out at another size, so a change that arrives already measured
;; by its author is not measured again: each would overwrite the other.

(defn- file-with-text
  "A file whose page holds the auto-width text `:label`, already measured."
  []
  (-> (cthf/sample-file :file1)
      (cths/add-sample-shape :label
                             :type :text
                             :grow-type :auto-width
                             :content (txt/change-text nil "label")
                             :position-data measured)))

(defn- open-file
  [file]
  (ths/setup-store (assoc file :revn 0 :vern 0) {:renderer :svg}))

(defn- commit
  "An event that applies `changes` to the open file: an edit of the user when
  `source` is `:local`, the message with the edit of a peer when `:remote`."
  [store source changes]
  (let [file (ths/get-file-from-state @store)]
    (if (= :local source)
      (dch/commit {:file-id (:id file)
                   :file-revn (:revn file)
                   :file-vern (:vern file)
                   :save-undo? false
                   :redo-changes changes
                   :undo-changes []})
      (dwntf/handle-file-change {:type :file-change
                                 :profile-id (uuid/next)
                                 :file-id (:id file)
                                 :session-id (uuid/next)
                                 :revn (inc (:revn file))
                                 :vern (:vern file)
                                 :changes changes}))))

(defn- commit-attrs
  "The `commit` that sets `attrs` of the text `:label`."
  [store source attrs]
  (commit store source [{:type :mod-obj
                         :page-id (:current-page-id @store)
                         :id (cthi/id :label)
                         :operations (mapv (fn [[attr val]]
                                             {:type :set :attr attr :val val})
                                           attrs)}]))

(defn- get-label
  [store]
  (cths/get-shape (ths/get-file-from-state @store) :label))

(defn- ^:async measured-after?
  "Whether the text `:label` must be measured once `event` runs on `store`."
  [store event]
  (let [before (get-label store)]
    (await (ths/run-store-promise store [event]))
    (vth/text-changed? before (get-label store) nil)))

(t/deftest ^:async a-text-changed-by-a-peer-is-not-measured
  (let [file  (file-with-text)
        store (open-file file)]
    (t/is (false? (await (measured-after? store (commit-attrs store :remote
                                                              {:width 300
                                                               :position-data (assoc-in measured [0 :width] 300)})))))
    (t/is (= 300 (:width (get-label store)))
          "the size its author measured is kept")))

(t/deftest ^:async a-text-changed-by-a-peer-and-then-by-the-user-is-measured
  (let [file  (file-with-text)
        store (open-file file)]
    (await (measured-after? store (commit-attrs store :remote {:width 300})))
    (t/is (true? (await (measured-after? store (commit-attrs store :local {:width 200})))))))

;; Scenario: the user resizes a text and, before the viewport renders it and
;; the change is saved, a peer moves the same text.
(t/deftest ^:async an-unsaved-text-change-is-measured-when-a-peer-changes-the-text-too
  (let [file   (file-with-text)
        store  (open-file file)
        before (get-label store)
        local  (commit-attrs store :local {:width 200})]
    (await (ths/run-store-promise store [local
                                         #(assoc % :persistence {:buffer [@local]})
                                         (commit-attrs store :remote {:y 50})]))
    (t/is (= [200 50] ((juxt :width :y) (get-label store))))
    (t/is (true? (vth/text-changed? before (get-label store) nil)))))

(defn- add-label
  "The edit of a peer that adds the text `:label` with `position-data` to the
  open file, which does not have it."
  [store position-data]
  (let [added (-> (file-with-text)
                  (cths/get-shape :label)
                  (assoc :position-data position-data
                         :parent-id uuid/zero
                         :frame-id uuid/zero))]
    (commit store :remote [{:type :add-obj
                            :page-id (:current-page-id @store)
                            :id (:id added)
                            :parent-id uuid/zero
                            :frame-id uuid/zero
                            :obj added}])))

(t/deftest ^:async a-text-added-and-measured-by-a-peer-is-not-measured
  (let [file  (cthf/sample-file :file1)
        store (open-file file)]
    (t/is (false? (await (measured-after? store (add-label store measured)))))
    (t/is (some? (get-label store)) "the text is on the page")))

;; The SVG renderer draws nothing for a text without position-data, so when
;; its author left before measuring it, somebody else has to.
(t/deftest ^:async a-text-a-peer-added-but-did-not-measure-is-measured
  (let [file  (cthf/sample-file :file1)
        store (open-file file)]
    (t/is (true? (await (measured-after? store (add-label store nil)))))
    (t/is (true? (vth/text-changed? (get-label store) (get-label store) nil))
          "also when its page is opened later")))

;; The SVG renderer draws the text from its position-data, so without a new
;; one it would keep showing the old text.
(t/deftest ^:async new-content-a-peer-did-not-measure-is-measured
  (let [file  (file-with-text)
        store (open-file file)]
    (t/is (true? (await (measured-after?
                         store
                         (commit-attrs store :remote {:content (txt/change-text nil "longer label")})))))))

(t/deftest ^:async new-content-a-peer-measured-is-not-measured
  (let [file  (file-with-text)
        store (open-file file)
        event (commit-attrs store :remote
                            {:content       (txt/change-text nil "longer label")
                             :width         300
                             :position-data (assoc-in measured [0 :text] "longer label")})]
    (t/is (false? (await (measured-after? store event))))))

;; Scenario: the author saves new content before measuring it, as the edits of
;; a plugin do. This browser draws the text meanwhile, but the size stays the
;; one of its author.
(t/deftest ^:async new-content-a-peer-did-not-measure-keeps-the-size-of-its-author
  (let [file    (file-with-text)
        store   (open-file file)
        before  (get-label store)
        content (txt/change-text nil "longer label")]
    (await (ths/run-store-promise store [(commit-attrs store :remote {:content content})]))
    (await
     (with-text-changes
       34
       (^:async fn [{:keys [render measuring errors]} counts]
         (render (by-id before))
         (render (by-id (get-label store)))
         (await (async/wait-for #(zero? (measuring)) "the measurement ends"))
         (t/is (= {:measures 1 :resizes []} (counts)))
         (t/is (empty? (errors))))))))

;; Scenario: as above, and the author moves the text while the position-data this
;; browser wrote is not saved yet. That one is put back on top of the change, so
;; the text would be drawn, and saved, where it no longer is.
(t/deftest ^:async unsaved-position-data-is-written-again-when-the-author-moves-the-text
  (let [file    (file-with-text)
        store   (open-file file)
        derived (commit-attrs store :local {:position-data (assoc-in measured [0 :width] 120)})
        _       (await (measured-after? store (commit-attrs store :remote {:content (txt/change-text nil "longer label")})))
        _       (await (measured-after? store derived))
        _       (await (ths/run-store-promise store [#(assoc % :persistence {:buffer [@derived]})]))
        before  (get-label store)
        moved   {:x 50 :width 300 :position-data (assoc-in measured [0 :x] 50)}
        _       (await (measured-after? store (commit-attrs store :remote moved)))
        after   (get-label store)]
    (t/is (= [50 300] ((juxt :x :width) after)))
    (await
     (with-text-changes
       34
       (^:async fn [{:keys [render measuring errors]} counts]
         (render (by-id before))
         (render (by-id after))
         (await (async/wait-for #(zero? (measuring)) "the measurement ends"))
         (t/is (= {:measures 1 :resizes []} (counts))
               "it is drawn again where it is now, with the size of its author")
         (t/is (empty? (errors))))))))

;; Scenario: as above, and the size measured by the author arrives while this
;; browser is still measuring the position-data.
(t/deftest ^:async the-size-of-the-author-arriving-during-a-measurement-is-kept
  (let [file    (file-with-text)
        store   (open-file file)
        before  (get-label store)
        _       (await (measured-after? store (commit-attrs store :remote {:content (txt/change-text nil "longer label")})))
        content (get-label store)
        _       (await (measured-after? store (commit-attrs store :remote {:width 300})))
        sized   (get-label store)]
    (await
     (with-text-changes
       34
       (^:async fn [{:keys [render measuring errors]} counts]
         (render (by-id before))
         (render (by-id content))
         (render (by-id sized))
         (await (async/wait-for #(zero? (measuring)) "the measurements end"))
         (t/is (= [] (:resizes (counts))))
         (t/is (empty? (errors))))))))

;; Scenario: a peer changes a style used by the texts of a page they do not have
;; open. That clears the position-data of those texts, and leaves the
;; measurement to whoever has the page open.
(t/deftest ^:async a-measurement-cleared-by-a-peer-is-made-again-with-its-size
  (let [file    (file-with-text)
        store   (open-file file)
        before  (get-label store)
        _       (await (measured-after? store (commit-attrs store :remote {:content (txt/change-text nil "longer label")
                                                                           :position-data nil})))
        cleared (get-label store)]
    (await
     (with-text-changes
       34
       (^:async fn [{:keys [render errors]} counts]
         (render (by-id before))
         (render (by-id cleared))
         (await (async/wait-for #(pos? (:measures (counts))) "the text is measured"))
         (await (async/settle))
         (t/is (= 1 (count (:resizes (counts)))))
         (t/is (empty? (errors))))))))

(t/deftest ^:async a-text-of-a-peer-still-unmeasured-when-its-page-opens-gets-its-size
  (let [file  (cthf/sample-file :file1)
        store (open-file file)]
    (await (measured-after? store (add-label store nil)))
    (await
     (with-text-changes
       34
       (^:async fn [{:keys [render errors]} counts]
         (render (by-id (get-label store)))
         (await (async/wait-for #(pos? (:measures (counts))) "the text is measured"))
         (await (async/settle))
         (t/is (= 1 (count (:resizes (counts)))))
         (t/is (empty? (errors))))))))

;; Scenario: a plugin of a peer adds a text, which is saved before it is
;; measured, on the page this browser shows.
(t/deftest ^:async a-text-a-peer-just-added-keeps-the-size-of-its-author
  (let [file  (cthf/sample-file :file1)
        store (open-file file)]
    (await (measured-after? store (add-label store nil)))
    (await
     (with-text-changes
       34
       (^:async fn [{:keys [render errors]} counts]
         (render {})
         (render (by-id (get-label store)))
         (await (async/wait-for #(pos? (:measures (counts))) "the text is measured"))
         (await (async/settle))
         (t/is (= {:measures 1 :resizes []} (counts)))
         (t/is (empty? (errors))))))))

;; Scenario: the user edits a text without changing its size, a peer writes a
;; longer one, and the user undoes. The undo brings the short text back, but its
;; entry holds no size.
(t/deftest ^:async a-text-the-user-restores-over-the-one-of-a-peer-is-measured
  (let [file  (file-with-text)
        store (open-file file)
        edit  (fn [content position-data]
                [{:type :mod-obj
                  :page-id (cthf/current-page-id file)
                  :id (cthi/id :label)
                  :operations [{:type :set :attr :content :val content}
                               {:type :set :attr :position-data :val position-data}]}])
        short (:content (get-label store))]
    (ptk/emit! store (tohs/watch-undo-stack))
    (await (measured-after? store (dch/commit-changes
                                   {:redo-changes (edit (txt/change-text nil "LABEL")
                                                        (assoc-in measured [0 :text] "LABEL"))
                                    :undo-changes (edit short measured)})))
    (await (measured-after? store (commit-attrs store :remote
                                                {:content       (txt/change-text nil "longer label")
                                                 :width         300
                                                 :position-data (assoc-in measured [0 :text] "longer label")})))
    (t/is (true? (await (measured-after? store dwu/undo))))
    (t/is (= short (:content (get-label store))) "the undo was applied")))
