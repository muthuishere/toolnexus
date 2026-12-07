;; Spike: three opt-in harness styles on the PUBLIC toolnexus Clojure API only.
;;   clojure -M spike.clj freehand | codemode | verify
(ns spike
  (:require [clojure.string :as str]
            [koine.json :as json]
            [toolnexus.client :as client]
            [toolnexus.core :as core]
            [toolnexus.tool :as tool])
  (:import (com.sun.net.httpserver HttpServer HttpHandler)
           (java.net InetSocketAddress)
           (java.io BufferedReader InputStreamReader)))

;; ---- scripted OpenAI-shaped mock LLM (local HTTP, no network) -------------
(defn call [id name args]
  {:role "assistant" :content nil
   :tool_calls [{:id id :type "function"
                 :function {:name name :arguments (json/write-str args)}}]})
(defn say [t] {:role "assistant" :content t})

(defn mock
  "steps: vector of (fn [req] message). sizes: atom collecting request body bytes."
  [steps sizes]
  (let [i (atom 0)
        srv (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
    (.createContext srv "/"
      (reify HttpHandler
        (handle [_ ex]
          (let [body (.readAllBytes (.getRequestBody ex))
                n (let [k (volatile! nil)] (locking i (vreset! k @i) (swap! i inc)) @k)
                _ (when sizes (swap! sizes conj (alength body)))
                req (json/read-str (String. body "UTF-8"))
                msg ((nth steps (min n (dec (count steps)))) req)
                fin (if (:tool_calls msg) "tool_calls" "stop")
                out (json/write-str
                      {:choices [{:message msg :finish_reason fin}]
                       :usage {:prompt_tokens (quot (alength body) 4) :completion_tokens 10
                               :total_tokens (+ 10 (quot (alength body) 4))
                               :prompt_tokens_details {:cached_tokens (quot (alength body) 8)}}})
                bs (.getBytes out "UTF-8")]
            (.add (.getResponseHeaders ex) "Content-Type" "application/json")
            (.sendResponseHeaders ex 200 (alength bs))
            (with-open [o (.getResponseBody ex)] (.write o bs))))))
    (.start srv)
    srv))

(defn url [srv] (str "http://127.0.0.1:" (.getPort (.getAddress srv))))

(defn mk-client [srv opts]
  (client/create-client (merge {:base-url (url srv) :style "openai" :model "mock"
                                :api-key "YOUR_KEY_HERE"} opts)))

(defn mk-tool [name desc props f]
  (tool/tool {:name name :description desc
              :input-schema {:type "object" :properties props}
              :execute (fn [args] (tool/success (f args)))}))

;; builtins disabled in the toolkit
(defn new-tk [& tools] (core/build {:builtins false :tools (vec tools)}))

;; ---- spike 1: freehand ----------------------------------------------------
(defn freehand []
  (let [big (apply str (repeat 400 "noisy-build-log-line\n"))
        script (fn [prune?]
                 (vec (concat
                        [(fn [_] (call "c1" "bash" {:command "make build"}))
                         (fn [_] (call "c2" "bash" {:command "make test"}))]
                        (when prune? [(fn [_] (call "c3" "history" {:prune true}))])
                        [(fn [_] (call "c4" "bash" {:command "echo ok"}))
                         (fn [_] (say "done"))])))
        run (fn [prune?]
              (let [sizes (atom []) srv (mock (script prune?) sizes)
                    pruned (atom false)
                    bash (mk-tool "bash" "Run a shell command." {:command {:type "string"}} (fn [_] big))
                    hist (mk-tool "history" "Prune stale tool output from your own context."
                                  {:prune {:type "boolean"}} (fn [_] (reset! pruned true) "pruned"))
                    tk (apply new-tk (cond-> [bash] prune? (conj hist)))
                    c (mk-client srv
                        {:system-prompt "You have a shell. Context is yours to manage." :max-turns 10
                         :hooks {:before-llm
                                 (fn [{:keys [messages]}]
                                   (when @pruned
                                     (let [n (count messages)]
                                       {:messages (vec (map-indexed
                                                         (fn [i m] (if (and (= "tool" (:role m)) (< i (- n 2)))
                                                                     (assoc m :content "[pruned by model]") m))
                                                         messages))})))}})
                    res (client/run c "build and test" {:toolkit tk})]
                (.stop srv 0)
                [@sizes res]))
        [a ra] (run false) [b rb] (run true)]
    (println "default  request bytes per turn:" a "status" (:status ra))
    (println "freehand request bytes per turn:" b "status" (:status rb))))

;; ---- spike 2: codemode ----------------------------------------------------
(def prelude "const rl=require('readline').createInterface({input:process.stdin});let id=0;const pend={};
rl.on('line',l=>{const m=JSON.parse(l);pend[m.id](m.result);delete pend[m.id]});
const tools=new Proxy({},{get:(_,name)=>(args)=>new Promise(res=>{const i=++id;pend[i]=res;console.log('@@'+JSON.stringify({id:i,name,args:args||{}}))})});
const log=(...a)=>console.log(a.join(' '));")

(defn run-script
  "Run JS in node; service @@ RPC lines through core/execute. Returns stdout."
  [tk code]
  (let [pb (ProcessBuilder. ["node" "-e" (str prelude "(async()=>{" code "\n})().then(()=>process.exit(0))")])
        p (.start pb)
        in (java.io.PrintWriter. (.getOutputStream p) true)
        out (StringBuilder.)]
    (with-open [r (BufferedReader. (InputStreamReader. (.getInputStream p)))]
      (loop []
        (when-let [l (.readLine r)]
          (if (str/starts-with? l "@@")
            (let [rpc (json/read-str (subs l 2))
                  ;; each RPC is serviced concurrently so Promise.all really fans out
                  _ (future
                      (let [res (core/execute tk (name (:name rpc)) (or (:args rpc) {}))]
                        (locking in (.println in (json/write-str {:id (:id rpc) :result (:output res)})))))]
              nil)
            (.append (.append out ^String l) "\n"))
          (recur))))
    (.waitFor p)
    (str out)))

(defn codemode []
  (let [events (atom []) pending (atom []) next-id (atom 0)
        tk-atom (atom nil)
        repl (mk-tool "REPL" "Run JavaScript. Every toolkit tool is tools.<name>(args). detach:true runs in background; read with Poll."
                      {:code {:type "string"} :detach {:type "boolean"}}
                      (fn [a]
                        (let [sid (swap! next-id inc)
                              code (:code a)]
                          (if (:detach a)
                            (do (swap! pending conj
                                       (future (let [o (run-script @tk-atom code)]
                                                 (swap! events conj {:script sid :out o}))))
                                (str "script " sid " detached"))
                            (run-script @tk-atom code)))))
        poll (mk-tool "Poll" "Wait for detached scripts; returns their output." {}
                      (fn [_]
                        (doseq [f @pending] @f)
                        (reset! pending [])
                        (let [evs @events]
                          (reset! events [])
                          (str/join "\n" (map #(str "script " (:script %) ": " (str/trim (:out %))) evs)))))
        add (mk-tool "add" "add two numbers" {:a {:type "number"} :b {:type "number"}}
                     (fn [a] (str (+ (:a a) (:b a)))))
        tk (new-tk repl poll add)
        _ (reset! tk-atom tk)
        js "const xs=await Promise.all([tools.add({a:1,b:2}),tools.add({a:10,b:20})]);log('sum',xs.join(','))"
        srv (mock [(fn [_] (call "c1" "REPL" {:code js}))
                   (fn [_] (call "c2" "REPL" {:code js :detach true}))
                   (fn [_] (call "c3" "Poll" {}))
                   (fn [_] (say "done"))] nil)
        seen-tools (atom nil)
        c (mk-client srv
            {:max-turns 8
             :hooks {:before-llm
                     (fn [{:keys [tools]}]
                       (let [keep (vec (remove #(= "add" (get-in % [:function :name])) tools))]
                         (reset! seen-tools (mapv #(get-in % [:function :name]) keep))
                         {:tools keep}))}})
        res (client/run c "add things" {:toolkit tk})]
    (doseq [m (:messages res)]
      (when (= "tool" (:role m)) (println "tool result:" (str/trim (str (:content m))))))
    (println "model-visible tools:" @seen-tools)
    (println "status" (:status res) "turns" (:turns res))
    (.stop srv 0)))

;; ---- spike 3: verify-retry + resume ---------------------------------------
(defn verify []
  (let [fails (atom 2) retries (atom 0)
        srv (mock [(fn [_] (say "first attempt")) (fn [_] (say "second attempt"))
                   (fn [_] (say "third attempt"))] nil)
        c (mk-client srv
            {:max-turns 10
             :hooks {:after-round
                     (fn [{:keys [final]}]
                       (when (and final (pos? @fails) (< @retries 3))
                         (swap! fails dec) (swap! retries inc)
                         {:inject [(str "verify failed (#" @retries "): tests red, fix and finish")]}))}})
        res (client/run c "do it" {:toolkit (new-tk)})]
    (println "verify-retry: status" (:status res) "turns" (:turns res) "retries" @retries "text" (:text res))
    (.stop srv 0))
  (let [loop-steps (conj (vec (for [i (range 6)] (fn [_] (call (str "t" i) "noop" {})))) (fn [_] (say "finished")))
        srv2 (mock loop-steps nil)
        noop (mk-tool "noop" "noop" {} (fn [_] "ok"))
        c2 (mk-client srv2 {:max-turns 3})
        tk (new-tk noop)
        r1 (client/ask c2 "long job" {:toolkit tk :id "job-1"})]
    (println "resume run1: status" (:status r1) "limit" (:limit r1) "turns" (:turns r1))
    (let [stored ((:get (:store c2)) "job-1")
          ids (set (for [m stored :when (= "tool" (:role m))] (str (:tool_call_id m))))
          dangling (count (for [m stored, t (:tool_calls m) :when (not (ids (str (:id t))))] t))]
      (println "stored msgs" (count stored) "dangling tool calls" dangling))
    (doseq [i [2 3]]
      (let [r (try (client/ask c2 "continue" {:toolkit tk :id "job-1"})
                   (catch Throwable e {:err (ex-message e)}))]
        (println "resume run" i ": status" (:status r) "turns" (:turns r) "err" (:err r) "text" (:text r))))
    (.stop srv2 0)))

(let [[which] *command-line-args*]
  (case which "freehand" (freehand) "codemode" (codemode) "verify" (verify))
  (shutdown-agents)
  (System/exit 0))
