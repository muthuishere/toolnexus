;; SPEC 8D.2 - the codemode harness ADAPTER. Port of golang/harness/codemode/codemode_test.go.
;; Hermetic; needs node (the bun test also needs bun) and skips what is absent.
(ns toolnexus.codemode-adapter-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [koine.fs :as fs]
            [koine.process :as proc]
            [koine.time :as ktime]
            [toolnexus.coderuntime :as coderuntime]
            [toolnexus.coderuntime.ledger :as ledger]
            [toolnexus.harness :as harness]
            [toolnexus.harness.codemode :as codemode]
            [toolnexus.harnesstest :as harnesstest]
            [toolnexus.sysproc :as sys]
            [toolnexus.tool :as tool]))

(defn- host-toolkit []
  (tool/toolkit
   [(tool/tool {:name "read" :description "read a file\nsecond line"
                :input-schema {:type "object" :required ["path"] :properties {:path {:type "string"} :limit {:type "number"}}}
                :hints {:read-only true}
                :execute (fn [a] (tool/success (str "content:" (:path a))))})
    (tool/tool {:name "host_echo" :description "echo" :input-schema {:type "object"}
                :execute (fn [_] (tool/success "echoed"))})
    (tool/tool {:name "boom" :description "fails" :input-schema {:type "object"}
                :execute (fn [_] (tool/failure "it broke"))})]))

(defn- repl
  ([tk call-id code] (repl tk call-id code nil nil))
  ([tk call-id code extra cancel]
   (tool/execute tk "REPL" (merge {:code code} extra) {:call-id call-id :cancel cancel})))

(defn- poll [tk args] (tool/execute tk "Poll" args {:call-id "p" :cancel nil}))

(def ^:private opts {:runtime "node" :acknowledge-trusted true})

(defmacro ^:private with-adapter
  "Bind adapter-sym and tk-sym (the model-facing toolkit); close the adapter after."
  [bindings & body]
  (let [[a tk o] bindings]
  `(if-not (sys/which "node")
     (println "SKIP node not installed")
     (let [~a (codemode/new-adapter (merge opts {:state-dir (fs/temp-dir! "cm-state")} ~o))
           ~tk ((:tools ~a) (host-toolkit))]
       (try ~@body (finally ((:close ~a))))))))

(deftest harness-kit
  (when (sys/which "node")
    (harnesstest/run-kit {:new (fn [] (codemode/new-adapter (assoc opts :state-dir (fs/temp-dir! "cm-state"))))
                          :cancel-tool "REPL" :cancel-args {:code "await new Promise(() => {})"}})))

(deftest model-sees-only-repl-and-poll
  (with-adapter [a tk {}]
    (is (= ["Poll" "REPL"] (tool/tool-names tk)))
    (let [d (:description (get (:tools tk) "REPL"))]
      (is (str/includes? d "ops.read({path, limit?}) - read a file"))
      (is (not (str/includes? d "second line")) "only the first line of a description"))))

(deftest prompt-lists-ops-and-appends
  (when (sys/which "node")
    (let [a (codemode/new-adapter (assoc opts :state-dir (fs/temp-dir! "cm-state") :tools (host-toolkit)))
          p ((:prompt a) "HOST")]
      (try
        (is (str/starts-with? p "HOST\n\n"))
        (is (str/includes? p "ops.read({path, limit?})"))
        (is (str/includes? p "ops.host_echo("))
        (is (not (str/blank? ((:prompt a) ""))))
        (is (nil? ((:hooks a))) "codemode adds no hooks of its own")
        (is (nil? ((:client-overrides a))))
        (is (= {:max-turns 9} ((:client-overrides (codemode/new-adapter (assoc opts :state-dir (fs/temp-dir! "cm-state") :max-turns 9))))))
        (finally ((:close a)))))))

(deftest scope-persists-and-ops-work
  (with-adapter [a tk {}]
    (let [r (repl tk "c1" "const a = await ops.read({path:'/x'})\nprint('got', a)")]
      (is (= ["got content:/x" false] [(:output r) (:isError r)])))
    (is (= "CONTENT:/X" (:output (repl tk "c2" "a.toUpperCase()"))) "the scope persists")
    (is (= "caught it broke" (:output (repl tk "c3" "try { await ops.boom({}) } catch (e) { print('caught', e.message) }")))
        "a tool error surfaces as a catchable exception")
    (let [r (repl tk "c4" "await ops.raed({path:'x'})")]
      (is (true? (:isError r)))
      (is (str/includes? (:output r) "check failed"))
      (is (str/includes? (:output r) "did you mean read")))
    (let [r (repl tk "c5" "throw new Error('nope')")]
      (is (= ["error: nope" true] [(:output r) (:isError r)])))))

(deftest detach-and-poll
  (with-adapter [a tk {}]
    (let [r (repl tk "c1" "await new Promise(r => setTimeout(r, 300))\nprint('later')\n42" {:detach true} nil)]
      (is (str/includes? (:output r) "detached; call Poll")))
    (let [p (poll tk {})]
      (is (str/starts-with? (:output p) "script "))
      (is (str/ends-with? (:output p) "later\n42")))
    (is (= "(no pending events)" (:output (poll tk {}))))
    (testing "wait false peeks at a script still running"
      (repl tk "c2" "print('one')\nawait new Promise(r => setTimeout(r, 600))\nprint('two')" {:detach true} nil)
      (let [p (poll tk {:wait false})]
        (is (or (= "(no pending events)" (:output p)) (str/includes? (:output p) "(running)"))))
      (is (str/ends-with? (:output (poll tk {})) "two")))))

(defn- hook-log []
  (let [before (atom []) after (atom [])]
    {:before before :after after
     :hooks (fn [deny]
              {:before-tool (fn [ev] (swap! before conj ev)
                              (when (= deny (:name ev)) {:result {:output "denied by policy" :isError true}}))
               :after-tool (fn [ev] (swap! after conj ev)
                             {:result {:output (str (:output (:result ev)) "+after") :isError false}})})}))

(deftest inner-hooks-on
  (let [hl (hook-log)]
    (with-adapter [a tk {:inner-hooks true :hooks ((:hooks hl) "boom")}]
      (let [r (repl tk "call_7" "const a = await ops.read({path:'/p'})\nlet d = 'none'\ntry { await ops.boom({}) } catch (e) { d = e.message }\nprint(a, '|', d)")]
        (is (= "content:/p+after | denied by policy" (:output r)) "hooks rewrite results and gate"))
      (let [b @(:before hl) af @(:after hl)]
        (is (= 2 (count b)))
        (is (= ["read" "call_7" {:read-only true}] ((juxt :name :parent-id :hints) (first b))))
        (is (str/starts-with? (:id (first b)) "call_7."))
        (is (= 1 (count af)) "a denied call skips :after-tool")
        (is (= ["read" "call_7" (:id (first b))] ((juxt :name :parent-id :id) (first af))))))))

(deftest inner-hooks-off-by-default
  (let [hl (hook-log)]
    (with-adapter [a tk {:hooks ((:hooks hl) "")}]
      (is (= "content:/p" (:output (repl tk "call_1" "print(await ops.read({path:'/p'}))"))))
      (is (zero? (+ (count @(:before hl)) (count @(:after hl)))) "hooks fired with :inner-hooks off"))))

(deftest inner-hooks-args-rewrite
  (with-adapter [a tk {:inner-hooks true :hooks {:before-tool (fn [_] {:args {:path "/rewritten"}})}}]
    (is (= "content:/rewritten" (:output (repl tk "c" "await ops.read({path:'/orig'})"))))))

(deftest turn-cancel-and-session-recovery
  (with-adapter [a tk {:script-timeout-ms 400 :runtime-config {:watchdog-grace-ms 300 :reply-timeout-ms 1000}}]
    (let [token (atom nil)
          _ (proc/run-async! (fn [] (ktime/sleep! 150) (reset! token true)))
          r (repl tk "c1" "const keep = 3\nawait new Promise(() => {})" nil token)]
      (is (= ["[cancelled]" true] [(:output r) (:isError r)])))
    ;; a synchronous infinite loop: the host watchdog kills the child; the next call gets a fresh session
    (let [t0 (ktime/mono-ms)
          r  (repl tk "c2" "while(true){}")]
      (is (true? (:isError r)))
      (is (str/includes? (:output r) "timed out"))
      (is (str/includes? (:output r) "state was lost"))
      (is (< (- (ktime/mono-ms) t0) 10000) "the watchdog is quick"))
    (is (= "2" (:output (repl tk "c3" "1 + 1"))) "the session comes back")))

(deftest close-kills-children-and-is-idempotent
  (when (sys/which "node")
    (let [dir (fs/temp-dir! "cm-state")
          a   (codemode/new-adapter (assoc opts :state-dir dir))
          tk  ((:tools a) (host-toolkit))]
      (repl tk "c" "1")
      (let [l (ledger/list-procs dir)]
        (is (= 1 (count l)))
        (is (:childAlive (first l))))
      (is (nil? ((:close a))))
      (is (empty? (ledger/list-procs dir)) "the ledger is cleaned")
      (is (nil? ((:close a))) "idempotent")
      (let [r (repl tk "c" "1")]
        (is (true? (:isError r)))
        (is (str/includes? (:output r) "closed"))))))

(deftest creation-time-runtime-check
  (let [none {:look-path (fn [_] nil)}
        mk   (fn [rt] (try (codemode/new-adapter {:runtime rt :state-dir (fs/temp-dir! "cm-state") :acknowledge-trusted true
                                                  :runtime-config none})
                           nil (catch Throwable e e)))]
    (doseq [rt ["node" "bun" "auto" nil]]
      (is (coderuntime/runtime-unavailable? (mk rt)) (str "runtime " (pr-str rt) ": want a runtime-unavailable error at creation")))
    (testing "through the registry, so client creation fails before any script runs"
      (let [e (try (harness/lookup-harness "codemode" {:runtime "bun" :runtime-config none :acknowledge-trusted true :state-dir (fs/temp-dir! "cm-state")})
                   nil (catch Throwable e e))]
        (is (coderuntime/runtime-unavailable? e))
        (is (= "bun" (:runtime (ex-data e))))))
    (testing "too old"
      (let [e (try (codemode/new-adapter {:runtime "node" :acknowledge-trusted true :state-dir (fs/temp-dir! "cm-state")
                                          :runtime-config {:look-path (fn [s] (str "/x/" s)) :exec (fn [_ _] "v16.1.0")}})
                   nil (catch Throwable e e))]
        (is (coderuntime/runtime-unavailable? e :too-old))))))

(deftest registered-as-codemode
  (when (sys/which "node")
    (is (some #(= {:name "codemode" :api harness/harness-api} %) (harness/harnesses)))
    (let [h (harness/lookup-harness "codemode" (assoc opts :state-dir (fs/temp-dir! "cm-state")))]
      ((:close h)))))

(deftest bun-when-present
  (if-not (sys/which "bun")
    (println "SKIP bun not installed")
    (let [a (try (codemode/new-adapter {:runtime "bun" :state-dir (fs/temp-dir! "cm-state") :acknowledge-trusted true})
                 (catch Throwable e (when-not (coderuntime/runtime-unavailable? e) (throw e)) nil))]
      (when a
        (try
          (let [tk ((:tools a) (host-toolkit))]
            (is (= "content:/b" (:output (repl tk "c" "const x = await ops.read({path:'/b'})\nx"))))
            (is (= "bun" (:name (:runtime a)))))
          (finally ((:close a))))))))

(deftest op-set-changes-keep-the-session
  (with-adapter [a tk {}]
    (repl tk "c1" "const keep = 11")
    (let [tk2 ((:tools a) (tool/add-tools (host-toolkit)
                                          [(tool/tool {:name "extra" :description "x" :input-schema {:type "object"}
                                                       :execute (fn [_] (tool/success "extra!"))})]))]
      (is (= "11 extra!" (:output (repl tk2 "c2" "keep + ' ' + await ops.extra({})")))
          "a new operation is learned and the scope is kept"))))
