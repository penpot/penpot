;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.util-ssrf-test
  (:require
   [app.common.exceptions :as ex]
   [app.config :as cf]
   [app.http.client :as http]
   [app.util.ssrf :as ssrf]
   [clojure.test :as t]))

(defn- catch-error
  [thunk]
  (try
    (thunk)
    nil
    (catch Exception cause
      cause)))

(defn- ipv6-address
  "Build an Inet6Address from its 16 address bytes."
  [values]
  (let [bs (byte-array 16)]
    (doseq [[idx value] (map-indexed vector values)]
      (aset-byte bs idx (unchecked-byte value)))
    (java.net.Inet6Address/getByAddress nil bs -1)))

(defn- mapped-ipv6-address
  "Build an IPv4-mapped IPv6 address (::ffff:a.b.c.d) like the ones returned by
   DNS AAAA resolution, without Java converting it to an Inet4Address."
  [a b c d]
  (ipv6-address [0 0 0 0 0 0 0 0 0 0 0xFF 0xFF a b c d]))

(defn- with-resolved-address
  [address f]
  (with-redefs [ssrf/resolve-host
                (fn [_]
                  (into-array java.net.InetAddress [address]))]
    (f)))

(t/deftest validate-url-allows-public-https
  (let [original ssrf/resolve-host]
    (with-redefs [ssrf/resolve-host
                  (fn [hostname]
                    (if (= hostname "example.com")
                      (into-array java.net.InetAddress
                                  [(java.net.InetAddress/getByName "93.184.216.34")])
                      (original hostname)))]
      (t/is (true? (ssrf/safe-url? "https://example.com/foo")))
      (t/is (true? (ssrf/safe-url? "https://example.com:8080/path?q=1"))))))

(t/deftest validate-url-allows-public-http
  (let [original ssrf/resolve-host]
    (with-redefs [ssrf/resolve-host
                  (fn [hostname]
                    (if (= hostname "example.com")
                      (into-array java.net.InetAddress
                                  [(java.net.InetAddress/getByName "93.184.216.34")])
                      (original hostname)))]
      (t/is (true? (ssrf/safe-url? "http://example.com/foo"))))))

(t/deftest validate-url-blocks-disallowed-schemes
  (t/is (false? (ssrf/safe-url? "file:///etc/passwd")))
  (t/is (false? (ssrf/safe-url? "gopher://example.com")))
  (t/is (false? (ssrf/safe-url? "ftp://example.com")))
  (t/is (false? (ssrf/safe-url? "dict://example.com")))
  (t/is (false? (ssrf/safe-url? "data:text/html,<h1>hi</h1>")))
  (t/is (false? (ssrf/safe-url? "jar:http://example.com!/foo")))
  (t/is (false? (ssrf/safe-url? "javascript:alert(1)"))))

(t/deftest validate-url-blocks-loopback
  (t/is (false? (ssrf/safe-url? "http://127.0.0.1/foo")))
  (t/is (false? (ssrf/safe-url? "http://127.0.0.2/foo")))
  (t/is (false? (ssrf/safe-url? "http://[::1]/foo"))))

(t/deftest validate-url-blocks-any-local
  (t/is (false? (ssrf/safe-url? "http://0.0.0.0/foo")))
  (t/is (false? (ssrf/safe-url? "http://[::]/foo"))))

(t/deftest validate-url-blocks-link-local
  (t/is (false? (ssrf/safe-url? "http://169.254.169.254/latest/meta-data/")))
  (t/is (false? (ssrf/safe-url? "http://169.254.1.1/foo")))
  (t/is (false? (ssrf/safe-url? "http://[fe80::1]/foo"))))

(t/deftest validate-url-blocks-site-local
  (t/is (false? (ssrf/safe-url? "http://10.0.0.1/foo")))
  (t/is (false? (ssrf/safe-url? "http://172.16.0.1/foo")))
  (t/is (false? (ssrf/safe-url? "http://192.168.1.1/foo"))))

(t/deftest validate-url-blocks-cloud-metadata
  (t/is (false? (ssrf/safe-url? "http://169.254.169.254/latest/meta-data/iam/security-credentials/role")))
  (t/is (false? (ssrf/safe-url? "http://[fd00:ec2::254]/foo"))))

(t/deftest validate-url-blocks-carrier-grade-nat
  (t/is (false? (ssrf/safe-url? "http://100.64.0.1/foo")))
  (t/is (false? (ssrf/safe-url? "http://100.127.255.255/foo")))
  ;; Just outside the range should be allowed (but may be blocked by DNS resolution failing)
  ;; We test boundary: 100.63.255.255 is outside 100.64.0.0/10
  ;; But we can't easily test the "allowed" side without DNS, so we test the blocked side.

  ;; Test RFC reserved ranges
  (t/is (false? (ssrf/safe-url? "http://240.0.0.1/foo")))
  (t/is (false? (ssrf/safe-url? "http://255.255.255.255/foo"))))

(t/deftest validate-url-blocks-ipv6-ula
  (t/is (false? (ssrf/safe-url? "http://[fd00::1]/foo")))
  (t/is (false? (ssrf/safe-url? "http://[fc00::1]/foo"))))

(t/deftest validate-url-blocks-nat64-encoded-metadata
  ;; 64:ff9b::a9fe:a9fe embeds 169.254.169.254 (cloud metadata)
  (t/is (false? (ssrf/safe-url? "http://[64:ff9b::a9fe:a9fe]/latest/meta-data/"))))

(t/deftest validate-url-blocks-nat64-encoded-loopback
  ;; 64:ff9b::7f00:0001 embeds 127.0.0.1
  (t/is (false? (ssrf/safe-url? "http://[64:ff9b::7f00:1]/foo"))))

(t/deftest validate-url-blocks-6to4-encoded-private
  ;; 2002:a00:1:: embeds 10.0.0.1; 2002:c0a8:101:: embeds 192.168.1.1
  (t/is (false? (ssrf/safe-url? "http://[2002:a00:1::1]/foo")))
  (t/is (false? (ssrf/safe-url? "http://[2002:c0a8:101::1]/foo"))))

(t/deftest validate-url-blocks-teredo-encoded-addresses
  ;; Teredo server prefix 2001:0000::/32
  (t/is (false? (ssrf/safe-url?
                 "http://[2001:0000:4136:e378:8000:63bf:3fff:fdd2]/foo"))))

(t/deftest validate-url-blocks-encoded-loopback
  ;; Decimal encoding of 127.0.0.1 = 2130706433
  ;; InetAddress normalizes this to 127.0.0.1
  (t/is (false? (ssrf/safe-url? "http://2130706433/foo")))
  ;; Hex encoding 0x7f000001
  (t/is (false? (ssrf/safe-url? "http://0x7f000001/foo"))))

(t/deftest validate-url-blocks-ipv4-mapped-loopback
  (t/is (false? (ssrf/safe-url? "http://[::ffff:127.0.0.1]/foo"))))

(t/deftest validate-url-blocks-ipv4-mapped-private-address
  (with-resolved-address
    (mapped-ipv6-address 10 99 91 5)
    (fn []
      (t/is (false? (ssrf/safe-url? "http://mapped.example/foo"))))))

(t/deftest validate-url-blocks-ipv4-mapped-link-local-address
  (with-resolved-address
    (mapped-ipv6-address 169 254 169 254)
    (fn []
      (t/is (false? (ssrf/safe-url? "http://mapped.example/foo"))))))

(t/deftest validate-url-blocks-ipv4-mapped-cgnat-address
  (with-resolved-address
    (mapped-ipv6-address 100 64 99 5)
    (fn []
      (t/is (false? (ssrf/safe-url? "http://mapped.example/foo"))))))

(t/deftest validate-url-allows-public-ipv4-mapped-address
  (with-resolved-address
    (mapped-ipv6-address 93 184 216 34)
    (fn []
      (t/is (true? (ssrf/safe-url? "http://mapped.example/foo"))))))

(t/deftest validate-url-allows-ipv6-with-unrelated-ffff-bytes
  (with-resolved-address
    (ipv6-address [0 1 0 0 0 0 0 0 0 0 0xFF 0xFF 10 0 0 1])
    (fn []
      (t/is (true? (ssrf/safe-url? "http://mapped.example/foo"))))))

(t/deftest validate-url-blocks-ipv4-mapped-multicast-address
  (with-resolved-address
    (mapped-ipv6-address 224 0 0 1)
    (fn []
      (t/is (false? (ssrf/safe-url? "http://mapped.example/foo"))))))

(t/deftest resolve-allowed-addresses-blocks-ipv4-mapped-loopback
  (with-resolved-address
    (mapped-ipv6-address 127 0 0 1)
    (fn []
      (let [error (catch-error #(ssrf/resolve-allowed-addresses "mapped.example"))
            data  (ex-data error)]
        (t/is (some? error))
        (t/is (= :validation (:type data)))
        (t/is (= :ssrf-blocked-target (:code data)))))))

(t/deftest validate-url-blocks-ipv4-mapped-extra-cidr
  (with-resolved-address
    (mapped-ipv6-address 93 184 216 34)
    (fn []
      (binding [ssrf/extra-blocked-cidrs #{(ssrf/parse-cidr "93.184.216.0/24")}]
        (t/is (false? (ssrf/safe-url? "http://mapped.example/foo")))))))

(t/deftest validate-url-blocks-multicast
  (t/is (false? (ssrf/safe-url? "http://224.0.0.1/foo"))))

(t/deftest validate-url-blocks-missing-scheme
  (t/is (false? (ssrf/safe-url? "example.com/foo")))
  (t/is (false? (ssrf/safe-url? ""))))

(t/deftest validate-url-blocks-missing-host
  (t/is (false? (ssrf/safe-url? "http:///path")))
  (t/is (false? (ssrf/safe-url? "http://"))))

(t/deftest validate-url-resolves-dns
  ;; DNS-resolved internal: we use with-redefs to simulate
  (let [original ssrf/resolve-host]
    (with-redefs [ssrf/resolve-host
                  (fn [hostname]
                    (if (= hostname "evil.internal")
                      (into-array java.net.InetAddress
                                  [(java.net.InetAddress/getByName "127.0.0.1")])
                      (original hostname)))]
      (t/is (false? (ssrf/safe-url? "http://evil.internal/foo")))
      ;; A hostname that fails DNS resolution
      (t/is (false? (ssrf/safe-url? "http://nonexistent.invalid/foo"))))))

(t/deftest validate-url-dns-all-addresses-must-be-safe
  ;; If a hostname resolves to both a public and a private IP, it must be blocked
  (let [original ssrf/resolve-host]
    (with-redefs [ssrf/resolve-host
                  (fn [hostname]
                    (if (= hostname "split-brain.example")
                      (into-array java.net.InetAddress
                                  [(java.net.InetAddress/getByName "1.1.1.1")
                                   (java.net.InetAddress/getByName "127.0.0.1")])
                      (original hostname)))]
      (t/is (false? (ssrf/safe-url? "http://split-brain.example/foo"))))))

(t/deftest validate-url-allowlist-override
  (let [original-get cf/get]
    (with-redefs [cf/get (fn [key & args]
                           (if (= key :ssrf-allowed-hosts)
                             #{"localhost"}
                             (apply original-get key args)))]
      ;; localhost resolves to 127.0.0.1 which would normally be blocked
      (t/is (true? (ssrf/safe-url? "http://localhost:6060/foo"))))))

(t/deftest validate-url-extra-cidrs
  (binding [ssrf/extra-blocked-cidrs #{(ssrf/parse-cidr "203.0.113.0/24")}]
    (t/is (false? (ssrf/safe-url? "http://203.0.113.1/foo")))))

(t/deftest validate-url-throw-on-blocked
  (try
    (ssrf/validate-uri "http://127.0.0.1/foo")
    (t/is false "should have thrown")
    (catch Exception e
      (let [data (ex-data e)]
        (t/is (= :validation (:type data)))
        (t/is (= :ssrf-blocked-target (:code data)))
        (t/is (= "http://127.0.0.1/foo" (:uri data)))))))

(t/deftest validate-url-throw-on-scheme
  (try
    (ssrf/validate-uri "file:///etc/passwd")
    (t/is false "should have thrown")
    (catch Exception e
      (let [data (ex-data e)]
        (t/is (= :validation (:type data)))
        (t/is (= :ssrf-blocked-target (:code data)))
        (t/is (= "file:///etc/passwd" (:uri data)))
        (t/is (= "file" (:scheme data)))))))

(t/deftest validate-url-throw-on-missing-host
  (try
    (ssrf/validate-uri "http:///path")
    (t/is false "should have thrown")
    (catch Exception e
      (let [data (ex-data e)]
        (t/is (= :validation (:type data)))
        (t/is (= :ssrf-blocked-target (:code data)))
        (t/is (= "http:///path" (:uri data)))
        (t/is (nil? (:host data)))))))

(t/deftest validate-url-throw-on-dns-failure
  (try
    (ssrf/validate-uri "http://nonexistent.invalid/foo")
    (t/is false "should have thrown")
    (catch Exception e
      (let [data (ex-data e)]
        (t/is (= :validation (:type data)))
        (t/is (= :ssrf-blocked-target (:code data)))
        (t/is (= "http://nonexistent.invalid/foo" (:uri data)))))))

(t/deftest resolve-allowed-addresses-returns-public-addresses
  (with-redefs [ssrf/resolve-host
                (fn [hostname]
                  (if (= hostname "public.example")
                    (into-array java.net.InetAddress
                                [(java.net.InetAddress/getByName "93.184.216.34")])
                    nil))]
    (let [addresses (ssrf/resolve-allowed-addresses "public.example")]
      (t/is (= 1 (alength addresses)))
      (t/is (= "93.184.216.34" (.getHostAddress (aget addresses 0)))))))

(t/deftest resolve-allowed-addresses-rejects-blocked-ipv4
  (let [original ssrf/resolve-host]
    (with-redefs [ssrf/resolve-host
                  (fn [hostname]
                    (if (= hostname "private.example")
                      (into-array java.net.InetAddress
                                  [(java.net.InetAddress/getByName "127.0.0.1")])
                      (original hostname)))]
      (let [error (catch-error #(ssrf/resolve-allowed-addresses "private.example"))
            data  (ex-data error)]
        (t/is (some? error))
        (t/is (= :validation (:type data)))
        (t/is (= :ssrf-blocked-target (:code data)))
        (t/is (= "private.example" (:host data)))))))

(t/deftest resolve-allowed-addresses-rejects-blocked-ipv6
  (with-redefs [ssrf/resolve-host
                (fn [hostname]
                  (if (= hostname "private6.example")
                    (into-array java.net.InetAddress
                                [(java.net.InetAddress/getByName "::1")])
                    nil))]
    (let [error (catch-error #(ssrf/resolve-allowed-addresses "private6.example"))
          data  (ex-data error)]
      (t/is (some? error))
      (t/is (= :validation (:type data)))
      (t/is (= :ssrf-blocked-target (:code data))))))

(t/deftest resolve-allowed-addresses-rejects-mixed-addresses
  (with-redefs [ssrf/resolve-host
                (fn [hostname]
                  (if (= hostname "split-brain.example")
                    (into-array java.net.InetAddress
                                [(java.net.InetAddress/getByName "1.1.1.1")
                                 (java.net.InetAddress/getByName "127.0.0.1")])
                    nil))]
    (let [error (catch-error #(ssrf/resolve-allowed-addresses "split-brain.example"))]
      (t/is (some? error))
      (t/is (= :ssrf-blocked-target (:code (ex-data error)))))))

(t/deftest resolve-allowed-addresses-allows-allowlisted-private-host
  (let [original-get cf/get]
    (with-redefs [cf/get
                  (fn [key & args]
                    (if (= key :ssrf-allowed-hosts)
                      #{"private.example"}
                      (apply original-get key args)))
                  ssrf/resolve-host
                  (fn [hostname]
                    (if (= hostname "private.example")
                      (into-array java.net.InetAddress
                                  [(java.net.InetAddress/getByName "127.0.0.1")])
                      nil))]
      (let [addresses (ssrf/resolve-allowed-addresses "private.example")]
        (t/is (= 1 (alength addresses)))
        (t/is (= "127.0.0.1" (.getHostAddress (aget addresses 0))))))))

(t/deftest resolve-allowed-addresses-reads-allowlist-per-call
  (let [original-get cf/get
        allowed?     (atom #{})]
    (with-redefs [cf/get
                  (fn [key & args]
                    (if (= key :ssrf-allowed-hosts)
                      @allowed?
                      (apply original-get key args)))
                  ssrf/resolve-host
                  (fn [_]
                    (into-array java.net.InetAddress
                                [(java.net.InetAddress/getByName "127.0.0.1")]))]
      (t/is (= :ssrf-blocked-target
               (:code (ex-data (catch-error #(ssrf/resolve-allowed-addresses "private.example"))))))
      (reset! allowed? #{"private.example"})
      (t/is (= 1 (alength (ssrf/resolve-allowed-addresses "private.example")))))))

(t/deftest resolve-allowed-addresses-rejects-unresolved-host
  (with-redefs [ssrf/resolve-host (constantly nil)]
    (let [error (catch-error #(ssrf/resolve-allowed-addresses "missing.example"))
          data  (ex-data error)]
      (t/is (some? error))
      (t/is (= :validation (:type data)))
      (t/is (= :ssrf-blocked-target (:code data)))
      (t/is (= "uri host could not be resolved" (:hint data))))))

(t/deftest resolve-allowed-addresses-rejects-blocked-ipv4-literal
  (let [error (catch-error #(ssrf/resolve-allowed-addresses "127.0.0.1"))
        data  (ex-data error)]
    (t/is (some? error))
    (t/is (= :ssrf-blocked-target (:code data)))))

(t/deftest resolve-allowed-addresses-rejects-blocked-bracketed-ipv6-literal
  (let [error (catch-error #(ssrf/resolve-allowed-addresses "[::1]"))
        data  (ex-data error)]
    (t/is (some? error))
    (t/is (= :ssrf-blocked-target (:code data)))))

(t/deftest resolve-allowed-addresses-respects-extra-blocked-cidrs
  (let [original ssrf/resolve-host]
    (with-redefs [ssrf/resolve-host
                  (fn [hostname]
                    (if (= hostname "extra.example")
                      (into-array java.net.InetAddress
                                  [(java.net.InetAddress/getByName "203.0.113.9")])
                      (original hostname)))]
      (binding [ssrf/extra-blocked-cidrs #{(ssrf/parse-cidr "203.0.113.0/24")}]
        (t/is (= :ssrf-blocked-target
                 (:code (ex-data (catch-error #(ssrf/resolve-allowed-addresses "extra.example"))))))))))

;; ---------------------------------------------------------------------------
;; http/req automatic SSRF validation
;; ---------------------------------------------------------------------------

(t/deftest http-req-validates-ssrf-by-default
  ;; `http/req` should invoke ssrf/validate-uri before sending the request.
  ;; We verify this by checking that a blocked URI raises an SSRF error
  ;; without ever reaching the network (validate-uri throws first).
  (try
    (http/req {} {:method :get :uri "http://127.0.0.1/secret"})
    (t/is false "should have thrown an SSRF error")
    (catch Exception e
      (t/is (= :ssrf-blocked-target (:code (ex-data e)))))))

(t/deftest http-req-skip-ssrf-check-bypasses-validation
  ;; When :skip-ssrf-check? true is passed, ssrf/validate-uri must NOT be
  ;; called. We verify by patching validate-uri to record whether it was called.
  (let [called? (atom false)]
    (with-redefs [ssrf/validate-uri (fn [_] (reset! called? true))]
      ;; The request will fail at the network level (no real server), but that's
      ;; fine — we only care that validate-uri was not called beforehand.
      (try
        (http/req {} {:method :get :uri "http://127.0.0.1/secret"} {:skip-ssrf-check? true})
        (catch Exception _))
      (t/is (false? @called?) "validate-uri should not be called when :skip-ssrf-check? is true"))))

(t/deftest http-req-with-redirects-validates-ssrf-by-default
  ;; req-with-redirects must also validate the initial URI automatically.
  (try
    (http/req-with-redirects {} {:method :get :uri "http://10.0.0.1/internal"})
    (t/is false "should have thrown an SSRF error")
    (catch Exception e
      (t/is (= :ssrf-blocked-target (:code (ex-data e)))))))

(t/deftest http-req-with-redirects-skip-ssrf-check-bypasses-validation
  (let [called? (atom false)]
    (with-redefs [ssrf/validate-uri (fn [_] (reset! called? true))]
      (try
        (http/req-with-redirects {} {:method :get :uri "http://10.0.0.1/internal"} {:skip-ssrf-check? true})
        (catch Exception _))
      (t/is (false? @called?) "validate-uri should not be called when :skip-ssrf-check? is true"))))
