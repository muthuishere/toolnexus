;; Opt-in harness styles (toolnexus.harness.freehand / toolnexus.harness.codemode).
;; Hermetic: an injected :http-client plays a scripted OpenAI-shaped LLM and
;; records every request body. The codemode tests need `node` on PATH.
(ns toolnexus.harness-styles-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [koine.json :as json]
            [koine.process :as proc]
            [koine.time :as ktime]
            [toolnexus.agents.compaction :as compaction]
            [toolnexus.client :as client]
            [toolnexus.core :as core]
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

(deftest freehand-legacy-client-exposes-bash-and-history-only
  ;; 3.9: the deprecated stand-alone client is a thin wrapper over the adapter, on an empty toolkit
  (let [[opts bodies] (scripted [(fn [_] (say "hi"))])
        fh (freehand/create-client {:client opts :acknowledge-trusted true})
        r  (freehand/run fh "go")
        req (first (parsed bodies))
        sys (:content (first (:messages req)))]
    (is (= [] (tool/tool-names (:toolkit fh))) "built on an empty toolkit")
    (is (= #{"bash" "history"} (tool-names-in req)))
    (is (str/starts-with? sys "You are a coding agent running inside a minimal framework"))
    (is (str/includes? sys "history drop=[call ids]") "the history tool is offered")
    (is (not (str/includes? sys "{transcript_path}")) "the transcript path is filled in")
    (is (= "done" (:status r)))))

(deftest freehand-warns-once-and-acknowledge-silences
  (reset! @#'freehand/adapter-warned false)
  (let [mk (fn [ack] (freehand/create-client {:client (first (scripted [(fn [_] (say "x"))]))
                                              :acknowledge-trusted ack}))
        [o _] (silently (fn [] (mk false) (mk false)))]
    (is (= 1 (count (re-seq #"trusted mode" o))) "printed exactly once")
    (is (str/includes? o "toolnexus/freehand")))
  (reset! @#'freehand/adapter-warned false)
  (let [[o _] (silently (fn [] (freehand/create-client
                                {:client (first (scripted [(fn [_] (say "x"))]))
                                 :acknowledge-trusted true})))]
    (is (not (str/includes? o "trusted mode")) "acknowledge-trusted silences it")))

(deftest freehand-legacy-prune-shrinks-keeps-prefix-and-never-orphans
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
      (is (= ["[pruned by model: call c1]" "[pruned by model: call c2]"] (mapv :content (take 2 tools))))
      (is (str/starts-with? (:content (last tools)) "ok: ") "last turn untouched"))
    (is (apply = (map #(json/write-str (:tools %)) reqs)) "tools prefix byte-identical")
    (is (apply = (map #(json/write-str (first (:messages %))) reqs)) "system prefix byte-identical")
    (doseq [req reqs
            :let [msgs (:messages req)
                  result-ids (set (map :tool_call_id (filter #(= "tool" (:role %)) msgs)))
                  call-ids (for [m msgs, t (:tool_calls m)] (:id t))]]
      (is (every? result-ids call-ids) "no tool call without its result"))
    (is (= 0 (count (filter #(str/includes? % "[pruned by model") (take 3 @bodies))))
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


;; ---------------------------------------------------------------- SPEC §8E
;; Long autonomous runs: verify-and-retry, resume after a limit stop,
;; turn-atomic history, cache-hit share, stable compaction prefix.

(defn- echo-tool []
  (tool/tool {:name "echo" :description "echo"
              :input-schema {:type "object" :properties {}}
              :execute (fn [_] (tool/success "ok"))}))

(defn- tk [] (core/build {:builtins false :tools [(echo-tool)]}))

(defn- verifier
  "Fails `n` times with 'fix-N', then passes; records every call arg."
  [n seen]
  (fn [arg] (let [k (count (swap! seen conj arg))]
              (if (> k n) {:ok true :output "fine"} {:ok false :output (str "fix-" k)}))))

(deftest verify-retries-then-passes
  (let [[opts bodies] (scripted [(fn [_] (say "a1")) (fn [_] (say "a2")) (fn [_] (say "a3"))])
        seen (atom [])
        c  (client/create-client (assoc opts :verify (verifier 2 seen)))
        r  (client/run c "go" {:toolkit (tk)})
        last-req (last (parsed bodies))]
    (is (= "done" (:status r)))
    (is (= "a3" (:text r)))
    (is (= {:passed true :retries 2 :output "fine"} (:verify r)))
    (is (= [0 1 2] (mapv :turn @seen)))
    (is (= "a1" (:text (first @seen))))
    (is (= ["fix-1" "fix-2"] (->> (:messages last-req) (filter #(= "user" (:role %))) (map :content) rest)))
    (is (false? (:resumable r)))))

(deftest verify-exhausted-and-last-turn-are-incomplete-never-silent-done
  (testing "retries exhausted"
    (let [[opts _] (scripted [(fn [_] (say "x"))])
          c (client/create-client (assoc opts :max-verify-retries 1 :verify (fn [_] {:ok false :output "no"})))
          r (client/run c "go" {:toolkit (tk)})]
      (is (= "incomplete" (:status r)))
      (is (= "verify" (:limit r)))
      (is (= {:passed false :retries 1 :output "no"} (:verify r)))
      (is (true? (:resumable r)))))
  (testing "no turn remains: verify still runs on the last allowed turn"
    (let [[opts _] (scripted [(fn [_] (say "x"))])
          seen (atom [])
          c (client/create-client (assoc opts :max-turns 1 :verify (verifier 5 seen)))
          r (client/run c "go" {:toolkit (tk)})]
      (is (= 1 (count @seen)))
      (is (= ["incomplete" "verify"] [(:status r) (:limit r)]))
      (is (= 0 (get-in r [:verify :retries])))))
  (testing "passing on the last allowed turn is a normal done"
    (let [[opts _] (scripted [(fn [_] (say "x"))])
          c (client/create-client (assoc opts :max-turns 1 :verify (fn [_] {:ok true :output ""})))
          r (client/run c "go" {:toolkit (tk)})]
      (is (= "done" (:status r)))
      (is (true? (get-in r [:verify :passed]))))))

(deftest verify-throw-counts-as-failure-with-error-text
  (let [[opts bodies] (scripted [(fn [_] (say "a")) (fn [_] (say "b"))])
        n (atom 0)
        c (client/create-client (assoc opts :verify (fn [_] (if (= 1 (swap! n inc))
                                                             (throw (ex-info "boom" {}))
                                                             {:ok true :output ""}))))
        r (client/run c "go" {:toolkit (tk)})]
    (is (= "done" (:status r)))
    (is (= 1 (get-in r [:verify :retries])))
    (is (= "boom" (:content (last (:messages (first (rest (parsed bodies))))))))))

(deftest absent-options-leave-run-unchanged
  (let [run! (fn [extra]
               (let [[opts bodies] (scripted [(fn [_] (call "c1" "echo" {})) (fn [_] (say "done"))])
                     r (client/run (client/create-client (merge opts extra)) "go" {:toolkit (tk)})]
                 [r @bodies]))
        [r1 b1] (run! {})
        [r2 b2] (run! {:verify nil})]
    (is (= b1 b2) "request bytes identical")
    (is (= (dissoc r1 :resumable) (dissoc r2 :resumable)))
    (is (not (contains? r1 :verify)))
    (is (not (contains? r1 :conversation-id)))
    (is (false? (:resumable r1)))))

(deftest incomplete-run-persists-and-resumes-by-id
  (let [st (client/in-memory-store)
        n  (atom 0)
        [opts bodies] (scripted [(fn [_] (call (str "c" (swap! n inc)) "echo" {}))
                                 (fn [_] (call (str "c" (swap! n inc)) "echo" {}))
                                 (fn [_] (say "finished"))])
        c  (client/create-client (assoc opts :max-turns 2 :store st))
        r1 (client/ask c "start" {:toolkit (tk) :id "long"})
        saved ((:get st) "long")]
    (is (= ["incomplete" "maxTurns" "long" true] [(:status r1) (:limit r1) (:conversation-id r1) (:resumable r1)]))
    (is (= (:messages r1) saved) "history persisted at the limit stop")
    (let [r2 (client/ask c "continue" {:toolkit (tk) :id "long"})
          req (last (parsed bodies))]
      (is (= "done" (:status r2)))
      (is (= "finished" (:text r2)))
      (is (some #(= "start" (:content %)) (:messages req)) "the stored history was the base")
      (is (false? (:resumable r2))))))

(deftest stored-history-never-holds-a-tool-call-without-its-results
  (let [st (client/in-memory-store)
        [opts _] (scripted [(fn [_] {:role "assistant" :content nil
                                     :tool_calls (mapv (fn [id] {:id id :type "function"
                                                                 :function {:name "echo" :arguments "{}"}})
                                                       ["c1" "c2"])})
                            (fn [_] (say "never"))])
        c  (client/create-client
            (assoc opts :store st
                   :hooks {:before-tool (fn [ev] (when (= "c2" (:id ev)) (throw (ex-info "cancelled" {}))))}))
        out (try (client/ask c "go" {:toolkit (tk) :id "t"}) (catch Throwable e (ex-message e)))
        saved ((:get st) "t")
        call-ids (set (for [m saved c (:tool_calls m)] (:id c)))
        result-ids (set (for [m saved :when (= "tool" (:role m))] (:tool_call_id m)))]
    (is (= "cancelled" out))
    (is (= #{"c1" "c2"} call-ids))
    (is (= call-ids result-ids))))

(defn- usage-client [style usage]
  (let [seen (atom [])
        c (client/create-client
           {:base-url "http://127.0.0.1:1" :style style :model "m" :api-key "YOUR_KEY_HERE" :retries 0
            :on-metric #(swap! seen conj %)
            :http-client (fn [_u _h _b]
                           {:status 200
                            :body (json/write-str
                                   (if (= "anthropic" style)
                                     {:type "message" :role "assistant" :stop_reason "end_turn"
                                      :content [{:type "text" :text "hi"}] :usage usage}
                                     {:choices [{:index 0 :finish_reason "stop"
                                                 :message {:role "assistant" :content "hi"}}]
                                      :usage usage}))})})]
    (client/run c "go" {:toolkit (tk)})
    (first (filter #(= "llm" (:event %)) @seen))))

(deftest llm-metric-carries-cache-hit-share
  (is (= 0.4 (:cache_hit_share (usage-client "openai" {:prompt_tokens 100 :completion_tokens 1 :total_tokens 101
                                                       :prompt_tokens_details {:cached_tokens 40}}))))
  (is (= 0.4 (:cache_hit_share (usage-client "anthropic" {:input_tokens 50 :output_tokens 1
                                                          :cache_read_input_tokens 40
                                                          :cache_creation_input_tokens 10}))))
  (is (= 0.0 (:cache_hit_share (usage-client "openai" {:prompt_tokens 5 :completion_tokens 1 :total_tokens 6}))))
  (is (= 0.0 (:cache_hit_share (usage-client "anthropic" {:input_tokens 5 :output_tokens 1})))))

(deftest compaction-keeps-system-and-tools-prefix-byte-identical
  (let [[opts bodies] (scripted (conj (vec (for [i (range 5)] (fn [_] (call (str "c" i) "echo" {}))))
                                      (fn [_] (say "done"))))
        f (compaction/compactor {:max-tokens 6 :keep-tail 3
                                 :count-tokens count
                                 :summarize (fn [_] "SUMMARY")})
        c (client/create-client (assoc opts :system-prompt "SYS" :hooks {:before-llm f}))
        r (client/run c "go" {:toolkit (tk)})
        reqs (parsed bodies)]
    (is (= "done" (:status r)))
    (is (some #(str/includes? (json/write-str (:messages %)) "SUMMARY") reqs) "compaction really happened")
    (is (apply = (map #(first (:messages %)) reqs)) "system message byte-identical every turn")
    (is (apply = (map #(json/write-str (:tools %)) reqs)) "tools prefix byte-identical every turn")
    (is (= "SYS" (:content (first (:messages (last reqs))))))))
