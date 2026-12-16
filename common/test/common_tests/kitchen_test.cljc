;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.kitchen-test
  (:require
   [app.common.data :as d]
   [app.common.kitchen :as kitchen]
   [app.common.schema.generators :as sg]
   [app.common.schema.test :as smt]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [clojure.test :as t]
   [clojure.test.check.generators :as tg]))

(def ^:private installed
  [{:id :one-variant
    :variants [{:id :default}]}
   {:id :two-variants
    :variants [{:id :first} {:id :second}]}
   {:id :notes
    :variants [{:id :default}]}
   {:id :notes-list
    :variants [{:id :default}]
    :requires [:notes]}
   {:id :notes-panel
    :variants [{:id :default}]
    :requires [:notes-list]}
   {:id :rival
    :variants [{:id :default}]
    :incompatible-with [:notes]}])

;; ---- Active set: the user's experiments

(t/deftest active-experiments-are-empty-without-user-or-file
  (t/is (= {} (kitchen/get-active-experiments installed {}))))

(t/deftest active-experiments-ignore-experiments-not-installed
  (t/is (= {:one-variant :default}
           (kitchen/get-active-experiments installed {:user {:one-variant {}
                                                             :not-installed {}}}))))

(t/deftest active-experiment-without-variant-gets-the-first-one
  (t/is (= {:two-variants :first}
           (kitchen/get-active-experiments installed {:user {:two-variants {}}}))))

(t/deftest active-experiment-keeps-a-known-variant
  (t/is (= {:two-variants :second}
           (kitchen/get-active-experiments installed {:user {:two-variants {:variant :second}}}))))

(t/deftest active-experiment-with-unknown-variant-gets-the-first-one
  (t/is (= {:two-variants :first}
           (kitchen/get-active-experiments installed {:user {:two-variants {:variant :removed}}}))))

(t/deftest active-experiment-turns-on-what-it-requires
  (t/is (= {:notes :default :notes-list :default :notes-panel :default}
           (kitchen/get-active-experiments installed {:user {:notes-panel {}}}))))

(t/deftest disabled-experiment-is-off
  (t/is (= {:one-variant :default}
           (kitchen/get-active-experiments installed {:user {:one-variant {} :two-variants {}}
                                                      :disabled #{:two-variants}}))))

(t/deftest experiment-is-off-when-something-it-requires-is-disabled
  (t/is (= {}
           (kitchen/get-active-experiments installed {:user {:notes-panel {}}
                                                      :disabled #{:notes}}))))

;; ---- Active set: inside a file

(t/deftest file-experiments-are-on-without-the-user
  (t/is (= {:notes :default :notes-list :default}
           (kitchen/get-active-experiments installed {:file {:required {:notes-list {}}}}))))

(t/deftest file-variant-wins-over-the-user-variant
  (t/is (= {:two-variants :second}
           (kitchen/get-active-experiments installed {:user {:two-variants {:variant :first}}
                                                      :file {:required {:two-variants {:variant :second}}}}))))

(t/deftest experiment-excluded-by-the-file-is-off-for-the-user
  (t/is (= {:one-variant :default}
           (kitchen/get-active-experiments installed {:user {:one-variant {} :notes {}}
                                                      :file {:excluded #{:notes}}}))))

(t/deftest experiment-is-off-when-the-file-excludes-something-it-requires
  (t/is (= {}
           (kitchen/get-active-experiments installed {:user {:notes-list {}}
                                                      :file {:excluded #{:notes}}}))))

(t/deftest user-experiment-incompatible-with-the-file-is-off-inside-it
  (t/is (= {:notes :default}
           (kitchen/get-active-experiments installed {:user {:rival {}}
                                                      :file {:required {:notes {}}}}))))

(t/deftest user-experiment-is-off-when-what-it-requires-is-incompatible-with-the-file
  (let [installed (conj installed {:id :rival-list
                                   :variants [{:id :default}]
                                   :requires [:rival]})]
    (t/is (= {:notes :default}
             (kitchen/get-active-experiments installed {:user {:rival-list {}}
                                                        :file {:required {:notes {}}}})))))

;; ---- Turning experiments on and off

(t/deftest enable-adds-the-experiment
  (t/is (= {:two-variants {}}
           (kitchen/enable installed nil :two-variants))))

(t/deftest enable-keeps-the-chosen-variant
  (t/is (= {:two-variants {:variant :second}}
           (kitchen/enable installed {:two-variants {:variant :second}} :two-variants))))

(t/deftest enable-adds-what-the-experiment-requires
  (t/is (= {:notes-panel {} :notes-list {} :notes {}}
           (kitchen/enable installed nil :notes-panel))))

(t/deftest enable-ignores-experiments-not-installed
  (t/is (= {} (kitchen/enable installed {} :not-installed))))

(t/deftest enable-refuses-an-experiment-incompatible-with-one-on
  (t/is (= {:notes {}} (kitchen/enable installed {:notes {}} :rival))))

(t/deftest enable-refuses-when-what-it-requires-is-incompatible
  (t/is (= {:rival {}} (kitchen/enable installed {:rival {}} :notes-list))))

(t/deftest blockers-list-the-incompatible-experiments
  (t/is (= [:rival] (kitchen/get-blockers installed {:rival {}} :notes-panel))))

(t/deftest file-requirement-without-variant-runs-the-default
  (t/is (= {:two-variants :first}
           (kitchen/get-active-experiments installed {:user {:two-variants {:variant :second}}
                                                      :file {:required {:two-variants {}}}}))))

(t/deftest get-turned-off-lists-the-experiment-when-disabled
  (t/is (= [:notes] (kitchen/get-turned-off installed #{:notes} :notes))))

(t/deftest get-turned-off-lists-what-it-requires-when-disabled
  (t/is (= [:notes] (kitchen/get-turned-off installed #{:notes} :notes-list))))

(t/deftest get-turned-off-is-empty-without-disabled-experiments
  (t/is (= [] (kitchen/get-turned-off installed #{:rival} :notes-list))))

(t/deftest disable-removes-the-experiment
  (t/is (= {:one-variant {}}
           (kitchen/disable installed {:one-variant {} :two-variants {}} :two-variants))))

(t/deftest disable-removes-what-requires-the-experiment
  (t/is (= {:one-variant {}}
           (kitchen/disable installed {:one-variant {} :notes {} :notes-list {} :notes-panel {}} :notes))))

(t/deftest select-variant-turns-the-experiment-on
  (t/is (= {:two-variants {:variant :second}}
           (kitchen/select-variant installed nil :two-variants :second))))

(t/deftest default-variant-is-the-first-one
  (t/is (= :first
           (kitchen/get-default-variant (kitchen/get-experiment installed :two-variants)))))

;; ---- Properties

(def ^:private pool
  [:a :b :c :d :e])

(def ^:private gen-variant
  (sg/elements [nil :v1 :v2 :unknown]))

(def ^:private gen-installed
  (sg/mcat (fn [ids]
             (apply sg/tuple
                    (map (fn [id]
                           (sg/fmap (fn [[variant-count requires incompatible]]
                                      {:id id
                                       :variants (subvec [{:id :v1} {:id :v2}] 0 variant-count)
                                       :requires (vec (remove #{id} requires))
                                       :incompatible-with (vec (remove #{id} incompatible))})
                                    (sg/tuple (sg/elements [1 2])
                                              (sg/subseq pool)
                                              (sg/subseq pool))))
                         ids)))
           (sg/subseq pool)))

(def ^:private gen-selection
  "A map from ids, some not installed, to a chosen variant, which may
  be missing or unknown."
  (sg/mcat (fn [ids]
             (sg/fmap (fn [variants]
                        (zipmap ids
                                (map #(if % {:variant %} {}) variants)))
                      (apply sg/tuple (repeat (count ids) gen-variant))))
           (sg/subseq (conj pool :x))))

(def ^:private gen-context
  (sg/let [installed gen-installed
           user      gen-selection
           required  gen-selection
           excluded  (sg/subseq pool)
           disabled  (sg/subseq pool)]
    {:installed installed
     :user      user
     :file      {:required required
                 :excluded (set excluded)}
     :disabled  (set disabled)}))

(defn- get-required-ids
  [installed id]
  (:requires (kitchen/get-experiment installed id)))

(defn- incompatible?
  [installed a b]
  (or (contains? (set (:incompatible-with (kitchen/get-experiment installed a))) b)
      (contains? (set (:incompatible-with (kitchen/get-experiment installed b))) a)))

(t/deftest active-experiments-are-installed-and-allowed
  (smt/check!
   (smt/for [{:keys [installed file disabled] :as context} gen-context]
     (let [active (kitchen/get-active-experiments installed context)]
       (every? (fn [id]
                 (and (some? (kitchen/get-experiment installed id))
                      (not (contains? disabled id))
                      (not (contains? (:excluded file) id))))
               (keys active))))
   {:num 500}))

(t/deftest active-experiments-include-what-they-require
  (smt/check!
   (smt/for [{:keys [installed] :as context} gen-context]
     (let [active (kitchen/get-active-experiments installed context)]
       (every? (fn [id]
                 (every? #(contains? active %) (get-required-ids installed id)))
               (keys active))))
   {:num 500}))

(t/deftest active-variants-are-variants-of-the-experiment
  (smt/check!
   (smt/for [{:keys [installed] :as context} gen-context]
     (every? (fn [[id variant]]
               (some #(= variant (:id %)) (:variants (kitchen/get-experiment installed id))))
             (kitchen/get-active-experiments installed context)))
   {:num 500}))

(t/deftest user-experiments-never-turn-off-the-file-experiments
  (smt/check!
   (smt/for [{:keys [installed] :as context} gen-context]
     (let [file-only (kitchen/get-active-experiments installed (dissoc context :user))
           active    (kitchen/get-active-experiments installed context)]
       (= file-only (select-keys active (keys file-only)))))
   {:num 500}))

(t/deftest user-experiments-inside-a-file-are-compatible-with-it
  (smt/check!
   (smt/for [{:keys [installed] :as context} gen-context]
     (let [file-ids (set (keys (kitchen/get-active-experiments installed (dissoc context :user))))
           active   (kitchen/get-active-experiments installed context)]
       (every? (fn [id]
                 (or (contains? file-ids id)
                     (not-any? #(incompatible? installed id %) file-ids)))
               (keys active))))
   {:num 500}))

(t/deftest enabled-experiment-is-active-with-what-it-requires
  (smt/check!
   (smt/for [{:keys [installed user]} gen-context
             id (sg/elements pool)]
     (let [next (kitchen/enable installed user id)]
       (or (= next user)
           (let [active (kitchen/get-active-experiments installed {:user next})]
             (and (contains? active id)
                  (every? #(contains? active %) (get-required-ids installed id)))))))
   {:num 500}))

(t/deftest disabled-experiment-leaves-nothing-that-requires-it
  (smt/check!
   (smt/for [{:keys [installed user]} gen-context
             id (sg/elements pool)]
     (let [active (kitchen/get-active-experiments installed {:user (kitchen/disable installed user id)})]
       (not (contains? active id))))
   {:num 500}))

;; ---- Experiment data

(t/deftest experiment-id-comes-from-the-keyword-namespace
  (t/is (= :shape-notes (kitchen/get-experiment-id :exp.shape-notes/note)))
  (t/is (nil? (kitchen/get-experiment-id :name)))
  (t/is (nil? (kitchen/get-experiment-id :app.main/note)))
  (t/is (nil? (kitchen/get-experiment-id :exp/note)))
  (t/is (nil? (kitchen/get-experiment-id "exp.shape-notes/note"))))

(t/deftest experiment-ids-are-found-at-any-depth
  (let [changes [{:type :add-obj
                  :obj {:id 1 :name "Rect" :exp.shape-notes/note "Hello"}}
                 {:type :mod-obj
                  :operations [{:type :set :attr :exp.tilt/angle :val 10}]}
                 {:type :exp.layer-bookmarks/add-bookmark :id 2}
                 {:type :mod-obj
                  :operations [{:type :set :attr :touched :val #{:exp.marks/role-group}}]}
                 {:type :mod-obj
                  :operations [{:type :set :attr :content
                                :val {:type "root"
                                      :children [{:type "paragraph"
                                                  :children [{:text "a" :exp.text-marks/role "quote"}]}]}}]}]]
    (t/is (= #{:shape-notes :tilt :layer-bookmarks :marks :text-marks}
             (kitchen/get-experiment-ids changes)))))

(t/deftest core-data-has-no-experiment-ids
  (t/is (= #{} (kitchen/get-experiment-ids [{:type :add-obj :obj {:id 1 :name "a" :type :rect}}]))))

(t/deftest requirement-problems-name-unknown-disabled-and-excluded-experiments
  (t/is (= [{:id :gone :reason :unknown}
            {:id :notes :reason :excluded}
            {:id :two-variants :reason :disabled}]
           (kitchen/get-requirement-problems installed {:excluded #{:notes}}
                                             #{:notes :gone :two-variants :one-variant}
                                             #{:two-variants}))))

(t/deftest requirement-problems-are-empty-for-installed-experiments
  (t/is (= [] (kitchen/get-requirement-problems installed nil #{:notes} #{}))))

(t/deftest add-requirements-records-the-client-variant
  (t/is (= {:required {:two-variants {:variant :second}}}
           (kitchen/add-requirements installed nil #{:two-variants} {:two-variants :second}))))

(t/deftest add-requirements-uses-the-default-variant-without-one
  (t/is (= {:required {:two-variants {:variant :first}}}
           (kitchen/add-requirements installed {} #{:two-variants} {}))))

(t/deftest add-requirements-keeps-an-existing-variant
  (t/is (= {:required {:two-variants {:variant :second}}}
           (kitchen/add-requirements installed {:required {:two-variants {:variant :second}}}
                                     #{:two-variants} {:two-variants :first}))))

(t/deftest add-requirements-adds-what-the-experiment-requires
  (t/is (= {:required {:notes {:variant :default}
                       :notes-list {:variant :default}}
            :excluded #{:rival}}
           (kitchen/add-requirements installed {:excluded #{:rival}} #{:notes-list} {}))))

(t/deftest add-requirements-ignores-experiments-not-installed
  (t/is (= {} (kitchen/add-requirements installed nil #{:gone} {}))))

;; ---- Opening a file

(def ^:private registered
  (into #{:left-out} (map :id) installed))

(defn- get-states
  [required & {:keys [excluded disabled removed]}]
  (kitchen/get-file-states installed registered
                           {:required (zipmap required (repeat {:variant :default}))
                            :excluded (set excluded)}
                           (set disabled) (set removed)))

(t/deftest an-installed-experiment-is-active
  (t/is (= [{:id :notes :state :active}] (get-states [:notes]))))

(t/deftest a-registered-experiment-left-out-is-broken
  (t/is (= [{:id :left-out :state :broken}] (get-states [:left-out]))))

(t/deftest a-disabled-experiment-is-disabled
  (t/is (= [{:id :notes :state :disabled}] (get-states [:notes] :disabled [:notes]))))

(t/deftest an-experiment-whose-requirement-is-disabled-is-broken
  (t/is (= [{:id :notes :state :disabled}
            {:id :notes-list :state :broken}]
           (get-states [:notes :notes-list] :disabled [:notes]))))

(t/deftest a-removed-experiment-is-removed
  (t/is (= [{:id :gone :state :removed}] (get-states [:gone] :removed [:gone]))))

(t/deftest an-experiment-nobody-knows-is-unknown
  (t/is (= [{:id :elsewhere :state :unknown}] (get-states [:elsewhere]))))

(t/deftest an-excluded-experiment-has-no-state
  (t/is (= [] (get-states [:left-out] :excluded [:left-out]))))

(t/deftest blocking-states-are-broken-disabled-and-unknown
  (t/is (= [{:id :elsewhere :state :unknown}
            {:id :left-out :state :broken}]
           (kitchen/get-blocking-states
            (get-states [:notes :left-out :elsewhere :gone] :removed [:gone])))))

;; ---- Removing an experiment from a file

(t/deftest removal-takes-out-what-requires-the-removed-experiment
  (t/is (= #{:notes :notes-list :notes-panel}
           (kitchen/get-removal-ids installed
                                    {:required {:notes {} :notes-list {} :notes-panel {} :one-variant {}}}
                                    #{:notes}))))

(t/deftest removal-of-an-unknown-experiment-takes-only-it
  (t/is (= #{:gone} (kitchen/get-removal-ids installed {:required {:gone {} :notes {}}} #{:gone}))))

(t/deftest removal-drops-keys-and-keywords-of-the-experiment
  (let [data {:pages-index {1 {:objects {2 {:name "a"
                                            :exp.notes/note "hello"
                                            :exp.other/keep 1
                                            :touched #{:geometry-group :exp.notes/note-group}}}
                               :exp.notes/bookmarks [1 2]}}
              :items [:exp.notes/x :y {:exp.notes/z 1 :w 2}]}]
    (t/is (= {:pages-index {1 {:objects {2 {:name "a"
                                            :exp.other/keep 1
                                            :touched #{:geometry-group}}}}}
              :items [:y {:w 2}]}
             (kitchen/remove-experiment-data data #{:notes})))))

(t/deftest removal-keeps-a-shape-a-valid-shape
  (let [shape  (-> (cts/setup-shape {:id (uuid/next) :type :rect :name "r"
                                     :x 0 :y 0 :width 10 :height 10
                                     :parent-id uuid/zero :frame-id uuid/zero})
                   (assoc :exp.notes/note "hello"))
        shape' (kitchen/remove-experiment-data shape #{:notes})]
    (t/is (cts/shape? shape'))
    (t/is (not (contains? shape' :exp.notes/note)))
    (t/is (cts/valid-shape? shape'))))

(t/deftest removal-keeps-ordered-collections
  (let [data (kitchen/remove-experiment-data {:a (d/ordered-set :x :exp.notes/y :z)
                                              :b (d/ordered-map :k 1 :exp.notes/l 2 :m 3)}
                                             #{:notes})]
    (t/is (= [:x :z] (vec (:a data))))
    (t/is (= [:k :m] (vec (keys (:b data)))))))

(def ^:private gen-key
  (tg/elements [:name :x :y :exp.a/one :exp.a/two :exp.b/three :exp.c/four]))

(def ^:private gen-value
  (tg/recursive-gen (fn [inner]
                      (tg/one-of [(tg/map gen-key inner {:max-elements 4})
                                  (tg/vector inner 0 4)
                                  (tg/set inner {:max-elements 4})]))
                    (tg/one-of [gen-key tg/small-integer tg/string-alphanumeric])))

(def ^:private gen-data
  ;; File data is a map
  (tg/map gen-key gen-value {:max-elements 6}))

(t/deftest removal-leaves-no-data-of-the-experiment
  (smt/check!
   (smt/for [data gen-data]
     (not (contains? (kitchen/get-experiment-ids (kitchen/remove-experiment-data data #{:a}))
                     :a)))
   {:num 500}))

(t/deftest removal-adds-no-experiment-data
  ;; Data under a removed key goes with it, whatever experiment owns it
  (smt/check!
   (smt/for [data gen-data]
     (every? (disj (kitchen/get-experiment-ids data) :a)
             (kitchen/get-experiment-ids (kitchen/remove-experiment-data data #{:a}))))
   {:num 500}))

(t/deftest removal-changes-nothing-without-the-experiment-data
  (smt/check!
   (smt/for [data gen-data]
     (let [data (kitchen/remove-experiment-data data #{:a})]
       (= data (kitchen/remove-experiment-data data #{:a}))))
   {:num 500}))

(t/deftest removal-of-an-absent-experiment-changes-nothing
  (smt/check!
   (smt/for [data gen-data]
     (= data (kitchen/remove-experiment-data data #{:absent})))
   {:num 500}))

;; ---- Removing shapes of an experiment's type

(defn- make-objects
  "Returns an objects map from `[id type parent-id frame-id]` rows, with
  the root, each parent listing its children in row order."
  [rows]
  (reduce (fn [objects [id type parent-id frame-id]]
            (-> objects
                (assoc id {:id id :type type :parent-id parent-id :frame-id frame-id})
                (update-in [parent-id :shapes] (fnil conj []) id)))
          {uuid/zero {:id uuid/zero :type :frame :parent-id uuid/zero
                      :frame-id uuid/zero :shapes []}}
          rows))

(def ^:private a (uuid/custom 1))
(def ^:private b (uuid/custom 2))
(def ^:private c (uuid/custom 3))
(def ^:private e (uuid/custom 4))

(t/deftest a-removed-type-gives-its-place-to-its-children
  (let [objects (make-objects [[a :rect uuid/zero uuid/zero]
                               [b :exp.star/star uuid/zero uuid/zero]
                               [c :rect b uuid/zero]
                               [e :rect b uuid/zero]
                               [(uuid/custom 5) :rect uuid/zero uuid/zero]])
        result  (kitchen/remove-experiment-shapes objects #{:star})]
    (t/is (not (contains? result b)))
    (t/is (= [a c e (uuid/custom 5)] (get-in result [uuid/zero :shapes])))
    (t/is (= uuid/zero (get-in result [c :parent-id])))
    (t/is (= uuid/zero (get-in result [e :parent-id])))))

(t/deftest the-shapes-a-removed-type-framed-take-its-frame
  (let [objects (make-objects [[a :frame uuid/zero uuid/zero]
                               [b :exp.star/star a a]
                               [c :rect b b]])
        result  (kitchen/remove-experiment-shapes objects #{:star})]
    (t/is (= a (get-in result [c :frame-id])))
    (t/is (= a (get-in result [c :parent-id])))))

(t/deftest a-removed-type-at-the-top-of-a-selection-leaves-its-children
  ;; A copied selection holds no parent for its top shapes
  (let [objects {b {:id b :type :exp.star/star :parent-id a :frame-id a :shapes [c]}
                 c {:id c :type :rect :parent-id b :frame-id a}}]
    (t/is (= {c {:id c :type :rect :parent-id a :frame-id a}}
             (kitchen/remove-experiment-shapes objects #{:star})))))

(t/deftest removal-takes-out-shapes-of-the-experiment-type
  (let [data {:pages-index {a {:objects (make-objects [[b :exp.star/star uuid/zero uuid/zero]
                                                       [c :rect uuid/zero uuid/zero]])}}}
        data (kitchen/remove-experiment-data data #{:star})]
    (t/is (= #{uuid/zero c} (set (keys (get-in data [:pages-index a :objects])))))
    (t/is (= [c] (get-in data [:pages-index a :objects uuid/zero :shapes])))))

(t/deftest removal-takes-out-components-whose-main-shape-goes
  (let [data {:pages-index {a {:objects (make-objects [[b :exp.star/star uuid/zero uuid/zero]])}}
              :components  {c {:id c :main-instance-id b :main-instance-page a}
                            e {:id e :main-instance-id (uuid/custom 9) :deleted true
                               :objects {(uuid/custom 9) {:id (uuid/custom 9) :type :exp.star/star}}}}}]
    (t/is (= {} (:components (kitchen/remove-experiment-data data #{:star}))))))

(def ^:private to-rect
  (fn [shape objects]
    (assoc shape :type :rect :child-count (count objects))))

(t/deftest a-fallback-replaces-shapes-of-the-experiment-type
  (let [data {:pages-index {a {:objects (make-objects [[b :exp.star/star uuid/zero uuid/zero]
                                                       [c :rect uuid/zero uuid/zero]])}}
              :components  {e {:id e :objects {b {:id b :type :exp.star/star}}}}}
        data (kitchen/apply-fallbacks data {:exp.star/star to-rect} #{:star})]
    (t/is (= {:id b :type :rect :parent-id uuid/zero :frame-id uuid/zero :child-count 3}
             (get-in data [:pages-index a :objects b])))
    (t/is (= :rect (get-in data [:components e :objects b :type])))
    (t/is (= :rect (get-in data [:pages-index a :objects c :type])))))

(t/deftest a-fallback-leaves-experiments-not-removed
  (let [data {:pages-index {a {:objects (make-objects [[b :exp.star/star uuid/zero uuid/zero]])}}}]
    (t/is (= data (kitchen/apply-fallbacks data {:exp.star/star to-rect} #{:notes})))))

(t/deftest removal-keeps-what-a-fallback-made
  (let [data (-> {:pages-index {a {:objects (make-objects [[b :exp.star/star uuid/zero uuid/zero]])}}}
                 (kitchen/apply-fallbacks {:exp.star/star to-rect} #{:star})
                 (kitchen/remove-experiment-data #{:star}))]
    (t/is (= :rect (get-in data [:pages-index a :objects b :type])))
    (t/is (= [b] (get-in data [:pages-index a :objects uuid/zero :shapes])))))

(def ^:private gen-tree
  ;; Rows of a shape tree: each shape is a child of the root or of an
  ;; earlier shape that holds children. `:star` shapes are of the
  ;; experiment's type, and `:star-frame` ones are also the frame of
  ;; their children.
  (sg/fmap (fn [rows]
             (reduce (fn [result [kind choice]]
                       (let [id        (uuid/custom (inc (count result)))
                             holders   (into [uuid/zero]
                                             (comp (filter #(#{:group :frame :star :star-frame} (:kind %)))
                                                   (map :id))
                                             result)
                             parent-id (nth holders (mod choice (count holders)))
                             parent    (d/seek #(= parent-id (:id %)) result)
                             frame-id  (cond
                                         (nil? parent) uuid/zero
                                         (#{:frame :star-frame} (:kind parent)) parent-id
                                         :else (:frame-id parent))]
                         (conj result {:id id :kind kind :parent-id parent-id :frame-id frame-id})))
                     []
                     rows))
           (tg/vector (tg/tuple (tg/elements [:rect :group :frame :star :star-frame])
                                tg/nat)
                      0 16)))

(defn- tree->objects
  [tree]
  (make-objects (map (fn [{:keys [id kind parent-id frame-id]}]
                       [id (case kind
                             (:star :star-frame) :exp.star/star
                             kind)
                        parent-id frame-id])
                     tree)))

(defn- get-depth-first
  "Returns the ids of `objects` below the root, depth first."
  [objects]
  (letfn [(walk [id]
            (mapcat (fn [child] (cons child (walk child)))
                    (get-in objects [id :shapes])))]
    (vec (walk uuid/zero))))

(defn- get-kept-ancestor
  "Returns the closest of the shape's ancestors, through `attr`, that
  isn't of the experiment's type."
  [objects attr id]
  (let [up (get-in objects [id attr])]
    (if (= :exp.star/star (get-in objects [up :type]))
      (recur objects attr up)
      up)))

(t/deftest removal-leaves-a-whole-tree
  (smt/check!
   (smt/for [tree gen-tree]
     (let [objects (tree->objects tree)
           result  (kitchen/remove-experiment-shapes objects #{:star})]
       (and (not-any? #(= :exp.star/star (:type %)) (vals result))
            (every? (fn [[id {:keys [parent-id]}]]
                      (or (= id uuid/zero)
                          (= 1 (count (filter #{id} (get-in result [parent-id :shapes]))))))
                    result)
            (every? (fn [{:keys [id shapes]}]
                      (every? #(= id (get-in result [% :parent-id])) shapes))
                    (vals result)))))
   {:num 300}))

(t/deftest removal-keeps-the-order-and-the-closest-kept-ancestors
  (smt/check!
   (smt/for [tree gen-tree]
     (let [objects (tree->objects tree)
           result  (kitchen/remove-experiment-shapes objects #{:star})
           kept?   #(not= :exp.star/star (get-in objects [% :type]))]
       (and (= (filterv kept? (get-depth-first objects)) (get-depth-first result))
            (every? (fn [id]
                      (and (= (get-kept-ancestor objects :parent-id id)
                              (get-in result [id :parent-id]))
                           (= (get-kept-ancestor objects :frame-id id)
                              (get-in result [id :frame-id]))))
                    (get-depth-first result)))))
   {:num 300}))

(t/deftest exclusion-drops-the-requirement-and-records-it
  (t/is (= {:required {:one-variant {}} :excluded #{:notes :notes-list :rival}}
           (kitchen/exclude-experiments {:required {:notes {} :notes-list {} :one-variant {}}
                                         :excluded #{:rival}}
                                        #{:notes :notes-list} true))))

(t/deftest removal-without-exclusion-only-drops-the-requirement
  (t/is (= {:required {}}
           (kitchen/exclude-experiments {:required {:gone {}}} #{:gone} false))))

(t/deftest an-exclusion-can-be-lifted
  (t/is (= {:excluded #{:rival}}
           (kitchen/include-experiment {:excluded #{:notes :rival}} :notes))))

;; ---- Keeping data out of a file

(t/deftest removed-changes-lose-the-experiment-data
  (let [changes [{:type :exp.notes/add-note :id 1}
                 {:type :mod-obj :id 2
                  :operations [{:type :set :attr :exp.notes/note :val "a"}
                               {:type :set :attr :name :val "b"}
                               {:type :set-touched :touched #{:exp.notes/group :geometry-group}}]}
                 {:type :add-obj :id 3 :obj {:name "c" :exp.notes/note "d" :exp.other/keep 1}}]]
    (t/is (= [{:type :mod-obj :id 2
               :operations [{:type :set :attr :name :val "b"}
                            {:type :set-touched :touched #{:geometry-group}}]}
              {:type :add-obj :id 3 :obj {:name "c" :exp.other/keep 1}}]
             (kitchen/remove-experiment-changes changes #{:notes})))))

(t/deftest removed-changes-lose-the-shapes-of-the-experiment-type
  (let [changes [{:type :add-obj :id b :parent-id a :frame-id a
                  :obj {:id b :type :exp.star/star :parent-id a :frame-id a}}
                 {:type :add-obj :id c :parent-id b :frame-id b
                  :obj {:id c :type :rect :parent-id b :frame-id b}}
                 {:type :mod-obj :id b :operations [{:type :set :attr :name :val "s"}]}
                 {:type :mov-objects :parent-id a :shapes [b c]}
                 {:type :mov-objects :parent-id b :shapes [c]}
                 {:type :del-obj :id b}]]
    (t/is (= [{:type :add-obj :id c :parent-id a :frame-id a
               :obj {:id c :type :rect :parent-id a :frame-id a}}
              {:type :mov-objects :parent-id a :shapes [c]}]
             (kitchen/remove-experiment-changes changes #{:star})))))

(t/deftest removed-changes-lose-operations-that-set-an-experiment-keyword
  (t/is (= [{:type :mod-obj :id a :operations []}]
           (kitchen/remove-experiment-changes
            [{:type :mod-obj :id a :operations [{:type :set :attr :type :val :exp.star/star}]}]
            #{:star}))))

(t/deftest unaccepted-ids-are-unknown-disabled-or-excluded
  (t/is (= #{:gone :rival :two-variants}
           (kitchen/get-unaccepted-ids installed {:excluded #{:rival}}
                                       [{:obj {:exp.gone/a 1 :exp.rival/b 2
                                               :exp.two-variants/c 3 :exp.notes/d 4}}]
                                       #{:two-variants}))))

;; ---- The active set in the renderer

(t/deftest the-renderer-set-has-a-bit-per-active-experiment
  (t/is (= {:low 2r10101 :high 0 :variants [[0 0] [2 0] [4 0]]}
           (kitchen/get-renderer-set installed {:one-variant :default
                                                :notes :default
                                                :notes-panel :default}))))

(t/deftest the-renderer-set-gives-the-position-of-each-variant
  (t/is (= {:low 2r10 :high 0 :variants [[1 1]]}
           (kitchen/get-renderer-set installed {:two-variants :second}))))

(t/deftest an-unknown-variant-is-the-default-in-the-renderer
  (t/is (= [[1 0]]
           (:variants (kitchen/get-renderer-set installed {:two-variants :removed})))))

(t/deftest experiments-past-32-use-the-high-half
  (let [many (mapv (fn [i] {:id (keyword (str "e" i)) :variants [{:id :default}]}) (range 70))]
    (t/is (= {:low 1 :high 2r100 :variants [[0 0] [34 0]]}
             (kitchen/get-renderer-set many {:e0 :default :e34 :default})))))

(t/deftest experiments-past-the-capacity-stay-out-of-the-renderer
  (let [many (mapv (fn [i] {:id (keyword (str "e" i)) :variants [{:id :default}]}) (range 70))]
    (t/is (= {:low 0 :high 0 :variants []}
             (kitchen/get-renderer-set many {:e64 :default :e69 :default})))))

;; ---- Marker experiments and the wasm renderer

(def ^:private with-marker
  (conj installed
        {:id :joins :variants [{:id :round} {:id :bevel}] :marker true :renders true}))

(t/deftest a-marker-experiment-the-file-lacks-gets-a-mark
  (t/is (= [{:type :exp.joins/mark}]
           (kitchen/get-marks with-marker {:joins :round :notes :default} {}))))

(t/deftest a-file-that-requires-the-marker-gets-no-mark
  (t/is (empty? (kitchen/get-marks with-marker {:joins :round} {:required {:joins {:variant :round}}}))))

(t/deftest an-inactive-marker-gets-no-mark
  (t/is (empty? (kitchen/get-marks with-marker {:notes :default} {}))))

(t/deftest a-mark-makes-the-file-require-the-experiment
  (t/is (= #{:joins} (kitchen/get-experiment-ids [{:type (kitchen/get-mark-type :joins)}]))))

(t/deftest a-rendering-experiment-needs-the-wasm-renderer
  (t/is (true? (kitchen/needs-wasm-renderer? with-marker {:joins :bevel})))
  (t/is (false? (kitchen/needs-wasm-renderer? with-marker {:notes :default}))))

(t/deftest the-active-set-round-trips-through-the-request-header
  (let [active {:notes :default :two-variants :second}]
    (t/is (= "notes:default,two-variants:second" (kitchen/encode-active-experiments active)))
    (t/is (= active (kitchen/decode-active-experiments (kitchen/encode-active-experiments active))))))

(t/deftest a-malformed-header-pair-is-left-out
  (t/is (= {:notes :default}
           (kitchen/decode-active-experiments "notes:default, bad, :x,Up:Per")))
  (t/is (= {} (kitchen/decode-active-experiments nil))))
