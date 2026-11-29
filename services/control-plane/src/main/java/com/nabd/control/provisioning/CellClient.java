package com.nabd.control.provisioning;

import java.util.Map;
import java.util.UUID;

/**
 * The Control Plane's view of one regional cell's internal API (Core's InternalTenantCommandController). Every call carries an
 * Idempotency-Key: repeating a key returns the cell's stored result and never runs the effect twice.
 */
public interface CellClient {

    Map<String, Object> createTenant(String cell, UUID key, Map<String, Object> body);

    /** seed_presets, invite_owner, copy_config or go_live. */
    Map<String, Object> step(String cell, UUID key, UUID tenantId, String step);

    Map<String, Object> compensate(String cell, UUID key, UUID tenantId, String step);

    Map<String, Object> lifecycle(String cell, UUID key, UUID tenantId, Map<String, Object> body);

    /** A refusal or a failure of a cell call. {@code retryable} is true for a dropped network or a 5xx: the same key may be sent again. */
    class CellException extends RuntimeException {
        private final int status;
        private final String code;
        private final boolean retryable;

        public CellException(int status, String code, String message, boolean retryable) {
            super(message);
            this.status = status;
            this.code = code;
            this.retryable = retryable;
        }

        public int status() {
            return status;
        }

        public String code() {
            return code;
        }

        public boolean retryable() {
            return retryable;
        }
    }
}
