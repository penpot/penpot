;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns common-tests.types.token-test
  (:require
   [app.common.schema :as sm]
   [app.common.types.token :as cto]
   [clojure.set :as set]
   [clojure.test :as t]))

(t/deftest test-valid-token-name
  ;; Allow regular namespace token names
  (t/is (true? (sm/validate cto/schema:token-name "Foo")))
  (t/is (true? (sm/validate cto/schema:token-name "foo")))
  (t/is (true? (sm/validate cto/schema:token-name "FOO")))
  (t/is (true? (sm/validate cto/schema:token-name "Foo.Bar.Baz")))
  ;; Allow $ inside or at the end of the name, but not at the beginning
  (t/is (true? (sm/validate cto/schema:token-name "Foo$Bar$Baz")))
  (t/is (true? (sm/validate cto/schema:token-name "Foo$Bar$Baz$")))
  (t/is (false? (sm/validate cto/schema:token-name "$Foo$Bar$Baz")))
  ;; Disallow starting and trailing dots
  (t/is (false? (sm/validate cto/schema:token-name "....Foo.Bar.Baz")))
  (t/is (false? (sm/validate cto/schema:token-name "Foo.Bar.Baz....")))
  ;; Disallow multiple separator dots
  (t/is (false? (sm/validate cto/schema:token-name "Foo..Bar.Baz")))
  ;; Disallow any special characters
  (t/is (false? (sm/validate cto/schema:token-name "Hey Foo.Bar")))
  (t/is (false? (sm/validate cto/schema:token-name "HeyÅFoo.Bar")))
  (t/is (false? (sm/validate cto/schema:token-name "Hey%Foo.Bar")))
  (t/is (false? (sm/validate cto/schema:token-name "Hey / Foo/Bar"))))


(t/deftest per-side-stroke-shape-test
  (t/testing "boards and rectangles support per-side stroke widths"
    (t/is (true? (cto/per-side-stroke-shape? :rect)))
    (t/is (true? (cto/per-side-stroke-shape? :frame))))

  (t/testing "other shape types do not support per-side stroke widths"
    (t/is (false? (cto/per-side-stroke-shape? :circle)))
    (t/is (false? (cto/per-side-stroke-shape? :text)))
    (t/is (false? (cto/per-side-stroke-shape? :path)))
    (t/is (false? (cto/per-side-stroke-shape? :image)))
    (t/is (false? (cto/per-side-stroke-shape? :group)))
    (t/is (false? (cto/per-side-stroke-shape? nil)))))

(t/deftest shape-type->attributes-test
  (t/testing "rectangles and images take radius tokens but no spacing or typography"
    (let [attrs (cto/shape-type->attributes :rect false)]
      (t/is (set/subset? cto/border-radius-keys attrs))
      (t/is (set/subset? cto/color-keys attrs))
      (t/is (set/subset? #{:x :y} attrs))
      (t/is (empty? (set/intersection cto/spacing-gap-padding-keys attrs)))
      (t/is (empty? (set/intersection cto/typography-keys attrs)))
      (t/is (= attrs (cto/shape-type->attributes :image false)))))

  (t/testing "boards take gap and padding tokens only when they have a layout"
    (let [board        (cto/shape-type->attributes :frame false)
          layout-board (cto/shape-type->attributes :frame true)]
      (t/is (= (cto/shape-type->attributes :rect false) board))
      (t/is (empty? (set/intersection cto/spacing-gap-padding-keys board)))
      (t/is (set/subset? cto/spacing-gap-padding-keys layout-board))
      (t/is (set/subset? board layout-board))))

  (t/testing "texts take typography and number tokens but no radius"
    (let [attrs (cto/shape-type->attributes :text false)]
      (t/is (set/subset? cto/typography-keys attrs))
      (t/is (set/subset? cto/number-keys attrs))
      (t/is (set/subset? cto/color-keys attrs))
      (t/is (empty? (set/intersection cto/border-radius-keys attrs)))))

  (t/testing "circles, paths, booleans and svgs share the generic attributes"
    (let [attrs (cto/shape-type->attributes :circle false)]
      (t/is (set/subset? cto/sizing-keys attrs))
      (t/is (set/subset? cto/opacity-keys attrs))
      (t/is (set/subset? cto/rotation-keys attrs))
      (t/is (set/subset? cto/stroke-width-keys attrs))
      (t/is (set/subset? cto/shadow-keys attrs))
      (t/is (empty? (set/intersection cto/border-radius-keys attrs)))
      (t/is (= attrs
               (cto/shape-type->attributes :path false)
               (cto/shape-type->attributes :bool false)
               (cto/shape-type->attributes :svg-raw false)))))

  (t/testing "the layout flag only matters for boards"
    (t/is (= (cto/shape-type->attributes :rect false)
             (cto/shape-type->attributes :rect true)))
    (t/is (= (cto/shape-type->attributes :text false)
             (cto/shape-type->attributes :text true))))

  (t/testing "groups take no tokens"
    (t/is (nil? (cto/shape-type->attributes :group false)))
    (t/is (nil? (cto/shape-type->attributes :group true)))))

(t/deftest token-value-with-refs
  (t/testing "empty value"
    (t/is (= (cto/insert-ref "" 0 "token1")
             {:value "{token1}" :cursor 8})))

  (t/testing "value without references"
    (t/is (= (cto/insert-ref "ABC" 0 "token1")
             {:value "{token1}ABC" :cursor 8}))
    (t/is (= (cto/insert-ref "23 + " 5 "token1")
             {:value "23 + {token1}" :cursor 13}))
    (t/is (= (cto/insert-ref "23 + " 5 "token1")
             {:value "23 + {token1}" :cursor 13})))

  (t/testing "value with closed references"
    (t/is (= (cto/insert-ref "{token2}" 8 "token1")
             {:value "{token2}{token1}" :cursor 16}))
    (t/is (= (cto/insert-ref "{token2}" 6 "token1")
             {:value "{token1}" :cursor 8}))
    (t/is (= (cto/insert-ref "{token2} + + {token3}" 10 "token1")
             {:value "{token2} +{token1} + {token3}" :cursor 18}))
    (t/is (= (cto/insert-ref "{token2} + {token3}" 16 "token1")
             {:value "{token2} + {token1}" :cursor 19})))

  (t/testing "value with open references"
    (t/is (= (cto/insert-ref "{tok" 4 "token1")
             {:value "{token1}" :cursor 8}))
    (t/is (= (cto/insert-ref "{tok" 2 "token1")
             {:value "{token1}ok" :cursor 8}))
    (t/is (= (cto/insert-ref "{token2}{" 9 "token1")
             {:value "{token2}{token1}" :cursor 16}))
    (t/is (= (cto/insert-ref "{token2{}" 8 "token1")
             {:value "{token2{token1}" :cursor 15}))
    (t/is (= (cto/insert-ref "{token2} + { + token3}" 12 "token1")
             {:value "{token2} + {token1} + token3}" :cursor 19}))
    (t/is (= (cto/insert-ref "{token2{}" 8 "token1")
             {:value "{token2{token1}" :cursor 15}))
    (t/is (= (cto/insert-ref "{token2} + {{{{{{{{{{ + {token3}" 21 "token1")
             {:value "{token2} + {token1} + {token3}" :cursor 19})))

  (t/testing "value with broken references"
    (t/is (= (cto/insert-ref "{tok {en2}" 6 "token1")
             {:value "{tok {token1}" :cursor 13}))
    (t/is (= (cto/insert-ref "{tok en2}" 5 "token1")
             {:value "{tok {token1}en2}" :cursor 13})))

  (t/testing "edge cases"
    (t/is (= (cto/insert-ref "" 0 "x")
             {:value "{x}" :cursor 3}))
    (t/is (= (cto/insert-ref "abc" 3 "x")
             {:value "abc{x}" :cursor 6}))
    (t/is (= (cto/insert-ref "{token2}" 0 "x")
             {:value "{x}{token2}" :cursor 3}))
    (t/is (= (cto/insert-ref "abc" 3 "")
             {:value "abc{}" :cursor 5}))
    (t/is (= (cto/insert-ref "{a} {b}" 4 "x")
             {:value "{a} {x}{b}" :cursor 7}))
    (t/is (= (cto/insert-ref "{a {b {c" 8 "x")
             {:value "{a {b {x}" :cursor 9}))
    (t/is (= (cto/insert-ref "{ { {" 5 "x")
             {:value "{ { {x}" :cursor 7})))

  ;; inside-ref? coverage
  (t/is (= (cto/insert-ref "AAA " 4 "x")
           {:value "AAA {x}" :cursor 7}))
  (t/is (= (cto/insert-ref "{abc}" 5 "x")
           {:value "{abc}{x}" :cursor 8}))
  (t/is (= (cto/insert-ref "{a}{b}" 6 "x")
           {:value "{a}{b}{x}" :cursor 9}))
  (t/is (= (cto/insert-ref "abc}" 4 "x")
           {:value "abc}{x}" :cursor 7}))
  (t/is (= (cto/insert-ref "{abc[}" 0 "x")
           {:value "{x}{abc[}" :cursor 3}))
  (t/is (= (cto/insert-ref "{abc[}" 1 "x")
           {:value "{x}" :cursor 3}))

  ;; inside-closed-ref? coverage
  (t/is (= (cto/insert-ref "{abc}" 1 "x")
           {:value "{x}" :cursor 3}))
  (t/is (= (cto/insert-ref "abc {def}ghi" 8 "x")
           {:value "abc {x}ghi" :cursor 7}))
  (t/is (= (cto/insert-ref "{ab cd}" 3 "x")
           {:value "{x} cd}" :cursor 3}))
  (t/is (= (cto/insert-ref "{a}{bc}" 5 "x")
           {:value "{a}{x}" :cursor 6})))

(t/deftest durations-are-in-milliseconds
  (t/is (= 200 (cto/parse-duration "200ms")))
  (t/is (= 1500 (cto/parse-duration "1.5s")))
  (t/is (= 200 (cto/parse-duration " 200 ")))
  (t/is (nil? (cto/parse-duration "200px")))
  (t/is (nil? (cto/parse-duration "-200ms")))
  (t/is (nil? (cto/parse-duration "fast"))))

(t/deftest a-curve-has-four-numbers
  (t/is (= [0.4 0 0.2 1] (mapv #(if (== % (int %)) (int %) %) (cto/parse-cubic-bezier "0.4, 0, 0.2, 1"))))
  (t/is (= (cto/parse-cubic-bezier "0.34, 1.56, 0.64, 1")
           (cto/parse-cubic-bezier "cubic-bezier(0.34, 1.56, 0.64, 1)")
           (cto/parse-cubic-bezier "[0.34, 1.56, 0.64, 1]")))
  (t/is (= [0.4 -1 0.2 1] (cto/parse-cubic-bezier [0.4 -1 0.2 1])))
  (t/is (nil? (cto/parse-cubic-bezier "0.4, 0, 0.2")))
  (t/is (nil? (cto/parse-cubic-bezier "1.4, 0, 0.2, 1")))
  (t/is (nil? (cto/parse-cubic-bezier "ease"))))
