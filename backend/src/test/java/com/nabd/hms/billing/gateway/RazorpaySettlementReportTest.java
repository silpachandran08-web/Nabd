package com.nabd.hms.billing.gateway;

import com.nabd.hms.shared.integration.ExternalCallGuard;
import com.nabd.hms.shared.integration.IntegrationProperties;
import com.nabd.hms.shared.integration.ResilientHttpClient;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** FIN-022 adapter against a local fake (no network, no Docker): the recon report is grouped into payouts whose net = gross - fees - tax. */
class RazorpaySettlementReportTest {

    static HttpServer server;
    static volatile int status = 200;
    static volatile String lastQuery;
    static RazorpayGateway gw;

    @BeforeAll
    static void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            lastQuery = ex.getRequestURI().getRawQuery();
            byte[] b = ("{\"items\":[" +
                    "{\"entity_id\":\"pay_1\",\"type\":\"payment\",\"amount\":10000,\"fee\":200,\"tax\":36,\"credit\":9764,\"debit\":0,\"settlement_id\":\"setl_A\"}," +
                    "{\"entity_id\":\"pay_2\",\"type\":\"payment\",\"amount\":5000,\"fee\":100,\"tax\":18,\"credit\":4882,\"debit\":0,\"settlement_id\":\"setl_A\"}," +
                    "{\"entity_id\":\"rfnd_1\",\"type\":\"refund\",\"amount\":2000,\"fee\":0,\"tax\":0,\"credit\":0,\"debit\":2000,\"settlement_id\":\"setl_A\"}," +
                    "{\"entity_id\":\"adj_1\",\"type\":\"adjustment\",\"amount\":0,\"fee\":0,\"tax\":0,\"credit\":0,\"debit\":300,\"settlement_id\":\"setl_A\"}," +
                    "{\"entity_id\":\"pay_3\",\"type\":\"payment\",\"amount\":700,\"fee\":14,\"tax\":3,\"credit\":683,\"debit\":0,\"settlement_id\":\"setl_B\"}," +
                    "{\"entity_id\":\"ignored\",\"type\":\"payment\",\"amount\":1}]}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        gw = new RazorpayGateway(new ResilientHttpClient(new IntegrationProperties(2000, 5000, 50, 30, Map.of()), new ExternalCallGuard(new MockEnvironment()), Clock.systemUTC()),
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    private static final PaymentGateway.Credentials KEYS = new PaymentGateway.Credentials("k", "s");

    @Test
    void groupsTheReconReportIntoPayoutsThatTieOut() {
        status = 200;
        List<PaymentGateway.SettlementReport> r = gw.fetchSettlementReports(KEYS, LocalDate.of(2026, 12, 3));
        assertThat(lastQuery).contains("year=2026").contains("month=12").contains("day=3");
        assertThat(r).hasSize(2);
        PaymentGateway.SettlementReport a = r.get(0);
        assertThat(a.settlementId()).isEqualTo("setl_A");
        assertThat(a.lines()).hasSize(4);
        assertThat(a.grossMinor()).isEqualTo(10000 + 5000 - 2000 - 300);
        assertThat(a.feesMinor()).isEqualTo(300);
        assertThat(a.taxOnFeesMinor()).isEqualTo(54);
        assertThat(a.netMinor()).isEqualTo(a.grossMinor() - a.feesMinor() - a.taxOnFeesMinor());
        assertThat(a.currency()).isEqualTo("INR");
        assertThat(r.get(1).lines()).extracting(PaymentGateway.SettlementLine::gatewayRef).containsExactly("pay_3");
    }

    @Test
    void wrongKeysAndOutagesAreReasonCodes() {
        status = 401;
        assertThatThrownBy(() -> gw.fetchSettlementReports(KEYS, LocalDate.of(2026, 12, 3))).isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.reason()).isEqualTo("invalid_credentials"));
        status = 500;
        assertThatThrownBy(() -> gw.fetchSettlementReports(KEYS, LocalDate.of(2026, 12, 3))).isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.reason()).isEqualTo("unavailable"));
        status = 200;
    }
}
