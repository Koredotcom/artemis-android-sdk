package artemis.socket;

import com.google.gson.JsonObject;

/** Why a live call, consent, or invitation request failed. */
public final class ArtemisOmnichannelException extends RuntimeException {
    private final String code;
    private final boolean retryable;

    ArtemisOmnichannelException(String code, String message, boolean retryable) {
        super(message);
        this.code = code;
        this.retryable = retryable;
    }

    static ArtemisOmnichannelException from(JsonObject error, String fallbackCode, String fallbackMessage, boolean retryable) {
        String code = LiveJson.string(error, "code"), message = LiveJson.string(error, "message");
        return new ArtemisOmnichannelException(code == null ? fallbackCode : code, message == null ? fallbackMessage : message,
            retryable || LiveJson.isTrue(error, "retryable"));
    }

    /** Stable code from Runtime or the SDK, such as {@code CONSENT_REQUIRED}. */
    public String getCode() { return code; }

    /** True when the same call can work a little later. */
    public boolean isRetryable() { return retryable; }
}
