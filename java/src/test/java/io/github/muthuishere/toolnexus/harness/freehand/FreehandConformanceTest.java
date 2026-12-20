package io.github.muthuishere.toolnexus.harness.freehand;

import io.github.muthuishere.toolnexus.ContentPart;
import io.github.muthuishere.toolnexus.LlmClient;
import io.github.muthuishere.toolnexus.Request;
import io.github.muthuishere.toolnexus.RunInfo;
import io.github.muthuishere.toolnexus.Tool;
import io.github.muthuishere.toolnexus.ToolContext;
import io.github.muthuishere.toolnexus.ToolResult;
import io.github.muthuishere.toolnexus.Toolkit;
import io.github.muthuishere.toolnexus.Adapters;
import io.github.muthuishere.toolnexus.harness.FnTool;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The shared freehand conformance fixtures (conformance/freehand/*.json, loaded by relative path from the repo
 * root). Every case of every file must produce its expected value byte for byte; the drivers call the production code
 * wherever they can. Mirrors golang/harness/freehand/export_test.go.
 */
class FreehandConformanceTest {
    private static Path confDir() {
        Path p = Path.of("").toAbsolutePath();
        for (int i = 0; i < 5 && p != null; i++, p = p.getParent()) {
            if (Files.isDirectory(p.resolve("conformance").resolve("freehand"))) return p.resolve("conformance").resolve("freehand");
        }
        throw new IllegalStateException("conformance/freehand not found from " + Path.of("").toAbsolutePath());
    }

    interface Driver {
        Object run(String op, Map<String, Object> in) throws Exception;
    }

    @SuppressWarnings("unchecked")
    private Stream<DynamicTest> suite(String file, Driver d) throws IOException {
        Map<String, Object> doc = (Map<String, Object>) GoJson.parse(Files.readString(confDir().resolve(file + ".json")));
        List<Object> cases = (List<Object>) doc.get("cases");
        System.out.println("conformance " + file + ": " + cases.size() + " cases");
        List<DynamicTest> tests = new ArrayList<>();
        for (Object o : cases) {
            Map<String, Object> c = (Map<String, Object>) o;
            String name = (String) c.get("name");
            String op = c.get("op") instanceof String s ? s : "";
            tests.add(DynamicTest.dynamicTest(file + ": " + name, () -> {
                Map<String, Object> in = (Map<String, Object>) c.get("input");
                Object got = plain(d.run(op, in));
                Object want = c.get("expected");
                if (!eq(got, want)) {
                    System.out.println("FIRST DIFF " + name + ": " + firstDiff("", got, want));
                    fail("golden mismatch in " + file + " / " + name + "\n--- golden\n" + GoJson.indented(want, true, false) + "\n--- java\n" + GoJson.indented(got, true, false));
                }
            }));
        }
        return tests.stream();
    }

    @TestFactory Stream<DynamicTest> prompts() throws IOException { return suite("prompts", Conf::prompts); }

    @TestFactory Stream<DynamicTest> contextBlock() throws IOException { return suite("context_block", (op, in) -> Conf.context(in)); }

    @TestFactory Stream<DynamicTest> bashResult() throws IOException { return suite("bash_result", Conf::bash); }

    @TestFactory Stream<DynamicTest> tnTool() throws IOException { return suite("tn_tool", Conf::tnTool); }

    @TestFactory Stream<DynamicTest> transcript() throws IOException { return suite("transcript", (op, in) -> Conf.session(in)); }

    @TestFactory Stream<DynamicTest> meter() throws IOException {
        return suite("meter", (op, in) -> "keeptools_line".equals(op) ? Conf.keepMeter(in) : Conf.session(in));
    }

    // ---- JSON helpers ---------------------------------------------------------------------------

    /** Round-trips through JSON so only plain types remain. */
    static Object plain(Object v) {
        return GoJson.parse(GoJson.compact(v, true, false));
    }

    static String firstDiff(String path, Object a, Object b) {
        if (a instanceof Map<?, ?> m && b instanceof Map<?, ?> n) {
            for (Object k : n.keySet()) {
                if (!m.containsKey(k)) return path + "/" + k + " missing in java; want " + n.get(k);
                String d = firstDiff(path + "/" + k, m.get(k), n.get(k));
                if (d != null) return d;
            }
            for (Object k : m.keySet()) if (!n.containsKey(k)) return path + "/" + k + " extra in java: " + m.get(k);
            return null;
        }
        if (a instanceof List<?> l && b instanceof List<?> r) {
            for (int i = 0; i < Math.min(l.size(), r.size()); i++) {
                String d = firstDiff(path + "[" + i + "]", l.get(i), r.get(i));
                if (d != null) return d;
            }
            return l.size() != r.size() ? path + " size java " + l.size() + " want " + r.size() : null;
        }
        return eq(a, b) ? null : path + " java=" + a + " want=" + b;
    }

    static boolean eq(Object a, Object b) {
        if (a == null || b == null) return a == b;
        if (a instanceof Number x && b instanceof Number y) return x.doubleValue() == y.doubleValue();
        if (a instanceof Map<?, ?> m && b instanceof Map<?, ?> n) {
            if (m.size() != n.size()) return false;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!n.containsKey(e.getKey()) || !eq(e.getValue(), n.get(e.getKey()))) return false;
            }
            return true;
        }
        if (a instanceof List<?> l && b instanceof List<?> r) {
            if (l.size() != r.size()) return false;
            for (int i = 0; i < l.size(); i++) if (!eq(l.get(i), r.get(i))) return false;
            return true;
        }
        return a.equals(b);
    }

    // ---- drivers --------------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    static final class Conf {
        private Conf() {}

        static String str(Map<String, Object> m, String k) { return m != null && m.get(k) instanceof String s ? s : ""; }
        static boolean bool(Map<String, Object> m, String k) { return m != null && m.get(k) instanceof Boolean b && b; }
        static int num(Map<String, Object> m, String k) { return m != null && m.get(k) instanceof Number n ? n.intValue() : 0; }
        static Map<String, Object> map(Map<String, Object> m, String k) { return m != null && m.get(k) instanceof Map<?, ?> v ? (Map<String, Object>) v : null; }
        static List<Object> list(Map<String, Object> m, String k) { return m != null && m.get(k) instanceof List<?> v ? (List<Object>) v : List.of(); }
        static List<String> strs(Map<String, Object> m, String k) {
            List<String> out = new ArrayList<>();
            for (Object o : list(m, k)) out.add(o instanceof String s ? s : "");
            return out;
        }

        static final Object LOCK = new Object();

        /** Pins the clock, OS name and git root for one driver call. */
        static AutoCloseable pin(String os, ZonedDateTime now, String gitRoot) {
            Thread.holdsLock(LOCK);
            var oldNow = FreehandHarness.nowFunc;
            String oldOs = FreehandHarness.osName;
            var oldGit = FreehandHarness.gitRootFunc;
            FreehandHarness.nowFunc = () -> now;
            FreehandHarness.osName = os;
            FreehandHarness.gitRootFunc = d -> gitRoot;
            return () -> {
                FreehandHarness.nowFunc = oldNow;
                FreehandHarness.osName = oldOs;
                FreehandHarness.gitRootFunc = oldGit;
            };
        }

        static ZonedDateTime date(String s) {
            if (s.isEmpty()) s = "2026-01-02";
            return java.time.LocalDate.parse(s).atStartOfDay(ZoneOffset.UTC).plusHours(12);
        }

        static FreehandHarness.Options confOptions(Map<String, Object> m) {
            FreehandHarness.Options o = new FreehandHarness.Options();
            o.keepTools = bool(m, "keepTools");
            o.hideOtherBuiltins = bool(m, "hideOtherBuiltins");
            o.keepHistoryTool = bool(m, "keepHistoryTool");
            o.prompt = str(m, "prompt");
            String pm = str(m, "promptMode");
            o.promptMode = pm.equals("prepend") ? FreehandHarness.PromptMode.PREPEND : pm.equals("replace") ? FreehandHarness.PromptMode.REPLACE : FreehandHarness.PromptMode.APPEND;
            return o;
        }

        static FreehandHarness.PromptMode mode(String s) {
            return s.equals("prepend") ? FreehandHarness.PromptMode.PREPEND : s.equals("replace") ? FreehandHarness.PromptMode.REPLACE : FreehandHarness.PromptMode.APPEND;
        }

        // ---- prompts.json
        static Object prompts(String op, Map<String, Object> in) {
            switch (op) {
                case "const": {
                    Map<String, String> consts = new LinkedHashMap<>();
                    consts.put("SystemPrompt", FreehandHarness.SYSTEM_PROMPT);
                    consts.put("SystemPromptWithHistory", FreehandHarness.SYSTEM_PROMPT_WITH_HISTORY);
                    consts.put("HistorySentence", FreehandHarness.HISTORY_SENTENCE);
                    consts.put("KeepToolsPrompt", FreehandHarness.PROMPT);
                    consts.put("KeepToolsAdapterPrompt", FreehandHarness.ADAPTER_PROMPT);
                    consts.put("BashDescription", Bash.DESCRIPTION);
                    consts.put("SkillsHeader", FreehandHarness.SKILLS_HEADER);
                    consts.put("AttachmentsHeader", FreehandHarness.ATTACHMENTS_HEADER);
                    consts.put("TranscriptPlaceholder", FreehandHarness.TRANSCRIPT_PLACEHOLDER);
                    consts.put("HooksNotice", FreehandHarness.HOOKS_NOTICE);
                    consts.put("BashLegacyDescription", FreehandHarness.legacyBashTool("", List.of("sh")).description());
                    String name = str(in, "name");
                    if (!consts.containsKey(name)) throw new IllegalArgumentException("unknown const " + name);
                    return consts.get(name);
                }
                case "tools_line":
                    return FreehandHarness.toolsLine(num(in, "n"), strs(in, "servers"));
                case "core_text":
                    return FreehandHarness.forTest(confOptions(in), List.of("bash", "-lc")).coreText();
                case "compose": {
                    FreehandHarness.Options o = confOptions(map(in, "options"));
                    FreehandHarness a = FreehandHarness.forTest(o, List.of("bash", "-lc"));
                    String system = a.prompt(str(in, "base"));
                    String path = str(in, "transcriptPath");
                    if (!path.isEmpty() && !o.keepTools) system = system.replace(FreehandHarness.TRANSCRIPT_PLACEHOLDER, path);
                    return system;
                }
                case "swap_core":
                    return FreehandHarness.swapCore(str(in, "system"), str(in, "core"), str(in, "repl"), mode(str(in, "mode")));
                case "tool_definition": {
                    Tool t = switch (str(in, "name")) {
                        case "bash" -> Bash.tool(FreehandHarness.forTest(new FreehandHarness.Options(), List.of("bash", "-lc")), null, null, null, null, null);
                        case "history" -> new History(4, null).tool();
                        case "bash_keeptools" -> FreehandHarness.legacyBashTool("", List.of("bash", "-lc"));
                        default -> throw new IllegalArgumentException("unknown tool " + str(in, "name"));
                    };
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("name", t.name());
                    out.put("description", t.description());
                    out.put("inputSchema", t.inputSchema());
                    out.put("openai", Adapters.toOpenAI(List.of(t)).get(0));
                    out.put("anthropic", Adapters.toAnthropic(List.of(t)).get(0));
                    return out;
                }
                case "history_tool": {
                    Tool t = new History(4, null).tool();
                    Map<String, Object> args = map(in, "args");
                    ToolResult res = t.execute(args == null ? new LinkedHashMap<>() : args, null);
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("output", res.output());
                    out.put("isError", res.isError());
                    out.put("metadata", res.metadata());
                    return out;
                }
                case "history_stub":
                    return History.stubText(str(in, "id"));
                default:
                    throw new IllegalArgumentException("unknown op " + op);
            }
        }

        // ---- context_block.json
        static List<String> contextSkills(List<Object> l) {
            List<FreehandHarness.SkillLine> out = new ArrayList<>();
            for (Object o : l) {
                Map<String, Object> m = (Map<String, Object>) o;
                out.add(new FreehandHarness.SkillLine(str(m, "name"), str(m, "description"), str(m, "location"), str(m, "origin")));
            }
            return FreehandHarness.skillLines(out);
        }

        static RunState.CtxInfo info(Map<String, Object> c) {
            RunState.CtxInfo ci = new RunState.CtxInfo();
            ci.skills = contextSkills(list(c, "skills"));
            ci.bridged = num(c, "bridgedTools");
            ci.servers = strs(c, "servers");
            return ci;
        }

        static Object context(Map<String, Object> in) throws Exception {
            synchronized (LOCK) {
                try (AutoCloseable p = pin(str(in, "os"), date(str(in, "date")), str(in, "gitRoot"))) {
                    FreehandHarness.Options o = new FreehandHarness.Options();
                    o.dir = str(in, "cwd");
                    FreehandHarness a = FreehandHarness.forTest(o, List.of(str(in, "shell")));
                    RunState st = new RunState(a, Path.of(str(in, "stateDir")), "openai");
                    st.info = info(in);
                    List<Item.Part> att = new ArrayList<>();
                    for (Object x : list(in, "attachments")) {
                        Map<String, Object> m = (Map<String, Object>) x;
                        Item.Part pt = new Item.Part();
                        pt.type = str(m, "type");
                        pt.blob = str(m, "blob");
                        pt.mimeType = str(m, "mimeType");
                        pt.name = str(m, "name");
                        pt.bytes = num(m, "bytes");
                        att.add(pt);
                    }
                    return st.contextBlock(att);
                }
            }
        }

        // ---- bash_result.json
        static final Pattern ELAPSED = Pattern.compile("\\[exit (-?\\d+), \\d+\\.\\ds\\]$");

        static Object bash(String op, Map<String, Object> in) throws Exception {
            switch (op) {
                case "result": {
                    FreehandHarness.Options o = new FreehandHarness.Options();
                    o.toolOutputMaxChars = num(in, "toolOutputMaxChars");
                    FreehandHarness a = FreehandHarness.forTest(o, List.of("sh", "-c"));
                    String out = str(in, "output");
                    Map<String, Object> r = map(in, "outputRepeat");
                    if (r != null) out = str(r, "text").repeat(num(r, "count")) + str(r, "suffix");
                    return Bash.bashResult(out, a.maxChars(), str(in, "outputFile"), bool(in, "timedOut"), num(in, "timeoutSeconds"), num(in, "exitCode"), num(in, "elapsedMs"));
                }
                case "output_file": {
                    Path dir = Files.createTempDirectory("fh-conf-out-");
                    try {
                        RunState st = new RunState(FreehandHarness.forTest(new FreehandHarness.Options(), List.of("sh", "-c")), dir, "openai");
                        List<Object> out = new ArrayList<>();
                        for (Object v : list(in, "turns")) {
                            st.meta.calls = ((Number) v).intValue();
                            String p = st.saveOutput("x".getBytes(StandardCharsets.UTF_8));
                            out.add(dir.relativize(Path.of(p)).toString().replace('\\', '/'));
                        }
                        return out;
                    } finally {
                        Bridge.deleteTree(dir);
                    }
                }
                case "run": {
                    FreehandHarness.Options o = new FreehandHarness.Options();
                    o.toolOutputMaxChars = num(in, "toolOutputMaxChars");
                    o.defaultTimeoutS = num(in, "defaultTimeoutS");
                    FreehandHarness a = FreehandHarness.forTest(o, List.of("sh", "-c"));
                    Map<String, Object> args = map(in, "args");
                    ToolResult res = Bash.tool(a, null, null, null, null, null).execute(args == null ? new LinkedHashMap<>() : args, null);
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("output", ELAPSED.matcher(res.output()).replaceAll("[exit $1, <S>s]"));
                    out.put("isError", res.isError());
                    return out;
                }
                default:
                    throw new IllegalArgumentException("unknown op " + op);
            }
        }

        // ---- DETAIL normalisation
        static final Pattern DETAIL = Pattern.compile("(not valid JSON: |an item is not a valid object: |invalid JSON arguments: )[^\\n)]*");

        static Object norm(Object v) {
            if (v instanceof String s) {
                return DETAIL.matcher(s).replaceAll(mr -> {
                    String m = mr.group();
                    if (m.endsWith("not a JSON object")) return java.util.regex.Matcher.quoteReplacement(m);
                    return java.util.regex.Matcher.quoteReplacement(mr.group(1) + "<DETAIL>");
                });
            }
            if (v instanceof List<?> l) {
                List<Object> out = new ArrayList<>();
                for (Object x : l) out.add(norm(x));
                return out;
            }
            if (v instanceof Map<?, ?> m) {
                Map<String, Object> out = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : m.entrySet()) out.put((String) e.getKey(), norm(e.getValue()));
                return out;
            }
            return v;
        }

        // ---- tn_tool.json
        static Tool confTool(Map<String, Object> m) {
            Map<String, Object> res = map(m, "result");
            Map<String, Object> schema = map(m, "inputSchema");
            String source = str(m, "source");
            if (source.isEmpty()) source = "custom";
            String src = source;
            return new Tool() {
                @Override public String name() { return str(m, "name"); }
                @Override public String description() { return str(m, "description"); }
                @Override public Map<String, Object> inputSchema() { return schema; }
                @Override public String source() { return src; }
                @Override public io.github.muthuishere.toolnexus.ToolHints hints() { return null; }
                @Override public ToolResult execute(Map<String, Object> args, ToolContext tc) {
                    if (bool(res, "panic")) throw new IllegalStateException("boom");
                    if (bool(res, "pending")) return ToolResult.pending(new Request("req-1", "approval", "Need approval"));
                    String out = str(res, "output");
                    if (bool(res, "echoArgs")) out = GoJson.compactJSON(args);
                    if (bool(res, "echoCallId")) out = tc.callId();
                    List<ContentPart> parts = new ArrayList<>();
                    for (Object x : list(res, "parts")) {
                        Map<String, Object> p = (Map<String, Object>) x;
                        ContentPart cp = ContentPart.ofBase64(str(p, "type"), str(p, "mimeType"), str(p, "dataBase64"));
                        if (!str(p, "name").isEmpty()) cp = cp.withName(str(p, "name"));
                        parts.add(cp);
                    }
                    return new ToolResult(out, bool(res, "isError"), null, parts.isEmpty() ? null : parts);
                }
            };
        }

        static LlmClient.Hooks confHooks(Map<String, Object> h) {
            if (h == null) return null;
            LlmClient.Hooks hooks = new LlmClient.Hooks();
            Map<String, Object> bt = map(h, "beforeTool");
            if (bt != null) {
                hooks.beforeTool = ev -> {
                    if (!str(bt, "error").isEmpty()) throw new IllegalStateException(str(bt, "error"));
                    if (bool(bt, "describe")) {
                        return LlmClient.ToolOverride.withResult(ToolResult.ok("BeforeTool name=" + ev.name() + " id=" + ev.id() + " parent=" + ev.parentId() + " args=" + GoJson.compactJSON(ev.args())));
                    }
                    Map<String, Object> r = map(bt, "result");
                    if (r != null) return LlmClient.ToolOverride.withResult(bool(r, "isError") ? ToolResult.error(str(r, "output")) : ToolResult.ok(str(r, "output")));
                    Map<String, Object> a = map(bt, "args");
                    if (a != null) return LlmClient.ToolOverride.withArgs(a);
                    return null;
                };
            }
            Map<String, Object> at = map(h, "afterTool");
            if (at != null) {
                hooks.afterTool = ev -> {
                    if (!str(at, "error").isEmpty()) throw new IllegalStateException(str(at, "error"));
                    if (!str(at, "output").isEmpty()) return LlmClient.ToolOverride.withResult(ToolResult.ok(str(at, "output")));
                    return null;
                };
            }
            return hooks;
        }

        static Object tnTool(String op, Map<String, Object> in) throws Exception {
            switch (op) {
                case "script": return Bridge.SCRIPT;
                case "usage": return Bridge.USAGE_LINE;
                case "list_desc": return Bridge.listDesc(str(in, "description"));
                case "dispatch": return dispatch(in);
                case "script_run": return scriptRun(in);
                default: throw new IllegalArgumentException("unknown op " + op);
            }
        }

        static final String RUN_TOKEN = "abcdef01";

        static Object dispatch(Map<String, Object> in) throws Exception {
            Toolkit tk = Toolkit.empty();
            List<Tool> tools = new ArrayList<>();
            for (Object o : list(in, "tools")) tools.add(confTool((Map<String, Object>) o));
            tk.register(tools.toArray(new Tool[0]));
            Path state = Files.createTempDirectory("fh-conf-state-").toRealPath();
            try {
                RunState st = new RunState(FreehandHarness.forTest(new FreehandHarness.Options(), List.of("sh", "-c")), state, "openai");
                LlmClient.Hooks hooks = confHooks(map(in, "hooks"));
                Bridge b = new Bridge(state, new AtomicLong(), run -> hooks);
                b.register(RUN_TOKEN, new Bridge.BridgeRun(new Bridge.ToolSet(tk, tools), str(in, "parent"), st::saveToolParts, null));
                if (bool(in, "bridgeClosed")) b.markClosed();
                String body = str(in, "bodyRaw");
                if (body.isEmpty()) {
                    Map<String, Object> req = map(in, "request");
                    String run = str(req, "run");
                    if (run.isEmpty()) run = RUN_TOKEN;
                    body = "{\"op\":\"" + str(req, "op") + "\",\"parent\":\"" + str(in, "parent") + "\",\"run\":\"" + run + "\"";
                    body += ",\"name\":\"" + str(req, "name") + "\"";
                    if (req.get("args") instanceof String a) body += ",\"args\":" + a;
                    body += "}";
                }
                Bridge.Reply r = b.dispatch(body.getBytes(StandardCharsets.UTF_8));
                int code = 0;
                String stream = "stdout";
                if (r.status().equals("ok")) {
                    // exit 0
                } else if (r.status().equals("err")) {
                    code = 1;
                } else if (r.status().startsWith("exit ")) {
                    code = Integer.parseInt(r.status().substring(5).trim());
                    stream = "stderr";
                }
                Map<String, Object> res = new LinkedHashMap<>();
                res.put("status", r.status());
                res.put("exitCode", code);
                res.put("stream", stream);
                res.put("output", r.out().replace(state.toString(), "{STATE}"));
                return norm(res);
            } finally {
                Bridge.deleteTree(state);
            }
        }

        static Object scriptRun(Map<String, Object> in) throws Exception {
            Path dir = Files.createTempDirectory("fh-conf-sh-");
            try {
                Path script = dir.resolve("tn-tool");
                Files.writeString(script, Bridge.SCRIPT);
                Path bridgeDir = dir.resolve("bridge");
                Files.createDirectory(bridgeDir);
                List<String> cmd = new ArrayList<>(List.of("sh", script.toString()));
                cmd.addAll(strs(in, "args"));
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.environment().clear();
                pb.environment().put("PATH", System.getenv("PATH"));
                switch (str(in, "bridge")) {
                    case "fifo" -> {
                        Process mk = new ProcessBuilder("mkfifo", bridgeDir.resolve("req").toString()).redirectErrorStream(true).start();
                        mk.getInputStream().readAllBytes();
                        mk.waitFor();
                        pb.environment().put("TOOLNEXUS_BRIDGE", bridgeDir.toString());
                    }
                    case "nofifo" -> pb.environment().put("TOOLNEXUS_BRIDGE", bridgeDir.toString());
                    default -> { }
                }
                Process p = pb.start();
                p.getOutputStream().close();
                byte[][] so = new byte[2][];
                Thread t1 = new Thread(() -> { try { so[0] = p.getInputStream().readAllBytes(); } catch (IOException e) { so[0] = new byte[0]; } });
                Thread t2 = new Thread(() -> { try { so[1] = p.getErrorStream().readAllBytes(); } catch (IOException e) { so[1] = new byte[0]; } });
                t1.start();
                t2.start();
                int code = p.waitFor();
                t1.join();
                t2.join();
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("exitCode", code);
                out.put("stdout", new String(so[0], StandardCharsets.UTF_8));
                out.put("stderr", new String(so[1], StandardCharsets.UTF_8));
                return out;
            } finally {
                Bridge.deleteTree(dir);
            }
        }

        // ---- transcript.json and meter.json sessions
        static Object subst(Object v, String cwd, String state) {
            String s = GoJson.compact(v, true, false).replace("{CWD}", GoJson.escaped(cwd)).replace("{STATE}", GoJson.escaped(state));
            return GoJson.parse(s);
        }

        static Object unsubst(Object v, String cwd, String state) {
            String s = GoJson.compact(v, true, false);
            String cj = GoJson.escaped(cwd), sj = GoJson.escaped(state);
            s = s.replace(cj, "{CWD}").replace(sj, "{STATE}");
            return GoJson.parse(s);
        }

        static Object session(Map<String, Object> in0) throws Exception {
            Map<String, Object> ctx0 = map(in0, "context");
            synchronized (LOCK) {
                try (AutoCloseable p = pin(str(ctx0, "os"), date(str(ctx0, "date")), str(ctx0, "gitRoot"))) {
                    return sessionPinned(in0);
                }
            }
        }

        static List<Object> blobs(Path dir) throws IOException {
            List<Object> out = new ArrayList<>();
            Path b = dir.resolve("blobs");
            if (!Files.isDirectory(b)) return out;
            List<Path> files = new ArrayList<>();
            try (var s = Files.list(b)) {
                s.sorted().forEach(files::add);
            }
            for (Path f : files) {
                if (!Files.isRegularFile(f)) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", f.getFileName().toString());
                m.put("bytes", Files.size(f));
                out.add(m);
            }
            return out;
        }

        static Object sessionPinned(Map<String, Object> in0) throws Exception {
            Path cwdP = Files.createTempDirectory("fh-conf-cwd-").toRealPath();
            Path stateP = Files.createTempDirectory("fh-conf-state-").toRealPath();
            String cwd = cwdP.toString(), state = stateP.toString();
            try {
                Map<String, Object> in = (Map<String, Object>) subst(in0, cwd, state);
                Map<String, Object> files = map(in, "files");
                if (files != null) {
                    for (Map.Entry<String, Object> e : files.entrySet()) {
                        Files.write(cwdP.resolve(e.getKey()), Base64.getDecoder().decode(str((Map<String, Object>) e.getValue(), "base64")));
                    }
                }
                String style = str(in, "style");
                if (style.isEmpty()) style = "openai";
                Map<String, Object> ov = map(in, "options");
                List<Object> edits = new ArrayList<>();
                Double[] curCost = {null};
                FreehandHarness.Options o = new FreehandHarness.Options();
                o.stateDir = state;
                o.dir = cwd;
                o.noMeter = bool(ov, "noMeter");
                o.contextWindow = num(ov, "contextWindow");
                o.imageMaxBytes = num(ov, "imageMaxBytes");
                o.keepHistoryTool = bool(ov, "keepHistoryTool");
                o.onTranscriptEdit = e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("turn", e.turn());
                    m.put("when", e.when());
                    m.put("itemsBefore", e.itemsBefore());
                    m.put("itemsAfter", e.itemsAfter());
                    m.put("result", e.result());
                    m.put("reason", e.reason());
                    edits.add(m);
                };
                if (bool(ov, "cost")) o.cost = u -> curCost[0] == null ? OptionalDouble.empty() : OptionalDouble.of(curCost[0]);
                Map<String, Object> context = map(in, "context");
                String shell = str(context, "shell");
                if (shell.isEmpty()) shell = "bash";
                FreehandHarness a = FreehandHarness.forTest(o, List.of(shell, "-lc"));
                LlmClient.Hooks hooks = a.transcriptHooks();
                ZonedDateTime t0 = date(str(context, "date"));
                RunInfo[] ri = {null};
                RunState[] st = {null};
                Runnable attach = () -> {
                    ri[0] = RunInfo.of("", "anthropic".equals(a == null ? "" : style0(in)) ? "anthropic" : "openai", null);
                    st[0] = a.attachRun(ri[0], null, null, false);
                    if (st[0] == null) throw new IllegalStateException("no run state");
                    synchronized (st[0]) {
                        st[0].info = info(context);
                        st[0].start = t0;
                    }
                };
                attach.run();
                List<Object> results = new ArrayList<>();
                List<Object> lines = new ArrayList<>();
                for (Object so : list(in, "steps")) {
                    Map<String, Object> step = (Map<String, Object>) so;
                    edits.clear();
                    Map<String, Object> res = new LinkedHashMap<>();
                    ZonedDateTime at = t0.plus(Duration.ofMillis(num(step, "elapsedMs")));
                    FreehandHarness.nowFunc = () -> at;
                    String d = str(step, "do");
                    Map<String, Object>[] resBox = new Map[] {res};
                    Exception[] err = {null};
                    RunInfo.runWith(ri[0], () -> {
                        try {
                            switch (d) {
                                case "sync" -> {
                                    List<Object> messages = list(step, "messages");
                                    if ("after-round".equals(str(step, "when"))) {
                                        hooks.afterRound.apply(new LlmClient.AfterRoundEvent(num(step, "turn"), false, "", messages));
                                    } else {
                                        LlmClient.LLMOverride o2 = hooks.beforeLLM.apply(new LlmClient.BeforeLLMEvent(messages, null, null, num(step, "turn")));
                                        if (o2 != null) res.put("send", o2.send());
                                    }
                                }
                                case "usage" -> {
                                    Map<String, Object> u = map(step, "usage");
                                    curCost[0] = step.get("cost") instanceof Number n ? n.doubleValue() : null;
                                    LlmClient.Usage usage = new LlmClient.Usage();
                                    usage.promptTokens = num(u, "prompt");
                                    usage.completionTokens = num(u, "completion");
                                    usage.cacheReadTokens = num(u, "cacheRead");
                                    usage.cacheWriteTokens = num(u, "cacheWrite");
                                    hooks.afterLLM.accept(new LlmClient.AfterLLMEvent(null, "m", 0, usage));
                                    String line;
                                    synchronized (st[0]) {
                                        line = st[0].pending == null ? "" : st[0].pending.line();
                                    }
                                    res.put("line", line);
                                    lines.add(line);
                                }
                                case "edit" -> {
                                    byte[] raw;
                                    if (step.get("file") instanceof String s) raw = s.getBytes(StandardCharsets.UTF_8);
                                    else raw = GoJson.indented(step.get("file"), false, false).getBytes(StandardCharsets.UTF_8);
                                    Files.write(stateP.resolve("transcript.json"), raw);
                                }
                                case "rejected" -> {
                                    LlmClient.LLMOverride o2 = a.clientOverrides().onRejected.apply(new LlmClient.RejectedEvent(0, num(step, "status"), str(step, "body"), null));
                                    res.put("retried", o2 != null);
                                    if (o2 != null) res.put("send", o2.send());
                                }
                                case "newrun" -> {
                                    a.endRun(ri[0].id(), st[0]);
                                    attach.run();
                                }
                                default -> throw new IllegalArgumentException("unknown step " + d);
                            }
                        } catch (Exception e) {
                            err[0] = e;
                        }
                    });
                    if (err[0] != null) throw err[0];
                    Path tf = stateP.resolve("transcript.json");
                    if (Files.exists(tf)) {
                        try {
                            Object parsed = GoJson.parse(Files.readString(tf));
                            res.put("items", parsed instanceof Map<?, ?> m ? m.get("items") : null);
                        } catch (RuntimeException e) {
                            res.put("items", "<not JSON>");
                        }
                    }
                    List<Object> bl = blobs(stateP);
                    if (!bl.isEmpty()) res.put("blobs", bl);
                    if (!edits.isEmpty()) res.put("edits", new ArrayList<>(edits));
                    results.add(unsubst(norm(plain(res)), cwd, state));
                }
                if ("lines".equals(str(in, "project"))) return lines;
                return results;
            } finally {
                Bridge.deleteTree(cwdP);
                Bridge.deleteTree(stateP);
            }
        }

        static String style0(Map<String, Object> in) {
            String s = str(in, "style");
            return s.isEmpty() ? "openai" : s;
        }

        static Object keepMeter(Map<String, Object> in) {
            Function<FreehandHarness.MeterUsage, OptionalDouble> cost = null;
            if (in.get("cost") instanceof Number c) {
                double v = c.doubleValue();
                cost = u -> OptionalDouble.of(v);
            } else if (bool(in, "costUnknown")) {
                cost = u -> OptionalDouble.empty();
            }
            FreehandHarness.Meter m = new FreehandHarness.Meter(cost);
            Map<String, Object> ev = map(in, "event");
            if (ev != null) {
                double share = ev.get("cacheHitShare") instanceof Number n ? n.doubleValue() : 0;
                m.observe(new LlmClient.MetricEvent.Llm("m", "ok", 0, num(ev, "prompt"), num(ev, "completion"), num(ev, "cacheRead"), num(ev, "cacheWrite"), share));
            }
            return m.line();
        }
    }
}
