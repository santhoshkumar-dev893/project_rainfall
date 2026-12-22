package com.c360.ai;

/**
 * Why a call to the model failed, by kind only. The message never holds the prompt, the key, the token or
 * anything from the response body, so it is safe to log.
 */
public class AdvisorException extends RuntimeException {
    public enum Kind { DISABLED, AUTH, TIMEOUT, HTTP, BAD_REPLY }

    private final Kind kind;

    public AdvisorException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public Kind kind() { return kind; }
}
