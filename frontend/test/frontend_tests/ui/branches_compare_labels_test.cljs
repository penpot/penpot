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
       "workspace.branches.compare.attr.padding" "Margen interior"
       "workspace.branches.compare.summary.attr" "%s cambiado"
       "workspace.branches.compare.summary.moved" "Movido"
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
