package io.github.muthuishere.toolnexus.harness;

import io.github.muthuishere.toolnexus.Harness;
import io.github.muthuishere.toolnexus.InProcess;
import io.github.muthuishere.toolnexus.LlmClient;
import io.github.muthuishere.toolnexus.LlmClient.RunResult;
import io.github.muthuishere.toolnexus.ToolResult;
import io.github.muthuishere.toolnexus.Toolkit;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The reusable conformance kit for {@link Harness} adapters (the Go {@code harnesstest} package). An
 * adapter's own test calls these with a factory; it passes only when the three seam properties hold:
 * hooks chain without overwriting the host's, cancellation reaches the harness's tools, and close is idempotent.
 */
public final class HarnessKit {
    private HarnessKit() {}

    public static Toolkit emptyToolkit() {
        return Toolkit.create(new Toolkit.Options().builtins(false));
    }

    public static void hooksChainAndNeverOverwriteHost(Supplier<Harness> factory) {
        Harness h = factory.get();
        try {
            Script model = new Script(Script.call("call_1", "host_echo", Map.of()), Script.say("done"));
            List<String> events = Collections.synchronizedList(new ArrayList<>());
            LlmClient.Hooks host = new LlmClient.Hooks()
                    .beforeLLM(ev -> {
                        events.add("host.beforeLLM");
                        return null;
                    })
                    .beforeTool(ev -> {
                        events.add("host.beforeTool:" + ev.name());
                        return null;
                    })
                    .afterTool(ev -> {
                        events.add("host.afterTool:" + ev.name());
                        return null;
                    });
            LlmClient client = InProcess.createClient(new InProcess.Options().model("m").generate(model)
                    .systemPrompt("HOST-PROMPT").hooks(host).harness(h));
            Toolkit tk = emptyToolkit();
            tk.register(new FnTool("host_echo", "echo", Map.of("type", "object"), null, (a, c) -> ToolResult.ok("echoed")));
            RunResult res = client.run("go", tk);
            assertEquals("done", res.status);
            String got = String.join(",", events);
            for (String want : List.of("host.beforeLLM", "host.beforeTool:host_echo", "host.afterTool:host_echo")) {
                assertTrue(got.contains(want), "host hook " + want + " was dropped; saw " + got);
            }
            assertTrue(Script.systemPrompt(model.reqs.get(0)).contains("HOST-PROMPT"), "host system prompt was overwritten");
        } finally {
            h.close();
        }
    }

    public static void cancellationReachesTools(Supplier<Harness> factory, String cancelTool, Map<String, Object> cancelArgs) throws Exception {
        Harness h = factory.get();
        try {
            Script model = new Script(Script.call("call_1", cancelTool, cancelArgs), Script.say("done"));
            LlmClient client = InProcess.createClient(new InProcess.Options().model("m").generate(model).harness(h));
            LlmClient.CancelToken token = new LlmClient.CancelToken();
            Thread t = new Thread(() -> {
                try {
                    client.run("go", null, null, token);
                } catch (RuntimeException expected) {
                    // a cancelled run throws CancelledException
                }
            });
            t.start();
            Thread.sleep(500);
            token.cancel();
            t.join(10_000);
            assertFalse(t.isAlive(), "cancelling the turn did not stop the harness tool");
        } finally {
            h.close();
        }
    }

    public static void closeIsIdempotent(Supplier<Harness> factory) {
        Harness h = factory.get();
        for (int i = 0; i < 3; i++) h.close();
    }

    /** Runs the whole kit; {@code cancelTool} null skips the cancellation property. */
    public static void run(Supplier<Harness> factory, String cancelTool, Map<String, Object> cancelArgs) throws Exception {
        hooksChainAndNeverOverwriteHost(factory);
        if (cancelTool != null) cancellationReachesTools(factory, cancelTool, cancelArgs);
        closeIsIdempotent(factory);
    }
}
