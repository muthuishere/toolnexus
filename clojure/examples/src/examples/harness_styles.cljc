;; 10. HARNESS STYLES (SPEC 8D): freehand and codemode
;;
;; Two opt-in client styles that change what the model is given, not what the
;; library is:
;;   freehand  one `bash` tool plus `history` (the model prunes its own context)
;;   codemode  two tools, `REPL` + `Poll`; your toolkit is reachable from inside
;;             the JavaScript as tools.<name>(args)  (needs `node` on PATH)
;; Both are trusted mode, hence :acknowledge-trusted true.
;;
;; Hermetic: an in-process :http-client plays an OpenAI-compatible model, so no
;; key and no network. The key below is a placeholder.
(ns examples.harness-styles
  (:require [clojure.string :as str]
            [koine.json :as json]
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
  ;; ---- 1. freehand: bash + history ----
  (let [bodies (atom [])
        fh (freehand/create-client
            {:client (fake-model [(call "c1" "bash" {:command "echo hi"}) (say "said hi")] bodies)
             :acknowledge-trusted true})
        r  (freehand/run fh "say hi")]
    (println "freehand tools:" (pr-str (tool-names (first @bodies))))
    (println "freehand tool result:" (pr-str (tool-result bodies)))
    (println "freehand answer:" (:text r))
    (assert (= #{"bash" "history"} (tool-names (first @bodies))))
    (assert (str/includes? (tool-result bodies) "hi") "bash output reached the model")
    (assert (= "said hi" (:text r))))

  ;; ---- 2. codemode: REPL + Poll over a toolkit with one native tool ----
  (let [bodies (atom [])
        add  (native/native-tool
              {:name "add" :description "Add two numbers."
               :input-schema {:type "object" :required ["a" "b"]
                              :properties {:a {:type "number"} :b {:type "number"}}}
               :run (fn [a] (str (+ (:a a) (:b a))))})
        cm (codemode/create-client
            {:client (fake-model [(call "c1" "REPL" {:code "log(await tools.add({a:2,b:3}))"})
                                  (say "the sum is 5")] bodies)
             :tools (core/build {:tools [add]})
             :acknowledge-trusted true})
        r  (codemode/run cm "add 2 and 3")]
    (println "codemode tools:" (pr-str (tool-names (first @bodies))))
    (println "codemode tool result:" (pr-str (tool-result bodies)))
    (println "codemode answer:" (:text r))
    (assert (= #{"REPL" "Poll"} (tool-names (first @bodies))))
    (assert (str/includes? (tool-result bodies) "5") "the script's log reached the model")
    (assert (= "the sum is 5" (:text r))))
  (println "OK"))
