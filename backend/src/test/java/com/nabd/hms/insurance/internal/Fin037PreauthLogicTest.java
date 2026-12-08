package com.nabd.hms.insurance.internal;

import com.nabd.hms.insurance.api.PreauthGateway.Decision;
import com.nabd.hms.insurance.api.PreauthGateway.Outcome;
import com.nabd.hms.common.ApiException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** FIN-037: the pure parts: state machine, outcome mapping, amounts, backoff, the FHIR Claim and the ClaimResponse reader. */
class Fin037PreauthLogicTest {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    @Test
    void theStateMachineOnlyMovesForward() {
        assertThat(PreauthStates.allowed("draft", "submitted")).isTrue();
        assertThat(PreauthStates.allowed("submitted", "queried")).isTrue();
        assertThat(PreauthStates.allowed("queried", "draft")).as("the desk's answer is queued as a resubmission").isTrue();
        assertThat(PreauthStates.allowed("queried", "queried")).isFalse();
        assertThat(PreauthStates.allowed("draft", "approved")).as("nothing is decided before the partner has it").isFalse();
        for (String done : List.of("approved", "partially_approved", "rejected", "cancelled", "expired")) {
            for (String to : PreauthStates.ALL) assertThat(PreauthStates.allowed(done, to)).as(done + " -> " + to).isFalse();
        }
        assertThat(PreauthStates.ALL).hasSize(8);
    }

    @Test
    void anApprovalBelowTheRequestIsAPartialApproval() {
        assertThat(PreauthStates.forOutcome(Outcome.APPROVED, 4_500_000, 3_000_000L)).isEqualTo("partially_approved");
        assertThat(PreauthStates.forOutcome(Outcome.APPROVED, 4_500_000, 4_500_000L)).isEqualTo("approved");
        assertThat(PreauthStates.forOutcome(Outcome.PARTIAL, 4_500_000, 4_500_000L)).isEqualTo("partially_approved");
        assertThat(PreauthStates.forOutcome(Outcome.QUERIED, 1, null)).isEqualTo("queried");
        assertThat(PreauthStates.decided("expired")).isFalse();
        assertThat(PreauthStates.decided("rejected")).isTrue();
        assertThat(PreauthStates.needsAmount(Outcome.REJECTED)).isFalse();
    }

    @Test
    void amountsAreExactInTheRegionsMinorUnits() {
        assertThat(PreauthService.minor(new BigDecimal("45000"), 2)).isEqualTo(4_500_000);
        assertThat(PreauthService.minor(new BigDecimal("0.01"), 2)).isEqualTo(1);
        assertThat(PreauthService.minor(new BigDecimal("12.345"), 3)).isEqualTo(12_345);
        assertThatThrownBy(() -> PreauthService.minor(new BigDecimal("100.005"), 2)).isInstanceOf(ApiException.class);
    }

    @Test
    void retriesBackOffFromOneMinuteToAnHour() {
        assertThat(PreauthService.backoff(1)).isEqualTo(Duration.ofMinutes(1));
        assertThat(PreauthService.backoff(3)).isEqualTo(Duration.ofMinutes(4));
        assertThat(PreauthService.backoff(7)).isEqualTo(Duration.ofMinutes(60));
        assertThat(PreauthService.backoff(40)).isEqualTo(Duration.ofMinutes(60));
    }

    @Test
    void theClaimIsAFhirPreauthorizationWithCoverageDocumentsAndTheRelatedOriginal() {
        UUID req = UUID.randomUUID(), patient = UUID.randomUUID(), doc = UUID.randomUUID();
        String json = PreauthClaimFhir.claim(JSON, req, patient, "PAYER-9", "MEM-1", List.of("K35.80"), List.of(new PreauthClaimFhir.Procedure("PKG1", "Appendicectomy")),
                new BigDecimal("15000.00"), "XXX", List.of(doc), "Three more days", "EXT-1", Instant.parse("2026-12-07T10:00:00Z"));
        JsonNode c = JSON.readTree(json);
        assertThat(c.path("resourceType").asString()).isEqualTo("Claim");
        assertThat(c.path("use").asString()).isEqualTo("preauthorization");
        assertThat(c.path("id").asString()).isEqualTo(req.toString());
        assertThat(c.path("patient").path("reference").asString()).isEqualTo("Patient/" + patient);
        assertThat(c.path("insurance").path(0).path("coverage").path("identifier").path("value").asString()).isEqualTo("MEM-1");
        assertThat(c.path("procedure").path(0).path("procedureCodeableConcept").path("coding").path(0).path("code").asString()).isEqualTo("PKG1");
        assertThat(c.path("supportingInfo").path(0).path("valueReference").path("reference").asString()).isEqualTo("DocumentReference/" + doc);
        assertThat(c.path("supportingInfo").path(1).path("valueString").asString()).isEqualTo("Three more days");
        assertThat(c.path("total").path("currency").asString()).isEqualTo("XXX");
        assertThat(c.path("related").path(0).path("claim").path("identifier").path("value").asString()).isEqualTo("EXT-1");
        assertThat(JSON.readTree(PreauthClaimFhir.claim(JSON, req, patient, "P", "M", List.of("A00"), List.of(new PreauthClaimFhir.Procedure(null, "x")),
                BigDecimal.ONE, "XXX", List.of(), null, null, Instant.now())).has("related")).isFalse();
        JsonNode comm = JSON.readTree(PreauthClaimFhir.communication(JSON, "EXT-1", "Report attached", List.of(doc), Instant.now()));
        assertThat(comm.path("payload").path(0).path("contentString").asString()).isEqualTo("Report attached");
        assertThat(comm.path("payload").path(1).path("contentReference").path("reference").asString()).isEqualTo("DocumentReference/" + doc);
    }

    private static Decision read(String body) {
        return PreauthClaimFhir.decision(JSON, body.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void aClaimResponseIsReadAsAnInsurerDecision() {
        Decision approved = read("{\"resourceType\":\"ClaimResponse\",\"id\":\"e1\",\"outcome\":\"complete\",\"request\":{\"identifier\":{\"value\":\"EXT-1\"}},"
                + "\"total\":[{\"amount\":{\"value\":30000.00,\"currency\":\"XXX\"}}]}");
        assertThat(approved.outcome()).isEqualTo(Outcome.APPROVED);
        assertThat(approved.externalRef()).isEqualTo("EXT-1");
        assertThat(approved.approvedAmount()).isEqualByComparingTo("30000");
        assertThat(approved.currency()).isEqualTo("XXX");
        assertThat(read("{\"resourceType\":\"ClaimResponse\",\"id\":\"e2\",\"outcome\":\"queued\",\"request\":{\"identifier\":{\"value\":\"EXT-1\"}},\"processNote\":[{\"text\":\"Send CT\"}]}"))
                .satisfies(d -> {
                    assertThat(d.outcome()).isEqualTo(Outcome.QUERIED);
                    assertThat(d.queryText()).isEqualTo("Send CT");
                });
        assertThat(read("{\"resourceType\":\"ClaimResponse\",\"id\":\"e3\",\"outcome\":\"error\",\"request\":{\"identifier\":{\"value\":\"EXT-1\"}}}").outcome()).isEqualTo(Outcome.REJECTED);
        assertThat(read("{\"resourceType\":\"ClaimResponse\",\"id\":\"e4\",\"outcome\":\"partial\",\"request\":{\"identifier\":{\"value\":\"EXT-1\"}},\"total\":[{\"amount\":{\"value\":1}}]}").outcome()).isEqualTo(Outcome.PARTIAL);
        // a queued acknowledgement without a question, another resource, junk and a missing reference are not decisions
        assertThatThrownBy(() -> read("{\"resourceType\":\"ClaimResponse\",\"id\":\"e5\",\"outcome\":\"queued\",\"request\":{\"identifier\":{\"value\":\"EXT-1\"}}}")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> read("{\"resourceType\":\"Bundle\"}")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> read("not json")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> read("{\"resourceType\":\"ClaimResponse\",\"id\":\"e6\",\"outcome\":\"complete\"}")).isInstanceOf(IllegalArgumentException.class);
    }
}
