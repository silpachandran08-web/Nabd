package com.nabd.hms.platform.verification;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.OperatorVerification;
import com.nabd.hms.identity.integration.AbdmGateway;
import com.nabd.hms.pharmacy.api.StockCommands;
import com.nabd.hms.pharmacy.api.StockCommands.BatchReceipt;
import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenPopulation;
import com.nabd.hms.shared.security.TokenType;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * PLG-LIVE: format checks, the single-use owner step-up, where each number lands, the operator decision, and the hard 403
 * VERIFICATION_REQUIRED gate on controlled drugs and the ABDM link for a self-serve clinic (an operator-onboarded one is never gated).
 */
@SuppressWarnings({"unchecked", "rawtypes"})
@Import(PlgLiveVerificationApiTest.Fake.class)
class PlgLiveVerificationApiTest extends ApiTestBase {

    @TestConfiguration
    static class Fake {
        @Bean @Primary AbdmGateway fakeAbdm() {
            return new AbdmGateway() {
                @Override public boolean facilityExists(String id) { return true; }
                @Override public boolean professionalExists(String id) { return true; }
            };
        }
    }

    @Autowired JwtEncoder encoder;
    @Autowired StockCommands stock;
    @Autowired com.nabd.hms.pharmacy.ControlledRegisterService register;
    @Autowired OperatorVerification gate;

    private record Clinic(SeededTenant t, SeededStaff owner, String token) {
    }

    private Clinic clinic(boolean selfServe) {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "own" + t.slug() + "@v.test", String.format("+9193%08d", (int) (Math.random() * 99999999)), false);
        if (selfServe) {
            UUID signup = jdbc.queryForObject("INSERT INTO master.trial_signups (mobile_hash, ip_hash, market, region, clinic_name, specialty) VALUES (?,?,?,?,?,?) RETURNING id",
                    UUID.class, "h" + UUID.randomUUID(), "i" + UUID.randomUUID(), "in", "IN", "Test", "gp");
            jdbc.update("INSERT INTO master.provisioning_jobs (tenant_slug, tenant_name, region, owner_email, owner_name, brand_name, created_tenant_id, origin, trial_signup_id, status) VALUES (?,?,?,?,?,?,?,?,?,'done')",
                    t.slug(), "Test", "IN", "own@v.test", "Owner", "Brand", t.id(), "self_serve", signup);
        }
        owner = com.nabd.hms.support.ClinicianFixture.licensed(owner); // the owner signs a prescription in IN4-O10
        return new Clinic(t, owner, loginAndGetAccessToken(owner));
    }

    private String stepUp(String access, String target) throws Exception {
        Map<String, Object> c = objectMapper.readValue(java.util.Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300))
                .id(UUID.randomUUID().toString()).subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid"))
                .claim("tenantId", c.get("tenantId")).claim("target", target);
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    private ResponseEntity<Map> submit(Clinic c, Map<String, Object> body, String stepUp) {
        return exchange("/v1/setup/verification", HttpMethod.POST, authedJsonBodyWithHeader(c.token(), "X-Step-Up-Token", stepUp, body), Map.class);
    }

    private ResponseEntity<Map> submit(Clinic c, Map<String, Object> body) throws Exception {
        return submit(c, body, stepUp(c.token(), VerificationService.STEP_UP_TARGET));
    }

    private String operator() {
        return platformLoginAndGetAccessToken(seedOperator("impl-" + UUID.randomUUID() + "@nabd.internal", "implementation", false));
    }

    private String operatorStepUp(String opAccess, String target) throws Exception {
        Map<String, Object> c = objectMapper.readValue(java.util.Base64.getUrlDecoder().decode(opAccess.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer(TokenPopulation.PLATFORM.issuer()).issuedAt(now).expiresAt(now.plusSeconds(300))
                .id(UUID.randomUUID().toString()).subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid"))
                .claim("target", target);
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    private ResponseEntity<Map> decide(String op, Object id, String action, Map<String, Object> body) throws Exception {
        String su = operatorStepUp(op, VerificationService.operatorStepUpTarget(action, UUID.fromString(String.valueOf(id))));
        return exchange("/v1/platform/verifications/" + id + "/" + action, HttpMethod.POST, authedJsonBodyWithHeader(op, "X-Step-Up-Token", su, body), Map.class);
    }

    private static String gstin(String stateCode) {
        String base = stateCode + "ABCDE1234F1Z";
        return base + VerificationFormats.checkChar(base + "0");
    }

    // ---- formats -----------------------------------------------------------------------------------------------------------

    @Test
    void gstinNeedsItsCheckDigitAndTheStatePrefix_panNeedsItsPattern() {
        String ok = gstin("29");
        assertThat(VerificationFormats.problem("gstin", ok, "29")).isEmpty();
        assertThat(VerificationFormats.problem("gstin", ok, "27")).as("state prefix differs").isPresent();
        assertThat(VerificationFormats.problem("gstin", ok.substring(0, 14) + (ok.charAt(14) == '1' ? '2' : '1'), "29")).as("check digit").isPresent();
        assertThat(VerificationFormats.problem("gstin", "29ABCDE1234", "29")).isPresent();
        assertThat(VerificationFormats.problem("pan", "ABCDE1234F", null)).isEmpty();
        assertThat(VerificationFormats.problem("pan", "ABCD12345F", null)).isPresent();
        assertThat(VerificationFormats.problem("nmc_reg", "KMC/12345", "Karnataka")).isEmpty();
        assertThat(VerificationFormats.problem("nmc_reg", "!!", null)).isPresent();
    }

    // ---- owner capture -----------------------------------------------------------------------------------------------------

    @Test
    void ownerSubmitsGstinPanAndRegistrations_theyLandWhereTheyBelong_andWaitAsFormatValid() throws Exception {
        Clinic c = clinic(true);
        assertThat(submit(c, Map.of("kind", "gstin", "number", gstin("29"), "state", "29")).getBody()).containsEntry("status", "format_valid");
        assertThat(submit(c, Map.of("kind", "pan", "number", "ABCDE1234F")).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(submit(c, Map.of("kind", "nmc_reg", "number", "KMC/12345", "state", "Karnataka")).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT professional_registration_no FROM staff WHERE id = ?", String.class, c.owner().id()))).isEqualTo("KMC/12345");
        assertThat(submit(c, Map.of("kind", "drug_licence", "number", "KA-B-123456", "licenceKey", "RETAIL_A")).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT drug_licence_numbers->>'RETAIL_A' FROM pharmacy_settings WHERE tenant_id = ?", String.class, c.t().id())))
                .isEqualTo("KA-B-123456");
        assertThat(submit(c, Map.of("kind", "lab_reg", "number", "NABL-1234")).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT accreditation_no FROM lab_settings WHERE tenant_id = ?", String.class, c.t().id()))).isEqualTo("NABL-1234");
        assertThat(exchange("/v1/setup/verification", HttpMethod.GET, authed(c.token()), List.class).getBody()).hasSize(5);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM master.tenant_verifications WHERE tenant_id = ? AND status = 'format_valid'", Long.class, c.t().id())).isEqualTo(5);
    }

    @Test
    void badFormatIs422_aReusedOrMisboundStepUpIs403_aNonOwnerIs403_andNothingIsStored() throws Exception {
        Clinic c = clinic(true);
        ResponseEntity<Map> bad = submit(c, Map.of("kind", "gstin", "number", "29ABCDE1234F1Z0", "state", "29"));
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(String.valueOf(bad.getBody().get("type"))).endsWith("INVALID_FORMAT");
        assertThat(submit(c, Map.of("kind", "pan", "number", "ABCDE1234F"), stepUp(c.token(), "white-glove:book")).getStatusCode()).as("step-up for another action").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(submit(c, Map.of("kind", "pan", "number", "ABCDE1234F"), null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        String once = stepUp(c.token(), VerificationService.STEP_UP_TARGET);
        assertThat(submit(c, Map.of("kind", "pan", "number", "ABCDE1234F"), once).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> replay = submit(c, Map.of("kind", "pan", "number", "ABCDE1234G"), once);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(jdbc.queryForObject("SELECT number FROM master.tenant_verifications WHERE tenant_id = ? AND kind = 'pan'", String.class, c.t().id())).as("the replay changed nothing").isEqualTo("ABCDE1234F");

        UUID role = seedRole(c.t().id(), "Front desk", false, fullGrant("setup"));
        SeededStaff other = seedStaff(c.t(), role, "fd" + c.t().slug() + "@v.test", String.format("+9192%08d", (int) (Math.random() * 99999999)), false);
        Clinic notOwner = new Clinic(c.t(), other, loginAndGetAccessToken(other));
        assertThat(submit(notOwner, Map.of("kind", "pan", "number", "ABCDE1234F")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void aClinicSeesOnlyItsOwnRegistrations_andTheOperatorQueueSeesAll() throws Exception {
        Clinic a = clinic(true);
        Clinic b = clinic(true);
        submit(a, Map.of("kind", "pan", "number", "ABCDE1234F"));
        assertThat(exchange("/v1/setup/verification", HttpMethod.GET, authed(b.token()), List.class).getBody()).isEmpty();
        List<Map> queue = exchange("/v1/platform/verifications", HttpMethod.GET, authed(operator()), List.class).getBody();
        assertThat(queue).anyMatch(r -> a.t().id().toString().equals(r.get("tenantId")));
        assertThat(exchange("/v1/platform/verifications", HttpMethod.GET, authed(a.token()), Map.class).getStatusCode()).as("a clinic token is no operator token").isIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
    }

    // ---- the hard gate -----------------------------------------------------------------------------------------------------

    @Test
    void selfServeClinic_abdmStaysOffUntilTheOperatorVerifiesARegistration() throws Exception {
        Clinic c = clinic(true);
        ResponseEntity<Map> refused = exchange("/v1/settings/integrations/abdm", HttpMethod.PUT,
                authedJsonBodyWithHeader(c.token(), "X-Step-Up-Token", stepUp(c.token(), "abdm"), Map.of("enabled", true, "hfrId", "HFR-OK-1")), Map.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(String.valueOf(refused.getBody().get("type"))).endsWith("VERIFICATION_REQUIRED");

        Object id = submit(c, Map.of("kind", "nmc_reg", "number", "KMC/12345", "state", "Karnataka")).getBody().get("id");
        assertThat(exchange("/v1/settings/integrations/abdm", HttpMethod.PUT,
                authedJsonBodyWithHeader(c.token(), "X-Step-Up-Token", stepUp(c.token(), "abdm"), Map.of("enabled", true, "hfrId", "HFR-OK-1")), Map.class).getStatusCode())
                .as("format_valid is not verified").isEqualTo(HttpStatus.FORBIDDEN);

        String op = operator();
        assertThat(decide(op, id, "verify", Map.of()).getBody()).containsEntry("status", "verified");
        assertThat(decide(op, id, "verify", Map.of()).getStatusCode()).as("decided once").isEqualTo(HttpStatus.CONFLICT);
        assertThat(exchange("/v1/settings/integrations/abdm", HttpMethod.PUT,
                authedJsonBodyWithHeader(c.token(), "X-Step-Up-Token", stepUp(c.token(), "abdm"), Map.of("enabled", true, "hfrId", "HFR-OK-1")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'platform_verification.verified'", Long.class))).isEqualTo(1);
    }

    @Test
    void selfServeClinic_controlledDrugMovementsNeedAVerifiedDrugLicence_aRejectedOneStaysBlocked() throws Exception {
        Clinic c = clinic(true);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("mode", "in_house", "reason", "PLG test")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> item = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "H1 tablet " + UUID.randomUUID().toString().substring(0, 6),
                "isRx", true, "price", 10.00, "taxRatePercent", 12.00, "scheduleClass", "IN_H1")), Map.class);
        assertThat(item.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID itemId = UUID.fromString((String) item.getBody().get("id"));
        UUID batch = inTenantTx(c.t().id(), () -> stock.receiveBatch(itemId, new BatchReceipt("B" + UUID.randomUUID().toString().substring(0, 6), LocalDate.now().plusDays(300),
                new BigDecimal("5.00"), new BigDecimal("1.0000"), 10, "A1", null, null), c.owner().id(), "GRN").batchId());
        Runnable receive = () -> inTenantTx(c.t().id(), () -> register.recordReceipt(itemId, batch, 10, 10, c.owner().id(), null));

        assertThatThrownBy(receive::run).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.typeSlug()).isEqualTo("VERIFICATION_REQUIRED");
            assertThat(e.status()).isEqualTo(HttpStatus.FORBIDDEN);
        });
        Object id = submit(c, Map.of("kind", "drug_licence", "number", "KA-B-123456", "licenceKey", "RETAIL_A")).getBody().get("id");
        assertThatThrownBy(receive::run).as("format_valid only").isInstanceOf(ApiException.class);
        String op = operator();
        assertThat(decide(op, id, "reject", Map.of("reason", "number not found")).getBody()).containsEntry("status", "rejected");
        assertThatThrownBy(receive::run).as("rejected").isInstanceOf(ApiException.class);
        submit(c, Map.of("kind", "drug_licence", "number", "KA-B-123457", "licenceKey", "RETAIL_A")); // a corrected number goes back to the queue
        assertThat(jdbc.queryForObject("SELECT status FROM master.tenant_verifications WHERE id = ?", String.class, UUID.fromString((String) id))).isEqualTo("format_valid");
        assertThat(decide(op, id, "verify", Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);
        receive.run();
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM controlled_register_entries WHERE item_id = ?", Long.class, itemId))).isEqualTo(1);
    }

    @Test
    void in4o10_offlineH1BillFromAnUnverifiedClinicSyncs_andIsFlaggedForOperatorReview_notDropped() {
        Clinic c = clinic(true);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("mode", "hybrid", "reason", "IN4-O10 test")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> item = exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "H1 offline " + UUID.randomUUID().toString().substring(0, 6),
                "isRx", true, "price", 10.00, "taxRatePercent", 0, "scheduleClass", "IN_H1")), Map.class);
        assertThat(item.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID itemId = UUID.fromString((String) item.getBody().get("id"));
        inTenantTx(c.t().id(), () -> stock.receiveBatch(itemId, new BatchReceipt("B" + UUID.randomUUID().toString().substring(0, 6), LocalDate.now().plusDays(300),
                new BigDecimal("5.00"), new BigDecimal("1.0000"), 10, "A1", null, null), c.owner().id(), "GRN"));
        // the H1 line carries a signed, linked prescription, so the Rx gate passes and only the unverified licence is left to flag
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.token(), Map.of("name", "O10 Patient", "phone", "+9198" + (10000000 + (int) (Math.random() * 89999999)),
                "dob", "1970-01-01", "gender", "female")), Map.class).getBody().get("id");
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(c.token(), Map.of("patientId", patient, "doctorId", c.owner().id().toString())), Map.class).getBody().get("id");
        ResponseEntity<Map> saved = exchange("/v1/clinical/prescriptions/" + qe, HttpMethod.PATCH, authedJsonBody(c.token(), Map.of("items", List.of(Map.of(
                "drugName", "H1 drug", "dosage", "1 tab", "frequency", "BD", "duration", "5 days", "quantity", 2, "quantityUnit", "tablets")))), Map.class);
        assertThat(saved.getStatusCode()).as("%s", saved.getBody()).isEqualTo(HttpStatus.OK);
        String rxItem = (String) ((Map<?, ?>) ((List<?>) saved.getBody().get("items")).get(0)).get("id");
        assertThat(exchange("/v1/clinical/prescriptions/" + qe + "/sign", HttpMethod.POST, authed(c.token()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> bill = Map.of("clientId", UUID.randomUUID().toString(), "provisionalNo", "PH-OFF-DO10-0001", "createdAt", Instant.now().minusSeconds(3600).toString(),
                "lines", List.of(Map.of("chargeCode", item.getBody().get("code"), "quantity", 1, "prescriptionItemId", rxItem, "scheduleAckReason", "Counter sale confirmed by the pharmacist")),
                "payments", List.of(Map.of("method", "cash", "amount", 10.00)));

        ResponseEntity<Map> r = exchange("/v1/pharmacy/sync/bills", HttpMethod.POST, authedJsonBody(c.token(), Map.of("deviceId", "DO10", "bills", List.of(bill))), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(((List<Map>) r.getBody().get("results")).get(0)).containsEntry("status", "created");
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM controlled_register_entries WHERE item_id = ? AND entry_kind = 'issue'", Long.class, itemId))).as("the sale is in the register").isEqualTo(1L);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM sync_conflicts WHERE type = 'unverified_licence' AND status = 'open' AND severity = 'high'", Long.class))).isEqualTo(1L);
        // a normal (online) controlled-drug movement is still refused on the same clinic
        assertThatThrownBy(() -> inTenantTx(c.t().id(), () -> register.recordReceipt(itemId, null, 1, 1, c.owner().id(), null))).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.typeSlug()).isEqualTo("VERIFICATION_REQUIRED"));
    }

    @Test
    void in4o11_operatorRevokesAVerifiedRegistration_gateClosesAgain_auditedAndAnUnverifiedOrRepeatRevokeIs409() throws Exception {
        Clinic c = clinic(true);
        Object id = submit(c, Map.of("kind", "drug_licence", "number", "KA-B-223456", "licenceKey", "RETAIL_A")).getBody().get("id");
        String op = operator();
        assertThat(decide(op, id, "revoke", Map.of("reason", "too early")).getStatusCode())
                .as("not verified yet").isEqualTo(HttpStatus.CONFLICT);
        assertThat(decide(op, id, "verify", Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);
        inTenantTx(c.t().id(), () -> gate.require(OperatorVerification.Need.CONTROLLED_DRUGS));
        assertThat(decide(op, id, "revoke", Map.of("reason", " ")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> r = decide(op, id, "revoke", Map.of("reason", "licence lapsed"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).containsEntry("status", "rejected").containsEntry("rejectReason", "licence lapsed");
        assertThatThrownBy(() -> inTenantTx(c.t().id(), () -> gate.require(OperatorVerification.Need.CONTROLLED_DRUGS))).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.typeSlug()).isEqualTo("VERIFICATION_REQUIRED"));
        assertThat(decide(op, id, "revoke", Map.of("reason", "again")).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'platform_verification.revoked'", Long.class))).isEqualTo(1L);
        // a clinic cannot reach the operator endpoint
        assertThat(exchange("/v1/platform/verifications/" + id + "/revoke", HttpMethod.POST, authedJsonBody(c.token(), Map.of("reason", "x")), Map.class).getStatusCode().is4xxClientError()).isTrue();
    }

    @Test
    void rc6d1_operatorVerifyRejectAndRevokeRequirePlatformStepUpBoundToActionAndRecord() throws Exception {
        Clinic c = clinic(true);
        Object id = submit(c, Map.of("kind", "drug_licence", "number", "KA-B-323456", "licenceKey", "RETAIL_A")).getBody().get("id");
        SeededOperator mfaOp = seedOperator("impl-su-" + UUID.randomUUID() + "@nabd.internal", "implementation", true);
        String challengeId = (String) http.postForEntity(url("/v1/platform/auth/login"),
                jsonBody(Map.of("email", mfaOp.email(), "pin", STAFF_PIN)), Map.class).getBody().get("challengeId");
        String op = (String) http.postForEntity(url("/v1/platform/auth/mfa/verify"),
                jsonBody(Map.of("challengeId", challengeId, "code", totpCodeAtOffset(0))), Map.class).getBody().get("accessToken");
        assertThat(op).isNotBlank();

        // missing step-up on verify and reject -> 403 step-up-required
        assertThat(exchange("/v1/platform/verifications/" + id + "/verify", HttpMethod.POST, authedJsonBody(op, Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/platform/verifications/" + id + "/reject", HttpMethod.POST, authedJsonBody(op, Map.of("reason", "bad")), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // wrong-action target or clinic-population step-up token -> 403
        String wrongAction = operatorStepUp(op, VerificationService.operatorStepUpTarget("reject", UUID.fromString(String.valueOf(id))));
        assertThat(exchange("/v1/platform/verifications/" + id + "/verify", HttpMethod.POST, authedJsonBodyWithHeader(op, "X-Step-Up-Token", wrongAction, Map.of()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        String staffPopToken = stepUp(c.token(), VerificationService.operatorStepUpTarget("verify", UUID.fromString(String.valueOf(id))));
        assertThat(exchange("/v1/platform/verifications/" + id + "/verify", HttpMethod.POST, authedJsonBodyWithHeader(op, "X-Step-Up-Token", staffPopToken, Map.of()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        // real /v1/platform/auth/step-up mints a valid PLATFORM step-up token for verify
        String verifyTarget = VerificationService.operatorStepUpTarget("verify", UUID.fromString(String.valueOf(id)));
        ResponseEntity<Map> minted = exchange("/v1/platform/auth/step-up", HttpMethod.POST,
                authedJsonBody(op, Map.of("code", totpCodeAtOffset(1), "target", verifyTarget)), Map.class);
        assertThat(minted.getStatusCode()).isEqualTo(HttpStatus.OK);
        String verifySu = (String) minted.getBody().get("stepUpToken");
        assertThat(exchange("/v1/platform/verifications/" + id + "/verify", HttpMethod.POST,
                authedJsonBodyWithHeader(op, "X-Step-Up-Token", verifySu, Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);

        // missing step-up on revoke -> 403; valid step-up for revoke -> 200
        assertThat(exchange("/v1/platform/verifications/" + id + "/revoke", HttpMethod.POST, authedJsonBody(op, Map.of("reason", "lapsed")), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(decide(op, id, "revoke", Map.of("reason", "lapsed")).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void in4o9_aTrialOwnerWithoutAnAuthenticatorIsToldToEnrol_notGivenADeadEnd401_andCanEnrolFromTheSameSession() {
        Clinic c = clinic(true);
        ResponseEntity<Map> r = exchange("/v1/auth/mfa/verify", HttpMethod.POST, authedJsonBody(c.token(), Map.of("challengeId", "x", "code", "123456", "target", "verification")), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(String.valueOf(r.getBody().get("type"))).endsWith("mfa-enrolment-required");
        ResponseEntity<Map> enrol = exchange("/v1/auth/mfa/enroll", HttpMethod.POST, authedJsonBody(c.token(), Map.of()), Map.class);
        assertThat(enrol.getStatusCode()).as("the owner can start enrolment with the session they already have").isEqualTo(HttpStatus.OK);
        assertThat(enrol.getBody()).containsKey("otpauthUri");
    }

    @Test
    void m8_changingOnlyTheGstStateCodeResetsAVerifiedRegistration() throws Exception {
        Clinic c = clinic(true);
        String n = gstin("29");
        Object id = submit(c, Map.of("kind", "gstin", "number", n, "state", "29")).getBody().get("id");
        assertThat(decide(operator(), id, "verify", Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);
        submit(c, Map.of("kind", "gstin", "number", n, "state", "29")); // identical resubmission stays verified
        assertThat(jdbc.queryForObject("SELECT status FROM master.tenant_verifications WHERE id = ?", String.class, UUID.fromString((String) id))).isEqualTo("verified");
        jdbc.update("UPDATE master.tenant_verifications SET state = '27' WHERE id = ?", UUID.fromString((String) id)); // the stored state differs from the resubmitted one
        submit(c, Map.of("kind", "gstin", "number", n, "state", "29"));
        assertThat(jdbc.queryForObject("SELECT status FROM master.tenant_verifications WHERE id = ?", String.class, UUID.fromString((String) id))).isEqualTo("format_valid");
    }

    @Test
    void operatorOnboardedClinicIsNeverGated() {
        Clinic c = clinic(false);
        inTenantTx(c.t().id(), () -> gate.require(OperatorVerification.Need.CONTROLLED_DRUGS));
        inTenantTx(c.t().id(), () -> gate.require(OperatorVerification.Need.HEALTH_EXCHANGE));
    }

    @Test
    void aRegionThatDoesNotAskForVerificationRefusesTheCapture() throws Exception {
        Clinic c = clinic(true);
        new org.springframework.jdbc.core.JdbcTemplate(superuserDataSource()).update("UPDATE regions SET operator_verification_required = false WHERE code = 'IN'");
        try {
            ResponseEntity<Map> r = submit(c, Map.of("kind", "pan", "number", "ABCDE1234F"));
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            inTenantTx(c.t().id(), () -> gate.require(OperatorVerification.Need.CONTROLLED_DRUGS));
        } finally {
            new org.springframework.jdbc.core.JdbcTemplate(superuserDataSource()).update("UPDATE regions SET operator_verification_required = true WHERE code = 'IN'");
        }
    }
}
