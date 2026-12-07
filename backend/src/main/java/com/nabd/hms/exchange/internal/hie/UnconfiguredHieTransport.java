package com.nabd.hms.exchange.internal.hie;

import org.springframework.stereotype.Component;

/**
 * PHL-051: the default transport until a real channel to ABDM, NABIDH, Malaffi or the Saudi exchange is connected (each needs the exchange's own
 * onboarding, certificates and endpoint: external). It refuses every message, so submissions stay pending/failed and retry; nothing is faked.
 */
@Component
class UnconfiguredHieTransport implements HieTransport {

    @Override
    public Ack send(Message message) {
        return Ack.failed("transport-not-configured");
    }
}
