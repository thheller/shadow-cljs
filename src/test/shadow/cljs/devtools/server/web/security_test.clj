(ns shadow.cljs.devtools.server.web.security-test
  (:require
    [clojure.core.async :as async :refer (>!!)]
    [clojure.test :refer [deftest is testing]]
    [cognitect.transit :as transit]
    [shadow.cljs.devtools.server :as server]
    [shadow.cljs.devtools.server.common :as server-common]
    [shadow.cljs.devtools.server.web :as web]
    [shadow.cljs.devtools.server.web.security :as security]
    [shadow.http.router :as http]
    [shadow.remote.relay.api :as relay-api]
    [shadow.remote.relay.local :as relay])
  (:import
    [java.io ByteArrayInputStream ByteArrayOutputStream]
    [java.nio.charset StandardCharsets]))

(defn- transit-str [data]
  (let [out (ByteArrayOutputStream. 4096)
        writer (transit/writer out :json)]
    (transit/write writer data)
    (.toString out "UTF-8")))

(defn- make-req
  ([opts]
   (let [{:keys [host bind-host method uri scheme headers query-string body config http relay]
          :or {host "localhost:9630"
               bind-host "127.0.0.1"
               method :get
               uri "/"
               scheme :http
               headers {}
               config {}
               http {}}} opts
         base-headers (cond-> headers
                        (and host (not (contains? headers "host")))
                        (assoc "host" host))
         ring-req (cond-> {:request-method method
                           :uri uri
                           :scheme scheme
                           :headers base-headers}
                    query-string
                    (assoc :query-string query-string)
                    body
                    (assoc :body (ByteArrayInputStream. (.getBytes ^String body StandardCharsets/UTF_8))))]
     (-> {:config config
          :http (merge {:host bind-host
                        :port 9630
                        :server-token "secret-server-token"
                        :runtime-token "runtime-only-token"}
                       http)
          :relay relay
          :transit-read server-common/transit-read-in
          :transit-str transit-str
          :ring-request ring-req}
         (http/prepare)))))

(defn- recv! [ch]
  (async/alt!!
    ch ([v] v)
    (async/timeout 1000) ::timeout))

(deftest allowed-host-test
  (testing "loopback hosts allowed when bound to 127.0.0.1"
    (doseq [h ["localhost"
               "localhost:9630"
               "LOCALHOST:9630"
               "app.localhost:9630"
               "127.0.0.1"
               "127.0.0.1:9630"
               "127.0.1.1:9630"
               "[::1]"
               "[::1]:9630"]]
      (is (true? (security/allowed-host? (make-req {:host h :bind-host "127.0.0.1"}))) h)))

  (testing "DNS rebinding and malformed hosts blocked"
    (doseq [h ["evil.com"
               "evil.com:9630"
               "localhost.evil.com:9630"
               "127.0.0.1.evil.com:9630"
               "localhost@evil.com:9630"
               "localhost:abc"
               "localhost:99999"
               ""
               nil]]
      (is (false? (security/allowed-host? (make-req {:host h :bind-host "127.0.0.1"}))) (pr-str h)))
    (is (false? (security/allowed-host? (make-req {:host "evil.com:9630" :bind-host "0.0.0.0"}))))
    (is (false? (security/allowed-host? (make-req {:host "999.999.999.999:9630" :bind-host "0.0.0.0"})))))

  (testing "IP literals allowed only when bound to wildcard or exact bind host"
    (is (false? (security/allowed-host? (make-req {:host "192.168.1.10:9630" :bind-host "127.0.0.1"}))))
    (is (true? (security/allowed-host? (make-req {:host "192.168.1.10:9630" :bind-host "0.0.0.0"}))))
    (is (true? (security/allowed-host? (make-req {:host "[fe80::1]:9630" :bind-host "0.0.0.0"}))))
    (is (true? (security/allowed-host? (make-req {:host "192.168.1.10:9630" :bind-host "192.168.1.10"})))))

  (testing ":allowed-hosts config override"
    (is (true? (security/allowed-host?
                 (make-req {:host "myapp.local:9630"
                            :config {:http {:allowed-hosts #{"myapp.local"}}}}))))
    (is (true? (security/allowed-host?
                 (make-req {:host "sub.dev.test:9630"
                            :config {:http {:allowed-hosts ["*.dev.test"]}}}))))
    (is (false? (security/allowed-host?
                  (make-req {:host "evil.com:9630"
                             :config {:http {:allowed-hosts #{"myapp.local"}}}}))))))

(deftest allowed-ws-origin-test
  (testing "absent origin allowed for non-browser clients"
    (is (true? (security/allowed-ws-origin? (make-req {}) true)))
    (is (true? (security/allowed-ws-origin? (make-req {}) false))))

  (testing "privileged WS requires same-origin as Host or :allowed-origins"
    (is (true? (security/allowed-ws-origin?
                 (make-req {:host "localhost:9630"
                            :headers {"origin" "http://localhost:9630"}})
                 true)))
    (is (false? (security/allowed-ws-origin?
                  (make-req {:host "localhost:9630"
                             :headers {"origin" "http://localhost:8000"}})
                  true)))
    (is (false? (security/allowed-ws-origin?
                  (make-req {:host "localhost:9630"
                             :headers {"origin" "https://evil.com"}})
                  true)))
    (is (false? (security/allowed-ws-origin?
                  (make-req {:host "localhost:9630"
                             :headers {"origin" "null"}})
                  true)))
    (is (true? (security/allowed-ws-origin?
                 (make-req {:host "localhost:9630"
                            :headers {"origin" "http://myapp.local:9630"}
                            :config {:http {:allowed-origins #{"http://myapp.local:9630"}}}})
                 true))))

  (testing "runtime WS allows loopback, mixed-loopback, same host across ports, and :allowed-origins"
    (is (true? (security/allowed-ws-origin?
                 (make-req {:host "localhost:9630"
                            :headers {"origin" "http://localhost:8000"}})
                 false)))
    (is (true? (security/allowed-ws-origin?
                 (make-req {:host "localhost:9630"
                            :headers {"origin" "http://127.0.0.1:8000"}})
                 false)))
    (is (true? (security/allowed-ws-origin?
                 (make-req {:host "192.168.1.10:9630"
                            :bind-host "0.0.0.0"
                            :headers {"origin" "http://192.168.1.10:8000"}})
                 false)))
    (is (false? (security/allowed-ws-origin?
                  (make-req {:host "localhost:9630"
                             :headers {"origin" "https://evil.com"}})
                  false)))
    (is (false? (security/allowed-ws-origin?
                  (make-req {:host "localhost:9630"
                             :headers {"origin" "null"}})
                  false)))
    (is (true? (security/allowed-ws-origin?
                 (make-req {:host "localhost:9630"
                            :headers {"origin" "https://dev.example.com"}
                            :config {:http {:allowed-origins #{"https://dev.example.com"}}}})
                 false)))))

(deftest cross-site-blocked-test
  (testing "cross-site subresources and form POST blocked"
    (is (true? (security/cross-site-blocked?
                 (make-req {:uri "/cache/app/js/main.js"
                            :headers {"sec-fetch-site" "cross-site"
                                      "sec-fetch-mode" "no-cors"
                                      "sec-fetch-dest" "script"
                                      "referer" "https://evil.com/"}}))))
    (is (true? (security/cross-site-blocked?
                 (make-req {:method :post
                            :uri "/api/open-file"
                            :headers {"sec-fetch-site" "cross-site"
                                      "sec-fetch-mode" "navigate"
                                      "sec-fetch-dest" "document"
                                      "origin" "https://evil.com"}})))))

  (testing "cross-site navigate blocked for side-effectful paths, allowed for UI root"
    (doseq [path ["/repl-js/foo" "/browser-test" "/~/some.ns" "/api/project-info"]]
      (is (true? (security/cross-site-blocked?
                   (make-req {:method :get
                              :uri path
                              :headers {"sec-fetch-site" "cross-site"
                                        "sec-fetch-mode" "navigate"
                                        "sec-fetch-dest" "document"
                                        "referer" "https://evil.com/"}})))
          path))
    (is (false? (security/cross-site-blocked?
                  (make-req {:method :get
                             :uri "/"
                             :headers {"sec-fetch-site" "cross-site"
                                       "sec-fetch-mode" "navigate"
                                       "sec-fetch-dest" "document"
                                       "referer" "https://evil.com/"}})))))

  (testing "mixed loopback 127.0.0.1 <-> localhost allowed"
    (is (false? (security/cross-site-blocked?
                  (make-req {:method :post
                             :uri "/api/open-file"
                             :host "localhost:9630"
                             :headers {"sec-fetch-site" "cross-site"
                                       "origin" "http://127.0.0.1:8000"}}))))
    (is (false? (security/cross-site-blocked?
                  (make-req {:method :get
                             :uri "/cache/app/js/main.js"
                             :host "localhost:9630"
                             :headers {"sec-fetch-site" "cross-site"
                                       "referer" "http://127.0.0.1:8000/"}}))))))

(deftest web-and-api-handlers-test
  (testing "/api/token is removed (404)"
    (let [res (web/root (make-req {:method :get :uri "/api/token"}))]
      (is (= 404 (:status res)))))

  (testing "evil Host returns 403 on web/root"
    (let [res (web/root (make-req {:host "evil.com:9630" :uri "/"}))]
      (is (= 403 (:status res)))))

  (testing "cross-site script load from evil.com returns 403"
    (let [res (web/root (make-req {:uri "/cache/x/js/repl.js"
                                   :headers {"sec-fetch-site" "cross-site"
                                             "sec-fetch-dest" "script"
                                             "referer" "https://evil.com/"}}))]
      (is (= 403 (:status res)))))

  (testing "same-site responses get CORP: same-site and X-Frame-Options: SAMEORIGIN"
    (let [res (web/root (make-req {:uri "/" :headers {"sec-fetch-site" "same-origin"}}))]
      (is (= 200 (:status res)))
      (is (= "SAMEORIGIN" (get-in res [:headers "X-Frame-Options"])))
      (is (= "same-site" (get-in res [:headers "Cross-Origin-Resource-Policy"])))))

  (testing "open-file enforces token and origin, reflects allowed CORS origin"
    (let [body (transit-str {:file "README.md" :line 1 :column 1})]
      (is (= 403 (:status (web/root (make-req {:method :post
                                               :uri "/api/open-file"
                                               :body body})))))
      (is (= 403 (:status (web/root (make-req {:method :post
                                               :uri "/api/open-file"
                                               :headers {"origin" "https://evil.com"
                                                         "x-shadow-token" "runtime-only-token"}
                                               :body body})))))
      (let [res (web/root (make-req {:method :post
                                     :uri "/api/open-file"
                                     :headers {"origin" "http://localhost:8000"
                                               "x-shadow-token" "runtime-only-token"
                                               "sec-fetch-site" "same-site"}
                                     :body body}))]
        (is (= 200 (:status res)))
        (is (= "http://localhost:8000" (get-in res [:headers "Access-Control-Allow-Origin"])))
        (is (= "Origin" (get-in res [:headers "Vary"])))
        (is (nil? (get-in res [:headers "Cross-Origin-Resource-Policy"]))))
      (let [res (web/root (make-req {:method :post
                                     :uri "/api/open-file"
                                     :headers {"origin" "http://127.0.0.1:8000"
                                               "x-shadow-token" "secret-server-token"
                                               "sec-fetch-site" "cross-site"}
                                     :body body}))]
        (is (= 200 (:status res)))
        (is (= "http://127.0.0.1:8000" (get-in res [:headers "Access-Control-Allow-Origin"]))))))

  (testing "api-remote-relay origin and token gating"
    (let [r (relay/start)]
      (try
        ;; privileged token from same origin -> WS upgrade
        (let [res (web/root (make-req {:relay r
                                       :uri "/api/remote-relay"
                                       :query-string "server-token=secret-server-token"
                                       :headers {"origin" "http://localhost:9630"}}))]
          (is (contains? res :shadow.http.server/handler)))

        ;; privileged token from cross-port localhost -> 403
        (let [res (web/root (make-req {:relay r
                                       :uri "/api/remote-relay"
                                       :query-string "server-token=secret-server-token"
                                       :headers {"origin" "http://localhost:8000"}}))]
          (is (= 403 (:status res))))

        ;; runtime token from cross-port localhost -> WS upgrade
        (let [res (web/root (make-req {:relay r
                                       :uri "/api/remote-relay"
                                       :query-string "server-token=runtime-only-token"
                                       :headers {"origin" "http://localhost:8000"}}))]
          (is (contains? res :shadow.http.server/handler)))

        ;; runtime token from evil origin -> 403
        (let [res (web/root (make-req {:relay r
                                       :uri "/api/remote-relay"
                                       :query-string "server-token=runtime-only-token"
                                       :headers {"origin" "https://evil.com"}}))]
          (is (= 403 (:status res))))

        ;; stale token from evil origin -> 403 (no WS upgrade)
        (let [res (web/root (make-req {:relay r
                                       :uri "/api/remote-relay"
                                       :query-string "server-token=old-token"
                                       :headers {"origin" "https://evil.com"}}))]
          (is (= 403 (:status res))))

        ;; stale token from allowed app origin -> WS upgrade (for :access-denied HUD message)
        (let [res (web/root (make-req {:relay r
                                       :uri "/api/remote-relay"
                                       :query-string "server-token=old-token"
                                       :headers {"origin" "http://localhost:8000"}}))]
          (is (contains? res :shadow.http.server/handler)))
        (finally
          (relay/stop r))))))

(deftest http-host-warning-test
  (testing "no warning for loopback bind hosts"
    (doseq [h ["127.0.0.1" "localhost" "::1" "[::1]"]]
      (is (nil? (server/http-host-warning {:host h :port 9630})) h)))

  (testing "warns for non-loopback bind hosts"
    (doseq [h ["0.0.0.0" "192.168.1.10" "::" "devbox"]]
      (let [msg (server/http-host-warning {:host h :port 9630})]
        (is (string? msg) h)
        (is (re-find (re-pattern (str h ":9630")) msg))
        (is (re-find #"eval" msg))
        (is (re-find #"trusted machines" msg))))))

(deftest relay-runtime-only-capability-test
  (let [r (relay/start)
        clj-in (async/chan 16)
        clj-out (async/chan 16)
        worker-in (async/chan 16)
        worker-out (async/chan 16)
        tool-in (async/chan 16)
        tool-out (async/chan 16)
        rt1-in (async/chan 16)
        rt1-out (async/chan 16)
        rt2-in (async/chan 16)
        rt2-out (async/chan 16)]
    (try
      (relay-api/connect r clj-in clj-out {})
      (let [clj-id (:client-id (recv! clj-out))]
        (>!! clj-in {:op :hello :client-info {:type :runtime :lang :clj}})

        (relay-api/connect r worker-in worker-out {})
        (let [worker-id (:client-id (recv! worker-out))]
          (>!! worker-in {:op :hello :client-info {:type :build-worker :shadow.cljs/worker-for :app}})

          (relay-api/connect r tool-in tool-out {})
          (let [_tool-id (:client-id (recv! tool-out))]
            (>!! tool-in {:op :hello :client-info {:type :shadow-cljs-ui}})

            (relay-api/connect r rt1-in rt1-out {:remote true :websocket true :runtime-only true})
            (let [rt1-id (:client-id (recv! rt1-out))]
              (>!! rt1-in {:op :hello
                           :client-info {:type :build-worker
                                         :lang :clj
                                         :shadow.cljs/worker-for :spoofed
                                         :connection-info {:spoofed true}
                                         :since :spoofed}})

              (relay-api/connect r rt2-in rt2-out {:remote true :websocket true :runtime-only true})
              (let [rt2-id (:client-id (recv! rt2-out))]
                (>!! rt2-in {:op :hello :client-info {:type :runtime :lang :cljs}})

                (Thread/sleep 50)

                (testing "runtime-only cannot spoof :hello client-info"
                  (let [info (get-in @(:state-ref r) [:clients rt1-id :client-info])]
                    (is (= :runtime (:type info)))
                    (is (nil? (:lang info)))
                    (is (nil? (:shadow.cljs/worker-for info)))
                    (is (true? (get-in info [:connection-info :runtime-only])))))

                (testing "runtime-only denied :clj-eval and :shadow.cljs/* to CLJ runtime"
                  (>!! rt1-in {:op :clj-eval :to clj-id :call-id 1 :input {:code "(+ 1 1)"}})
                  (is (= {:op :access-denied :call-id 1} (recv! rt1-out)))
                  (is (= ::timeout (recv! clj-out)))

                  (>!! rt1-in {:op :shadow.cljs/build-compile! :to clj-id :call-id 2})
                  (is (= {:op :access-denied :call-id 2} (recv! rt1-out)))
                  (is (= ::timeout (recv! clj-out))))

                (testing "runtime-only denied :cljs-eval to another runtime"
                  (>!! rt1-in {:op :cljs-eval :to rt2-id :call-id 3 :input {:code "(+ 1 1)"}})
                  (is (= {:op :access-denied :call-id 3} (recv! rt1-out)))
                  (is (= ::timeout (recv! rt2-out))))

                (testing "runtime-only denied :to-query"
                  (>!! rt1-in {:op :clj-eval :to-query [:eq :lang :clj] :call-id 4})
                  (is (= {:op :access-denied :call-id 4} (recv! rt1-out)))
                  (is (= ::timeout (recv! clj-out))))

                (testing "runtime-only allowed :eval-result-ref reply to CLJ runtime"
                  (>!! rt1-in {:op :eval-result-ref :to clj-id :call-id 5 :ref-oid "abc"})
                  (let [msg (recv! clj-out)]
                    (is (= :eval-result-ref (:op msg)))
                    (is (= 5 (:call-id msg)))
                    (is (= rt1-id (:from msg)))))

                (testing "runtime-only allowed :cljs-load-sources and :cljs-compile to build worker"
                  (>!! rt1-in {:op :cljs-load-sources :to worker-id :call-id 6 :sources []})
                  (is (= :cljs-load-sources (:op (recv! worker-out))))

                  (>!! rt1-in {:op :cljs-compile :to worker-id :call-id 7 :input {:code "(+ 1 2)"}})
                  (is (= :cljs-compile (:op (recv! worker-out)))))

                (testing "privileged client can still send :clj-eval"
                  (>!! tool-in {:op :clj-eval :to clj-id :call-id 8 :input {:code "(+ 1 2)"}})
                  (let [msg (recv! clj-out)]
                    (is (= :clj-eval (:op msg)))
                    (is (= 8 (:call-id msg))))))))))
      (finally
        (relay/stop r)))))
