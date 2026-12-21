namespace Toolnexus;

/// <summary>
/// Toolkit — aggregates dynamic MCP tools + the skill tool + custom/native/http
/// tools into a single uniform list, with provider adapters and a single
/// <see cref="ExecuteAsync"/> router.
/// </summary>
public sealed class Toolkit : IAsyncDisposable
{
    private readonly McpSource? _mcp;
    private readonly SkillSource? _skill;
    private readonly Dictionary<string, ITool> _byName = new();

    /// <summary>
    /// (SPEC §4C) Guards <see cref="_byName"/> so <see cref="Register"/> may run while a turn reads
    /// the tool list (<see cref="Tools"/>/<see cref="Get"/>/<see cref="ExecuteAsync"/>) and while
    /// other Register calls run. A tool registered mid-turn is offered from the next LLM call.
    /// </summary>
    private readonly object _gate = new();

    /// <summary>A2A profile read from a top-level <c>a2a</c> config block (ServeAsync falls back to this).</summary>
    private readonly A2AConfig? _a2aConfig;

    /// <summary>MCP serve profile read from a top-level <c>mcpServer</c> config block (ServeAsync falls back to this).</summary>
    private readonly MCPServeConfig? _mcpServerConfig;
    private Func<string, string>? _systemPrompt;

    public sealed class Options
    {
        /// <summary>Path string, raw JSON string, or parsed config dictionary.</summary>
        public object? McpConfig { get; set; }

        /// <summary>One or more skill roots.</summary>
        public List<string>? SkillsDir { get; set; }

        /// <summary>Skills supplied as data, bypassing the filesystem (§3, S1).</summary>
        public IReadOnlyList<SkillSource.SkillDef>? Skills { get; set; }

        /// <summary>Lazy provider of data skills, resolved once at build; failure isolated (§3, S1).</summary>
        public Func<IEnumerable<SkillSource.SkillDef>>? SkillProvider { get; set; }

        /// <summary>Per-agent skill allowlist keyed on name; same semantics as the MCP tools filter (§3, S2).</summary>
        public IReadOnlyDictionary<string, bool>? SkillsFilter { get; set; }

        /// <summary>Sibling-file sample cap: 0 ⇒ default 10, n&gt;0 ⇒ cap, -1 ⇒ omit &lt;skill_files&gt; (§3, S5).</summary>
        public int SkillSampleLimit { get; set; }

        /// <summary>
        /// Drop tools by their FINAL exposed name across every source (MCP <c>server_tool</c>,
        /// builtins, native, A2A) — the simple "just turn these off" list, applied after aggregation.
        /// Composes with the per-server/per-skill filters. Empty ⇒ nothing disabled.
        /// </summary>
        public IReadOnlyList<string>? DisableTools { get; set; }

        /// <summary>
        /// Drop skills by name from the <c>skill</c> catalog — sugar over a drop-list folded into
        /// <see cref="SkillsFilter"/> as <c>false</c> (without overriding an explicit filter entry).
        /// Empty ⇒ nothing disabled.
        /// </summary>
        public IReadOnlyList<string>? DisableSkills { get; set; }

        /// <summary>Custom/native/http tools.</summary>
        public List<ITool>? ExtraTools { get; set; }

        /// <summary>Objects scanned via <see cref="Tools.FromObject"/>.</summary>
        public List<object>? AnnotatedObjects { get; set; }

        /// <summary>
        /// Built-in tools (§4A). On by default. <c>false</c> | <c>{disabled:true}</c> |
        /// <c>{enabled:false}</c> ⇒ off; a <c>{tools:{name:bool,...}}</c> map disables named
        /// tools on the all-on baseline. Accepts a <see cref="bool"/> or an
        /// <c>IDictionary&lt;string, object?&gt;</c>. <c>null</c> = not set (defaults on, or falls
        /// back to a top-level <c>builtins</c> key on a parsed <see cref="McpConfig"/> object).
        /// </summary>
        public object? Builtins { get; set; }

        /// <summary>Remote A2A agents — each advertised skill becomes a tool (source <c>"a2a"</c>).</summary>
        public List<Agent>? Agents { get; set; }

        /// <summary>
        /// Host resolver for out-of-band input (§10). When set, connected MCP servers may elicit
        /// input from the human mid-<c>tools/call</c> and it is bridged onto this <c>WaitFor</c>
        /// (form→kind:"input", URL→kind:"authorization"). Typically the same function passed to the
        /// client. Omit ⇒ MCP elicitation is not advertised.
        /// </summary>
        public Func<Request, Task<Answer>>? WaitFor { get; set; }

        /// <summary>(SPEC §2A.1a) MCP OAuth token store, keyed by resource. Default: in memory, per load.</summary>
        public ITokenStore? TokenStore { get; set; }

        /// <summary>(SPEC §2A.1a) How <c>auto</c>-mode MCP OAuth opens the authorization URL. Default: the OS opener.</summary>
        public Func<string, Task>? OpenUrl { get; set; }

        /// <summary>
        /// §7G media generation: registers <c>Media.Tools()</c> (source <c>"media"</c>) — equivalent to
        /// <c>toolkit.Register(media.Tools())</c>. They follow A2A agent tools and precede
        /// <see cref="ExtraTools"/> (first name wins), so a host tool of the same name loses.
        /// </summary>
        public Media? Media { get; set; }

        public Options WithMcpConfig(object? v) { McpConfig = v; return this; }
        public Options WithSkillsDir(params string[] v) { SkillsDir = v.ToList(); return this; }
        public Options WithExtraTools(params ITool[] v) { ExtraTools = v.ToList(); return this; }
        public Options WithAnnotatedObjects(params object[] v) { AnnotatedObjects = v.ToList(); return this; }
        public Options WithBuiltins(object? v) { Builtins = v; return this; }
        public Options WithAgents(params Agent[] v) { Agents = v.ToList(); return this; }
        public Options WithMedia(Media v) { Media = v; return this; }
        public Options WithWaitFor(Func<Request, Task<Answer>> v) { WaitFor = v; return this; }
    }

    private Toolkit(McpSource? mcp, SkillSource? skill, List<ITool> builtins, List<ITool> agents, List<ITool> extraTools, A2AConfig? a2aConfig, MCPServeConfig? mcpServerConfig, IReadOnlyList<string>? disableTools)
    {
        _mcp = mcp;
        _skill = skill;
        _a2aConfig = a2aConfig;
        _mcpServerConfig = mcpServerConfig;
        // Builtins are the lowest-precedence source: a host extraTools entry with the same name
        // shadows a builtin (SPEC §4). Drop shadowed builtins up front, then apply the normal
        // first-wins dedupe for MCP/skill/agents/extras. Order: MCP → skill → builtin → agents → extraTools.
        var extraNames = new HashSet<string>(extraTools.Select(t => t.Name));
        var activeBuiltins = builtins.Where(b => !extraNames.Contains(b.Name)).ToList();
        var all = new List<ITool>();
        if (mcp != null) all.AddRange(mcp.Tools);
        if (skill != null) all.Add(skill.Tool);
        all.AddRange(activeBuiltins);
        all.AddRange(agents);
        all.AddRange(extraTools);
        // DisableTools drops tools by their final exposed name across every source, at aggregation.
        var disabled = disableTools != null && disableTools.Count > 0 ? new HashSet<string>(disableTools) : null;
        foreach (var t in all)
        {
            if (disabled != null && disabled.Contains(t.Name)) continue;
            Add(t);
        }
    }

    public static async Task<Toolkit> CreateAsync(Options opts, CancellationToken cancellationToken = default)
    {
        // §2 Gap 3: the caller's token propagates through the MCP connect/list.
        var mcp = opts.McpConfig != null
            ? await McpSource.LoadAsync(opts.McpConfig, new McpLoadOptions { WaitFor = opts.WaitFor, TokenStore = opts.TokenStore, OpenUrl = opts.OpenUrl, DisableTools = opts.DisableTools }, cancellationToken).ConfigureAwait(false)
            : null;
        // Skills come from directories, in-memory data, and/or a lazy provider (§3,
        // S1). The provider is resolved here and merged with the data list; a
        // provider failure is isolated so other sources still load.
        SkillSource? skill = null;
        // §2.7: skills published by 2026-07-28 MCP servers join the same `skill` tool as data skills.
        var remoteSkills = mcp?.RemoteSkills ?? Array.Empty<SkillSource.SkillDef>();
        if (opts.SkillsDir != null || opts.Skills != null || opts.SkillProvider != null || remoteSkills.Count > 0)
        {
            var dataDefs = new List<SkillSource.SkillDef>();
            if (opts.Skills != null) dataDefs.AddRange(opts.Skills);
            dataDefs.AddRange(remoteSkills);
            if (opts.SkillProvider != null)
            {
                try
                {
                    var provided = opts.SkillProvider();
                    if (provided != null) dataDefs.AddRange(provided);
                }
                catch (Exception e)
                {
                    Console.Error.WriteLine($"[toolnexus] skill provider failed: {e.Message}");
                }
            }
            // DisableSkills is sugar over a drop-list: fold each name into the filter as false
            // (without overriding an explicit SkillsFilter entry).
            var filter = opts.SkillsFilter;
            if (opts.DisableSkills != null && opts.DisableSkills.Count > 0)
            {
                var merged = new Dictionary<string, bool>();
                if (opts.SkillsFilter != null)
                    foreach (var (k, v) in opts.SkillsFilter) merged[k] = v;
                foreach (var n in opts.DisableSkills)
                    if (!merged.ContainsKey(n)) merged[n] = false;
                filter = merged;
            }
            skill = SkillSource.LoadWith(new SkillSource.LoadOptions
            {
                Dirs = opts.SkillsDir,
                Skills = dataDefs.Count > 0 ? dataDefs : null,
                Filter = filter,
                SampleLimit = opts.SkillSampleLimit,
            });
        }

        var extras = new List<ITool>();
        if (opts.ExtraTools != null) extras.AddRange(opts.ExtraTools);
        if (opts.AnnotatedObjects != null)
            foreach (var o in opts.AnnotatedObjects)
                extras.AddRange(global::Toolnexus.Tools.FromObject(o));

        // The toggle comes from the `Builtins` option, or a top-level `builtins` key on a parsed
        // config object (same precedence as MCP's isEnabled).
        var builtinsCfg = opts.Builtins;
        if (builtinsCfg == null && opts.McpConfig is IDictionary<string, object?> mc && mc.ContainsKey("builtins"))
            builtinsCfg = mc.Get("builtins");
        var builtins = BuiltinTools.Select(builtinsCfg);

        // Remote A2A agents come from the `Agents` option plus a top-level `agents` block on a
        // parsed config object (mirrors mcpServers). Each is resolved to its skill tools; a
        // failing agent never breaks the toolkit (isolated + logged, like MCP).
        var agentDescriptors = new List<Agent>();
        if (opts.Agents != null) agentDescriptors.AddRange(opts.Agents);
        if (opts.McpConfig is IDictionary<string, object?> agmc && agmc.ContainsKey("agents"))
            agentDescriptors.AddRange(A2A.ParseAgentsConfig(agmc.Get("agents")));

        var agentToolLists = await Task.WhenAll(agentDescriptors.Select(async a =>
        {
            try { return await A2A.AgentTools(a).ConfigureAwait(false); }
            catch (Exception e)
            {
                Console.Error.WriteLine($"[toolnexus] A2A agent \"{a.Card}\" failed: {e.Message}");
                return new List<ITool>();
            }
        })).ConfigureAwait(false);
        var agentTools = agentToolLists.SelectMany(x => x).ToList();
        // §7G: media tools follow A2A agent tools and precede ExtraTools (first name wins).
        if (opts.Media != null) agentTools.AddRange(opts.Media.Tools());

        // A2A inbound profile: a top-level `a2a` block on a parsed config object (mirrors
        // builtins/agents). ServeAsync prefers its inline `a2a` over this.
        A2AConfig? a2aConfig = null;
        if (opts.McpConfig is IDictionary<string, object?> a2amc && a2amc.ContainsKey("a2a"))
            a2aConfig = ParseA2AConfig(a2amc.Get("a2a"));

        // MCP inbound profile: a top-level `mcpServer` (singular) block — distinct from the
        // client-side `mcpServers` block. ServeAsync prefers its inline `mcp` over this.
        MCPServeConfig? mcpServerConfig = null;
        if (opts.McpConfig is IDictionary<string, object?> mcpmc && mcpmc.ContainsKey("mcpServer"))
            mcpServerConfig = ParseMcpServeConfig(mcpmc.Get("mcpServer"));

        return new Toolkit(mcp, skill, builtins, agentTools, extras, a2aConfig, mcpServerConfig, opts.DisableTools);
    }

    /// <summary>Coerce a top-level <c>mcpServer</c> config value (an <see cref="MCPServeConfig"/> or a parsed dict) into an <see cref="MCPServeConfig"/>.</summary>
    private static MCPServeConfig? ParseMcpServeConfig(object? value)
    {
        if (value is MCPServeConfig cfg) return cfg;
        if (value is not IDictionary<string, object?> map) return null;
        var result = new MCPServeConfig
        {
            Name = map.Get("name") as string,
            Version = map.Get("version") as string,
        };
        if (map.Get("tools") is IEnumerable<object?> tools)
            result.Tools = tools.Select(t => t?.ToString() ?? "").ToList();
        return result;
    }

    /// <summary>Coerce a top-level <c>a2a</c> config value (an <see cref="A2AConfig"/> or a parsed dict) into an <see cref="A2AConfig"/>.</summary>
    private static A2AConfig? ParseA2AConfig(object? value)
    {
        if (value is A2AConfig cfg) return cfg;
        if (value is not IDictionary<string, object?> map) return null;
        var result = new A2AConfig
        {
            Name = map.Get("name") as string,
            Description = map.Get("description") as string,
            Version = map.Get("version") as string,
            Store = map.Get("store"),
        };
        if (map.Get("skills") is IEnumerable<object?> skills)
            result.Skills = skills.Select(s => s?.ToString() ?? "").ToList();
        if (map.Get("provider") is IDictionary<string, object?> prov)
            result.Provider = new A2AProvider
            {
                Organization = prov.Get("organization")?.ToString() ?? "",
                Url = prov.Get("url")?.ToString() ?? "",
            };
        return result;
    }

    private void Add(ITool t)
    {
        lock (_gate) AddLocked(t);
    }

    private void AddLocked(ITool t)
    {
        if (_byName.ContainsKey(t.Name))
        {
            Console.Error.WriteLine($"[toolnexus] duplicate tool name \"{t.Name}\" — keeping first");
            return;
        }
        _byName[t.Name] = t;
    }

    /// <summary>
    /// (SPEC §7C.1) An embeddable streamable-HTTP MCP server for this toolkit, to mount on the host's
    /// own HTTP server. <see cref="ServeAsync"/> is unchanged.
    /// </summary>
    public McpHttpHandler McpHandler(McpHandlerConfig? cfg = null) => new(this, cfg);

    /// <summary>Copy constructor for <see cref="MapTools"/>: shares the MCP and skill sources, starts with no tools.</summary>
    private Toolkit(Toolkit src)
    {
        _mcp = src._mcp;
        _skill = src._skill;
        _a2aConfig = src._a2aConfig;
        _mcpServerConfig = src._mcpServerConfig;
        _systemPrompt = src._systemPrompt;
    }

    /// <summary>
    /// (SPEC §8D.1) A new toolkit that shares <paramref name="source"/>'s MCP and skill sources and whose tools are
    /// the source's passed through <paramref name="fn"/> in order: it returns the tool to keep (possibly replaced) or
    /// null to drop it. The source is not modified. Closing the result closes the shared MCP connections, so close
    /// only one of them. A null source maps to an empty toolkit.
    /// </summary>
    public static Toolkit Map(Toolkit? source, Func<ITool, ITool?> fn)
    {
        if (source == null) return new Toolkit(new Toolkit(null, null, new List<ITool>(), new List<ITool>(), new List<ITool>(), null, null, null));
        var tools = source.Tools();
        var outTk = new Toolkit(source);
        foreach (var t in tools)
        {
            var kept = fn(t);
            if (kept != null) outTk.Add(kept);
        }
        return outTk;
    }

    /// <summary>Instance form of <see cref="Map"/>.</summary>
    public Toolkit MapTools(Func<ITool, ITool?> fn) => Map(this, fn);

    public List<ITool> Tools()
    {
        lock (_gate) return _byName.Values.ToList();
    }

    public ITool? Get(string name)
    {
        lock (_gate) return _byName.GetValueOrDefault(name);
    }

    /// <summary>
    /// Add native/http/custom tools at runtime. First-name-wins; warn on dup. Chainable. Safe to
    /// call while a turn is running and concurrently with other Register calls (SPEC §4C); a tool
    /// added mid-turn is offered from the next LLM call.
    /// </summary>
    public Toolkit Register(params ITool[] tools)
    {
        lock (_gate)
            foreach (var t in tools) AddLocked(t);
        return this;
    }

    /// <summary>
    /// Fetch a remote A2A agent's card at runtime and register its skills as tools.
    /// First-name-wins dedupe. Chainable.
    /// </summary>
    public async Task<Toolkit> AddAgentAsync(Agent ag)
    {
        var tools = await A2A.AgentTools(ag).ConfigureAwait(false);
        return Register(tools.ToArray());
    }

    /// <summary>Add a remote A2A agent by bare card URL (with optional headers/timeout/pollEvery).</summary>
    public Task<Toolkit> AddAgentAsync(string cardUrl, Agent? opts = null)
    {
        var ag = opts == null
            ? new Agent { Card = cardUrl }
            : new Agent { Card = cardUrl, Headers = opts.Headers, Timeout = opts.Timeout, PollEvery = opts.PollEvery };
        return AddAgentAsync(ag);
    }

    /// <summary>Options for <see cref="ServeAsync"/> — the host loop client plus the optional A2A profile.</summary>
    public sealed class ServeOptions
    {
        /// <summary>The unified LLM client that fulfils inbound tasks (<c>client.Run(text, toolkit)</c>).</summary>
        public LlmClient Client { get; set; } = null!;

        /// <summary>Opt-in A2A profile; falls back to a top-level <c>a2a</c> config block when null.</summary>
        public A2AConfig? A2A { get; set; }

        /// <summary>Fires on each served Task's terminal state with the <see cref="LlmClient.RunResult"/> telemetry.</summary>
        public OnTask? OnTask { get; set; }

        /// <summary>Opt-in MCP inbound profile; mounts a streamable-HTTP MCP server at <c>POST /mcp</c>. Falls back to a top-level <c>mcpServer</c> config block when null.</summary>
        public MCPServeConfig? Mcp { get; set; }

        /// <summary>Fires on each inbound MCP <c>tools/call</c>.</summary>
        public OnCall? OnCall { get; set; }
    }

    /// <summary>
    /// Serve this toolkit as an agent over HTTP. When the <c>a2a</c> profile is present
    /// (inline, or a top-level <c>a2a</c> config block the toolkit was built from), it mounts
    /// the A2A Agent Card (<c>/.well-known/agent-card.json</c>, built from skills) and a
    /// JSON-RPC endpoint (<c>SendMessage</c> + <c>GetTask</c>) fulfilled by the client. A message's
    /// A2A <c>contextId</c> keys the conversation via <c>client.Ask</c>, so a peer's turns are
    /// remembered through the client's <see cref="IConversationStore"/>.
    /// When <c>a2a</c> is absent, no A2A routes are mounted. Returns a stoppable handle.
    /// </summary>
    public Task<ServeHandle> ServeAsync(string addr, ServeOptions opts)
    {
        var a2a = opts.A2A ?? _a2aConfig;
        var mcp = opts.Mcp ?? _mcpServerConfig;
        var skills = _skill != null ? _skill.Skills.Values.ToList() : new List<SkillSource.SkillInfo>();
        return A2AServer.StartAsync(
            addr,
            a2a,
            skills,
            // A message's A2A contextId keys the conversation via client.Ask, so a peer's turns
            // are remembered through the client's IConversationStore; no contextId ⇒ stateless run.
            (text, contextId) => contextId != null
                ? opts.Client.AskAsync(text, this, contextId)
                : opts.Client.RunAsync(text, this),
            opts.OnTask,
            mcp,
            mcp != null ? Tools() : null,
            opts.OnCall);
    }

    /// <summary>
    /// Serve this toolkit as an MCP server for a local agent to call (SPEC §8C): a stateless
    /// streamable-HTTP endpoint at <c>http://127.0.0.1:&lt;ephemeral&gt;/mcp</c> behind a fresh
    /// bearer token. Same tool mapping and <see cref="MCPServeConfig"/> filter as §7C; tool names
    /// are served verbatim (<c>skill</c> stays <c>skill</c>). Close the returned server when done.
    /// </summary>
    public ToolkitMcpServer AsMcpServer(MCPServeConfig? config = null)
    {
        var cfg = config ?? new MCPServeConfig();
        return new ToolkitMcpServer(McpServe.ExposedMcpTools(Tools(), cfg), cfg);
    }

    public async Task<ToolResult> ExecuteAsync(string name, IDictionary<string, object?>? args, ToolContext? ctx = null)
    {
        var tool = Get(name);
        if (tool == null)
            return ToolResult.Error($"Unknown tool: {name}");
        return await tool.ExecuteAsync(args ?? new Dictionary<string, object?>(), ctx).ConfigureAwait(false);
    }

    /// <summary>Markdown skill catalog for the system prompt.</summary>
    public string SkillsPrompt() => _skill?.Prompt() ?? "";

    /// <summary>The skills the toolkit's skill source loaded, sorted by name in code-point order; empty without a skill source.</summary>
    public IReadOnlyList<SkillSource.SkillInfo> Skills()
        => _skill == null ? Array.Empty<SkillSource.SkillInfo>() : _skill.Skills.Values.OrderBy(s => s.Name, CodePointComparer.Instance).ToList();

    /// <summary>
    /// Makes the client build the system prompt of a run over this toolkit as <c>fn(system)</c>, where system is the
    /// client's SystemPrompt (after any harness Prompt), instead of joining SystemPrompt and <see cref="SkillsPrompt"/>.
    /// Meant for a harness's tools result (a fresh toolkit); null restores the default. Returns this.
    /// </summary>
    public Toolkit SetSystemPrompt(Func<string, string>? fn)
    {
        lock (_gate) _systemPrompt = fn;
        return this;
    }

    internal Func<string, string>? SystemPromptFn { get { lock (_gate) return _systemPrompt; } }

    /// <summary>server -&gt; "connected" | "failed" | "disabled".</summary>
    public IReadOnlyDictionary<string, string> McpStatus()
        => _mcp?.Status ?? new Dictionary<string, string>();

    public List<Dictionary<string, object?>> ToOpenAI() => Adapters.ToOpenAI(Tools());
    public List<Dictionary<string, object?>> ToAnthropic() => Adapters.ToAnthropic(Tools());
    public List<Dictionary<string, object?>> ToGemini() => Adapters.ToGemini(Tools());

    public async ValueTask DisposeAsync()
    {
        if (_mcp != null) await _mcp.DisposeAsync().ConfigureAwait(false);
    }
}
