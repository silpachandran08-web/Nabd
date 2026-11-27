package com.nabd.comms.onboarding;

/**
 * COM-017: the Meta Graph API calls of Embedded Signup, as a port. {@link HttpMetaGraph} is the real client; tests use a stub.
 * Every method either succeeds or throws {@link MetaException}; none returns or logs a body.
 */
public interface MetaGraph {

    record PhoneInfo(String displayPhone, String displayName, String nameStatus, String codeVerificationStatus, String status) {}

    record Template(String name, String language, String category, String body) {}

    /** @param permanent true when retrying cannot help (4xx); false for 429/5xx/timeouts */
    class MetaException extends RuntimeException {
        private final boolean permanent;
        private final int httpStatus;

        public MetaException(String message, int httpStatus, boolean permanent) {
            super(message);
            this.httpStatus = httpStatus;
            this.permanent = permanent;
        }

        public boolean permanent() {
            return permanent;
        }

        public int httpStatus() {
            return httpStatus;
        }
    }

    /** Embedded Signup authorization code (single use, short lived) to the clinic's business token. */
    String exchangeCode(String code);

    /** Registers the number on the Cloud API with a two-step-verification PIN. Idempotent on Meta's side. */
    void registerPhone(String token, String phoneNumberId, String pin);

    /** Subscribes the app to the WABA's webhooks. Idempotent on Meta's side. */
    void subscribeApp(String token, String wabaId);

    PhoneInfo phoneInfo(String token, String phoneNumberId);

    /** @return Meta's template id; an "already exists" answer returns null and is not an error */
    String createTemplate(String token, String wabaId, Template template);
}
