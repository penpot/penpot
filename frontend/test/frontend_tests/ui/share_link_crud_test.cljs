;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.ui.share-link-crud-test
  (:require
   ["react-dom/server" :as rds]
   [app.main.ui.viewer.share-link-crud :as share-link-crud
    :refer [can-manage-share-link?]]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

(mf/defc stub-share-link*
  {::mf/private true}
  []
  [:span "Share link"])

(defn- render-links-section
  [links]
  (with-redefs [share-link-crud/collapsible-link* stub-share-link*]
    (rds/renderToStaticMarkup
     (mf/element (deref #'share-link-crud/links-section*)
                 #js {:links links
                      :createLink false}))))

(defn- render-link-editor-actions
  [changed?]
  (rds/renderToStaticMarkup
   (mf/element (deref #'share-link-crud/link-editor-actions*)
               (js-obj "changed?" changed?))))

(t/deftest share-link-creator-with-read-only-access-cannot-manage-link
  (t/is (false? (can-manage-share-link? "creator"
                                        false
                                        false
                                        {:owner-id "creator"}))))

(t/deftest share-link-creator-with-edit-access-can-manage-link
  (t/is (true? (can-manage-share-link? "creator"
                                       true
                                       false
                                       {:owner-id "creator"}))))

(t/deftest share-link-admin-with-edit-access-can-manage-link
  (t/is (true? (can-manage-share-link? "admin"
                                       true
                                       true
                                       {:owner-id "creator"}))))

(t/deftest share-link-non-owner-editor-cannot-manage-link
  (t/is (false? (can-manage-share-link? "editor"
                                        true
                                        false
                                        {:owner-id "creator"}))))

(t/deftest link-editor-always-shows-all-actions-and-disables-save-without-changes
  (let [markup (render-link-editor-actions false)]
    (t/is (= 3 (count (re-seq #"<button" markup))))
    (t/is (str/includes? markup "common.share-link.destroy-link"))
    (t/is (str/includes? markup "labels.cancel"))
    (t/is (re-find #"<button[^>]*disabled[^>]*>labels.save</button>" markup))))

(t/deftest link-editor-enables-save-when-there-are-changes
  (let [markup (render-link-editor-actions true)]
    (t/is (= 3 (count (re-seq #"<button" markup))))
    (t/is (re-find #"<button[^>]*>labels.save</button>" markup))
    (t/is (not (re-find #"<button[^>]*disabled[^>]*>labels.save</button>" markup)))))

(t/deftest empty-share-link-list-does-not-show-the-expand-control
  (let [markup (render-links-section [])]
    (t/is (= 1 (count (re-seq #"<button" markup))))
    (t/is (str/includes? markup "<h3 id=\"share-links-title\""))
    (t/is (str/includes? markup "aria-labelledby=\"share-links-title\""))
    (t/is (str/includes? markup "common.share-link.links-title (0)"))
    (t/is (not (str/includes? markup "icon-arrow-right")))
    (t/is (not (str/includes? markup "aria-expanded")))
    (t/is (str/includes? markup "common.share-link.new-link"))
    (t/is (str/includes? markup "links-content"))))

(t/deftest non-empty-share-link-list-is-always-visible-with-a-static-title
  (let [markup (render-links-section [{:id "share-link-id"}])]
    (t/is (= 1 (count (re-seq #"<button" markup))))
    (t/is (nil? (re-find #"<button[^>]*links-header-title" markup)))
    (t/is (str/includes? markup "common.share-link.links-title (1)"))
    (t/is (str/includes? markup "Share link"))))
