package io.github.muthuishere.toolnexus;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Toolkit — aggregates dynamic MCP tools + the skill tool + custom/native/http
 * tools into a single uniform list, with provider adapters and a single
 * {@code execute()} router. Mirrors the JS reference ({@code js/src/toolkit.ts}).
 */
public final class Toolkit implements AutoCloseable {
    private final McpSource mcp;       // may be null
    private final SkillSource skill;   // may be null
    /** A2A profile read from a top-level {@code a2a} config block; {@link #serve} falls back to this. */
    private final A2AServer.A2AConfig a2aConfig; // may be null
    /** MCP serve profile read from a top-level {@code mcpServer} (singular) config block. */
    private final McpServe.MCPServeConfig mcpServerConfig; // may be null
    private final Map<String, Tool> byName = new LinkedHashMap<>();
    private volatile java.util.function.Function<String, String> systemPrompt;
    /** Guards {@link #byName}: {@link #register} may run while a turn reads the tool list
     * (SPEC §4C). A tool registered mid-turn is offered from the next LLM call on. */
    private final java.util.concurrent.locks.ReadWriteLock lock =
            new java.util.concurrent.locks.ReentrantReadWriteLock();

    public static final class Options {
        public Object mcpConfig;            // path string, raw JSON string, or parsed Map
        public List<String> skillsDir;      // one or more skill roots
        /** Skills supplied as data, bypassing the filesystem (§3, S1). */
        public List<SkillSource.SkillDef> skills;
        /** Lazy provider of data skills, resolved once at build; failure isolated (§3, S1). */
        public java.util.function.Supplier<List<SkillSource.SkillDef>> skillProvider;
        /** Per-agent skill allowlist keyed on name; same semantics as the MCP tools filter (§3, S2). */
        public Map<String, Boolean> skillsFilter;
        /** Sibling-file sample cap: 0 ⇒ default 10, n>0 ⇒ cap, -1 ⇒ omit &lt;skill_files&gt; (§3, S5). */
        public int skillSampleLimit;
        public List<Tool> extraTools;       // custom/native/http tools
        public List<Object> annotatedObjects; // objects scanned via Tools.fromObject
        /** Built-in tools (§4A). On by default. false | {disabled:true} | {enabled:false} => off. */
        public Object builtins;
        /** Remote A2A agents — each advertised skill becomes a tool (source:"a2a"). */
        public List<A2A.Agent> agents;
        /**
         * Host resolver for out-of-band input (§10). When set, connected MCP servers may elicit
         * input from the human mid-{@code tools/call} and it is bridged onto this {@code waitFor}
         * (form→kind:"input", URL→kind:"authorization"). Typically the same function passed to the
         * client. Omit ⇒ MCP elicitation is not advertised.
         */
        public java.util.function.Function<Request, Answer> waitFor;
        /**
         * Drop tools by their FINAL exposed name across every source (MCP {@code server_tool},
         * builtins, native, A2A) — the simple "just turn these off" list, applied after aggregation.
         * Composes with the per-server/per-skill filters. Empty/null ⇒ nothing disabled.
         */
        public List<String> disableTools;
        /**
         * Drop skills by name from the {@code skill} catalog — sugar over a drop-list in
         * {@link #skillsFilter} (each name folded in as {@code false}). Empty/null ⇒ nothing disabled.
         */
        public List<String> disableSkills;
        /**
         * §2 Gap 3: a cooperative cancellation signal threaded into the MCP load (connect/init/list).
         * Null ⇒ today's behavior. See {@link McpSource.CancelSignal}.
         */
        public McpSource.CancelSignal cancelSignal;
        /** §7G: a media engine whose {@link Media#tools()} are registered (source {@code "media"}). */
        public Media media;

        public Options mcpConfig(Object v) { this.mcpConfig = v; return this; }
        public Options skillsDir(String... v) { this.skillsDir = List.of(v); return this; }
        public Options skillsDir(List<String> v) { this.skillsDir = v; return this; }
        public Options skills(List<SkillSource.SkillDef> v) { this.skills = v; return this; }
        public Options skillProvider(java.util.function.Supplier<List<SkillSource.SkillDef>> v) { this.skillProvider = v; return this; }
        public Options skillsFilter(Map<String, Boolean> v) { this.skillsFilter = v; return this; }
        public Options skillSampleLimit(int v) { this.skillSampleLimit = v; return this; }
        public Options extraTools(List<Tool> v) { this.extraTools = v; return this; }
        public Options extraTools(Tool... v) { this.extraTools = List.of(v); return this; }
        public Options annotatedObjects(Object... v) { this.annotatedObjects = List.of(v); return this; }
        public Options builtins(Object v) { this.builtins = v; return this; }
        public Options agents(List<A2A.Agent> v) { this.agents = v; return this; }
        public Options agents(A2A.Agent... v) { this.agents = List.of(v); return this; }
        public Options waitFor(java.util.function.Function<Request, Answer> v) { this.waitFor = v; return this; }
        public Options disableTools(List<String> v) { this.disableTools = v; return this; }
        public Options disableTools(String... v) { this.disableTools = List.of(v); return this; }
        public Options disableSkills(List<String> v) { this.disableSkills = v; return this; }
        public Options disableSkills(String... v) { this.disableSkills = List.of(v); return this; }
        public Options cancelSignal(McpSource.CancelSignal v) { this.cancelSignal = v; return this; }
        /** §2A.1a: where MCP OAuth tokens are kept (null ⇒ in-memory for this toolkit). */
        public io.github.muthuishere.toolnexus.mcp.TokenStore tokenStore;
        /** §2A.1a: how {@code auto}-mode MCP OAuth opens the browser (null ⇒ the OS opener). */
        public McpSource.OpenUrl openUrl;
        public Options tokenStore(io.github.muthuishere.toolnexus.mcp.TokenStore v) { this.tokenStore = v; return this; }
        public Options openUrl(McpSource.OpenUrl v) { this.openUrl = v; return this; }
        public Options media(Media v) { this.media = v; return this; }
    }

    /** A toolkit sharing the given sources with NO tools registered yet ({@link #mapTools} fills it). */
    private Toolkit(McpSource mcp, SkillSource skill, A2AServer.A2AConfig a2aConfig, McpServe.MCPServeConfig mcpServerConfig) {
        this.mcp = mcp;
        this.skill = skill;
        this.a2aConfig = a2aConfig;
        this.mcpServerConfig = mcpServerConfig;
    }

    private Toolkit(McpSource mcp, SkillSource skill, List<Tool> builtins, List<Tool> agents, List<Tool> extraTools,
                   A2AServer.A2AConfig a2aConfig, McpServe.MCPServeConfig mcpServerConfig, List<String> disableTools) {
        this.mcp = mcp;
        this.skill = skill;
        this.a2aConfig = a2aConfig;
        this.mcpServerConfig = mcpServerConfig;
        // DisableTools drops tools by their final exposed name across every source.
        Set<String> disabled = new HashSet<>();
        if (disableTools != null) disabled.addAll(disableTools);
        // Builtins are the lowest-precedence source: a host extraTools entry with
        // the same name shadows a builtin (SPEC §4). Drop shadowed builtins up
        // front, then apply the normal first-wins dedupe for MCP/skill/agents/extras.
        Set<String> extraNames = new HashSet<>();
        for (Tool t : extraTools) extraNames.add(t.name());
        List<Tool> all = new ArrayList<>();
        if (mcp != null) all.addAll(mcp.tools());
        if (skill != null) all.add(skill.tool());
        for (Tool b : builtins) {
            if (!extraNames.contains(b.name())) all.add(b);
        }
        all.addAll(agents);
        all.addAll(extraTools);
        for (Tool t : all) {
            if (disabled.contains(t.name())) continue;
            if (byName.containsKey(t.name())) {
                System.err.println("[toolnexus] duplicate tool name \"" + t.name() + "\" — keeping first");
                continue;
            }
            byName.put(t.name(), t);
        }
    }

    /** An empty toolkit (no MCP, no skills, no tools). */
    public static Toolkit empty() {
        return new Toolkit(null, null, List.of(), List.of(), List.of(), null, null, null);
    }

    /**
     * SPEC 8D.1: a new toolkit that shares this one's MCP and skill sources and whose tools are this
     * one's passed through {@code fn} in order: {@code fn} returns the tool to keep (possibly
     * replaced) or null to drop it. This toolkit is not modified. Closing the result closes the
     * shared MCP connections, so close only one of them. A null {@code tk} maps to an empty toolkit.
     */
    public static Toolkit mapTools(Toolkit tk, java.util.function.Function<Tool, Tool> fn) {
        return tk == null ? empty() : tk.mapTools(fn);
    }

    /** Instance form of {@link #mapTools(Toolkit, java.util.function.Function)}. */
    public Toolkit mapTools(java.util.function.Function<Tool, Tool> fn) {
        Toolkit out = new Toolkit(mcp, skill, a2aConfig, mcpServerConfig);
        out.systemPrompt = systemPrompt;
        lock.readLock().lock();
        try {
            for (Tool t : byName.values()) {
                Tool r = fn.apply(t);
                if (r == null) continue;
                out.byName.put(r.name(), r);
            }
        } finally {
            lock.readLock().unlock();
        }
        return out;
    }

    public static Toolkit create(Options opts) {
        if (opts == null) opts = new Options(); // null = defaults, like a no-arg call in the other ports
        // §2 Gap 3: thread the caller's cancellation signal into the MCP connect/init/list.
        McpSource mcp = opts.mcpConfig != null
                ? McpSource.load(opts.mcpConfig, new McpSource.LoadOptions().waitFor(opts.waitFor)
                        .cancel(opts.cancelSignal).tokenStore(opts.tokenStore).openUrl(opts.openUrl)
                        .disableToolsInternal(opts.disableTools)) : null;
        // §2.7: skills served by MCP servers join the same `skill` inventory (local roots first).
        List<String> remoteSkillDirs = mcp != null ? mcp.skillDirs() : List.of();
        // Skills come from directories, in-memory data, and/or a lazy provider (§3,
        // S1). The provider is resolved here and merged with the data list; a
        // provider failure is isolated so other sources still load.
        SkillSource skill = null;
        if (opts.skillsDir != null || opts.skills != null || opts.skillProvider != null || !remoteSkillDirs.isEmpty()) {
            java.util.List<SkillSource.SkillDef> dataDefs = new java.util.ArrayList<>();
            if (opts.skills != null) dataDefs.addAll(opts.skills);
            if (opts.skillProvider != null) {
                try {
                    java.util.List<SkillSource.SkillDef> provided = opts.skillProvider.get();
                    if (provided != null) dataDefs.addAll(provided);
                } catch (RuntimeException e) {
                    System.err.println("[toolnexus] skill provider failed: " + e.getMessage());
                }
            }
            // DisableSkills is sugar over a drop-list: fold each name into the filter as false
            // (without overriding an explicit skillsFilter entry).
            Map<String, Boolean> filter = opts.skillsFilter;
            if (opts.disableSkills != null && !opts.disableSkills.isEmpty()) {
                Map<String, Boolean> merged = new LinkedHashMap<>();
                if (opts.skillsFilter != null) merged.putAll(opts.skillsFilter);
                for (String n : opts.disableSkills) merged.putIfAbsent(n, false);
                filter = merged;
            }
            SkillSource.LoadOptions so = new SkillSource.LoadOptions();
            List<String> dirs = new ArrayList<>();
            if (opts.skillsDir != null) dirs.addAll(opts.skillsDir);
            dirs.addAll(remoteSkillDirs);
            so.dirs = dirs.isEmpty() ? null : dirs;
            so.skills = dataDefs.isEmpty() ? null : dataDefs;
            so.filter = filter;
            so.sampleLimit = opts.skillSampleLimit;
            skill = SkillSource.loadWith(so);
        }

        List<Tool> extras = new ArrayList<>();
        if (opts.extraTools != null) extras.addAll(opts.extraTools);
        if (opts.annotatedObjects != null) {
            for (Object o : opts.annotatedObjects) {
                extras.addAll(Tools.fromObject(o));
            }
        }

        // The toggle comes from the `builtins` option, or a top-level `builtins`
        // key on a parsed config Map — same precedence as MCP's isEnabled.
        Object builtinsCfg = opts.builtins;
        if (builtinsCfg == null && opts.mcpConfig instanceof Map
                && ((Map<?, ?>) opts.mcpConfig).containsKey("builtins")) {
            builtinsCfg = ((Map<?, ?>) opts.mcpConfig).get("builtins");
        }
        List<Tool> builtins = BuiltinTools.select(builtinsCfg);

        // Remote A2A agents come from the `agents:[...]` option plus a top-level
        // `agents` block on a parsed config Map (mirrors mcpServers). Each is
        // resolved to its skill tools; a failing agent never breaks the toolkit.
        List<A2A.Agent> descriptors = new ArrayList<>();
        if (opts.agents != null) descriptors.addAll(opts.agents);
        if (opts.mcpConfig instanceof Map && ((Map<?, ?>) opts.mcpConfig).containsKey("agents")) {
            Object block = ((Map<?, ?>) opts.mcpConfig).get("agents");
            @SuppressWarnings("unchecked")
            Map<String, Object> agentsBlock = block instanceof Map ? (Map<String, Object>) block : null;
            descriptors.addAll(A2A.parseAgentsConfig(agentsBlock));
        }
        List<Tool> agentTools = new ArrayList<>();
        for (A2A.Agent ag : descriptors) {
            try {
                agentTools.addAll(A2A.agentTools(ag));
            } catch (Exception e) {
                System.err.println("[toolnexus] A2A agent \"" + ag.card() + "\" failed: "
                        + (e.getMessage() == null ? String.valueOf(e) : e.getMessage()));
            }
        }

        // A2A inbound profile: a top-level `a2a` block on a parsed config Map
        // (mirrors builtins/agents). serve() prefers its inline `a2a` over this.
        A2AServer.A2AConfig a2aConfig = null;
        if (opts.mcpConfig instanceof Map && ((Map<?, ?>) opts.mcpConfig).containsKey("a2a")) {
            Object block = ((Map<?, ?>) opts.mcpConfig).get("a2a");
            if (block instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> a2aBlock = (Map<String, Object>) block;
                a2aConfig = A2AServer.A2AConfig.fromMap(a2aBlock);
            }
        }

        // MCP inbound profile: a top-level `mcpServer` (singular) block on a parsed
        // config Map — distinct from the client-side `mcpServers` block. serve()
        // prefers its inline `mcp` over this.
        McpServe.MCPServeConfig mcpServerConfig = null;
        if (opts.mcpConfig instanceof Map && ((Map<?, ?>) opts.mcpConfig).containsKey("mcpServer")) {
            Object block = ((Map<?, ?>) opts.mcpConfig).get("mcpServer");
            if (block instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> mcpBlock = (Map<String, Object>) block;
                mcpServerConfig = McpServe.MCPServeConfig.fromMap(mcpBlock);
            }
        }

        // §7G: media tools register after A2A agent tools and BEFORE extraTools (first name wins).
        if (opts.media != null) agentTools.addAll(opts.media.tools());

        return new Toolkit(mcp, skill, builtins, agentTools, extras, a2aConfig, mcpServerConfig, opts.disableTools);
    }

    public List<Tool> tools() {
        lock.readLock().lock();
        try {
            return new ArrayList<>(byName.values());
        } finally {
            lock.readLock().unlock();
        }
    }

    public Tool get(String name) {
        lock.readLock().lock();
        try {
            return byName.get(name);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Add native/http/custom tools at runtime. First-name-wins; warn on dup. Chainable. Safe to
     * call concurrently with a running turn and with other {@code register} calls (SPEC §4C).
     */
    public Toolkit register(Tool... tools) {
        lock.writeLock().lock();
        try {
            for (Tool t : tools) {
                if (byName.containsKey(t.name())) {
                    System.err.println("[toolnexus] duplicate tool name \"" + t.name() + "\" — keeping first");
                    continue;
                }
                byName.put(t.name(), t);
            }
        } finally {
            lock.writeLock().unlock();
        }
        return this;
    }

    /**
     * Fetch a remote A2A agent's card and register its skills as tools. First-name-wins
     * dedupe. Mirrors the JS reference {@code toolkit.addAgent}.
     */
    public Toolkit addAgent(A2A.Agent ag) {
        try {
            return register(A2A.agentTools(ag).toArray(new Tool[0]));
        } catch (Exception e) {
            throw new RuntimeException("A2A addAgent failed: "
                    + (e.getMessage() == null ? String.valueOf(e) : e.getMessage()), e);
        }
    }

    /** Convenience: add an A2A agent from a bare Agent Card URL. */
    public Toolkit addAgent(String cardUrl) {
        return addAgent(A2A.agent(cardUrl));
    }

    /** Options for {@link #serve} — the client loop plus the opt-in A2A/MCP profiles + callbacks. */
    public static final class ServeOptions {
        public LlmClient client;
        public A2AServer.A2AConfig a2a;      // null ⇒ fall back to the toolkit's config block
        public A2AServer.OnTask onTask;
        public McpServe.MCPServeConfig mcp;  // null ⇒ fall back to the toolkit's `mcpServer` block
        public McpServe.OnCall onCall;

        public ServeOptions client(LlmClient v) { this.client = v; return this; }
        public ServeOptions a2a(A2AServer.A2AConfig v) { this.a2a = v; return this; }
        public ServeOptions onTask(A2AServer.OnTask v) { this.onTask = v; return this; }
        public ServeOptions mcp(McpServe.MCPServeConfig v) { this.mcp = v; return this; }
        public ServeOptions onCall(McpServe.OnCall v) { this.onCall = v; return this; }
    }

    /**
     * Serve this toolkit as an agent over HTTP. When the {@code a2a} profile is present
     * (inline, or a top-level {@code a2a} config block the toolkit was built from), it
     * mounts the A2A Agent Card ({@code /.well-known/agent-card.json}, built from skills)
     * and a JSON-RPC endpoint ({@code SendMessage} + {@code GetTask}) fulfilled by the client.
     * A message's A2A {@code contextId} keys the conversation via {@code client.ask}, so a
     * peer's turns are remembered through the client's {@link LlmClient.ConversationStore}.
     * When {@code a2a} is absent, no A2A routes are mounted. Returns a stoppable handle.
     * Mirrors the JS reference {@code toolkit.serve}.
     */
    public A2AServer.ServeHandle serve(String addr, ServeOptions opts) {
        A2AServer.A2AConfig a2a = opts.a2a != null ? opts.a2a : this.a2aConfig;
        McpServe.MCPServeConfig mcp = opts.mcp != null ? opts.mcp : this.mcpServerConfig;
        List<SkillSource.SkillInfo> skills = skill != null
                ? new ArrayList<>(skill.skills().values())
                : new ArrayList<>();
        LlmClient client = opts.client;
        try {
            // A message's A2A contextId keys the conversation via client.ask, so a peer's turns
            // are remembered through the client's ConversationStore; no contextId ⇒ stateless run.
            return A2AServer.start(addr, a2a, skills,
                    (text, contextId) -> (contextId != null && !contextId.isEmpty())
                            ? client.ask(text, this, contextId)
                            : client.run(text, this),
                    opts.onTask,
                    mcp, mcp != null ? tools() : null, opts.onCall);
        } catch (java.io.IOException e) {
            throw new RuntimeException("serve failed: " + e.getMessage(), e);
        }
    }

    /**
     * An embeddable streamable-HTTP MCP server for this toolkit (SPEC §7C.1, ADR 0039), to mount on
     * the host's own {@code HttpServer} context. {@link #serve} is unchanged.
     */
    public McpHandler mcpHandler(McpHandler.Config cfg) {
        return new McpHandler(this, cfg);
    }

    /**
     * Serve this toolkit for a local agent to call (SPEC §8C): the §7C MCP server on
     * {@code 127.0.0.1:<ephemeral>/mcp} behind a fresh 32-byte bearer token. Tool names are
     * verbatim; {@code cfg} (nullable) names the server and filters tools. Close it when done.
     */
    public McpServe.LocalServer asMcpServer(McpServe.MCPServeConfig cfg) {
        try {
            return McpServe.serveLocal(tools(), cfg);
        } catch (java.io.IOException e) {
            throw new RuntimeException("asMcpServer failed: " + e.getMessage(), e);
        }
    }

    /** {@link #asMcpServer(McpServe.MCPServeConfig)} with defaults. */
    public McpServe.LocalServer asMcpServer() {
        return asMcpServer(null);
    }

    public ToolResult execute(String name, Map<String, Object> args, ToolContext ctx) {
        Tool tool = get(name);
        if (tool == null) {
            return ToolResult.error("Unknown tool: " + name);
        }
        return tool.execute(args == null ? Map.of() : args, ctx);
    }

    public ToolResult execute(String name, Map<String, Object> args) {
        return execute(name, args, null);
    }

    /**
     * SPEC 8D.1: the skills this toolkit's skill source loaded, sorted by name (code-point order); empty
     * when it has no skill source.
     */
    public List<SkillSource.SkillInfo> skills() {
        if (skill == null) return List.of();
        List<SkillSource.SkillInfo> out = new ArrayList<>(skill.skills().values());
        out.sort(java.util.Comparator.comparing(i -> i.name, Toolkit::compareCodePoints));
        return out;
    }

    private static int compareCodePoints(String a, String b) {
        int i = 0, j = 0;
        while (i < a.length() && j < b.length()) {
            int x = a.codePointAt(i), y = b.codePointAt(j);
            if (x != y) return Integer.compare(x, y);
            i += Character.charCount(x);
            j += Character.charCount(y);
        }
        return Integer.compare(a.length() - i, b.length() - j);
    }

    /** The system-prompt builder a harness set with {@link #setSystemPrompt}, or null. */
    java.util.function.Function<String, String> systemPromptFn() {
        return systemPrompt;
    }

    /**
     * SPEC 8D.1: makes the client build the system prompt of a run over this toolkit as {@code fn(system)},
     * where {@code system} is the client's system prompt (after any harness prompt), instead of joining it
     * with the skills catalog. Meant for a harness's tools result (a fresh toolkit). Null restores the
     * default. Returns this.
     */
    public Toolkit setSystemPrompt(java.util.function.Function<String, String> fn) {
        this.systemPrompt = fn;
        return this;
    }

    /** Markdown skill catalog for the system prompt. */
    public String skillsPrompt() {
        return skill != null ? skill.prompt() : "";
    }

    /** server -> "connected" | "failed" | "disabled". */
    public Map<String, String> mcpStatus() {
        return mcp != null ? mcp.status() : Map.of();
    }

    /** The MCP source this toolkit loaded, or {@code null} — e.g. for
     * {@link McpSource#resourceTools()} (SPEC §4C). */
    public McpSource mcpSource() {
        return mcp;
    }

    public List<Map<String, Object>> toOpenAI() {
        return Adapters.toOpenAI(tools());
    }

    public List<Map<String, Object>> toAnthropic() {
        return Adapters.toAnthropic(tools());
    }

    public List<Map<String, Object>> toGemini() {
        return Adapters.toGemini(tools());
    }

    @Override
    public void close() {
        if (mcp != null) mcp.close();
    }
}