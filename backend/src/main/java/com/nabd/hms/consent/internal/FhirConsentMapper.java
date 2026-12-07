package com.nabd.hms.consent.internal;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * IDC-040: a consent artefact as a FHIR R4 Consent resource (plain JSON, a pure function: no database, clock or randomness).
 * Lossless: what FHIR has a place for is mapped to it (status, period, actor, categories, purpose, verification) and the rest (the exact
 * Nabd status, body hash, signature, access limits, break-the-glass, stored-copy erase date) travels as extensions under {@link #EXT},
 * so the artefact can be rebuilt from the resource. Code systems: only the HL7 ones for scope/category/participation type; the
 * category and purpose tokens are Nabd's own (urn:nabd:*) until the product owner fixes the vocabulary and its ABDM purpose mapping
 * (open decision). The patient is not named: a Person is never sent to a clinic by id (the pairwise reference belongs to identity.link).
 */
public final class FhirConsentMapper {

    public static final String EXT = "urn:nabd:fhir:consent:";
    static final String SYSTEM_REF = "urn:nabd:consent-public-ref";
    static final String SYSTEM_TENANT = "urn:nabd:facility";
    static final String SYSTEM_CATEGORY = "urn:nabd:consent-category";
    static final String SYSTEM_PURPOSE = "urn:nabd:consent-purpose";
    static final String SCOPE = "http://terminology.hl7.org/CodeSystem/consentscope";
    static final String LOINC = "http://loinc.org";
    static final String PARTICIPATION = "http://terminology.hl7.org/CodeSystem/v3-ParticipationType";

    private FhirConsentMapper() {
    }

    /** FHIR R4 Consent.status (draft | proposed | active | rejected | inactive | entered-in-error) for a Nabd status. */
    public static String fhirStatus(String status) {
        return switch (status) {
            case "REQUESTED", "PATIENT_APPROVED", "DOCTOR_APPROVED" -> "proposed";
            case "ACTIVE" -> "active";
            case "DENIED" -> "rejected";
            case "EXPIRED", "REVOKED", "CANCELLED" -> "inactive";
            default -> throw new IllegalArgumentException("unknown consent status " + status);
        };
    }

    public static Map<String, Object> toFhir(ConsentStore.Row r, List<ConsentStore.ApprovalRow> approvals) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("resourceType", "Consent");
        c.put("id", r.id().toString());
        c.put("identifier", List.of(Map.of("system", SYSTEM_REF, "value", r.publicRef())));
        c.put("status", fhirStatus(r.status()));
        c.put("scope", concept(coding(SCOPE, "patient-privacy", null)));
        c.put("category", List.of(concept(coding(LOINC, "59284-0", "Consent Document"))));
        c.put("dateTime", sec(r.createdAt()));
        c.put("organization", List.of(Map.of("identifier", Map.of("system", SYSTEM_TENANT, "value", r.providingTenantId().toString()))));
        c.put("extension", extensions(r)); // the status, hash and the detached JWS (R4 has no element for them) stay with the resource
        List<Object> verification = new ArrayList<>();
        for (ConsentStore.ApprovalRow a : approvals) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("verified", "APPROVED".equals(a.decision()));
            v.put("verificationDate", sec(a.decidedAt()));
            v.put("extension", List.of(ext("capacity", "valueCode", a.capacity()), ext("channel", "valueCode", a.channel()), ext("approvedBodyHash", "valueString", a.approvedBodyHash())));
            verification.add(v);
        }
        if (!verification.isEmpty()) c.put("verification", verification);
        Map<String, Object> provision = new LinkedHashMap<>();
        provision.put("type", "permit");
        Map<String, Object> period = new LinkedHashMap<>();
        period.put("start", sec(r.activatedAt() != null ? r.activatedAt() : r.createdAt()));
        period.put("end", sec(r.validUntil()));
        provision.put("period", period);
        provision.put("actor", List.of(Map.of("role", concept(coding(PARTICIPATION, "IRCP", null)),
                "reference", Map.of("identifier", Map.of("system", SYSTEM_TENANT, "value", r.requestingTenantId().toString())))));
        List<Object> classes = new ArrayList<>();
        for (String cat : r.categories()) classes.add(coding(SYSTEM_CATEGORY, cat, null));
        provision.put("class", classes);
        provision.put("purpose", List.of(coding(SYSTEM_PURPOSE, r.purposeCode(), null)));
        c.put("provision", provision);
        return c;
    }

    private static List<Object> extensions(ConsentStore.Row r) {
        List<Object> e = new ArrayList<>();
        e.add(ext("status", "valueCode", r.status()));
        e.add(ext("bodyHash", "valueString", r.bodyHash()));
        e.add(ext("breakGlass", "valueBoolean", r.breakGlass()));
        e.add(ext("storageMode", "valueCode", r.storageMode()));
        e.add(ext("accessCount", "valueInteger", r.accessCount()));
        if (r.maxAccessCount() != null) e.add(ext("maxAccessCount", "valueInteger", r.maxAccessCount()));
        if (r.reviewDueAt() != null) e.add(ext("reviewDueAt", "valueDateTime", sec(r.reviewDueAt())));
        if (r.dataEraseAt() != null) e.add(ext("dataEraseAt", "valueDateTime", sec(r.dataEraseAt())));
        if (r.signatureJws() != null) {
            e.add(ext("signatureJws", "valueString", r.signatureJws()));
            e.add(ext("signingKid", "valueString", r.signingKid()));
        }
        return e;
    }

    private static Map<String, Object> ext(String name, String valueKey, Object value) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("url", EXT + name);
        m.put(valueKey, value);
        return m;
    }

    private static Map<String, Object> coding(String system, String code, String display) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("system", system);
        m.put("code", code);
        if (display != null) m.put("display", display);
        return m;
    }

    private static Map<String, Object> concept(Map<String, Object> coding) {
        return Map.of("coding", List.of(coding));
    }

    private static String sec(Instant i) {
        return i.truncatedTo(ChronoUnit.SECONDS).toString();
    }
}
