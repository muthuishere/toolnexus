;; 10. HARNESS STYLES (SPEC 8D): freehand and codemode
;;
;; Two opt-in harness styles. A harness plugs a style onto YOUR client, toolkit,
;; hooks and system prompt (attach = client/with-harness):
;;   freehand  the model sees ONE tool, `bash`; your other tools are reached from the
;;             shell as `tn-tool list|help|call` (your hooks still gate every call, as
;;             <bash call id>.<n>); your hooks and prompt stay
;;   codemode  the model sees only `REPL` + `Poll`; your toolkit is reachable from
;;             the JavaScript as ops.<name>(args), output via print(...)
;;             (needs `node` or `bun` on PATH)
;; Both are trusted mode, hence :acknowledge-trusted true.
;;
;; Hermetic: an in-process :http-client plays an OpenAI-compatible model, so no
;; key and no network. The key below is a placeholder.
(ns examples.harness-styles
  (:require [clojure.string :as str]
            [koine.json :as json]
            [toolnexus.client :as client]
            [toolnexus.harness.codemode :as codemode]
            [toolnexus.harness.freehand :as freehand]
            [toolnexus.native :as native]
            [toolnexus.core :as core]))

(defn- say [t] {:role "assistant" :content t})
(defn- call [id nm args]
  {:role "assistant" :content nil
   :tool_calls [{:id id :type "function" :function {:name nm :arguments (json/write-str args)}}]})

(defn- fake-model
  "Client opts whose model replies with each of `script` in turn; every request
  body is recorded in `bodies`."
  [script bodies]
  (let [queue (atom script)]
    {:base-url "http://127.0.0.1:1" :style "openai" :model "m" :api-key "YOUR_KEY_HERE"
     :retries 0 :max-turns 6
     :http-client (fn [_u _h body]
                    (swap! bodies conj (if (string? body) (json/read-str body) body))
                    (let [msg (first @queue)]
                      (swap! queue #(vec (rest %)))
                      {:status 200
                       :body (json/write-str
                              {:choices [{:index 0 :message msg
                                          :finish_reason (if (:tool_calls msg) "tool_calls" "stop")}]
                               :usage {:prompt_tokens 1 :completion_tokens 1 :total_tokens 2}})}))}))

(defn- tool-result
  "Content of the last role=tool message the model was shown."
  [bodies]
  (->> (last @bodies) :messages (filter #(= "tool" (:role %))) last :content))

(defn- tool-names [req] (set (map #(get-in % [:function :name]) (:tools req))))

(defn -main [& _]
  (let [add (native/native-tool
             {:name "add" :description "Add two numbers."
              :input-schema {:type "object" :required ["a" "b"]
                             :properties {:a {:type "number"} :b {:type "number"}}}
              :run (fn [a] (str (+ (:a a) (:b a))))})
        tk  (core/build {:tools [add]})]

    ;; ---- 1. freehand on the host's client: one tool, bash; add is tn-tool call add ----
    ;; The host's :before-tool hook sees bash and the bridged add (id c1.1, parent c1);
    ;; the host's :system-prompt stays.
    (let [bodies   (atom [])
          host-saw (atom [])
          host-ids (atom [])
          host     (client/create-client
                    (assoc (fake-model [(call "c1" "bash" {:command "tn-tool call add '{\"a\":2,\"b\":3}'"}) (say "said 5")] bodies)
                           :system-prompt "HOST PROMPT: be brief."
                           :hooks {:before-tool (fn [ev] (swap! host-saw conj (:name ev)) (swap! host-ids conj (:id ev)) nil)}))
          fh       (freehand/attach host {:acknowledge-trusted true})
          r        (client/run fh "say hi" {:toolkit tk})
          sys      (:content (first (:messages (first @bodies))))]
      (println "freehand tools:" (pr-str (tool-names (first @bodies))))
      (println "freehand tool result:" (pr-str (tool-result bodies)))
      (println "freehand answer:" (:text r) "| host hook saw" (pr-str @host-saw))
      (assert (= #{"bash"} (tool-names (first @bodies))) "the model sees exactly one tool")
      (assert (str/includes? (tool-result bodies) "5") "the bridged add reached the model")
      (assert (= ["bash" "add"] @host-saw) "the host's before-tool hook observed bash and add")
      (assert (= ["c1" "c1.1"] @host-ids) "the bridged call id is <bash call id>.<n>")
      (assert (str/starts-with? sys "HOST PROMPT: be brief.") "the host's system prompt is kept")
      (assert (= "said 5" (:text r)))
      (client/close fh))

    ;; ---- 2. codemode on the host's client: REPL + Poll; add is ops.add inside scripts ----
    (let [bodies (atom [])
          host   (client/create-client
                  (fake-model [(call "c1" "REPL" {:code "print(await ops.add({a:2,b:3}))"})
                               (say "the sum is 5")] bodies))
          cm     (codemode/attach host {:acknowledge-trusted true})
          r      (client/run cm "add 2 and 3" {:toolkit tk})]
      (println "codemode tools:" (pr-str (tool-names (first @bodies))))
      (println "codemode tool result:" (pr-str (tool-result bodies)))
      (println "codemode answer:" (:text r))
      (assert (= #{"REPL" "Poll"} (tool-names (first @bodies))))
      (assert (str/includes? (tool-result bodies) "5") "the script's print reached the model")
      (assert (= "the sum is 5" (:text r)))
      (client/close cm)))
  (println "OK"))
