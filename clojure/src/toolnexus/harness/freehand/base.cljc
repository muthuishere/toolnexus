;; The pure pieces of the freehand harness (SPEC 8D "freehand"): the pinned texts, the
;; bash result composition, the number formats, the context block lines and the
;; small helpers every other freehand namespace shares. Port of the pure parts of
;; golang/harness/freehand (freehand.go, bash.go, contextblock.go, transcript.go).
;; No state, no I/O beyond the shell hash helper. Plain .cljc: one tree for the JVM
;; and cljgo, no reader conditionals.
(ns toolnexus.harness.freehand.base
  (:require [clojure.string :as str]
            [koine.codec :as codec]
            [koine.fs :as fs]
            [koine.json :as json]
            [koine.process :as proc]
            [koine.text :as text]
            [toolnexus.mcp-crypto :as crypto]))

;; ---------------------------------------------------------------------------
;; pinned texts (byte for byte; conformance/freehand/prompts.json)
;; ---------------------------------------------------------------------------

(def transcript-placeholder "{transcript_path}")

(def ^:private p1 "You are a coding agent running inside a minimal framework: one loop sends this conversation to you, runs the tool you call, and appends its result. Nothing else is decided for you. How you approach the task, how you use your context and when you stop are yours to manage; do the task as efficiently and accurately as you can.")
(def ^:private p2 "Tool: bash. Set timeout_s for a slow command; for a long job, start it detached and log to a file (nohup CMD > LOG 2>&1 &), then read the log later.")
(def ^:private p3 "Your context is the file {transcript_path}, written by the framework after every turn. You can edit it with bash to remove, shorten or reorganize anything; if the file changed, your version is what is sent next. Keep it small and relevant. To look at an image, add {\"type\":\"image\",\"url\":\"file:///path/to/image.png\"} as a part of an item in that file; you will see it on the next turn.")
(def ^:private p4 "After every turn the framework appends one line with the turn number, the context size, tokens and cost so far, and elapsed time. When the task is done, reply without calling a tool: that reply ends the task, so say what was produced and where.")

(def system-prompt
  "The pinned freehand system prompt. It never varies with the toolkit; {transcript_path} is replaced per run."
  (str p1 "\n\n" p2 "\n\n" p3 "\n\n" p4))

(def history-sentence
  "Added after the third paragraph with :keep-history-tool."
  "Your context is also yours to prune with the history tool: history drop=[call ids] stubs those tool results.")

(def system-prompt-with-history
  (str p1 "\n\n" p2 "\n\n" p3 "\n\n" history-sentence "\n\n" p4))

(def keep-tools-prompt
  "The :keep-tools prompt when :hide-other-builtins makes bash the only built-in tool (the 0.32 text)."
  "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with stubs. Work until the task is done, then answer briefly.")

(def keep-tools-adapter-prompt
  "The :keep-tools prompt: it ADDS bash and history to whatever else the host provides (the 0.32 text)."
  "You also have bash, for running shell commands, writing scripts and inspecting files (set timeout_seconds for slow commands). Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with short stubs. Work until the task is done, then answer briefly.")

(def bash-description
  "Run a shell command; returns its combined stdout and stderr, then a line [exit N, S.Ss] (or [killed after Ts timeout]). Set timeout_s for a slow command; for a long job run nohup CMD > LOG 2>&1 & and read LOG later.")

(def bash-legacy-description "Run a shell command; returns combined stdout/stderr.")

(def skills-header "Skills (read a skill's SKILL.md when a task matches):")
(def attachments-header "Attachments (files on disk, open them from bash):")

(def hooks-notice
  "toolnexus/freehand: calls made through tn-tool pass Options.Hooks or the hooks of the client the adapter is layered on; with neither they run ungated")

(def default-timeout-s 120)
(def default-tool-output-max-chars 40000)
(def default-image-max-bytes (* 20 1024 1024))

;; ---------------------------------------------------------------------------
;; numbers: C printf rounding (round half to even on the EXACT binary value)
;; ---------------------------------------------------------------------------

(defn- exact-split
  "A non-negative double as [N k] with x = N / 2^k exactly (N a bigint). Doubling is
  exact, so the loop stops at the first integral value."
  [x]
  (loop [v x k 0]
    (if (or (== v (double (long v))) (>= k 200))
      [(bigint (long v)) k]
      (recur (* v 2.0) (inc k)))))

(defn fmt-fixed
  "C's printf(\"%.<decimals>f\", x): the exact binary value of the double rounded to
  nearest, an exact tie to the EVEN neighbour. (The JVM's format rounds ties up, so it
  cannot be used: 0.25 -> \"0.2\" here, \"0.3\" there.) Pinned by the tie cases of
  conformance/freehand/bash_result.json and meter.json."
  [x decimals]
  (let [x (double x)]
    (cond
      (neg? x) (str "-" (fmt-fixed (- x) decimals))
      (>= x 1e15) (format (str "%." decimals "f") x)
      (< x 1e-30) (if (zero? decimals) "0" (str "0." (apply str (repeat decimals "0"))))
      :else
      (let [[n k] (exact-split x)
            d     (reduce *' 1N (repeat k 2N))
            scale (reduce *' 1N (repeat decimals 10N))
            num   (*' n scale)
            q     (quot num d)
            r2    (*' 2N (rem num d))
            q     (cond (> r2 d) (inc q)
                        (< r2 d) q
                        (even? q) q
                        :else (inc q))
            s     (str q)
            s     (if (<= (count s) decimals)
                    (str (apply str (repeat (- (inc decimals) (count s)) "0")) s)
                    s)]
        (if (zero? decimals)
          s
          (str (subs s 0 (- (count s) decimals)) "." (subs s (- (count s) decimals))))))))

(defn thousands
  "1234567 -> \"1,234,567\"."
  [n]
  (let [s   (str (long n))
        neg (str/starts-with? s "-")
        s   (if neg (subs s 1) s)
        out (loop [i (count s) acc ()]
              (if (<= i 3)
                (cons (subs s 0 i) acc)
                (recur (- i 3) (cons (subs s (- i 3) i) acc))))]
    (str (when neg "-") (str/join "," out))))

(defn human-tokens
  "The 0.32 (KeepTools) meter's token count: 1500 -> \"1.5k\", 900 -> \"900\"."
  [n]
  (if (>= n 1000)
    (str (let [s (fmt-fixed (/ (double n) 1000.0) 1)] (if (str/ends-with? s ".0") (subs s 0 (- (count s) 2)) s)) "k")
    (str n)))

(defn seconds-of-ms
  "time.Duration.Seconds() of ms milliseconds: float64(sec) + float64(nsec)/1e9."
  [ms]
  (let [ms (long ms)]
    (+ (double (quot ms 1000)) (/ (double (* (rem ms 1000) 1000000)) 1e9))))

(defn minutes-of-ms
  "time.Duration.Minutes() of ms milliseconds: float64(min) + float64(nsec)/(60*1e9)."
  [ms]
  (let [ns (* (long ms) 1000000)
        m  (quot ns 60000000000)]
    (+ (double m) (/ (double (rem ns 60000000000)) 6e10))))

;; ---------------------------------------------------------------------------
;; code points
;; ---------------------------------------------------------------------------

(defn- cp-index
  "The index, in the host's string units, just after the first n code points of s."
  [s n]
  (let [s (str s) len (count s)]
    (loop [i 0 c 0]
      (if (or (>= c n) (>= i len))
        i
        (let [ch (int (nth s i))]
          (recur (if (and (<= 0xD800 ch 0xDBFF) (< (inc i) len)
                          (<= 0xDC00 (int (nth s (inc i))) 0xDFFF))
                   (+ i 2)
                   (inc i))
                 (inc c)))))))

(defn cp-count "Code points in s (never UTF-16 units)." [s] (count (text/code-points s)))

(defn cp-take "The first n code points of s." [s n] (subs s 0 (cp-index s n)))

(defn cp-drop "s without its first n code points." [s n] (subs s (cp-index s n)))

;; ---------------------------------------------------------------------------
;; bash result
;; ---------------------------------------------------------------------------

(defn max-chars
  "ToolOutputMaxChars as a cap: nil/0 -> 40000, negative -> 0 (no cap)."
  [n]
  (let [n (long (or n 0))]
    (cond (neg? n) 0 (zero? n) default-tool-output-max-chars :else n)))

(defn cap-output
  "Keep the first limit/2 and the last limit-limit/2 code points of an output longer
  than limit (code points), with a marker naming the file that holds all of it.
  limit <= 0: no cap."
  [out limit file]
  (let [out (str out)]
    (if (<= limit 0)
      out
      (let [n (cp-count out)]
        (if (<= n limit)
          out
          (let [head (quot limit 2) tail (- limit head)
                file (if (str/blank? (str file)) "(not saved)" file)]
            (str (cp-take out head)
                 "\n…[" (- n limit) " chars truncated; full output: " file "]…\n"
                 (cp-drop out (- n tail)))))))))

(defn bash-result
  "The bash tool's result text: the output cut by the cap, exactly one newline after a
  non-empty body (so everything before the last newline is the output byte for byte),
  then the tail line [exit RC, S.Ss] or [killed after Ts timeout]."
  [out limit out-file timed-out? secs code elapsed-ms]
  (let [tail (if timed-out?
               (str "[killed after " secs "s timeout]")
               (str "[exit " code ", " (fmt-fixed (seconds-of-ms elapsed-ms) 1) "s]"))
        body (cap-output out limit out-file)]
    (str body (when-not (= "" body) "\n") tail)))

;; ---------------------------------------------------------------------------
;; the prompt
;; ---------------------------------------------------------------------------

(defn core-text
  "The text the prompt places: :prompt, else the pinned system prompt (with the
  history sentence under :keep-history-tool); :keep-tools uses the 0.32 texts."
  [{:keys [prompt keep-tools keep-history-tool hide-other-builtins]}]
  (cond
    (not (str/blank? (str prompt))) prompt
    (not keep-tools) (if keep-history-tool system-prompt-with-history system-prompt)
    hide-other-builtins keep-tools-prompt
    :else keep-tools-adapter-prompt))

(defn prompt-mode [o] (keyword (name (or (:prompt-mode o) :append))))

(defn compose-prompt
  "Adapter.Prompt: the core text joined to the host's prompt per :prompt-mode."
  [o base]
  (let [p (core-text o) base (or base "") mode (prompt-mode o)]
    (cond
      (or (= :replace mode) (= "" base)) p
      (= :prepend mode) (str p "\n\n" base)
      :else (str base "\n\n" p))))

(defn fill-path
  "Every {transcript_path} of system replaced by path (unchanged when path is empty)."
  [system path]
  (if (str/blank? (str path)) system (str/replace (str system) transcript-placeholder (str path))))


(defn- seg-at? [s i seg] (let [n (count seg)] (and (<= (+ i n) (count s)) (= seg (subs s i (+ i n))))))

(defn- match-tail
  "Match the remaining segments of a core text (each preceded by one transcript
  placeholder) at i: a placeholder is a run of non-newline characters, lazy unless it
  ends the text (then greedy to the end of the line). Returns the end index or nil."
  [s i segs]
  (if (empty? segs)
    i
    (let [seg (first segs) more (rest segs) len (count s)]
      (if (and (empty? more) (= "" seg))
        (loop [j i] (if (and (< j len) (not= \newline (nth s j))) (recur (inc j)) j))
        (loop [k i]
          (cond
            (and (seg-at? s k seg) (match-tail s (+ k (count seg)) more)) (match-tail s (+ k (count seg)) more)
            (and (< k len) (not= \newline (nth s k))) (recur (inc k))
            :else nil))))))

(defn rerender-path
  "system with the core text as rendered with ANY transcript path replaced by the core
  text rendered with path: a system message stored by an earlier run often names a
  private directory removed since. Unchanged when path is empty or core has no
  placeholder."
  [system core path]
  (let [system (str system)]
    (if (or (str/blank? (str path)) (not (str/includes? core transcript-placeholder)))
      system
      (let [segs (str/split core (re-pattern "\\{transcript_path\\}") -1)
            seg0 (first segs) rest-segs (rest segs)
            repl (fill-path core path)
            len  (count system)]
        (if (= "" seg0)
          system
          (loop [i 0 out []]
            (if (>= i len)
              (apply str out)
              (let [e (when (seg-at? system i seg0) (match-tail system (+ i (count seg0)) rest-segs))]
                (if (and e (> e i))
                  (recur e (conj out repl))
                  (recur (inc i) (conj out (nth system i))))))))))))

(defn swap-core
  "The :keep-tools fallback swap: the core text Prompt placed in system replaced by
  repl, per the rule for the prompt mode (prompts.json swap_core)."
  [system core repl mode]
  (let [mode (keyword (name (or mode :append)))
        n (count core)
        sl (count system)]
    (cond
      (= core repl) system
      (= system core) repl
      (and (= mode :prepend) (str/starts-with? system (str core "\n\n")))
      (str repl (subs system n))
      (and (not= mode :prepend) (str/ends-with? system (str "\n\n" core)))
      (str (subs system 0 (- sl n)) repl)
      :else
      (let [i (loop [j (- sl n)]
                (cond (neg? j) nil
                      (seg-at? system j core) j
                      :else (recur (dec j))))]
        (if i (str (subs system 0 i) repl (subs system (+ i n))) system)))))

;; ---------------------------------------------------------------------------
;; tn-tool listing, context block lines
;; ---------------------------------------------------------------------------

(defn tools-line
  "The context block's tools line: n bridged tools, from these MCP servers."
  [n servers]
  (str n " more tools are reachable from bash"
       (when (seq servers) (str " (" (str/join ", " servers) ")"))
       ": tn-tool list [PREFIX] to see them, tn-tool help NAME for one's input, tn-tool call NAME '<json>' to call one."))

(defn list-desc
  "One list line's description: the first line, trimmed, at most 120 code points and a
  '…' appended only when it was cut."
  [d]
  (let [first-line (first (str/split (str d) #"\n" 2))
        s (str/trim (or first-line ""))]
    (if (> (cp-count s) 120) (str (cp-take s 120) "…") s)))

(defn skill-lines
  "The context block's skill lines for skills ({:name :description :location :origin}),
  in code-point order of the name; a skill without a description is left out; a
  logical (data) skill or one with no file lists the tn-tool call that loads it."
  [skills]
  (vec (for [s (sort-by #(str (:name %)) text/compare-strings skills)
             :when (not (str/blank? (str (:description s))))]
         (let [where (if (or (= "logical" (:origin s)) (str/blank? (str (:location s))))
                       (str "tn-tool call skill '{\"name\":\"" (:name s) "\"}'")
                       (:location s))]
           (str "- " (:name s) ": " (:description s) " (" where ")")))))

;; ---------------------------------------------------------------------------
;; JSON helpers
;; ---------------------------------------------------------------------------

(defn compact-json
  "v as compact JSON with sorted keys and no HTML escaping; nil is {}."
  [v]
  (if (nil? v) "{}" (json/write-str v)))

(defn go-json
  "v as Go's json.Marshal writes it (the wire form of OpenAI tool-call arguments):
  compact, sorted keys, and < > & U+2028 U+2029 escaped."
  [v]
  (-> (json/write-str v)
      (str/replace "<" "\\u003c")
      (str/replace ">" "\\u003e")
      (str/replace "&" "\\u0026")
      (str/replace "\u2028" "\\u2028")
      (str/replace "\u2029" "\\u2029")))

;; ---------------------------------------------------------------------------
;; names, globs, mime
;; ---------------------------------------------------------------------------

(defn safe-dir-name
  "A conversation id as one directory name: unsafe characters become _; a changed,
  '.', '..' or over-long name gets a short hash suffix so distinct ids stay distinct."
  [id]
  (let [id (str id)
        s  (apply str (map (fn [c] (if (re-matches #"[A-Za-z0-9._-]" (str c)) c \_)) id))]
    (if (or (not= s id) (= s ".") (= s "..") (> (count s) 80))
      (let [h (subs (crypto/hex (crypto/sha256 id)) 0 8)
            s (if (> (count s) 60) (subs s 0 60) s)]
        (str s "-" h))
      s)))

(defn blob-ext
  "The extension a blob of this mime type gets."
  [mime]
  (case (str/lower-case (str mime))
    "image/png" "png"
    ("image/jpeg" "image/jpg") "jpg"
    "image/gif" "gif"
    "image/webp" "webp"
    "application/pdf" "pdf"
    ("audio/wav" "audio/x-wav" "audio/wave") "wav"
    ("audio/mpeg" "audio/mp3") "mp3"
    "text/plain" "txt"
    "bin"))

(defn image-mime
  "png, jpeg, gif or webp by magic bytes (head: a seq of byte values), else nil."
  [head]
  (let [b (vec (map #(bit-and (long %) 255) (take 12 head)))
        starts (fn [bs] (and (>= (count b) (count bs)) (= bs (subvec b 0 (count bs)))))
        ascii (fn [s] (mapv int s))]
    (cond
      (starts [0x89 0x50 0x4E 0x47 0x0D 0x0A 0x1A 0x0A]) "image/png"
      (starts [0xFF 0xD8 0xFF]) "image/jpeg"
      (or (starts (ascii "GIF87a")) (starts (ascii "GIF89a"))) "image/gif"
      (and (>= (count b) 12) (= (subvec b 0 4) (ascii "RIFF")) (= (subvec b 8 12) (ascii "WEBP"))) "image/webp"
      :else nil)))

(defn glob-match?
  "Go's path.Match for a pattern over a name without slashes: * ? [set] [^set] \\x."
  [pattern name]
  (let [p (vec (str pattern)) n (vec (str name))]
    (letfn [(set-match [pi ni]
              ;; pi is just after '['; returns [matched? next-pi] or nil when malformed
              (let [neg? (= \^ (get p pi))
                    pi   (if neg? (inc pi) pi)
                    c    (get n ni)]
                (loop [pi pi hit false first? true]
                  (cond
                    (>= pi (count p)) nil
                    (and (= \] (nth p pi)) (not first?)) [(not= neg? hit) (inc pi)]
                    :else
                    (let [lo (nth p pi)
                          [lo pi] (if (and (= \\ lo) (< (inc pi) (count p))) [(nth p (inc pi)) (+ pi 2)] [lo (inc pi)])
                          [hi pi] (if (and (= \- (get p pi)) (< (inc pi) (count p)) (not= \] (get p (inc pi))))
                                    (let [h (nth p (inc pi))]
                                      (if (and (= \\ h) (< (+ 2 pi) (count p))) [(nth p (+ 2 pi)) (+ pi 3)] [h (+ pi 2)]))
                                    [lo pi])]
                      (recur pi (or hit (<= (int lo) (int c) (int hi))) false))))))
            (m [pi ni]
              (cond
                (>= pi (count p)) (= ni (count n))
                :else
                (let [pc (nth p pi)]
                  (cond
                    (= \* pc) (loop [k ni] (cond (m (inc pi) k) true (< k (count n)) (recur (inc k)) :else false))
                    (>= ni (count n)) false
                    (= \? pc) (m (inc pi) (inc ni))
                    (= \[ pc) (let [r (set-match (inc pi) ni)] (and r (first r) (m (second r) (inc ni))))
                    (= \\ pc) (and (< (inc pi) (count p)) (= (nth p (inc pi)) (nth n ni)) (m (+ pi 2) (inc ni)))
                    :else (and (= pc (nth n ni)) (m (inc pi) (inc ni))))))) ]
      (boolean (m 0 0)))))

;; ---------------------------------------------------------------------------
;; hashing
;; ---------------------------------------------------------------------------

(defn byte-vals "A byte array (or seq of signed bytes) as unsigned values." [bs] (mapv #(bit-and (long %) 255) (seq bs)))

(defn sha256-hex-file
  "Hex SHA-256 of the file at path through the system tool (sha256sum, shasum or
  openssl), or nil when none is installed. Used for large blobs: the pure SHA-256
  is only fast enough for small data."
  [path]
  (let [r (proc/sh ["sh" "-c" "sha256sum \"$1\" 2>/dev/null || shasum -a 256 \"$1\" 2>/dev/null || openssl dgst -sha256 \"$1\" 2>/dev/null" "sh" (str path)]
                   {:timeout-ms 60000})]
    (when (= 0 (:exit r))
      (some->> (re-find #"[0-9a-f]{64}" (str (:out r)))))))

(defn sha256-hex-bytes
  "Hex SHA-256 of a byte array: the pure code up to 16 KiB, the system tool (through a
  temp file at tmp-dir) above that."
  [bs tmp-dir]
  (let [v (byte-vals bs)]
    (or (when (> (count v) 16384)
          (let [p (str tmp-dir "/.hash-" (crypto/rand-token 12))]
            (try (fs/write-bytes p bs) (sha256-hex-file p)
                 (catch Throwable _ nil)
                 (finally (try (fs/delete! p) (catch Throwable _ nil))))))
        (crypto/hex (crypto/sha256 v)))))

;; ---------------------------------------------------------------------------
;; the first-message context block
;; ---------------------------------------------------------------------------

(defn shell-base
  "The Environment line's shell: the program's base name."
  [shell]
  (let [s (str shell) i (str/last-index-of s "/")]
    (if i (subs s (inc i)) s)))

(defn environment-line
  "Environment: cwd C | OS O | shell S | date D [| git root G]."
  [{:keys [cwd os shell date git-root]}]
  (str "Environment: cwd " cwd " | OS " os " | shell " (shell-base shell) " | date " date
       (when-not (str/blank? (str git-root)) (str " | git root " git-root))))

(defn context-block
  "The text of the leading user item of a new transcript. info: {:cwd :os :shell :date
  :git-root :skills (lines) :bridged :servers}; attached: [{:blob :mimeType :name
  :bytes}] (blob names under state-dir/blobs)."
  [info state-dir attached]
  (str/join "\n"
            (concat
             [(environment-line info)]
             (when (seq (:skills info)) (cons skills-header (:skills info)))
             (when (pos? (long (or (:bridged info) 0))) [(tools-line (:bridged info) (:servers info))])
             (when (seq attached)
               (cons attachments-header
                     (for [p attached]
                       (str "- " state-dir "/blobs/" (:blob p) "  " (:mimeType p) "  " (:name p) "  " (:bytes p) " bytes")))))))

;; ---------------------------------------------------------------------------
;; the tn-tool script (conformance/freehand/tn_tool.json "script", byte for byte)
;; ---------------------------------------------------------------------------

(def usage-line "tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]")

(def tn-tool-script
  "The bridge command bash finds on PATH. POSIX sh; needs only mkfifo, cat, rm and
  base64. Protocol: it writes ONE line \"<reply fifo><TAB><base64(request json)>\" (or
  \"<TAB>@<file>\" for a request whose line would exceed 512 bytes) to $TOOLNEXUS_BRIDGE/req,
  then reads the reply fifo: a status line (ok, err or exit N), then the output bytes."
  "#!/bin/sh
# tn-tool: call a host tool from the shell. Written by toolnexus freehand; do not edit.
LC_ALL=C
export LC_ALL
usage() {
\tprintf '%s\\n' 'tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]' >&2
\texit 2
}
dir=${TOOLNEXUS_BRIDGE:-}
if [ -z \"$dir\" ] || [ ! -p \"$dir/req\" ]; then
\tprintf '%s\\n' 'tn-tool: no tool bridge in this shell' >&2
\texit 2
fi
parent=${TOOLNEXUS_CALL_ID:-}
case $parent in *[\\\"\\\\]*) parent= ;; esac
run=${TOOLNEXUS_RUN:-}
case $run in *[!0-9a-f]*) run= ;; esac
op=${1:-}
name=
case $op in
list) [ $# -le 2 ] || usage; name=${2:-} ;;
help) [ $# -eq 2 ] || usage; name=$2 ;;
call) { [ $# -eq 2 ] || [ $# -eq 3 ]; } || usage; name=$2 ;;
*) usage ;;
esac
if [ \"$op\" != list ] || [ -n \"$name\" ]; then
\tcase $name in
\t'' | *[!A-Za-z0-9_.:-]*)
\t\tprintf 'tn-tool: unknown tool %s\\n' \"$name\" >&2
\t\texit 2
\t\t;;
\tesac
fi
req='{\"op\":\"'$op'\",\"parent\":\"'$parent'\",\"run\":\"'$run'\"'
req=$req',\"name\":\"'$name'\"'
if [ \"$op\" = call ]; then
\targs=${3:-}
\t[ -n \"$args\" ] || args='{}'
\treq=$req',\"args\":'$args
fi
req=$req'}'
r=$dir/r.$$.1
q=
trap 'rm -f \"$r\" ${q:+\"$q\"}' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
rm -f \"$r\"
mkfifo -m 600 \"$r\" || exit 2
b=$(printf '%s' \"$req\" | base64) || exit 2
nl='
'
oifs=$IFS
IFS=$nl
set -f
set -- $b
IFS=
b=\"$*\"
IFS=$oifs
set +f
line=\"$r\t$b\"
# lengths are bytes (LC_ALL=C); a line of at most 512 bytes, newline included,
# is one atomic write on every PIPE_BUF (macOS 512, Linux 4096)
if [ ${#line} -gt 511 ]; then
\tq=$dir/q.$$.1
\t(umask 077 && printf '%s' \"$req\" >\"$q\") || exit 2
\tline=\"$r\t@$q\"
fi
printf '%s\\n' \"$line\" >\"$dir/req\" || exit 2
exec 3<\"$r\"
st=
IFS= read -r st <&3
case $st in
ok) cat <&3; code=0 ;;
err) cat <&3; code=1 ;;
'exit '*) cat <&3 >&2; code=${st#exit } ;;
*) printf '%s\\n' 'tn-tool: no reply from the host' >&2; code=2 ;;
esac
exec 3<&-
exit \"$code\"
")
