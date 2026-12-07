package com.nabd.hms.exchange.abdm;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.FieldCipher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.common.TenantScope;
import com.nabd.hms.iam.api.ActorDirectory;
import com.nabd.hms.identity.api.AbdmHiuGateway;
import com.nabd.hms.identity.api.HealthIds;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * IDC-059: the clinic as an ABDM HIU. (1) The treating doctor raises a consent request for a patient's records held at other facilities (needs the clinic's
 * ABDM switch on, a verified facility id and an ABHA address on the patient); it is queued and sent to the HIE-CM outside any transaction. (2) The gateway's
 * callbacks move it on: on-init (the consent request id), notify (granted / denied / expired / revoked), on-fetch (the granted scope, which can only narrow ours),
 * on-request (the transaction id). (3) The HIP pushes the encrypted FHIR bundle: it is accepted once, for the transaction we asked for, decrypted with the
 * one-time key (Fidelius), parsed and kept only until the consent's dataEraseAt (capped by the clinic's view retention) or the patient's revocation. (4) The clinician
 * reads the items in a read-only panel. The job retries sends, expires and erases. Every step is gated on the clinic's ABDM switch (erasure and expiry are not:
 * they only remove). No @Transactional on the class: the gateway is called outside any DB transaction.
 */
@Service
class AbdmHiuService {

    private static final Logger log = LoggerFactory.getLogger(AbdmHiuService.class);
    private static final Pattern REF = Pattern.compile("^[A-Za-z0-9._:-]{1,100}$");
    private static final Pattern PURPOSE = Pattern.compile("^[A-Za-z0-9_.-]{1,64}$");
    static final Set<String> HI_TYPES = Set.of("Prescription", "DiagnosticReport", "OPConsultation", "DischargeSummary", "ImmunizationRecord", "HealthDocumentRecord", "WellnessRecord");
    static final int MAX_ENTRIES = 50;
    private static final int MAX_CONTENT = 8_000_000;
    private static final SecureRandom RANDOM = new SecureRandom();

    record CreateCmd(UUID patientId, String purpose, List<String> hiTypes, Instant from, Instant to, Instant expiry) {
    }

    private final HiuStore repo;
    private final AbdmHiuGateway gateway;
    private final HealthIds healthIds;
    private final TenantScope scope;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final FieldCipher cipher;
    private final Duration viewRetention;
    private final Duration keyTtl;
    private final int maxAttempts;
    private final ExecutorService replies = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "abdm-hiu-reply");
        t.setDaemon(true);
        return t;
    });

    AbdmHiuService(HiuStore repo, AbdmHiuGateway gateway, HealthIds healthIds, TenantScope scope, TenantContext tenantContext, ClinicClock clock, AuditService audit,
                   ActorDirectory actors, FieldCipher cipher, @Value("${app.exchange.abdm.hiu.view-retention:PT24H}") Duration viewRetention,
                   @Value("${app.exchange.abdm.hiu.key-ttl:PT2H}") Duration keyTtl, @Value("${app.exchange.abdm.hiu.max-attempts:8}") int maxAttempts) {
        this.repo = repo;
        this.gateway = gateway;
        this.healthIds = healthIds;
        this.scope = scope;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.audit = audit;
        this.actors = actors;
        this.cipher = cipher;
        this.viewRetention = viewRetention;
        this.keyTtl = keyTtl;
        this.maxAttempts = maxAttempts;
    }

    // ---------------------------------------------------------------- 1. the doctor's request

    /** 201 path: validates, queues. 409 abdm-not-enabled / hfr-not-verified, 422 no-abha, 403 doctor-only, 404 unknown patient, 400 invalid-request. */
    @Transactional
    UUID create(UUID staff, CreateCmd c) {
        UUID tenant = tenantContext.current();
        Instant now = clock.now();
        ActorDirectory.Actor actor = actors.findActor(tenant, staff).orElse(null);
        if (actor == null || !actor.clinician()) throw new ApiException(HttpStatus.FORBIDDEN, "doctor-only", "Not allowed", "Only a doctor raises a request for outside records.");
        if (!repo.patientExists(c.patientId())) throw ApiException.notFound();
        if (!healthIds.abdmEnabled()) throw new ApiException(HttpStatus.CONFLICT, "abdm-not-enabled", "ABDM is off", "This clinic has not switched ABDM on.");
        if (healthIds.facilityHfrId().isEmpty()) throw new ApiException(HttpStatus.CONFLICT, "hfr-not-verified", "Facility not verified", "The clinic's ABDM facility id is not verified yet.");
        if (healthIds.ofPatient(c.patientId()).abhaAddress() == null) throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "no-abha", "No ABHA address", "The patient has no ABHA address linked.");
        String purpose = c.purpose() == null ? "" : c.purpose().strip();
        List<String> types = c.hiTypes() == null ? List.of() : c.hiTypes().stream().distinct().toList();
        if (!PURPOSE.matcher(purpose).matches() || types.isEmpty() || !HI_TYPES.containsAll(types) || c.from() == null || c.to() == null || c.expiry() == null
                || !c.from().isBefore(c.to()) || c.to().isAfter(now) || !c.expiry().isAfter(now)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-request", "Invalid request", "Check the purpose, record types, date range (in the past) and expiry (in the future).");
        }
        UUID id = repo.insert(c.patientId(), staff, purpose, types, c.from(), c.to(), c.expiry(), now);
        audit.record(tenant, "staff", staff, actor.name(), actor.role(), null, "exchange.abdm.hiu_requested", "abdm_hiu_request", id, null, Map.of("hiTypes", types));
        return id;
    }

    /** Right after the request is saved: the first send, outside any transaction; a failure is left to the job's retries. */
    void startSend(UUID tenant, UUID id) {
        try {
            send(tenant, id);
        } catch (RuntimeException e) {
            log.warn("abdm hiu first send failed for tenant {} ({})", tenant, e.getClass().getSimpleName()); // log-phi-ok: id and class only
        }
    }

    @Transactional(readOnly = true)
    List<HiuStore.Row> list(UUID patientId) {
        return repo.list(patientId, 100);
    }

    @Transactional(readOnly = true)
    HiuStore.Row get(UUID id) {
        return repo.find(id, false).orElseThrow(ApiException::notFound);
    }

    record Viewed(HiuStore.Row request, List<HiuStore.Item> items) {
    }

    /** The viewer: only a RECEIVED request has items, and only until erase_at. Each read is audited (who, which request; never content). */
    @Transactional
    Viewed view(UUID id, UUID staff) {
        UUID tenant = tenantContext.current();
        HiuStore.Row r = repo.find(id, false).orElseThrow(ApiException::notFound);
        List<HiuStore.Item> items = "RECEIVED".equals(r.status()) ? repo.items(id, clock.now()) : List.of();
        ActorDirectory.Actor a = actors.findActor(tenant, staff).orElse(null);
        audit.record(tenant, "staff", staff, a == null ? "Staff" : a.name(), a == null ? "Staff" : a.role(), null, "exchange.abdm.hiu_viewed", "abdm_hiu_request", id, null, Map.of("items", items.size()));
        return new Viewed(r, items);
    }

    // ---------------------------------------------------------------- 2. gateway callbacks (the caller has verified the gateway's signature)

    void onInit(Map<String, Object> body) {
        String req = str(obj(body, "response"), "requestId");
        callback("request", req, () -> {
            HiuStore.Row r = repo.findByPending(UUID.fromString(req), true).orElse(null);
            if (r == null) return;
            if (obj(body, "error") != null) {
                if (repo.end(r.id(), "FAILED", "gateway-refused", clock.now(), false)) sys("exchange.abdm.hiu_failed", r.id(), Map.of("reason", "gateway-refused"));
                return;
            }
            String cr = str(obj(body, "consentRequest"), "id");
            if (cr == null || !REF.matcher(cr).matches()) return;
            repo.consentRequested(r.pendingRequestId(), cr, clock.now());
        });
    }

    void onNotify(String requestId, Map<String, Object> body) {
        Map<String, Object> n = obj(body, "notification");
        String cr = str(n, "consentRequestId");
        String status = str(n, "status");
        if (cr == null || status == null) return;
        List<String> ids = new ArrayList<>();
        for (Object a : list(n, "consentArtefacts")) {
            if (a instanceof Map<?, ?> m && m.get("id") instanceof String s && REF.matcher(s).matches()) ids.add(s);
        }
        Boolean[] granted = {false};
        UUID[] who = {null};
        UUID tenant = callback("consent-request", cr, () -> {
            HiuStore.Row r = repo.findByConsentRequest(cr, true).orElse(null);
            if (r == null) return;
            Instant now = clock.now();
            switch (status.toUpperCase(Locale.ROOT)) {
                case "GRANTED" -> {
                    // shortcut: one artefact per request (the first); a patient who grants per facility yields more, the rest are not requested, upgrade with the M3 sandbox cases
                    if (!ids.isEmpty() && repo.granted(r.id(), ids.get(0), now)) {
                        granted[0] = true;
                        who[0] = r.id();
                        sys("exchange.abdm.hiu_granted", r.id(), Map.of("artefacts", ids.size()));
                    }
                }
                case "DENIED" -> {
                    if (repo.end(r.id(), "DENIED", null, now, false)) sys("exchange.abdm.hiu_denied", r.id(), Map.of());
                }
                case "EXPIRED" -> {
                    if (repo.end(r.id(), "EXPIRED", "consent-expired", now, false)) sys("exchange.abdm.hiu_expired", r.id(), Map.of());
                }
                case "REVOKED" -> {
                    if (repo.end(r.id(), "REVOKED", "consent-revoked", now, true)) { // the patient took the consent back: every stored copy goes now
                        int n2 = repo.eraseRequest(r.id(), now);
                        sys("exchange.abdm.hiu_revoked", r.id(), Map.of("erased", n2));
                    }
                }
                default -> { }
            }
        });
        if (tenant != null && requestId != null && !ids.isEmpty()) {
            replies.execute(() -> {
                try {
                    gateway.acknowledgeConsentNotification(requestId, cr, ids);
                } catch (RuntimeException e) {
                    log.warn("abdm hiu acknowledgement not delivered ({})", e.getClass().getSimpleName()); // log-phi-ok: exception class name
                }
            });
        }
        if (tenant != null && granted[0]) startSend(tenant, who[0]);
    }

    void onFetch(Map<String, Object> body) {
        String req = str(obj(body, "response"), "requestId");
        UUID[] next = {null};
        UUID tenant = callback("request", req, () -> {
            HiuStore.Row r = repo.findByPending(UUID.fromString(req), true).orElse(null);
            if (r == null || !"GRANTED".equals(r.status())) return;
            Instant now = clock.now();
            Map<String, Object> d = obj(obj(body, "consent"), "consentDetail");
            if (obj(body, "error") != null || d == null || (str(d, "consentId") != null && !str(d, "consentId").equals(r.consentId()))
                    || (str(obj(body, "consent"), "status") != null && !"GRANTED".equalsIgnoreCase(str(obj(body, "consent"), "status")))) {
                if (repo.end(r.id(), "FAILED", "consent-not-valid", now, false)) sys("exchange.abdm.hiu_failed", r.id(), Map.of("reason", "consent-not-valid"));
                return;
            }
            Map<String, Object> perm = obj(d, "permission");
            Map<String, Object> range = obj(perm, "dateRange");
            Instant from = AbdmHipService.time(str(range, "from"));
            Instant to = AbdmHipService.time(str(range, "to"));
            Instant erase = AbdmHipService.time(str(perm, "dataEraseAt"));
            // the grant can only narrow what was asked for: never widen
            Instant gf = from == null || from.isBefore(r.from()) ? r.from() : from;
            Instant gt = to == null || to.isAfter(r.to()) ? r.to() : to;
            String mode = str(perm, "accessMode");
            if (!gf.isBefore(gt) || erase == null || !erase.isAfter(now) || (mode != null && !"VIEW".equalsIgnoreCase(mode))) {
                if (repo.end(r.id(), "FAILED", "consent-window", now, false)) sys("exchange.abdm.hiu_failed", r.id(), Map.of("reason", "consent-window"));
                return;
            }
            Instant cap = now.plus(viewRetention);
            if (repo.fetched(r.id(), gf, gt, erase.isBefore(cap) ? erase : cap, now)) next[0] = r.id();
        });
        if (tenant != null && next[0] != null) startSend(tenant, next[0]);
    }

    void onRequest(Map<String, Object> body) {
        String req = str(obj(body, "response"), "requestId");
        callback("request", req, () -> {
            HiuStore.Row r = repo.findByPending(UUID.fromString(req), true).orElse(null);
            if (r == null || !"FETCHED".equals(r.status())) return;
            Map<String, Object> hi = obj(body, "hiRequest");
            String tx = str(hi, "transactionId");
            Instant now = clock.now();
            if (obj(body, "error") != null || tx == null || !REF.matcher(tx).matches() || !"ACKNOWLEDGED".equalsIgnoreCase(str(hi, "sessionStatus"))) {
                if (repo.end(r.id(), "FAILED", "data-request-refused", now, false)) sys("exchange.abdm.hiu_failed", r.id(), Map.of("reason", "data-request-refused"));
                return;
            }
            repo.dataRequested(r.id(), tx, now);
        });
    }

    /**
     * The data push of a HIP (not signed by the gateway: it is authenticated by the transaction id we were given and by the payload only we can open). One push,
     * for a DATA_REQUESTED transaction, once: the request moves to RECEIVED in the same transaction that stores the items, so a replay or a second push changes
     * nothing. 400 invalid-payload when it cannot be decrypted, checked or parsed (nothing is stored). An unknown transaction is dropped silently.
     */
    void receive(Map<String, Object> body) {
        String tx = str(body, "transactionId");
        UUID tenant = tx == null || !REF.matcher(tx).matches() ? null : repo.tenantFor("transaction", tx).orElse(null);
        if (tenant == null) return;
        UUID t = tenant;
        scope.run(t, () -> {
            if (!healthIds.abdmEnabled()) return;
            HiuStore.Row r = repo.findByTransaction(tx, true).orElse(null);
            Instant now = clock.now();
            if (r == null || !"DATA_REQUESTED".equals(r.status()) || r.privateKey() == null) return;
            if (r.keyExpiry() == null || !now.isBefore(r.keyExpiry())) {
                if (repo.end(r.id(), "FAILED", "key-expired", now, false)) sys("exchange.abdm.hiu_failed", r.id(), Map.of("reason", "key-expired"));
                return;
            }
            List<HiuBundleParser.Item> items = new ArrayList<>();
            List<String> contexts = new ArrayList<>();
            try {
                Map<String, Object> km = obj(body, "keyMaterial");
                String senderKey = str(obj(km, "dhPublicKey"), "keyValue");
                String senderNonce = str(km, "nonce");
                List<?> entries = list(body, "entries");
                Number pages = body.get("pageCount") instanceof Number n ? n : 1;
                if (senderKey == null || senderNonce == null || senderKey.length() > 100 || senderNonce.length() > 100 || entries.isEmpty() || entries.size() > MAX_ENTRIES || pages.intValue() != 1) {
                    throw new IllegalArgumentException("shape"); // shortcut: a paged push (pageCount > 1) is refused, upgrade with the M3 sandbox cases
                }
                byte[] priv = cipher.decrypt(r.privateKey(), FieldCipher.Aad.of(t, "abdm_hiu_requests", "hiu_private_key", r.id()));
                KeyPair mine = new KeyPair(FideliusCrypto.publicKey(r.publicKey()), KeyFactory.getInstance("XDH").generatePrivate(new PKCS8EncodedKeySpec(priv)));
                byte[] myNonce = Base64.getDecoder().decode(r.nonce());
                for (Object o : entries) {
                    if (!(o instanceof Map<?, ?> e) || !(e.get("content") instanceof String content) || content.length() > MAX_CONTENT) throw new IllegalArgumentException("entry");
                    byte[] plain = FideliusCrypto.decrypt(mine, myNonce, senderKey, senderNonce, content);
                    if (e.get("checksum") instanceof String sum && !sum.isBlank() && !md5(plain).equalsIgnoreCase(sum.strip())) throw new IllegalArgumentException("checksum");
                    String ctx = e.get("careContextReference") instanceof String s && s.length() <= 100 ? s : null;
                    for (HiuBundleParser.Item i : HiuBundleParser.parse(plain)) {
                        items.add(i);
                        contexts.add(ctx);
                    }
                    if (items.size() > HiuBundleParser.MAX_ITEMS) throw new IllegalArgumentException("too many");
                }
            } catch (IllegalArgumentException | GeneralSecurityException | FieldCipher.DecryptException | ClassCastException e) {
                log.warn("abdm hiu data push refused for tenant {} ({})", t, e.getClass().getSimpleName()); // log-phi-ok: id and class only
                throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-payload", "Invalid payload", "The data could not be decrypted or read.");
            }
            if (!repo.received(r.id(), now)) return;
            Instant erase = r.eraseAt() == null ? now : r.eraseAt();
            for (int i = 0; i < items.size(); i++) {
                HiuBundleParser.Item it = items.get(i);
                repo.insertItem(r.id(), r.patientId(), contexts.get(i), it.resourceType(), it.title(), it.effectiveAt(), it.body(), erase);
            }
            sys("exchange.abdm.hiu_received", r.id(), Map.of("items", items.size()));
        });
    }

    /** Resolves the clinic of a callback (the gateway names a request, not a clinic), checks its ABDM switch, runs the work in its scope. Null = dropped. */
    private UUID callback(String kind, String ref, Runnable work) {
        if (ref == null || ref.length() > 100) return null;
        UUID tenant = repo.tenantFor(kind, ref).orElse(null);
        if (tenant == null) {
            log.warn("abdm hiu callback for an unknown request ignored");
            return null;
        }
        try {
            scope.run(tenant, () -> {
                if (healthIds.abdmEnabled()) work.run();
            });
        } catch (RuntimeException e) { // never the body: it holds the patient's ABHA address
            log.warn("abdm hiu callback failed for tenant {} ({})", tenant, e.getClass().getSimpleName()); // log-phi-ok: id and class only
            return null;
        }
        return tenant;
    }

    // ---------------------------------------------------------------- 3. sending, expiry, erasure (the job)

    /** One pass for one tenant; a failing step does not stop the others. Expiry and erasure run whatever the ABDM switch says: they only remove. */
    void runTenant(UUID tenant) {
        Instant now = clock.now();
        for (UUID id : scope.run(tenant, () -> repo.expireDue(now))) {
            scope.run(tenant, () -> sys("exchange.abdm.hiu_expired", id, Map.of()));
        }
        for (UUID id : scope.run(tenant, () -> repo.eraseDue(now))) {
            scope.run(tenant, () -> sys("exchange.abdm.hiu_erased", id, Map.of()));
        }
        for (UUID id : scope.run(tenant, () -> repo.dueSend(now, 20))) {
            try {
                send(tenant, id);
            } catch (RuntimeException e) {
                log.warn("abdm hiu send failed for tenant {} ({})", tenant, e.getClass().getSimpleName()); // log-phi-ok: id and class only
            }
        }
    }

    private record Prepared(HiuStore.Row row, String hiuId, String abha, String requester, String publicKey, String nonce, Instant keyExpiry) {
    }

    void send(UUID tenant, UUID id) {
        Instant now = clock.now();
        Prepared p = scope.run(tenant, () -> prepare(tenant, id, now));
        if (p == null) return;
        HiuStore.Row r = p.row();
        try {
            switch (r.status()) {
                case "QUEUED" -> gateway.requestConsent(r.pendingRequestId(), p.hiuId(), p.abha(), p.requester(), r.purposeCode(), r.hiTypes(), r.from(), r.to(), r.expiry());
                case "GRANTED" -> gateway.fetchConsent(r.pendingRequestId(), r.consentId());
                case "FETCHED" -> gateway.requestHealthInformation(r.pendingRequestId(), r.consentId(), r.grantedFrom(), r.grantedTo(), p.publicKey(), p.nonce(), p.keyExpiry());
                default -> { }
            }
        } catch (RuntimeException e) {
            log.warn("abdm hiu gateway call not accepted for tenant {} ({})", tenant, e.getClass().getSimpleName()); // log-phi-ok: id and class only
            if (r.attempts() >= maxAttempts) {
                scope.run(tenant, () -> {
                    if (repo.end(id, "FAILED", "send-failed", clock.now(), false)) sys("exchange.abdm.hiu_failed", id, Map.of("reason", "send-failed"));
                });
            }
            return;
        }
        if ("QUEUED".equals(r.status())) scope.run(tenant, () -> repo.sent(id, clock.now()));
    }

    /** Claims one due attempt (fresh REQUEST-ID, next attempt already scheduled) and gathers what the call needs; null = nothing to send (switch off, not due, ended). */
    private Prepared prepare(UUID tenant, UUID id, Instant now) {
        if (!healthIds.abdmEnabled()) return null;
        HiuStore.Row cur = repo.find(id, false).orElse(null);
        if (cur == null) return null;
        String hiu = null;
        String abha = null;
        String requester = null;
        if ("QUEUED".equals(cur.status())) {
            hiu = healthIds.facilityHfrId().orElse(null);
            abha = healthIds.ofPatient(cur.patientId()).abhaAddress();
            if (hiu == null || abha == null) {
                if (repo.end(id, "FAILED", hiu == null ? "hfr-not-verified" : "no-abha", now, false)) sys("exchange.abdm.hiu_failed", id, Map.of("reason", hiu == null ? "hfr-not-verified" : "no-abha"));
                return null;
            }
            requester = actors.findActor(tenant, cur.requestedBy()).map(ActorDirectory.Actor::name).orElse("Doctor");
        }
        HiuStore.Row r = repo.claim(id, now, now.plus(backoff(cur.attempts() + 1))).orElse(null);
        if (r == null) return null;
        if ("FETCHED".equals(r.status())) {
            try {
                KeyPair kp = KeyPairGenerator.getInstance("X25519").generateKeyPair();
                byte[] nonce = new byte[32];
                RANDOM.nextBytes(nonce);
                String pub = Base64.getEncoder().encodeToString(FideliusCrypto.rawPublic(kp));
                String n = Base64.getEncoder().encodeToString(nonce);
                Instant keyExpiry = now.plus(keyTtl);
                repo.keyMaterial(id, cipher.encrypt(kp.getPrivate().getEncoded(), FieldCipher.Aad.of(tenant, "abdm_hiu_requests", "hiu_private_key", id)), pub, n, keyExpiry);
                return new Prepared(r, null, null, null, pub, n, keyExpiry);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("key generation failed", e);
            }
        }
        return new Prepared(r, hiu, abha, requester, null, null, null);
    }

    private static Duration backoff(int attempt) {
        return Duration.ofSeconds(Math.min(900, 30L << Math.min(attempt, 5)));
    }

    // ---------------------------------------------------------------- helpers

    private void sys(String action, UUID id, Map<String, ?> after) {
        audit.record(tenantContext.current(), "system", null, "ABDM", "System", null, action, "abdm_hiu_request", id, null, after);
    }

    private static String md5(byte[] b) { // the checksum field of the ABDM data-push contract; not a security control
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(b));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> obj(Map<String, Object> m, String k) {
        return m != null && m.get(k) instanceof Map<?, ?> o ? (Map<String, Object>) o : null;
    }

    private static String str(Map<String, Object> m, String k) {
        return m != null && m.get(k) instanceof String s && !s.isBlank() ? s : null;
    }

    private static List<?> list(Map<String, Object> m, String k) {
        return m != null && m.get(k) instanceof List<?> l ? l : List.of();
    }
}
