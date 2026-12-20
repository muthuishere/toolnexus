;; The host end of tn-tool (SPEC 8D "freehand"): a private 0700 directory holding the
;; tn-tool script and a request FIFO, a reader that serves one request line at a time,
;; and the dispatch of list / help / call onto the run's bridged tools. Port of
;; golang/harness/freehand/bridge.go. Transport is named pipes only: there is no
;; network listener, so nothing outside this machine's user can reach it.
;;
;; koine has no mkfifo and no non-blocking open, so the FIFO work is done by POSIX
;; tools through koine.process: a spawned "cat" holds the request FIFO open
;; read-write (so it never sees EOF between writers) and each reply is a spawned
;; "cat FILE > FIFO" that blocks until tn-tool opens its end, and is killed when the
;; bash command is cancelled, on Close after a grace, or after a few seconds for a
;; request that names no live command. Nothing here can hang Close.
(ns toolnexus.harness.freehand.bridge
  (:require [clojure.string :as str]
            [koine.codec :as codec]
            [koine.env :as env]
            [koine.fs :as fs]
            [koine.json :as json]
            [koine.process :as proc]
            [koine.text :as text]
            [koine.time :as ktime]
            [toolnexus.harness.freehand.base :as base]
            [toolnexus.mcp-crypto :as crypto]
            [toolnexus.tool :as tool]))

(def ^:private drain-window-ms 150)
(def ^:private close-grace-ms 2000)
(def ^:private orphan-reply-ms 5000)

(def closed-reply "tn-tool: bridge closed\n")

;; ---------------------------------------------------------------------------
;; the tool set of one run
;; ---------------------------------------------------------------------------

(defn tool-set
  "The bridged tools of one run: {:base toolkit :by-key {name tool} :names [sorted]}."
  [base-toolkit tools]
  (let [by-key (reduce (fn [m t] (if (contains? m (:name t)) m (assoc m (:name t) t))) {} tools)]
    {:base base-toolkit :by-key by-key :names (vec (text/sort-strings (keys by-key)))}))

;; ---------------------------------------------------------------------------
;; dispatch
;; ---------------------------------------------------------------------------

(defn- pending-of [result] (get-in result [:metadata :pending]))

(defn- closed? [b] @(:closed b))

(defn- cancelled?
  "A run's cancel token: an atom holding a truthy value, or a 0-arg fn."
  [token]
  (boolean (cond (nil? token) nil (fn? token) (token) :else @token)))

(defn- run-over?
  "The bash command that owns this request is over (cancelled, or the run returned)."
  [b run]
  (boolean (or (closed? b)
               (cancelled? (:cancel run))
               (some-> (:ended run) deref))))

(defn- part-lines
  "The announcement lines for a tool's saved non-text parts, appended after its text."
  [out run parts]
  (if (or (empty? parts) (nil? run) (nil? (:save run)))
    out
    (let [lines ((:save run) parts)]
      (if (empty? lines)
        out
        (str out (when (and (not= "" out) (not (str/ends-with? out "\n"))) "\n")
             (str/join "\n" lines) "\n")))))

(defn- call-tool
  "One bridged call, the way the loop runs a model tool call: before-tool (the host's
  permission gate: it may deny, answer or rewrite the args), execute (the tool's call
  id is <bash call id>.<n>), after-tool. Returns {:result r} | {:pending true} |
  {:hook-error msg} | {:error msg}."
  [b run t args]
  (let [id     (str (:parent run) "." (swap! (:seq b) inc))
        hooks  ((:hooks-fn b) run)
        before (:before-tool hooks)
        after  (:after-tool hooks)
        ev     (fn [m] (cond-> (assoc m :id id :parent-id (:parent run) :turn 0)
                         (:info run) (assoc :run (:info run))))]
    (try
      (let [ov (when before
                 (try (before (ev (cond-> {:name (:name t) :args args} (:hints t) (assoc :hints (:hints t)))))
                      (catch Throwable e (throw (ex-info (or (ex-message e) (str e)) {::hook true})))))]
        (if (:result ov)
          {:result (:result ov)}
          (let [args (or (:args ov) args)
                cur  (get-in run [:set :base :tools (:name t)])]
            (if-not (and cur (fn? (:execute cur)))
              {:result (tool/failure (str "Unknown tool: " (:name t)))}
              (let [cancel (fn [] (run-over? b run))
                    res    (try (if (:context? cur)
                                  ((:execute cur) (or args {}) {:call-id id :cancel cancel :run (:info run)})
                                  ((:execute cur) (or args {})))
                                (catch Throwable e
                                  (tool/failure (str "tool " (:name t) " panicked: " (or (ex-message e) (str e))))))]
                (cond
                  (pending-of res) {:pending true}
                  :else
                  (let [ov2 (when after
                              (try (after (ev {:name (:name t) :args args :result res}))
                                   (catch Throwable e (throw (ex-info (or (ex-message e) (str e)) {::hook true})))))]
                    {:result (or (:result ov2) res)})))))))
      (catch Throwable e
        (if (::hook (ex-data e))
          {:hook-error (ex-message e)}
          {:error (or (ex-message e) (str e))})))))

(defn- split-request
  "The script puts args last and its value raw (the model's text): split it off so a
  malformed value is reported as such and not as a bad request. [envelope-json raw-args has-args?]"
  [s]
  (let [i (str/index-of s ",\"args\":")]
    (if (and i (str/ends-with? s "}"))
      (let [start (+ i (count ",\"args\":"))]
        [(str (subs s 0 i) "}") (subs s start (dec (count s))) true])
      [s "" false])))

(defn dispatch
  "Run one request body; returns [run status output]. status is ok, err or exit N."
  [b body]
  (let [[s raw-args has-args?] (split-request (str body))
        env* (try (let [m (json/read-str s)] (when (map? m) m)) (catch Throwable _ nil))]
    (if (nil? env*)
      [nil "exit 2" (str base/usage-line "\n")]
      (let [g    (fn [k] (let [v (get env* k)] (if (string? v) v "")))
            op   (g :op) nm (g :name) token (g :run)]
        (if (closed? b)
          [nil "err" closed-reply]
          (let [run (get @(:runs b) token)]
            (if (nil? run)
              [nil "exit 2" "tn-tool: no tool bridge in this shell\n"]
              (let [set     (:set run)
                    unknown (fn [] [run "exit 2" (str "tn-tool: unknown tool " nm "\n")])]
                (case op
                  "list" [run "ok" (apply str (for [n (:names set) :when (str/starts-with? n nm)]
                                                (str n " - " (base/list-desc (:description (get (:by-key set) n))) "\n")))]
                  "help" (if-let [t (get (:by-key set) nm)]
                           [run "ok" (str (:name t) "\n" (:description t) "\n" (base/compact-json (:input-schema t)) "\n")]
                           (unknown))
                  "call" (if-let [t (get (:by-key set) nm)]
                           (let [parsed (if has-args?
                                          (try (let [v (json/read-str raw-args)]
                                                 (if (map? v) {:args v} {:bad "not a JSON object"}))
                                               (catch Throwable e {:bad (or (ex-message e) "invalid")}))
                                          {:args {}})]
                             (if (:bad parsed)
                               [run "exit 2" (str "tn-tool: invalid JSON arguments: " (:bad parsed) "\n")]
                               (let [r (call-tool b run t (:args parsed))]
                                 (cond
                                   (closed? b) [run "err" closed-reply]
                                   (:pending r) [run "exit 1" (str "tn-tool: " (:name t) " needs host input and cannot run from bash\n")]
                                   (:hook-error r) [run "exit 1" (str "tn-tool: hook error: " (:hook-error r) "\n")]
                                   (:error r) [run "err" (:error r)]
                                   :else (let [res (:result r)
                                               out (part-lines (str (:output res)) run (:parts res))]
                                           [run (if (:isError res) "err" "ok") out])))))
                           (unknown))
                  [run "exit 2" (str base/usage-line "\n")])))))))))

;; ---------------------------------------------------------------------------
;; the pipes
;; ---------------------------------------------------------------------------

(defn- sh! [argv] (proc/sh argv {:timeout-ms 15000}))

(defn- shq [s] (str "'" (str/replace (str s) "'" "'\\''") "'"))

(defn- in-dir?
  "Is p a direct child of the bridge dir with this name prefix?"
  [b p prefix]
  (let [p (str p) i (str/last-index-of p "/")]
    (and i (= (subs p 0 i) (:dir b)) (str/starts-with? (subs p (inc i)) prefix)
         (not (str/includes? (subs p (inc i)) "..")))))

(defn- reply!
  "Hand tn-tool its reply: the text goes to a file, and a spawned cat copies it into the
  reply FIFO as soon as tn-tool has opened it for reading. Gives up (and kills the cat,
  which could otherwise block forever on a killed tn-tool) when the command is over, a
  grace after Close, or after a few seconds for a request that names no live command."
  [b run reply-path text]
  (let [f     (str (:dir b) "/p." (crypto/rand-token 12))
        start (ktime/mono-ms)]
    (try
      (fs/write-file f text)
      (let [child (proc/spawn ["sh" "-c" "cat \"$2\" > \"$1\"" "sh" reply-path f])
            closed-at (atom nil)]
        (loop []
          (cond
            (not (proc/alive? child)) nil
            (and run (run-over? b run) (not (closed? b))) (proc/kill! child)
            (and (nil? run) (> (- (ktime/mono-ms) start) orphan-reply-ms)) (proc/kill! child)
            (closed? b) (do (when-not @closed-at (reset! closed-at (ktime/mono-ms)))
                            (if (> (- (ktime/mono-ms) @closed-at) close-grace-ms)
                              (proc/kill! child)
                              (do (ktime/sleep! 5) (recur))))
            :else (do (ktime/sleep! 3) (recur)))))
      (catch Throwable _ nil)
      (finally
        (try (fs/delete! f) (catch Throwable _ nil))
        (try (sh! ["rm" "-f" reply-path]) (catch Throwable _ nil))))))

(defn- handle!
  "Serve one request line: reply-fifo TAB base64-request, or reply-fifo TAB @file."
  [b line]
  (try
    (let [tab (str/index-of line "\t")]
      (when (and tab (in-dir? b (subs line 0 tab) "r."))
        (let [reply-path (subs line 0 tab)
              payload    (subs line (inc tab))
              body (try
                     (if (str/starts-with? payload "@")
                       (let [qp (subs payload 1)]
                         (if (and (in-dir? b qp "q.") (fs/exists? qp) (not (fs/directory? qp)))
                           (let [t (fs/read-file qp)] (try (fs/delete! qp) (catch Throwable _ nil)) t)
                           nil))
                       (codec/decode payload))
                     (catch Throwable _ nil))
              [run status out] (if (nil? body)
                                 [nil "exit 2" "tn-tool: bad request\n"]
                                 (dispatch b body))]
          (reply! b run reply-path (str status "\n" out)))))
    (catch Throwable _ nil)
    (finally (swap! (:handlers b) dec))))

(defn start!
  "Open a bridge: {:dir ...}. counter is the adapter's id counter (an atom), hooks-fn takes a
  run and returns the hooks a tn-tool call passes (or nil). Throws when the directory or
  the FIFO cannot be made."
  [counter hooks-fn]
  (let [dir0 (fs/temp-dir! "toolnexus-freehand-")
        dir  (str/replace (str dir0) #"/+" "/")
        dir  (if (and (> (count dir) 1) (str/ends-with? dir "/")) (subs dir 0 (dec (count dir))) dir)
        fail (fn [msg] (try (fs/delete-tree! dir) (catch Throwable _ nil))
               (throw (ex-info (str "toolnexus/freehand: " msg) {:toolnexus/error :bridge})))
        r1   (sh! ["chmod" "700" dir])]
    (when-not (zero? (or (:exit r1) 1)) (fail "cannot make the bridge directory private"))
    (fs/write-file (str dir "/tn-tool") base/tn-tool-script)
    (let [r2 (sh! ["chmod" "700" (str dir "/tn-tool")])
          r3 (sh! ["mkfifo" "-m" "600" (str dir "/req")])]
      (when-not (and (zero? (or (:exit r2) 1)) (zero? (or (:exit r3) 1)))
        (fail "mkfifo is not available")))
    (let [reader (proc/spawn ["sh" "-c" "exec 3<>\"$1\"; exec cat <&3" "sh" (str dir "/req")])
          b      {:dir dir :reader reader :closed (atom false) :runs (atom {}) :seq counter
                  :hooks-fn hooks-fn :handlers (atom 0) :reader-done (promise)}]
      (proc/run-async!
       (fn []
         (try
           (loop []
             (when-let [line (proc/read-line! reader)]
               (swap! (:handlers b) inc)
               (proc/run-async! (fn [] (handle! b line)))
               (recur)))
           (catch Throwable _ nil))
         (deliver (:reader-done b) true)))
      b)))

(defn enter!
  "Register one bash command; returns its token. run: {:set :parent :cancel :ended :save :info}."
  [b run]
  (let [token (crypto/rand-token 32)]
    (swap! (:runs b) assoc token run)
    token))

(defn leave! [b token] (swap! (:runs b) dissoc token) nil)

(defn close!
  "Cancel in-flight calls, replace the request FIFO with a symlink that cannot be opened
  (tn-tool/closed: a path through a regular file) so a tn-tool that has not opened req
  yet fails at once, read for a short window the lines already written (answered
  'bridge closed'), stop the reader, wait for every handler and remove the directory.
  Never blocks for long. Safe to call twice."
  [b]
  (when (compare-and-set! (:closed b) false true)
    (let [dir (:dir b)]
      (sh! ["sh" "-c" "ln -s tn-tool/closed \"$1/req.closed\" && mv -f \"$1/req.closed\" \"$1/req\" || rm -f \"$1/req\"" "sh" dir])
      (ktime/sleep! drain-window-ms)
      (try (proc/kill! (:reader b)) (catch Throwable _ nil))
      (deref (:reader-done b) 3000 nil)
      (let [deadline (+ (ktime/mono-ms) (+ close-grace-ms 3000))]
        (loop []
          (when (and (pos? @(:handlers b)) (< (ktime/mono-ms) deadline))
            (ktime/sleep! 5)
            (recur))))
      (loop [i 0]
        (when (< i 3)
          (let [r (sh! ["rm" "-rf" dir])]
            (when-not (zero? (or (:exit r) 1))
              (ktime/sleep! 10)
              (recur (inc i))))))))
  nil)
