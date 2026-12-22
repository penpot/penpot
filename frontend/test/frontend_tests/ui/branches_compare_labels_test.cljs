;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.branches-compare-labels-test
  "The compare dialog names properties, booleans, numbers and collection
  counts through the catalogue, so a translation replaces every one of
  them. The catalogue here is a stand-in for en.po: its values are picked
  to differ from the English the dialog used to hardcode."
  (:require
   [app.common.types.path :as path]
   [app.main.ui.workspace.sidebar.branch-compare.common :as brc]
   [app.main.ui.workspace.sidebar.branch-compare.detail :as brcd]
   [app.util.i18n :as i18n]
   [cljs.test :as t :include-macros true]))

;; The formatters under test.
(def ^:private attr-label brc/attr-label)
(def ^:private display-val brc/display-val)
(def ^:private get-translations @#'i18n/get-translations)

(def ^:private catalogue
  #js {"workspace.branches.compare.attr.corner-radius" "Radio de esquina"
       "workspace.branches.compare.attr.name" "Nombre"
       "workspace.branches.compare.attr.fill" "Relleno"
       "workspace.branches.compare.attr.width" "Ancho"
       "workspace.branches.compare.attr.padding" "Margen interior"
       "workspace.branches.compare.summary.attr" "%s cambiado"
       "workspace.branches.compare.summary.moved" "Movido"
       "workspace.branches.compare.summary.path" "Trazado editado"
       "workspace.branches.compare.shape.path" "Trazado"
       "workspace.branches.compare.summary.more" #js ["y 1 más" "y %s más"]
       "workspace.branches.compare.summary.token-removed" "Token quitado"
       "workspace.branches.compare.summary.token-changed" "Token cambiado"
       "workspace.branches.compare.summary.token-applied" "Token aplicado"
       "workspace.branches.compare.value-no-token" "Sin token"
       "workspace.branches.compare.attr.component-reference" "Referencia de componente"
       "workspace.branches.compare.value-true" "verdadero"
       "workspace.branches.compare.value-false" "falso"
       "workspace.branches.compare.n-items" #js ["1 elemento" "%s elementos"]
       "workspace.branches.compare.n-props" #js ["1 propiedad" "%s propiedades"]
       "workspace.compare.action.include-apply" "Incluir al aplicar"
       "workspace.compare.action.leave-out-apply" "Dejar fuera al aplicar"
       "workspace.compare.action.include-update" "Incluir en la actualización"
       "workspace.compare.action.leave-out-update" "Dejar fuera de la actualización"})

(defn- with-catalogue
  "Install the stand-in catalogue for one test and put the previous one
  back, so other test namespaces keep their own strings."
  [f]
  (let [translations (get-translations)
        previous     (unchecked-get translations "en")]
    (i18n/set-default-translations catalogue)
    (try
      (f)
      (finally
        (i18n/set-translations "en" previous)))))

(t/use-fixtures :each with-catalogue)

(t/deftest property-labels-come-from-the-catalogue
  (t/is (= "Radio de esquina" (attr-label :rx)))
  (t/is (= "Radio de esquina" (attr-label :ry)))
  (t/is (= "Nombre" (attr-label :name)))
  (t/is (= "Referencia de componente" (attr-label :shape-ref))))

(t/deftest an-attr-with-no-name-of-its-own-falls-back-to-its-key
  (t/is (= "Some internal attr" (attr-label :some-internal-attr))
        "an attr the catalogue does not name stays a humanised key"))

(t/deftest boolean-values-come-from-the-catalogue
  (t/is (= "verdadero" (display-val true)))
  (t/is (= "falso" (display-val false))))

(t/deftest collection-counts-choose-the-plural-form
  (t/is (= "1 elemento" (display-val [1]))
        "a single item reads in the singular")
  (t/is (= "3 elementos" (display-val [1 2 3])))
  (t/is (= "1 propiedad" (display-val {:x 1})))
  (t/is (= "2 propiedades" (display-val {:x 1 :y 2}))))

(t/deftest numbers-are-punctuated-by-the-locale
  (binding [i18n/*current-locale* "es"]
    (t/is (= "439,5" (display-val 439.5))
          "a Spanish locale reads the decimal comma"))
  (binding [i18n/*current-locale* "en"]
    (t/is (= "439.5" (display-val 439.5)))
    (t/is (= "90" (display-val 89.99999)) "at most two decimals")
    (t/is (= "386" (display-val 386)))))

(t/deftest numbers-keep-two-decimals-under-the-plugin-lockdown
  ;; a loaded plugin's SES lockdown turns `toLocaleString` into
  ;; `toString`, which ignores the options
  (let [proto    (.-prototype js/Number)
        original (.-toLocaleString proto)]
    (set! (.-toLocaleString proto) (.-toString proto))
    (try
      (binding [i18n/*current-locale* "en"]
        (t/is (= "163" (display-val 162.99999952316284))))
      (binding [i18n/*current-locale* nil]
        (t/is (= "1.5" (display-val 1.5)) "no locale falls back to the default"))
      (finally
        (set! (.-toLocaleString proto) original)))))

(t/deftest a-change-of-the-branch-is-left-out-of-the-apply
  (t/is (= "Dejar fuera al aplicar" (brcd/toggle-label false false)))
  (t/is (= "Incluir al aplicar" (brcd/toggle-label true false))))

(t/deftest a-change-of-main-is-left-out-of-the-update
  (t/is (= "Dejar fuera de la actualización" (brcd/toggle-label false true)))
  (t/is (= "Incluir en la actualización" (brcd/toggle-label true true))))

;; --- The tokens of a change

(def ^:private white [{:fill-color "#ffffff" :fill-opacity 1}])
(def ^:private grey [{:fill-color "#b1b2b5" :fill-opacity 1}])

(def ^:private repainted
  "A fill typed by hand over the one a token gave."
  {:fills {:source white :branch grey}
   :applied-tokens {:source {:fill "color.bg"} :branch {}}})

(defn- summary
  [changed-attrs & [incoming]]
  (brc/change-summary {:kind :shape :status :modified :changed-attrs changed-attrs} incoming))

(t/deftest a-value-says-the-token-it-comes-from
  (t/is (= [{:key "fills" :label "Relleno"
             :source {:value white :token "color.bg"}
             :branch {:value grey :token nil}}]
           (brc/prop-rows repainted nil))
        "in the row of its property: it is one edit"))

(t/deftest a-token-the-change-does-not-touch-is-not-said
  (t/is (= [{:key "fills" :label "Relleno"
             :source {:value white :token nil}
             :branch {:value grey :token nil}}]
           (brc/prop-rows {:fills {:source white :branch grey}} nil))))

(t/deftest a-token-removed-with-the-same-value-is-a-change
  (t/is (= [{:key "token-fill" :label "Relleno"
             :source {:value white :token "color.bg"}
             :branch {:value white :token nil}}]
           (brc/prop-rows (dissoc repainted :fills) {:fills white}))
        "the value comes from the layer: the diff only carries what differs"))

(t/deftest a-side-with-nothing-to-show-says-it-has-no-token
  (t/is (= {:value nil :token nil :label "Sin token"}
           (-> (brc/prop-rows (dissoc repainted :fills) nil) first :branch))))

(t/deftest a-token-on-every-side-of-a-padding-shows-once
  (t/is (= [{:label "Margen interior"
             :source {:value nil :token "space.m"}
             :branch {:value nil :token nil :label "Sin token"}}]
           (map #(dissoc % :key)
                (brc/prop-rows {:applied-tokens {:source {:p1 "space.m" :p2 "space.m"
                                                          :p3 "space.m" :p4 "space.m"}
                                                 :branch nil}}
                               nil)))))

(t/deftest the-summary-says-what-happened-to-the-token
  (t/is (= "Relleno cambiado, token quitado" (summary repainted)))
  (t/is (= "Token quitado" (summary (dissoc repainted :fills))))
  (t/is (= "Token cambiado"
           (summary {:applied-tokens {:source {:fill "a"} :branch {:fill "b"}}})))
  (t/is (= "Token aplicado"
           (summary {:applied-tokens {:source nil :branch {:fill "b"}}}))))

(t/deftest the-summary-of-a-change-of-main-reads-the-other-way
  (t/is (= "Relleno cambiado, token aplicado" (summary repainted true))))

(t/deftest the-token-is-never-left-to-the-rest-of-the-summary
  (t/is (= "Relleno cambiado, token quitado y 1 más"
           (summary (assoc repainted :x {:source 1 :branch 2})))))

(t/deftest a-step-with-a-token-or-a-long-value-takes-two-lines
  (t/is (true? (brc/stacked-step? {:value white :token "color.bg"} {:value grey})))
  (t/is (true? (brc/stacked-step? {:value "How much light gets in?"} {:value "Light"})))
  (t/is (false? (brc/stacked-step? {:value white} {:value grey})))
  (t/is (false? (brc/stacked-step? {:value 642} {:value 216}))))

;; --- The tokens of a conflict

(def ^:private blue [{:fill-color "#0000ff" :fill-opacity 1}])

(defn- conflict-of
  "A conflict on a layer that was `base`, is `source` in main and `branch`
  in the branch, with the attrs the two sides differ on, as the engine
  gives it."
  [base source branch]
  {:kind :shape
   :status :conflict
   :reason :modify-modify
   :base base
   :source source
   :branch branch
   :changed-attrs (into {}
                        (keep (fn [attr]
                                (when (not= (get source attr) (get branch attr))
                                  [attr {:source (get source attr) :branch (get branch attr)}])))
                        (distinct (mapcat keys [source branch])))})

(def ^:private two-tokens
  "Both sides painted the layer with a token of their own."
  (conflict-of {:type :rect :fills white :applied-tokens {:fill "color.bg"}}
               {:type :rect :fills grey :applied-tokens {:fill "color.main"}}
               {:type :rect :fills blue :applied-tokens {:fill "color.branch"}}))

(def ^:private token-against-value
  "Main typed a colour by hand; the branch took another token."
  (conflict-of {:type :rect :fills white}
               {:type :rect :fills grey}
               {:type :rect :fills blue :applied-tokens {:fill "color.branch"}}))

(def ^:private only-the-token
  "The branch untied the token and main took another one that gives the
  same colour."
  (conflict-of {:type :rect :fills white :applied-tokens {:fill "color.bg"}}
               {:type :rect :fills white :applied-tokens {:fill "color.main"}}
               {:type :rect :fills white}))

(def ^:private two-owners
  "Both sides gave the fill and the width a token of their own."
  (conflict-of {:type :rect :fills white :width 1}
               {:type :rect :fills grey :width 2 :applied-tokens {:fill "color.main" :width "size.main"}}
               {:type :rect :fills blue :width 3 :applied-tokens {:fill "color.branch" :width "size.branch"}}))

(defn- tokens-of
  "The label and the token of each side of the rows of `conflict`."
  [conflict]
  (mapv (fn [{:keys [label sides]}]
          [label (get-in sides [:source :token]) (get-in sides [:branch :token])])
        (brc/conflict-attr-rows conflict)))

(t/deftest a-conflict-says-the-token-of-each-side
  (t/is (= [["Relleno" "color.main" "color.branch"]] (tokens-of two-tokens))
        "in the row of the property, not in one of its own"))

(t/deftest a-side-of-a-conflict-without-a-token-keeps-its-value
  (t/is (= [["Relleno" nil "color.branch"]] (tokens-of token-against-value)))
  (t/is (= grey (-> (brc/conflict-attr-rows token-against-value) first :sides :source :value))))

(t/deftest a-conflict-about-the-token-alone-is-a-choice-of-tokens
  (let [[row :as rows] (brc/conflict-attr-rows only-the-token)]
    (t/is (= 1 (count rows)))
    (t/is (= [:applied-tokens :conflict "Relleno"] ((juxt :attr :origin :label) row)))
    (t/is (= {:source {:value white :token "color.main"}
              :branch {:value white :token nil}}
             (:sides row)))))

(t/deftest two-tokens-with-one-colour-are-not-hidden-by-another-conflict
  (let [conflict (conflict-of {:type :rect :fills white :width 1}
                              {:type :rect :fills white :width 2
                               :applied-tokens {:fill "color.main" :width "size.main"}}
                              {:type :rect :fills white :width 3
                               :applied-tokens {:fill "color.branch" :width "size.branch"}})]
    (t/is (= [["Ancho" "size.main" "size.branch"]
              ["Relleno" "color.main" "color.branch"]]
             (tokens-of conflict)))
    (t/is (= {:width :source :applied-tokens :source}
             (brc/choose-attr conflict nil :width :source))
          "the tokens come together, and the row of the fill shows it")))

(t/deftest a-value-chosen-brings-its-token
  (t/is (= {:fills :source :applied-tokens :source}
           (brc/choose-attr two-tokens nil :fills :source)))
  (t/is (= {:fills :source :applied-tokens :source}
           (brc/choose-attr token-against-value nil :fills :source))
        "a colour typed by hand does not keep the token of the other side"))

(t/deftest a-value-without-tokens-does-not-choose-them
  (let [conflict (conflict-of {:type :rect :x 1 :fills white}
                              {:type :rect :x 2 :fills grey :applied-tokens {:fill "color.main"}}
                              {:type :rect :x 3 :fills blue :applied-tokens {:fill "color.branch"}})
        res      (brc/choose-attr conflict nil :x :branch)]
    (t/is (= {:x :branch} res) "the fill still asks for its own choice")
    (t/is (= {:x :branch :fills :source :applied-tokens :source}
             (brc/choose-attr conflict res :fills :source)))))

(t/deftest a-whole-side-brings-its-tokens
  (t/is (= {:fills :source :applied-tokens :source}
           (brc/choose-side token-against-value :source))))

(t/deftest tokens-that-do-not-go-with-their-value-are-named
  (t/is (= [] (brc/split-tokens two-tokens {:fills :source :applied-tokens :source})))
  (t/is (= [] (brc/split-tokens two-owners nil)) "nothing is chosen yet")
  (let [res (-> nil
                (as-> r (brc/choose-attr two-owners r :fills :source))
                (as-> r (brc/choose-attr two-owners r :width :branch)))]
    (t/is (= ["Relleno"] (brc/split-tokens two-owners res))
          "the tokens of a layer come from one side: the last one chosen")))

(t/deftest what-one-side-did-alone-goes-in-with-its-token
  (let [conflict (conflict-of {:type :rect :x 1 :fills white}
                              {:type :rect :x 2 :fills white}
                              {:type :rect :x 3 :fills blue :applied-tokens {:fill "color.branch"}})]
    (t/is (= [{:label "Relleno" :value blue :token "color.branch" :side :branch :from :branch}]
             (brc/merged-rows conflict)))
    (t/is (= {:fills :branch :applied-tokens :branch} (brc/prefill-resolution conflict)))))

(t/deftest a-token-one-side-removed-alone-goes-in-and-says-so
  (let [conflict (conflict-of {:type :rect :x 1 :fills white :applied-tokens {:fill "color.bg"}}
                              {:type :rect :x 2 :fills white :applied-tokens {:fill "color.bg"}}
                              {:type :rect :x 3 :fills white})]
    (t/is (= [{:label "Relleno" :value white :side :branch :from :branch}]
             (brc/merged-rows conflict)))))

(t/deftest the-four-corners-ask-once
  (let [corners  (fn [radius token]
                   (into {:type :rect :applied-tokens (zipmap [:r1 :r2 :r3 :r4] (repeat token))}
                         (map #(vector % radius))
                         [:r1 :r2 :r3 :r4]))
        conflict (conflict-of (corners 0 "radius.none") (corners 4 "radius.card") (corners 8 "radius.plate"))
        [row :as rows] (brc/conflict-choices conflict)
        res      (reduce #(brc/choose-attr conflict %1 %2 :source) nil (:attrs row))]
    (t/is (= 1 (count rows)))
    (t/is (= [:r1 :r2 :r3 :r4] (sort (:attrs row))))
    (t/is (nil? (brc/row-choice nil row)))
    (t/is (= :source (brc/row-choice res row)))
    (t/is (= {:r1 :source :r2 :source :r3 :source :r4 :source :applied-tokens :source} res))
    (t/is (= [] (brc/split-tokens conflict res)))))

(t/deftest corners-with-different-values-ask-apart
  (let [conflict (conflict-of {:type :rect :r1 0 :r2 0} {:type :rect :r1 4 :r2 4} {:type :rect :r1 8 :r2 9})]
    (t/is (= [[:r1] [:r2]] (map :attrs (brc/conflict-choices conflict))))))

;; --- The outline of a path

(defn- outline
  "A path of three points and a curve, moved by `dx` and `dy`."
  [dx dy]
  (path/content [{:command :move-to :params {:x (+ 10 dx) :y (+ 20 dy)}}
                 {:command :line-to :params {:x (+ 40 dx) :y (+ 20 dy)}}
                 {:command :curve-to :params {:c1x (+ 40 dx) :c1y (+ 25 dy)
                                              :c2x (+ 35 dx) :c2y (+ 30 dy)
                                              :x (+ 30 dx) :y (+ 30 dy)}}]))

(defn- path-change
  [to]
  {:content {:source (outline 0 0) :branch to}})

(t/deftest a-path-that-only-moved-is-a-layer-that-moved
  (t/is (= [[:y {:source 20 :branch 60}]]
           (brc/visible-attrs (path-change (outline 0 40)))))
  (t/is (= "Movido" (summary (path-change (outline 0 40))))))

(t/deftest a-path-moved-both-ways-shows-both
  (t/is (= #{:x :y} (set (map first (brc/visible-attrs (path-change (outline 5 40))))))))

(t/deftest a-path-with-another-outline-is-no-text
  (let [edited (path/content (assoc-in (vec (outline 0 0)) [1 :params :x] 60))]
    (t/is (= [:path] (map first (brc/visible-attrs (path-change edited)))))
    (t/is (= "Trazado editado" (summary (path-change edited))))))

(t/deftest a-path-with-one-point-more-is-edited
  (let [longer (path/content (conj (vec (outline 0 0)) {:command :line-to :params {:x 0 :y 0}}))]
    (t/is (= "Trazado editado" (summary (path-change longer))))))

(t/deftest a-conflict-on-a-path-asks-for-the-path-not-for-a-text
  (let [conflict (conflict-of {:type :path :content (outline 0 0)}
                              {:type :path :content (outline 0 40)}
                              {:type :path :content (outline 0 80)})
        [row]    (brc/conflict-choices conflict)]
    (t/is (false? (brc/text-conflict? conflict)))
    (t/is (= "Trazado" (:label row)))
    (t/is (= {:source {:label "X 10, Y 60"} :branch {:label "X 10, Y 100"}} (:sides row)))))

;; --- How much of a group goes in

(t/deftest a-group-goes-in-whole-in-part-or-not-at-all
  (t/is (= :all (brc/group-inclusion #{"a" "b"} #{})))
  (t/is (= :some (brc/group-inclusion #{"a" "b"} #{"a" "other"})))
  (t/is (= :none (brc/group-inclusion #{"a" "b"} #{"a" "b"}))))

(t/deftest a-date-of-branching-is-written-without-a-dot
  (let [text (brc/date-time (js/Date. 2026 11 22 11 47))]
    (t/is (not (re-find #" \. " text)))
    (t/is (re-find #"2026, " text) "the time follows the date after a comma")))
