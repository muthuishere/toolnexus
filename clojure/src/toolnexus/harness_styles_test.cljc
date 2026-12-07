;; Opt-in harness styles (toolnexus.harness.freehand / toolnexus.harness.codemode).
;; Hermetic: an injected :http-client plays a scripted OpenAI-shaped LLM and
;; records every request body. The codemode tests need `node` on PATH.
(ns toolnexus.harness-styles-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [koine.json :as json]
            [koine.process :as proc]
            [koine.time :as ktime]
            [toolnexus.client :as client]
            [toolnexus.harness.codemode :as codemode]
            [toolnexus.harness.freehand :as freehand]
            [toolnexus.tool :as tool]))

(defn- say [t] {:role "assistant" :content t})

(defn- call
  ([id name args] {:role "assistant" :content nil
                   :tool_calls [{:id id :type "function"
                                 :function {:name name :arguments (json/write-str args)}}]}))

(defn- scripted
  "Returns [client-opts bodies]; steps are (fn [parsed-request]) -> assistant message."
  [steps]
  (let [bodies (atom [])]
    [{:base-url "http://127.0.0.1:1" :style "openai" :model "m" :api-key "YOUR_KEY_HERE"
      :retries 0 :max-turns 12
      :http-client (fn [_u _h body]
                     (let [b   (if (string? body) (json/read-str body) body)
                           n   (count @bodies)
                           msg ((nth steps (min n (dec (count steps)))) b)]
                       (swap! bodies conj (if (string? body) body (json/write-str body)))
                       {:status 200
                        :body (json/write-str
                               {:choices [{:index 0 :message msg
                                           :finish_reason (if (:tool_calls msg) "tool_calls" "stop")}]
                                :usage {:prompt_tokens 1 :completion_tokens 1 :total_tokens 2}})}))}
     bodies]))

(defn- parsed [bodies] (mapv json/read-str @bodies))

(defn- silently [f]
  (let [err (atom nil)
        o   (with-out-str (binding [*err* *out*] (reset! err (f))))]
    [o @err]))

;; ---------------------------------------------------------------- freehand

(def ^:private big "head -c 3000 /dev/zero | tr '\\0' x")

(defn- tool-names-in [req] (set (map #(get-in % [:function :name]) (:tools req))))

(deftest freehand-exposes-bash-and-history-only
  (let [[opts bodies] (scripted [(fn [_] (say "hi"))])
        fh (freehand/create-client {:client opts :acknowledge-trusted true})
        r  (freehand/run fh "go")
        req (first (parsed bodies))]
    (is (= ["bash" "history"] (tool/tool-names (:toolkit fh))))
    (is (= #{"bash" "history"} (tool-names-in req)))
    (is (= freehand/prompt (:content (first (:messages req)))))
    (is (= "done" (:status r)))))

(deftest freehand-warns-once-and-acknowledge-silences
  (reset! @#'freehand/warned false)
  (let [mk (fn [ack] (freehand/create-client {:client (first (scripted [(fn [_] (say "x"))]))
                                              :acknowledge-trusted ack}))
        [o _] (silently (fn [] (mk false) (mk false)))]
    (is (= 1 (count (re-seq #"trusted mode" o))) "printed exactly once")
    (is (str/includes? o "toolnexus/freehand")))
  (reset! @#'freehand/warned false)
  (let [[o _] (silently (fn [] (freehand/create-client
                                {:client (first (scripted [(fn [_] (say "x"))]))
                                 :acknowledge-trusted true})))]
    (is (= "" o) "acknowledge-trusted silences it")))

(deftest freehand-prune-shrinks-keeps-prefix-and-never-orphans
  (let [[opts bodies] (scripted [(fn [_] (call "c1" "bash" {:command big}))
                                 (fn [_] (call "c2" "bash" {:command big}))
                                 (fn [_] (call "c3" "history" {:prune true}))
                                 (fn [_] (call "c4" "bash" {:command big}))
                                 (fn [_] (say "done"))])
        fh (freehand/create-client {:client opts :acknowledge-trusted true})
        r  (freehand/run fh "work")
        reqs (parsed bodies)
        sizes (mapv count @bodies)]
    (is (= "done" (:status r)))
    (is (= 5 (count reqs)))
    (is (< (nth sizes 3) (nth sizes 2)) "the request after the prune is smaller than the one before")
    (let [after (nth reqs 3)
          tools (filter #(= "tool" (:role %)) (:messages after))]
      (is (= ["[pruned by model]" "[pruned by model]"] (mapv :content (take 2 tools))))
      (is (= "ok: older tool output will be stubbed" (:content (last tools))) "last turn untouched"))
    (is (apply = (map #(json/write-str (:tools %)) reqs)) "tools prefix byte-identical")
    (is (apply = (map #(json/write-str (first (:messages %))) reqs)) "system prefix byte-identical")
    (doseq [req reqs
            :let [msgs (:messages req)
                  result-ids (set (map :tool_call_id (filter #(= "tool" (:role %)) msgs)))
                  call-ids (for [m msgs, t (:tool_calls m)] (:id t))]]
      (is (every? result-ids call-ids) "no tool call without its result"))
    (is (= 0 (count (filter #(str/includes? % "[pruned by model]") (take 3 @bodies))))
        "nothing is pruned before the model asks")))

(deftest default-client-is-unchanged
  (let [[opts bodies] (scripted [(fn [_] (call "c1" "bash" {:command big}))
                                 (fn [_] (call "c2" "history" {:prune true}))
                                 (fn [_] (say "done"))])
        t (fn [n] (tool/tool {:name n :description n :input-schema {:type "object" :properties {}}
                              :execute (fn [_] (tool/success "ok"))}))
        c (client/create-client opts)
        _ (client/run c "x" {:toolkit (tool/toolkit [(t "bash") (t "history")])})]
    (is (not-any? #(str/includes? % "[pruned by model]") @bodies) "core never stubs on its own")
    (is (not (str/includes? (first @bodies) "persistent shell-like")) "core sends no freehand prompt")))

;; ---------------------------------------------------------------- codemode

(defn- add-tool [] (tool/tool {:name "add" :description "add" 
                               :input-schema {:type "object" :properties {:a {:type "number"} :b {:type "number"}}}
                               :execute (fn [{:keys [a b]}] (tool/success (+ a b)))}))

(defn- cm [opts & {:as more}]
  (codemode/create-client (merge {:client opts :tools (tool/toolkit [(add-tool)])
                                  :acknowledge-trusted true} more)))

(defn- exec [cmc nm args] (:output (tool/execute (:toolkit cmc) nm args)))

(deftest codemode-exposes-only-repl-and-poll
  (let [[opts bodies] (scripted [(fn [_] (say "hi"))])
        c (cm opts)
        _ (codemode/run c "go")
        req (first (parsed bodies))]
    (is (= ["Poll" "REPL"] (tool/tool-names (:toolkit c))))
    (is (= #{"REPL" "Poll"} (tool-names-in req)))
    (is (str/ends-with? (:content (first (:messages req))) "Available tools: add"))))

(deftest codemode-warns-once-and-acknowledge-silences
  (reset! @#'codemode/warned false)
  (let [[o _] (silently (fn [] (cm (first (scripted [(fn [_] (say "x"))])) :acknowledge-trusted false)
                          (cm (first (scripted [(fn [_] (say "x"))])) :acknowledge-trusted false)))]
    (is (= 1 (count (re-seq #"trusted mode" o))))
    (is (str/includes? o "toolnexus/codemode")))
  (reset! @#'codemode/warned false)
  (let [[o _] (silently (fn [] (cm (first (scripted [(fn [_] (say "x"))])))))]
    (is (= "" o))))

(deftest codemode-promise-all-fans-out-through-a-full-run
  (let [inflight (atom 0) peak (atom 0)
        slow (tool/tool {:name "slow" :description "slow" :input-schema {:type "object" :properties {}}
                         :execute (fn [_]
                                    (let [n (swap! inflight inc)]
                                      (swap! peak max n)
                                      (loop [i 0] (when (and (< @inflight 2) (< i 250)) (ktime/sleep! 20) (recur (inc i))))
                                      (swap! inflight dec)
                                      (tool/success "z")))})
        js "const xs=await Promise.all([tools.add({a:1,b:2}),tools.add({a:10,b:20}),tools.slow({}),tools.slow({})]);log('sum',xs.join(','))"
        before (atom 0)
        [opts bodies] (scripted [(fn [_] (call "r1" "REPL" {:code js}))
                                 (fn [_] (say "done"))])
        c (codemode/create-client
           {:client (assoc opts :hooks {:before-tool (fn [_] (swap! before inc) nil)})
            :tools (tool/toolkit [(add-tool) slow]) :acknowledge-trusted true})
        r (codemode/run c "go")
        tool-msg (->> (last (parsed bodies)) :messages (filter #(= "tool" (:role %))) first :content)]
    (is (= "done" (:status r)))
    (is (= "sum 3,30,z,z" tool-msg))
    (is (= 2 @peak) "the two slow calls ran concurrently")
    (is (= 1 @before) "inner calls skip hooks: only the outer REPL call is seen")))

(deftest codemode-detach-and-poll
  (let [c (cm (first (scripted [(fn [_] (say "x"))])))
        d (exec c "REPL" {:code "const r=await tools.add({a:2,b:3});log('got',r)" :detach true})
        p (exec c "Poll" {})
        p2 (exec c "Poll" {})]
    (is (= "script 1 detached; call Poll" d))
    (is (= "script 1: got 5" p))
    (is (= "(no pending events)" p2))))

(deftest codemode-throwing-script-reports-error
  (let [c (cm (first (scripted [(fn [_] (say "x"))])))]
    (is (str/includes? (exec c "REPL" {:code "log('before'); throw new Error('boom')"}) "error: boom"))
    (is (str/includes? (exec c "REPL" {:code "log('before'); throw new Error('boom')"}) "before"))))

(defn- alive? [pid] (zero? (long (or (:exit (proc/sh ["kill" "-0" (str pid)])) 1))))

(deftest codemode-hanging-script-times-out-and-child-is-killed
  (let [c (cm (first (scripted [(fn [_] (say "x"))])) :script-timeout-ms 2500)
        t0 (ktime/mono-ms)
        out (exec c "REPL" {:code "log('pid', process.pid); await new Promise(()=>{})"})
        pid (second (re-find #"pid (\d+)" out))]
    (is (str/includes? out "error: script timed out"))
    (is (< (- (ktime/mono-ms) t0) 10000))
    (is (some? pid))
    (is (false? (alive? pid)) "no orphan node process")))

(deftest codemode-missing-runtime-is-a-clear-error
  (let [e (try (cm (first (scripted [(fn [_] (say "x"))])) :node "no-such-node-runtime-xyz") nil
               (catch Throwable e e))]
    (is (some? e))
    (is (str/includes? (ex-message e) "codemode: runtime \"no-such-node-runtime-xyz\" not found"))))
