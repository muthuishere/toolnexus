package io.github.muthuishere.toolnexus;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SPEC 8D.1: identifies the run a hook, tool or harness call belongs to. The client sets it for the
 * duration of every run, ask and stream entry point, on the run's thread and on the threads it starts
 * for tool calls, so a harness can keep per-run state when one client serves several runs at once.
 * Read it with {@link #current()}.
 */
public final class RunInfo {
    private static final AtomicLong SEQ = new AtomicLong();
    private static final InheritableThreadLocal<RunInfo> CURRENT = new InheritableThreadLocal<>();

    private final String id;
    private final String conversationId;
    private final String style;
    private final LlmClient.Hooks hostHooks;
    private volatile boolean ended;
    private volatile List<ContentPart> promptParts;
    private final List<Runnable> onEnd = new CopyOnWriteArrayList<>();

    RunInfo(String conversationId, String style, LlmClient.Hooks hostHooks) {
        this.id = "run-" + System.nanoTime() + "-" + SEQ.incrementAndGet();
        this.conversationId = conversationId == null ? "" : conversationId;
        this.style = style == null || style.isEmpty() ? "openai" : style;
        this.hostHooks = hostHooks;
    }

    /** A RunInfo for a harness test or a host driving a harness by hand. */
    public static RunInfo of(String conversationId, String style, LlmClient.Hooks hostHooks) {
        return new RunInfo(conversationId, style, hostHooks);
    }

    /** The run the calling thread belongs to, or null outside a run. */
    public static RunInfo current() {
        return CURRENT.get();
    }

    static RunInfo set(RunInfo ri) {
        RunInfo prev = CURRENT.get();
        if (ri == null) CURRENT.remove();
        else CURRENT.set(ri);
        return prev;
    }

    /** Unique per run in this process. */
    public String id() { return id; }

    /** The ask / stream id; empty for a plain run. */
    public String conversationId() { return conversationId; }

    /** The client's provider style, "openai" or "anthropic". */
    public String style() { return style; }

    /**
     * The host's own hooks on the client running this run, before any harness's hooks were chained on
     * (null when none). A harness that runs tool calls on the model's behalf gates them with these.
     */
    public LlmClient.Hooks hostHooks() { return hostHooks; }

    void setPromptParts(List<ContentPart> parts) { this.promptParts = parts; }

    /**
     * The part list the host passed as the prompt (null for a plain text prompt). With a harness set the seed message
     * degrades an unsupported part to a placeholder, so a harness that stores attachments reads them from here.
     */
    public List<ContentPart> promptParts() { return promptParts; }

    /** Runs {@code r} with {@code ri} as the current run of the calling thread (null clears it), restoring the previous one. */
    public static void runWith(RunInfo ri, Runnable r) {
        RunInfo prev = set(ri);
        try {
            r.run();
        } finally {
            set(prev);
        }
    }

    /** True once the run (or stream) has returned. */
    public boolean ended() { return ended; }

    /** Runs {@code r} when the run ends (at once when it already has). */
    public void onEnd(Runnable r) {
        onEnd.add(r);
        if (ended) r.run();
    }

    void end() {
        ended = true;
        for (Runnable r : onEnd) {
            try {
                r.run();
            } catch (RuntimeException ignored) {
                // an end listener must not mask the run's result
            }
        }
    }
}
