package org.hdsl.studio.provider;

/**
 * Provider-call failure with a classified error code (docs/studio.md §6):
 * the classification decides retryability, the UI copy decides what the user
 * reads.
 */
public final class ProviderException extends Exception {

    public ProviderException(String code, String message) {
        this(code, message, null);
    }

    public ProviderException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    private final String code;

    public String code() {
        return code;
    }

    public static boolean retryable(String code) {
        return switch (code) {
            // moderation/params/balance failures only get worse when retried
            case "rate_limited", "provider_unavailable" -> true;
            default -> false;
        };
    }
}
