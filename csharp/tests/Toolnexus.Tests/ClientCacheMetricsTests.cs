using System.Collections.Concurrent;

namespace Toolnexus.Tests;

/// <summary>#261: the "llm" metric event and Prometheus text carry per-call cache tokens.
/// Hermetic — a stub server stands in for the provider.</summary>
public class ClientCacheMetricsTests
{
    private static async Task<(List<MetricEvent> Events, string Prom)> RunAsync(string style, string respBody, bool stream = false)
    {
        using var llm = new StubServer(ctx => StubServer.Respond(ctx, 200, respBody));
        await using var tk = await Toolkit.CreateAsync(new Toolkit.Options { Builtins = false });
        var events = new ConcurrentQueue<MetricEvent>();
        var client = LlmClient.Create(new LlmClient.Options
        {
            BaseUrl = llm.BaseUrl, Style = style, Model = "m", ApiKey = "k", OnMetric = events.Enqueue,
        });
        if (stream) await client.StreamAsync("hi", tk, _ => { });
        else await client.RunAsync("hi", tk);
        return (events.Where(e => e.Event == "llm").ToList(), client.Metrics());
    }

    [Fact]
    public async Task Anthropic_CarriesCacheTokens()
    {
        var (ev, prom) = await RunAsync("anthropic",
            "{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":10,\"output_tokens\":4,\"cache_read_input_tokens\":300,\"cache_creation_input_tokens\":40}}");
        var e = Assert.Single(ev);
        Assert.Equal(10, e.PromptTokens); // anthropic excludes cache tokens
        Assert.Equal(300, e.CacheReadTokens);
        Assert.Equal(40, e.CacheWriteTokens);
        Assert.Contains("toolnexus_llm_tokens_total{type=\"cache_read\"} 300", prom);
        Assert.Contains("toolnexus_llm_tokens_total{type=\"cache_write\"} 40", prom);
    }

    [Fact]
    public async Task OpenAi_CarriesCachedTokens()
    {
        var (ev, prom) = await RunAsync("openai",
            "{\"choices\":[{\"message\":{\"content\":\"ok\"}}],\"usage\":{\"prompt_tokens\":500,\"completion_tokens\":4,\"total_tokens\":504,\"prompt_tokens_details\":{\"cached_tokens\":384}}}");
        var e = Assert.Single(ev);
        Assert.Equal(500, e.PromptTokens); // openai includes the cached part
        Assert.Equal(384, e.CacheReadTokens);
        Assert.Equal(0, e.CacheWriteTokens);
        Assert.Contains("toolnexus_llm_tokens_total{type=\"cache_read\"} 384", prom);
        Assert.DoesNotContain("cache_write", prom);
    }

    [Fact]
    public async Task OpenAiStreaming_CarriesPerCallCachedTokens()
    {
        var (ev, prom) = await RunAsync("openai",
            "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n" +
            "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":500,\"completion_tokens\":4,\"total_tokens\":504,\"prompt_tokens_details\":{\"cached_tokens\":384}}}\n\n" +
            "data: [DONE]\n\n", stream: true);
        var e = Assert.Single(ev);
        Assert.Equal(500, e.PromptTokens);
        Assert.Equal(384, e.CacheReadTokens);
        Assert.Contains("toolnexus_llm_tokens_total{type=\"cache_read\"} 384", prom);
    }

    [Fact]
    public async Task NoCacheData_ZerosAndNoCacheSeries()
    {
        var (ev, prom) = await RunAsync("openai",
            "{\"choices\":[{\"message\":{\"content\":\"ok\"}}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":4,\"total_tokens\":9}}");
        var e = Assert.Single(ev);
        Assert.Equal(0, e.CacheReadTokens);
        Assert.Equal(0, e.CacheWriteTokens);
        Assert.DoesNotContain("cache_", prom);
    }
}
