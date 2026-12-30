(ns frontend-tests.tokens.logic.tokens-status-test
  (:require
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as thi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.test-helpers.tokens :as tho]
   [app.common.types.shape :as cts]
   [app.common.types.text :as txt]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.main.data.persistence :as dps]
   [app.main.data.style-dictionary :as sd]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.modifiers :as dwm]
   [app.main.data.workspace.shape-layout :as dwsl]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.tokens.library-edit :as dwtl]
   [app.main.data.workspace.tokens.page-values :as pv]
   [app.main.data.workspace.tokens.propagation :as dwtp]
   [app.main.data.workspace.undo :as dwu]
   [app.main.data.workspace.wasm-text :as dwwt]
   [app.main.store :as st]
   [app.render-wasm.api :as wasm.api]
   [app.render-wasm.api.fonts :as wasm.fonts]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.pages :as thp]
   [frontend-tests.helpers.persistence :as thps]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]
   [frontend-tests.tokens.helpers.state :as tohs]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before (fn []
             (thp/reset-idmap!)
             (thw/setup-wasm-mocks!))
   :after  thw/teardown-wasm-mocks!})

(defn- setup-file
  "Create a file with several token themes and token sets, some active and
  some inactive. Returns the file map with :tokens-lib and :tokens-status
  in its :data."
  []
  (-> (tho/sample-file-with-tokens
       :lib-fn #(-> %
                    ;; Add token sets
                    (ctob/add-set (ctob/make-token-set :id (thi/new-id! :set-active)
                                                       :name "set-active"))
                    (ctob/add-set (ctob/make-token-set :id (thi/new-id! :set-inactive)
                                                       :name "set-inactive"))
                    ;; Add themes
                    (ctob/add-theme (ctob/make-token-theme :id (thi/new-id! :theme-active)
                                                           :name "theme-active"
                                                           :group "group-1"
                                                           :sets #{"set-active"}))
                    (ctob/add-theme (ctob/make-token-theme :id (thi/new-id! :theme-inactive)
                                                           :name "theme-inactive"
                                                           :group "group-1"
                                                           :sets #{"set-inactive"})))
       :status-fn #(-> %
                       (ctos/set-tokens-status #{(thi/id :theme-active)}
                                               #{(thi/id :set-active)})))))

(defn- get-tokens-status [file]
  (get-in file [:data :tokens-status]))

(defn- setup-file-with-missing-set
  "Create a file with a theme that references a set the library does not have."
  []
  (-> (tho/sample-file-with-tokens
       :lib-fn #(-> %
                    (ctob/add-set (ctob/make-token-set :id (thi/new-id! :set-active)
                                                       :name "set-active"))
                    (ctob/add-theme (ctob/make-token-theme :id (thi/new-id! :theme-missing-set)
                                                           :name "theme-missing-set"
                                                           :group "group-1"
                                                           :sets #{"set-active" "missing-set"})))
       :status-fn #(ctos/set-tokens-status % #{} #{}))))

(t/deftest test-set-token-theme-active-deactivate
  (t/async
    done
    (let [file      (setup-file)
          store     (ths/setup-store file)
          theme-id  (thi/id :theme-active)
          set-id    (thi/id :set-active)
          events    [(dwtl/set-token-theme-active theme-id false)]]

      (tohs/run-store-async
       store done events
       (fn [new-state]
         (let [file'   (ths/get-file-from-state new-state)
               status  (get-tokens-status file')]
           (t/is (not (ctos/theme-active? status theme-id))
                 "theme should be inactive after deactivation")
           (t/is (not (ctos/set-active? status set-id))
                 "set should be inactive when its theme is deactivated")))))))

(t/deftest test-set-token-theme-active-activate
  (t/async
    done
    (let [file      (setup-file)
          store     (ths/setup-store file)
          theme-id  (thi/id :theme-inactive)
          set-id    (thi/id :set-inactive)
          events    [(dwtl/set-token-theme-active theme-id true)]]

      (tohs/run-store-async
       store done events
       (fn [new-state]
         (let [file'   (ths/get-file-from-state new-state)
               status  (get-tokens-status file')]
           (t/is (ctos/theme-active? status theme-id)
                 "theme should be active after activation")
           (t/is (ctos/set-active? status set-id)
                 "set should be active when its theme is activated")))))))

(t/deftest test-toggle-token-theme-active-deactivate
  (t/async
    done
    (let [file      (setup-file)
          store     (ths/setup-store file)
          theme-id  (thi/id :theme-active)
          set-id    (thi/id :set-active)
          events    [(dwtl/toggle-token-theme-active theme-id)]]

      (tohs/run-store-async
       store done events
       (fn [new-state]
         (let [file'   (ths/get-file-from-state new-state)
               status  (get-tokens-status file')]
           (t/is (not (ctos/theme-active? status theme-id))
                 "active theme should become inactive after toggle")
           (t/is (not (ctos/set-active? status set-id))
                 "set should be inactive when its theme is toggled off")))))))

(t/deftest test-toggle-token-theme-active-activate
  (t/async
    done
    (let [file      (setup-file)
          store     (ths/setup-store file)
          theme-id  (thi/id :theme-inactive)
          set-id    (thi/id :set-inactive)
          events    [(dwtl/toggle-token-theme-active theme-id)]]

      (tohs/run-store-async
       store done events
       (fn [new-state]
         (let [file'   (ths/get-file-from-state new-state)
               status  (get-tokens-status file')]
           (t/is (ctos/theme-active? status theme-id)
                 "inactive theme should become active after toggle")
           (t/is (ctos/set-active? status set-id)
                 "set should be active when its theme is toggled on")))))))

(defn- setup-file-with-radius
  "The sets `mobile` and `desktop` define `radius` as 8 and 16, activated
  by the themes Mobile and Desktop of the group Platform. Mobile is
  active. A rect has `radius` applied."
  []
  (-> (tho/sample-file-with-tokens
       :lib-fn #(-> %
                    (ctob/add-set (ctob/make-token-set :id (thi/new-id! :set-mobile) :name "mobile"))
                    (ctob/add-set (ctob/make-token-set :id (thi/new-id! :set-desktop) :name "desktop"))
                    (ctob/add-theme (ctob/make-token-theme :id (thi/new-id! :mobile)
                                                           :name "Mobile"
                                                           :group "Platform"
                                                           :sets #{"mobile"}))
                    (ctob/add-theme (ctob/make-token-theme :id (thi/new-id! :desktop)
                                                           :name "Desktop"
                                                           :group "Platform"
                                                           :sets #{"desktop"}))
                    (ctob/add-token (thi/id :set-mobile)
                                    (ctob/make-token {:name "radius" :value "8" :type :border-radius}))
                    (ctob/add-token (thi/id :set-desktop)
                                    (ctob/make-token {:name "radius" :value "16" :type :border-radius})))
       :status-fn #(ctos/set-tokens-status % #{(thi/id :mobile)} #{(thi/id :set-mobile)}))
      (ctho/add-rect :rect-1 :applied-tokens {:r1 "radius"})))

(t/deftest ^:async test-undo-theme-change-at-once
  (t/testing "one undo brings back the active theme and the values it propagated"
    (let [file   (setup-file-with-radius)
          store  (ths/setup-store file)
          state  #(deref store)
          radius #(:r1 (cths/get-shape (ths/get-file-from-state (state)) :rect-1))
          themes #(ctos/get-active-theme-ids (get-tokens-status (ths/get-file-from-state (state))))]
      (await
       (mock/with-mocks* {st/state store st/stream (ptk/input-stream store)}
         (st/emit! (tohs/watch-undo-stack)
                   (dwtp/propagate-workspace-tokens))
         (await (async/wait-for #(= 8 (radius)) "file propagated"))
         (st/emit! dwu/reinitialize-undo
                   (dwtl/set-token-theme-active (thi/id :desktop) true))
         (await (async/wait-for #(and (= 16 (radius))
                                      (seq (get-in (state) [:workspace-undo :items])))
                                "theme changed"))
         (t/is (contains? (themes) (thi/id :desktop)))
         (st/emit! dwu/undo)
         (await (async/wait-for #(= 8 (radius)) "undone"))
         (t/is (contains? (themes) (thi/id :mobile)))
         (t/is (not (contains? (themes) (thi/id :desktop)))))))))

;; ---- One undo action for a change and what it propagates
;;
;; The file of `setup-file-with-radius`: Mobile active, `radius` 8 on
;; `rect-1`. `rect-2` and `rect-3` take the edits made around the change.

(defn- setup-file-for-undo
  []
  (-> (setup-file-with-radius)
      (ctho/add-rect :rect-2)
      (ctho/add-rect :rect-3)))

(defn- state-file
  [store]
  (ths/get-file-from-state @store))

(defn- shape-of
  [store label]
  (cths/get-shape (state-file store) label))

(defn- radius-of
  [store]
  (:r1 (shape-of store :rect-1)))

(defn- active-themes
  [store]
  (ctos/get-active-theme-ids (get-tokens-status (state-file store))))

(defn- tokens-status-of
  "The active themes and sets."
  [store]
  (let [status (get-tokens-status (state-file store))]
    [(ctos/get-active-theme-ids status) (ctos/get-active-set-ids status)]))

(defn- rename
  "An edit independent from the tokens: names `label` `name`."
  [label name]
  (dwsh/update-shapes [(thi/id label)] #(assoc % :name name)))

(defn- pending-actions
  [store]
  (get-in @store [:workspace-undo :actions]))

(defn- ^:async start-store
  "Propagates the tokens of the file once, and starts recording undo
  entries from there."
  [store]
  (st/emit! (tohs/watch-undo-stack)
            (dwtp/propagate-workspace-tokens))
  (await (async/wait-for-store store #(= 8 (radius-of store)) "file propagated"))
  (st/emit! dwu/reinitialize-undo))

(defn- ^:async wait-action-done
  [store msg]
  (await (async/wait-for-store store #(empty? (pending-actions store)) msg)))

(def ^:private desktop-changes
  "Events that make `radius` 16: activating the Desktop theme, or its set
  (later in the list than the Mobile one, so it wins)."
  {"switching the theme" #(dwtl/set-token-theme-active (thi/id :desktop) true)
   "toggling the set"    #(dwtl/toggle-token-set (thi/id :set-desktop))})

(t/deftest ^:async test-undo-action-keeps-other-edits-apart
  (doseq [[what change] desktop-changes]
    (t/testing (str what ": an edit made while the tokens resolve is its own entry")
      (let [store (ths/setup-store (setup-file-for-undo))]
        (await
         (mock/with-mocks* {st/state store st/stream (ptk/input-stream store)}
           (await (start-store store))
           (st/emit! (rename :rect-2 "before"))
           (let [status-before (tokens-status-of store)]
             ;; The edit lands once the change is committed, before the
             ;; asynchronous resolution of the tokens
             (st/emit! (change) (rename :rect-3 "during"))
             (await (async/wait-for-store store #(= 16 (radius-of store)) "propagated"))
             (await (wait-action-done store "action done"))
             (t/is (= 3 (count (get-in @store [:workspace-undo :items]))))
             (let [status-after (tokens-status-of store)]

               (st/emit! dwu/undo)
               (await (async/wait-for-store store #(not= "during" (:name (shape-of store :rect-3)))
                                            "edit undone"))
               (t/is (= 16 (radius-of store)) "the first undo only reverts the later edit")
               (t/is (= status-after (tokens-status-of store)))

               (st/emit! dwu/undo)
               (await (async/wait-for-store store #(= 8 (radius-of store)) "change undone"))
               (t/is (= status-before (tokens-status-of store)))
               (t/is (= "before" (:name (shape-of store :rect-2)))
                     "the second undo reverts the change and what it propagated, no more")

               (st/emit! dwu/undo)
               (await (async/wait-for-store store #(not= "before" (:name (shape-of store :rect-2)))
                                            "first edit undone"))))))
        (rx/dispose! store)))))

(t/deftest ^:async test-undo-during-propagation-waits-for-the-action
  (doseq [[what change] desktop-changes]
    (t/testing (str what ": an undo pressed before the propagation ends undoes the change")
      (let [store (ths/setup-store (setup-file-for-undo))]
        (await
         (mock/with-mocks* {st/state store st/stream (ptk/input-stream store)}
           (await (start-store store))
           (st/emit! (rename :rect-2 "before"))
           (let [status-before (tokens-status-of store)]
             (st/emit! (change) dwu/undo)
             (await (wait-action-done store "action done"))
             (await (async/wait-for-store store #(= 8 (radius-of store)) "change undone"))
             (t/is (= status-before (tokens-status-of store))))
           (t/is (= "before" (:name (shape-of store :rect-2)))
                 "the previous action stays")
           (t/is (= 0 (get-in @store [:workspace-undo :index])))))
        (rx/dispose! store)))))

(defn- assert-released
  [store]
  (t/is (empty? (pending-actions store)) "the undo action is finished")
  (t/is (not (::dwsh/update-shapes-buffer @store)) "the shape buffer is stopped")
  (t/is (nil? (get-in @store [:workspace-undo :transaction])) "no undo transaction is open")
  (t/is (empty? (get-in @store [:workspace-undo :transactions-pending]))))

(defn- ^:async assert-later-edit-undoes-alone
  [store]
  (st/emit! (rename :rect-3 "after"))
  (await (async/wait-for-store store #(= "after" (:name (shape-of store :rect-3))) "edited"))
  (let [themes (active-themes store)]
    (st/emit! dwu/undo)
    (await (async/wait-for-store store #(not= "after" (:name (shape-of store :rect-3)))
                                 "later edit undone"))
    (t/is (= themes (active-themes store)) "the undo only reverts the later edit")))

(t/deftest ^:async test-failed-resolution-releases-the-action
  (doseq [[what resolver] {"a resolution that fails"
                           (fn [_] (rx/throw (ex-info "resolver failed" {})))
                           "a resolver that throws right away"
                           (fn [_] (throw (ex-info "resolver failed" {})))}]
    (t/testing what
      (let [errors (atom [])
            store  (ths/setup-store (setup-file-for-undo) {:on-error #(swap! errors conj %)})]
        (await
         (mock/with-mocks* {st/state store st/stream (ptk/input-stream store)}
           (await (start-store store))
           (await
            (mock/with-mocks* {sd/resolve-tokens (mock/stub resolver)}
              (st/emit! (dwtl/set-token-theme-active (thi/id :desktop) true))
              (await (async/wait-for #(seq @errors) "the error is reported"))))
           (await (wait-action-done store "action done"))
           (assert-released store)
           (t/is (contains? (active-themes store) (thi/id :desktop)))
           (await (assert-later-edit-undoes-alone store))
           (st/emit! dwu/undo)
           (await (async/wait-for-store store #(not (contains? (active-themes store) (thi/id :desktop)))
                                        "change undone"))))
        (rx/dispose! store)))))

(t/deftest ^:async test-failed-propagation-releases-the-buffer-and-the-action
  (doseq [[what event] {"theme switch" #(dwtl/set-token-theme-active (thi/id :desktop) true)
                        "plain propagation" #(dwtp/propagate-workspace-tokens)}]
    (t/testing what
      (let [errors (atom [])
            store  (ths/setup-store (setup-file-for-undo) {:on-error #(swap! errors conj %)})]
        (await
         (mock/with-mocks* {st/state store st/stream (ptk/input-stream store)}
           (await (start-store store))
           (await
            ;; Fails inside the propagation of the page
            (mock/with-mocks* {pv/page-propagation
                               (mock/stub (fn [& _] (throw (ex-info "propagation failed" {}))))}
              (st/emit! (event))
              (await (async/wait-for #(seq @errors) "the error is reported"))))
           ;; The scope reports the error; its run ends right after
           (await (async/wait-for-store store #(empty? (dwtp/running-propagations @store))
                                        "propagation ended"))
           (await (wait-action-done store "action done"))
           (assert-released store)
           (await (assert-later-edit-undoes-alone store))))
        (rx/dispose! store)))))

;; ---- Texts resized once their font is loaded

(defn- setup-file-with-text
  "`size` is 14 in the Mobile set and 24 in the Desktop one, applied to the
  font size of the auto-width text `text-1`."
  []
  (-> (tho/sample-file-with-tokens
       :lib-fn #(-> %
                    (ctob/add-set (ctob/make-token-set :id (thi/new-id! :set-mobile) :name "mobile"))
                    (ctob/add-set (ctob/make-token-set :id (thi/new-id! :set-desktop) :name "desktop"))
                    (ctob/add-theme (ctob/make-token-theme :id (thi/new-id! :mobile)
                                                           :name "Mobile"
                                                           :group "Platform"
                                                           :sets #{"mobile"}))
                    (ctob/add-theme (ctob/make-token-theme :id (thi/new-id! :desktop)
                                                           :name "Desktop"
                                                           :group "Platform"
                                                           :sets #{"desktop"}))
                    (ctob/add-token (thi/id :set-mobile)
                                    (ctob/make-token {:name "size" :value "14" :type :font-size}))
                    (ctob/add-token (thi/id :set-desktop)
                                    (ctob/make-token {:name "size" :value "24" :type :font-size})))
       :status-fn #(ctos/set-tokens-status % #{(thi/id :mobile)} #{(thi/id :set-mobile)}))
      ;; Built with its size, so its selrect is 70x14 from the start
      (cths/add-sample-shape :text-1
                             :type :text :x 0 :y 0 :width 70 :height 14 :grow-type :auto-width
                             :content (txt/change-text (:content (cts/setup-shape {:type :text :x 0 :y 0}))
                                                       "Hello"))
      (tho/apply-token-to-shape :text-1 "size" [:font-size] [:font-size] "14")))

(defn- font-size-of
  [store]
  (->> (:content (shape-of store :text-1))
       (txt/content->text+styles)
       (keep (comp :font-size first))
       (first)))

(defn- propagated?
  "True when no propagation is running and the text holds the size of its
  token."
  [store]
  (and (empty? (dwtp/running-propagations @store))
       (= "14" (font-size-of store))))

(defn- text-size
  [store]
  (let [{:keys [width height]} (:selrect (shape-of store :text-1))]
    [width height]))

(t/deftest ^:async test-undo-action-waits-for-the-text-resize
  (let [store      (ths/setup-store (setup-file-with-text))
        font-ready (atom true)
        resizes    (atom [])
        apply-wasm dwm/apply-wasm-modifiers
        request    dwwt/resize-wasm-text-debounce-inner
        measure    (fn [& _]
                     (let [size (js/parseFloat (or (font-size-of store) "14"))]
                       {:x 0 :y 0 :width (* 5 size) :height size :max-width (* 5 size)}))]
    (await
     (mock/with-mocks* {st/state store
                        st/stream (ptk/input-stream store)
                        wasm.api/get-text-dimensions (mock/stub measure)
                        wasm.fonts/get-content-fonts (mock/stub (fn [_] [{:font-id "sourcesanspro"}]))
                        wasm.fonts/font-ready? (mock/stub (fn [_] @font-ready))
                        dwm/apply-wasm-modifiers (fn [modifiers & opts]
                                                   (swap! resizes conj (if (map? (first opts))
                                                                         (first opts)
                                                                         (apply hash-map opts)))
                                                   (apply apply-wasm modifiers opts))
                        ;; Every request of the batch skips the component
                        ;; sync, as automatic text size heals do
                        dwwt/resize-wasm-text-debounce-inner
                        (fn
                          ([id] (request id {:skip-component-sync? true}))
                          ([id opts] (request id (assoc opts :skip-component-sync? true))))}
       (st/emit! (tohs/watch-undo-stack)
                 (dwtp/propagate-workspace-tokens))
       (await (async/wait-for-store store #(propagated? store) "file propagated"))
       (await (wait-action-done store "nothing pending"))
       (st/emit! dwu/reinitialize-undo)

       ;; The new font stays pending longer than any fixed wait would
       (reset! font-ready false)
       (st/emit! (dwtl/set-token-theme-active (thi/id :desktop) true))
       (await (async/wait-for-store store #(= "24" (font-size-of store)) "font size propagated"))
       (await (js/Promise. (fn [resolve] (js/setTimeout resolve 500))))
       (t/is (= [70 14] (text-size store)) "the text waits for its font")
       (t/is (seq (pending-actions store)) "the undo action waits for the resize")

       (reset! resizes [])
       (reset! font-ready true)
       (await (async/wait-for-store store #(= [120 24] (text-size store)) "text resized"))
       (await (wait-action-done store "action done"))
       (t/is (some #(and (some? (:undo-group %)) (:skip-component-sync? %)) @resizes)
             "the resize keeps the options of its batch")
       (t/is (= 1 (count (get-in @store [:workspace-undo :items])))
             "the resize is part of the theme switch entry")

       (st/emit! dwu/undo)
       (await (async/wait-for-store store #(= [70 14] (text-size store)) "undone"))
       (t/is (= "14" (font-size-of store)))
       (t/is (contains? (active-themes store) (thi/id :mobile)))
       (t/is (not (contains? (active-themes store) (thi/id :desktop))))))
    (rx/dispose! store)))

;; ---- Actions ended before their texts are resized

(defn- ^:async switch-while-the-font-loads
  "Switches to the Desktop theme while the font of `text-1` does not load,
  until the action is ended as late."
  [store font-ready]
  (st/emit! (tohs/watch-undo-stack)
            (dwtp/propagate-workspace-tokens))
  (await (async/wait-for-store store #(propagated? store) "file propagated"))
  (await (wait-action-done store "nothing pending"))
  (st/emit! dwu/reinitialize-undo)

  (reset! font-ready false)
  (st/emit! (dwtl/set-token-theme-active (thi/id :desktop) true))
  (await (async/wait-for-store store #(= "24" (font-size-of store)) "font size propagated"))
  (await (wait-action-done store "action ended as late"))
  (t/is (= [70 14] (text-size store)) "the text still waits for its font"))

(defn- undo-items
  [store]
  (get-in @store [:workspace-undo :items]))

(defn- late-actions
  [store]
  (get-in @store [:workspace-undo :late-actions]))

(def ^:private late-scenarios
  {"undo does not wait for a font that does not load"
   (fn [store _]
     (st/emit! dwu/undo)
     (-> (async/wait-for-store store #(= "14" (font-size-of store)) "undone")
         (.then (fn [_]
                  (t/is (contains? (active-themes store) (thi/id :mobile)))
                  (t/is (= [70 14] (text-size store)))))))

   "a late resize with nothing done since joins the action"
   (fn [store font-ready]
     (reset! font-ready true)
     (-> (async/wait-for-store store #(= [120 24] (text-size store)) "text resized")
         (.then (fn [_]
                  (t/is (= 1 (count (undo-items store))) "one undo step")
                  (st/emit! dwu/undo)
                  (async/wait-for-store store #(= [70 14] (text-size store)) "undone")))
         (.then (fn [_]
                  (t/is (= "14" (font-size-of store)))
                  (t/is (contains? (active-themes store) (thi/id :mobile)))
                  (t/is (not (contains? (active-themes store) (thi/id :desktop))))))))

   "a late resize after an edit is its own entry"
   (fn [store font-ready]
     (st/emit! (rename :rect-2 "during"))
     (-> (async/wait-for-store store #(= "during" (:name (shape-of store :rect-2))) "edited")
         (.then (fn [_]
                  (reset! font-ready true)
                  (async/wait-for-store store #(= [120 24] (text-size store)) "text resized")))
         (.then (fn [_]
                  (t/is (= 3 (count (undo-items store)))
                        "the change, the edit and the late resize")
                  (t/is (empty? (late-actions store)) "the action is over")
                  (st/emit! dwu/undo)
                  (async/wait-for-store store #(= [70 14] (text-size store)) "resize undone")))
         (.then (fn [_]
                  (t/is (= "during" (:name (shape-of store :rect-2)))
                        "the first undo only reverts the late resize")
                  (t/is (= "24" (font-size-of store)))
                  (st/emit! dwu/undo)
                  (async/wait-for-store store #(not= "during" (:name (shape-of store :rect-2)))
                                        "edit undone")))
         (.then (fn [_]
                  (t/is (= "24" (font-size-of store)) "the second undo only reverts the edit")
                  (st/emit! dwu/undo)
                  (async/wait-for-store store #(= "14" (font-size-of store)) "change undone")))
         (.then (fn [_]
                  (t/is (contains? (active-themes store) (thi/id :mobile)))))))})

(t/deftest ^:async test-undo-action-ends-after-a-max-wait
  (doseq [[what scenario] late-scenarios]
    (t/testing what
      (let [store      (ths/setup-store (ctho/add-rect (setup-file-with-text) :rect-2))
            font-ready (atom true)
            measure    (fn [& _]
                         (let [size (js/parseFloat (or (font-size-of store) "14"))]
                           {:x 0 :y 0 :width (* 5 size) :height size :max-width (* 5 size)}))]
        (await
         (mock/with-mocks* {st/state store
                            st/stream (ptk/input-stream store)
                            dwtp/action-max-wait 300
                            wasm.api/get-text-dimensions (mock/stub measure)
                            wasm.fonts/get-content-fonts (mock/stub (fn [_] [{:font-id "sourcesanspro"}]))
                            wasm.fonts/font-ready? (mock/stub (fn [_] @font-ready))}
           (await (switch-while-the-font-loads store font-ready))
           (await (scenario store font-ready))))
        (rx/dispose! store)))))

;; ---- Boards laid out again

(defn- setup-file-with-padding
  "`pad` is 8 in the Mobile set and 16 in the Desktop one, applied to the
  padding of the flex board `board-1`, which holds `rect-1`. `rect-2`
  takes the edits made around the change."
  []
  (-> (tho/sample-file-with-tokens
       :lib-fn #(-> %
                    (ctob/add-set (ctob/make-token-set :id (thi/new-id! :set-mobile) :name "mobile"))
                    (ctob/add-set (ctob/make-token-set :id (thi/new-id! :set-desktop) :name "desktop"))
                    (ctob/add-theme (ctob/make-token-theme :id (thi/new-id! :mobile)
                                                           :name "Mobile"
                                                           :group "Platform"
                                                           :sets #{"mobile"}))
                    (ctob/add-theme (ctob/make-token-theme :id (thi/new-id! :desktop)
                                                           :name "Desktop"
                                                           :group "Platform"
                                                           :sets #{"desktop"}))
                    (ctob/add-token (thi/id :set-mobile)
                                    (ctob/make-token {:name "pad" :value "8" :type :spacing}))
                    (ctob/add-token (thi/id :set-desktop)
                                    (ctob/make-token {:name "pad" :value "16" :type :spacing})))
       :status-fn #(ctos/set-tokens-status % #{(thi/id :mobile)} #{(thi/id :set-mobile)}))
      (ctho/add-frame-with-child :board-1 :rect-1
                                 :frame-params {:x 0 :y 0 :width 100 :height 100
                                                :layout :flex
                                                :layout-flex-dir :row
                                                :layout-padding-type :simple
                                                :layout-padding {:p1 0 :p2 0 :p3 0 :p4 0}
                                                :applied-tokens {:p1 "pad" :p2 "pad" :p3 "pad" :p4 "pad"}}
                                 :child-params {:x 0 :y 0 :width 10 :height 10})
      (ctho/add-rect :rect-2)))

(defn- padding-of
  [store]
  (get-in (shape-of store :board-1) [:layout-padding :p1]))

(defn- child-x
  [store]
  (:x (shape-of store :rect-1)))

(defn- ^:async start-layout-store
  [store]
  (st/emit! (tohs/watch-undo-stack)
            (dwsl/initialize-shape-layout)
            (dwtp/propagate-workspace-tokens))
  (await (async/wait-for-store store #(= 8 (child-x store)) "file propagated and laid out"))
  (await (wait-action-done store "nothing pending"))
  (st/emit! dwu/reinitialize-undo))

;; The test renderer is the SVG one: the WASM mocks do not lay out boards

(t/deftest ^:async test-undo-action-includes-the-layout-reflow
  (t/testing "the board laid out again is part of the change"
    (let [store (ths/setup-store (setup-file-with-padding) {:renderer :svg})]
      (await
       (mock/with-mocks* {st/state store st/stream (ptk/input-stream store)}
         (await (start-layout-store store))
         (st/emit! (dwtl/set-token-theme-active (thi/id :desktop) true))
         (await (async/wait-for-store store #(= 16 (child-x store)) "laid out again"))
         (await (wait-action-done store "action done"))
         (t/is (= 1 (count (get-in @store [:workspace-undo :items]))))
         (st/emit! dwu/undo)
         (await (async/wait-for-store store #(= 8 (padding-of store)) "undone"))
         (t/is (= 8 (child-x store)))))
      (ptk/emit! store (dwsl/finalize-shape-layout))
      (rx/dispose! store))))

(defn- get-token-activation-post-commits
  [requests]
  (->> @requests
       (keep (fn [[cmd params]]
               (when (= :update-file-v2 cmd)
                 (:commits params))))
       (mapcat identity)
       ;; The initial layout also produces commits, before the set is activated.
       (drop-while #(not-any? (fn [change] (= :set-tokens-status (:type change)))
                              (:changes %)))))

(t/deftest ^:async test-token-padding-and-layout-save-their-cause-before-a-board-rename
  (await
   (thps/with-persistence
     (^:async fn [{:keys [file-id store requests requests$]}]
       (let [file (-> (setup-file-with-padding)
                      (assoc :id file-id)
                      (assoc-in [:data :id] file-id))]
         (await
          (mock/with-mocks* {st/state store st/stream (ptk/input-stream store)}
            (try
              (ptk/emit! store #(-> %
                                    (assoc :current-page-id (cthf/current-page-id file)
                                           :features (disj (:features file) "render-wasm/v1"))
                                    (assoc-in [:files file-id] file)))
              (await (start-layout-store store))

              (st/emit! (dwtl/set-enabled-token-set (thi/id :set-desktop) true))
              (await (async/wait-for-store store #(= 16 (padding-of store)) "padding committed"))
              (t/is (= 16 (child-x store)) "the padding and layout land together")
              (await (wait-action-done store "the token action finishes"))
              (st/emit! (rename :board-1 "Renamed board"))
              (await (async/wait-for-store store #(= "Renamed board" (:name (shape-of store :board-1)))
                                           "the same board is renamed"))
              (st/emit! ::dps/force-persist)
              (await (async/wait-for
                      #(some (fn [commit] (= [:derived/tokens] (:tags commit)))
                             (get-token-activation-post-commits requests))
                      "token propagation is posted" {:signal requests$}))
              (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                           "the save settles"))
              (let [[activation propagation rename-commit :as commits]
                    (get-token-activation-post-commits requests)

                    token-group  (:undo-group activation)
                    rename-group (:undo-group rename-commit)
                    shape-ids    (into #{} (comp (filter #(= :mod-obj (:type %))) (map :id))
                                       (:changes propagation))]
                (t/is (= [[] [:derived/tokens] []] (mapv :tags commits)))
                (t/is (uuid? token-group))
                (t/is (= token-group (:undo-group propagation)))
                (t/is (every? shape-ids [(thi/id :board-1) (thi/id :rect-1)]))
                (t/is (uuid? rename-group))
                (t/is (not= token-group rename-group)))
              (finally
                (ptk/emit! store (dwsl/finalize-shape-layout) (ptk/data-event ::dw/finalize-workspace))))))))
     (fn [cmd {:keys [revn vern]}]
       (if (= :update-file-v2 cmd)
         (rx/of (thps/save-response revn vern))
         (rx/empty))))))

(t/deftest ^:async test-edit-after-the-layout-reflow-stays-apart
  (t/testing "an edit made once the board is laid out again is its own entry"
    (let [store (ths/setup-store (setup-file-with-padding) {:renderer :svg})]
      (await
       (mock/with-mocks* {st/state store st/stream (ptk/input-stream store)}
         (await (start-layout-store store))
         (st/emit! (dwtl/set-token-theme-active (thi/id :desktop) true))
         ;; The board is laid out in the commit that sets the padding
         (await (async/wait-for-store store #(= 16 (padding-of store)) "padding propagated"))
         (t/is (= 16 (child-x store)) "laid out with the padding")
         (st/emit! (rename :rect-2 "during"))
         (await (async/wait-for-store store #(= "during" (:name (shape-of store :rect-2))) "edited"))
         (await (wait-action-done store "action done"))
         (t/is (= 2 (count (get-in @store [:workspace-undo :items]))))

         (st/emit! dwu/undo)
         (await (async/wait-for-store store #(not= "during" (:name (shape-of store :rect-2)))
                                      "edit undone"))
         (t/is (= 16 (padding-of store)))
         (t/is (= 16 (child-x store)) "the first undo only reverts the edit")

         (st/emit! dwu/undo)
         (await (async/wait-for-store store #(= 8 (padding-of store)) "change undone"))
         (t/is (= 8 (child-x store)) "the second undo reverts the change and its reflow")))
      (ptk/emit! store (dwsl/finalize-shape-layout))
      (rx/dispose! store))))

(t/deftest test-toggle-token-theme-active-with-missing-set
  (t/async
    done
    (let [file      (setup-file-with-missing-set)
          store     (ths/setup-store file)
          theme-id  (thi/id :theme-missing-set)
          events    [(dwtl/toggle-token-theme-active theme-id)]]

      (tohs/run-store-async
       store done events
       (fn [new-state]
         (let [status (get-tokens-status (ths/get-file-from-state new-state))]
           (t/is (ctos/theme-active? status theme-id)
                 "theme should be active after toggle")
           (t/is (= #{(thi/id :set-active)}
                    (ctos/get-active-set-ids status))
                 "only the sets of the library are active")
           (t/is (not (contains? (ctos/get-active-set-ids status) nil))
                 "the tokens status does not carry a nil set id")))))))

(t/deftest activating-a-theme-saves-a-status-in-a-file-without-one
  ;; A file with tokens and no status reads as every theme inactive; the
  ;; first activation saves a status with the theme and its sets
  (t/async
    done
    (let [file     (update (setup-file) :data dissoc :tokens-status)
          store    (ths/setup-store file)
          theme-id (thi/id :theme-inactive)
          set-id   (thi/id :set-inactive)
          events   [(dwtl/set-token-theme-active theme-id true)]]

      (tohs/run-store-async
       store done events
       (fn [new-state]
         (let [status (get-tokens-status (ths/get-file-from-state new-state))]
           (t/is (ctos/tokens-status? status) "the file has a status")
           (t/is (ctos/theme-active? status theme-id))
           (t/is (ctos/set-active? status set-id))
           (t/is (not (ctos/theme-active? status (thi/id :theme-active))))))))))
