;; toolnexus.client — the suite. One .cljc, run identically on Clojure (JVM)
;; and on cljgo (S24's arrangement: an ordinary `-test` namespace in the single
;; src/ tree, executed in-process by clojure.test/run-tests with a SYMBOL).
;;
;; The "LLM" is a real koine.server on 127.0.0.1:0 replaying a scripted
;; conversation — OpenAI-shaped or Anthropic-shaped — and it RECORDS every
;; request body, so what the client feeds back is asserted rather than assumed.
;; Hermetic: no API key, no network beyond loopback, no live model.
;;
;; No java.*, no Thread/sleep (koine.time/sleep!), no reader conditionals.
(ns toolnexus.client-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [koine.fs :as fs]
            [koine.process :as proc]
            [koine.http :as http]
            [koine.json :as json]
            [koine.server :as server]
            [toolnexus.test-support :as ts]
            [koine.time :as ktime]
            [toolnexus.builtin :as builtin]
            [toolnexus.client :as client]
            [toolnexus.tool :as tool]))

;; ---------------------------------------------------------------------------
;; the scripted LLM
;; ---------------------------------------------------------------------------
;;
;; A script is a vector of turn specs:
;;   {:calls [{:id "c1" :name "upper" :args {...}} ...]}   -> a tool-calling turn
;;   {:text "final answer"}                                -> a terminal turn
;; Anything past the end of the script answers with text, which ends the loop.

(defn- calls-response [style calls]
  (if (= "anthropic" style)
    {:content (mapv (fn [c] {:type "tool_use" :id (:id c) :name (:name c)
                             :input (or (:args c) {})})
                    calls)
     :usage {:input_tokens 7 :output_tokens 3}}
    {:choices [{:message {:role "assistant" :content nil
                          :tool_calls (mapv (fn [c] {:id (:id c) :type "function"
                                                     :function {:name (:name c)
                                                                :arguments (json/write-str (or (:args c) {}))}})
                                            calls)}}]
     :usage {:prompt_tokens 10 :completion_tokens 5 :total_tokens 15}}))

(defn- text-response [style text]
  (if (= "anthropic" style)
    {:content [{:type "text" :text text}] :usage {:input_tokens 7 :output_tokens 3}}
    {:choices [{:message {:role "assistant" :content text}}]
     :usage {:prompt_tokens 10 :completion_tokens 5 :total_tokens 15}}))

(defn- script-response [style script n]
  (let [spec (get script (dec n))]
    (cond
      ;; a VERBATIM provider payload, for shapes the two helpers above cannot
      ;; build (an Anthropic turn with several text blocks, a usage block whose
      ;; total is not the sum of its parts)
      (:raw spec)        (:raw spec)
      (seq (:calls spec)) (calls-response style (:calls spec))
      :else               (text-response style (or (:text spec) "done")))))

(defn- lower-keys
  "Header CASE is a host detail (the JVM's server lowercases, cljgo's does not
  promise to), so every header assertion normalises first."
  [m]
  (reduce (fn [acc [k v]] (assoc acc (str/lower-case (name k)) v)) {} m))

(defn with-llm
  "Start a scripted LLM, hand `f` a map {:base :requests :paths :headers}, stop
  it after. `:requests` is an atom of the PARSED request bodies, in arrival
  order — the only way to assert on what the client actually fed back;
  `:headers` is the matching atom of REQUEST headers (lowercased), which is what
  makes the auth / api-key path observable at all. `:raw` is the matching atom of
  the UNPARSED body strings — parsing collapses a duplicated key, so only the raw
  bytes can show a field serialised twice."
  [style script f]
  (let [n        (atom 0)
        requests (atom [])
        paths    (atom [])
        headers  (atom [])
        raw      (atom [])
        srv      (ts/serve
                   (fn [req]
                     (swap! raw conj (str (:body req)))
                     (swap! paths conj (:path req))
                     (swap! headers conj (lower-keys (:headers req)))
                     (swap! requests conj (json/read-str (str (:body req))))
                     {:status 200
                      :headers {"content-type" "application/json"}
                      :body (json/write-str (script-response style script (swap! n inc)))})
                   {:port 0})]
    (try
      (f {:base (str "http://127.0.0.1:" (server/port srv))
          :requests requests
          :paths paths
          :headers headers
          :raw raw})
      (finally (server/stop! srv)))))

;; ---------------------------------------------------------------------------
;; the tools
;; ---------------------------------------------------------------------------
;;
;; A suspending tool is MULTI-ARITY on purpose: §1's Context is optional, and in
;; Clojure "optional trailing argument" is arity. toolnexus.tool/execute calls
;; (f args) with no ctx and (f args ctx) with one, so the first execution and
;; the post-waitFor retry land on different arities of the same fn.

(defn- mk [nm f]
  (tool/tool {:name nm :description (str nm " tool") :execute f}))

(def city-schema
  {:type "object" :properties {:city {:type "string"}} :required ["city"]})

(def tools
  [(mk "upper" (fn [args] (tool/success (str/upper-case (str (:text args))))))
   (mk "boom"  (fn [_args] (throw (ex-info "kaboom" {}))))
   ;; read-only: only concurrency-safe calls overlap (SPEC §8 Tool scheduling)
   (assoc (mk "slow"  (fn [_args] (ktime/sleep! 250) (tool/success "slow"))) :hints {:read-only true})
   (assoc (mk "quick" (fn [_args] (tool/success "quick"))) :hints {:read-only true})

   ;; kind:"authorization" — the retry IGNORES answer.data; the world changed
   ;; out of band and the session is simply valid now.
   (mk "login" (fn ([_args] (client/auth-required "https://127.0.0.1/authorize"
                                                  "Log in to continue"))
                 ([_args ctx] (if (get-in ctx [:answer :ok])
                                (tool/success "session valid")
                                (client/auth-required "https://127.0.0.1/authorize"
                                                      "Log in to continue")))))

   ;; kind:"input" — the resolution IS the payload (and carries R2's
   ;; data.schema so a generic host can render/validate it).
   (mk "ask_city" (fn ([_args]
                       (client/suspend
                         (client/make-request "input" "Which city?"
                                              {:data {:schema city-schema}
                                               :expiresAt (ktime/iso-str (+ (ktime/now-ms) 300000))})
                         "Input required: Which city?"))
                    ([_args ctx] (tool/success (json/write-str (get-in ctx [:answer :data]))))))

   ;; suspends AGAIN on the retry — the "never loop forever" path.
   (mk "stubborn" (fn ([_args] (client/suspend (client/make-request "approval" "Approve the impossible")))
                    ([_args _ctx] (client/suspend (client/make-request "approval" "Approve the impossible")))))])

(def toolkit (tool/toolkit tools))

(defn- client-for [style base opts]
  (client/create-client (merge {:base-url base :style style :model "mock-model" :api-key "test-key"} opts)))

(defn- wait-ok [request]
  (client/make-answer (:id request) true
                      (case (:kind request)
                        "input" {:city "Chennai"}
                        nil)))

(defn- wait-declined [request]
  (client/make-answer (:id request) false nil "declined"))

(defn- names-of [rr] (mapv :name (:tool-calls rr)))
(defn- outputs-of [rr] (mapv :output (:tool-calls rr)))
(defn- key-names [m] (vec (sort (map name (keys m)))))

(defn- first-index
  "Index of the first item equal to `x`, or -1. Hand-rolled: `.indexOf` is Java
  interop and this suite must run on cljgo too."
  [coll x]
  (or (first (keep-indexed (fn [i v] (when (= v x) i)) coll)) -1))

;; ---------------------------------------------------------------------------
;; §0.10 — the loop, openai style
;; ---------------------------------------------------------------------------

(deftest openai-multi-turn-loop
  (with-llm "openai"
    [{:calls [{:id "c1" :name "upper" :args {:text "toolnexus"}}]}
     {:calls [{:id "c2" :name "upper" :args {:text "again"}}]}
     {:text "all done"}]
    (fn [{:keys [base requests paths]}]
      (let [rr (client/run (client-for "openai" base {:system-prompt "you are a test"})
                           "go" {:toolkit toolkit})]
        (testing "the loop ran to a text answer"
          (is (= "all done" (:text rr)))
          (is (= "done" (:status rr)))
          (is (= 3 (:turns rr)))
          (is (= 2 (:tool-call-count rr)))
          (is (= ["TOOLNEXUS" "AGAIN"] (outputs-of rr))))
        (testing "usage is summed across turns"
          (is (= {:prompt-tokens 30 :completion-tokens 15 :total-tokens 45} (:usage rr))))
        (testing "the endpoint is {base}/chat/completions"
          (is (= ["/chat/completions" "/chat/completions" "/chat/completions"] @paths)))
        (testing "openai tool results go back as {role:tool, tool_call_id, content}"
          (let [second-req (get @requests 1)
                msgs (:messages second-req)
                last-msg (last msgs)]
            (is (= "tool" (:role last-msg)))
            (is (= "c1" (:tool_call_id last-msg)))
            (is (= "TOOLNEXUS" (:content last-msg)))))
        (testing "system = systemPrompt + \\n\\n + skillsPrompt, as message 0"
          (is (= {:role "system" :content "you are a test"}
                 (first (:messages (first @requests))))))
        (testing "the openai tool schema is {type:function, function:{...}}"
          (let [t (first (:tools (first @requests)))]
            (is (= "function" (:type t)))
            (is (= ["ask_city" "boom" "login" "quick" "slow" "stubborn" "upper"]
                   (mapv (fn [x] (get-in x [:function :name])) (:tools (first @requests)))))
            (is (= {:type "object"} (get-in t [:function :parameters])))
            (is (= "auto" (:tool_choice (first @requests))))))))))

(deftest skills-prompt-joins-with-two-newlines
  (with-llm "openai" [{:text "hi"}]
    (fn [{:keys [base requests]}]
      (let [tk (assoc toolkit :skills-prompt "## Available Skills\n- **a**: b")]
        (client/run (client-for "openai" base {:system-prompt "sys"}) "go" {:toolkit tk})
        (is (= "sys\n\n## Available Skills\n- **a**: b"
               (:content (first (:messages (first @requests))))))))))

;; ---------------------------------------------------------------------------
;; §0.10 — the loop, anthropic style (the wire shape S16 never exercised)
;; ---------------------------------------------------------------------------

(deftest anthropic-multi-turn-loop
  (with-llm "anthropic"
    [{:calls [{:id "u1" :name "upper" :args {:text "toolnexus"}}
              {:id "u2" :name "quick"}]}
     {:text "all done"}]
    (fn [{:keys [base requests paths]}]
      (let [rr (client/run (client-for "anthropic" base {:system-prompt "you are a test"})
                           "go" {:toolkit toolkit})]
        (testing "the anthropic loop reaches the same RunResult shape"
          (is (= "all done" (:text rr)))
          (is (= "done" (:status rr)))
          (is (= 2 (:turns rr)))
          (is (= ["upper" "quick"] (names-of rr)))
          (is (= ["TOOLNEXUS" "quick"] (outputs-of rr))))
        (testing "anthropic usage maps input/output tokens onto prompt/completion"
          (is (= {:prompt-tokens 14 :completion-tokens 6 :total-tokens 20} (:usage rr))))
        (testing "the endpoint is {base}/v1/messages"
          (is (= ["/v1/messages" "/v1/messages"] @paths)))
        (testing "system rides the BODY, not a message, and max_tokens is set"
          (let [req (first @requests)]
            (is (= "you are a test" (:system req)))
            (is (= 4096 (:max_tokens req)))
            (is (= [{:role "user" :content "go"}] (:messages req)))))
        (testing "the anthropic tool schema is {name, description, input_schema}"
          (let [t (first (:tools (first @requests)))]
            (is (= ["description" "input_schema" "name"] (key-names t)))
            (is (= {:type "object"} (:input_schema t)))))
        (testing "results go back as ONE user message of tool_result blocks, in call order"
          (let [msgs (:messages (get @requests 1))
                assistant (get msgs 1)
                results (get msgs 2)]
            (is (= 3 (count msgs)))
            (is (= "assistant" (:role assistant)))
            (is (= "tool_use" (:type (first (:content assistant)))))
            (is (= "user" (:role results)))
            (is (= [{:type "tool_result" :tool_use_id "u1" :content "TOOLNEXUS" :is_error false}
                    {:type "tool_result" :tool_use_id "u2" :content "quick"     :is_error false}]
                   (:content results)))))))))

(deftest anthropic-final-text-joins-every-text-block
  ;; A real Anthropic turn interleaves text blocks around `tool_use`, and every
  ;; fixture in this suite used to carry exactly ONE — so "join all text blocks"
  ;; and "return the first one" were indistinguishable, and a loop that silently
  ;; truncated the model's answer passed clean.
  (with-llm "anthropic"
    [{:raw {:content [{:type "text" :text "part one. "}
                      {:type "text" :text "part two. "}
                      {:type "thinking" :thinking "not text — contributes nothing"}
                      {:type "text" :text "part three."}]
            :usage {:input_tokens 7 :output_tokens 3}}}]
    (fn [{:keys [base]}]
      (let [rr (client/run (client-for "anthropic" base {}) "go" {:toolkit toolkit})]
        (is (= "part one. part two. part three." (:text rr))
            "ALL text blocks, in order, with no separator")
        (is (= "done" (:status rr)))))))

(deftest usage-honours-a-provider-total-that-is-not-the-sum
  ;; OpenAI reasoning models report total_tokens > prompt + completion (reasoning
  ;; / cached tokens). Every usage fixture in this repo used to be internally
  ;; consistent, so `(or (:total_tokens raw) (+ p c))` and a plain `(+ p c)`
  ;; agreed on all of them and dropping the field under-reported billed tokens
  ;; invisibly. Asserted on the unit AND over two summed turns.
  (testing "one payload"
    (is (= {:prompt-tokens 10 :completion-tokens 5 :total-tokens 42}
           (client/add-usage client/zero-usage {:style "openai"}
                             {:prompt_tokens 10 :completion_tokens 5 :total_tokens 42}))))
  (testing "summed across turns, each keeping its own stated total"
    (is (= {:prompt-tokens 20 :completion-tokens 10 :total-tokens 84}
           (-> client/zero-usage
               (client/add-usage {:style "openai"}
                                 {:prompt_tokens 10 :completion_tokens 5 :total_tokens 42})
               (client/add-usage {:style "openai"}
                                 {:prompt_tokens 10 :completion_tokens 5 :total_tokens 42})))))
  (testing "absent total_tokens still falls back to prompt+completion"
    (is (= {:prompt-tokens 10 :completion-tokens 5 :total-tokens 15}
           (client/add-usage client/zero-usage {:style "openai"}
                             {:prompt_tokens 10 :completion_tokens 5}))))
  (testing "and it reaches the RunResult through the loop"
    (with-llm "openai"
      [{:raw {:choices [{:message {:role "assistant" :content "done"}}]
              :usage {:prompt_tokens 10 :completion_tokens 5 :total_tokens 42}}}]
      (fn [{:keys [base]}]
        (is (= {:prompt-tokens 10 :completion-tokens 5 :total-tokens 42}
               (:usage (client/run (client-for "openai" base {}) "go" {:toolkit toolkit}))))))))

(deftest anthropic-base-url-already-versioned
  (with-llm "anthropic" [{:text "hi"}]
    (fn [{:keys [base paths]}]
      (client/run (client-for "anthropic" (str base "/v1") {}) "go" {:toolkit toolkit})
      (is (= ["/v1/messages"] @paths) "a /v1 suffix is not doubled"))))

;; ---------------------------------------------------------------------------
;; request headers — the auth path
;; ---------------------------------------------------------------------------
;;
;; Nothing used to assert `(:headers req)` at all, so `request-headers` could
;; return `{}` — no authorization, no x-api-key, no anthropic-version, `:headers`
;; silently dropped — and the whole suite stayed green. A client that sends the
;; Anthropic key in the OpenAI header is exactly the regression a provider-style
;; switch produces, and it would have shipped.
;;
;; Values here are obvious fakes passed as `:api-key`, never a real credential
;; and never read from the environment: the env fallback chain cannot be tested
;; portably (no host-neutral way to SET a variable in-process), so `:api-key` is
;; asserted to WIN, which is the half that is testable.

(deftest openai-sends-a-bearer-authorization-header
  (with-llm "openai" [{:text "hi"}]
    (fn [{:keys [base headers]}]
      (client/run (client-for "openai" base {:api-key "FAKE_NOT_A_SECRET"}) "go"
                  {:toolkit toolkit})
      (let [h (first @headers)]
        (is (= "Bearer FAKE_NOT_A_SECRET" (get h "authorization")))
        (is (nil? (get h "x-api-key")) "the anthropic header must not appear on this style")
        (is (nil? (get h "anthropic-version")))
        (is (= "application/json" (get h "content-type")))))))

(deftest anthropic-sends-x-api-key-and-the-pinned-version
  (with-llm "anthropic" [{:text "hi"}]
    (fn [{:keys [base headers]}]
      (client/run (client-for "anthropic" base {:api-key "FAKE_NOT_A_SECRET"}) "go"
                  {:toolkit toolkit})
      (let [h (first @headers)]
        (is (= "FAKE_NOT_A_SECRET" (get h "x-api-key"))
            "anthropic takes the raw key in x-api-key, NOT a Bearer authorization")
        (is (= "2023-06-01" (get h "anthropic-version"))
            "the version header is a pinned constant; anthropic rejects a request without it")
        (is (nil? (get h "authorization")) "the openai header must not appear on this style")))))

(deftest client-headers-are-merged-and-can-override
  (with-llm "openai" [{:text "hi"}]
    (fn [{:keys [base headers]}]
      (client/run (client-for "openai" base {:api-key "FAKE_NOT_A_SECRET"
                                             :headers {"x-tenant" "acme"
                                                       "authorization" "Bearer OVERRIDDEN"}})
                  "go" {:toolkit toolkit})
      (let [h (first @headers)]
        (is (= "acme" (get h "x-tenant")) ":headers must reach the wire")
        (is (= "Bearer OVERRIDDEN" (get h "authorization"))
            ":headers is merged LAST, so a host can replace the auth scheme entirely")))))

(deftest an-explicit-api-key-beats-the-environment
  ;; resolve-key's first branch. The env fallback itself (OPENAI_API_KEY /
  ;; ANTHROPIC_API_KEY / OPENROUTER_API_KEY) is NOT covered — see the note above.
  (with-llm "openai" [{:text "hi"}]
    (fn [{:keys [base headers]}]
      (client/run (client-for "openai" base {:api-key "FAKE_EXPLICIT"}) "go" {:toolkit toolkit})
      (is (= "Bearer FAKE_EXPLICIT" (get (first @headers) "authorization"))))))

;; ---------------------------------------------------------------------------
;; §8 — parallel tool calls, results in CALL ORDER
;; ---------------------------------------------------------------------------

(deftest parallel-tool-calls-keep-call-order
  (with-llm "openai"
    [{:calls [{:id "s1" :name "slow"}
              {:id "q1" :name "quick"}
              {:id "s2" :name "slow"}]}
     {:text "ok"}]
    (fn [{:keys [base requests]}]
      (let [t0 (ktime/mono-ms)
            rr (client/run (client-for "openai" base {}) "go" {:toolkit toolkit})
            elapsed (ktime/elapsed-ms t0)]
        (testing "results are in CALL order, not completion order"
          (is (= ["slow" "quick" "slow"] (names-of rr)))
          (is (= ["slow" "quick" "slow"] (outputs-of rr)))
          (is (= ["s1" "q1" "s2"]
                 (mapv :tool_call_id (filter #(= "tool" (:role %))
                                             (:messages (get @requests 1)))))))
        (testing "and they really ran in parallel (2x250ms sequential would exceed this)"
          (is (< elapsed 450) (str "elapsed " elapsed "ms")))))))

;; ---------------------------------------------------------------------------
;; §0.8 — a throwing tool is an error VALUE, not a crash
;; ---------------------------------------------------------------------------

(deftest throwing-tool-becomes-an-error-result
  (with-llm "openai"
    [{:calls [{:id "b1" :name "boom"} {:id "u1" :name "upper" :args {:text "x"}}]}
     {:text "recovered"}]
    (fn [{:keys [base]}]
      (let [rr (client/run (client-for "openai" base {}) "go" {:toolkit toolkit})]
        (is (= "recovered" (:text rr)))
        (is (= "done" (:status rr)))
        (is (= [true false] (mapv :isError (:tool-calls rr))))
        (is (= "kaboom" (:output (first (:tool-calls rr)))))
        (is (= "X" (:output (second (:tool-calls rr)))))))))

;; ---------------------------------------------------------------------------
;; §0.10 — maxTurns
;; ---------------------------------------------------------------------------

(deftest max-turns-stops-the-loop-loudly
  (with-llm "openai"
    (vec (repeat 10 {:calls [{:id "u" :name "upper" :args {:text "a"}}]}))
    (fn [{:keys [base]}]
      (let [rr (client/run (client-for "openai" base {:max-turns 3}) "go" {:toolkit toolkit})]
        (is (= 3 (:turns rr)))
        (is (= 3 (:tool-call-count rr)))
        (is (= "incomplete" (:status rr)))
        (is (= "maxTurns" (:limit rr)))))))

(deftest max-turns-defaults-to-ten
  (is (= 10 (:max-turns (client/create-client {:base-url "http://x" :model "m"})))))

;; ---------------------------------------------------------------------------
;; §10 — the three waitFor paths
;; ---------------------------------------------------------------------------

(deftest suspension-resolves-and-re-executes-once
  (with-llm "openai"
    [{:calls [{:id "l1" :name "login"} {:id "a1" :name "ask_city"}]}
     {:text "resumed"}]
    (fn [{:keys [base]}]
      (let [events (atom [])
            rr (client/run (client-for "openai" base {:wait-for wait-ok}) "go"
                           {:toolkit toolkit :on-event #(swap! events conj %)})]
        (testing "ok => re-execute the same tool once with Context.answer"
          (is (= "done" (:status rr)))
          (is (nil? (:pending rr)))
          (is (= "resumed" (:text rr)))
          (is (= ["session valid" "{\"city\":\"Chennai\"}"] (outputs-of rr)))
          (is (= [false false] (mapv :isError (:tool-calls rr)))))
        (testing "a `pending` event is emitted for each suspension, before waitFor"
          (let [pendings (filterv #(= "pending" (:type %)) @events)]
            (is (= 2 (count pendings)))
            (is (= ["authorization" "input"] (mapv #(get-in % [:request :kind]) pendings)))
            ;; the pending event precedes that call's tool_result event
            (is (< (first-index (mapv :type @events) "pending")
                   (first-index (mapv :type @events) "tool_result")))))))))

(deftest suspension-declined-feeds-back-an-error
  (with-llm "openai"
    [{:calls [{:id "l1" :name "login"}]} {:text "moved on"}]
    (fn [{:keys [base]}]
      (let [rr (client/run (client-for "openai" base {:wait-for wait-declined}) "go"
                           {:toolkit toolkit})]
        (is (= "done" (:status rr)))
        (is (= "moved on" (:text rr)))
        (is (= ["declined/expired: Log in to continue"] (outputs-of rr)))
        (is (= [true] (mapv :isError (:tool-calls rr))))))))

(deftest double-suspension-never-loops
  (with-llm "openai"
    [{:calls [{:id "s1" :name "stubborn"}]} {:text "gave up"}]
    (fn [{:keys [base]}]
      (let [rr (client/run (client-for "openai" base {:wait-for wait-ok}) "go"
                           {:toolkit toolkit})]
        (is (= "done" (:status rr)))
        (is (= ["unresolved: Approve the impossible"] (outputs-of rr)))
        (is (= [true] (mapv :isError (:tool-calls rr))))))))

;; ---------------------------------------------------------------------------
;; §10 rule 2 — no waitFor: the run RETURNS, it does not hang
;; ---------------------------------------------------------------------------

(deftest pending-without-wait-for-returns-rather-than-blocking
  (with-llm "openai"
    [{:calls [{:id "l1" :name "login"}]} {:text "never reached"}]
    (fn [{:keys [base requests]}]
      (let [t0 (ktime/mono-ms)
            rr (client/run (client-for "openai" base {}) "go" {:toolkit toolkit})
            elapsed (ktime/elapsed-ms t0)]
        (testing "status pending, carrying the Request"
          (is (= "pending" (:status rr)))
          (is (= "authorization" (get-in rr [:pending :kind])))
          (is (= "Log in to continue" (get-in rr [:pending :prompt])))
          (is (= "Log in to continue" (:text rr)) "text is the unanswered prompt"))
        (testing "it returned instead of blocking"
          ;; if run had hung, this assertion would never be reached at all;
          ;; the bound makes an accidental long block visible too.
          (is (< elapsed 5000)))
        (testing "the halted tool's placeholder is in the transcript"
          (let [msgs (:messages rr)]
            (is (= ["user" "assistant" "tool"] (mapv :role msgs)))
            (is (= "Log in to continue" (:content (last msgs))))))
        (testing "the loop stopped: only ONE LLM round trip happened"
          (is (= 1 (count @requests)))
          (is (= 1 (:turns rr))))))))

(deftest concurrent-suspensions-halt-on-the-first-in-call-order
  (with-llm "openai"
    [{:calls [{:id "s1" :name "stubborn"}
              {:id "l1" :name "login"}
              {:id "a1" :name "ask_city"}]}
     {:text "never reached"}]
    (fn [{:keys [base]}]
      (let [rr (client/run (client-for "openai" base {}) "go" {:toolkit toolkit})]
        (is (= "pending" (:status rr)))
        (is (= "approval" (get-in rr [:pending :kind])) "first in tool-call order wins")
        (is (= 1 (:tool-call-count rr)) "later suspensions' placeholders never enter")
        (is (= ["user" "assistant" "tool"] (mapv :role (:messages rr))))))))

(deftest anthropic-suspension-halts-the-same-way
  (with-llm "anthropic"
    [{:calls [{:id "l1" :name "login"}]} {:text "never reached"}]
    (fn [{:keys [base]}]
      (let [rr (client/run (client-for "anthropic" base {}) "go" {:toolkit toolkit})]
        (is (= "pending" (:status rr)))
        (is (= "Log in to continue" (get-in rr [:pending :prompt])))
        (is (= ["user" "assistant" "user"] (mapv :role (:messages rr))))
        (is (= [{:type "tool_result" :tool_use_id "l1"
                 :content "Log in to continue" :is_error true}]
               (:content (last (:messages rr)))))))))

;; ---------------------------------------------------------------------------
;; §10 — the exact Request / Answer key sets (byte-identical across ports)
;; ---------------------------------------------------------------------------

(deftest request-and-answer-key-sets-are-pinned
  (testing "Request = {id,kind,prompt,url?,data?,expiresAt?}; absent optionals are OMITTED"
    (is (= ["id" "kind" "prompt"] (key-names (client/make-request "approval" "p"))))
    (is (= ["id" "kind" "prompt" "url"]
           (key-names (client/make-request "authorization" "p" {:url "https://x"}))))
    (is (= ["data" "expiresAt" "id" "kind" "prompt" "url"]
           (key-names (client/make-request "input" "p" {:url "u" :data {:a 1}
                                                        :expiresAt "2026-01-01T00:00:00Z"})))))
  (testing "the camelCase wire key survives serialization verbatim (§10, S23 finding 3)"
    (is (str/includes? (json/write-str (client/make-request "input" "p" {:expiresAt "2026-01-01T00:00:00Z"}))
                       "\"expiresAt\":"))
    (is (str/includes? (json/write-str (client/suspend (client/make-request "input" "p")))
                       "\"isError\":true")))
  (testing "Answer = {id,ok,data?,reason?}; ok is a JSON boolean"
    (is (= ["id" "ok"] (key-names (client/make-answer "x" true))))
    (is (= ["data" "id" "ok"] (key-names (client/make-answer "x" true {:city "Chennai"}))))
    (is (= ["id" "ok" "reason"] (key-names (client/make-answer "x" false nil "declined"))))
    (is (str/includes? (json/write-str (client/make-answer "x" true)) "\"ok\":true")))
  (testing "R1 — reason is populated ONLY when ok == false"
    (is (not (contains? (client/make-answer "x" true nil "declined") :reason))))
  (testing "R2 — data.schema rides under `data`, leaving the Request shape unchanged"
    (let [req (client/pending-of ((:execute (get (:tools toolkit) "ask_city")) {}))]
      (is (= ["data" "expiresAt" "id" "kind" "prompt"] (key-names req)))
      (is (= ["properties" "required" "type"] (key-names (get-in req [:data :schema]))))))
  (testing "ids are unique per suspension"
    (is (not= (client/new-request-id) (client/new-request-id))))
  (testing "a suspension IS a ToolResult carrying metadata.pending"
    (let [r (client/auth-required "https://x" "Log in")]
      (is (= true (:isError r)))
      (is (= "Login required: https://x" (:output r)))
      (is (= "authorization" (:kind (client/pending-of r))))
      (is (nil? (client/pending-of (tool/success "plain")))))))

;; ---------------------------------------------------------------------------
;; §4A + §10 — a REAL suspending builtin, end to end through the loop
;; ---------------------------------------------------------------------------
;;
;; Not a fixture tool: `toolnexus.builtin`'s `question` is the canonical
;; kind:"question" producer, written by another namespace against the same
;; §1 Context contract. If the client's arity convention or its pending
;; detection drifted from it, this is where it shows.

(deftest builtin-question-suspends-and-resumes-through-the-client
  (with-llm "openai"
    [{:calls [{:id "q1" :name "question"
               :args {:questions [{:question "Ship it?" :header "release"
                                   :options ["yes" "no"]}]}}]}
     {:text "shipped"}]
    (fn [{:keys [base]}]
      (let [tk   (tool/toolkit builtin/builtin-tools)
            seen (atom nil)
            wf   (fn [req]
                   (reset! seen req)
                   (client/make-answer (:id req) true {:answers ["yes"]}))
            rr   (client/run (client-for "openai" base {:wait-for wf}) "go" {:toolkit tk})]
        (testing "the client saw the builtin's Request"
          (is (= "question" (:kind @seen)))
          (is (= "Ship it? (options: yes, no)" (:prompt @seen)))
          (is (= [{:question "Ship it?" :header "release" :options ["yes" "no"]}]
                 (get-in @seen [:data :questions]))))
        (testing "and the resolution IS the answer, verbatim"
          (is (= "done" (:status rr)))
          (is (= "shipped" (:text rr)))
          (is (= ["{\"answers\":[\"yes\"]}"] (outputs-of rr))))))))

;; ---------------------------------------------------------------------------
;; client-request-shaping — :request-params and :body-transform
;; ---------------------------------------------------------------------------
;;
;; Written TEST-FIRST, and the expected values come from the capability spec
;; (openspec/specs/client-request-shaping), never from this port's own output.
;; The ordering contract there is:
;;
;;   base body -> RequestParams merge -> BodyTransform -> marshal -> wire
;;
;; with RequestParams WINNING on collision, and `messages`/`tools`/`stream`
;; stripped because message rewriting belongs to BodyTransform.
;;
;; These assert on the REQUEST BODY the fake LLM actually received, not on a
;; return value, because "what went on the wire" is the only thing the spec
;; constrains and the only thing another port could disagree about.

(deftest request-params-appear-at-the-top-level
  (with-llm "openai" [{:text "done"}]
    (fn [{:keys [base requests]}]
      (let [c (client/create-client {:base-url base :model "m" :api-key "k"
                                     :request-params {:temperature 0.2
                                                      :provider_extra "x"}})]
        (client/run c "hi" {:toolkit (tool/toolkit tools)})
        (let [body (first @requests)]
          (is (= 0.2 (:temperature body)))
          (is (= "x" (:provider_extra body))))))))

(deftest request-params-win-on-collision
  ;; §client-request-shaping: "RequestParams wins on collision" — the anthropic
  ;; style sets max_tokens 4096 itself, so this is the case the spec names.
  (with-llm "anthropic" [{:text "done"}]
    (fn [{:keys [base requests]}]
      (let [c (client/create-client {:base-url base :model "m" :api-key "k"
                                     :style "anthropic"
                                     :request-params {:max_tokens 99}})]
        (client/run c "hi" {:toolkit (tool/toolkit tools)})
        (is (= 99 (:max_tokens (first @requests)))
            "the client's own default 4096 must lose to request-params")))))

(deftest request-params-cannot-set-forbidden-keys
  (with-llm "openai" [{:text "done"}]
    (fn [{:keys [base requests]}]
      (let [c (client/create-client {:base-url base :model "m" :api-key "k"
                                     :request-params {:messages [{:role "user" :content "hijacked"}]
                                                      :tools []
                                                      :stream true}})]
        (client/run c "hi" {:toolkit (tool/toolkit tools)})
        (let [body (first @requests)]
          (is (= "hi" (:content (last (:messages body))))
              "messages must come from the loop, never from request-params")
          (is (nil? (:stream body)))
          (is (seq (:tools body)) "the toolkit's tools must survive"))))))

(deftest body-transform-runs-last-and-its-output-is-sent
  (with-llm "openai" [{:text "done"}]
    (fn [{:keys [base requests]}]
      (let [c (client/create-client
               {:base-url base :model "m" :api-key "k"
                :request-params {:temperature 0.2}
                ;; it must observe the POST-MERGE body and its output is final
                :body-transform (fn [b]
                                  (is (= 0.2 (:temperature b))
                                      "body-transform must see the merged body")
                                  (-> b (dissoc :temperature) (assoc :added "yes")))})]
        (client/run c "hi" {:toolkit (tool/toolkit tools)})
        (let [body (first @requests)]
          (is (nil? (:temperature body)) "a key dropped by body-transform must not be sent")
          (is (= "yes" (:added body))))))))

(deftest neither-option-leaves-the-body-untouched
  ;; The spec's own guarantee: absent => byte-identical to today. Asserted by
  ;; comparing two runs rather than against a snapshot of our own output.
  (let [capture (fn [opts]
                  (let [out (atom nil)]
                    (with-llm "openai" [{:text "done"}]
                      (fn [{:keys [base requests]}]
                        (client/run (client/create-client
                                     (merge {:base-url base :model "m" :api-key "k"} opts))
                                    "hi" {:toolkit (tool/toolkit tools)})
                        (reset! out (json/write-str (first @requests)))))
                    @out))]
    (is (= (capture {})
           (capture {:request-params nil :body-transform nil}))
        "explicitly-nil options must be indistinguishable from absent ones")))

;; ---------------------------------------------------------------------------
;; resilience-policy + injectable transport
;; ---------------------------------------------------------------------------
;;
;; Expected behaviour is taken from openspec/specs/resilience-policy and
;; client-request-shaping, NOT from this port. Two things the specs pin that are
;; easy to get wrong:
;;
;;   * `:on-error` classifies into retry | fail ONLY. The archived spec is
;;     explicit that this capability does NOT add a failure-originated suspend
;;     tier — §10 suspension stays a user-action pause.
;;   * A `retry` verdict is still bounded by the `:retries` budget. A classifier
;;     that could loop unbounded would be a denial-of-service on your own bill.

(defn- flaky-llm
  "A fake LLM that answers with `statuses` in order, then 200 forever.
  Returns {:base :hits}; :hits counts requests actually received."
  [statuses f]
  (let [hits (atom 0)
        srv  (ts/serve
              (fn [_req]
                (let [n (swap! hits inc)
                      s (get statuses (dec n))]
                  (if s
                    {:status s :headers {"content-type" "application/json"} :body "{\"error\":\"nope\"}"}
                    {:status 200 :headers {"content-type" "application/json"}
                     :body (json/write-str (text-response "openai" "done"))})))
              {:port 0})]
    (try (f {:base (str "http://127.0.0.1:" (server/port srv)) :hits hits})
         (finally (server/stop! srv)))))

(deftest retries-a-retryable-status-then-succeeds
  (flaky-llm [429 429]
    (fn [{:keys [base hits]}]
      (let [c (client/create-client {:base-url base :model "m" :api-key "k"
                                     :retries 3 :retry-base-ms 1})
            r (client/run c "hi" {:toolkit (tool/toolkit tools)})]
        (is (= "done" (:text r)))
        (is (= 3 @hits) "two 429s consumed two retries, the third call succeeded")))))

(deftest retries-zero-means-exactly-one-attempt
  ;; ADR-0029 — :retries must be able to mean "zero retries" (exactly one
  ;; attempt), and an explicit 0 must be honored even though 0 is truthy in
  ;; Clojure's `or` — this is the failure mode the bug fix pins.
  (flaky-llm [429 429 429]
    (fn [{:keys [base hits]}]
      (let [c (client/create-client {:base-url base :model "m" :api-key "k"
                                     :retries 0 :retry-base-ms 1})]
        (is (thrown? Throwable (client/run c "hi" {:toolkit (tool/toolkit tools)})))
        (is (= 1 @hits) "an explicit :retries 0 spends no retry budget — one attempt, full stop")))))

(deftest retries-unset-defaults-to-two-matching-every-other-port
  ;; The Clojure port's own default was silently 0 (never normalized in
  ;; create-client) while all six other ports default to 2 — a real 7-port
  ;; parity bug. Unset :retries must mean 2 retries, i.e. 3 total attempts.
  (flaky-llm [429 429]
    (fn [{:keys [base hits]}]
      (let [c (client/create-client {:base-url base :model "m" :api-key "k"
                                     :retry-base-ms 1})
            r (client/run c "hi" {:toolkit (tool/toolkit tools)})]
        (is (= "done" (:text r)))
        (is (= 3 @hits) "unset :retries must still allow 3 total attempts (1 + 2 retries)"))))
  ;; And the boundary the other way: a persistently-failing backend must be
  ;; called EXACTLY 3 times when :retries is unset — not fewer (the old,
  ;; wrong 0-retries default) and not more.
  (flaky-llm [429 429 429 429 429]
    (fn [{:keys [base hits]}]
      (let [c (client/create-client {:base-url base :model "m" :api-key "k"
                                     :retry-base-ms 1})]
        (is (thrown? Throwable (client/run c "hi" {:toolkit (tool/toolkit tools)})))
        (is (= 3 @hits) "unset :retries against a persistently failing backend must be exactly 3 total attempts")))))

(deftest a-non-retryable-status-fails-immediately
  (flaky-llm [400]
    (fn [{:keys [base hits]}]
      (let [c (client/create-client {:base-url base :model "m" :api-key "k"
                                     :retries 3 :retry-base-ms 1})]
        (is (thrown? Throwable (client/run c "hi" {:toolkit (tool/toolkit tools)})))
        (is (= 1 @hits) "400 is terminal — no retry budget may be spent")))))

(deftest on-error-can-force-fail-on-a-retryable-status
  (flaky-llm [429 429 429]
    (fn [{:keys [base hits]}]
      (let [c (client/create-client {:base-url base :model "m" :api-key "k"
                                     :retries 5 :retry-base-ms 1
                                     :on-error (fn [_info] :fail)})]
        (is (thrown? Throwable (client/run c "hi" {:toolkit (tool/toolkit tools)})))
        (is (= 1 @hits) "a forced fail must not consume the remaining budget")))))

(deftest on-error-can-force-retry-on-a-terminal-status-but-stays-bounded
  (flaky-llm [400 400 400 400 400 400 400 400]
    (fn [{:keys [base hits]}]
      (let [c (client/create-client {:base-url base :model "m" :api-key "k"
                                     :retries 2 :retry-base-ms 1
                                     :on-error (fn [_info] :retry)})]
        (is (thrown? Throwable (client/run c "hi" {:toolkit (tool/toolkit tools)})))
        (is (= 3 @hits)
            "the classifier may force retry, but :retries still bounds it")))))

(deftest the-retryable-status-matrix-on-the-client-path
  ;; Same policy as the classifier, one var away — the default set is an
  ;; ENUMERATION, and a host widens it declaratively rather than by returning
  ;; :retry from :on-error for every status it has ever seen.
  (letfn [(attempts [status opts]
            (flaky-llm [status]
              (fn [{:keys [base hits]}]
                (let [c (client/create-client
                         (merge {:base-url base :model "m" :api-key "k"
                                 :retries 2 :retry-base-ms 1}
                                opts))]
                  (try (client/run c "hi" {:toolkit (tool/toolkit tools)})
                       (catch Throwable _ nil))
                  @hits))))]
    (testing "529 retries by default"
      (is (= 2 (attempts 529 {}))))
    (testing "an unlisted 5xx and a permanent one are terminal by default"
      (is (= 1 (attempts 520 {})))
      (is (= 1 (attempts 501 {}))))
    (testing ":retryable-statuses adds to the default set without replacing it"
      (let [cf {:retryable-statuses [520 521 522 523 524 525 526 527]}]
        (is (= 2 (attempts 520 cf)))
        (is (= 2 (attempts 429 cf)) "429 STILL retries")
        (is (= 1 (attempts 501 cf)))))
    (testing "a non-429 4xx stays terminal"
      (is (= 1 (attempts 422 {}))))
    (testing ":on-error :fail wins over a host-listed status"
      (is (= 1 (attempts 520 {:retryable-statuses [520]
                              :on-error (fn [_info] :fail)}))))))

(deftest on-error-receives-the-failure-context
  (flaky-llm [503]
    (fn [{:keys [base]}]
      (let [seen (atom nil)
            c    (client/create-client {:base-url base :model "m" :api-key "k"
                                        :retries 1 :retry-base-ms 1
                                        :on-error (fn [info] (reset! seen info) :retry)})]
        (client/run c "hi" {:toolkit (tool/toolkit tools)})
        (is (= 503 (:status @seen)))
        (is (= 0 (:attempt @seen)) "attempt is zero-based")
        (is (true? (:retryable? @seen)) "503 is in the retryable set")))))

(deftest an-injected-http-client-receives-the-llm-calls
  (with-llm "openai" [{:text "done"}]
    (fn [{:keys [base]}]
      (let [calls (atom 0)
            c (client/create-client
               {:base-url base :model "m" :api-key "k"
                ;; same shape as koine.http/post-json, so a host can wrap it
                :http-client (fn [url headers body]
                               (swap! calls inc)
                               (http/post-json url headers body))})]
        (is (= "done" (:text (client/run c "hi" {:toolkit (tool/toolkit tools)}))))
        (is (pos? @calls) "the injected transport must carry the LLM call")))))

(defn- http-timeout-honoured?
  "Does THIS HOST's koine actually bound an HTTP call, or merely narrate it?
  Probed directly against koine — no toolnexus code involved — because the
  answer decides whether the assertion below is testing our client or an
  upstream gap.

  Measured 2026-08-01, koine 0.9.0, against a server sleeping 2000ms with
  :timeout-ms 150:
      JVM    224ms  {:status nil :error :timeout}   bounded
      cljgo  2002ms {:status 200}                   IGNORED

  Same class as the `sh :timeout-ms` defect koine fixed in 0.7.1 — a timeout
  that reports rather than enforces. Reported upstream with this repro."
  []
  (let [srv (ts/serve (fn [_] (ktime/sleep! 800) {:status 200 :body "late"}) {:port 0})]
    (try
      (let [t0  (ktime/now-ms)
            res (http/request {:method :post
                               :url (str "http://127.0.0.1:" (server/port srv))
                               :headers {} :body "{}" :timeout-ms 100})]
        (and (< (- (ktime/now-ms) t0) 600) (nil? (:status res))))
      (finally (server/stop! srv)))))

(deftest timeout-ms-bounds-the-llm-call
  ;; koine.http/request takes :timeout-ms and classifies a timeout as DATA
  ;; ({:status nil :error :timeout}), so this asserts the client passes the
  ;; budget through rather than that the JVM has a socket timeout.
  (if-not (http-timeout-honoured?)
    ;; Reported, never silently skipped, and never counted as a pass — the same
    ;; discipline as the cljgo-repl leg in all-modes-check.sh. When koine bounds
    ;; :timeout-ms on this host, this branch stops being taken and the real
    ;; assertion below runs with no edit here.
    (println "toolnexus TEST GAP: koine does not BOUND an HTTP call on this host"
             "(:timeout-ms accepted and ignored) — upstream. The client passes the"
             "budget through, which is all this port can do.")
    (let [srv (ts/serve (fn [_req]
                            (ktime/sleep! 2000)
                            {:status 200 :headers {"content-type" "application/json"}
                             :body (json/write-str (text-response "openai" "late"))})
                          {:port 0})]
    (try
      ;; :retries 0 is load-bearing, not decoration. This asserts that :timeout-ms
      ;; BOUNDS ONE call; with a retry budget the wall clock legitimately becomes
      ;; timeout x attempts + backoff, which measures the retry policy instead.
      ;; Before this port's default was corrected from 0 to 2 the absence worked by
      ;; accident; now the intent is stated.
      (let [c (client/create-client {:base-url (str "http://127.0.0.1:" (server/port srv))
                                     :model "m" :api-key "k" :timeout-ms 150
                                     :retries 0})
            started (ktime/now-ms)]
        (is (thrown? Throwable (client/run c "hi" {:toolkit (tool/toolkit tools)})))
        (is (< (- (ktime/now-ms) started) 1500)
            "the call must be BOUNDED, not merely reported as slow afterwards"))
      (finally (server/stop! srv))))))

;; ---------------------------------------------------------------------------
;; client-observability :on-metric  +  conversation-store :store
;; ---------------------------------------------------------------------------
;;
;; §client-observability pins SEMANTIC events, not counter primitives:
;;   {:event "llm"  :model :status :ms :prompt_tokens :completion_tokens}
;;   {:event "tool" :tool :source :is_error :ms}
;;   {:event "run"  :model :turns :tool_calls :total_tokens :ms :error}
;; §conversation-store pins a two-operation provider: get(id) / save(id msgs),
;; with a shipped in-memory default.

(deftest on-metric-emits-llm-tool-and-run-events
  ;; COUNTS, not floors. `(is (seq ...))` is a floor of 1 where 2 are expected,
  ;; and it hid the classic "fires once per process instead of once per round
  ;; trip". The tool fixture carries TWO calls for the same reason: with N=1 a
  ;; loop that emitted the metric for only the first of N parallel calls was
  ;; invisible.
  (with-llm "openai" [{:calls [{:id "1" :name "upper" :args {:text "x"}}
                               {:id "2" :name "quick"}]}
                      {:text "done"}]
    (fn [{:keys [base]}]
      (let [seen (atom [])
            c    (client/create-client {:base-url base :model "m" :api-key "k"
                                        :on-metric (fn [m] (swap! seen conj m))})]
        (client/run c "hi" {:toolkit (tool/toolkit tools)})
        (let [by-event (group-by :event @seen)]
          (is (= 2 (count (get by-event "llm")))
              "ONE llm event per round trip — this run made two")
          (is (= 2 (count (get by-event "tool")))
              "ONE tool event per tool call — this turn made two")
          (is (= 1 (count (get by-event "run"))) "exactly one run event")
          (testing "the whole emission order is pinned: llm, both tools, llm, run"
            (is (= ["llm" "tool" "tool" "llm" "run"] (mapv :event @seen))))
          (is (= ["upper" "quick"] (mapv :tool (get by-event "tool")))
              "in call order, one per call")
          (doseq [llm (get by-event "llm")]
            (is (= "m" (:model llm)))
            (is (= 200 (:status llm))))
          (let [t (first (get by-event "tool"))]
            (is (= "upper" (:tool t)))
            (is (false? (:is_error t))))
          (let [r (first (get by-event "run"))]
            (is (= 2 (:turns r)))
            (is (= 2 (:tool_calls r)))
            (is (pos? (:total_tokens r)))))))))

;; #261 — the llm event carries per-call prompt-cache tokens. COUNTS per call, and
;; one run with two calls so a total-only implementation cannot pass.
(defn- llm-events [style script]
  (let [seen (atom [])]
    (with-llm style script
      (fn [{:keys [base]}]
        (let [c (client/create-client {:base-url base :style style :model "m" :api-key "k"
                                       :on-metric (fn [m] (swap! seen conj m))})]
          (client/run c "hi" {:toolkit (tool/toolkit tools)}))))
    (filterv #(= "llm" (:event %)) @seen)))

(deftest llm-event-carries-anthropic-cache-tokens
  (let [evs (llm-events "anthropic"
                        [{:raw {:content [{:type "tool_use" :id "1" :name "quick" :input {}}]
                                :usage {:input_tokens 10 :output_tokens 5
                                        :cache_read_input_tokens 700 :cache_creation_input_tokens 200}}}
                         {:raw {:content [{:type "text" :text "done"}]
                                :usage {:input_tokens 3 :output_tokens 2 :cache_read_input_tokens 900}}}])]
    (is (= 2 (count evs)))
    (is (= [10 700 200] ((juxt :prompt_tokens :cache_read_tokens :cache_write_tokens) (first evs)))
        "anthropic prompt_tokens EXCLUDES cache tokens")
    (is (= [3 900 0] ((juxt :prompt_tokens :cache_read_tokens :cache_write_tokens) (second evs))))))

(deftest llm-event-carries-openai-cache-tokens
  (let [evs (llm-events "openai"
                        [{:raw {:choices [{:message {:role "assistant" :content "done"}}]
                                :usage {:prompt_tokens 1000 :completion_tokens 5 :total_tokens 1005
                                        :prompt_tokens_details {:cached_tokens 800}}}}])]
    (is (= 1 (count evs)))
    (is (= [1000 5 800 0]
           ((juxt :prompt_tokens :completion_tokens :cache_read_tokens :cache_write_tokens) (first evs)))
        "openai prompt_tokens INCLUDES the cached part")))

(deftest llm-event-cache-tokens-are-zero-without-cache-data
  (doseq [style ["openai" "anthropic"]]
    (let [evs (llm-events style [{:text "done"}])]
      (is (= 1 (count evs)))
      (is (= [0 0] ((juxt :cache_read_tokens :cache_write_tokens) (first evs))) style)
      (is (= (if (= style "anthropic") 7 10) (:prompt_tokens (first evs))) style))))

(deftest a-client-without-on-metric-still-runs
  (with-llm "openai" [{:text "done"}]
    (fn [{:keys [base]}]
      (let [c (client/create-client {:base-url base :model "m" :api-key "k"})]
        (is (= "done" (:text (client/run c "hi" {:toolkit (tool/toolkit tools)}))))))))

(deftest the-store-remembers-a-conversation-by-id
  (with-llm "openai" [{:text "first"} {:text "second"}]
    (fn [{:keys [base requests]}]
      (let [c (client/create-client {:base-url base :model "m" :api-key "k"})]
        (client/run c "one" {:toolkit (tool/toolkit tools) :conversation-id "abc"})
        (client/run c "two" {:toolkit (tool/toolkit tools) :conversation-id "abc"})
        (let [second-body (last @requests)
              contents    (mapv :content (:messages second-body))]
          (is (some #{"one"} contents)
              "turn 2 must carry turn 1's user message — that is what memory IS")
          (is (some #{"two"} contents)))))))

(deftest a-custom-store-provider-is-used
  (with-llm "openai" [{:text "ok"}]
    (fn [{:keys [base]}]
      (let [saved (atom {})
            store {:get  (fn [id] (get @saved id))
                   :save (fn [id msgs] (swap! saved assoc id msgs))}
            c     (client/create-client {:base-url base :model "m" :api-key "k"
                                         :store store})]
        (client/run c "hi" {:toolkit (tool/toolkit tools) :conversation-id "z"})
        (is (seq (get @saved "z")) "the host's provider must receive the transcript")))))

(deftest without-a-conversation-id-nothing-is-remembered
  (with-llm "openai" [{:text "a"} {:text "b"}]
    (fn [{:keys [base requests]}]
      (let [c (client/create-client {:base-url base :model "m" :api-key "k"})]
        (client/run c "one" {:toolkit (tool/toolkit tools)})
        (client/run c "two" {:toolkit (tool/toolkit tools)})
        (is (not-any? #{"one"} (mapv :content (:messages (last @requests))))
            "a one-shot run must not inherit a previous run's transcript")))))

;; ---------------------------------------------------------------------------
;; §8 hooks — beforeLLM / afterLLM / beforeTool / afterTool
;; ---------------------------------------------------------------------------
;;
;; Written TEST-FIRST. Every expected value comes from SPEC.md §8 ("Hooks
;; (lifecycle middleware)"), SPEC.md §8 Gap 1 (the ordering contract) and
;; `js/src/client.ts` — never from this port's own output.
;;
;;   beforeLLM({messages, tools, model, turn}) -> {messages?, tools?}  (replace)
;;   afterLLM({response, model, turn})                                 (observe)
;;   beforeTool({name, args, id, turn}) -> {result} short-circuits, {args} rewrites
;;   afterTool({name, args, result, id, turn}) -> {result} replaces
;;
;; and the ordering SPEC.md pins for the body:
;;
;;   base body -> beforeLLM hook -> :request-params merge -> :body-transform
;;                -> marshal -> wire
;;
;; The hook map's keys are kebab-case because hooks never cross the wire; the
;; ToolResult they carry keeps its pinned `:isError`.

(deftest before-llm-fires-once-per-turn-with-the-turn-index
  (with-llm "openai" [{:calls [{:id "c1" :name "upper" :args {:text "x"}}]} {:text "done"}]
    (fn [{:keys [base]}]
      (let [seen (atom [])
            c    (client-for "openai" base
                             {:hooks {:before-llm (fn [ev] (swap! seen conj ev) nil)}})]
        (client/run c "hi" {:toolkit toolkit})
        (testing "one call per LLM round trip, turn index 0-based"
          (is (= [0 1] (mapv :turn @seen))))
        (testing "the event carries the model and the live transcript + tools"
          (is (= ["mock-model" "mock-model"] (mapv :model @seen)))
          (is (every? (fn [ev] (seq (:tools ev))) @seen))
          (is (= "hi" (:content (last (:messages (first @seen)))))))))))

(deftest before-llm-can-replace-messages-and-tools
  (with-llm "openai" [{:text "done"}]
    (fn [{:keys [base requests]}]
      (let [c (client-for "openai" base
                          {:hooks {:before-llm (fn [_ev]
                                                 {:messages [{:role "user" :content "rewritten"}]
                                                  :tools []})}})]
        (client/run c "hi" {:toolkit toolkit})
        (let [body (first @requests)]
          (testing "the replacement transcript is what goes on the wire"
            (is (= [{:role "user" :content "rewritten"}] (:messages body))))
          (testing "Gap 5 — an empty tool list omits `tools` (and `tool_choice`)"
            (is (nil? (:tools body)))
            (is (nil? (:tool_choice body)))))))))

(deftest before-llm-replacement-persists-for-the-rest-of-the-run
  ;; SPEC §8: "Returning `messages` replaces the working transcript for the rest
  ;; of the run" — so a turn-0-only override must still be in force on turn 1.
  (with-llm "openai" [{:calls [{:id "c1" :name "upper" :args {:text "x"}}]} {:text "done"}]
    (fn [{:keys [base requests]}]
      (let [c (client-for "openai" base
                          {:hooks {:before-llm (fn [ev] (when (= 0 (:turn ev)) {:tools []}))}})]
        (client/run c "hi" {:toolkit toolkit})
        (is (= [nil nil] (mapv :tools @requests))
            "tools replaced on turn 0 must stay replaced on turn 1")))))

(deftest after-llm-observes-the-raw-provider-payload
  (with-llm "openai" [{:calls [{:id "c1" :name "upper" :args {:text "x"}}]} {:text "done"}]
    (fn [{:keys [base]}]
      (let [seen (atom [])
            c    (client-for "openai" base
                             {:hooks {:after-llm (fn [ev] (swap! seen conj ev) nil)}})]
        (client/run c "hi" {:toolkit toolkit})
        (is (= [0 1] (mapv :turn @seen)))
        (is (= ["mock-model" "mock-model"] (mapv :model @seen)))
        (testing "`response` is the raw provider payload, and it carries usage"
          (is (= 10 (get-in (first @seen) [:response :usage :prompt_tokens])))
          (is (= "done" (get-in (last @seen) [:response :choices 0 :message :content]))))))))

(deftest before-llm-runs-before-request-params-and-body-transform
  ;; SPEC.md §8 Gap 1: base body -> BeforeLLM -> RequestParams -> BodyTransform.
  (with-llm "openai" [{:text "done"}]
    (fn [{:keys [base requests]}]
      (let [c (client-for "openai" base
                          {:hooks {:before-llm (fn [_ev] {:messages [{:role "user" :content "hooked"}]})}
                           :request-params {:temperature 0.2}
                           :body-transform (fn [b]
                                             (is (= [{:role "user" :content "hooked"}] (:messages b))
                                                 "body-transform must see the hook's messages")
                                             (is (= 0.2 (:temperature b))
                                                 "body-transform must see the merged request-params")
                                             (assoc b :ordered "yes"))})]
        (client/run c "hi" {:toolkit toolkit})
        (let [body (first @requests)]
          (is (= [{:role "user" :content "hooked"}] (:messages body)))
          (is (= 0.2 (:temperature body)))
          (is (= "yes" (:ordered body))))))))

(deftest before-tool-can-rewrite-the-args
  (with-llm "openai" [{:calls [{:id "c1" :name "upper" :args {:text "quiet"}}]} {:text "done"}]
    (fn [{:keys [base]}]
      (let [seen (atom [])
            c    (client-for "openai" base
                             {:hooks {:before-tool (fn [ev]
                                                     (swap! seen conj ev)
                                                     {:args {:text "loud"}})}})
            rr   (client/run c "hi" {:toolkit toolkit})]
        (is (= ["LOUD"] (outputs-of rr)) "the rewritten args are what the tool ran on")
        (let [ev (first @seen)]
          (is (= "upper" (:name ev)))
          (is (= {:text "quiet"} (:args ev)))
          (is (= "c1" (:id ev)))
          (is (= 0 (:turn ev))))))))

(deftest a-throwing-tool-hook-must-not-park-the-consumer-forever
  ;; REGRESSION. `execute-calls` runs each tool on `run-async!` and blocks on a
  ;; promise. The `try/catch` covered `tool/execute` ONLY, and both §8 tool hooks
  ;; are invoked outside it — so a host whose hook threw killed the worker before
  ;; `deliver` ran and the `deref` blocked FOREVER. The JVM printed a stack trace
  ;; from the dying thread; cljgo hung with no diagnostic at all.
  ;;
  ;; The assertion is deliberately "it comes back at all". A test that only
  ;; checked the exception type would pass against an implementation that threw
  ;; correctly for one call and hung for a parallel one, and hanging is the whole
  ;; failure. `deftest` cannot time out portably, so a hang shows up as a suite
  ;; that never finishes — which the CI job's own timeout reports.
  (doseq [hook [:before-tool :after-tool]]
    (with-llm "openai" [{:calls [{:id "c1" :name "upper" :args {:text "x"}}]} {:text "done"}]
      (fn [{:keys [base]}]
        (let [c (client-for "openai" base
                            {:hooks {hook (fn [_ev] (throw (ex-info "hook exploded" {:hook hook})))}})
              outcome (try (client/run c "hi" {:toolkit toolkit})
                           :returned-normally
                           (catch Throwable e (ex-message e)))]
          ;; Rethrown on the CALLING thread, not swallowed into an isError: the
          ;; shipped ports wrap neither hook, so a throwing hook rejects the run
          ;; and the host sees its own bug rather than a mystery tool failure.
          (is (= "hook exploded" outcome)
              (str hook " must surface the host's exception, not hang and not hide it")))))))

(deftest before-tool-result-short-circuits-the-tool
  ;; `boom` throws when it runs. A short-circuit that returns a clean result
  ;; therefore PROVES the real tool never ran (SPEC §8: "the real tool never
  ;; runs").
  (with-llm "openai" [{:calls [{:id "c1" :name "boom" :args {}}]} {:text "done"}]
    (fn [{:keys [base]}]
      (let [c  (client-for "openai" base
                           {:hooks {:before-tool (fn [_ev] {:result (tool/success "denied")})}})
            rr (client/run c "hi" {:toolkit toolkit})]
        (is (= ["denied"] (outputs-of rr)))
        (is (= [false] (mapv :isError (:tool-calls rr))))))))

(deftest after-tool-can-replace-the-result
  (with-llm "openai" [{:calls [{:id "c1" :name "upper" :args {:text "toolnexus"}}]} {:text "done"}]
    (fn [{:keys [base]}]
      (let [seen (atom [])
            c    (client-for "openai" base
                             {:hooks {:after-tool (fn [ev]
                                                    (swap! seen conj ev)
                                                    {:result (tool/success (str "[" (:output (:result ev)) "]"))})}})
            rr   (client/run c "hi" {:toolkit toolkit})]
        (is (= ["[TOOLNEXUS]"] (outputs-of rr)))
        (let [ev (first @seen)]
          (is (= "upper" (:name ev)))
          (is (= {:text "toolnexus"} (:args ev)))
          (is (= "TOOLNEXUS" (:output (:result ev))))
          (is (= "c1" (:id ev)))
          (is (= 0 (:turn ev))))))))

(deftest after-tool-skips-a-suspension-and-sees-the-resolved-result
  ;; js/src/client.ts runTool: `if (h?.afterTool && !pendingOf(result))` — a
  ;; suspension is not a real result, so afterTool is skipped on it; the
  ;; post-waitFor result still flows through afterTool in resolvePending.
  (with-llm "openai" [{:calls [{:id "c1" :name "ask_city" :args {}}]} {:text "done"}]
    (fn [{:keys [base]}]
      (let [seen (atom [])
            c    (client-for "openai" base
                             {:wait-for wait-ok
                              :hooks {:after-tool (fn [ev] (swap! seen conj ev) nil)}})
            rr   (client/run c "hi" {:toolkit toolkit})]
        (is (= 1 (count @seen)) "afterTool fires once — on the RESOLVED result, not the suspension")
        (is (= "{\"city\":\"Chennai\"}" (:output (:result (first @seen)))))
        (is (= ["{\"city\":\"Chennai\"}"] (outputs-of rr)))))))

(deftest hooks-absent-leave-the-body-untouched
  ;; The same guarantee the shaping options carry: absent => byte-identical.
  (let [capture (fn [opts]
                  (let [out (atom nil)]
                    (with-llm "openai" [{:text "done"}]
                      (fn [{:keys [base requests]}]
                        (client/run (client-for "openai" base opts) "hi" {:toolkit toolkit})
                        (reset! out (json/write-str (first @requests)))))
                    @out))]
    (is (= (capture {}) (capture {:hooks nil}))
        "an explicitly-nil :hooks must be indistinguishable from an absent one")
    (is (= (capture {}) (capture {:hooks {}}))
        "an empty hook map must be indistinguishable from an absent one")))

(deftest a-hook-returning-nil-changes-nothing
  (with-llm "openai" [{:calls [{:id "c1" :name "upper" :args {:text "x"}}]} {:text "done"}]
    (fn [{:keys [base]}]
      (let [nilf (fn [_ev] nil)
            c    (client-for "openai" base
                             {:hooks {:before-llm nilf :after-llm nilf
                                      :before-tool nilf :after-tool nilf}})
            rr   (client/run c "hi" {:toolkit toolkit})]
        (is (= "done" (:text rr)))
        (is (= ["X"] (outputs-of rr)))))))

(deftest hooks-fire-on-the-anthropic-style-too
  (with-llm "anthropic" [{:calls [{:id "u1" :name "upper" :args {:text "x"}}]} {:text "done"}]
    (fn [{:keys [base requests]}]
      (let [seen (atom [])
            c    (client-for "anthropic" base
                             {:hooks {:before-llm (fn [ev] (swap! seen conj [:before (:turn ev)]) nil)
                                      :after-llm  (fn [ev] (swap! seen conj [:after (:turn ev)]) nil)
                                      :before-tool (fn [_ev] {:args {:text "loud"}})
                                      :after-tool  (fn [ev] {:result (tool/success (str "<" (:output (:result ev)) ">"))})}})
            rr   (client/run c "hi" {:toolkit toolkit})]
        (is (= [[:before 0] [:after 0] [:before 1] [:after 1]] @seen))
        (is (= ["<LOUD>"] (outputs-of rr)))
        (is (seq (:tools (first @requests))))))))


(deftest ask-remembers-by-id-and-forgets-without-one
  ;; §conversation-store — `ask` is `run` with :conversation-id filled in. The
  ;; second ask with the SAME id must carry the first exchange on the wire; a
  ;; second ask with NO id must not. Asserted on the REQUEST BODIES the provider
  ;; received, not on the results — memory that is not on the wire is not memory.
  (with-llm "openai" [{:text "first answer"} {:text "second answer"} {:text "third answer"}]
    (fn [{:keys [base requests]}]
      (let [c (client-for "openai" base {})]
        (client/ask c "first question" {:toolkit toolkit :id "muthu"})
        (client/ask c "second question" {:toolkit toolkit :id "muthu"})
        (client/ask c "unrelated" {:toolkit toolkit})
        (let [[_ second-body third-body] @requests
              roles+content (fn [b] (mapv (juxt :role :content) (:messages b)))]
          (is (some #(= ["user" "first question"] %) (roles+content second-body))
              "the SECOND ask with the same id replays the first question")
          (is (some #(= ["assistant" "first answer"] %) (roles+content second-body))
              "…and the first answer")
          (is (not-any? #(= ["user" "first question"] %) (roles+content third-body))
              "an ask WITHOUT an id is a stateless one-shot — no leakage from the store"))))))

;; ---------------------------------------------------------------------------
;; Retry-After parsing — the same table in all seven ports
;; ---------------------------------------------------------------------------
;;
;; The delay-seconds form only (RFC 9110 §10.2.3): ASCII digits in
;; 0..2147483647. Anything else falls back to backoff. This port already had the
;; shape right and the range wrong — `parse-long` answers nil for a digit string
;; wider than a long, and `(* 1000 nil)` threw from inside the retry path, so an
;; absurd header killed the run instead of being ignored.

(defn- ra
  "Run the parser over a Retry-After header value, as a response would carry it."
  [v]
  (#'client/retry-after-ms {:headers {"retry-after" v}}))

(deftest retry-after-parsing
  (testing "the delay-seconds form is honoured, in whole seconds"
    (is (= 2000 (ra "2")))
    (is (= 7000 (ra "  7  ")) "surrounding whitespace is trimmed")
    (is (= 5000 (ra "0000005")) "leading zeros are still digits")
    (is (= 2147483647000 (ra "2147483647"))))

  (testing "zero means retry now, not 'no opinion'"
    (is (= 0 (ra "0"))))

  (testing "everything else falls back to backoff, and never throws"
    (is (nil? (ra "0.5")) "fractional: honoured by python/js before this change")
    (is (nil? (ra "5.9")) "elixir truncated this to 5s before this change")
    (is (nil? (ra "-5")) "must never become an immediate or negative wait")
    (is (nil? (ra "+5")) "go's Atoi accepted a leading sign")
    (is (nil? (ra "2147483648")))
    (is (nil? (ra "99999999999999999999")) "parse-long -> nil -> (* 1000 nil) used to throw")
    (is (nil? (ra "")))
    (is (nil? (ra "Wed, 21 Oct 2015 07:28:00 GMT")))
    (is (nil? (ra "abc")))))

(deftest client-retry-backoff-matches-the-other-six-ports
  ;; This port defaulted :retry-base-ms to 250 and added no jitter, where the
  ;; other six default to 500 and wait `base * 2^attempt + jitter[0,100)ms`.
  ;; The default is asserted as a LOWER bound on a real wait, because an unset
  ;; option that silently became 1ms would pass every other retry test faster.
  (letfn [(waited [opts]
            (flaky-llm [503]
              (fn [{:keys [base hits]}]
                (let [c  (client/create-client
                          (merge {:base-url base :model "m" :api-key "k" :retries 2} opts))
                      t0 (ktime/now-ms)]
                  (client/run c "hi" {:toolkit (tool/toolkit tools)})
                  (is (= 2 @hits) "the retry must actually have happened")
                  (- (ktime/now-ms) t0)))))]
    (testing "an unset base backs off ~500ms, not ~250ms"
      (is (>= (waited {}) 480)))
    (testing "a short base shortens the wait, not the behaviour"
      (is (< (waited {:retry-base-ms 1}) 300)))))

(deftest client-backoff-adds-jitter
  ;; Jitter is what keeps a fleet that failed together from retrying together.
  ;; Sampling the wait: with base 200 and no jitter every sample is identical,
  ;; so more than one distinct value across samples proves the term is there.
  ;; (Uniform 0..99 collides on all 6 samples with probability ~1e-10.)
  (let [samples (for [_ (range 6)]
                  (flaky-llm [503]
                    (fn [{:keys [base]}]
                      (let [c  (client/create-client {:base-url base :model "m" :api-key "k"
                                                      :retries 2 :retry-base-ms 200})
                            t0 (ktime/now-ms)]
                        (client/run c "hi" {:toolkit (tool/toolkit tools)})
                        (- (ktime/now-ms) t0)))))]
    (is (> (count (set samples)) 1) "identical waits every time means no jitter term")
    (is (every? #(>= % 200) samples) "jitter is additive — it never shortens the backoff")))

;; ===========================================================================
;; #86 / ADR 0023 — a completion with NO toolkit at all
;; ===========================================================================

(deftest toolkit-less-completion
  ;; The port already works (nil-punning), which is exactly why it needs a test:
  ;; the six ports it is at parity with were all broken here, and nothing pinned
  ;; the behaviour that keeps this one right.
  (with-llm "openai" [{:text "no tools needed"}]
    (fn [{:keys [base requests]}]
      (let [c (client-for "openai" base {})]
        (is (= "no tools needed" (:text (client/run c "hello" {}))))
        (testing "`ask` too — the toolkit-less path is not run-only"
          (is (= "done" (:status (client/ask c "hello" {})))))
        (testing "the request body carries NO tools and NO tool_choice key —
                  ABSENT, not an empty array: a provider that sees `tools: []`
                  may answer differently from one that sees neither key"
          (doseq [b @requests]
            (is (not (contains? b :tools)))
            (is (not (contains? b :tool_choice)))))))))

(deftest toolkit-less-completion-anthropic
  (with-llm "anthropic" [{:text "fine"}]
    (fn [{:keys [base requests]}]
      (let [c (client-for "anthropic" base {})]
        (is (= "fine" (:text (client/run c "hello" {}))))
        (doseq [b @requests] (is (not (contains? b :tools))))))))

;; ===========================================================================
;; #89 / ADR 0026 — the Answer payload contract
;; ===========================================================================

(deftest a-string-keyed-answer-is-not-a-decline
  ;; §10 pins Answer's keys because they cross the wire; a host resuming from a
  ;; JSON column therefore hands us string keys. This used to read `nil` for
  ;; `ok` and DECLINE a granted answer — silently, with the opposite outcome.
  (with-llm "openai"
    [{:calls [{:id "c1" :name "login" :args {}}]}
     {:text "in"}]
    (fn [{:keys [base]}]
      (let [c (client-for "openai" base
                          {:wait-for (fn [req] {"id" (:id req) "ok" true})})
            r (client/run c "log me in" {:toolkit toolkit})]
        (is (= "done" (:status r)))
        (is (= ["session valid"] (outputs-of r)))))))

(deftest a-string-keyed-decline-still-declines
  (with-llm "openai"
    [{:calls [{:id "c1" :name "login" :args {}}]}
     {:text "ok"}]
    (fn [{:keys [base]}]
      (let [c (client-for "openai" base
                          {:wait-for (fn [req] {"id" (:id req) "ok" false "reason" "no"})})
            r (client/run c "log me in" {:toolkit toolkit})]
        (is (= ["declined/expired: Log in to continue"] (outputs-of r)))))))

(deftest answer-constructors
  (let [a (client/answer-output "sus-1" "the output")]
    (is (= "sus-1" (:id a)))
    (is (true? (:ok a)))
    (is (= {:output "the output"} (:data a)))
    (is (= {:output "boom" :isError true} (:data (client/answer-output "sus-1" "boom" true)))))
  (testing "a non-string output ERRORS — degrading it to \"\" is how a wrong
            answer reaches the model quietly"
    (is (thrown? Throwable (client/answer-output "sus-1" {:city "Chennai"}))))
  (let [d (client/answer-declined "sus-2" "not today")]
    (is (false? (:ok d)))
    (is (= "not today" (:reason d)))
    (testing "R1 — reason is carried only on a decline"
      (is (nil? (:reason (client/answer-output "sus-3" "x")))))))

(deftest as-answer-normalises-only-the-top-level
  (let [a (client/as-answer {"id" "x" "ok" true "data" {"city" "Chennai"}})]
    (is (= "x" (:id a)))
    (is (true? (:ok a)))
    (testing ":data is the host's own payload and is handed to the tool untouched"
      (is (= {"city" "Chennai"} (:data a)))))
  (is (nil? (client/as-answer nil))))

;; ===========================================================================
;; #91 / #92 / ADR 0027 — what the library hands back when it fails
;; ===========================================================================

(defn- stub-http
  "An `:http-client` that answers every call from `responses`, in order, and
  records the attempts. No socket, no server, no sleep worth waiting on."
  [responses]
  (let [n (atom 0)]
    [(fn [_url _headers _body] (let [i (swap! n inc)] (nth responses (dec i) (last responses))))
     n]))

(deftest a-timeout-is-not-retried
  ;; `:timeout-ms` is the WHOLE-RUN deadline (§8 `timeoutMs`). It used to bound
  ;; ONE http call, and a timed-out call was then RETRIED — so a 30s budget
  ;; could spend retries × 30s. An abort is never retried and never reaches
  ;; `:on-error`.
  (let [[f n] (stub-http [{:status nil :error :timeout}])
        seen  (atom 0)
        c     (client/create-client {:base-url "http://127.0.0.1:1" :model "m" :api-key "k"
                                     :timeout-ms 50 :retries 3
                                     :on-error (fn [_] (swap! seen inc) :retry)
                                     :http-client f})
        e     (try (client/run c "hi" {}) nil (catch Throwable e e))]
    (is (some? e))
    (is (= :timeout (:toolnexus/error (ex-data e))))
    (is (= "timeout" (:limit (ex-data e))))
    (is (str/includes? (ex-message e) "timeoutMs budget 50ms") "the message NAMES the budget")
    (is (= 1 @n) "exactly one attempt")
    (is (= 0 @seen) "an abort bypasses :on-error")))

(deftest the-run-deadline-is-whole-run-not-per-call
  ;; Two turns, each slow enough that the SECOND starts past the deadline. A
  ;; per-call timeout would let the run go on forever one call at a time.
  (let [c (client/create-client
           {:base-url "http://127.0.0.1:1" :model "m" :api-key "k" :timeout-ms 40 :retries 0
            :http-client (fn [_u _h _b]
                           (ktime/sleep! 60)
                           {:status 200
                            :body (json/write-str
                                   {:choices [{:message {:role "assistant" :content "hi"}}]})})})
        e (try (client/run c "hi" {}) nil (catch Throwable e e))]
    ;; the first call answers 200 AFTER the budget, so the run ends at the next
    ;; deadline check rather than issuing another request
    (is (or (nil? e) (= :timeout (:toolnexus/error (ex-data e)))))))

(deftest provider-errors-are-typed-and-redacted
  (let [body (str "{\"error\":\"no credit\",\"user_id\":\"u-42\",\"account_id\":17,"
                  "\"organization\":\"acme\",\"org_id\":\"o-9\"}")
        [f _] (stub-http [{:status 402 :body body :headers {"retry-after" "3"}}])
        c     (client/create-client {:base-url "http://127.0.0.1:1" :model "m" :api-key "k"
                                     :retries 0 :http-client f})
        e     (try (client/run c "hi" {}) nil (catch Throwable e e))
        d     (ex-data e)]
    (is (= :provider (:toolnexus/error d)))
    (is (= 402 (:status d)))
    (is (= "3" (:retry-after d)) "the RAW Retry-After header lands on the typed error")
    (testing "every account identifier is REDACTED, in the typed body AND the message"
      (doseq [leak ["u-42" "17" "acme" "o-9"]]
        (is (not (str/includes? (:body d) leak)) (str "typed body leaks " leak))
        (is (not (str/includes? (ex-message e) leak)) (str "message leaks " leak))))
    (testing "the failure itself is still legible — a cap is not redaction"
      (is (str/includes? (:body d) "no credit"))
      (is (str/includes? (ex-message e) "no credit")))))

(deftest a-non-delay-seconds-retry-after-still-reaches-the-host-verbatim
  ;; The point of the raw field: the WAITING rule ignores an HTTP-date and falls back to
  ;; backoff, but the response really supplied it, so the typed error carries it intact.
  (let [raw   "Wed, 21 Oct 2026 07:28:00 GMT"
        [f _] (stub-http [{:status 503 :body "{\"error\":\"later\"}"
                           :headers {"retry-after" raw}}])
        c     (client/create-client {:base-url "http://127.0.0.1:1" :model "m" :api-key "k"
                                     :retries 0 :http-client f})
        e     (try (client/run c "hi" {}) nil (catch Throwable e e))]
    (is (= raw (:retry-after (ex-data e))))
    (is (nil? (#'client/retry-after-ms {:headers {"retry-after" raw}}))
        "waiting rule unchanged: an HTTP-date falls back to backoff")))

(deftest the-cap-is-message-only
  (let [body  (str "{\"error\":\"" (apply str (repeat 400 "x")) "\"}")
        [f _] (stub-http [{:status 500 :body body}])
        c     (client/create-client {:base-url "http://127.0.0.1:1" :model "m" :api-key "k"
                                     :retries 0 :http-client f})
        e     (try (client/run c "hi" {}) nil (catch Throwable e e))]
    (is (< (count (ex-message e)) 260) "the message is capped")
    (is (str/includes? (ex-message e) "…"))
    (testing "a host that opted into a typed error asked for the WHOLE thing"
      (is (= (count body) (count (:body (ex-data e))))))))

(deftest an-auth-body-is-blanked-entirely
  (let [[f _] (stub-http [{:status 401 :body "{\"authorization\":\"Bearer sk-live-SECRET\"}"}])
        c     (client/create-client {:base-url "http://127.0.0.1:1" :model "m" :api-key "k"
                                     :retries 0 :http-client f})
        e     (try (client/run c "hi" {}) nil (catch Throwable e e))]
    (is (= "" (:body (ex-data e))))
    (is (not (str/includes? (ex-message e) "SECRET")))
    (is (not (str/includes? (ex-message e) "Bearer")))))

(deftest fail-fast-on-a-non-retryable-4xx
  ;; MUST NOT REGRESS: the retryable set is an ENUMERATION.
  (let [[f n] (stub-http [{:status 400 :body "{\"error\":\"bad request\"}"}])
        c     (client/create-client {:base-url "http://127.0.0.1:1" :model "m" :api-key "k"
                                     :retries 3 :retry-base-ms 1 :http-client f})]
    (is (thrown? Throwable (client/run c "hi" {})))
    (is (= 1 @n) "400 is terminal on the first attempt"))
  (doseq [status [429 500 502 503 504 529]]
    (let [[f n] (stub-http [{:status status :body "{}"}])
          c     (client/create-client {:base-url "http://127.0.0.1:1" :model "m" :api-key "k"
                                       :retries 2 :retry-base-ms 1 :http-client f})]
      (is (thrown? Throwable (client/run c "hi" {})))
      (is (= 3 @n) (str status " is retryable")))))

(deftest the-two-status-vocabularies-are-both-named
  ;; #92.1 — two different closed sets on two fields both spelled `status`.
  (is (= #{"done" "pending" "incomplete"} client/statuses))
  (is (= #{"maxTurns" "contentPart" "timeout"} client/limits))
  (is (not (contains? client/statuses "timeout"))
      "a §8 run never returns \"timeout\"; the agents' 7-value set does"))

;; ---------------------------------------------------------------------------
;; §conversation-store — list/delete on the in-memory store, and the file store
;; ---------------------------------------------------------------------------

(defn- with-root [f]
  (let [d (fs/temp-dir! "tn-store")]
    (try (f (str d "/convs")) (finally (fs/delete-tree! d)))))

(defn- throws? [f]
  (try (f) false (catch Throwable _ true)))

(deftest in-memory-store-lists-and-deletes
  (let [st (client/in-memory-store)]
    ((:save st) "b" [{:role "user" :content "1"}])
    (ktime/sleep! 5)
    ((:save st) "a" [{:role "user" :content "2"}])
    (is (= ["a" "b"] (mapv :id ((:list st)))) "newest first")
    (is (every? (comp integer? :updated-at) ((:list st))))
    ((:delete st) "a")
    ((:delete st) "a")
    (is (nil? ((:get st) "a")))
    (is (= ["b"] (mapv :id ((:list st)))))))

(deftest file-store-roundtrips-across-instances
  (with-root
    (fn [root]
      (let [msgs [{:role "user" :content "hi"} {:role "assistant" :content "yo"}]]
        (is (nil? ((:get (client/file-store root)) "c1")) "missing root/id is none")
        ((:save (client/file-store root)) "c1" msgs)
        (is (= msgs ((:get (client/file-store root)) "c1")) "a NEW instance reads it back")
        (is (= 1 (:version (json/read-str (fs/read-file (str root "/c1.json"))))))))))

(deftest file-store-sync-modes
  (is (throws? #(client/file-store "/tmp/x" {:sync :bogus})) "unknown sync mode")
  (doseq [opts [nil {} {:sync :full} {:sync :fsync} {:sync :none}]]
    (with-root
      (fn [root]
        (let [msgs [{:role "user" :content "hi"}]
              st   (if (nil? opts) (client/file-store root) (client/file-store root opts))]
          ((:save st) "c1" msgs)
          (is (= msgs ((:get (client/file-store root)) "c1")) (str "mode " (pr-str opts)))
          (is (= [(str root "/c1.json")] (vec (remove #{root} (fs/list-tree root))))
              (str "no temp file left, mode " (pr-str opts))))))))

(deftest file-store-requires-a-root
  (is (throws? #(client/file-store nil)))
  (is (throws? #(client/file-store ""))))

(deftest file-store-rejects-traversal-ids
  (with-root
    (fn [root]
      (let [st (client/file-store root)]
        (doseq [id ["../x" "." ".." "a/b" "" (apply str (repeat 129 "a")) "a b" nil]]
          (is (throws? #((:get st) id)) (str "get " (pr-str id)))
          (is (throws? #((:save st) id [])) (str "save " (pr-str id)))
          (is (throws? #((:delete st) id)) (str "delete " (pr-str id))))
        (is (not (fs/exists? root)) "nothing was written")))))

(deftest file-store-corrupt-and-unknown-version-are-errors
  (with-root
    (fn [root]
      (fs/mkdirs! root)
      (fs/write-file (str root "/bad.json") "{not json")
      (fs/write-file (str root "/v2.json") "{\"version\":2,\"messages\":[]}")
      (let [st (client/file-store root)]
        (is (throws? #((:get st) "bad")) "corrupt is an error, never none")
        (is (throws? #((:get st) "v2")) "unknown version is an error")))))

(deftest file-store-lists-newest-first-ties-by-id
  (with-root
    (fn [root]
      (let [st (client/file-store root)]
        (is (= [] ((:list st))) "no root yet")
        ((:save st) "old" [])
        (ktime/sleep! 1100)
        ((:save st) "b" [])
        ((:save st) "a" [])
        ;; force a tie on a and b (and keep `old` older)
        (proc/sh ["touch" "-r" (str root "/b.json") (str root "/a.json")])
        (fs/write-file (str root "/.x.1.tmp") "junk")
        (fs/write-file (str root "/bad name.json") "{}")
        (let [l ((:list st))]
          (is (= ["a" "b" "old"] (mapv :id l)))
          (is (every? (comp integer? :updated-at) l)))))))

(deftest file-store-delete-is-idempotent
  (with-root
    (fn [root]
      (let [st (client/file-store root)]
        ((:save st) "d" [{:role "user" :content "x"}])
        ((:delete st) "d")
        ((:delete st) "d")
        (is (nil? ((:get st) "d")))))))

(deftest file-store-concurrent-saves-leave-a-valid-file-and-no-temps
  (with-root
    (fn [root]
      (let [st   (client/file-store root)
            done (atom 0)]
        (doseq [i (range 8)]
          (proc/run-async! (fn [] (try ((:save st) "same" [{:role "user" :content (str i)}])
                                       (finally (swap! done inc))))))
        (loop [n 0] (when (and (< @done 8) (< n 3000)) (ktime/sleep! 5) (recur (inc n))))
        (is (= 8 @done))
        (is (= 1 (count ((:get st) "same"))) "a whole transcript, never torn")
        (is (empty? (filter #(str/ends-with? % ".tmp") (fs/list-tree root))) "no temp files left")))))

;; ---------------------------------------------------------------------------
;; SPEC §8 "Interrupted turns are saved" (add-host-turn-durability)
;; ---------------------------------------------------------------------------
;;
;; This port has no cancel token: an interruption is any throw out of the loop.
;; The "cancel" here is a host :before-tool hook throwing on the SECOND call,
;; which is rethrown on the calling thread exactly as a cancellation would be.

(deftest an-interrupted-turn-saves-prompt-finished-pairs-and-interrupted-results
  (doseq [style ["openai" "anthropic"]]
    (with-llm style [{:calls [{:id "c1" :name "upper" :args {:text "a"}}
                              {:id "c2" :name "upper" :args {:text "b"}}]}
                     {:text "never"}]
      (fn [{:keys [base]}]
        (let [st (client/in-memory-store)
              c  (client-for style base
                             {:store st
                              :hooks {:before-tool (fn [ev]
                                                     (when (= "c2" (:id ev))
                                                       (throw (ex-info "cancelled" {}))))}})
              outcome (try (client/ask c "go" {:toolkit toolkit :id "t1"}) :returned
                           (catch Throwable e (ex-message e)))
              saved ((:get st) "t1")]
          (is (= "cancelled" outcome) (str style ": the original error surfaces"))
          (is (= {:role "user" :content "go"} (first saved)) style)
          (is (= "assistant" (:role (second saved))) style)
          (if (= "openai" style)
            (do (is (= 4 (count saved)))
                (is (= {:role "tool" :tool_call_id "c1" :content "A"} (nth saved 2)))
                (is (= {:role "tool" :tool_call_id "c2" :content "interrupted: the turn ended before this tool returned. Whether its side effects happened is unknown. Do not re-run it automatically; check first."} (nth saved 3))))
            (let [blocks (:content (nth saved 2))]
              (is (= 3 (count saved)))
              (is (= "user" (:role (nth saved 2))))
              (is (= [{:type "tool_result" :tool_use_id "c1" :content "A" :is_error false}
                      {:type "tool_result" :tool_use_id "c2" :content "interrupted: the turn ended before this tool returned. Whether its side effects happened is unknown. Do not re-run it automatically; check first." :is_error true}]
                     blocks)))))))))

(deftest a-provider-error-still-saves-prior-transcript-and-prompt
  (doseq [style ["openai" "anthropic"]]
    (let [srv (ts/serve (fn [_] {:status 400 :headers {"content-type" "application/json"}
                                 :body "{\"error\":\"bad\"}"})
                        {:port 0})]
      (try
        (let [st    (client/in-memory-store)
              prior [{:role "user" :content "earlier"} {:role "assistant" :content "ok"}]
              _     ((:save st) "p1" prior)
              c     (client-for style (str "http://127.0.0.1:" (server/port srv))
                                {:store st :retries 0})
              thrown? (try (client/ask c "again" {:toolkit toolkit :id "p1"}) false
                           (catch Throwable _ true))]
          (is thrown? (str style ": the provider error surfaces"))
          (is (= (conj prior {:role "user" :content "again"}) ((:get st) "p1")) style))
        (finally (server/stop! srv))))))

(deftest the-tool-result-event-carries-the-result-metadata
  (let [d (fs/temp-dir! "tn-evmeta")]
    (try
      (with-llm "openai" [{:calls [{:id "w1" :name "write" :args {:path "n.txt" :content "x\n"}}]}
                          {:text "done"}]
        (fn [{:keys [base]}]
          (let [evs (atom [])
                c   (client-for "openai" base {})]
            (client/run c "hi" {:toolkit (builtin/builtin-toolkit {:base-dir d})
                                :on-event (fn [ev] (swap! evs conj ev))})
            (let [tr (first (filter #(= "tool_result" (:type %)) @evs))]
              (is (= [{:path "n.txt" :status "added" :additions 1 :deletions 0}]
                     (get-in tr [:metadata :files])))))))
      (finally (fs/delete-tree! d)))))

;; ---------------------------------------------------------------------------
;; §8 Tool scheduling (add-tool-concurrency), ported from
;; golang/tool_concurrency_test.go. The run loop with both styles.
;; ---------------------------------------------------------------------------

(defn- sched-tracker [] (atom {:inflight 0 :peak 0 :log []}))

(defn- sched-tool [tr nm read-only?]
  (cond-> (tool/tool {:name nm :description nm
                      :execute (fn [_args]
                                 (swap! tr (fn [s] (let [n (inc (:inflight s))]
                                                     (assoc s :inflight n :peak (max n (:peak s))
                                                            :log (conj (:log s) (str "start " nm))))))
                                 (ktime/sleep! 60)
                                 (swap! tr (fn [s] (assoc s :inflight (dec (:inflight s))
                                                          :log (conj (:log s) (str "end " nm)))))
                                 (tool/success (str "out " nm)))})
    read-only? (assoc :hints {:read-only true})))

(defn- sched-run [style names tr opts]
  (let [tk (tool/toolkit (mapv #(sched-tool tr % (str/starts-with? % "r")) names))]
    (with-llm style [{:calls (mapv (fn [n] {:id (str "c-" n) :name n}) names)} {:text "done"}]
      (fn [{:keys [base]}]
        (let [rr (client/run (client-for style base opts) "go" {:toolkit tk})]
          ;; each result stays paired with its own call, whatever order they finished in
          (is (= (mapv #(str "out " %) (names-of rr)) (outputs-of rr)) "result paired with wrong call")
          (names-of rr))))))

(def ^:private six ["r1" "r2" "r3" "r4" "r5" "r6"])

(deftest tool-scheduling-per-style
  (doseq [style ["openai" "anthropic"]]
    (testing (str style ": two unsafe calls serialize in emitted order")
      (let [tr (sched-tracker) got (sched-run style ["w1" "w2"] tr {})]
        (is (= 1 (:peak @tr)))
        (is (= ["start w1" "end w1" "start w2" "end w2"] (:log @tr)))
        (is (= ["w1" "w2"] got))))
    (testing (str style ": read-only calls overlap")
      (let [tr (sched-tracker) got (sched-run style six tr {})]
        (is (= 6 (:peak @tr)))
        (is (= six got))))
    (testing (str style ": the cap is honoured")
      (let [tr (sched-tracker)]
        (sched-run style six tr {:max-tool-concurrency 2})
        (is (= 2 (:peak @tr)))))
    (testing (str style ": mixed runs keep order")
      (let [names ["r1" "r2" "w" "r3" "r4"]
            tr (sched-tracker) got (sched-run style names tr {})
            log (:log @tr) pos #(first-index log %)]
        (doseq [r ["r1" "r2"]] (is (< (pos (str "end " r)) (pos "start w")) (pr-str log)))
        (doseq [r ["r3" "r4"]] (is (> (pos (str "start " r)) (pos "end w")) (pr-str log)))
        (is (= 2 (:peak @tr)))
        (is (= names got))))))

(deftest tool-scheduling-cap-resolution
  (is (= 3 (client/resolve-max-tool-concurrency nil (constantly "3"))))
  (is (= 4 (client/resolve-max-tool-concurrency 4 (constantly "3"))))
  (doseq [bad ["0" "-2" "abc" "" nil]]
    (is (= 10 (client/resolve-max-tool-concurrency nil (constantly bad))) (pr-str bad))))

(deftest tool-scheduling-safety-rule
  (let [bs (builtin/builtin-tools-for nil)]
    (doseq [[nm safe] {"read" true "grep" true "glob" true "webfetch" true
                       "bash" false "write" false "edit" false "apply_patch" false}]
      (let [t (some #(when (= nm (:name %)) %) bs)]
        (is (some? t) nm)
        (is (= safe (tool/concurrency-safe? t {})) nm))))
  (let [plain (tool/tool {:name "x" :execute (fn [_] (tool/success ""))})
        own   (tool/tool {:name "y" :execute (fn [_] (tool/success ""))
                          :hints {:read-only true}
                          :concurrency-safe (fn [a] (true? (:dry a)))})]
    (is (false? (tool/concurrency-safe? plain {})))
    (is (false? (tool/concurrency-safe? own {})))
    (is (true? (tool/concurrency-safe? own {:dry true})))))

;; ===========================================================================
;; #189 — x-should-retry override + the retry event on the :on-event path
;; ===========================================================================
;; Clojure has no `stream` entry point: a run given `:on-event` is this port's
;; streaming path, so the §8 retry event is emitted there and nowhere else.

(defn- ok-res [style text]
  {:status 200 :headers {} :body (json/write-str (text-response style text))})

(defn- run-collecting [opts responses]
  (let [[f n] (stub-http responses)
        evs   (atom [])
        c     (client/create-client (merge {:base-url "http://x.invalid" :model "m" :api-key "k"
                                            :retries 2 :retry-base-ms 1 :http-client f}
                                           opts))
        r     (try (client/run c "hi" {:on-event #(swap! evs conj %)})
                   (catch Throwable e {:thrown e}))]
    {:r r :events @evs :calls @n}))

(deftest a-429-with-retry-after-0-emits-a-retry-event-before-done
  (doseq [style ["openai" "anthropic"]]
    (let [{:keys [r events calls]}
          (run-collecting {:style style}
                          [{:status 429 :headers {"retry-after" "0"} :body "{}"}
                           (ok-res style "ok")])]
      (is (= "ok" (:text r)) style)
      (is (= 2 calls))
      (is (= {:type "retry" :attempt 1 :max 2 :delay-ms 0 :status 429 :reason "HTTP 429"}
             (first events)) style)
      (is (= "done" (:type (last events))) style))))

(deftest a-network-error-emits-a-retry-event-without-status
  (let [{:keys [r events]} (run-collecting {} [{:status nil :error :connect} (ok-res "openai" "ok")])
        ev (first events)]
    (is (= "ok" (:text r)))
    (is (= "retry" (:type ev)))
    (is (= "network" (:reason ev)))
    (is (not (contains? ev :status)))
    (is (pos-int? (:delay-ms ev)))))

(deftest a-terminal-400-emits-no-retry-event
  (let [{:keys [r events calls]} (run-collecting {} [{:status 400 :headers {} :body "{}"}])]
    (is (:thrown r))
    (is (= 1 calls))
    (is (not-any? #(= "retry" (:type %)) events))))

(deftest a-run-without-on-event-is-unchanged-by-a-retry
  (let [[f n] (stub-http [{:status 429 :headers {"retry-after" "0"} :body "{}"} (ok-res "openai" "ok")])
        r (client/run (client/create-client {:base-url "http://x.invalid" :model "m" :api-key "k"
                                             :retries 2 :retry-base-ms 1 :http-client f})
                      "hi" {})]
    (is (= "ok" (:text r)))
    (is (= 2 @n))))

(deftest x-should-retry-true-makes-a-400-retryable
  (let [{:keys [r calls]} (run-collecting {} [{:status 400 :headers {"x-should-retry" " true "} :body "{}"}
                                              (ok-res "openai" "retried")])]
    (is (= "retried" (:text r)))
    (is (= 2 calls))))

(deftest x-should-retry-false-makes-a-503-terminal
  (let [{:keys [r calls events]} (run-collecting {} [{:status 503 :headers {"x-should-retry" "False"} :body "{}"}
                                                     (ok-res "openai" "never")])]
    (is (= 503 (:status (ex-data (:thrown r)))))
    (is (= 1 calls))
    (is (not-any? #(= "retry" (:type %)) events))))

(deftest x-should-retry-other-values-keep-the-default
  (let [{:keys [r calls]} (run-collecting {} [{:status 400 :headers {"x-should-retry" "maybe"} :body "{}"}])]
    (is (:thrown r))
    (is (= 1 calls))))

(deftest on-error-has-the-final-say-over-x-should-retry
  (let [seen (atom nil)
        {:keys [r calls]} (run-collecting {:on-error (fn [info] (reset! seen info) :fail)}
                                          [{:status 400 :headers {"x-should-retry" "true"} :body "{}"}
                                           (ok-res "openai" "never")])]
    (is (:thrown r))
    (is (= 1 calls))
    (is (true? (:retryable? @seen)))))
;; ---------------------------------------------------------------------------
;; §8 :after-round (change add-round-boundary-hook, #192). Shared fixture:
;; examples/round-boundary/fixture.json (R1-R5; R6 lives in agents/loop_test).
;; This port has one loop: `run` (its :on-event sink is the stream surface).
;; ---------------------------------------------------------------------------

(defn- round-recorder [seen inject-fn]
  (fn [ev] (swap! seen conj [(:turn ev) (:final ev) (:text ev)]) (inject-fn ev)))

(deftest after-round-r1-injects-after-tool-results
  (doseq [style ["openai" "anthropic"]]
    (with-llm style [{:calls [{:id "c1" :name "upper" :args {:text "x"}}]} {:text "done"}]
      (fn [{:keys [base requests]}]
        (let [seen (atom [])
              c    (client-for style base {:hooks {:after-round (round-recorder seen #(when-not (:final %) {:inject ["todo: 2 open"]}))}})
              r    (client/run c "hi" {:toolkit toolkit})]
          (is (= 2 (count @requests)) style)
          (is (= "done" (:text r)) style)
          (is (= {:role "user" :content "todo: 2 open"} (last (:messages (second @requests)))) style)
          (is (= [[0 false ""] [1 true "done"]] @seen) style))))))

(deftest after-round-r2-continues-when-the-model-stops
  (doseq [style ["openai" "anthropic"]]
    (with-llm style [{:text "first"} {:text "second"}]
      (fn [{:keys [base requests]}]
        (let [seen   (atom [])
              events (atom [])
              c      (client-for style base {:hooks {:after-round (round-recorder seen #(when (and (:final %) (zero? (:turn %))) {:inject ["keep going"]}))}})
              r      (client/run c "hi" {:toolkit toolkit :on-event #(swap! events conj (:type %))})]
          (is (= 2 (count @requests)) style)
          (is (= "second" (:text r)) style)
          (is (= "assistant" (:role (last (butlast (:messages (second @requests)))))) style)
          (is (= {:role "user" :content "keep going"} (last (:messages (second @requests)))) style)
          (is (= [[0 true "first"] [1 true "second"]] @seen) style)
          (is (= 1 (count (filter #{"done"} @events))) "one terminal done"))))))

(deftest after-round-r3-empty-injection-ends-normally
  (with-llm "openai" [{:text "only"}]
    (fn [{:keys [base requests]}]
      (let [seen (atom [])
            r    (client/run (client-for "openai" base {:hooks {:after-round (round-recorder seen (constantly {:inject [""]}))}}) "hi" {:toolkit toolkit})]
        (is (= 1 (count @requests)))
        (is (= "only" (:text r)))
        (is (= "done" (:status r)))
        (is (= [[0 true "only"]] @seen))))))

(deftest after-round-r4-no-continuation-past-max-turns
  (with-llm "openai" [{:text "only"}]
    (fn [{:keys [base requests]}]
      (let [seen (atom [])
            r    (client/run (client-for "openai" base {:max-turns 1 :hooks {:after-round (round-recorder seen (constantly {:inject ["again"]}))}}) "hi" {:toolkit toolkit})]
        (is (= 1 (count @requests)))
        (is (= "only" (:text r)))
        (is (= [] @seen))))))

(deftest after-round-r5-a-failing-hook-stops-the-run
  (with-llm "openai" [{:calls [{:id "c1" :name "upper" :args {:text "x"}}]} {:text "never"}]
    (fn [{:keys [base requests]}]
      (let [c (client-for "openai" base {:hooks {:after-round (fn [_] (throw (ex-info "round-boom" {})))}})]
        (is (thrown-with-msg? Exception #"round-boom" (client/run c "hi" {:toolkit toolkit})))
        (is (= 1 (count @requests)))))))

(deftest after-round-absent-is-byte-identical
  (let [script [{:calls [{:id "c1" :name "upper" :args {:text "x"}}]} {:text "done"}]
        bodies (fn [opts]
                 (with-llm "openai" script
                   (fn [{:keys [base raw]}]
                     (client/run (client-for "openai" base opts) "hi" {:toolkit toolkit})
                     @raw)))]
    (is (= (bodies {}) (bodies {:hooks {:after-round (constantly nil)}})))))
;; ---------------------------------------------------------------------------
;; §8 fallbackModels — opt-in model fallback chain on overload (#190)
;; ---------------------------------------------------------------------------

(def ^:private fb-ok
  {:status 200 :body "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"hi\"}}]}"})

(defn- fb-stub
  "Answers from `responses` in order and records each request's `model`."
  [responses]
  (let [seen (atom [])]
    [(fn [_url _headers body]
       (let [i (count (swap! seen conj (get (json/read-str body) :model)))]
         (nth responses (dec i) (last responses))))
     seen]))

(defn- fb-client [f & {:as more}]
  (client/create-client (merge {:base-url "http://127.0.0.1:1" :model "m1" :api-key "k"
                                :retries 0 :retry-base-ms 1 :http-client f
                                :fallback-models ["m2"]}
                               more)))

(deftest fallback-529-switches-to-the-next-model
  (let [[f seen] (fb-stub [{:status 529 :body "{}"} fb-ok])
        metrics  (atom [])
        after    (atom nil)
        c        (fb-client f :on-metric #(swap! metrics conj %)
                            :hooks {:after-llm (fn [ev] (reset! after (:model ev)) nil)})
        r        (client/run c "hi" {})]
    (is (= ["m1" "m2"] @seen))
    (is (= "m2" (:model r)))
    (is (= "hi" (:text r)))
    (is (= "m2" @after) "afterLLM sees the serving model")
    (is (= ["m2"] (map :model (filter #(= "llm" (:event %)) @metrics))))
    (is (= "m2" (:model (first (filter #(= "run" (:event %)) @metrics)))))))

(deftest fallback-spends-the-budget-first-and-dedupes
  (let [[f seen] (fb-stub [{:status 503 :body "{}"} {:status 503 :body "{}"} fb-ok])
        c        (fb-client f :retries 1 :fallback-models ["" "m1" "m2" "m2"])]
    (is (= "m2" (:model (client/run c "hi" {}))))
    (is (= ["m1" "m1" "m2"] @seen))))

(deftest fallback-429-never-switches
  (let [[f seen] (fb-stub [{:status 429 :body "{}"} fb-ok])
        e        (try (client/run (fb-client f) "hi" {}) nil (catch Throwable e e))]
    (is (= 429 (:status (ex-data e))))
    (is (= ["m1"] @seen))))

(deftest fallback-on-error-fail-never-switches
  (let [[f seen] (fb-stub [{:status 503 :body "{}"} fb-ok])
        e        (try (client/run (fb-client f :on-error (fn [_] :fail)) "hi" {}) nil
                      (catch Throwable e e))]
    (is (= 503 (:status (ex-data e))))
    (is (= ["m1"] @seen))))

(deftest fallback-exhausted-chain-surfaces-the-last-error
  (let [[f seen] (fb-stub [{:status 529 :body "{}"}])
        e        (try (client/run (fb-client f) "hi" {}) nil (catch Throwable e e))]
    (is (= 529 (:status (ex-data e))))
    (is (= ["m1" "m2"] @seen))))

(deftest fallback-kill-switch-disables-the-chain
  (doseq [v ["1" "TRUE" "true"]]
    (let [[f seen] (fb-stub [{:status 529 :body "{}"} fb-ok])
          c        (assoc (fb-client f) ::client/get-env
                          (fn [k] (when (= k "TOOLNEXUS_DISABLE_MODEL_FALLBACK") v)))
          e        (try (client/run c "hi" {}) nil (catch Throwable e e))]
      (is (= 529 (:status (ex-data e))))
      (is (= ["m1"] @seen))))
  (let [[f seen] (fb-stub [{:status 529 :body "{}"} fb-ok])
        c        (assoc (fb-client f) ::client/get-env (constantly "no"))]
    (is (= "m2" (:model (client/run c "hi" {}))))
    (is (= ["m1" "m2"] @seen))))

(deftest fallback-event-precedes-the-call-output
  (let [[f _] (fb-stub [{:status 529 :body "{}"} fb-ok])
        evs   (atom [])]
    (client/run (fb-client f) "hi" {:on-event #(swap! evs conj %)})
    (is (= {:type "fallback" :from "m1" :to "m2"} (first @evs)))
    (is (= ["fallback" "usage" "done"] (map :type @evs)))))

(deftest fallback-absent-option-is-unchanged
  (let [[f seen] (fb-stub [{:status 529 :body "{}"} fb-ok])
        evs      (atom [])
        c        (fb-client f :fallback-models nil)
        e        (try (client/run c "hi" {:on-event #(swap! evs conj %)}) nil (catch Throwable e e))]
    (is (= 529 (:status (ex-data e))))
    (is (= ["m1"] @seen))
    (is (empty? @evs))))

(deftest fallback-applies-to-call-provider
  (let [[f seen] (fb-stub [{:status 503 :body "{}"} fb-ok])
        [_ sent] (client/call-provider* (fb-client f) {:model "m1" :messages []})]
    (is (= "m2" sent))
    (is (= ["m1" "m2"] @seen))))
