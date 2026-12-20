package io.github.muthuishere.toolnexus.harness.freehand;

import io.github.muthuishere.toolnexus.ClientOverrides;
import io.github.muthuishere.toolnexus.ContentPart;
import io.github.muthuishere.toolnexus.Harness;
import io.github.muthuishere.toolnexus.Harnesses;
import io.github.muthuishere.toolnexus.LlmClient;
import io.github.muthuishere.toolnexus.RunEnder;
import io.github.muthuishere.toolnexus.RunInfo;
import io.github.muthuishere.toolnexus.RunTools;
import io.github.muthuishere.toolnexus.Tool;
import io.github.muthuishere.toolnexus.ToolContext;
import io.github.muthuishere.toolnexus.ToolResult;
import io.github.muthuishere.toolnexus.Toolkit;
import io.github.muthuishere.toolnexus.SkillSource;
import io.github.muthuishere.toolnexus.coderuntime.Which;
import io.github.muthuishere.toolnexus.harness.FnTool;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * An OPT-IN harness style modelled on Microsoft's FreeHand: the model gets a shell, its own context and a meter, and
 * decides everything else (SPEC 8D freehand).
 *
 * <p>It is a {@link Harness} adapter: it runs over the HOST's client (HTTP or in-process) and the HOST's toolkit,
 * appends to the host's system prompt, chains after the host's hooks, and offers {@code bash} as a normal toolkit tool
 * so permission rules, beforeTool/afterTool and turn cancellation apply to it.
 *
 * <p>By default the model sees exactly one tool, {@code bash} (plus any relay tools). Every other host tool (MCP,
 * custom, native, HTTP, A2A, media, skill) stays callable from bash through {@code tn-tool list [PREFIX] | help NAME
 * | call NAME '<json>'}, gated by the host's hooks like a model call. The model's context is the file
 * {@code <stateDir>/transcript.json}: the harness writes it after every turn, and when the model edits it with bash,
 * the edited version is what is sent next. The host's conversation store keeps the unedited messages.
 * {@link Options#keepTools} restores the 0.32 surface.
 *
 * <pre>
 * LlmClient c = FreehandHarness.attach(hostClient, new FreehandHarness.Options().acknowledgeTrusted(true));
 * c.run("...", hostToolkit);   // MCP tools and skills reachable via tn-tool
 * c.close();                   // removes the tn-tool bridge and temp state
 * </pre>
 */
public final class FreehandHarness implements Harness, RunTools, RunEnder {
    /** The only placeholder of {@link #SYSTEM_PROMPT}. */
    public static final String TRANSCRIPT_PLACEHOLDER = "{transcript_path}";

    private static final String P1 = "You are a coding agent running inside a minimal framework: one loop sends this conversation to you, runs the tool you call, and appends its result. Nothing else is decided for you. How you approach the task, how you use your context and when you stop are yours to manage; do the task as efficiently and accurately as you can.";
    private static final String P2 = "Tool: bash. Set timeout_s for a slow command; for a long job, start it detached and log to a file (nohup CMD > LOG 2>&1 &), then read the log later.";
    private static final String P3 = "Your context is the file {transcript_path}, written by the framework after every turn. You can edit it with bash to remove, shorten or reorganize anything; if the file changed, your version is what is sent next. Keep it small and relevant. To look at an image, add {\"type\":\"image\",\"url\":\"file:///path/to/image.png\"} as a part of an item in that file; you will see it on the next turn.";
    private static final String P4 = "After every turn the framework appends one line with the turn number, the context size, tokens and cost so far, and elapsed time. When the task is done, reply without calling a tool: that reply ends the task, so say what was produced and where.";

    /** The pinned freehand system prompt (SPEC 8D, byte-pinned); {transcript_path} is replaced per run. */
    public static final String SYSTEM_PROMPT = P1 + "\n\n" + P2 + "\n\n" + P3 + "\n\n" + P4;

    /** Added after the third paragraph with {@link Options#keepHistoryTool}. */
    public static final String HISTORY_SENTENCE = "Your context is also yours to prune with the history tool: history drop=[call ids] stubs those tool results.";

    /** {@link #SYSTEM_PROMPT} with {@link #HISTORY_SENTENCE}. */
    public static final String SYSTEM_PROMPT_WITH_HISTORY = P1 + "\n\n" + P2 + "\n\n" + P3 + "\n\n" + HISTORY_SENTENCE + "\n\n" + P4;

    /** The KeepTools prompt when hideOtherBuiltins makes bash the model's only built-in tool (the 0.32 text, unchanged). */
    public static final String PROMPT = "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with stubs. Work until the task is done, then answer briefly.";

    /** The KeepTools prompt: it adds bash and history to whatever else the host provides (the 0.32 text, unchanged). */
    public static final String ADAPTER_PROMPT = "You also have bash, for running shell commands, writing scripts and inspecting files (set timeout_seconds for slow commands). Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with short stubs. Work until the task is done, then answer briefly.";

    /** Opens the skills lines of the first-message context block. */
    public static final String SKILLS_HEADER = "Skills (read a skill's SKILL.md when a task matches):";
    /** Opens the attachment lines of the context block. */
    public static final String ATTACHMENTS_HEADER = "Attachments (files on disk, open them from bash):";

    /** Printed to stderr once per process by the constructor when {@link Options#hooks} is null. */
    public static final String HOOKS_NOTICE = "toolnexus/freehand: calls made through tn-tool pass Options.Hooks or the hooks of the client the adapter is layered on; with neither they run ungated";

    static final long DEFAULT_IMAGE_MAX_BYTES = 20L << 20;

    /** How the freehand prompt joins the host's system prompt. */
    public enum PromptMode {
        /** Puts the freehand prompt after the host's (default). */
        APPEND,
        /** Puts it before the host's. */
        PREPEND,
        /** Discards the host's prompt. Only on explicit opt-in. */
        REPLACE
    }

    /** One model call's usage as the meter sees it. {@code turn} and {@code line} are set on the value onMeter receives. */
    public record MeterUsage(String model, long contextTokens, long promptTokens, long completionTokens,
                             long cacheReadTokens, long cacheWriteTokens, double cacheHitShare, int turn, String line) {
        public MeterUsage(String model, long contextTokens, long promptTokens, long completionTokens,
                          long cacheReadTokens, long cacheWriteTokens, double cacheHitShare) {
            this(model, contextTokens, promptTokens, completionTokens, cacheReadTokens, cacheWriteTokens, cacheHitShare, 0, "");
        }

        MeterUsage withLine(String l) {
            return new MeterUsage(model, contextTokens, promptTokens, completionTokens, cacheReadTokens, cacheWriteTokens, cacheHitShare, turn, l);
        }
    }

    /** Configures the KeepTools (0.32) meter line. Deprecated: the default surface always meters; use {@link Options#cost}. */
    public static final class MeterOptions {
        /** Prices one call. Return empty when the price is unknown; the line then says "cost n/a" (never 0). */
        public Function<MeterUsage, OptionalDouble> cost;

        public MeterOptions cost(Function<MeterUsage, OptionalDouble> v) { this.cost = v; return this; }
    }

    /** What happened to a model edit of transcript.json. */
    public record TranscriptEdit(int turn, String when, int itemsBefore, int itemsAfter, int bytesBefore, int bytesAfter,
                                 String result, String reason) {
        TranscriptEdit withTurn(int t) {
            return new TranscriptEdit(t, when, itemsBefore, itemsAfter, bytesBefore, bytesAfter, result, reason);
        }
    }

    /** Configures the adapter. */
    public static final class Options {
        /** The working directory of bash ("" = the process's). */
        public String dir = "";
        /** The command prefix the bash tool runs; default {@code ["bash","-lc"]}. */
        public List<String> shell = List.of();
        /** Silences the one-time trusted-mode warning. It does NOT bypass any gate. */
        public boolean acknowledgeTrusted;
        /** Replaces the pinned prompt (it may use {transcript_path}); {@link #promptMode} places it (default append). */
        public String prompt = "";
        public PromptMode promptMode = PromptMode.APPEND;
        /** Restores the 0.32 surface: every host tool a model tool, history added, no tn-tool, no transcript file. */
        public boolean keepTools;
        /** Adds the history tool to the one-tool surface, and its sentence to the prompt. */
        public boolean keepHistoryTool;
        /** Host tools that stay model tools beside bash on the default surface (not bridged). */
        public List<String> modelTools = List.of();
        /** Drops the toolkit's other built-in tools under keepTools. Deprecated: only keepTools reads it. */
        public boolean hideOtherBuiltins;
        /** Gates calls made through tn-tool; null = the hooks of the client running the run (RunInfo.hostHooks). */
        public LlmClient.Hooks hooks;
        /** Batches history drops (keepTools, keepHistoryTool): at most once per this many model calls (0 = 4). */
        public int pruneEveryTurns;
        /** Told which ids were actually stubbed when a batch applies. */
        public Consumer<History.PruneEvent> onPrune;
        /** The keepTools (0.32) meter line. Deprecated: the default surface always meters. */
        public MeterOptions meter;
        /** Leaves stop recovery on (and, under keepTools, the host's reactive compaction). */
        public boolean keepHostCompaction;
        /** Suggested when the host set none; a host maxTurns always wins. */
        public int maxTurns;
        /** The PATH used to find the shell (null = the process's PATH). */
        public String path;
        /** Holds transcript.json, blobs/ and outputs/. Empty = a private temp dir per run, removed on close. */
        public String stateDir = "";
        /** Bash's timeout when the model sets none (0 = 120). */
        public int defaultTimeoutS;
        /** Cuts longer bash output in the middle (0 = 40000; negative = no cap). */
        public int toolOutputMaxChars;
        /** Caps an image the model adds by path (0 = 20 MiB). */
        public long imageMaxBytes;
        /** Turns the meter note off. */
        public boolean noMeter;
        /** Prices one model call; empty = unknown (the cost segment is then omitted, never shown as zero). */
        public Function<MeterUsage, OptionalDouble> cost;
        /** The model's window in tokens, for the meter (0 = unknown). */
        public int contextWindow;
        /** Receives each model call's usage and meter line. */
        public Consumer<MeterUsage> onMeter;
        /** Told of every adopted, refused or rolled-back edit. */
        public Consumer<TranscriptEdit> onTranscriptEdit;
        /** Removes environment variables matching these glob patterns from bash's environment. */
        public List<String> excludeEnv = List.of();
        /** The transcript path the prompt names, when the shell sees the state directory under another path. */
        public String transcriptPathInShell = "";

        public Options dir(String v) { this.dir = v; return this; }
        public Options shell(List<String> v) { this.shell = v; return this; }
        public Options acknowledgeTrusted(boolean v) { this.acknowledgeTrusted = v; return this; }
        public Options prompt(String v) { this.prompt = v; return this; }
        public Options promptMode(PromptMode v) { this.promptMode = v; return this; }
        public Options keepTools(boolean v) { this.keepTools = v; return this; }
        public Options keepHistoryTool(boolean v) { this.keepHistoryTool = v; return this; }
        public Options modelTools(List<String> v) { this.modelTools = v; return this; }
        public Options hideOtherBuiltins(boolean v) { this.hideOtherBuiltins = v; return this; }
        public Options hooks(LlmClient.Hooks v) { this.hooks = v; return this; }
        public Options pruneEveryTurns(int v) { this.pruneEveryTurns = v; return this; }
        public Options onPrune(Consumer<History.PruneEvent> v) { this.onPrune = v; return this; }
        public Options meter(MeterOptions v) { this.meter = v; return this; }
        public Options keepHostCompaction(boolean v) { this.keepHostCompaction = v; return this; }
        public Options maxTurns(int v) { this.maxTurns = v; return this; }
        public Options path(String v) { this.path = v; return this; }
        public Options stateDir(String v) { this.stateDir = v; return this; }
        public Options defaultTimeoutS(int v) { this.defaultTimeoutS = v; return this; }
        public Options toolOutputMaxChars(int v) { this.toolOutputMaxChars = v; return this; }
        public Options imageMaxBytes(long v) { this.imageMaxBytes = v; return this; }
        public Options noMeter(boolean v) { this.noMeter = v; return this; }
        public Options cost(Function<MeterUsage, OptionalDouble> v) { this.cost = v; return this; }
        public Options contextWindow(int v) { this.contextWindow = v; return this; }
        public Options onMeter(Consumer<MeterUsage> v) { this.onMeter = v; return this; }
        public Options onTranscriptEdit(Consumer<TranscriptEdit> v) { this.onTranscriptEdit = v; return this; }
        public Options excludeEnv(List<String> v) { this.excludeEnv = v; return this; }
        public Options transcriptPathInShell(String v) { this.transcriptPathInShell = v; return this; }
    }

    // ---- test seams (the fixture pins the clock, the OS name and the git root) -----------------

    static volatile Supplier<ZonedDateTime> nowFunc = ZonedDateTime::now;
    static volatile String osName = goOs();
    static volatile Function<String, String> gitRootFunc = FreehandHarness::gitRoot;
    private static volatile PrintStream warnOut = System.err;
    private static final AtomicBoolean WARNED = new AtomicBoolean();
    private static final AtomicBoolean HOOKS_WARNED = new AtomicBoolean();

    /** Redirects the one-time stderr notices and re-arms them (tests). */
    static Runnable setWarnOutputForTest(PrintStream w) {
        PrintStream old = warnOut;
        warnOut = w;
        WARNED.set(false);
        HOOKS_WARNED.set(false);
        return () -> warnOut = old;
    }

    static ZonedDateTime now() { return nowFunc.get(); }

    private static String goOs() {
        String n = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (n.contains("mac") || n.contains("darwin")) return "darwin";
        if (n.contains("win")) return "windows";
        return "linux";
    }

    private static String gitRoot(String dir) {
        try {
            Process p = new ProcessBuilder("git", "-C", dir, "rev-parse", "--show-toplevel").redirectErrorStream(false)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            p.getOutputStream().close();
            byte[] out = p.getInputStream().readAllBytes();
            if (!p.waitFor(2, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return "";
            }
            return p.exitValue() == 0 ? new String(out, StandardCharsets.UTF_8).strip() : "";
        } catch (IOException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    // ---- the adapter ---------------------------------------------------------------------------

    private final Options o;
    private final List<String> shell;
    private final History history;
    private final LlmClient.Hooks hooks;
    private final Meter meter; // keepTools only
    private final AtomicBoolean closed = new AtomicBoolean();

    private Bridge bridge;
    private IOException bridgeErr;
    private final AtomicLong seq = new AtomicLong();
    private final AtomicBoolean fallbackWarned = new AtomicBoolean();
    private final AtomicBoolean stateWarned = new AtomicBoolean();
    private final Map<String, RunState> runs = new HashMap<>();
    private final Map<String, Integer> busy = new HashMap<>();
    private String tempRoot = "";

    /** Builds the adapter. Throws {@link ShellMissingException} when the shell is absent. */
    public FreehandHarness(Options o) {
        this(o, true);
    }

    private FreehandHarness(Options o, boolean notice) {
        this.o = o == null ? new Options() : o;
        this.shell = this.o.shell == null || this.o.shell.isEmpty() ? List.of("bash", "-lc") : List.copyOf(this.o.shell);
        if (Which.find(shell.get(0), this.o.path) == null) throw new ShellMissingException(shell.get(0));
        int every = this.o.pruneEveryTurns == 0 ? 4 : this.o.pruneEveryTurns;
        this.history = new History(every, this.o.onPrune);
        if (this.o.keepTools) {
            List<LlmClient.Hooks> hs = new ArrayList<>();
            hs.add(history.hook());
            if (this.o.meter != null) {
                this.meter = new Meter(this.o.meter.cost);
                hs.add(meter.hook());
            } else {
                this.meter = null;
            }
            this.hooks = Harnesses.chainHooks(hs.toArray(new LlmClient.Hooks[0]));
        } else {
            this.meter = null;
            this.hooks = transcriptHooks();
        }
        warn();
        if (notice && !this.o.keepTools && this.o.hooks == null && HOOKS_WARNED.compareAndSet(false, true)) {
            warnOut.println(HOOKS_NOTICE);
        }
    }

    private void warn() {
        if (o.acknowledgeTrusted) return;
        if (WARNED.compareAndSet(false, true)) {
            warnOut.println("toolnexus/freehand: trusted mode - the model runs shell commands and manages its own context (host permission rules and hooks still apply). Set acknowledgeTrusted to silence.");
        }
    }

    /** For the conformance driver: an adapter that skips the shell lookup and the notices. */
    static FreehandHarness forTest(Options o, List<String> shell) {
        return new FreehandHarness(o, shell);
    }

    private FreehandHarness(Options o, List<String> shell) {
        this.o = o;
        this.shell = shell;
        this.history = new History(o.pruneEveryTurns == 0 ? 4 : o.pruneEveryTurns, o.onPrune);
        this.meter = null;
        this.hooks = transcriptHooks();
    }

    /** Registers the {@code freehand} harness in the registry (idempotent). */
    public static void register() {
        Harnesses.register("freehand", Harness.API, cfg -> {
            if (cfg == null) return new FreehandHarness(new Options());
            if (cfg instanceof Options v) return new FreehandHarness(v);
            throw new IllegalArgumentException("toolnexus/freehand: config must be FreehandHarness.Options, got " + cfg.getClass().getName());
        });
    }

    /** Builds the adapter and layers it on {@code c}: the host's client, hooks and prompt intact. */
    public static LlmClient attach(LlmClient c, Options o) {
        return c.withHarness(new FreehandHarness(o, false));
    }

    Options options() { return o; }

    List<String> shell() { return shell; }

    History history() { return history; }

    /** The tn-tool directory, "" before the first run with bridged tools and after close. */
    public synchronized String bridgeDir() {
        return bridge == null ? "" : bridge.dir();
    }

    /** The 0.32 building blocks without an adapter: the 0.32 bash tool for {@code o} and the history tool of {@code h}. */
    public static List<Tool> tools(Options o, History h) {
        List<String> sh = o.shell == null || o.shell.isEmpty() ? List.of("bash", "-lc") : o.shell;
        return List.of(legacyBashTool(o.dir, sh), h.tool());
    }

    /** The exported prune hook over {@code h}, for hosts that compose their own harness. */
    public static LlmClient.Hooks historyHook(History h) {
        return h.hook();
    }

    // ---- prompt ---------------------------------------------------------------------------------

    /** The prompt text {@link #prompt} places: Options.prompt, else the pinned prompt (KeepTools: the 0.32 text). */
    String coreText() {
        if (o.prompt != null && !o.prompt.isEmpty()) return o.prompt;
        if (!o.keepTools) return o.keepHistoryTool ? SYSTEM_PROMPT_WITH_HISTORY : SYSTEM_PROMPT;
        return o.hideOtherBuiltins ? PROMPT : ADAPTER_PROMPT;
    }

    @Override
    public String prompt(String base) {
        String p = coreText();
        PromptMode mode = o.promptMode == null ? PromptMode.APPEND : o.promptMode;
        if (mode == PromptMode.REPLACE || base == null || base.isEmpty()) return p;
        if (mode == PromptMode.PREPEND) return p + "\n\n" + base;
        return base + "\n\n" + p;
    }

    /** Replaces the core text {@link #prompt} placed in {@code system} with {@code repl}. */
    static String swapCore(String system, String core, String repl, PromptMode mode) {
        if (core.equals(repl)) return system;
        if (system.equals(core)) return repl;
        if (mode == PromptMode.PREPEND && system.startsWith(core + "\n\n")) return repl + system.substring(core.length());
        if (mode != PromptMode.PREPEND && system.endsWith("\n\n" + core)) return system.substring(0, system.length() - core.length()) + repl;
        int i = system.lastIndexOf(core);
        if (i >= 0) return system.substring(0, i) + repl + system.substring(i + core.length());
        return system;
    }

    /** The context-block line naming the n bridged tools and the MCP servers they come from. */
    static String toolsLine(int n, List<String> servers) {
        String s = servers == null || servers.isEmpty() ? "" : " (" + String.join(", ", servers) + ")";
        return n + " more tools are reachable from bash" + s + ": tn-tool list [PREFIX] to see them, tn-tool help NAME for one's input, tn-tool call NAME '<json>' to call one.";
    }

    // ---- tools ----------------------------------------------------------------------------------

    /** For a caller without a run; the loop uses {@link #toolsForRun}. */
    @Override
    public Toolkit tools(Toolkit base) {
        return toolsForRun(null, base);
    }

    private boolean keepModelTool(String name) {
        if ("bash".equals(name) || "history".equals(name)) return false;
        return o.modelTools != null && o.modelTools.contains(name);
    }

    /**
     * By default the result offers exactly bash (then history with keepHistoryTool), plus base's relay tools, the
     * modelTools, and nothing else: builtins other than bash are dropped; every other tool of base is bridged. It
     * also opens the run's state (transcript.json) and carries the run's system prompt (the transcript path filled
     * in) in place of the core skills catalog. With keepTools it is the 0.32 mapping. {@code base} is not modified.
     */
    @Override
    public Toolkit toolsForRun(RunInfo run, Toolkit base) {
        if (o.keepTools) return keepTools(base);
        io.github.muthuishere.toolnexus.ToolHints bashHints = null;
        List<Tool> relays = new ArrayList<>(), bridged = new ArrayList<>(), kept = new ArrayList<>();
        if (base != null) {
            for (Tool t : base.tools()) {
                if (keepModelTool(t.name())) kept.add(t);
                else if ("bash".equals(t.name())) bashHints = t.hints();
                else if ("relay".equals(t.source())) relays.add(t);
                else if ("builtin".equals(t.source())) continue;
                else bridged.add(t);
            }
        }
        Bridge br = null;
        Bridge.ToolSet set = null;
        boolean fellBack = false;
        if (!bridged.isEmpty()) {
            try {
                br = ensureBridge();
                set = new Bridge.ToolSet(base, bridged);
            } catch (IOException | RuntimeException e) {
                if (fallbackWarned.compareAndSet(false, true)) {
                    warnOut.println("toolnexus/freehand: " + e.getMessage() + "; offering the host tools as model tools (KeepTools) instead");
                }
                fellBack = true;
            }
        }
        RunState st = attachRun(run, base, set, fellBack);
        if (fellBack) return fallbackTools(base);
        Tool bash = Bash.tool(this, br, set, st, bashHints, run);
        Toolkit out = Toolkit.mapTools(base, t -> null);
        out.register(bash);
        if (o.keepHistoryTool) out.register(history.tool());
        out.register(kept.toArray(new Tool[0]));
        out.register(relays.toArray(new Tool[0]));
        String path = o.transcriptPathInShell;
        if ((path == null || path.isEmpty()) && st != null) path = st.transcriptPath().toString();
        String fp = path;
        out.setSystemPrompt(system -> fp == null || fp.isEmpty() ? system : system.replace(TRANSCRIPT_PLACEHOLDER, fp));
        return out;
    }

    /** The keepTools surface for a run whose bridge could not start, with the keepTools prompt and the skills catalog. */
    private Toolkit fallbackTools(Toolkit base) {
        Toolkit out = keepTools(base);
        String core = coreText(), keep = o.prompt;
        if (keep == null || keep.isEmpty()) keep = o.hideOtherBuiltins ? PROMPT : ADAPTER_PROMPT;
        String catalog = base == null ? "" : base.skillsPrompt();
        PromptMode mode = o.promptMode == null ? PromptMode.APPEND : o.promptMode;
        String k = keep;
        out.setSystemPrompt(system -> {
            system = swapCore(system, core, k, mode);
            if (catalog == null || catalog.isEmpty()) return system;
            if (system.isEmpty()) return catalog;
            return system + "\n\n" + catalog;
        });
        return out;
    }

    private synchronized Bridge ensureBridge() throws IOException {
        if (bridge != null) return bridge;
        if (bridgeErr != null) throw bridgeErr;
        try {
            bridge = Bridge.start(seq, this::bridgeHooks);
        } catch (IOException e) {
            bridgeErr = e;
            throw e;
        }
        return bridge;
    }

    /** The hooks a tn-tool call of the run passes: Options.hooks, else the host hooks of the client running the run. */
    private LlmClient.Hooks bridgeHooks(Bridge.BridgeRun run) {
        if (o.hooks != null) return o.hooks;
        return run.run == null ? null : run.run.hostHooks();
    }

    /** The 0.32 mapping: bash replacing the builtin bash in place (keeping its hints) or added when absent, plus history. */
    private Toolkit keepTools(Toolkit base) {
        List<Tool> mine = tools(o, history);
        Tool bash = mine.get(0);
        boolean[] replaced = {false};
        Toolkit out = Toolkit.mapTools(base, t -> {
            if ("bash".equals(t.name())) {
                replaced[0] = true;
                return Tool.withHints(bash, t.hints());
            }
            if (o.hideOtherBuiltins && "builtin".equals(t.source())) return null;
            return t;
        });
        if (!replaced[0]) out.register(bash);
        out.register(mine.get(1));
        return out;
    }

    // ---- 0.32 bash tool -------------------------------------------------------------------------

    static Tool legacyBashTool(String dir, List<String> shell) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("command", Map.of("type", "string"));
        props.put("timeout_seconds", Map.of("type", "number"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("required", List.of("command"));
        schema.put("properties", props);
        return new FnTool("bash", "Run a shell command; returns combined stdout/stderr.", schema, null,
                (a, ctx) -> runBash(dir, shell, a, ctx));
    }

    /** Runs one command; kills the shell and everything it started when the turn is cancelled, the thread interrupted or the timeout hit. */
    static ToolResult runBash(String dir, List<String> shell, Map<String, Object> a, ToolContext ctx) {
        double secs = 120.0;
        if (a.get("timeout_seconds") instanceof Number n && n.doubleValue() > 0) secs = n.doubleValue();
        List<String> cmd = new ArrayList<>(shell);
        cmd.add(String.valueOf(a.get("command")));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        if (dir != null && !dir.isEmpty()) pb.directory(new File(dir));
        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            return ToolResult.ok("\n[exit: " + e.getMessage() + "]");
        }
        try {
            p.getOutputStream().close();
        } catch (IOException ignored) {
            // nothing to feed it
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try {
                p.getInputStream().transferTo(buf);
            } catch (IOException ignored) {
                // the pipe closed under us
            }
        }, "freehand-bash-out");
        reader.setDaemon(true);
        reader.start();
        long deadline = System.nanoTime() + (long) (secs * 1e9);
        boolean cancelled = false;
        boolean timedOut = false;
        boolean interrupted = false;
        while (true) {
            try {
                if (p.waitFor(25, TimeUnit.MILLISECONDS)) break;
            } catch (InterruptedException e) {
                cancelled = true;
                interrupted = true;
                killTree(p);
                break;
            }
            if (ctx != null && ctx.isCancelled()) {
                cancelled = true;
                killTree(p);
                break;
            }
            if (System.nanoTime() >= deadline) {
                timedOut = true;
                killTree(p);
                break;
            }
        }
        try {
            // a surviving grandchild may still hold the pipe: wait a bounded time, then take what we have
            reader.join(2000);
            if (!p.waitFor(2, TimeUnit.SECONDS)) killTree(p);
        } catch (InterruptedException e) {
            interrupted = true;
        }
        if (interrupted) Thread.currentThread().interrupt();
        String out;
        synchronized (buf) {
            out = buf.toString(StandardCharsets.UTF_8);
        }
        if (cancelled) return ToolResult.error(out + "\n[cancelled]");
        if (timedOut) return ToolResult.ok(out + "\n[exit: timed out after " + (secs == Math.rint(secs) ? String.valueOf((long) secs) : String.valueOf(secs)) + "s]");
        int exit = p.exitValue();
        if (exit != 0) return ToolResult.ok(out + "\n[exit: exit status " + exit + "]");
        return ToolResult.ok(out);
    }

    /** Kills the shell and every process it started (Java cannot set a process group, so the descendants are walked). */
    static void killTree(Process p) {
        List<ProcessHandle> kids = p.descendants().toList();
        for (ProcessHandle h : kids) h.destroyForcibly();
        p.destroyForcibly();
    }

    // ---- bash support ---------------------------------------------------------------------------

    /** The bash output cap: 0 = no cap. */
    int maxChars() {
        int n = o.toolOutputMaxChars;
        if (n < 0) return 0;
        if (n == 0) return Bash.DEFAULT_TOOL_OUTPUT_MAX_CHARS;
        return n;
    }

    /** The absolute working directory of bash. */
    String workDir() {
        String d = o.dir;
        if (d == null || d.isEmpty()) d = System.getProperty("user.dir");
        return Path.of(d).toAbsolutePath().normalize().toString();
    }

    // ---- first-message context block ------------------------------------------------------------

    /** One skill as the context block lists it. */
    record SkillLine(String name, String description, String location, String origin) {}

    /** The context block's skill lines, in name order (code points); a skill without a description is left out. */
    static List<String> skillLines(List<SkillLine> skills) {
        List<SkillLine> sorted = new ArrayList<>(skills);
        sorted.sort((x, y) -> GoJson.compareCodePoints(x.name(), y.name()));
        List<String> out = new ArrayList<>();
        for (SkillLine s : sorted) {
            if (s.description() == null || s.description().isEmpty()) continue;
            String where = s.location() == null ? "" : s.location();
            if ("logical".equals(s.origin()) || where.isEmpty()) where = "tn-tool call skill '{\"name\":\"" + s.name() + "\"}'";
            out.add("- " + s.name() + ": " + s.description() + " (" + where + ")");
        }
        return out;
    }

    private RunState.CtxInfo contextInfo(Toolkit base, Bridge.ToolSet set, boolean fellBack) {
        RunState.CtxInfo ci = new RunState.CtxInfo();
        if (set == null || fellBack) return ci;
        ci.bridged = set.names.size();
        ci.servers = new ArrayList<>(base.mcpStatus().keySet());
        ci.servers.sort(GoJson::compareCodePoints);
        Tool sk = set.byKey.get("skill");
        if (sk != null && "skill".equals(sk.source())) {
            List<SkillLine> l = new ArrayList<>();
            for (SkillSource.SkillInfo s : base.skills()) l.add(new SkillLine(s.name, s.description, s.location, s.origin));
            ci.skills = skillLines(l);
        }
        return ci;
    }

    /** The context block's first line. */
    String environmentLine() {
        String cwd = workDir();
        String shellName = new File(shell.get(0)).getName();
        String line = "Environment: cwd " + cwd + " | OS " + osName + " | shell " + shellName + " | date " + now().toLocalDate();
        String root = gitRootFunc.apply(cwd);
        if (root != null && !root.isEmpty()) line += " | git root " + root;
        return line;
    }

    // ---- per-run state --------------------------------------------------------------------------

    private static final Pattern UNSAFE_NAME = Pattern.compile("[^A-Za-z0-9._-]");

    /** Maps a conversation id to one directory name. */
    static String safeDirName(String id) {
        String s = UNSAFE_NAME.matcher(id).replaceAll("_");
        if (!s.equals(id) || s.equals(".") || s.equals("..") || s.length() > 80) {
            try {
                byte[] sum = MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8));
                if (s.length() > 60) s = s.substring(0, 60);
                s = s + "-" + RunState.hex(sum).substring(0, 8);
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
        return s;
    }

    /** Opens the run's state: its directory, the stored transcript of a resumed conversation, and the context block facts. */
    synchronized RunState attachRun(RunInfo ri, Toolkit base, Bridge.ToolSet set, boolean fellBack) {
        String id = ri == null ? "" : ri.id();
        RunState have = runs.get(id);
        if (have != null) return have;
        String dir;
        try {
            dir = stateDir(ri);
        } catch (IOException e) {
            if (stateWarned.compareAndSet(false, true)) {
                warnOut.println("toolnexus/freehand: cannot create the state directory (" + e.getMessage() + "); this run has no transcript.json");
            }
            return null;
        }
        RunState st = new RunState(this, Path.of(dir), ri == null ? "openai" : ri.style());
        runs.put(id, st);
        busy.merge(dir, 1, Integer::sum);
        st.load();
        st.info = contextInfo(base, set, fellBack);
        if (ri != null && !id.isEmpty()) ri.onEnd(() -> endRun(id, st));
        return st;
    }

    /** Picks (and creates) the run's state directory. */
    private String stateDir(RunInfo ri) throws IOException {
        String base = o.stateDir == null ? "" : o.stateDir;
        boolean isPrivate = false;
        if (base.isEmpty()) {
            if (tempRoot.isEmpty()) {
                tempRoot = Files.createTempDirectory("toolnexus-freehand-state-").toAbsolutePath().toString();
            }
            base = tempRoot;
            isPrivate = true;
        }
        String conv = ri == null ? "" : ri.conversationId();
        Path dir;
        if (!conv.isEmpty()) {
            dir = Path.of(base, safeDirName(conv));
        } else if (isPrivate || busy.getOrDefault(base, 0) > 0) {
            String id = ri == null ? "" : ri.id();
            if (id.isEmpty()) id = "run-" + System.nanoTime();
            dir = Path.of(base, safeDirName(id));
        } else {
            dir = Path.of(base);
        }
        Files.createDirectories(dir);
        try {
            Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // a host-supplied directory keeps its mode
        }
        return dir.toString();
    }

    @Override
    public void endRun(RunInfo ri) {
        String id = ri == null ? "" : ri.id();
        RunState st;
        synchronized (this) {
            st = runs.get(id);
        }
        if (st != null) endRun(id, st);
    }

    /** The transcript is flushed and the run forgotten (a conversation's next run reloads it from disk). Twice is harmless. */
    void endRun(String id, RunState st) {
        st.flush();
        synchronized (this) {
            if (runs.get(id) == st) {
                runs.remove(id);
                String d = st.dir.toString();
                int n = busy.getOrDefault(d, 0) - 1;
                if (n <= 0) busy.remove(d);
                else busy.put(d, n);
            }
        }
    }

    private synchronized RunState runFor(RunInfo ri) {
        return runs.get(ri == null ? "" : ri.id());
    }

    // ---- hooks ----------------------------------------------------------------------------------

    /** Transcript hooks: sync and render before each model call, the meter after it, sync at every round boundary. */
    LlmClient.Hooks transcriptHooks() {
        return new LlmClient.Hooks()
                .beforeLLM(ev -> {
                    RunInfo ri = RunInfo.current();
                    RunState st = runFor(ri);
                    if (st == null) return null;
                    List<Object> msgs = st.withPromptParts(ev.messages(), ri);
                    return LlmClient.LLMOverride.withSend(st.beforeLLM(msgs, ev.turn()));
                })
                .afterLLM(ev -> {
                    RunState st = runFor(RunInfo.current());
                    if (st != null) st.observe(ev.model(), ev.usage());
                })
                .afterTool(ev -> {
                    RunState st = runFor(RunInfo.current());
                    if (st != null && ev.result() != null && ev.result().parts() != null) st.captureToolParts(ev.id(), ev.result().parts());
                    return null;
                })
                .afterRound(ev -> {
                    RunState st = runFor(RunInfo.current());
                    if (st != null) st.afterRound(ev.messages());
                    return null;
                });
    }

    @Override
    public LlmClient.Hooks hooks() {
        return hooks;
    }

    @Override
    public ClientOverrides clientOverrides() {
        if (o.keepTools) {
            ClientOverrides ov = new ClientOverrides().disableCompaction(!o.keepHostCompaction)
                    .disableStopRecovery(!o.keepHostCompaction).maxTurns(o.maxTurns);
            if (meter != null) ov.onMetric(meter::observe);
            return ov;
        }
        ClientOverrides ov = new ClientOverrides().disableStopRecovery(!o.keepHostCompaction).maxTurns(o.maxTurns);
        ov.onRejected = ev -> {
            RunState st = runFor(RunInfo.current());
            if (st == null) return null;
            List<Object> send = st.onRejected(ev.status(), ev.body());
            return send == null ? null : LlmClient.LLMOverride.withSend(send);
        };
        return ov;
    }

    /** Stops the tn-tool bridge (cancelling in-flight calls), removes its directory and the private state directories. A host StateDir is kept. Idempotent. */
    @Override
    public void close() {
        closed.set(true);
        Bridge br;
        String root;
        synchronized (this) {
            br = bridge;
            root = tempRoot;
            bridge = null;
            tempRoot = "";
            runs.clear();
            busy.clear();
        }
        if (br != null) br.close();
        if (!root.isEmpty()) Bridge.deleteTree(Path.of(root));
    }

    // ---- the 0.32 meter -------------------------------------------------------------------------

    /** Keeps the previous llm call's usage and renders the one-line meter (keepTools). */
    static final class Meter {
        private final Function<MeterUsage, OptionalDouble> cost;
        private MeterUsage last;

        Meter(Function<MeterUsage, OptionalDouble> cost) { this.cost = cost; }

        synchronized void observe(LlmClient.MetricEvent ev) {
            if (!(ev instanceof LlmClient.MetricEvent.Llm l) || "error".equals(l.status())) return;
            long ctx;
            if (l.cacheHitShare() > 0 && l.cacheReadTokens() > 0) {
                ctx = Math.round(l.cacheReadTokens() / l.cacheHitShare());
            } else {
                ctx = l.promptTokens() + l.cacheWriteTokens();
            }
            last = new MeterUsage(l.model(), ctx, l.promptTokens(), l.completionTokens(), l.cacheReadTokens(),
                    l.cacheWriteTokens(), l.cacheHitShare());
        }

        synchronized String line() {
            MeterUsage u = last;
            if (u == null) return "";
            String cache = "n/a";
            if (u.cacheReadTokens() + u.cacheWriteTokens() > 0) cache = GoJson.fixed(u.cacheHitShare() * 100, 0) + "%";
            String c = "n/a";
            if (cost != null) {
                OptionalDouble usd = cost.apply(u);
                if (usd != null && usd.isPresent()) c = "$" + GoJson.fixed(usd.getAsDouble(), 4);
            }
            return "[meter] context " + humanTokens(u.contextTokens()) + " tokens | cache hit " + cache + " | cost " + c;
        }

        static String humanTokens(long n) {
            if (n >= 1000) {
                String s = GoJson.fixed(n / 1000.0, 1);
                if (s.endsWith(".0")) s = s.substring(0, s.length() - 2);
                return s + "k";
            }
            return String.valueOf(n);
        }

        /** Appends the meter line as a trailing user message of the outgoing request only (never stored). */
        LlmClient.Hooks hook() {
            return new LlmClient.Hooks().beforeLLM(ev -> {
                String line = line();
                if (line.isEmpty()) return null;
                List<Object> out = new ArrayList<>(ev.messages());
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("role", "user");
                m.put("content", line);
                out.add(m);
                return new LlmClient.LLMOverride(out, null);
            });
        }
    }
}
