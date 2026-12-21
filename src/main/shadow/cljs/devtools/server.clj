(ns shadow.cljs.devtools.server
  (:require
    [clojure.core.async :as async :refer (thread go <!)]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [shadow.jvm-log :as log]
    [shadow.http.router :as http]
    [shadow.runtime.services :as rt]
    [shadow.http.server :as http-server]
    [shadow.build :as sb]
    [shadow.build.classpath :as build-classpath]
    [shadow.fswatch :as fswatch]
    [shadow.cljs :as-alias m]
    [shadow.cljs.devtools.api :as api]
    [shadow.cljs.devtools.server.config-watch :as config-watch]
    [shadow.cljs.devtools.server.fs-watch :as fs-watch]
    [shadow.cljs.devtools.server.supervisor :as super]
    [shadow.cljs.devtools.server.common :as common]
    [shadow.cljs.devtools.config :as config]
    [shadow.cljs.devtools.server.prepl :as prepl]
    [shadow.cljs.devtools.server.ns-explorer :as ns-explorer]
    [shadow.cljs.devtools.server.worker :as worker]
    [shadow.cljs.devtools.server.util :as util]
    [shadow.cljs.devtools.server.socket-repl :as socket-repl]
    [shadow.cljs.devtools.server.runtime :as runtime]
    [shadow.cljs.devtools.server.dev-http :as dev-http]
    [shadow.cljs.devtools.server.reload-classpath :as reload-classpath]
    [shadow.cljs.devtools.server.reload-npm :as reload-npm]
    [shadow.cljs.devtools.server.build-history :as build-history]
    [shadow.cljs.devtools.server.system-bus :as system-bus]
    [shadow.cljs.devtools.server.remote-ext :as remote-ext]
    [shadow.cljs.devtools.server.sync-db :as sync-db]
    [shadow.cljs.devtools.server.web.security :as web-security]
    [shadow.remote.relay.local :as relay]
    [shadow.remote.runtime.clj.local :as clj-runtime]
    [shadow.remote.runtime.obj-support :as obj-support]
    [shadow.remote.runtime.tap-support :as tap-support]
    [shadow.remote.runtime.eval-support :as eval-support]
    [shadow.remote.runtime.explore-support :as explore-support]
    [shadow.cljs.devtools.server.util :as server-util])
  (:import (java.net BindException URI)
           [java.lang.management ManagementFactory]
           [java.util UUID]
           [java.net.http HttpRequest HttpClient HttpClient$Version HttpResponse$BodyHandlers]
           [java.time Duration]
           [java.io IOException]))

(defn wait-for [app-ref]
  (or @app-ref
      (loop [x 0]
        (Thread/sleep 100)
        (or @app-ref
            (if (> x 10)
              ::timeout
              (recur (inc x)))))))

;; delay loading the web namespace since it has a bunch of dependencies
;; that take a bit of time to load but are only relevant when someone
;; actually accesses the webserver. also skips generating AOT classes
;; which we don't really want for pathom+ring stuff anyways
(def require-web-ns
  (delay
    ;; locking so that dynamically loading build targets can't happen while this is still loading
    ;; should prevent a race condition where `shadow-cljs watch browser-test-build` would try
    ;; to use hiccup.page while its still loading
    (locking sb/target-require-lock
      (require 'shadow.cljs.devtools.server.web))))

(defn get-ring-handler [app-ref]
  (let [web-root-var
        (delay
          @require-web-ns
          (find-var 'shadow.cljs.devtools.server.web/root))]

    (fn [ring-map]
      (let [app (wait-for app-ref)]
        (if (= app ::timeout)
          {:status 501
           :body "App not ready!"}
          (-> app
              (assoc :ring-request ring-map)
              (http/prepare)
              (@web-root-var)))))))

(defn get-ring-middleware [config handler]
  (let [middleware-fn-delay
        (delay
          @require-web-ns
          (let [factory (find-var 'shadow.cljs.devtools.server.web/get-ring-middleware)]
            (factory config handler)))]

    (fn [ring-map]
      (@middleware-fn-delay ring-map))))

;; println may fail if the socket already disconnected
;; just discard the print if it fails
(defn discard-println [msg]
  (try
    (println msg)
    (catch Exception ignored)))

(defmacro do-shutdown [& body]
  `(try
     ~@body
     (catch Throwable t#
       (log/warn-ex t# ::shutdown-ex {:form ~(pr-str body)})
       (discard-println ~(str "shutdown failed: " (pr-str body))))))

(defn shutdown-system [{:keys [shutdown-hook http port-files-ref socket-repl cli-repl cli-checker nrepl] :as app}]
  #_(discard-println "shutting down ...")
  (try
    (. (Runtime/getRuntime) (removeShutdownHook shutdown-hook))
    (catch IllegalStateException e
      ;; can't remove the hook while running the hook
      ))

  (do-shutdown
    (doseq [port-file (vals @port-files-ref)]
      (.delete port-file)))

  (when socket-repl
    (do-shutdown (socket-repl/stop socket-repl)))

  (do-shutdown (socket-repl/stop cli-repl))

  (when nrepl
    (let [stop (::stop nrepl)]
      (do-shutdown (stop))))

  (when cli-checker
    ;; CompletableFuture
    (.cancel cli-checker true))

  (do-shutdown (http-server/stop http))

  (do-shutdown (rt/stop-all app))

  #_(discard-println "shutdown complete."))

(defn make-port-files [cache-root ports]
  (io/make-parents (io/file cache-root "foo.txt"))

  (reduce-kv
    (fn [result key port]
      (assert (keyword? key))
      (if-not (pos-int? port)
        result
        (let [port-file
              (doto (io/file cache-root (str (name key) ".port"))
                (.deleteOnExit))]
          (spit port-file (str port))
          (assoc result key port-file))))
    {}
    ports))

(defmethod log/log-msg ::tcp-port-unavailable [_ {:keys [port]}]
  (format "TCP Port %d in use." port))

(defn start-http [config {:keys [port strict] :as http-config} app-ref]
  (let [ring-fn
        (get-ring-handler app-ref)

        ui-root
        (io/file ".shadow-cljs" "ui")

        handlers
        (if-not (.exists ui-root)
          []
          ;; for shadow-cljs UI development everything is compiled into .shadow-cljs/ui by the :ui build
          ;; I want to use those files over the ui-release folder to prevent dev files from leaking
          ;; into shadow-cljs release jars. don't need this when running normally.
          (let [file-handler (http-server/file-handler ui-root)]
            [file-handler]))

        handlers
        (conj handlers
          (http-server/classpath-handler "/shadow/cljs/ui/dist")
          (http-server/classpath-handler "/shadow-cljs/devtools/server/web/resources")
          (http-server/ring-handler ring-fn))]

    (loop [port (or port 9630)]
      (let [srv
            (try
              (http-server/start
                (assoc http-config :port port)
                handlers)
              (catch Exception e
                (cond
                  strict
                  (throw e)

                  (instance? BindException e)
                  (log/warn ::tcp-port-unavailable {:port port})

                  :else
                  (do (log/warn-ex e ::http-startup-ex)
                      (throw e)))))]

        (or srv (recur (inc port)))
        ))))

(declare stop!)

(defmethod log/log-msg ::nrepl-fallback [_ _]
  "Using tools.nrepl 0.2.* server!")

(defn start-system
  [app-ref app-config {:keys [cache-root] :as config}]
  (when @app-ref
    (throw (ex-info "app-ref not nil" {:app-ref app-ref})))

  (let [{:keys [http ssl]}
        config

        pid
        (-> (ManagementFactory/getRuntimeMXBean)
            (.getName)
            (str/split #"@")
            (first)
            (Long/valueOf))

        {:keys [ssl-context] :as http-config}
        (-> {:host "127.0.0.1"}
            (merge http)
            (cond->
              (and ssl (not (false? (:enabled ssl))))
              (assoc :ssl-context
                     (http-server/ssl-context-for-file
                       (:keystore ssl "ssl/keystore.jks")
                       (:password ssl "shadow-cljs")))))

        http
        (start-http config http-config app-ref)

        socket-repl-config
        (:socket-repl config)

        socket-repl
        (when-not (false? socket-repl-config)
          (try
            (socket-repl/start socket-repl-config app-ref)
            (catch Exception e
              (log/warn-ex e ::socket-repl-ex)
              nil
              )))

        cli-repl-config
        {:port 0 ;; random port, not for humans
         :prompt false
         :print false}

        ;; remote entry point for the CLI tool that just sends one command
        ;; and waits for the socket to close, not using the normal socket REPL
        ;; because that prints/prompts for humans
        cli-repl
        (socket-repl/start cli-repl-config app-ref)

        cli-checker
        (when-let [cli-pid (System/getenv "SHADOW_CLI_PID")]
          (try
            ;; 9+ only, fails with ClassNotFoundException otherwise
            (Class/forName "java.lang.ProcessHandle")
            ;; separate namespace so it can still run in jdk1.8
            (let [attach-fn (requiring-resolve 'shadow.cljs.devtools.server.cli-check/attach)]
              (log/debug ::clj-check {:cli-pid cli-pid})
              (attach-fn cli-pid))
            (catch ClassNotFoundException e
              ;; FIXME: should probably still do something ...
              ;; checking a socket failed on some systems
              ;; checking a file failed on some systems
              ;; none of it reproducible, hope ProcessHandle is more reliable
              )))

        disable-nrepl?
        (or (false? (:nrepl config))
            (false? (get-in config [:user-config :nrepl])))

        nrepl
        (when-not disable-nrepl?
          (try
            (let [nrepl-ns
                  'shadow.cljs.devtools.server.nrepl

                  _ (require nrepl-ns)

                  nrepl-start
                  (ns-resolve nrepl-ns 'start)

                  nrepl-stop
                  (ns-resolve nrepl-ns 'stop)

                  server
                  (nrepl-start (:nrepl config))]

              ;; return a generic stop fn
              (assoc server ::stop #(nrepl-stop server)))
            (catch Exception e
              (log/warn-ex e ::nrepl-ex)
              nil)))

        ;; prepl
        ;; FIXME: this integration is kinda dirty
        ;; probably should only start servers when build is actually running?
        app-config
        (if-not (:prepl config)
          app-config
          (let [prepl-svc
                {:depends-on [:relay :supervisor]
                 :start (fn [relay supervisor]
                          (let [svc (prepl/start relay supervisor)]
                            (doseq [[build-id port] (:prepl config)]
                              (prepl/start-server svc build-id (if (map? port) port {:port port})))
                            svc))
                 :stop prepl/stop}]
            (assoc app-config :prepl prepl-svc)))

        port-files-ref
        (atom nil)

        shutdown-hook
        (Thread.
          (fn []
            #_(println "Running shutdown hook.")
            (stop!)))

        app
        (-> {::started (System/currentTimeMillis)
             :server-pid pid
             :config config
             :shutdown-hook shutdown-hook
             :ssl-context ssl-context
             :cli-checker cli-checker
             :http (assoc http
                     :server-token (str (UUID/randomUUID))
                     :runtime-token (str (UUID/randomUUID)))
             :port-files-ref port-files-ref
             :cli-repl cli-repl}
            (cond->
              socket-repl
              (assoc :socket-repl socket-repl)
              nrepl
              (assoc :nrepl nrepl))
            (rt/init app-config)
            (rt/start-all))

        pid-file
        (doto (io/file cache-root "server.pid")
          (.deleteOnExit))]

    (reset! app-ref app)

    ;; do this as the very last setup to maybe fix circleci timing issue?
    (reset! port-files-ref
      (make-port-files cache-root
        (-> {:cli-repl (:port cli-repl)}
            (cond->
              (:ssl http)
              (assoc :https (:port http))
              (not (:ssl http))
              (assoc :http (:port http))
              nrepl
              (assoc :nrepl (:port nrepl))
              socket-repl
              (assoc :socket-repl (:port socket-repl)))
            )))

    (let [token-file (io/file cache-root "server.token")]
      (spit token-file (get-in app [:http :server-token]))
      (.deleteOnExit token-file))

    ;; this will clash with lein writing its own .nrepl-port so it is disabled by default
    (when (and nrepl
               (or (get-in config [:nrepl :write-port-file])
                   (get-in config [:user-config :nrepl :write-port-file])))
      (let [nrepl-port-file (io/file ".nrepl-port")]
        (spit nrepl-port-file (str (:port nrepl)))
        (swap! port-files-ref assoc :nrepl-port nrepl-port-file)
        (.deleteOnExit nrepl-port-file)))

    (. (Runtime/getRuntime) (addShutdownHook shutdown-hook))

    (spit pid-file pid)

    app-ref))

(defn check-for-other-instance! [{:keys [cache-dir] :or {cache-dir ".shadow-cljs"} :as config}]
  (let [port-file (io/file cache-dir "http.port")]
    (when (.exists port-file)
      (let [port
            (Long/parseLong (str/trim (slurp port-file)))

            req
            (-> (HttpRequest/newBuilder)
                (.uri (URI/create (str "http://localhost:" port "/api/project-info")))
                (.GET)
                (.build))

            client
            (-> (HttpClient/newBuilder)
                (.version HttpClient$Version/HTTP_1_1)
                ;; local connect shouldn't take long and don't want to wait too long
                (.connectTimeout (Duration/ofMillis 250))
                (.build))]

        (try
          (let [res (.send client req (HttpResponse$BodyHandlers/ofString))]

            ;; just assume its not a shadow-cljs server for anything else?
            (when (= 200 (.statusCode res))
              (let [other (common/transit-read-in (.body res))
                    this (server-util/project-info)]

                (when (= (:project-home other)
                         (:project-home this))
                  (throw
                    (ex-info
                      (str "shadow-cljs already running in project on http://localhost:" port
                           ". Use or terminate it before starting another one.")
                      other))))))

          (catch IOException e
            ;; fine, no other server running
            ))))))

(defn http-host-warning [{:keys [host port]}]
  (when-not (web-security/loopback-host? host)
    (str "shadow-cljs - WARNING: HTTP server bound to " host ":" port
         " which exposes the UI and WebSocket relay (capable of arbitrary JVM/CLJS code eval)."
         " Make sure this port is only reachable by trusted machines (e.g. via firewall).")))

(defn start!
  ([]
   (let [config (config/load-cljs-edn)]
     (start! config)))
  ([sys-config]
   (if (runtime/get-instance)
     ::already-running
     (do (log/set-level! (or (get-in sys-config [:log :level])
                             (get-in sys-config [:user-config :log :level])
                             :info))

         (check-for-other-instance! sys-config)

         (fswatch/setup sys-config)

         (let [app
               (merge
                 {:dev-http
                  {:depends-on [:system-bus :config :ssl-context :out :sync-db]
                   :start dev-http/start
                   :stop dev-http/stop}

                  :system-bus
                  {:depends-on []
                   :start system-bus/start
                   :stop system-bus/stop}

                  :cljs-watch
                  {:depends-on [:config :classpath :system-bus]
                   :start (fn [config classpath system-bus]
                            (fs-watch/start
                              (:fs-watch config)
                              (->> (build-classpath/get-classpath-entries classpath)
                                   (filter #(.isDirectory %))
                                   (remove build-classpath/is-gitlib-file?)
                                   (into []))
                              ["cljs" "cljc" "clj" "js"]
                              #(system-bus/publish! system-bus ::m/cljs-watch {:updates %})
                              ))
                   :stop fs-watch/stop}

                  :config-watch
                  {:depends-on [:system-bus :sync-db]
                   :start config-watch/start
                   :stop config-watch/stop}

                  :ns-explorer
                  {:depends-on [:config :npm :babel :classpath :build-executor]
                   :start ns-explorer/start
                   :stop ns-explorer/stop}

                  :reload-classpath
                  {:depends-on [:system-bus :classpath]
                   :start reload-classpath/start
                   :stop reload-classpath/stop}

                  :build-history
                  {:depends-on [:system-bus :sync-db]
                   :start build-history/start
                   :stop build-history/stop}

                  :supervisor
                  {:depends-on [:config :system-bus :build-executor :relay :clj-runtime :clj-runtime-obj-support :cache-root :http :classpath :npm :babel :sync-db]
                   :start super/start
                   :stop super/stop}

                  :relay
                  {:depends-on []
                   :start relay/start
                   :stop relay/stop}

                  :clj-runtime
                  {:depends-on [:relay]
                   :start clj-runtime/start
                   :stop clj-runtime/stop}

                  :clj-runtime-obj-support
                  {:depends-on [:clj-runtime]
                   :start obj-support/start
                   :stop obj-support/stop}

                  :clj-runtime-tap-support
                  {:depends-on [:clj-runtime :clj-runtime-obj-support]
                   :start tap-support/start
                   :stop tap-support/stop}

                  :clj-runtime-eval-support
                  {:depends-on [:clj-runtime :clj-runtime-obj-support]
                   :start eval-support/start
                   :stop eval-support/stop}

                  :clj-runtime-explore-support
                  {:depends-on [:clj-runtime :clj-runtime-obj-support]
                   :start explore-support/start
                   :stop explore-support/stop}

                  :clj-runtime-shadow-ext
                  {:depends-on [:clj-runtime :sync-db :supervisor :system-bus]
                   :start remote-ext/start
                   :stop remote-ext/stop}

                  :sync-db
                  {:depends-on []
                   :start sync-db/start
                   :stop sync-db/stop}

                  :out
                  {:depends-on [:config]
                   :start (fn [config]
                            (util/stdout-dump (:verbose config)))
                   :stop async/close!}}
                 (common/get-system-config (assoc sys-config :server-runtime true)))

               app-ref
               (start-system runtime/instance-ref app sys-config)

               {:keys [http ssl-context socket-repl nrepl config] :as app}
               @app-ref

               http-host
               (let [host (:host http)]
                 (if (contains? #{"0.0.0.0" "127.0.0.1"} host)
                   "localhost"
                   host))

               version
               (util/find-version)]

           (log/debug ::start)

           ;; require the web stuff async
           (future @require-web-ns)

           (println (str "shadow-cljs - server version: "
                         version
                         " running at http" (when (:ssl http) "s") "://" http-host ":" (:port http)))
           (when-some [warn-msg (http-host-warning http)]
             (println warn-msg))
           #_(println (str "shadow-cljs - socket REPL running on port " (:port socket-repl)))
           ;; must keep this message since cider looks for it
           (when nrepl
             (println (str "shadow-cljs - nREPL server started on port " (:port nrepl)))
             (println "shadow-cljs - nREPL port has been written to .shadow-cljs/nrepl.port"))

           ::started
           )))))

(defn stop! []
  (when-let [inst @runtime/instance-ref]
    (shutdown-system inst)
    (runtime/reset-instance!)
    ))

(defn reload! []
  (when-let [inst @runtime/instance-ref]
    (let [new-inst
          (-> inst
              (rt/stop-all)
              (rt/start-all))]

      (reset! runtime/instance-ref new-inst)
      ::restarted
      )))

(defn remote-stop! []
  (stop!)
  (shutdown-agents))

(defn wait-for-stop! []
  (loop []
    (when (some? @runtime/instance-ref)
      (Thread/sleep 250)
      (recur))))

(defn -main [& args]
  (start!)
  (wait-for-stop!)
  (shutdown-agents))

(defn wait-for-eof! []
  (loop []
    (let [x (try
              (read *in* false ::eof)
              (catch Exception e
                ::eof))]
      (when (not= x ::eof)
        (recur)))))

(defn watch-builds [config build-configs options]
  (let [{:keys [supervisor] :as app}
        @runtime/instance-ref

        out-chan
        (-> (async/sliding-buffer 100)
            (async/chan))

        verbose
        (or (:verbose options)
            (:verbose config))

        {:keys [supervisor] :as app}
        @runtime/instance-ref]

    (doseq [{:keys [build-id] :as build-config} build-configs]
      (println "shadow-cljs - watching build" build-id)
      (api/watch* build-config (assoc options :sync false)))

    (go (loop []
          (when-some [msg (<! out-chan)]
            (try
              (util/print-worker-out msg verbose)
              (catch Exception e
                (prn [:print-worker-out-error e])))
            (recur)
            )))
    ))

(defn stdin-closed? []
  (let [avail (.available System/in)]
    (if (= -1 avail)
      true
      (do (let [buf (byte-array avail)]
            (.read System/in buf))
          false))))

(defn from-cli [action builds {:keys [verbose] :as options}]
  (let [config
        (config/load-cljs-edn!)

        build-configs
        (->> builds
             (map (fn [build-id]
                    (let [build-config (get-in config [:builds build-id])]
                      (when-not build-config
                        (println (str "No config for build \"" (name build-id) "\" found.")))

                      build-config
                      )))
             (remove nil?)
             (into []))

        already-running?
        (some? @runtime/instance-ref)]

    (if (and (contains? #{:watch :cljs-repl} action)
             (empty? build-configs))
      (println "Build id required.")

      (do (when-not already-running?
            (start!))

          (case action
            :watch
            (let [before (api/active-builds)

                  stop-builds!
                  (fn []
                    (doseq [build builds
                            :when (not (contains? before build))]
                      (api/stop-worker build)))]

              (watch-builds config build-configs options)

              ;; start threads to wait for exit condition
              ;; not doing this in the main thread since reading from a socket blocks and can't be interrupted properly
              ;; FIXME: write proper remote API, doing this on top of the REPL is annoying
              (if socket-repl/*socket*
                (future
                  ;; when remote socket is active read until eof as watch does not expect any other input
                  ;; but should not exit if something is entered accidentally
                  (loop []
                    (let [x (try
                              (read *in* false ::eof)
                              (catch Exception e
                                (log/warn-ex e ::socket-read-ex)
                                ::eof))]
                      (if (not= x ::eof)
                        (recur)
                        (stop-builds!)
                        ))))
                (future
                  ;; wait till stdin is closed
                  ;; stop all builds so the other loop can initiate the shutdown
                  ;; done in separate loop since we cannot reliably do a non-blocking read from a blocking socket
                  ;; sort of hacking that as it is when looking at System/in directly
                  (loop []
                    (when (and (not (stdin-closed?))
                               @runtime/instance-ref)
                      (Thread/sleep 500)
                      (recur)))

                  (when @runtime/instance-ref
                    (stop-builds!))))

              ;; run until either the instance is removed
              ;; or all builds we started are stopped by other means
              (loop []
                (cond
                  (not (some? @runtime/instance-ref))
                  ::stopped

                  (not (some #(api/get-worker (:build-id %)) build-configs))
                  ::stopped

                  :else
                  (do (Thread/sleep 100)
                      (recur))))

              ;; if the builds were stopped by any other means the connected client should exit
              ;; since it is stuck in a blocking read thread above it we need to close the socket
              (when-let [s socket-repl/*socket*]
                (.close s)))

            :clj-repl
            (socket-repl/repl {})

            :cljs-repl
            (let [{:keys [supervisor] :as app}
                  @runtime/instance-ref

                  {:keys [build-id] :as build-config}
                  (first build-configs)]

              (if (false? (get-in build-config [:devtools :enabled]))
                (println (format "Build %s has :devtools {:enabled false}, can't connect to a REPL" build-id))
                (let [worker
                      (super/get-worker supervisor build-id)

                      started-by-us?
                      (nil? worker)

                      worker
                      (-> (or worker
                              (-> (super/start-worker supervisor build-config options)
                                  (worker/compile)))
                          ;; need to sync in case it is still compiling
                          (worker/sync!))]

                  (api/repl build-id)

                  (when started-by-us?
                    (super/stop-worker supervisor build-id)))))

            :node-repl
            (api/node-repl options)

            :browser-repl
            (api/browser-repl options)

            ;; makes this a noop if server is already running
            :server
            (if already-running?
              (println "server already running")
              (wait-for-stop!)))

          (when-not already-running?
            (stop!))))))

(comment
  (start!)

  (stop!))
