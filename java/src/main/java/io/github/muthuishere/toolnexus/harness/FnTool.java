package io.github.muthuishere.toolnexus.harness;

import io.github.muthuishere.toolnexus.Tool;
import io.github.muthuishere.toolnexus.ToolContext;
import io.github.muthuishere.toolnexus.ToolHints;
import io.github.muthuishere.toolnexus.ToolResult;

import java.util.Map;
import java.util.function.BiFunction;

/** A plain function-backed {@link Tool} (source "custom") for harness adapters. */
public final class FnTool implements Tool {
    private final String name;
    private final String description;
    private final Map<String, Object> schema;
    private final ToolHints hints;
    private final BiFunction<Map<String, Object>, ToolContext, ToolResult> fn;

    public FnTool(String name, String description, Map<String, Object> schema, ToolHints hints,
                  BiFunction<Map<String, Object>, ToolContext, ToolResult> fn) {
        this.name = name;
        this.description = description;
        this.schema = schema;
        this.hints = hints;
        this.fn = fn;
    }

    @Override public String name() { return name; }

    @Override public String description() { return description; }

    @Override public Map<String, Object> inputSchema() { return schema; }

    @Override public String source() { return "custom"; }

    @Override public ToolHints hints() { return hints; }

    @Override
    public ToolResult execute(Map<String, Object> args, ToolContext ctx) {
        return fn.apply(args, ctx);
    }
}
