package io.github.muthuishere.toolnexus.coderuntime;

/** Base type of the code-runtime failures. */
public class CodeRuntimeException extends RuntimeException {
    public CodeRuntimeException(String message) { super(message); }
    public CodeRuntimeException(String message, Throwable cause) { super(message, cause); }
}
