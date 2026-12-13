package com.nabd.edge;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.UUID;

/** Core's ACC-038 contract: GET /internal/v1/tenants/{tid}/availability. The Edge never imports Core code. */
@Component
public class CoreClient {

    private final Http http;
    private final String base;
    private final ObjectMapper json;

    CoreClient(EdgeProperties p, ObjectMapper json) {
        this.http = new Http(p.coreTimeoutMs(), p.coreToken());
        this.base = p.coreUrl();
        this.json = json;
    }

    /** The sessions of one doctor on one day, exactly as Core returns them (possibly empty). */
    public JsonNode doctorDay(UUID tenantId, UUID doctorId, LocalDate day) {
        String body = http.get(base + "/internal/v1/tenants/" + tenantId + "/availability?doctorId=" + doctorId
                + "&from=" + day + "&to=" + day);
        for (JsonNode d : json.readTree(body).path("doctors")) {
            if (doctorId.toString().equals(d.path("doctorId").asString(""))) {
                return d.path("sessions");
            }
        }
        return json.createArrayNode();
    }

    /** IDC-005: the privacy notice in force for a language (version echoed back on capture, path of the public page). */
    public record Notice(String version, String language, String path) {
    }

    public Notice currentNotice(UUID tenantId, String language) {
        JsonNode n = json.readTree(http.get(base + "/internal/v1/tenants/" + tenantId + "/privacy-notice/current?language=" + language));
        return new Notice(n.path("version").asString(""), n.path("language").asString(language), n.path("path").asString(""));
    }

    /** IDC-005: relays the taps. Idempotent on the wamid at Core, so a re-run after a version conflict stores nothing twice.
     * @return false when Core says the notice version is stale (409): the caller shows the current notice again. */
    public boolean relayConsent(UUID tenantId, String phoneHash, java.util.Map<String, Boolean> decisions, String noticeVersion, String language, String wamid) {
        return relayConsentRecord(tenantId, phoneHash, decisions, noticeVersion, language, wamid) != null;
    }

    /** As {@link #relayConsent}, returning the id of the first stored decision (ACC-043 hands it to patient creation); null on a stale notice. */
    public String relayConsentRecord(UUID tenantId, String phoneHash, java.util.Map<String, Boolean> decisions, String noticeVersion, String language, String wamid) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("phoneHash", phoneHash);
        m.put("decisions", decisions.entrySet().stream().map(e -> java.util.Map.of("purpose", e.getKey(), "granted", e.getValue())).toList());
        m.put("noticeVersion", noticeVersion);
        m.put("language", language);
        m.put("evidence", java.util.Map.of("wamid", wamid));
        try {
            return json.readTree(http.post(base + "/internal/v1/tenants/" + tenantId + "/patients/consents", json.writeValueAsString(m)))
                    .path("consentIds").path(0).asString("");
        } catch (Http.UpstreamStatusException e) {
            if (e.status == 409) {
                return null;
            }
            throw e;
        }
    }

    /** ACC-043: patientRef when created; otherwise code is POSSIBLE_DUPLICATE, GUARDIAN_REQUIRED or CONSENT_REQUIRED and nothing was stored. */
    public record Created(String patientRef, String code) {
    }

    public Created createPatient(UUID tenantId, java.util.Map<String, Object> body, String idempotencyKey) {
        try {
            return new Created(json.readTree(http.post(base + "/internal/v1/tenants/" + tenantId + "/patients", json.writeValueAsString(body), idempotencyKey))
                    .path("patientRef").asString(""), null);
        } catch (Http.UpstreamStatusException e) {
            String code = e.status == 409 || e.status == 422 ? json.readTree(e.body).path("code").asString("") : "";
            if (code.isEmpty()) {
                throw e;
            }
            return new Created(null, code);
        }
    }

    /** ACC-043: the fields the patient answered in chat (address, email, language) onto the record. */
    public void completePatient(UUID tenantId, String patientRef, java.util.Map<String, Object> fields, String idempotencyKey) {
        http.patch(base + "/internal/v1/tenants/" + tenantId + "/patients/" + patientRef, json.writeValueAsString(fields), idempotencyKey);
    }

    /** ACC-043: the patient the desk asked to finish in chat on this phone, or null (404). Reference and first name only. */
    public record Pending(String patientRef, String firstName) {
    }

    public Pending pendingCompletion(UUID tenantId, String phoneHash) {
        try {
            JsonNode n = json.readTree(http.get(base + "/internal/v1/tenants/" + tenantId + "/patients/pending-completion/" + phoneHash));
            return new Pending(n.path("patientRef").asString(""), n.path("firstName").asString(""));
        } catch (Http.UpstreamStatusException e) {
            if (e.status == 404) {
                return null;
            }
            throw e;
        }
    }

    /** ACC-033: prefix of a walk-in's "appointment id": the rest is the chosen doctor's id. */
    static final String WALKIN = "walkin:";

    /** ACC-033: a household member with an appointment today. */
    public record Candidate(String patientRef, String firstName, String appointmentId, boolean checkedIn) {
    }

    /** ACC-033: the facility code, the geofence policy and who can check in. */
    public record CheckInContext(String facilityCode, boolean geofenceRequired, boolean walkinAllowed, java.util.List<Candidate> candidates) {
    }

    public CheckInContext checkInContext(UUID tenantId, String phoneHash) {
        JsonNode n = json.readTree(http.get(base + "/internal/v1/tenants/" + tenantId + "/check-ins/context?phoneHash=" + phoneHash));
        java.util.List<Candidate> out = new java.util.ArrayList<>();
        for (JsonNode c : n.path("candidates")) {
            out.add(new Candidate(c.path("patientRef").asString(""), c.path("firstName").asString(""), c.path("appointmentId").asString(""), c.path("checkedIn").asBoolean(false)));
        }
        return new CheckInContext(n.path("facilityCode").asString(""), n.path("geofenceRequired").asBoolean(false), n.path("walkinAllowed").asBoolean(false), out);
    }

    /** ACC-033: what Core decided. status: CHECKED_IN, ALREADY (token = the existing one), OUTSIDE (the desk was told), NOT_TODAY (the desk was told), NEEDS_LOCATION. */
    public record CheckInResult(String status, Integer token, Integer position) {
    }

    /** location = {lat, lng, accuracyM} or null; it goes to Core for one distance check and is not kept here. */
    public CheckInResult checkIn(UUID tenantId, String patientRef, String appointmentId, String channel, double[] location, String idempotencyKey) {
        return checkIn(tenantId, patientRef, appointmentId, channel, location, idempotencyKey, null);
    }

    /** IDC-011: actedByRef = the caregiver who tapped, when it is not the patient; Core checks the proxy and stamps who acted. */
    public CheckInResult checkIn(UUID tenantId, String patientRef, String appointmentId, String channel, double[] location, String idempotencyKey,
                                 String actedByRef) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("patientRef", patientRef);
        if (actedByRef != null) {
            m.put("actedByRef", actedByRef);
        }
        if (appointmentId.startsWith(WALKIN)) { // ACC-033: a walk-in names the doctor instead of an appointment
            m.put("walkIn", java.util.Map.of("doctorId", appointmentId.substring(WALKIN.length())));
        } else {
            m.put("appointmentId", appointmentId);
        }
        m.put("channel", channel);
        if (location != null) {
            m.put("location", java.util.Map.of("lat", location[0], "lng", location[1], "accuracyM", location[2]));
        }
        try {
            JsonNode n = json.readTree(http.post(base + "/internal/v1/tenants/" + tenantId + "/check-ins", json.writeValueAsString(m), idempotencyKey));
            return new CheckInResult("CHECKED_IN", n.path("token").asInt(0), n.has("position") && !n.path("position").isNull() ? n.path("position").asInt() : null);
        } catch (Http.UpstreamStatusException e) {
            String code = e.status == 409 || e.status == 422 ? json.readTree(e.body).path("code").asString("") : "";
            return switch (code) {
                case "ALREADY_CHECKED_IN" -> new CheckInResult("ALREADY", json.readTree(e.body).path("token").asInt(0), null);
                case "OUTSIDE_GEOFENCE" -> new CheckInResult("OUTSIDE", null, null);
                case "APPOINTMENT_NOT_TODAY", "WALKIN_NOT_ALLOWED" -> new CheckInResult("NOT_TODAY", null, null);
                case "LOCATION_REQUIRED" -> new CheckInResult("NEEDS_LOCATION", null, null);
                default -> throw e; // an outage or an unexpected refusal: the step fails and the event is retried
            };
        }
    }

    // ---- ACC-040 / ACC-042 ------------------------------------------------------------------------------------------

    /** tenantId: the clinic whose staff row this is, when Core says so (null when it does not). COM-016: a row of another clinic is never shown. */
    public record Doctor(UUID id, String name, UUID tenantId) {
        public Doctor(UUID id, String name) {
            this(id, name, null);
        }
    }

    public record Profile(String clinicName, String timeZone, java.util.List<Doctor> doctors) {
    }

    /** Clinic name, clinic time zone and the bookable doctors (staff data). */
    public Profile profile(UUID tenantId) {
        JsonNode n = json.readTree(http.get(base + "/internal/v1/tenants/" + tenantId + "/booking-profile"));
        java.util.List<Doctor> docs = new java.util.ArrayList<>();
        for (JsonNode d : n.path("doctors")) {
            docs.add(new Doctor(UUID.fromString(d.path("doctorId").asString("")), d.path("name").asString(""),
                    d.hasNonNull("tenantId") ? UUID.fromString(d.path("tenantId").asString("")) : null));
        }
        return new Profile(n.path("clinicName").asString(""), n.path("timeZone").asString("UTC"), docs);
    }

    /** relation: guardian | dependent | self. years is the age in whole years. */
    public record Member(String patientRef, String firstName, int years, String relation) {
    }

    /** The household of a WhatsApp-verified phone; empty when Core knows nobody on it (404). Read on every booking start, never cached. */
    public java.util.List<Member> household(UUID tenantId, String phoneHash) {
        String body;
        try {
            body = http.get(base + "/internal/v1/tenants/" + tenantId + "/households/" + phoneHash);
        } catch (Http.UpstreamStatusException e) {
            if (e.status == 404) {
                return java.util.List.of();
            }
            throw e;
        }
        java.util.List<Member> out = new java.util.ArrayList<>();
        for (JsonNode m : json.readTree(body).path("members")) {
            out.add(new Member(m.path("patientRef").asString(""), m.path("firstName").asString(""), m.path("years").asInt(0), m.path("relation").asString("self")));
        }
        return out;
    }

    /** COM-044: a bookable session of a member's treatment package (ids and counts only); doctorIds empty = any doctor. */
    public record PackageSession(UUID instanceId, int nextSession, int totalSessions, java.util.List<UUID> doctorIds) {
    }

    /** COM-044: the member's bookable package sessions, from the same household read. Empty when Core lists none (or knows nobody). */
    public java.util.List<PackageSession> packageSessions(UUID tenantId, String phoneHash, String patientRef) {
        String body;
        try {
            body = http.get(base + "/internal/v1/tenants/" + tenantId + "/households/" + phoneHash);
        } catch (Http.UpstreamStatusException e) {
            if (e.status == 404) {
                return java.util.List.of();
            }
            throw e;
        }
        java.util.List<PackageSession> out = new java.util.ArrayList<>();
        for (JsonNode s : json.readTree(body).path("packageSessions")) {
            if (!patientRef.equals(s.path("patientRef").asString(""))) {
                continue;
            }
            java.util.List<UUID> docs = new java.util.ArrayList<>();
            s.path("eligibleDoctorIds").forEach(d -> docs.add(UUID.fromString(d.asString())));
            out.add(new PackageSession(UUID.fromString(s.path("instanceId").asString()), s.path("nextSession").asInt(), s.path("totalSessions").asInt(), docs));
        }
        return out;
    }

    /** One of: the booking, or a refusal Core explains with a code. FIN-021: {@code deposit} is null unless Core asks for one. */
    public record Booking(String status, java.time.Instant slaDueAt, Deposit deposit, Integer token, String expectedRange) {
        public Booking(String status, java.time.Instant slaDueAt, Deposit deposit) {
            this(status, slaDueAt, deposit, null, null);
        }
    }

    /** FIN-021: the clinic's deposit payment link for a confirmed booking (the gateway's page, the amount; no patient data). */
    public record Deposit(String url, long amountMinor, String currency) {
        /** Major units and the currency code, e.g. "500.00 INR". */
        public String amount() {
            int digits;
            try {
                digits = Math.max(0, java.util.Currency.getInstance(currency).getDefaultFractionDigits());
            } catch (IllegalArgumentException e) {
                digits = 2;
            }
            return java.math.BigDecimal.valueOf(amountMinor, digits).toPlainString() + " " + currency;
        }
    }

    /** ACC-046: one booked sibling group (status CONFIRMED or REQUESTED for all members). */
    public record GroupBooking(String status, java.util.UUID bookingGroupId) {
    }

    /** ACC-046: Core refused the whole group because a slot was taken; nextAdjacent is the next free back-to-back run (empty when none within the horizon). */
    public static final class GroupSlotTaken extends RuntimeException {
        private final java.util.List<java.time.Instant> nextAdjacent;

        GroupSlotTaken(java.util.List<java.time.Instant> nextAdjacent) {
            super("group slot taken", null, false, false);
            this.nextAdjacent = nextAdjacent;
        }

        public java.util.List<java.time.Instant> nextAdjacent() {
            return nextAdjacent;
        }
    }

    /** ACC-046: book the selected children back-to-back, all or none. members: patientRef -> slot start, in slot order. Same Idempotency-Key = same answer. */
    public GroupBooking bookGroup(UUID tenantId, String idempotencyKey, UUID doctorId, java.util.Map<String, java.time.Instant> members, String actedByRef) {
        java.util.List<java.util.Map<String, String>> list = new java.util.ArrayList<>();
        members.forEach((ref, slot) -> list.add(java.util.Map.of("patientRef", ref, "slotStart", slot.toString())));
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("members", list);
        m.put("doctorId", doctorId.toString());
        m.put("channel", "whatsapp");
        if (actedByRef != null) {
            m.put("actedByRef", actedByRef);
        }
        try {
            JsonNode n = json.readTree(http.post(base + "/internal/v1/tenants/" + tenantId + "/booking-requests/group", json.writeValueAsString(m), idempotencyKey));
            return new GroupBooking(n.path("status").asString(""), java.util.UUID.fromString(n.path("bookingGroupId").asString()));
        } catch (Http.UpstreamStatusException e) {
            if (e.status == 409 && e.body.contains("SLOT_TAKEN")) {
                java.util.List<java.time.Instant> next = new java.util.ArrayList<>();
                try {
                    json.readTree(e.body).path("nextAdjacent").forEach(x -> next.add(java.time.Instant.parse(x.asString())));
                } catch (RuntimeException ignored) {
                    // the body is Core's problem document; a malformed one just means no suggestion
                }
                throw new GroupSlotTaken(next);
            }
            throw e;
        }
    }

    /** CLN-058: a doctor who offers prepaid video consultations, with the fee in minor units and the visit length. */
    public record TeleDoctor(UUID id, long feeMinor, String currency, int slotMinutes) {
        /** Major units and the currency code, e.g. "400.00 INR". */
        public String fee() {
            return new Deposit("", feeMinor, currency).amount();
        }
    }

    /** CLN-058: empty when the clinic does not offer video (plan, owner switch, no doctor): the bot then shows no video option. A Core outage also reads as empty. */
    public java.util.List<TeleDoctor> teleconsultDoctors(UUID tenantId) {
        java.util.List<TeleDoctor> out = new java.util.ArrayList<>();
        try {
            for (JsonNode d : json.readTree(http.get(base + "/internal/v1/tenants/" + tenantId + "/teleconsult/doctors")).path("items")) {
                out.add(new TeleDoctor(UUID.fromString(d.path("doctorId").asString("")), d.path("feeMinor").asLong(0), d.path("currency").asString(""), d.path("slotMinutes").asInt(0)));
            }
        } catch (RuntimeException e) {
            return java.util.List.of();
        }
        return out;
    }

    /** CLN-058: the 15-minute hold of a video slot and the fee link; the visit is booked only when the link is paid. */
    public record TeleBooking(UUID appointmentId, java.time.Instant holdExpiresAt, Deposit pay) {
    }

    /** Same Idempotency-Key = same answer. @throws SlotTaken on 409 SLOT_TAKEN; 409 TELECONSULT_NOT_OFFERED / GATEWAY_NOT_CONNECTED and any other refusal are an {@link Http.UpstreamStatusException}. */
    public TeleBooking bookTeleconsult(UUID tenantId, String idempotencyKey, String patientRef, UUID doctorId, java.time.Instant slot, String actedByRef) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("patientRef", patientRef);
        m.put("doctorId", doctorId.toString());
        m.put("startTime", slot.toString());
        if (actedByRef != null) {
            m.put("actedByRef", actedByRef);
        }
        try {
            JsonNode n = json.readTree(http.post(base + "/internal/v1/tenants/" + tenantId + "/teleconsult/appointments", json.writeValueAsString(m), idempotencyKey));
            String url = n.path("paymentUrl").asString("");
            if (!url.startsWith("https://")) {
                throw new IllegalStateException("no payment link"); // Core always sends one; anything else is not a result we can show
            }
            return new TeleBooking(UUID.fromString(n.path("appointmentId").asString()), java.time.Instant.parse(n.path("holdExpiresAt").asString()),
                    new Deposit(url, n.path("amountMinor").asLong(0), n.path("currency").asString("")));
        } catch (Http.UpstreamStatusException e) {
            if (e.status == 409 && e.body.contains("SLOT_TAKEN")) {
                throw new SlotTaken();
            }
            throw e;
        }
    }

    public static final class SlotTaken extends RuntimeException {
        SlotTaken() {
            super("slot taken", null, false, false);
        }
    }

    /** ACC-009 route. Same Idempotency-Key = same answer, so a retry after a timeout cannot book twice.
     * @throws SlotTaken on 409 SLOT_TAKEN / SESSION_FULL; any other failure (outage, timeout, in-progress 409) is an IllegalStateException. */
    public Booking book(UUID tenantId, String idempotencyKey, String patientRef, UUID doctorId, java.time.Instant slot, java.util.List<String> triageFlags) {
        return book(tenantId, idempotencyKey, patientRef, doctorId, slot, triageFlags, null);
    }

    /** COM-044: {@code packageInstanceId} books the next session of that package (Core checks it is the patient's and the doctor is eligible). */
    public Booking book(UUID tenantId, String idempotencyKey, String patientRef, UUID doctorId, java.time.Instant slot, java.util.List<String> triageFlags,
                        UUID packageInstanceId) {
        return book(tenantId, idempotencyKey, patientRef, doctorId, slot, triageFlags, packageInstanceId, "whatsapp");
    }

    /** ACC-047: the same route for the branded page ("web") and the embedded widget ("widget"); the ACC-009 policy decides confirmed or requested. */
    public Booking book(UUID tenantId, String idempotencyKey, String patientRef, UUID doctorId, java.time.Instant slot, String channel) {
        return book(tenantId, idempotencyKey, patientRef, doctorId, slot, java.util.List.of(), null, channel);
    }

    /** IDC-011: booking for a household member; actedByRef (nullable) is the caregiver who is acting, checked and stamped by Core. */
    public Booking bookFor(UUID tenantId, String idempotencyKey, String patientRef, UUID doctorId, java.time.Instant slot, java.util.List<String> triageFlags,
                           UUID packageInstanceId, String actedByRef) {
        return book(tenantId, idempotencyKey, patientRef, doctorId, slot, triageFlags, packageInstanceId, "whatsapp", actedByRef, null);
    }

    /** ADM-053: as above, with the campaign tag the patient came through (nullable; Core ignores a tag the clinic did not create). */
    public Booking bookFor(UUID tenantId, String idempotencyKey, String patientRef, UUID doctorId, java.time.Instant slot, java.util.List<String> triageFlags,
                           UUID packageInstanceId, String actedByRef, String campaignTag) {
        return book(tenantId, idempotencyKey, patientRef, doctorId, slot, triageFlags, packageInstanceId, "whatsapp", actedByRef, campaignTag);
    }

    private Booking book(UUID tenantId, String idempotencyKey, String patientRef, UUID doctorId, java.time.Instant slot, java.util.List<String> triageFlags,
                         UUID packageInstanceId, String channel) {
        return book(tenantId, idempotencyKey, patientRef, doctorId, slot, triageFlags, packageInstanceId, channel, null, null);
    }

    private Booking book(UUID tenantId, String idempotencyKey, String patientRef, UUID doctorId, java.time.Instant slot, java.util.List<String> triageFlags,
                         UUID packageInstanceId, String channel, String actedByRef, String campaignTag) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        if (campaignTag != null) {
            m.put("campaignTag", campaignTag);
        }
        if (actedByRef != null) {
            m.put("actedByRef", actedByRef);
        }
        if (packageInstanceId != null) {
            m.put("packageInstanceId", packageInstanceId.toString());
        }
        m.put("patientRef", patientRef);
        m.put("doctorId", doctorId.toString());
        m.put("slotStart", slot.toString());
        m.put("channel", channel);
        if (!triageFlags.isEmpty()) {
            m.put("triageFlags", triageFlags);
        }
        try {
            JsonNode n = json.readTree(http.post(base + "/internal/v1/tenants/" + tenantId + "/booking-requests", json.writeValueAsString(m), idempotencyKey));
            String sla = n.path("slaDueAt").asString("");
            JsonNode d = n.path("deposit");
            String url = d.path("url").asString("");
            Deposit deposit = url.startsWith("https://") ? new Deposit(url, d.path("amountMinor").asLong(0), d.path("currency").asString("")) : null;
            String range = n.path("expectedRange").asString("");
            // ACC-040: a token session answers a token number and an expected range, never a fixed time (Core sends both or neither)
            return new Booking(n.path("status").asString(""), sla.isEmpty() ? null : java.time.Instant.parse(sla), deposit,
                    n.path("token").canConvertToInt() && !range.isEmpty() ? n.path("token").asInt() : null, range.isEmpty() ? null : range);
        } catch (Http.UpstreamStatusException e) {
            if (e.status == 409 && (e.body.contains("SLOT_TAKEN") || e.body.contains("SESSION_FULL"))) {
                throw new SlotTaken();
            }
            throw e;
        }
    }

    /** COM-045: a package the clinic sells on WhatsApp; amounts in minor units of {@code currency}, savingMinor = sum of parts minus the price. */
    public record PackageOffer(String packageId, String name, long priceMinor, String currency, long savingMinor) {
        public String price() {
            return new Deposit("", priceMinor, currency).amount();
        }

        public String saving() {
            return new Deposit("", savingMinor, currency).amount();
        }
    }

    public record PackageCatalogue(java.util.List<PackageOffer> offers, boolean lastOrderExpired) {
    }

    /** COM-045: the flagged packages for the member's chat (at most 10), and whether their last payment link expired unpaid. */
    public PackageCatalogue packageCatalogue(UUID tenantId, String patientRef) {
        JsonNode n = json.readTree(http.get(base + "/internal/v1/tenants/" + tenantId + "/whatsapp-packages?patientRef="
                + java.net.URLEncoder.encode(patientRef, java.nio.charset.StandardCharsets.UTF_8)));
        java.util.List<PackageOffer> out = new java.util.ArrayList<>();
        for (JsonNode p : n.path("packages")) {
            out.add(new PackageOffer(p.path("packageId").asString(""), p.path("name").asString(""), p.path("priceMinor").asLong(0), p.path("currency").asString(""),
                    p.path("savingMinor").asLong(0)));
        }
        return new PackageCatalogue(out, n.path("lastOrderExpired").asBoolean(false));
    }

    /** COM-045: CREATED (url set), or the refusal Core named: NOT_SELLABLE_ON_WHATSAPP, PACKAGE_ALREADY_ACTIVE, GATEWAY_NOT_CONNECTED. Nothing is sold by this call. */
    public record PackageOrder(String code, String url) {
    }

    public PackageOrder buyPackage(UUID tenantId, String patientRef, UUID packageId, String idempotencyKey) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("tenantId", tenantId.toString());
        m.put("patientRef", patientRef);
        m.put("packageId", packageId.toString());
        try {
            return new PackageOrder("CREATED", json.readTree(http.post(base + "/internal/v1/package-orders", json.writeValueAsString(m), idempotencyKey))
                    .path("paymentLinkUrl").asString(""));
        } catch (Http.UpstreamStatusException e) {
            String code = e.status == 409 || e.status == 422 ? json.readTree(e.body).path("code").asString("") : "";
            if (code.isEmpty()) {
                throw e;
            }
            return new PackageOrder(code, null);
        }
    }

    /** ACC-047: a clinic's published booking page. tenantId and allowedOrigins stay inside the Edge (the public view omits them). */
    public record Site(UUID tenantId, String clinicName, String timeZone, String logoUrl, java.util.Map<String, String> theme, String introText,
                       java.util.List<String> languages, java.util.List<String> allowedOrigins, java.util.List<Doctor> doctors) {
    }

    /** Null when no published page has that slug (Core answers 404 for unknown, unpublished and not-yours alike). */
    public Site site(String slug) {
        String body;
        try {
            body = http.get(base + "/internal/v1/sites/" + java.net.URLEncoder.encode(slug, java.nio.charset.StandardCharsets.UTF_8));
        } catch (Http.UpstreamStatusException e) {
            if (e.status == 404) {
                return null;
            }
            throw e;
        }
        JsonNode n = json.readTree(body);
        UUID tid = UUID.fromString(n.path("tenantId").asString(""));
        var docs = new java.util.ArrayList<Doctor>();
        for (JsonNode d : n.path("doctors")) {
            docs.add(new Doctor(UUID.fromString(d.path("doctorId").asString("")), d.path("name").asString(""), tid));
        }
        var theme = new java.util.LinkedHashMap<String, String>();
        n.path("theme").properties().forEach(e -> theme.put(e.getKey(), e.getValue().asString("")));
        var langs = new java.util.ArrayList<String>();
        n.path("languages").forEach(l -> langs.add(l.asString("")));
        var origins = new java.util.ArrayList<String>();
        n.path("allowedEmbedOrigins").forEach(o -> origins.add(o.asString("")));
        return new Site(tid, n.path("clinicName").asString(""), n.path("timeZone").asString("UTC"), n.path("logoUrl").asString(""), theme,
                n.path("introText").asString(""), langs, origins, docs);
    }

    public static final class NotAMinor extends RuntimeException {
        NotAMinor() {
            super("not a minor", null, false, false);
        }
    }

    /** ACC-042. A 409 POSSIBLE_DUPLICATE answers with the existing child's ref, which is what the parent wants anyway.
     * @throws NotAMinor on 400 NOT_A_MINOR */
    public String addDependant(UUID tenantId, String phoneHash, String idempotencyKey, String firstName, java.time.LocalDate dob, String sex) {
        try {
            String body = http.post(base + "/internal/v1/tenants/" + tenantId + "/households/" + phoneHash + "/dependants",
                    json.writeValueAsString(java.util.Map.of("firstName", firstName, "dob", dob.toString(), "sex", sex)), idempotencyKey);
            return json.readTree(body).path("patientRef").asString("");
        } catch (Http.UpstreamStatusException e) {
            if (e.status == 400 && e.body.contains("NOT_A_MINOR")) {
                throw new NotAMinor();
            }
            if (e.status == 409 && e.body.contains("POSSIBLE_DUPLICATE")) {
                return json.readTree(e.body).path("patientRef").asString("");
            }
            throw e;
        }
    }

    /** The clinic days (ascending) on which this doctor has at least one free slot, within [from, to]. Token sessions are not counted: they cannot be booked by time. */
    public java.util.List<LocalDate> freeDays(UUID tenantId, UUID doctorId, LocalDate from, LocalDate to) {
        String body = http.get(base + "/internal/v1/tenants/" + tenantId + "/availability?doctorId=" + doctorId + "&from=" + from + "&to=" + to);
        java.util.TreeSet<LocalDate> days = new java.util.TreeSet<>();
        for (JsonNode d : json.readTree(body).path("doctors")) {
            if (doctorId.toString().equals(d.path("doctorId").asString(""))) {
                for (JsonNode s : d.path("sessions")) {
                    if (s.path("slots").size() > 0 && s.hasNonNull("date")) {
                        days.add(LocalDate.parse(s.path("date").asString("")));
                    }
                }
            }
        }
        return new java.util.ArrayList<>(days);
    }

    /** ACC-041/044: the patientRefs behind a verified phone (empty when Core has no household for it). */
    public java.util.List<String> householdRefs(UUID tenantId, String phoneHash) {
        return household(tenantId, phoneHash).stream().map(Member::patientRef).toList();
    }

    public record Detail(UUID doctorId, java.time.Instant startTime, String status, String zone, long windowHours) {
    }

    /** The patient's own appointment, or null when it is not theirs / not there. */
    public Detail detail(UUID tenantId, UUID appointmentId, String patientRef) {
        try {
            JsonNode n = json.readTree(http.get(base + "/internal/v1/tenants/" + tenantId + "/appointments/" + appointmentId
                    + "?patientRef=" + java.net.URLEncoder.encode(patientRef, java.nio.charset.StandardCharsets.UTF_8)));
            return new Detail(UUID.fromString(n.path("doctorId").asString("")), java.time.Instant.parse(n.path("startTime").asString("")),
                    n.path("status").asString(""), n.path("zone").asString("UTC"), n.path("windowHours").asLong(0));
        } catch (Http.UpstreamStatusException e) {
            if (e.status == 403 || e.status == 404) {
                return null;
            }
            throw e;
        }
    }

    public enum EstimateStatus { APPROVED, EXPIRED, ALREADY_APPROVED, NOT_FOUND, NOT_OPEN, UNKNOWN_ITEM }

    /** FIN-030: approved is the number of items approved; the key makes a re-delivered WhatsApp message a replay at Core. */
    public record EstimateResult(EstimateStatus status, int approved) {
    }

    /** FIN-030: the patient approves items (positions) of an estimate; empty positions = all. The phone hash proves who is asking. */
    public EstimateResult approveEstimate(UUID tenantId, String phoneHash, String number, java.util.List<Integer> positions, String idempotencyKey) {
        try {
            JsonNode n = json.readTree(http.post(base + "/internal/v1/tenants/" + tenantId + "/estimates/" + number + "/approve",
                    json.writeValueAsString(java.util.Map.of("phoneHash", phoneHash, "positions", positions)), idempotencyKey));
            return new EstimateResult(EstimateStatus.APPROVED, n.path("bookingRequestIds").size());
        } catch (Http.UpstreamStatusException e) {
            return switch (e.status) {
                case 404 -> new EstimateResult(EstimateStatus.NOT_FOUND, 0);
                case 410 -> new EstimateResult(EstimateStatus.EXPIRED, 0);
                case 409 -> new EstimateResult(e.body.contains("ALREADY_APPROVED") ? EstimateStatus.ALREADY_APPROVED : EstimateStatus.NOT_OPEN, 0);
                case 422 -> new EstimateResult(EstimateStatus.UNKNOWN_ITEM, 0);
                default -> throw e;
            };
        }
    }

    /** COM-059: the patient's referral code; link is null when the clinic has no WhatsApp number on file. */
    public record ReferralCode(String code, String link) {
    }

    /** The patient's code, created on first ask; null when the clinic runs no referral programme (403) or Core does not know the patient (404). */
    public ReferralCode referralCode(UUID tenantId, String patientRef) {
        try {
            JsonNode n = json.readTree(http.get(base + "/internal/v1/patients/" + java.net.URLEncoder.encode(patientRef, java.nio.charset.StandardCharsets.UTF_8)
                    + "/referral-code?tenantId=" + tenantId));
            String link = n.path("link").asString("");
            return new ReferralCode(n.path("code").asString(""), link.isEmpty() ? null : link);
        } catch (Http.UpstreamStatusException e) {
            if (e.status == 403 || e.status == 404) {
                return null;
            }
            throw e;
        }
    }

    /**
     * COM-058: opens a complaint at Core for the person behind patientRef and returns the public reference the patient is shown. The words travel in this one
     * call (Core seals them) and are never kept here. Throws Http.UpstreamStatusException: 400/403/404/422 are refusals, anything else an outage.
     */
    public String createComplaint(UUID tenantId, String patientRef, String category, String description, String idempotencyKey) {
        java.util.Map<String, String> body = new java.util.LinkedHashMap<>();
        body.put("patientRef", patientRef);
        body.put("category", category);
        if (description != null) {
            body.put("description", description);
        }
        return json.readTree(http.post(base + "/internal/v1/tenants/" + tenantId + "/complaints", json.writeValueAsString(body), idempotencyKey)).path("complaintRef").asString("");
    }

    /** COM-059: a new patient arrived with a friend's code. Core's refusals (unknown code, self-referral, staff, programme off) are not the patient's business: they are swallowed. */
    public void recordReferral(UUID tenantId, String code, String newPatientRef, String idempotencyKey) {
        try {
            http.post(base + "/internal/v1/referrals/attributions", json.writeValueAsString(java.util.Map.of("tenantId", tenantId.toString(), "code", code, "newPatientRef", newPatientRef)),
                    idempotencyKey);
        } catch (Http.UpstreamStatusException e) {
            if (e.status != 403 && e.status != 404 && e.status != 422) {
                throw e;
            }
        }
    }

    /** ACC-007: one entry of the clinic's coded reason list, labelled in the asked language (English when it has none). */
    public record ReasonCode(String code, String label, boolean requiresNote) {
    }

    public java.util.List<ReasonCode> reasonCodes(UUID tenantId, String kind, String locale) {
        java.util.List<ReasonCode> out = new java.util.ArrayList<>();
        String q = "?kind=" + kind + (locale == null || !locale.matches("[a-zA-Z-]{2,8}") ? "" : "&locale=" + locale);
        for (JsonNode n : json.readTree(http.get(base + "/internal/v1/tenants/" + tenantId + "/reason-codes" + q)).path("items")) {
            out.add(new ReasonCode(n.path("code").asString(""), n.path("label").asString(""), n.path("requiresNote").asBoolean(false)));
        }
        return out;
    }

    public enum ActStatus { OK, NOT_OWNER, INSIDE_WINDOW, GONE, CONFLICT }

    public record ActResult(ActStatus outcome, long windowHours, UUID appointmentId) {
    }

    /** action: confirm | reschedule | cancel | call-me. The key makes a re-run of the same step a replay at Core. */
    public ActResult act(UUID tenantId, UUID appointmentId, String action, String patientRef, java.util.Map<String, String> extra, String idempotencySeed) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>(extra);
        m.put("patientRef", patientRef);
        try {
            JsonNode n = json.readTree(http.post(base + "/internal/v1/tenants/" + tenantId + "/appointments/" + appointmentId + "/" + action,
                    json.writeValueAsString(m), UUID.nameUUIDFromBytes((idempotencySeed + ":" + action).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString()));
            String id = n.path("appointmentId").asString("");
            return new ActResult(ActStatus.OK, 0, id.isEmpty() ? appointmentId : UUID.fromString(id));
        } catch (Http.UpstreamStatusException e) {
            return switch (e.status) {
                case 403 -> new ActResult(ActStatus.NOT_OWNER, 0, appointmentId);
                case 404 -> new ActResult(ActStatus.GONE, 0, appointmentId);
                case 409 -> new ActResult(ActStatus.CONFLICT, 0, appointmentId);
                case 422 -> new ActResult(ActStatus.INSIDE_WINDOW, json.readTree(e.body).path("windowHours").asLong(0), appointmentId);
                default -> throw e;
            };
        }
    }

    public enum WaitlistStatus { OK, DUPLICATE, EXPIRED, TAKEN, REFUSED }

    /** ACC-027: waitlistRef is Core's entry id (join) or the appointment id (accept); position is the place in the queue (join only). */
    public record WaitlistResult(WaitlistStatus outcome, String waitlistRef, int position, String appointmentId) {
    }

    /** ACC-027 join: doctorId and date from the booking conversation; the key makes a re-tap a replay at Core. 409 ALREADY_ON_WAITLIST is DUPLICATE. */
    public WaitlistResult joinWaitlist(UUID tenantId, String idempotencyKey, String patientRef, UUID doctorId, java.time.LocalDate date) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("patientRef", patientRef);
        m.put("doctorId", doctorId.toString());
        m.put("date", date.toString());
        try {
            JsonNode n = json.readTree(http.post(base + "/internal/v1/tenants/" + tenantId + "/waitlist", json.writeValueAsString(m), idempotencyKey));
            return new WaitlistResult(WaitlistStatus.OK, n.path("waitlistEntryId").asString(""), n.path("position").asInt(0), null);
        } catch (Http.UpstreamStatusException e) {
            if (e.status == 409) {
                return new WaitlistResult(WaitlistStatus.DUPLICATE, null, 0, null);
            }
            if (e.status == 400 || e.status == 404 || e.status == 422) {
                return new WaitlistResult(WaitlistStatus.REFUSED, null, 0, null);
            }
            throw e;
        }
    }

    /** ACC-006: outcome OK, TAKEN (next = the nearest other free time Core names, may be null), GONE (expired or already closed) or REFUSED. */
    public record ChangeAccept(String outcome, java.time.Instant next) {
    }

    /** ACC-006: the patient tapped one offered time. Same Idempotency-Key = same answer; 409 SLOT_TAKEN carries nextAlternative. */
    public ChangeAccept acceptChangeOffer(UUID tenantId, String idempotencyKey, String offerRef, java.time.Instant slotStart) {
        try {
            http.post(base + "/internal/v1/tenants/" + tenantId + "/change-offers/" + offerRef + "/accept",
                    json.writeValueAsString(java.util.Map.of("slotStart", slotStart.toString())), idempotencyKey);
            return new ChangeAccept("OK", null);
        } catch (Http.UpstreamStatusException e) {
            if (e.status == 409 && e.body.contains("SLOT_TAKEN")) {
                String n = json.readTree(e.body).path("nextAlternative").asString("");
                return new ChangeAccept("TAKEN", n.isEmpty() ? null : java.time.Instant.parse(n));
            }
            return switch (e.status) {
                case 410, 404 -> new ChangeAccept("GONE", null);
                case 400, 403 -> new ChangeAccept("REFUSED", null);
                default -> throw e;
            };
        }
    }

    /** ACC-027 accept: 410 OFFER_EXPIRED is EXPIRED, 409 OFFER_TAKEN is TAKEN (the patient stays on the waitlist). */
    public WaitlistResult acceptWaitlistOffer(UUID tenantId, String idempotencyKey, String waitlistRef, String patientRef, java.time.Instant slotStart) {
        try {
            JsonNode n = json.readTree(http.post(base + "/internal/v1/tenants/" + tenantId + "/waitlist/offers/" + waitlistRef + "/accept",
                    json.writeValueAsString(java.util.Map.of("patientRef", patientRef, "slotStart", slotStart.toString())), idempotencyKey));
            return new WaitlistResult(WaitlistStatus.OK, waitlistRef, 0, n.path("appointmentId").asString(""));
        } catch (Http.UpstreamStatusException e) {
            return switch (e.status) {
                case 410 -> new WaitlistResult(WaitlistStatus.EXPIRED, waitlistRef, 0, null);
                case 409 -> new WaitlistResult(WaitlistStatus.TAKEN, waitlistRef, 0, null);
                case 400, 403, 404 -> new WaitlistResult(WaitlistStatus.REFUSED, waitlistRef, 0, null);
                default -> throw e;
            };
        }
    }

    /** ACC-027 decline ("no thanks"): the entry goes back to waiting at Core; the same slot is not offered to it again. */
    public void declineWaitlistOffer(UUID tenantId, String idempotencyKey, String waitlistRef, String patientRef, java.time.Instant slotStart) {
        try {
            http.post(base + "/internal/v1/tenants/" + tenantId + "/waitlist/offers/" + waitlistRef + "/decline",
                    json.writeValueAsString(java.util.Map.of("patientRef", patientRef, "slotStart", slotStart.toString())), idempotencyKey);
        } catch (Http.UpstreamStatusException e) {
            if (e.status != 404 && e.status != 409 && e.status != 410) {
                throw e;
            }
        }
    }

    /** One open visit of a household member today; p50 is null when the display mode hides time. */
    public record VisitStatus(UUID appointmentId, String patientRef, String status, String mode, String text, java.time.Instant p50, Integer position) {
    }

    public java.util.List<VisitStatus> status(UUID tenantId, String phoneHash) {
        java.util.List<VisitStatus> out = new java.util.ArrayList<>();
        for (JsonNode n : json.readTree(http.get(base + "/internal/v1/tenants/" + tenantId + "/status/" + phoneHash)).path("items")) {
            out.add(new VisitStatus(UUID.fromString(n.path("appointmentId").asString("")), n.path("patientRef").asString(""), n.path("status").asString(""),
                    n.path("mode").asString("hidden"), n.hasNonNull("text") ? n.path("text").asString("") : null,
                    n.hasNonNull("p50") ? java.time.Instant.parse(n.path("p50").asString("")) : null,
                    n.hasNonNull("position") ? n.path("position").asInt() : null));
        }
        return out;
    }

    /** ACC-048: one booking of the household (self or dependant). */
    public record MyAppointment(UUID appointmentId, String patientRef, String firstName, UUID doctorId, java.time.Instant startTime, String status) {
    }

    public java.util.List<MyAppointment> myAppointments(UUID tenantId, String phoneHash, String scope) {
        java.util.List<MyAppointment> out = new java.util.ArrayList<>();
        for (JsonNode n : json.readTree(http.get(base + "/internal/v1/tenants/" + tenantId + "/my-appointments/" + phoneHash + "?scope=" + scope)).path("items")) {
            out.add(new MyAppointment(UUID.fromString(n.path("appointmentId").asString("")), n.path("patientRef").asString(""), n.path("firstName").asString(""),
                    UUID.fromString(n.path("doctorId").asString("")), java.time.Instant.parse(n.path("startTime").asString("")), n.path("status").asString("")));
        }
        return out;
    }

    /** IDC-010: Core's answer to "add this family member". */
    public record AddedMember(String memberRef, String proxyStatus) {
    }

    /** IDC-010: creates the member (and the guardian consent for a minor). Idempotent at Core on the caregiver, name and date of birth.
     * Throws Http.UpstreamStatusException: 409 notice-version-stale, 422 guardian-required, anything else is an outage. */
    public AddedMember addMember(UUID tenantId, String caregiverRef, java.util.Map<String, Object> body) {
        JsonNode n = json.readTree(http.post(base + "/internal/v1/tenants/" + tenantId + "/patients/" + caregiverRef + "/members", json.writeValueAsString(body)));
        return new AddedMember(n.path("memberRef").asString(""), n.path("proxyStatus").asString(""));
    }

    /** IDC-013: a person who may act for the patient (the patient's own view). */
    public record Proxy(String id, String caregiverFirstName, String relation, String scope, String status) {
    }

    /** IDC-013: who may act for this patient. */
    public java.util.List<Proxy> proxies(UUID tenantId, String subjectRef) {
        JsonNode n = json.readTree(http.get(base + "/internal/v1/tenants/" + tenantId + "/family/proxies?subjectRef="
                + java.net.URLEncoder.encode(subjectRef, java.nio.charset.StandardCharsets.UTF_8)));
        java.util.List<Proxy> out = new java.util.ArrayList<>();
        for (JsonNode p : n.path("proxies")) {
            out.add(new Proxy(p.path("id").asString(""), p.path("caregiverFirstName").asString(""), p.path("relation").asString(""),
                    p.path("scope").asString(""), p.path("status").asString("")));
        }
        return out;
    }

    /** IDC-013: the patient removes a caregiver's access; Core answers 404 when it is not theirs. Same key = same answer. */
    public void revokeProxy(UUID tenantId, String subjectRef, String proxyId, String idempotencyKey) {
        http.patch(base + "/internal/v1/tenants/" + tenantId + "/family/proxies/" + proxyId,
                json.writeValueAsString(java.util.Map.of("subjectRef", subjectRef, "revoke", true)), idempotencyKey);
    }

    /** COM-041: Core's view of the phone (verified | needs_reverify | locked); the desk recording a number change sets it there. */
    public String reverification(UUID tenantId, String phoneHash) {
        return json.readTree(http.get(base + "/internal/v1/tenants/" + tenantId + "/households/" + phoneHash + "/reverification"))
                .path("state").asString("verified");
    }

    /** COM-041: tells Core a step (flagged, failed, locked, verified): Core audits it, alerts the desk on locked and holds secure links meanwhile. */
    public void reportReverification(UUID tenantId, String phoneHash, java.util.Map<String, Object> step) {
        http.post(base + "/internal/v1/tenants/" + tenantId + "/households/" + phoneHash + "/reverification", json.writeValueAsString(step));
    }

    /** COM-041: does the date of birth match a patient registered on this phone? Core answers a yes/no only and audits the check. */
    public boolean secondFactorMatches(UUID tenantId, String phoneHash, LocalDate dob) {
        return json.readTree(http.post(base + "/internal/v1/tenants/" + tenantId + "/households/" + phoneHash + "/reverification/check",
                json.writeValueAsString(java.util.Map.of("dob", dob.toString())))).path("match").asBoolean(false);
    }

    /** COM-025: the patient chose a message language in the Settings menu; Core sets it for everyone on the verified phone. Throws
     * Http.UpstreamStatusException 404 when the phone has no patient record. Idempotent at Core (the same language changes nothing). */
    public void saveLanguage(UUID tenantId, String phoneHash, String language, String idempotencyKey) {
        http.patch(base + "/internal/v1/tenants/" + tenantId + "/households/" + phoneHash + "/notification-preferences",
                json.writeValueAsString(java.util.Map.of("language", language)), idempotencyKey);
    }

    /** ACC-049: the clinic's public aggregator profile (listed=false when it is not opted in). Class F fields only. */
    public record AggDoctor(UUID id, String name, String specialty, java.util.List<String> languages, Integer waitMinutes) {
    }

    public record AggProfile(boolean listed, String clinicName, String timeZone, Double lat, Double lng, java.util.List<AggDoctor> doctors, String bookingSlug) {
    }

    public AggProfile aggregatorProfile(UUID tenantId) {
        JsonNode n = json.readTree(http.get(base + "/internal/v1/tenants/" + tenantId + "/aggregator-profile"));
        java.util.List<AggDoctor> docs = new java.util.ArrayList<>();
        for (JsonNode d : n.path("doctors")) {
            java.util.List<String> langs = new java.util.ArrayList<>();
            d.path("languages").forEach(l -> langs.add(l.asString("")));
            docs.add(new AggDoctor(UUID.fromString(d.path("doctorId").asString("")), d.path("name").asString(""), d.path("specialty").asString(null), langs,
                    d.hasNonNull("waitMinutes") ? d.path("waitMinutes").asInt() : null));
        }
        return new AggProfile(n.path("listed").asBoolean(false), n.path("clinicName").asString(""), n.path("timeZone").asString("UTC"),
                n.hasNonNull("latitude") ? n.path("latitude").asDouble() : null, n.hasNonNull("longitude") ? n.path("longitude").asDouble() : null, docs, n.path("bookingSlug").asString(null));
    }

    /** COM-047: whether the Flow token still opens the pre-visit form (unknown, used and expired tokens are all false). */
    public boolean intakeOpen(UUID tenantId, String token) {
        java.util.Map<String, Object> m = java.util.Map.of("tenantId", tenantId.toString(), "token", token);
        return json.readTree(http.post(base + "/internal/v1/intake-offers/check", json.writeValueAsString(m))).path("valid").asBoolean(false);
    }

    /** COM-047: Core stores the answers as patient-reported. False = the token no longer opens a form (409 INTAKE_LINK_INVALID); any other failure is thrown. */
    public boolean submitIntake(UUID tenantId, String token, java.util.Map<String, Object> answers, java.util.List<String> mediaRefs) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("tenantId", tenantId.toString());
        m.put("token", token);
        m.put("answers", answers);
        m.put("mediaRefs", mediaRefs);
        try {
            http.post(base + "/internal/v1/intake-submissions", json.writeValueAsString(m));
            return true;
        } catch (Http.UpstreamStatusException e) {
            if (e.status == 409 && e.body.contains("INTAKE_LINK_INVALID")) {
                return false;
            }
            throw e;
        }
    }
}
