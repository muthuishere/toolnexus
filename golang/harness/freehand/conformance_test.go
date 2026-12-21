package freehand_test

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"

	"github.com/muthuishere/toolnexus/golang/harness/freehand"
)

// The conformance fixtures of the freehand harness (OpenSpec freehand-minimal-default
// task 3.8): conformance/freehand/*.json at the repo root. Every port reads the
// same files. Go generates them: run
//
//	go test -run Conformance ./harness/freehand/ -update
//
// (or FREEHAND_CONFORMANCE_UPDATE=1) to rewrite them from this implementation.
var confUpdate = flag.Bool("update", false, "rewrite conformance/freehand/*.json from the Go implementation")

type (
	M = map[string]any
	L = []any
)

type confCase struct {
	Name     string `json:"name"`
	Op       string `json:"op,omitempty"`
	Note     string `json:"note,omitempty"`
	Input    any    `json:"input"`
	Expected any    `json:"expected"`
}

type confDoc struct {
	File        string     `json:"file"`
	Description string     `json:"description"`
	Cases       []confCase `json:"cases"`
}

type confSuite struct {
	file, desc string
	run        func(op string, in map[string]any) (any, error)
	cases      []confCase
}

func b64(s string) string { return base64.StdEncoding.EncodeToString([]byte(s)) }

const (
	pngB64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg=="
)

func confDir(t *testing.T) string {
	t.Helper()
	d, err := filepath.Abs("../../../conformance/freehand")
	if err != nil {
		t.Fatal(err)
	}
	return d
}

func encodeDoc(d confDoc) []byte {
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	enc.SetIndent("", "  ")
	if err := enc.Encode(d); err != nil {
		panic(err)
	}
	return buf.Bytes()
}

func plain(t *testing.T, v any) any {
	t.Helper()
	b, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	var out any
	if err := json.Unmarshal(b, &out); err != nil {
		t.Fatal(err)
	}
	return out
}

func runCase(t *testing.T, s confSuite, c confCase) any {
	t.Helper()
	in, _ := plain(t, c.Input).(map[string]any)
	out, err := s.run(c.Op, in)
	if err != nil {
		t.Fatalf("%s/%s: %v", s.file, c.Name, err)
	}
	return plain(t, out)
}

func pretty(v any) string {
	b, _ := json.MarshalIndent(v, "", "  ")
	return string(b)
}

func runSuite(t *testing.T, s confSuite) {
	path := filepath.Join(confDir(t), s.file+".json")
	if *confUpdate || os.Getenv("FREEHAND_CONFORMANCE_UPDATE") == "1" {
		doc := confDoc{File: s.file + ".json", Description: s.desc}
		seen := map[string]bool{}
		for _, c := range s.cases {
			if seen[c.Name] {
				t.Fatalf("duplicate case name %q", c.Name)
			}
			seen[c.Name] = true
			c.Input = plain(t, c.Input)
			c.Expected = runCase(t, s, c)
			doc.Cases = append(doc.Cases, c)
		}
		if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(path, encodeDoc(doc), 0o644); err != nil {
			t.Fatal(err)
		}
		t.Logf("wrote %s (%d cases)", path, len(doc.Cases))
		return
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("%v (run with -update to create it)", err)
	}
	var doc confDoc
	if err := json.Unmarshal(raw, &doc); err != nil {
		t.Fatalf("%s: %v", path, err)
	}
	if len(doc.Cases) != len(s.cases) {
		t.Fatalf("%s has %d cases, the generator defines %d (run with -update)", s.file, len(doc.Cases), len(s.cases))
	}
	for i, c := range doc.Cases {
		if c.Name != s.cases[i].Name {
			t.Fatalf("%s case %d is %q, the generator defines %q (run with -update)", s.file, i, c.Name, s.cases[i].Name)
		}
	}
	for _, c := range doc.Cases {
		c := c
		t.Run(c.Name, func(t *testing.T) {
			got := runCase(t, s, c)
			if !reflect.DeepEqual(got, c.Expected) {
				t.Fatalf("golden mismatch\n--- golden\n%s\n--- Go\n%s", pretty(c.Expected), pretty(got))
			}
		})
	}
}

func TestConformance_Prompts(t *testing.T) {
	runSuite(t, confSuite{file: "prompts", desc: promptsDesc, run: func(op string, in map[string]any) (any, error) { return freehand.ConfPrompts(op, in) }, cases: promptCases()})
}

func TestConformance_ContextBlock(t *testing.T) {
	runSuite(t, confSuite{file: "context_block", desc: contextDesc, run: func(_ string, in map[string]any) (any, error) { return freehand.ConfContext(in) }, cases: contextCases()})
}

func TestConformance_BashResult(t *testing.T) {
	runSuite(t, confSuite{file: "bash_result", desc: bashDesc, run: func(op string, in map[string]any) (any, error) { return freehand.ConfBash(op, in) }, cases: bashCases()})
}

func TestConformance_TnTool(t *testing.T) {
	runSuite(t, confSuite{file: "tn_tool", desc: tnDesc, run: func(op string, in map[string]any) (any, error) { return freehand.ConfTnTool(op, in) }, cases: tnCases()})
}

func TestConformance_Transcript(t *testing.T) {
	runSuite(t, confSuite{file: "transcript", desc: transcriptDesc, run: func(_ string, in map[string]any) (any, error) { return freehand.ConfSession(in) }, cases: transcriptCases()})
}

func TestConformance_Meter(t *testing.T) {
	runSuite(t, confSuite{file: "meter", desc: meterDesc, run: func(op string, in map[string]any) (any, error) {
		if op == "keeptools_line" {
			return freehand.ConfKeepMeter(in)
		}
		return freehand.ConfSession(in)
	}, cases: meterCases()})
}

const (
	promptsDesc    = "Pinned prompt texts, tool definitions and prompt composition (SPEC 8D freehand, system prompt, one tool, history)."
	contextDesc    = "The first-message context block: facts about the run in, exact block text out (SPEC 8D freehand, first-message context block)."
	bashDesc       = "The bash tool result text (output, newline rule, tail line, middle cut) and, for op run, the real shell with the elapsed time masked."
	tnDesc         = "tn-tool: the sh script, request dispatch on the host side (status, output, exit code, stream), and the script's own early exits."
	transcriptDesc = "transcript.json sessions: provider messages in, items written and messages rendered out; model edits adopted, refused and rolled back."
	meterDesc      = "The meter line after each model call (default surface), and the 0.32 KeepTools meter."
)

// ---------------------------------------------------------------------------
// prompts.json

func promptCases() []confCase {
	var cs []confCase
	add := func(name, op string, in any) { cs = append(cs, confCase{Name: name, Op: op, Input: in}) }
	for _, n := range []string{"SystemPrompt", "SystemPromptWithHistory", "HistorySentence", "KeepToolsPrompt", "KeepToolsAdapterPrompt",
		"BashDescription", "BashLegacyDescription", "SkillsHeader", "AttachmentsHeader", "TranscriptPlaceholder", "HooksNotice"} {
		add("const "+n, "const", M{"name": n})
	}
	add("tools line without servers", "tools_line", M{"n": 3, "servers": L{}})
	add("tools line one server", "tools_line", M{"n": 1, "servers": L{"files"}})
	add("tools line several servers", "tools_line", M{"n": 12, "servers": L{"files", "github", "z-é"}})
	add("tools line zero tools", "tools_line", M{"n": 0, "servers": L{}})
	add("core text default", "core_text", M{})
	add("core text keep history tool", "core_text", M{"keepHistoryTool": true})
	add("core text custom prompt wins", "core_text", M{"prompt": "MINE {transcript_path}", "keepHistoryTool": true})
	add("core text KeepTools", "core_text", M{"keepTools": true})
	add("core text KeepTools hide other builtins", "core_text", M{"keepTools": true, "hideOtherBuiltins": true})
	add("core text KeepTools custom prompt", "core_text", M{"keepTools": true, "prompt": "MINE"})
	add("core text hideOtherBuiltins alone is ignored", "core_text", M{"hideOtherBuiltins": true})
	for _, mode := range []string{"", "append", "prepend", "replace"} {
		add("compose host prompt mode "+mode, "compose", M{"options": M{"promptMode": mode}, "base": "HOST PROMPT", "transcriptPath": "/state/transcript.json"})
		add("compose empty host prompt mode "+mode, "compose", M{"options": M{"promptMode": mode}, "base": "", "transcriptPath": "/state/transcript.json"})
	}
	add("compose without a transcript path leaves the placeholder", "compose", M{"options": M{}, "base": "HOST", "transcriptPath": ""})
	add("compose replaces the placeholder in the host prompt too", "compose", M{"options": M{}, "base": "see {transcript_path}", "transcriptPath": "/s/t.json"})
	add("compose custom prompt with placeholder", "compose", M{"options": M{"prompt": "ctx at {transcript_path}, twice {transcript_path}"}, "base": "H", "transcriptPath": "/s/t.json"})
	add("compose with history sentence", "compose", M{"options": M{"keepHistoryTool": true}, "base": "H", "transcriptPath": "/s/t.json"})
	add("compose KeepTools does not fill the placeholder", "compose", M{"options": M{"keepTools": true, "prompt": "P {transcript_path}"}, "base": "H", "transcriptPath": "/s/t.json"})
	add("compose KeepTools adapter prompt", "compose", M{"options": M{"keepTools": true}, "base": "H", "transcriptPath": "/s/t.json"})
	add("compose transcript path with a space", "compose", M{"options": M{}, "base": "", "transcriptPath": "/my dir/transcript.json"})
	add("swap_core same text", "swap_core", M{"system": "H\n\nA", "core": "A", "repl": "A", "mode": "append"})
	add("swap_core system is the core", "swap_core", M{"system": "A", "core": "A", "repl": "B", "mode": "append"})
	add("swap_core append suffix", "swap_core", M{"system": "H\n\nA", "core": "A", "repl": "B", "mode": "append"})
	add("swap_core prepend prefix", "swap_core", M{"system": "A\n\nH", "core": "A", "repl": "B", "mode": "prepend"})
	add("swap_core found in the middle", "swap_core", M{"system": "H\n\nA\n\nTAIL", "core": "A", "repl": "B", "mode": "append"})
	add("swap_core last occurrence wins", "swap_core", M{"system": "A and A", "core": "A", "repl": "B", "mode": "append"})
	add("swap_core not found", "swap_core", M{"system": "H", "core": "A", "repl": "B", "mode": "append"})
	for _, n := range []string{"bash", "history", "bash_keeptools"} {
		add("tool definition "+n, "tool_definition", M{"name": n})
	}
	add("history tool drop", "history_tool", M{"args": M{"drop": L{"call_1", "call_2"}}})
	add("history tool drop trims and skips blanks", "history_tool", M{"args": M{"drop": L{" call_1 ", "", "  "}}})
	add("history tool empty", "history_tool", M{"args": M{}})
	add("history tool empty drop", "history_tool", M{"args": M{"drop": L{}}})
	add("history tool prune", "history_tool", M{"args": M{"prune": true}})
	add("history tool drop and prune", "history_tool", M{"args": M{"drop": L{"a"}, "prune": true}})
	add("history stub", "history_stub", M{"id": "call_9"})
	return cs
}

// ---------------------------------------------------------------------------
// context_block.json

func ctxIn(over M) M {
	in := M{"cwd": "/work/proj", "os": "linux", "shell": "bash", "date": "2026-03-04", "gitRoot": "/work/proj", "stateDir": "/state",
		"skills": L{}, "bridgedTools": 0, "servers": L{}, "attachments": L{}}
	for k, v := range over {
		in[k] = v
	}
	return in
}

func skill(name, desc, loc, origin string) M {
	return M{"name": name, "description": desc, "location": loc, "origin": origin}
}

func contextCases() []confCase {
	var cs []confCase
	add := func(name string, in M) { cs = append(cs, confCase{Name: name, Input: in}) }
	add("environment line only, no git root", ctxIn(M{"gitRoot": ""}))
	add("environment line with git root", ctxIn(M{}))
	add("macOS style environment, zsh by full path", ctxIn(M{"os": "darwin", "shell": "/bin/zsh", "date": "2026-12-31", "cwd": "/Users/u/proj dir"}))
	add("shell program with directories", ctxIn(M{"shell": "/usr/local/bin/bash"}))
	add("tools line without servers", ctxIn(M{"bridgedTools": 4}))
	add("tools line with one server", ctxIn(M{"bridgedTools": 7, "servers": L{"files"}}))
	add("tools line with several servers", ctxIn(M{"bridgedTools": 9, "servers": L{"files", "github", "slack"}}))
	add("skills file based and data skill", ctxIn(M{"bridgedTools": 3, "skills": L{
		skill("hello-world", "A tiny example skill.", "/skills/hello-world/SKILL.md", "fs"),
		skill("data-skill", "Defined as data.", "skill://data-skill/", "logical"),
	}}))
	add("data skill with no location", ctxIn(M{"bridgedTools": 2, "skills": L{skill("inline", "No file.", "", "")}}))
	add("skills sorted by code point, undescribed skill left out", ctxIn(M{"bridgedTools": 6, "skills": L{
		skill("beta", "second", "/s/beta/SKILL.md", "fs"),
		skill("Zed", "capital sorts first", "/s/Zed/SKILL.md", "fs"),
		skill("alpha", "first lowercase", "/s/alpha/SKILL.md", "fs"),
		skill("quiet", "", "/s/quiet/SKILL.md", "fs"),
		skill("été", "accented sorts after ascii", "/s/ete/SKILL.md", "fs"),
	}}))
	add("attachments", ctxIn(M{"attachments": L{
		M{"blob": "abc123.png", "mimeType": "image/png", "name": "shot.png", "bytes": 1024},
		M{"blob": "def456.pdf", "mimeType": "application/pdf", "name": "spec.pdf", "bytes": 52},
	}}))
	add("attachment without a name", ctxIn(M{"attachments": L{M{"blob": "abc123.png", "mimeType": "image/png", "name": "", "bytes": 7}}}))
	add("everything", ctxIn(M{"bridgedTools": 5, "servers": L{"files", "github"}, "skills": L{skill("hello-world", "A tiny example skill.", "/skills/hello-world/SKILL.md", "fs")},
		"attachments": L{M{"blob": "abc123.png", "mimeType": "image/png", "name": "shot.png", "bytes": 1024}}}))
	return cs
}

// ---------------------------------------------------------------------------
// bash_result.json

func bashIn(over M) M {
	in := M{"output": "", "exitCode": 0, "elapsedMs": 0, "timedOut": false, "timeoutSeconds": 120, "toolOutputMaxChars": 0, "outputFile": "/state/outputs/t001_c1.txt"}
	for k, v := range over {
		in[k] = v
	}
	return in
}

func bashCases() []confCase {
	var cs []confCase
	res := func(name string, over M) { cs = append(cs, confCase{Name: name, Op: "result", Input: bashIn(over)}) }
	res("empty output", M{})
	res("output ending in a newline", M{"output": "hi\n"})
	res("output without a trailing newline", M{"output": "hi"})
	res("output ending in two newlines", M{"output": "a\n\n"})
	res("only a newline", M{"output": "\n"})
	res("multi-line output", M{"output": "one\ntwo\nthree\n"})
	res("non-zero exit", M{"output": "boom\n", "exitCode": 3, "elapsedMs": 1234})
	res("exit -1", M{"output": "", "exitCode": -1, "elapsedMs": 40})
	res("exit 127", M{"output": "sh: nope: not found\n", "exitCode": 127, "elapsedMs": 12})
	res("elapsed 0.25 s is an exact tie, rounds to even", M{"output": "x\n", "elapsedMs": 250})
	res("elapsed 1.25 s is an exact tie, rounds to even", M{"output": "x\n", "elapsedMs": 1250})
	res("elapsed 0.75 s is an exact tie, rounds to even", M{"output": "x\n", "elapsedMs": 750})
	res("elapsed 0.05 s", M{"output": "x\n", "elapsedMs": 50})
	res("elapsed 0.04 s", M{"output": "x\n", "elapsedMs": 40})
	res("elapsed 59.96 s", M{"output": "x\n", "elapsedMs": 59960})
	res("elapsed 125 s", M{"output": "x\n", "elapsedMs": 125000})
	res("timeout with output", M{"output": "partial\n", "timedOut": true, "timeoutSeconds": 5, "exitCode": -1, "elapsedMs": 5002})
	res("timeout without output", M{"output": "", "timedOut": true, "timeoutSeconds": 1, "exitCode": -1})
	res("timeout default seconds", M{"output": "x", "timedOut": true, "timeoutSeconds": 120, "exitCode": -1})
	res("cap 10, exactly 10 code points is kept", M{"output": "0123456789", "toolOutputMaxChars": 10})
	res("cap 10, 11 code points is cut", M{"output": "0123456789A", "toolOutputMaxChars": 10})
	res("cap 10, 16 code points", M{"output": "0123456789ABCDEF", "toolOutputMaxChars": 10})
	res("cap 5 is odd: head 2, tail 3", M{"output": "abcdefghij", "toolOutputMaxChars": 5})
	res("cap 1: head 0, tail 1", M{"output": "abcdef", "toolOutputMaxChars": 1})
	res("cap 10 keeps a final newline of the output", M{"output": "0123456789ABCDEF\n", "toolOutputMaxChars": 10})
	res("cap counts code points, not bytes or UTF-16 units", M{"output": "héllo wörld 日本語🙂", "toolOutputMaxChars": 6})
	res("cap 4 on astral characters", M{"output": "🙂🙃🙂🙃🙂🙃", "toolOutputMaxChars": 4})
	res("cap 4, 4 astral characters are kept", M{"output": "🙂🙃🙂🙃", "toolOutputMaxChars": 4})
	res("cut without an output file says not saved", M{"output": "0123456789ABCDEF", "toolOutputMaxChars": 10, "outputFile": ""})
	res("cut with a timeout tail", M{"output": "0123456789ABCDEF", "toolOutputMaxChars": 10, "timedOut": true, "timeoutSeconds": 3})
	res("negative cap means no cap", M{"output": "0123456789ABCDEF0123456789ABCDEF", "toolOutputMaxChars": -1})
	res("negative cap, any negative value", M{"output": "0123456789ABCDEF", "toolOutputMaxChars": -100})
	res("default cap 40000 cuts 40001 code points", M{"outputRepeat": M{"text": "abcdefghij", "count": 4000, "suffix": "Z"}, "toolOutputMaxChars": 0})
	res("explicit cap 40000 equals the default", M{"outputRepeat": M{"text": "abcdefghij", "count": 4000, "suffix": "Z"}, "toolOutputMaxChars": 40000})
	res("default cap keeps 40000 code points", M{"outputRepeat": M{"text": "abcdefghij", "count": 4000}, "toolOutputMaxChars": 0})
	cs = append(cs, confCase{Name: "output file names", Op: "output_file", Input: M{"turns": L{0, 0, 1, 1, 1, 12, 999, 1000, 1, 1}},
		Note: "turn zero-padded to 3 digits, K = the call's index within its turn from 1; the counter restarts when the turn changes"})
	run := func(name string, in M, note string) {
		cs = append(cs, confCase{Name: name, Op: "run", Input: in, Note: note})
	}
	run("run echo", M{"args": M{"command": "echo hi"}}, "real shell (sh -c); the elapsed seconds are masked as <S>")
	run("run printf without newline", M{"args": M{"command": "printf abc"}}, "")
	run("run silent command", M{"args": M{"command": "true"}}, "")
	run("run exit code", M{"args": M{"command": "echo oops; exit 3"}}, "")
	run("run stdout then stderr are combined", M{"args": M{"command": "echo out; echo err 1>&2"}}, "")
	run("run cut by the cap, output not saved", M{"args": M{"command": "printf 0123456789ABCDEF"}, "toolOutputMaxChars": 10}, "no run state: the marker names (not saved)")
	run("run timeout_s kills the command", M{"args": M{"command": "exec sleep 5", "timeout_s": 1}}, "takes 1 s")
	run("run timeout_seconds is accepted", M{"args": M{"command": "exec sleep 5", "timeout_seconds": 1}}, "takes 1 s")
	run("run timeout_s wins over timeout_seconds", M{"args": M{"command": "exec sleep 5", "timeout_s": 1, "timeout_seconds": 100}}, "takes 1 s")
	run("run killed by SIGKILL reports 128+9", M{"args": M{"command": "kill -KILL $$"}}, "a signal that ends the shell itself is 128+N in every port, the code a shell reports for a killed child")
	run("run killed by SIGTERM reports 128+15", M{"args": M{"command": "kill -TERM $$"}}, "")
	run("run default timeout from options", M{"args": M{"command": "exec sleep 5"}, "defaultTimeoutS": 1}, "takes 1 s")
	return cs
}

// ---------------------------------------------------------------------------
// tn_tool.json

var tnTools = L{
	M{"name": "alpha", "description": "Alpha tool\nSecond line is not listed", "inputSchema": M{"type": "object", "required": L{"q"}, "properties": M{"q": M{"type": "string", "description": "a <b> & c"}}}, "result": M{"output": "alpha-ok"}},
	M{"name": "beta_err", "description": "  Fails  ", "inputSchema": M{"type": "object"}, "result": M{"output": "boom", "isError": true}},
	M{"name": "files_read_file", "description": "Read a file.", "inputSchema": M{"type": "object", "properties": M{"path": M{"type": "string"}}}, "source": "mcp", "result": M{"echoArgs": true}},
	M{"name": "files_list", "description": strings.Repeat("é", 125) + " tail", "result": M{"output": "x"}},
	M{"name": "files_exact", "description": strings.Repeat("a", 120), "result": M{"output": "x"}},
	M{"name": "noschema", "description": "", "result": M{"output": ""}},
	M{"name": "Zed", "description": "Upper case sorts before lower case", "result": M{"output": "z"}},
	M{"name": "pend", "description": "Needs a human", "result": M{"pending": true}},
	M{"name": "bad", "description": "Panics", "result": M{"panic": true}},
	M{"name": "id", "description": "Returns its call id", "result": M{"echoCallId": true}},
	M{"name": "img", "description": "Returns text and an image", "result": M{"output": "caption", "parts": L{M{"type": "image", "mimeType": "image/png", "name": "p.png", "dataBase64": b64("fake-png-bytes")}}}},
	M{"name": "img_nl", "description": "Text ends in a newline, two parts", "result": M{"output": "caption\n", "parts": L{
		M{"type": "image", "mimeType": "image/png", "name": "p.png", "dataBase64": b64("fake-png-bytes")},
		M{"type": "audio", "mimeType": "audio/wav", "name": "a.wav", "dataBase64": b64("fake-wav")}}}},
	M{"name": "img_only", "description": "Parts without text", "result": M{"output": "", "parts": L{M{"type": "image", "mimeType": "image/png", "dataBase64": b64("x")}}}},
}

func tnIn(over M) M {
	in := M{"tools": tnTools, "parent": "bash-call-1", "request": M{"op": "list", "name": ""}}
	for k, v := range over {
		in[k] = v
	}
	return in
}

func tnReq(op, name string, args any) M {
	r := M{"op": op, "name": name}
	if args != nil {
		r["args"] = args
	}
	return r
}

func tnCases() []confCase {
	var cs []confCase
	add := func(name, op string, in M, note string) {
		cs = append(cs, confCase{Name: name, Op: op, Input: in, Note: note})
	}
	add("the tn-tool script, byte for byte", "script", M{}, "")
	add("usage line", "usage", M{}, "")
	for _, d := range []struct{ n, d string }{{"empty", ""}, {"short", "Read a file."}, {"first line only", "Line one\nLine two"}, {"trimmed", "   padded   \nx"},
		{"leading blank line", "\nsecond"}, {"exactly 120 code points", strings.Repeat("a", 120)}, {"121 code points", strings.Repeat("a", 121)},
		{"multibyte 121 code points", strings.Repeat("é", 120) + "日"}, {"astral 121 code points", strings.Repeat("🙂", 121)}} {
		add("list_desc "+d.n, "list_desc", M{"description": d.d}, "")
	}
	disp := func(name string, over M, note string) { add(name, "dispatch", tnIn(over), note) }
	disp("list all, sorted by code point", M{"request": tnReq("list", "", nil)}, "")
	disp("list with a prefix", M{"request": tnReq("list", "files_", nil)}, "")
	disp("list with a prefix matching nothing", M{"request": tnReq("list", "zzz", nil)}, "ok with empty output, exit 0")
	disp("list prefix is case sensitive", M{"request": tnReq("list", "z", nil)}, "")
	disp("list prefix Z", M{"request": tnReq("list", "Z", nil)}, "")
	disp("help prints name, description and compact sorted schema", M{"request": tnReq("help", "alpha", nil)}, "html characters are not escaped")
	disp("help without a schema prints {}", M{"request": tnReq("help", "noschema", nil)}, "")
	disp("help with a multi-line description", M{"request": tnReq("help", "files_list", nil)}, "")
	disp("help unknown tool", M{"request": tnReq("help", "nope", nil)}, "")
	disp("call ok", M{"request": tnReq("call", "alpha", `{"q":"x"}`)}, "")
	disp("call without args runs with {}", M{"request": tnReq("call", "files_read_file", nil)}, "args are echoed as compact sorted-key JSON")
	disp("call with args, echoed with sorted keys", M{"request": tnReq("call", "files_read_file", `{"path":"a.txt","n":"1","b":{"z":"1","a":"2"}}`)}, "")
	disp("call error result", M{"request": tnReq("call", "beta_err", "{}")}, "status err: stdout, exit 1")
	disp("call unknown tool", M{"request": tnReq("call", "nope", "{}")}, "")
	disp("call invalid JSON arguments", M{"request": tnReq("call", "alpha", "{bad")}, "the reason text is implementation defined: compare the prefix tn-tool: invalid JSON arguments:  and the final newline")
	disp("call arguments that are an array", M{"request": tnReq("call", "alpha", "[1]")}, "")
	disp("call arguments null", M{"request": tnReq("call", "alpha", "null")}, "")
	disp("call arguments a string", M{"request": tnReq("call", "alpha", `"x"`)}, "")
	disp("call suspension", M{"request": tnReq("call", "pend", "{}")}, "")
	disp("call panicking tool", M{"request": tnReq("call", "bad", "{}")}, "")
	disp("call id is parent.n", M{"request": tnReq("call", "id", "{}"), "parent": "p9"}, "")
	disp("BeforeTool sees name, id, parent and args", M{"request": tnReq("call", "alpha", `{"q":"1"}`), "hooks": M{"beforeTool": M{"describe": true}}, "parent": "bash-call-7"}, "")
	disp("BeforeTool denies with a result", M{"request": tnReq("call", "alpha", "{}"), "hooks": M{"beforeTool": M{"result": M{"output": "denied by policy", "isError": true}}}}, "")
	disp("BeforeTool answers with a non-error result", M{"request": tnReq("call", "alpha", "{}"), "hooks": M{"beforeTool": M{"result": M{"output": "cached"}}}}, "")
	disp("BeforeTool rewrites the args", M{"request": tnReq("call", "files_read_file", `{"path":"a"}`), "hooks": M{"beforeTool": M{"args": M{"path": "rewritten"}}}}, "")
	disp("BeforeTool error is non-fatal", M{"request": tnReq("call", "alpha", "{}"), "hooks": M{"beforeTool": M{"error": "no way"}}}, "")
	disp("AfterTool error is non-fatal", M{"request": tnReq("call", "alpha", "{}"), "hooks": M{"afterTool": M{"error": "audit down"}}}, "")
	disp("AfterTool replaces the output", M{"request": tnReq("call", "alpha", "{}"), "hooks": M{"afterTool": M{"output": "redacted"}}}, "")
	disp("a suspension skips AfterTool", M{"request": tnReq("call", "pend", "{}"), "hooks": M{"afterTool": M{"error": "never reached"}}}, "")
	disp("non-text parts are saved and announced after the text", M{"request": tnReq("call", "img", "{}")}, "{STATE} is the run's state directory; the blob name is the sha256 hex of the bytes plus the extension of the mime type")
	disp("announcement follows text that already ends in a newline", M{"request": tnReq("call", "img_nl", "{}")}, "")
	disp("parts without text", M{"request": tnReq("call", "img_only", "{}")}, "")
	disp("bridge closed, call", M{"request": tnReq("call", "alpha", "{}"), "bridgeClosed": true}, "status err, exit 1, text tn-tool: bridge closed")
	disp("bridge closed, list", M{"request": tnReq("list", "", nil), "bridgeClosed": true}, "")
	disp("run token not registered", M{"request": M{"op": "list", "name": "", "run": "ffff"}}, "")
	disp("unknown op", M{"request": tnReq("frob", "", nil)}, "")
	disp("request that is not JSON", M{"bodyRaw": "not json"}, "")
	disp("request with an empty body object", M{"bodyRaw": "{}"}, "no run token: unregistered")
	disp("call name with a dot, colon and dash resolves like any name", M{"request": tnReq("call", "a.b:c-d", "{}")}, "")
	sr := func(name string, in M, note string) { add(name, "script_run", in, note) }
	sr("script: no bridge in the environment", M{"bridge": "none", "args": L{"list"}}, "script level: never reaches the host. stderr, exit 2")
	sr("script: bridge dir without a request pipe", M{"bridge": "nofifo", "args": L{"list"}}, "")
	sr("script: no arguments", M{"bridge": "fifo", "args": L{}}, "")
	sr("script: unknown subcommand", M{"bridge": "fifo", "args": L{"frob"}}, "")
	sr("script: list with two prefixes", M{"bridge": "fifo", "args": L{"list", "a", "b"}}, "")
	sr("script: help without a name", M{"bridge": "fifo", "args": L{"help"}}, "")
	sr("script: help with two names", M{"bridge": "fifo", "args": L{"help", "a", "b"}}, "")
	sr("script: call without a name", M{"bridge": "fifo", "args": L{"call"}}, "")
	sr("script: call with too many arguments", M{"bridge": "fifo", "args": L{"call", "a", "{}", "x"}}, "")
	sr("script: tool name with a space", M{"bridge": "fifo", "args": L{"call", "a b", "{}"}}, "")
	sr("script: tool name with a slash", M{"bridge": "fifo", "args": L{"help", "a/b"}}, "")
	sr("script: tool name with a quote", M{"bridge": "fifo", "args": L{"call", "a\"b"}}, "")
	sr("script: empty tool name for call", M{"bridge": "fifo", "args": L{"call", ""}}, "")
	sr("script: list prefix with a bad character", M{"bridge": "fifo", "args": L{"list", "a b"}}, "")
	return cs
}

// ---------------------------------------------------------------------------
// transcript.json

func userMsg(s string) M { return M{"role": "user", "content": s} }
func sysMsg(s string) M  { return M{"role": "system", "content": s} }
func oaCall(id, name, args string) M {
	return M{"role": "assistant", "content": "", "tool_calls": L{M{"id": id, "type": "function", "function": M{"name": name, "arguments": args}}}}
}
func oaTool(id, content string) M { return M{"role": "tool", "tool_call_id": id, "content": content} }

func session(style string, over M, steps ...M) M {
	in := M{"style": style, "context": M{"os": "linux", "shell": "bash", "date": "2026-03-04", "gitRoot": "/repo", "skills": L{}, "bridgedTools": 0, "servers": L{}},
		"options": M{"cost": true, "contextWindow": 200000}, "steps": steps}
	for k, v := range over {
		in[k] = v
	}
	return in
}

func syncStep(when string, turn int, elapsed int, msgs ...any) M {
	return M{"do": "sync", "when": when, "turn": turn, "elapsedMs": elapsed, "messages": L(msgs)}
}

func usageStep(prompt, completion, cacheRead, cacheWrite int, cost any, elapsed int) M {
	s := M{"do": "usage", "elapsedMs": elapsed, "usage": M{"prompt": prompt, "completion": completion, "cacheRead": cacheRead, "cacheWrite": cacheWrite}}
	if cost != nil {
		s["cost"] = cost
	}
	return s
}

func editStep(file any) M { return M{"do": "edit", "file": file} }

// firstTurnOpenAI is a common prefix: one model call that ran bash, then its results.
func firstTurnOpenAI() []M {
	msgs1 := L{sysMsg("SYS"), userMsg("list the files")}
	msgs2 := L{sysMsg("SYS"), userMsg("list the files"), oaCall("call_1", "bash", `{"command":"ls"}`), oaTool("call_1", "a\nb\n\n[exit 0, 0.0s]")}
	return []M{
		syncStep("before-call", 1, 0, msgs1...),
		usageStep(1200, 80, 0, 0, 0.0123, 30000),
		syncStep("after-round", 1, 31000, msgs2...),
	}
}

func openAIMsgs2() L {
	return L{sysMsg("SYS"), userMsg("list the files"), oaCall("call_1", "bash", `{"command":"ls"}`), oaTool("call_1", "a\nb\n\n[exit 0, 0.0s]")}
}

func transcriptCases() []confCase {
	var cs []confCase
	add := func(name string, in M, note string) { cs = append(cs, confCase{Name: name, Input: in, Note: note}) }
	pre := func(extra ...M) []M { return append(firstTurnOpenAI(), extra...) }
	sess := func(style string, over M, steps []M) M { return session(style, over, steps...) }

	add("openai: a turn with a tool call and its result", sess("openai", nil, pre(
		syncStep("before-call", 2, 32000, openAIMsgs2()...),
		usageStep(1400, 20, 1200, 0, 0.01, 40000),
		syncStep("after-round", 2, 41000, append(openAIMsgs2(), M{"role": "assistant", "content": "done"})...),
	)), "ids i1.. are assigned in order; the context block is item c0; the meter note follows the turn")

	msgsA1 := L{userMsg("list the files")}
	anthCall := M{"role": "assistant", "content": L{M{"type": "text", "text": "Looking."}, M{"type": "tool_use", "id": "tu_1", "name": "bash", "input": M{"command": "ls", "timeout_s": 5}}, M{"type": "tool_use", "id": "tu_2", "name": "bash", "input": M{"command": "pwd"}}}}
	anthRes := M{"role": "user", "content": L{M{"type": "tool_result", "tool_use_id": "tu_1", "content": "a\n\n[exit 0, 0.0s]"}, M{"type": "tool_result", "tool_use_id": "tu_2", "content": L{M{"type": "text", "text": "/w\n\n[exit 0, 0.0s]"}}}}}
	add("anthropic: text, tool_use blocks, two results in one user message", sess("anthropic", nil, []M{
		syncStep("before-call", 1, 0, msgsA1...),
		usageStep(12, 90, 3000, 500, 0.5, 15000),
		syncStep("after-round", 1, 16000, userMsg("list the files"), anthCall, anthRes),
		syncStep("before-call", 2, 17000, userMsg("list the files"), anthCall, anthRes),
	}), "render: the two tool items become one user message of tool_result blocks; the system message never travels in the list for anthropic")

	add("openai: the system message is skipped as an item and kept in the request", sess("openai", nil, []M{
		syncStep("before-call", 1, 0, sysMsg("HOST SYSTEM"), userMsg("hi")),
	}), "")
	add("tool call arguments: invalid JSON becomes _raw, empty becomes {}", sess("openai", nil, []M{
		syncStep("before-call", 1, 0, sysMsg("S"), userMsg("go"), oaCall("c1", "bash", "{not json"), oaTool("c1", "r1"), oaCall("c2", "bash", ""), oaTool("c2", "r2"),
			M{"role": "assistant", "content": "", "tool_calls": L{M{"id": "c3", "type": "function", "function": M{"name": "bash", "arguments": M{"command": "ls"}}}}}, oaTool("c3", "r3")),
	}), "")
	add("assistant text with several calls, tool message with empty content", sess("openai", nil, []M{
		syncStep("before-call", 1, 0, sysMsg("S"), userMsg("go"),
			M{"role": "assistant", "content": "thinking", "tool_calls": L{
				M{"id": "c1", "type": "function", "function": M{"name": "bash", "arguments": `{"command":"a"}`}},
				M{"id": "c2", "type": "function", "function": M{"name": "bash", "arguments": `{"command":"b"}`}}}},
			oaTool("c1", ""), oaTool("c2", "two")),
	}), "")
	add("user message as a list of text blocks and as typed parts", sess("anthropic", nil, []M{
		syncStep("before-call", 1, 0, M{"role": "user", "content": L{M{"type": "text", "text": "one"}, M{"type": "text", "text": "two"}}}),
		syncStep("before-call", 2, 1000, M{"role": "user", "content": L{M{"type": "text", "text": "one"}, M{"type": "text", "text": "two"}}},
			M{"role": "assistant", "content": L{M{"type": "text", "text": "ok"}}}, M{"role": "user", "content": L{M{"type": "text", "text": "three"}}}),
	}), "")
	add("an assistant item with nothing to say is dropped when rendering for anthropic", sess("anthropic", nil, []M{
		syncStep("before-call", 1, 0, userMsg("go"), M{"role": "assistant", "content": ""}, userMsg("again")),
	}), "")

	imgPart := M{"type": "image", "mimeType": "image/png", "data": pngB64, "name": "shot.png"}
	pdfPart := M{"type": "file", "mimeType": "application/pdf", "data": b64("%PDF-1.4 fake"), "name": "spec.pdf"}
	wavPart := M{"type": "audio", "mimeType": "audio/wav", "data": b64("RIFFxxxxWAVEfmt "), "name": "clip.wav"}
	attachMsg := M{"role": "user", "content": L{M{"type": "text", "text": "look"}, imgPart, pdfPart, wavPart}}
	for _, st := range []string{"openai", "anthropic"} {
		add(st+": image, file and audio parts of a user message are stored as blobs", sess(st, nil, []M{
			syncStep("before-call", 1, 0, attachMsg),
			syncStep("before-call", 2, 1000, attachMsg, M{"role": "assistant", "content": "seen"}, userMsg("again")),
		}), "stored form {type,mimeType,name,blob,bytes}; the context block lists the attachments; render carries the part as data when the style supports the kind, else the placeholder text")
	}
	remote := M{"role": "user", "content": L{M{"type": "image", "mimeType": "image/png", "url": "https://example.com/a.png"}, M{"type": "file", "mimeType": "application/pdf", "url": "https://example.com/a.pdf", "name": "a.pdf"}, M{"type": "audio", "mimeType": "audio/wav", "url": "https://example.com/a.wav"}}}
	for _, st := range []string{"openai", "anthropic"} {
		add(st+": remote URL parts are kept and rendered when the style has a URL form", sess(st, nil, []M{syncStep("before-call", 1, 0, remote)}), "")
	}
	add("data URL image and bad base64", sess("openai", nil, []M{
		syncStep("before-call", 1, 0, M{"role": "user", "content": L{
			M{"type": "image", "url": "data:image/png;base64," + pngB64},
			M{"type": "image", "mimeType": "image/png", "data": "!!!not base64!!!"},
			M{"type": "image", "url": "data:image/png;base64,@@@"}}}),
	}), "")
	add("tool result with attachments (parts) and an anthropic tool_result", sess("openai", nil, []M{
		syncStep("before-call", 1, 0, userMsg("go"), oaCall("c1", "bash", "{}"),
			M{"role": "tool", "tool_call_id": "c1", "content": "text out", "parts": L{imgPart, wavPart}}),
		syncStep("before-call", 2, 100, userMsg("go"), oaCall("c1", "bash", "{}"),
			M{"role": "tool", "tool_call_id": "c1", "content": "text out", "parts": L{imgPart, wavPart}}, M{"role": "assistant", "content": "k"}),
	}), "render for openai: tool message gets parts and name")
	add("anthropic tool_result with parts", sess("anthropic", nil, []M{
		syncStep("before-call", 1, 0, userMsg("go"), M{"role": "assistant", "content": L{M{"type": "tool_use", "id": "t1", "name": "bash", "input": M{}}}},
			M{"role": "user", "content": L{M{"type": "tool_result", "tool_use_id": "t1", "content": "out", "parts": L{imgPart, wavPart}}}}),
	}), "")

	// meter notes and merged notes
	add("two notes in a row render as one user message", sess("openai", nil, pre(
		usageStep(100, 5, 0, 0, 0.001, 32000),
		syncStep("before-call", 2, 33000, append(openAIMsgs2(), userMsg("more"))...),
	)), "the meter note and any other consecutive notes are joined with a newline in one user message")
	add("NoMeter appends no note", sess("openai", M{"options": M{"noMeter": true, "cost": true}}, pre(
		syncStep("before-call", 2, 32000, openAIMsgs2()...),
	)), "")

	// edits
	edited := func(items L) M { return M{"items": items} }
	userItem := func(id, text string) M {
		return M{"id": id, "role": "user", "parts": L{M{"type": "text", "text": text}}}
	}
	good := L{M{"id": "c0", "role": "user", "parts": L{M{"type": "text", "text": "ctx"}}}, userItem("i1", "list the files")}
	add("edit adopted, nothing new this turn", sess("openai", nil, pre(
		editStep(edited(good)),
		syncStep("before-call", 2, 40000, openAIMsgs2()...),
	)), "T = 0: no 'the T items' clause")
	add("edit adopted, new messages appended after the edited items", sess("openai", nil, pre(
		editStep(edited(good)),
		syncStep("before-call", 2, 40000, append(openAIMsgs2(), M{"role": "assistant", "content": "a"}, userMsg("next"))...),
	)), "T = number of items of the current turn appended after the adopted ones")
	add("edit adopted: items without ids get fresh ids; unknown extra fields are dropped", sess("openai", nil, pre(
		editStep(M{"items": L{M{"role": "user", "parts": L{M{"type": "text", "text": "x"}}}, M{"role": "assistant", "parts": L{M{"type": "text", "text": "y"}}, "extra": 1}}}),
		syncStep("before-call", 2, 40000, openAIMsgs2()...),
	)), "")
	add("edit adopted: pruning a tool result and its call", sess("openai", nil, pre(
		syncStep("before-call", 2, 32000, openAIMsgs2()...),
		editStep(edited(L{good[0], good[1], M{"id": "i3", "role": "note", "text": "kept note"}})),
		syncStep("before-call", 3, 40000, openAIMsgs2()...),
	)), "")
	badCases := []struct {
		name string
		file any
	}{
		{"not valid JSON", "{this is not json"},
		{"empty file", ""},
		{"no items array", M{"stuff": 1}},
		{"items is not an array", M{"items": "x"}},
		{"an item is not an object", M{"items": L{1}}},
		{"no items", M{"items": L{}}},
		{"first item is not a user item", M{"items": L{M{"id": "a", "role": "assistant", "parts": L{M{"type": "text", "text": "x"}}}}}},
		{"call without a tool result", M{"items": L{userItem("a", "x"), M{"id": "b", "role": "assistant", "calls": L{M{"id": "k1", "name": "bash", "args": M{}}}}}}},
		{"call without a result before the next assistant item", M{"items": L{userItem("a", "x"),
			M{"id": "b", "role": "assistant", "calls": L{M{"id": "k1", "name": "bash", "args": M{}}}}, M{"id": "c", "role": "assistant", "parts": L{M{"type": "text", "text": "y"}}}}}},
		{"tool result answers no call", M{"items": L{userItem("a", "x"), M{"id": "t", "role": "tool", "call": "zz", "parts": L{M{"type": "text", "text": "r"}}}}}},
		{"a call has two results", M{"items": L{userItem("a", "x"), M{"id": "b", "role": "assistant", "calls": L{M{"id": "k1", "name": "bash", "args": M{}}}},
			M{"id": "t1", "role": "tool", "call": "k1", "parts": L{M{"type": "text", "text": "r"}}}, M{"id": "t2", "role": "tool", "call": "k1", "parts": L{M{"type": "text", "text": "r"}}}}}},
		{"a call id used twice", M{"items": L{userItem("a", "x"),
			M{"id": "b", "role": "assistant", "calls": L{M{"id": "k1", "name": "bash", "args": M{}}, M{"id": "k1", "name": "bash", "args": M{}}}}}}},
		{"a call id reused by a later assistant item", M{"items": L{userItem("a", "x"),
			M{"id": "b", "role": "assistant", "calls": L{M{"id": "k1", "name": "bash", "args": M{}}}}, M{"id": "t1", "role": "tool", "call": "k1", "parts": L{M{"type": "text", "text": "r"}}},
			M{"id": "c", "role": "assistant", "calls": L{M{"id": "k1", "name": "bash", "args": M{}}}}}}},
		{"call without an id", M{"items": L{userItem("a", "x"), M{"id": "b", "role": "assistant", "calls": L{M{"name": "bash", "args": M{}}}}}}},
		{"call without a name", M{"items": L{userItem("a", "x"), M{"id": "b", "role": "assistant", "calls": L{M{"id": "k1", "args": M{}}}}}}},
		{"unknown role", M{"items": L{userItem("a", "x"), M{"id": "b", "role": "robot"}}}},
		{"item without a role", M{"items": L{userItem("a", "x"), M{"id": "b"}}}},
	}
	for _, b := range badCases {
		add("edit refused: "+b.name, sess("openai", nil, pre(
			editStep(b.file),
			syncStep("before-call", 2, 40000, openAIMsgs2()...),
		)), "refused: the previous transcript is used and a note is appended; the reason text of JSON errors is implementation defined, see README")
	}
	add("a refused file is not reported twice; a new bad file is", sess("openai", nil, pre(
		editStep("garbage"),
		syncStep("before-call", 2, 40000, openAIMsgs2()...),
		syncStep("before-call", 3, 41000, openAIMsgs2()...),
		editStep("garbage 2"),
		syncStep("before-call", 4, 42000, openAIMsgs2()...),
		editStep(edited(good)),
		syncStep("before-call", 5, 43000, openAIMsgs2()...),
	)), "")
	add("an unchanged file is never an edit", sess("openai", nil, pre(
		syncStep("before-call", 2, 32000, openAIMsgs2()...),
		syncStep("before-call", 2, 32000, openAIMsgs2()...),
	)), "")

	// rollback
	rollback := func(name string, status int, body string, withEdit bool) {
		steps := pre(syncStep("before-call", 2, 32000, openAIMsgs2()...), usageStep(1300, 10, 0, 0, 0.01, 35000))
		if withEdit {
			steps = append(steps, editStep(edited(good)), syncStep("before-call", 3, 36000, append(openAIMsgs2(), M{"role": "assistant", "content": "x"}, userMsg("n"))...))
		}
		steps = append(steps, M{"do": "rejected", "status": status, "body": body, "elapsedMs": 37000})
		add(name, sess("openai", nil, steps), "")
	}
	rollback("rollback: provider answers 400 after an adopted edit", 400, "", true)
	rollback("rollback: 422 naming messages", 422, "Invalid MESSAGES array", true)
	rollback("rollback: 422 naming input", 422, "bad input", true)
	rollback("no rollback: 422 not naming messages", 422, "quota exceeded", true)
	rollback("no rollback: 500", 500, "messages", true)
	rollback("no rollback: no edit in flight", 400, "", false)
	add("rollback: restores the last accepted transcript and keeps items appended since", sess("openai", nil, pre(
		syncStep("before-call", 2, 32000, openAIMsgs2()...),
		usageStep(1300, 10, 0, 0, 0.01, 35000),
		editStep(edited(L{good[0], good[1], M{"id": "i9", "role": "note", "text": "my own note"}})),
		syncStep("before-call", 3, 36000, append(openAIMsgs2(), M{"role": "assistant", "content": "x"})...),
		M{"do": "rejected", "status": 400, "body": "bad", "elapsedMs": 37000},
		syncStep("before-call", 3, 38000, append(openAIMsgs2(), M{"role": "assistant", "content": "x"})...),
	)), "")

	// image input forms
	pngFile := M{"base64": pngB64}
	imgEdit := func(url string, typ string) any {
		return M{"items": L{good[0], good[1], M{"id": "i7", "role": "user", "parts": L{M{"type": typ, "url": url}}}}}
	}
	imageCase := func(name, url, typ string, over M) {
		in := sess("openai", M{"files": M{"pic.png": pngFile, "note.txt": M{"base64": b64("just text, not an image")}, "big.png": M{"base64": b64("\x89PNG\r\n\x1a\n" + strings.Repeat("x", 40))}}}, pre(
			editStep(imgEdit(url, typ)),
			syncStep("before-call", 2, 40000, openAIMsgs2()...),
		))
		for k, v := range over {
			in[k] = v
		}
		add(name, in, "input form: the part is loaded and rewritten to the stored form, or replaced by [image not attached: REASON]")
	}
	imageCase("image by relative path", "pic.png", "image", nil)
	imageCase("image by file URL", "file://{CWD}/pic.png", "image", nil)
	imageCase("image by absolute path", "{CWD}/pic.png", "image", nil)
	imageCase("image not found", "missing.png", "image", nil)
	imageCase("image that is not an image", "note.txt", "image", nil)
	imageCase("image that is a directory", ".", "image", nil)
	imageCase("image outside the allowed folders", "/etc/hosts", "image", nil)
	imageCase("image too large", "big.png", "image", M{"options": M{"cost": true, "imageMaxBytes": 20}})
	imageCase("a file part given by path", "pic.png", "file", nil)
	imageCase("a remote image URL is kept", "https://example.com/x.png", "image", nil)

	// resume and compaction
	add("resume: a new run of the same state continues the stored transcript", sess("openai", nil, pre(
		syncStep("before-call", 2, 32000, openAIMsgs2()...),
		M{"do": "newrun", "elapsedMs": 0},
		syncStep("before-call", 1, 0, sysMsg("SYS"), userMsg("list the files"), oaCall("call_1", "bash", `{"command":"ls"}`), oaTool("call_1", "a"), M{"role": "assistant", "content": "done"}, userMsg("and now?")),
	)), "the host's history is already in the file; only the trailing turn after the last assistant or tool message is added")
	add("resume after the host rewound its history (no longer than before) rebuilds after the context block", sess("openai", nil, pre(
		M{"do": "newrun", "elapsedMs": 0},
		syncStep("before-call", 1, 0, sysMsg("SYS"), userMsg("brand new history"), userMsg("question")),
	)), "")
	add("resume: a stored system message naming an old transcript path is re-rendered to this run's", sess("openai", nil, []M{
		syncStep("before-call", 1, 0, sysMsg("HOST\n\n"+strings.ReplaceAll(freehand.SystemPrompt, freehand.TranscriptPlaceholder, "/gone/run-1/transcript.json")), userMsg("hi")),
	}), "a system message stored by an earlier run names its private transcript path, removed since; the system message sent names this run's transcript.json ({STATE}/transcript.json)")
	add("the host shortened its messages: the transcript is rebuilt after its context block", sess("openai", nil, pre(
		syncStep("before-call", 2, 32000, openAIMsgs2()...),
		syncStep("before-call", 3, 33000, sysMsg("SYS"), userMsg("summary of everything so far")),
	)), "")
	add("context block with skills, tools line and servers", sess("openai", M{"context": M{"os": "darwin", "shell": "zsh", "date": "2026-12-31", "gitRoot": "",
		"skills": L{skill("hello-world", "A tiny example skill.", "/skills/hello-world/SKILL.md", "fs")}, "bridgedTools": 4, "servers": L{"files"}}}, []M{
		syncStep("before-call", 1, 0, sysMsg("S"), userMsg("go")),
	}), "")
	return cs
}

// ---------------------------------------------------------------------------
// meter.json

func meterCase(name string, style string, opts M, steps ...M) confCase {
	in := session(style, M{"options": opts, "project": "lines"}, steps...)
	return confCase{Name: name, Op: "session_lines", Input: in}
}

func meterCases() []confCase {
	var cs []confCase
	cs = append(cs,
		meterCase("openai: first turn, window, cost", "openai", M{"cost": true, "contextWindow": 128000},
			usageStep(1234, 56, 1000, 0, 0.5, 30000)),
		meterCase("openai: totals accumulate over turns", "openai", M{"cost": true, "contextWindow": 200000},
			usageStep(1000, 100, 0, 0, 0.01, 10000), usageStep(2500, 200, 1000, 0, 0.02, 90000), usageStep(4000, 300, 2500, 0, 0.0333, 250000)),
		meterCase("openai: cache write tokens count toward the context", "openai", M{"cost": true},
			usageStep(1000, 10, 200, 300, 0.1, 6000)),
		meterCase("anthropic: input excludes the cache, context adds read and write", "anthropic", M{"cost": true, "contextWindow": 200000},
			usageStep(12, 90, 3000, 500, 0.5, 15000)),
		meterCase("anthropic: totals accumulate", "anthropic", M{"cost": true, "contextWindow": 200000},
			usageStep(12, 90, 3000, 500, 0.5, 15000), usageStep(20, 40, 3512, 0, 0.25, 45000)),
		meterCase("no context window: the / W part is omitted", "openai", M{"cost": true},
			usageStep(500, 5, 0, 0, 0.01, 6000)),
		meterCase("no Cost option: the cost is omitted, never shown as zero", "openai", M{"contextWindow": 1000},
			usageStep(500, 5, 0, 0, nil, 6000)),
		meterCase("Cost answers not-ok on turn 2: omitted from then on", "openai", M{"cost": true},
			usageStep(500, 5, 0, 0, 0.01, 6000), usageStep(600, 5, 0, 0, nil, 12000), usageStep(700, 5, 0, 0, 0.01, 18000)),
		meterCase("a call with no usage reports no line but counts as a turn", "openai", M{"cost": true},
			usageStep(0, 0, 0, 0, 0.01, 1000), usageStep(500, 5, 0, 0, 0.01, 6000)),
		meterCase("thousands separators", "openai", M{"cost": true, "contextWindow": 1000000},
			usageStep(999, 1, 0, 0, 1, 6000), usageStep(1000, 1, 0, 0, 1, 12000), usageStep(1234567, 1000000, 999999, 0, 1, 18000)),
		meterCase("context 0 with output only", "openai", M{"cost": true},
			usageStep(0, 7, 0, 0, 0, 6000)),
		meterCase("cost rounding: exact tie $0.125 rounds to even", "openai", M{"cost": true},
			usageStep(1, 1, 0, 0, 0.125, 6000)),
		meterCase("cost rounding: $0.375 and sums", "openai", M{"cost": true},
			usageStep(1, 1, 0, 0, 0.375, 6000), usageStep(1, 1, 0, 0, 0.005, 12000)),
		meterCase("cost rounding: $0.005 and $0.015", "openai", M{"cost": true},
			usageStep(1, 1, 0, 0, 0.005, 6000)),
		meterCase("cost zero", "openai", M{"cost": true},
			usageStep(1, 1, 0, 0, 0, 6000)),
		meterCase("elapsed minutes: 0.25 is an exact tie", "openai", M{"cost": true},
			usageStep(1, 1, 0, 0, 0.01, 15000)),
		meterCase("elapsed minutes: 0.75 is an exact tie", "openai", M{"cost": true},
			usageStep(1, 1, 0, 0, 0.01, 45000)),
		meterCase("elapsed minutes: 2.5 and 61.5", "openai", M{"cost": true},
			usageStep(1, 1, 0, 0, 0.01, 150000), usageStep(1, 1, 0, 0, 0.01, 3690000)),
		meterCase("elapsed under a tenth of a minute", "openai", M{"cost": true},
			usageStep(1, 1, 0, 0, 0.01, 2000)),
		meterCase("NoMeter: no line", "openai", M{"cost": true, "noMeter": true},
			usageStep(1, 1, 0, 0, 0.01, 2000)),
	)
	for _, k := range []struct {
		name string
		in   M
	}{
		{"keeptools: no cache data", M{"event": M{"prompt": 1500, "completion": 20}, "cost": 0.0123456}},
		{"keeptools: cache hit share rounds to a whole percent", M{"event": M{"prompt": 1000, "completion": 20, "cacheRead": 800, "cacheHitShare": 0.8}, "cost": 0.5}},
		{"keeptools: cache write only gives 0%", M{"event": M{"prompt": 500, "completion": 20, "cacheWrite": 500}, "cost": 1}},
		{"keeptools: context from the hit share", M{"event": M{"prompt": 100, "completion": 20, "cacheRead": 4000, "cacheWrite": 0, "cacheHitShare": 0.9756}, "costUnknown": true}},
		{"keeptools: no Cost function", M{"event": M{"prompt": 12345, "completion": 20}}},
		{"keeptools: exactly 1000 tokens", M{"event": M{"prompt": 1000, "completion": 20}, "cost": 0}},
		{"keeptools: 1500 tokens", M{"event": M{"prompt": 1500, "completion": 20}, "cost": 0}},
		{"keeptools: 999 tokens", M{"event": M{"prompt": 999, "completion": 20}, "cost": 0}},
		{"keeptools: no call yet gives no line", M{}},
	} {
		cs = append(cs, confCase{Name: k.name, Op: "keeptools_line", Input: k.in})
	}
	return cs
}

var _ = fmt.Sprint
