(ns shadow.cljs.devtools.server.web.api
  (:require
    [clojure.core.async :as async :refer (go >! <! alt!! >!! <!!)]
    [clojure.set :as set]
    [shadow.http.server :as http-server]
    [shadow.jvm-log :as log]
    [shadow.cljs.devtools.server.web.common :as common]
    [shadow.cljs.devtools.server.web.security :as security]
    [shadow.http.router :as http]
    [shadow.cljs.devtools.server.util :as server-util]
    [shadow.cljs :as-alias m]
    [shadow.core-ext]
    [shadow.remote.relay.api :as relay]
    [shadow.cljs.devtools.server.supervisor :as super]
    [shadow.cljs.devtools.config :as config]))

(defn index-page [req]
  {:status 200
   :body "foo"})

(defn open-file [{:keys [config transit-read transit-str] :as req}]
  (let [req-token
        (or (get-in req [:ring-request :headers "x-shadow-token"])
            (get-in req [:ring-request :query-params "server-token"]))

        server-token
        (get-in req [:http :server-token])

        runtime-token
        (get-in req [:http :runtime-token])

        valid-token?
        (and (string? req-token)
             (seq req-token)
             (or (and (string? server-token) (= req-token server-token))
                 (and (string? runtime-token) (= req-token runtime-token))))]

    (if-not valid-token?
      (security/forbidden "Invalid token")
      (let [data
            (-> req
                (get-in [:ring-request :body])
                (slurp)
                (transit-read))

            open-file-command
            (or (:open-file-command config)
                (get-in config [:user-config :open-file-command]))

            result
            (try
              (if-not open-file-command
                {:exit 1
                 :err "no :open-file-command"}
                (let [launch-args
                      (server-util/make-open-args data open-file-command)

                      result
                      (server-util/launch launch-args {})]

                  (log/debug ::open-file {:launch-args launch-args :result result})
                  result))
              (catch Exception e
                {:type :error
                 :ex-msg (.getMessage e)
                 :ex-data (ex-data e)}))]

        {:status 200
         :headers {"content-type" "application/transit+json; charset=utf-8"}
         :body (transit-str result)}))))

(defn project-info [{:keys [transit-read transit-str] :as req}]
  {:status 200
   :headers {"content-type" "application/transit+json; charset=utf-8"}
   :body (transit-str (server-util/project-info))})

(defn ui-init-data [req]
  {:status 410 ;; gone
   :header {"content-type" "text/plain"}
   :body "Your browser requested old data, please hard refresh the UI!"})

(defn root* [req]
  (http/route req
    (:GET "" index-page)
    (:GET "/project-info" project-info)
    (:GET "/ui-init-data" ui-init-data)
    (:POST "/open-file" open-file)
    common/not-found))

(defn root [{:keys [ring-request] :as req}]
  (let [origin (get-in ring-request [:headers "origin"])
        has-origin? (and (string? origin) (seq origin))]
    (if (and has-origin? (not (security/allowed-app-origin? req origin)))
      (security/forbidden "Forbidden origin")
      (let [cors-headers
            (when has-origin?
              {"Access-Control-Allow-Origin" origin
               "Vary" "Origin"
               "Access-Control-Allow-Methods" "GET, POST, OPTIONS"
               "Access-Control-Allow-Headers"
               (or (get-in ring-request [:headers "access-control-request-headers"])
                   "content-type, x-shadow-token")})
            headers
            (merge {"content-type" "application/transit+json; charset=utf-8"} cors-headers)]
        (if-not (= :options (:request-method ring-request))
          (-> req
              (root*)
              (update :headers #(merge headers %)))
          {:status 200
           :headers headers
           :body ""})))))

(defn api-remote-relay [{:keys [relay transit-read transit-str] :as req}]
  (let [server-token
        (get-in req [:http :server-token])

        runtime-token
        (get-in req [:http :runtime-token])

        req-token
        (get-in req [:ring-request :query-params "server-token"])

        privileged?
        (and (string? server-token)
             (seq server-token)
             (= server-token req-token))

        runtime?
        (and (not privileged?)
             (string? runtime-token)
             (seq runtime-token)
             (= runtime-token req-token))]

    (cond
      (and (not privileged?) (not runtime?))
      (if-not (security/allowed-ws-origin? req false)
        (security/forbidden "Forbidden origin")
        ;; this sucks too, client gets open first then followed by close
        ;; {:ws-reject [4000 "Invalid server-token."]}
        ;; so we just send an access denied message and disconnect
        (let [ws-in (async/chan)
              ws-out (async/chan 1 (map transit-str))]
          (async/>!! ws-out {:op :access-denied})
          (http-server/ws-upgrade ws-in ws-out)))

      (not (security/allowed-ws-origin? req privileged?))
      (security/forbidden "Forbidden origin")

      :else
      ;; relay can be very chatty, try to not drop too many messages
      ;; while also not buffering too much
      (let [ws-in (async/chan 4096 (map transit-read))
            ws-out (async/chan 4096 (map transit-str))
            conn-info (if privileged?
                        {:remote true :websocket true}
                        {:remote true :websocket true :runtime-only true})]
        (http-server/ws-upgrade
          ws-in
          ws-out
          (relay/connect relay ws-in ws-out conn-info))))))