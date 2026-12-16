;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns kitchen.fragment-test
  (:require
   [clojure.string :as str]
   [clojure.test :as t]
   [kitchen.fragment :as fragment]
   [kitchen.helpers :as h]))

(def ^:private header-path "frontend/src/app/main/ui/viewer/header.cljs")

(def ^:private fragment
  (str "(ns app.main.ui.viewer.header\n"
       "  (:require\n"
       "   [app.common.data :as d]\n"
       "   [rumext.v2 :as mf]))\n"
       "\n"
       ";; the title, with the timeline's time\n"
       "(mf/defc header--motion*\n"
       "  [{:keys [page]}]\n"
       "  [:header (get-title page) (d/name :t)])\n"))

(t/deftest the-fragment-names-its-core-file
  (t/is (= header-path (fragment/get-core-path (str "fragments/" header-path))))
  (t/is (nil? (fragment/get-core-path "fragments/README.md")))
  (t/is (nil? (fragment/get-core-path header-path))))

(t/deftest a-fragment-reads-as-its-forms
  (t/is (= "app.main.ui.viewer.header" (fragment/get-name fragment)))
  (t/is (str/starts-with? (fragment/get-body fragment) ";; the title"))
  (t/is (= #{"header--motion*"} (fragment/get-defined-names (fragment/get-body fragment))))
  (t/is (= #{"get-title" "header*" "zoom-levels"} (fragment/get-defined-names h/viewer-header))))

(t/deftest a-fragment-joins-its-core-namespace
  (let [text (fragment/apply-fragment header-path h/viewer-header fragment "motion")]
    (t/is (str/includes? text "  (:require\n   [app.common.data :as d]\n   [rumext.v2 :as mf]))"))
    (t/is (= 1 (count (re-seq #"rumext\.v2" text))))
    (t/is (str/ends-with? text (str ";; ---- Added by the experiment motion\n\n"
                                    ";; the title, with the timeline's time\n"
                                    "(mf/defc header--motion*\n"
                                    "  [{:keys [page]}]\n"
                                    "  [:header (get-title page) (d/name :t)])\n")))))

(t/deftest a-fragment-stays-out-of-core-names
  (t/is (empty? (fragment/get-problems header-path h/viewer-header fragment)))
  (t/is (= ["fragments/frontend/src/app/main/ui/viewer/header.cljs defines get-title, which core defines"]
           (fragment/get-problems header-path h/viewer-header
                                  (str fragment "\n(defn get-title [page] page)\n"))))
  (t/is (= ["fragments/frontend/src/app/main/ui/viewer/header.cljs: alias mf is app.main.ui.mf, but rumext.v2 in core"]
           (fragment/get-problems header-path h/viewer-header
                                  (str/replace fragment "rumext.v2 :as mf" "app.main.ui.mf :as mf"))))
  (t/is (= ["fragments/frontend/src/app/main/ui/viewer/header.cljs: its ns form can't hold :refer-clojure"]
           (fragment/get-problems header-path h/viewer-header
                                  (str/replace fragment "  (:require" "  (:refer-clojure :exclude [loop])\n  (:require"))))
  (t/is (= ["fragments/frontend/src/app/main/ui/viewer/header.cljs names app.x, but frontend/src/app/main/ui/viewer/header.cljs is app.main.ui.viewer.header"]
           (fragment/get-problems header-path h/viewer-header
                                  (str/replace fragment "(ns app.main.ui.viewer.header" "(ns app.x")))))

(t/deftest a-rust-fragment-is-appended-as-it-is
  (t/is (= "render-wasm/src/render.rs" (fragment/get-core-path "fragments/render-wasm/src/render.rs")))
  (t/is (nil? (fragment/get-core-path "fragments/frontend/src/x.rs")))
  (t/is (= "fn core() {}\n\n// ---- Added by the experiment motion\n\nfn draw_motion() {}\n"
           (fragment/apply-fragment "render-wasm/src/render.rs" "fn core() {}\n" "\nfn draw_motion() {}\n" "motion"))))
