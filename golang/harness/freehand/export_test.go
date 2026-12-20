package freehand

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
)

// SetWarnOutputForTest redirects the one-time stderr notices and re-arms them.
func SetWarnOutputForTest(w io.Writer) (restore func()) {
	old := warnOut
	warnOut, warned, hooksWarned = w, sync.Once{}, sync.Once{}
	return func() { warnOut = old }
}

// ---------------------------------------------------------------------------
// Conformance drivers (conformance/freehand/*.json). Every driver takes a plain
// JSON-decoded input and returns a plain value that is JSON-encoded as the
// case's "expected". They call the production code wherever it is callable; the
// few pieces they compose themselves are listed in conformance/freehand/README.md.
// ---------------------------------------------------------------------------

var confMu sync.Mutex

// confPin pins the clock, the OS name and the git root for one driver call.
func confPin(osn string, now time.Time, gitRoot string) func() {
	confMu.Lock()
	oldNow, oldOS, oldGit := nowFunc, osName, gitRootFunc
	nowFunc = func() time.Time { return now }
	osName = osn
	gitRootFunc = func(string) string { return gitRoot }
	return func() {
		nowFunc, osName, gitRootFunc = oldNow, oldOS, oldGit
		confMu.Unlock()
	}
}

func cStr(m map[string]any, k string) string { s, _ := m[k].(string); return s }
func cBool(m map[string]any, k string) bool  { b, _ := m[k].(bool); return b }
func cInt(m map[string]any, k string) int    { f, _ := m[k].(float64); return int(f) }
func cMap(m map[string]any, k string) map[string]any {
	v, _ := m[k].(map[string]any)
	return v
}
func cList(m map[string]any, k string) []any { v, _ := m[k].([]any); return v }
func cStrs(m map[string]any, k string) []string {
	var out []string
	for _, v := range cList(m, k) {
		s, _ := v.(string)
		out = append(out, s)
	}
	return out
}

// confRT round-trips v through JSON so the result holds only plain types.
func confRT(v any) any {
	b, err := json.Marshal(v)
	if err != nil {
		panic(err)
	}
	var out any
	if err := json.Unmarshal(b, &out); err != nil {
		panic(err)
	}
	return out
}

func confOptions(m map[string]any) Options {
	return Options{KeepTools: cBool(m, "keepTools"), HideOtherBuiltins: cBool(m, "hideOtherBuiltins"),
		KeepHistoryTool: cBool(m, "keepHistoryTool"), Prompt: cStr(m, "prompt"), PromptMode: PromptMode(cStr(m, "promptMode"))}
}

// ConfPrompts drives prompts.json.
func ConfPrompts(op string, in map[string]any) (any, error) {
	switch op {
	case "const":
		consts := map[string]string{
			"SystemPrompt": SystemPrompt, "SystemPromptWithHistory": SystemPromptWithHistory, "HistorySentence": HistorySentence,
			"KeepToolsPrompt": Prompt, "KeepToolsAdapterPrompt": AdapterPrompt, "BashDescription": BashDescription,
			"SkillsHeader": SkillsHeader, "AttachmentsHeader": AttachmentsHeader, "TranscriptPlaceholder": TranscriptPlaceholder,
			"HooksNotice": HooksNotice, "BashLegacyDescription": legacyBashTool("", []string{"sh"}).Description,
		}
		v, ok := consts[cStr(in, "name")]
		if !ok {
			return nil, fmt.Errorf("unknown const %q", cStr(in, "name"))
		}
		return v, nil
	case "tools_line":
		return ToolsLine(cInt(in, "n"), cStrs(in, "servers")), nil
	case "core_text":
		a := &Adapter{o: confOptions(in)}
		return a.coreText(), nil
	case "compose":
		o := confOptions(cMap(in, "options"))
		a := &Adapter{o: o}
		system := a.Prompt(cStr(in, "base"))
		if path := cStr(in, "transcriptPath"); path != "" && !o.KeepTools {
			system = strings.ReplaceAll(system, TranscriptPlaceholder, path)
		}
		return system, nil
	case "swap_core":
		return swapCore(cStr(in, "system"), cStr(in, "core"), cStr(in, "repl"), PromptMode(cStr(in, "mode"))), nil
	case "tool_definition":
		var t tn.Tool
		switch cStr(in, "name") {
		case "bash":
			a := &Adapter{o: Options{}, shell: []string{"bash", "-lc"}}
			t = a.bashTool(nil, nil)
		case "history":
			t = NewHistory(4, nil).Tool()
		case "bash_keeptools":
			t = legacyBashTool("", []string{"bash", "-lc"})
		default:
			return nil, fmt.Errorf("unknown tool %q", cStr(in, "name"))
		}
		return map[string]any{"name": t.Name, "description": t.Description, "inputSchema": confRT(t.InputSchema),
			"openai": confRT(tn.ToOpenAI([]tn.Tool{t})[0]), "anthropic": confRT(tn.ToAnthropic([]tn.Tool{t})[0])}, nil
	case "history_tool":
		t := NewHistory(4, nil).Tool()
		args, _ := in["args"].(map[string]any)
		res, err := t.Execute(args, nil)
		if err != nil {
			return nil, err
		}
		return map[string]any{"output": res.Output, "isError": res.IsError, "metadata": confRT(res.Metadata)}, nil
	case "history_stub":
		return stubText(cStr(in, "id")), nil
	}
	return nil, fmt.Errorf("unknown op %q", op)
}

func confSkillInfos(l []any) []tn.SkillInfo {
	var out []tn.SkillInfo
	for _, v := range l {
		m, _ := v.(map[string]any)
		out = append(out, tn.SkillInfo{Name: cStr(m, "name"), Description: cStr(m, "description"), Location: cStr(m, "location"), Origin: cStr(m, "origin")})
	}
	return out
}

func confInfo(c map[string]any) ctxInfo {
	return ctxInfo{skills: skillLines(confSkillInfos(cList(c, "skills"))), bridged: cInt(c, "bridgedTools"), servers: cStrs(c, "servers")}
}

func confDate(s string) time.Time {
	if s == "" {
		s = "2026-01-02"
	}
	t, err := time.ParseInLocation("2006-01-02", s, time.UTC)
	if err != nil {
		panic(err)
	}
	return t.Add(12 * time.Hour)
}

// ConfContext drives context_block.json. Input: cwd (absolute), os, shell (the
// program as configured), date, gitRoot, stateDir, skills, bridgedTools, servers
// (code-point order), attachments.
func ConfContext(in map[string]any) (any, error) {
	defer confPin(cStr(in, "os"), confDate(cStr(in, "date")), cStr(in, "gitRoot"))()
	a := &Adapter{o: Options{Dir: cStr(in, "cwd")}, shell: []string{cStr(in, "shell")}}
	st := &runState{a: a, dir: cStr(in, "stateDir"), info: confInfo(in)}
	var att []Part
	for _, v := range cList(in, "attachments") {
		m, _ := v.(map[string]any)
		att = append(att, Part{Type: cStr(m, "type"), Blob: cStr(m, "blob"), MimeType: cStr(m, "mimeType"), Name: cStr(m, "name"), Bytes: int64(cInt(m, "bytes"))})
	}
	return st.contextBlock(att), nil
}

var confElapsed = regexp.MustCompile(`\[exit (-?\d+), \d+\.\ds\]$`)

// ConfBash drives bash_result.json.
func ConfBash(op string, in map[string]any) (any, error) {
	switch op {
	case "result":
		a := &Adapter{o: Options{ToolOutputMaxChars: cInt(in, "toolOutputMaxChars")}}
		elapsed := time.Duration(cInt(in, "elapsedMs")) * time.Millisecond
		out := cStr(in, "output")
		if r := cMap(in, "outputRepeat"); r != nil {
			out = strings.Repeat(cStr(r, "text"), cInt(r, "count")) + cStr(r, "suffix")
		}
		return bashResult(out, a.maxChars(), cStr(in, "outputFile"), cBool(in, "timedOut"), cInt(in, "timeoutSeconds"), cInt(in, "exitCode"), elapsed), nil
	case "output_file":
		dir, err := os.MkdirTemp("", "fh-conf-out-")
		if err != nil {
			return nil, err
		}
		defer os.RemoveAll(dir)
		st := &runState{a: &Adapter{}, dir: dir}
		var out []any
		for _, v := range cList(in, "turns") {
			f, _ := v.(float64)
			st.meta.Calls = int(f)
			p := st.saveOutput("x")
			rel, _ := filepath.Rel(dir, p)
			out = append(out, filepath.ToSlash(rel))
		}
		return out, nil
	case "run":
		a := &Adapter{o: Options{ToolOutputMaxChars: cInt(in, "toolOutputMaxChars"), DefaultTimeoutS: cInt(in, "defaultTimeoutS")}, shell: []string{"sh", "-c"}}
		args, _ := in["args"].(map[string]any)
		res, err := a.bashTool(nil, nil).Execute(args, nil)
		if err != nil {
			return nil, err
		}
		return map[string]any{"output": confElapsed.ReplaceAllString(res.Output, "[exit $1, <S>s]"), "isError": res.IsError}, nil
	}
	return nil, fmt.Errorf("unknown op %q", op)
}

// confDetail hides the encoding/json error text no other runtime can reproduce.
var (
	confDetailJSON = regexp.MustCompile("(not valid JSON: |an item is not a valid object: |invalid JSON arguments: )[^\n)]*")
)

func confNorm(v any) any {
	switch x := v.(type) {
	case string:
		return confDetailJSON.ReplaceAllStringFunc(x, func(s string) string {
			if strings.HasSuffix(s, "not a JSON object") {
				return s
			}
			i := strings.Index(s, ": ")
			return s[:i+2] + "<DETAIL>"
		})
	case []any:
		for i := range x {
			x[i] = confNorm(x[i])
		}
	case map[string]any:
		for k := range x {
			x[k] = confNorm(x[k])
		}
	}
	return v
}

// ConfNorm applies the DETAIL normalisation to a decoded value (see the README).
func ConfNorm(v any) any { return confNorm(v) }

func confTool(m map[string]any) tn.Tool {
	res, _ := m["result"].(map[string]any)
	var schema tn.JSONSchema
	if s, ok := m["inputSchema"].(map[string]any); ok {
		schema = tn.JSONSchema(s)
	}
	t := tn.Tool{Name: cStr(m, "name"), Description: cStr(m, "description"), InputSchema: schema, Source: tn.ToolSource(cStr(m, "source"))}
	if t.Source == "" {
		t.Source = tn.SourceCustom
	}
	t.Execute = func(args map[string]any, tc *tn.ToolContext) (tn.ToolResult, error) {
		if cBool(res, "panic") {
			panic("boom")
		}
		if cBool(res, "pending") {
			return tn.Pending(tn.Request{ID: "req-1", Kind: "approval", Prompt: "Need approval"}), nil
		}
		out := tn.ToolResult{Output: cStr(res, "output"), IsError: cBool(res, "isError")}
		if cBool(res, "echoArgs") {
			out.Output = compactJSON(tn.JSONSchema(args))
		}
		if cBool(res, "echoCallId") {
			out.Output = tc.CallID
		}
		for _, v := range cList(res, "parts") {
			p, _ := v.(map[string]any)
			out.Parts = append(out.Parts, tn.ContentPart{Type: cStr(p, "type"), MimeType: cStr(p, "mimeType"), Data: cStr(p, "dataBase64"), Name: cStr(p, "name")})
		}
		return out, nil
	}
	return t
}

func confHooks(h map[string]any) func(context.Context) *tn.Hooks {
	if h == nil {
		return func(context.Context) *tn.Hooks { return nil }
	}
	hooks := &tn.Hooks{}
	if bt := cMap(h, "beforeTool"); bt != nil {
		hooks.BeforeTool = func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
			if e := cStr(bt, "error"); e != "" {
				return nil, errors.New(e)
			}
			if cBool(bt, "describe") {
				return &tn.ToolOverride{Result: &tn.ToolResult{Output: fmt.Sprintf("BeforeTool name=%s id=%s parent=%s args=%s", ev.Name, ev.ID, ev.ParentID, compactJSON(tn.JSONSchema(ev.Args)))}}, nil
			}
			if r := cMap(bt, "result"); r != nil {
				return &tn.ToolOverride{Result: &tn.ToolResult{Output: cStr(r, "output"), IsError: cBool(r, "isError")}}, nil
			}
			if a := cMap(bt, "args"); a != nil {
				return &tn.ToolOverride{Args: a}, nil
			}
			return nil, nil
		}
	}
	if at := cMap(h, "afterTool"); at != nil {
		hooks.AfterTool = func(_ context.Context, ev tn.AfterToolEvent) (*tn.ToolOverride, error) {
			if e := cStr(at, "error"); e != "" {
				return nil, errors.New(e)
			}
			if o := cStr(at, "output"); o != "" {
				return &tn.ToolOverride{Result: &tn.ToolResult{Output: o}}, nil
			}
			return nil, nil
		}
	}
	return func(context.Context) *tn.Hooks { return hooks }
}

const confRunToken = "abcdef01"

// ConfTnTool drives tn_tool.json.
func ConfTnTool(op string, in map[string]any) (any, error) {
	switch op {
	case "script":
		return tnToolScript, nil
	case "usage":
		return usageLine, nil
	case "list_desc":
		return listDesc(cStr(in, "description")), nil
	case "dispatch":
		return confDispatch(in)
	case "script_run":
		return confScriptRun(in)
	}
	return nil, fmt.Errorf("unknown op %q", op)
}

func confDispatch(in map[string]any) (any, error) {
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false})
	if err != nil {
		return nil, err
	}
	var tools []tn.Tool
	for _, v := range cList(in, "tools") {
		m, _ := v.(map[string]any)
		tools = append(tools, confTool(m))
	}
	tk.Register(tools...)
	state, err := os.MkdirTemp("", "fh-conf-state-")
	if err != nil {
		return nil, err
	}
	state = filepath.Clean(state)
	defer os.RemoveAll(state)
	st := &runState{a: &Adapter{}, dir: state}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	b := &bridge{dir: state, ctx: ctx, cancel: cancel, runs: map[string]*bridgeRun{}, seq: &atomic.Int64{}, hooks: confHooks(cMap(in, "hooks"))}
	b.runs[confRunToken] = &bridgeRun{ctx: context.Background(), set: newToolSet(tk, tools), parent: cStr(in, "parent"), save: st.saveToolParts}
	if cBool(in, "bridgeClosed") {
		cancel()
	}
	body := cStr(in, "bodyRaw")
	if body == "" {
		req := cMap(in, "request")
		run := cStr(req, "run")
		if run == "" {
			run = confRunToken
		}
		body = `{"op":"` + cStr(req, "op") + `","parent":"` + cStr(in, "parent") + `","run":"` + run + `"`
		body += `,"name":"` + cStr(req, "name") + `"`
		if a, ok := req["args"].(string); ok {
			body += `,"args":` + a
		}
		body += "}"
	}
	_, status, out := b.dispatch([]byte(body))
	code, stream := 0, "stdout"
	switch {
	case status == "ok":
	case status == "err":
		code = 1
	case strings.HasPrefix(status, "exit "):
		fmt.Sscan(strings.TrimPrefix(status, "exit "), &code)
		stream = "stderr"
	}
	res := map[string]any{"status": status, "exitCode": code, "stream": stream, "output": strings.ReplaceAll(out, state, "{STATE}")}
	return confNorm(res), nil
}

func confScriptRun(in map[string]any) (any, error) {
	dir, err := os.MkdirTemp("", "fh-conf-sh-")
	if err != nil {
		return nil, err
	}
	defer os.RemoveAll(dir)
	script := filepath.Join(dir, "tn-tool")
	if err := os.WriteFile(script, []byte(tnToolScript), 0o700); err != nil {
		return nil, err
	}
	bridgeDir := filepath.Join(dir, "bridge")
	if err := os.Mkdir(bridgeDir, 0o700); err != nil {
		return nil, err
	}
	env := []string{"PATH=" + os.Getenv("PATH")}
	switch cStr(in, "bridge") {
	case "fifo":
		if out, err := exec.Command("mkfifo", filepath.Join(bridgeDir, "req")).CombinedOutput(); err != nil {
			return nil, fmt.Errorf("mkfifo: %v %s", err, out)
		}
		env = append(env, "TOOLNEXUS_BRIDGE="+bridgeDir)
	case "nofifo":
		env = append(env, "TOOLNEXUS_BRIDGE="+bridgeDir)
	}
	args := append([]string{script}, cStrs(in, "args")...)
	cmd := exec.Command("sh", args...)
	cmd.Env = env
	var so, se bytes.Buffer
	cmd.Stdout, cmd.Stderr = &so, &se
	code := 0
	if err := cmd.Run(); err != nil {
		var ee *exec.ExitError
		if !errors.As(err, &ee) {
			return nil, err
		}
		code = ee.ExitCode()
	}
	return map[string]any{"exitCode": code, "stdout": so.String(), "stderr": se.String()}, nil
}

// ---------------------------------------------------------------------------
// transcript sessions

func confCapture(style tn.ClientStyle) (context.Context, error) {
	var got context.Context
	c := tn.CreateClient(tn.ClientOptions{BaseURL: "http://127.0.0.1:1", Style: style, Model: "m", APIKey: "k",
		Hooks: &tn.Hooks{BeforeLLM: func(ctx context.Context, _ tn.BeforeLLMEvent) (*tn.LLMOverride, error) {
			got = ctx
			return nil, errors.New("captured")
		}}})
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false})
	if err != nil {
		return nil, err
	}
	_, _ = c.Run(context.Background(), "x", tk)
	if got == nil {
		return nil, errors.New("could not capture a run context")
	}
	return context.WithoutCancel(got), nil
}

func confBlobs(dir string) []any {
	var out []any
	ents, _ := os.ReadDir(filepath.Join(dir, "blobs"))
	for _, e := range ents {
		fi, err := e.Info()
		if err == nil && fi.Mode().IsRegular() {
			out = append(out, map[string]any{"name": e.Name(), "bytes": fi.Size()})
		}
	}
	return out
}

// ConfSession drives transcript.json and meter.json: a scripted run of the real
// transcript hooks over a temp state directory. {CWD} and {STATE} in the input
// name the working and state directories; the output has them back in place.
func ConfSession(in map[string]any) (any, error) {
	defer confPin(cStr(cMap(in, "context"), "os"), confDate(cStr(cMap(in, "context"), "date")), cStr(cMap(in, "context"), "gitRoot"))()
	cwd, err := os.MkdirTemp("", "fh-conf-cwd-")
	if err != nil {
		return nil, err
	}
	state, err := os.MkdirTemp("", "fh-conf-state-")
	if err != nil {
		return nil, err
	}
	cwd, state = filepath.Clean(cwd), filepath.Clean(state)
	defer os.RemoveAll(cwd)
	defer os.RemoveAll(state)
	subst := func(v any) any {
		b, _ := json.Marshal(v)
		s := strings.NewReplacer("{CWD}", cwd, "{STATE}", state).Replace(string(b))
		var out any
		if err := json.Unmarshal([]byte(s), &out); err != nil {
			panic(err)
		}
		return out
	}
	unsubst := func(v any) any {
		b, _ := json.Marshal(v)
		s := strings.NewReplacer(cwd, "{CWD}", state, "{STATE}").Replace(string(b))
		var out any
		if err := json.Unmarshal([]byte(s), &out); err != nil {
			panic(err)
		}
		return out
	}
	in = subst(in).(map[string]any)
	for name, v := range cMap(in, "files") {
		m, _ := v.(map[string]any)
		data, err := base64.StdEncoding.DecodeString(cStr(m, "base64"))
		if err != nil {
			return nil, err
		}
		if err := os.WriteFile(filepath.Join(cwd, name), data, 0o600); err != nil {
			return nil, err
		}
	}
	style := tn.ClientStyle(cStr(in, "style"))
	if style == "" {
		style = tn.StyleOpenAI
	}
	ov := cMap(in, "options")
	var curCost *float64
	var edits []any
	o := Options{StateDir: state, Dir: cwd, NoMeter: cBool(ov, "noMeter"), ContextWindow: cInt(ov, "contextWindow"), ImageMaxBytes: int64(cInt(ov, "imageMaxBytes")),
		KeepHistoryTool: cBool(ov, "keepHistoryTool"),
		OnTranscriptEdit: func(e TranscriptEdit) {
			edits = append(edits, map[string]any{"turn": e.Turn, "when": e.When, "itemsBefore": e.ItemsBefore, "itemsAfter": e.ItemsAfter, "result": e.Result, "reason": e.Reason})
		}}
	if cBool(ov, "cost") {
		o.Cost = func(MeterUsage) (float64, bool) {
			if curCost == nil {
				return 0, false
			}
			return *curCost, true
		}
	}
	shell := cStr(cMap(in, "context"), "shell")
	if shell == "" {
		shell = "bash"
	}
	a := &Adapter{o: o, shell: []string{shell, "-lc"}, history: NewHistory(4, o.OnPrune), runs: map[string]*runState{}, busy: map[string]int{}}
	hooks := a.transcriptHooks()
	t0 := confDate(cStr(cMap(in, "context"), "date"))
	attach := func() (context.Context, *runState, error) {
		ctx, err := confCapture(style)
		if err != nil {
			return nil, nil, err
		}
		st := a.attachRun(ctx, nil, nil, false)
		if st == nil {
			return nil, nil, errors.New("no run state")
		}
		st.mu.Lock()
		st.info = confInfo(cMap(in, "context"))
		st.start = t0
		st.mu.Unlock()
		return ctx, st, nil
	}
	ctx, st, err := attach()
	if err != nil {
		return nil, err
	}
	ri, _ := tn.RunInfoFrom(ctx)
	var results []any
	var lines []any
	for _, v := range cList(in, "steps") {
		step, _ := v.(map[string]any)
		edits = nil
		res := map[string]any{}
		nowFunc = func() time.Time { return t0.Add(time.Duration(cInt(step, "elapsedMs")) * time.Millisecond) }
		switch cStr(step, "do") {
		case "sync":
			ev := tn.BeforeLLMEvent{Messages: cList(step, "messages"), Turn: cInt(step, "turn")}
			if cStr(step, "when") == "after-round" {
				if _, err := hooks.AfterRound(ctx, tn.AfterRoundEvent{Messages: ev.Messages, Turn: ev.Turn}); err != nil {
					return nil, err
				}
			} else {
				o, err := hooks.BeforeLLM(ctx, ev)
				if err != nil {
					return nil, err
				}
				if o != nil {
					res["send"] = confRT(o.Send)
				}
			}
		case "usage":
			u := cMap(step, "usage")
			curCost = nil
			if c, ok := step["cost"].(float64); ok {
				curCost = &c
			}
			ev := tn.AfterLLMEvent{Model: "m", Usage: tn.Usage{PromptTokens: cInt(u, "prompt"), CompletionTokens: cInt(u, "completion"),
				CacheReadTokens: cInt(u, "cacheRead"), CacheWriteTokens: cInt(u, "cacheWrite")}}
			if err := hooks.AfterLLM(ctx, ev); err != nil {
				return nil, err
			}
			st.mu.Lock()
			line := ""
			if st.pending != nil {
				line = st.pending.Line
			}
			st.mu.Unlock()
			res["line"] = line
			lines = append(lines, line)
		case "edit":
			var raw []byte
			if s, ok := step["file"].(string); ok {
				raw = []byte(s)
			} else {
				raw, _ = json.MarshalIndent(step["file"], "", "  ")
			}
			if err := os.WriteFile(filepath.Join(state, "transcript.json"), raw, 0o600); err != nil {
				return nil, err
			}
		case "rejected":
			o, err := a.onRejected(ctx, tn.RejectedEvent{Status: cInt(step, "status"), Body: cStr(step, "body")})
			if err != nil {
				return nil, err
			}
			res["retried"] = o != nil
			if o != nil {
				res["send"] = confRT(o.Send)
			}
		case "newrun":
			a.endRun(ri.ID, st)
			if ctx, st, err = attach(); err != nil {
				return nil, err
			}
			ri, _ = tn.RunInfoFrom(ctx)
		default:
			return nil, fmt.Errorf("unknown step %q", cStr(step, "do"))
		}
		if b, err := os.ReadFile(filepath.Join(state, "transcript.json")); err == nil {
			var tf map[string]any
			if json.Unmarshal(b, &tf) == nil {
				res["items"] = tf["items"]
			} else {
				res["items"] = "<not JSON>"
			}
		}
		if blobs := confBlobs(state); len(blobs) > 0 {
			res["blobs"] = blobs
		}
		if len(edits) > 0 {
			res["edits"] = edits
		}
		results = append(results, unsubst(confNorm(confRT(res))))
	}
	if cStr(in, "project") == "lines" {
		return lines, nil
	}
	return results, nil
}

// ConfKeepMeter drives the 0.32 (KeepTools) meter line of meter.json.
func ConfKeepMeter(in map[string]any) (any, error) {
	m := &meter{}
	if c, ok := in["cost"].(float64); ok {
		m.cost = func(MeterUsage) (float64, bool) { return c, true }
	} else if cBool(in, "costUnknown") {
		m.cost = func(MeterUsage) (float64, bool) { return 0, false }
	}
	if _, ok := in["event"]; ok {
		ev := cMap(in, "event")
		share, _ := ev["cacheHitShare"].(float64)
		m.observe(tn.MetricEvent{Event: "llm", Status: "ok", PromptTokens: cInt(ev, "prompt"), CompletionTokens: cInt(ev, "completion"),
			CacheReadTokens: cInt(ev, "cacheRead"), CacheWriteTokens: cInt(ev, "cacheWrite"), CacheHitShare: share})
	}
	return m.line(), nil
}
