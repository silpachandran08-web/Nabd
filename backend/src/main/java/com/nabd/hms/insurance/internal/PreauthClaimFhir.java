package com.nabd.hms.insurance.internal;

import com.nabd.hms.insurance.api.PreauthGateway.Decision;
import com.nabd.hms.insurance.api.PreauthGateway.Outcome;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * FIN-037: the FHIR R4 Claim (use = preauthorization) the partner receives, and the Communication that answers an insurer query. Pure:
 * takes already-loaded values. shortcut: the NHCX profile's extra mandatory elements (patient demographics, provider and facility
 * identifiers) come with the partner's sandbox contract (DEC-31); until then the patient and provider are opaque references.
 */
final class PreauthClaimFhir {

    record Procedure(String code, String description) {
    }

    private static final String ICD10 = "http://hl7.org/fhir/sid/icd-10";

    private PreauthClaimFhir() {
    }

    /** @param parentRef the partner reference of the original pre-auth for an enhancement, else null */
    static String claim(ObjectMapper json, UUID requestId, UUID patientId, String payerIdentifier, String memberId, List<String> diagnosisCodes,
                        List<Procedure> procedures, BigDecimal total, String currency, List<UUID> documentIds, String reason, String parentRef, Instant created) {
        ObjectNode c = json.createObjectNode();
        c.put("resourceType", "Claim");
        c.put("id", requestId.toString());
        c.put("status", "active");
        coding(c.putObject("type"), "http://terminology.hl7.org/CodeSystem/claim-type", "institutional");
        c.put("use", "preauthorization");
        c.put("created", created.toString());
        c.putObject("patient").put("reference", "Patient/" + patientId);
        c.putObject("insurer").putObject("identifier").put("value", payerIdentifier);
        coding(c.putObject("priority"), "http://terminology.hl7.org/CodeSystem/processpriority", "normal");
        ArrayNode dx = c.putArray("diagnosis");
        for (int i = 0; i < diagnosisCodes.size(); i++) {
            ObjectNode d = dx.addObject();
            d.put("sequence", i + 1);
            coding(d.putObject("diagnosisCodeableConcept"), ICD10, diagnosisCodes.get(i));
        }
        ArrayNode px = c.putArray("procedure");
        for (int i = 0; i < procedures.size(); i++) {
            ObjectNode p = px.addObject();
            p.put("sequence", i + 1);
            ObjectNode concept = p.putObject("procedureCodeableConcept");
            if (procedures.get(i).code() != null) concept.putArray("coding").addObject().put("code", procedures.get(i).code());
            concept.put("text", procedures.get(i).description());
        }
        ObjectNode ins = c.putArray("insurance").addObject();
        ins.put("sequence", 1);
        ins.put("focal", true);
        ins.putObject("coverage").putObject("identifier").put("value", memberId);
        ArrayNode info = c.putArray("supportingInfo");
        int seq = 1;
        for (UUID doc : documentIds) {
            ObjectNode s = info.addObject();
            s.put("sequence", seq++);
            coding(s.putObject("category"), "http://terminology.hl7.org/CodeSystem/claiminformationcategory", "attachment");
            s.putObject("valueReference").put("reference", "DocumentReference/" + doc);
        }
        if (reason != null && !reason.isBlank()) {
            ObjectNode s = info.addObject();
            s.put("sequence", seq);
            coding(s.putObject("category"), "http://terminology.hl7.org/CodeSystem/claiminformationcategory", "info");
            s.put("valueString", reason);
        }
        ObjectNode t = c.putObject("total");
        t.put("value", total);
        t.put("currency", currency);
        if (parentRef != null) {
            ObjectNode r = c.putArray("related").addObject();
            r.putObject("claim").putObject("identifier").put("value", parentRef);
            coding(r.putObject("relationship"), "http://terminology.hl7.org/CodeSystem/ex-relatedclaimrelationship", "prior");
        }
        return json.writeValueAsString(c);
    }

    /** The desk's answer to an insurer query: text and the documents attached to it. */
    static String communication(ObjectMapper json, String externalRef, String text, List<UUID> documentIds, Instant sent) {
        ObjectNode c = json.createObjectNode();
        c.put("resourceType", "Communication");
        c.put("status", "completed");
        c.putArray("basedOn").addObject().putObject("identifier").put("value", externalRef);
        c.put("sent", sent.toString());
        c.putArray("payload").addObject().put("contentString", text);
        ArrayNode payload = (ArrayNode) c.get("payload");
        for (UUID doc : documentIds) payload.addObject().putObject("contentReference").put("reference", "DocumentReference/" + doc);
        return json.writeValueAsString(c);
    }

    /**
     * A FHIR ClaimResponse as a decision: request.identifier = our reference, outcome complete / partial / error / queued (+ processNote =
     * the insurer's question), total[0].amount = the approved amount in major units. @throws IllegalArgumentException when it is not one.
     */
    static Decision decision(ObjectMapper json, byte[] body) {
        JsonNode n;
        try {
            n = json.readTree(body);
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalArgumentException("unreadable body");
        }
        if (!"ClaimResponse".equals(text(n, "resourceType"))) throw new IllegalArgumentException("not a ClaimResponse");
        String ref = text(n.path("request").path("identifier"), "value");
        String event = text(n, "id");
        String outcome = text(n, "outcome");
        if (ref == null || event == null || outcome == null) throw new IllegalArgumentException("incomplete ClaimResponse");
        String note = text(n.path("processNote").path(0), "text");
        JsonNode amount = n.path("total").path(0).path("amount");
        BigDecimal value = amount.has("value") ? amount.get("value").decimalValue() : null;
        Outcome o = switch (outcome) {
            case "queued" -> note != null ? Outcome.QUERIED : null;
            case "complete" -> "expired".equalsIgnoreCase(text(n, "disposition")) ? Outcome.EXPIRED : Outcome.APPROVED;
            case "partial" -> Outcome.PARTIAL;
            case "error" -> Outcome.REJECTED;
            default -> null;
        };
        if (o == null) throw new IllegalArgumentException("not a decision");
        return new Decision(event, ref, o, value, text(amount, "currency"), o == Outcome.QUERIED ? note : null);
    }

    static String text(JsonNode n, String field) {
        JsonNode v = n.path(field);
        return v.isString() && !v.asString().isBlank() ? v.asString() : null;
    }

    private static void coding(ObjectNode concept, String system, String code) {
        ObjectNode cd = concept.putArray("coding").addObject();
        cd.put("system", system);
        cd.put("code", code);
    }
}
