package io.github.muthuishere.toolnexus.coderuntime;

/** One pre-flight finding (syntax error or unknown operation). */
public record Diagnostic(int line, int col, String message, String hint) {
    @Override
    public String toString() {
        String s = line + ":" + col + " " + message;
        if (hint != null && !hint.isEmpty()) s += " (did you mean " + hint + "?)";
        return s;
    }
}
