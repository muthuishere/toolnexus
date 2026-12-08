package io.github.muthuishere.toolnexus.coderuntime;

import java.util.Map;

/** One persisted top-level binding of a session ({@code info} holds name, type, preview). */
public record Var(String name, Map<String, Object> info) {}
