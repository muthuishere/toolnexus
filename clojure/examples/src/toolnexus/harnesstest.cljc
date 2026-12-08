;; The reusable conformance kit for harness adapters (SPEC 8D.1). Port of
;; golang/harnesstest. An adapter's own test calls run-kit with a factory; it
;; passes only when the three seam properties hold:
;;
;;   1. hooks chain without overwriting the host's (and the host's system prompt survives),
;;   2. cancellation reaches the harness's tools (when the adapter names a blocking tool),
;;   3. close is idempotent.
;;
;;   (harnesstest/run-kit {:new (fn [] (freehand/new-adapter {:acknowledge-trusted true}))
;;                         :cancel-tool "bash" :cancel-args {:command "sleep 30"}})
(ns toolnexus.harnesstest
  (:require [clojure.string :as str]
            [clojure.test :refer [is testing]]
            [koine.process :as proc]
            [koine.time :as ktime]
            [toolnexus.client :as client]
            [toolnexus.tool :as tool]))

(defn- fake-model
  "An in-process model: asks for tool-name once (when non-empty), then answers done.
  Returns [generate system-prompts-atom]."
  [tool-name args]
  (let [n (atom 0) systems (atom [])]
    [(fn [req]
       (when-let [s (first (filter #(= "system" (:role %)) (:messages req)))]
         (swap! systems conj (:content s)))
       (if (and (not (str/blank? tool-name)) (= 1 (swap! n inc)))
         {:tool-calls [{:id "call_1" :name tool-name :arguments (or args {})}]}
         {:content "done"}))
     systems]))

(defn run-kit
  "Run the three properties against an adapter. case: {:new (fn []) -> harness,
  :cancel-tool name of a harness tool that blocks until cancelled (or a long time),
  :cancel-args its arguments}. Uses clojure.test assertions."
  [{new-h :new :keys [cancel-tool cancel-args]}]
  (testing "hooks chain and never overwrite the host"
    (let [h (new-h)
          [gen systems] (fake-model "host_echo" {})
          events (atom [])
          hooks  {:before-llm  (fn [_] (swap! events conj "host.beforeLLM") nil)
                  :before-tool (fn [ev] (swap! events conj (str "host.beforeTool:" (:name ev))) nil)
                  :after-tool  (fn [ev] (swap! events conj (str "host.afterTool:" (:name ev))) nil)}
          c  (client/create-in-process-client {:model "m" :generate gen :system-prompt "HOST-PROMPT"
                                               :hooks hooks :harness h})
          tk (tool/toolkit [(tool/tool {:name "host_echo" :description "echo"
                                        :input-schema {:type "object"}
                                        :execute (fn [_] (tool/success "echoed"))})])
          r  (client/run c "go" {:toolkit tk})]
      (is (= "done" (:status r)))
      (doseq [want ["host.beforeLLM" "host.beforeTool:host_echo" "host.afterTool:host_echo"]]
        (is (some #{want} @events) (str "host hook " want " was dropped; saw " @events)))
      (is (str/includes? (str (first @systems)) "HOST-PROMPT") "the host system prompt was overwritten")
      ((:close h))))
  (testing "cancellation reaches tools"
    (if (str/blank? cancel-tool)
      (is true "adapter declared no blocking tool")
      (let [h (new-h)
            [gen _] (fake-model cancel-tool cancel-args)
            c (client/create-in-process-client {:model "m" :generate gen :harness h})
            token (atom nil)
            t0 (ktime/mono-ms)]
        (proc/run-async! (fn [] (ktime/sleep! 400) (reset! token true)))
        (try (client/run c "go" {:toolkit nil :cancel token}) (catch Throwable _ nil))
        (is (< (- (ktime/mono-ms) t0) 10000) "cancelling the turn did not stop the harness tool")
        ((:close h)))))
  (testing "close is idempotent"
    (let [h (new-h)]
      (dotimes [_ 3] (is (nil? ((:close h))))))))
