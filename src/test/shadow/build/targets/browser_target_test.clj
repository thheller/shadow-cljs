(ns shadow.build.targets.browser-target-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer (deftest is)]
    [shadow.build.closure :as closure]
    [shadow.build.targets.browser :as browser]))

(deftest web-worker-imports-hashed-module-names
  (let [state
        {::closure/modules
         [{:module-id :shared
           :output-name "shared.0A18608384A13578DC44FDC090CF8CC5.js"
           :sources []
           :output "var shared = 1;"}
          {:module-id :worker
           :output-name "worker.js"
           :web-worker true
           :depends-on #{:shared}
           :sources []
           :output "console.log(shared);"}]}

        [shared worker]
        (::closure/modules (browser/inject-web-worker-imports-release state {:module-hash-names true}))]

    (is (nil? (:prepend shared)))
    (is (str/starts-with? (:prepend worker) "importScripts(\"shared.0A18608384A13578DC44FDC090CF8CC5.js\");"))
    (is (re-matches #"worker\.[0-9A-F]{32}\.js" (:output-name worker)))))
