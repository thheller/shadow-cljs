(ns shadow.cljs.devtools.server.web.security
  (:require
    [clojure.string :as str])
  (:import
    [java.net URI]))

(defn- parse-port [s]
  (when (and (string? s) (re-matches #"\d+" s))
    (try
      (let [p (Integer/parseInt s)]
        (when (<= 1 p 65535)
          p))
      (catch NumberFormatException _
        nil))))

(defn- split-host-port [host-header]
  (when (and (string? host-header) (seq host-header))
    (let [s (str/trim host-header)]
      (cond
        (or (str/includes? s " ")
            (str/includes? s "@")
            (str/includes? s "/")
            (str/includes? s "\\")
            (str/includes? s "?"))
        nil

        (str/starts-with? s "[")
        (let [end (.indexOf s (int \]))]
          (when (pos? end)
            (let [host (str/lower-case (subs s 0 (inc end)))
                  rest-s (subs s (inc end))]
              (cond
                (empty? rest-s)
                [host nil]

                (str/starts-with? rest-s ":")
                (when-some [p (parse-port (subs rest-s 1))]
                  [host p])

                :else
                nil))))

        :else
        (let [ci (.indexOf s (int \:))]
          (cond
            (neg? ci)
            (when (seq s)
              [(str/lower-case s) nil])

            (= ci (.lastIndexOf s (int \:)))
            (let [host (subs s 0 ci)
                  port (parse-port (subs s (inc ci)))]
              (when (and (seq host) port)
                [(str/lower-case host) port]))

            :else
            nil))))))

(defn extract-host-name [host-header]
  (first (split-host-port host-header)))

(defn- valid-ipv4-octets? [parts]
  (and (= 4 (count parts))
       (every? (fn [p]
                 (and (re-matches #"\d{1,3}" p)
                      (<= 0 (Integer/parseInt p) 255)))
               parts)))

(defn ipv4-literal? [hostname]
  (when (string? hostname)
    (valid-ipv4-octets? (str/split hostname #"\." -1))))

(defn ip-literal? [hostname]
  (when (string? hostname)
    (let [h (str/lower-case hostname)]
      (boolean
        (or (ipv4-literal? h)
            (re-matches #"^\[[0-9a-f:.]+\]$" h))))))

(defn loopback-host? [hostname]
  (when (string? hostname)
    (let [h (str/lower-case hostname)]
      (boolean
        (or (= h "localhost")
            (str/ends-with? h ".localhost")
            (= h "[::1]")
            (= h "::1")
            (and (ipv4-literal? h)
                 (str/starts-with? h "127.")))))))

(defn wildcard-bind? [bind-host]
  (contains? #{"0.0.0.0" "::" "[::]" "*"}
             (when (string? bind-host) (str/lower-case bind-host))))

(defn- allowed-hosts-config [req]
  (get-in req [:config :http :allowed-hosts]))

(defn- allowed-origins-config [req]
  (get-in req [:config :http :allowed-origins]))

(defn- host-matches-entry? [hostname entry]
  (when (string? entry)
    (let [e (str/lower-case (str/trim entry))]
      (or (= e "*")
          (= e hostname)
          (and (str/starts-with? e "*.")
               (str/ends-with? hostname (subs e 1)))
          (and (str/starts-with? e ".")
               (str/ends-with? hostname e))))))

(defn allowed-host? [req]
  (if-some [hostname (extract-host-name (get-in req [:ring-request :headers "host"]))]
    (let [bind-host (some-> (get-in req [:http :host]) str/lower-case)
          allowed-hosts (allowed-hosts-config req)]
      (boolean
        (or (loopback-host? hostname)
            (and (seq bind-host)
                 (= hostname bind-host))
            (and (seq bind-host)
                 (= hostname (str "[" bind-host "]")))
            (and (wildcard-bind? bind-host)
                 (ip-literal? hostname))
            (some #(host-matches-entry? hostname %) allowed-hosts))))
    false))

(defn parse-origin [origin-header]
  (when (and (string? origin-header) (not (str/blank? origin-header)))
    (let [trimmed (str/trim origin-header)]
      (if (= trimmed "null")
        {:null true :raw "null"}
        (try
          (let [uri (URI. trimmed)
                scheme (some-> (.getScheme uri) str/lower-case)
                raw-host (some-> (.getHost uri) str/lower-case)
                raw-port (.getPort uri)]
            (when (and (#{"http" "https"} scheme)
                       (seq raw-host))
              {:scheme scheme
               :host raw-host
               :port (if (neg? raw-port)
                       (if (= scheme "https") 443 80)
                       raw-port)
               :raw trimmed}))
          (catch Exception _
            nil))))))

(defn same-origin-as-host? [req origin-header]
  (when-let [{:keys [null host port]} (parse-origin origin-header)]
    (when-not null
      (when-let [[req-host req-port] (split-host-port (get-in req [:ring-request :headers "host"]))]
        (let [scheme (get-in req [:ring-request :scheme] :http)
              default-port (if (= :https scheme) 443 80)
              effective-port (or req-port default-port)]
          (and (= host req-host)
               (= port effective-port)))))))

(defn allowed-origin-entry? [parsed-origin allowed-origins]
  (boolean
    (when (and parsed-origin (seq allowed-origins))
      (let [{:keys [null host raw]} parsed-origin]
        (some (fn [entry]
                (when (string? entry)
                  (let [e (str/trim entry)
                        el (str/lower-case e)]
                    (or (= el "*")
                        (= e raw)
                        (and null (= el "null"))
                        (and (not null)
                             (= el host))))))
              allowed-origins)))))

(defn allowed-app-origin? [req origin-header]
  (if-let [{:keys [null host] :as parsed} (parse-origin origin-header)]
    (let [allowed-origins (allowed-origins-config req)
          req-host (extract-host-name (get-in req [:ring-request :headers "host"]))]
      (boolean
        (or (allowed-origin-entry? parsed allowed-origins)
            (and (not null)
                 (or (loopback-host? host)
                     (and (seq req-host)
                          (= host req-host)))))))
    false))

(defn allowed-ws-origin? [req privileged?]
  (let [origin (get-in req [:ring-request :headers "origin"])]
    (if (or (nil? origin) (str/blank? origin))
      true
      (if privileged?
        (boolean
          (or (same-origin-as-host? req origin)
              (allowed-origin-entry? (parse-origin origin) (allowed-origins-config req))))
        (allowed-app-origin? req origin)))))

(defn- extract-referer-origin [referer]
  (when (and (string? referer) (not (str/blank? referer)))
    (try
      (let [uri (URI. (str/trim referer))
            scheme (some-> (.getScheme uri) str/lower-case)
            host (some-> (.getHost uri) str/lower-case)
            port (.getPort uri)]
        (when (and (#{"http" "https"} scheme)
                   (seq host))
          (str scheme "://" host (when (pos? port) (str ":" port)))))
      (catch Exception _
        nil))))

(defn- side-effectful-path? [uri]
  (and (string? uri)
       (or (str/starts-with? uri "/repl-js")
           (= uri "/browser-test")
           (str/starts-with? uri "/browser-test/")
           (str/starts-with? uri "/~/")
           (str/starts-with? uri "/api"))))

(defn cross-site-blocked? [req]
  (let [{:keys [headers request-method uri]} (:ring-request req)
        fetch-site (some-> (get headers "sec-fetch-site") str/lower-case)]
    (if (not= fetch-site "cross-site")
      false
      (let [origin (get headers "origin")
            referer-origin (extract-referer-origin (get headers "referer"))
            candidate-origin (if (and (string? origin) (not (str/blank? origin)))
                               origin
                               referer-origin)
            fetch-mode (some-> (get headers "sec-fetch-mode") str/lower-case)
            fetch-dest (some-> (get headers "sec-fetch-dest") str/lower-case)
            safe-navigation? (and (= :get request-method)
                                  (= fetch-mode "navigate")
                                  (= fetch-dest "document")
                                  (not (side-effectful-path? uri)))]
        (cond
          (and candidate-origin (allowed-app-origin? req candidate-origin))
          false

          safe-navigation?
          false

          :else
          true)))))

(defn forbidden [msg]
  {:status 403
   :headers {"content-type" "text/plain; charset=utf-8"}
   :body msg})

(defn- ws-upgrade-response? [res]
  (or (contains? res :shadow.http.server/handler)
      (contains? res :ring.websocket/listener)))

(defn add-security-headers [req res]
  (if (or (nil? res) (ws-upgrade-response? res))
    res
    (let [headers (:headers res)
          has-acao? (contains? headers "Access-Control-Allow-Origin")
          fetch-site (some-> (get-in req [:ring-request :headers "sec-fetch-site"]) str/lower-case)
          cross-site-allowed? (= fetch-site "cross-site")]
      (cond-> (assoc-in res [:headers "X-Frame-Options"] "SAMEORIGIN")
        (and (not has-acao?)
             (not cross-site-allowed?))
        (assoc-in [:headers "Cross-Origin-Resource-Policy"] "same-site")))))
