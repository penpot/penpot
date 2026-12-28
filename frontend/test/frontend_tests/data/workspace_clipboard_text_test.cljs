;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-clipboard-text-test
  (:require
   ["jsdom" :refer [JSDOM]]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.main.data.workspace.clipboard :as dwcp]
   [app.main.data.workspace.texts :as dwt]
   [app.main.fonts :as fonts]
   [app.util.clipboard :as clipboard]
   [app.util.text.clipboard :as text-clipboard]
   [cljs.test :as t :include-macros true]))

(def ^:private big-style
  {:font-id "gfont-roboto"
   :font-family "Roboto"
   :font-variant-id "700"
   :font-weight "700"
   :font-style "normal"
   :font-size "48"})

(defn- penpot-html
  "Clipboard HTML of `text` copied in Penpot with `style`."
  [text style]
  (let [content {:type "root"
                 :children [{:type "paragraph-set"
                             :children [{:type "paragraph"
                                         :children [(assoc style :text text)]}]}]}]
    (clipboard/plain-text->html text (text-clipboard/payload->html content (uuid/next) (uuid/next)))))

(t/deftest html-text-takes-the-words-of-penpot-text
  (t/is (= "Hello" (#'dwcp/html->text (penpot-html "Hello" big-style)))))

(defn- html->text-with-dom
  "`html->text` with a jsdom `DOMParser`, which Node lacks."
  [html]
  (let [previous (.-DOMParser js/globalThis)]
    (set! (.-DOMParser js/globalThis) (.-DOMParser (.-window (JSDOM. ""))))
    (try
      (#'dwcp/html->text html)
      (finally
        (set! (.-DOMParser js/globalThis) previous)))))

(t/deftest html-text-takes-the-visible-text-of-other-html
  (t/is (= "Hello world" (html->text-with-dom "<p><b>Hello</b> world</p>"))))

(t/deftest html-text-is-nil-without-text
  (t/is (nil? (html->text-with-dom "<p></p>"))))

(t/deftest pasted-content-gives-every-line-the-attrs
  (let [content (#'dwcp/as-content "One\nTwo" big-style)
        spans   (->> (txt/node-seq txt/is-text-node? content) (map #(dissoc % :text)))]
    (t/is (= ["One" "Two"] (map :text (txt/node-seq txt/is-text-node? content))))
    (t/is (every? #(= big-style %) spans))))

(t/deftest new-text-attrs-take-the-last-font-style
  (with-redefs [fonts/installed? #(= "gfont-roboto" %)]
    (let [attrs (dwt/get-new-text-attrs {:workspace-global {:default-font big-style}})]
      (t/is (= big-style (select-keys attrs (keys big-style))))
      (t/is (= (:fills (txt/get-default-text-attrs)) (:fills attrs))))))

(t/deftest new-text-attrs-ignore-a-missing-font
  (with-redefs [fonts/installed? (constantly false)]
    (t/is (= (txt/get-default-text-attrs)
             (dwt/get-new-text-attrs {:workspace-global {:default-font big-style}})))))
