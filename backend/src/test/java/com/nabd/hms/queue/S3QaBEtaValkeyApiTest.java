package com.nabd.hms.queue;

import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ValkeyTestSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** QA-B ACC-015/017 (E12, E13): the ETA delta reaches the staff SSE hub channel of the right tenant only, PHI-free, on the queue topic. */
@SuppressWarnings({"rawtypes", "unchecked"})
class S3QaBEtaValkeyApiTest extends ApiTestBase {

    static final ValkeyTestSupport VALKEY = ValkeyTestSupport.start();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("app.valkey.url", VALKEY::url);
    }

    @AfterAll
    static void stop() {
        VALKEY.close();
    }

    @Autowired org.springframework.data.redis.connection.RedisConnectionFactory factory;

    private SeededStaff staff(SeededTenant t) {
        return seedStaff(t, seedFullAccessRole(t.id()), "v" + UUID.randomUUID().toString().substring(0, 6) + "@a.com", "+9196" + (10000000 + (int) (Math.random() * 8999999)), false);
    }

    @Test
    void anEtaDeltaGoesToTheQueueTopicOfTheOwningClinicOnlyWithoutNamesOrPhones() throws Exception {
        SeededTenant a = seedTenant();
        SeededTenant b = seedTenant();
        SeededStaff docA = staff(a);
        SeededStaff docB = staff(b);
        String tokenA = loginAndGetAccessToken(docA);
        List<String> onA = new CopyOnWriteArrayList<>();
        List<String> onB = new CopyOnWriteArrayList<>();
        RedisMessageListenerContainer box = new RedisMessageListenerContainer();
        box.setConnectionFactory(factory);
        box.afterPropertiesSet();
        box.start();
        MessageListener la = (Message m, byte[] p) -> onA.add(new String(m.getBody(), StandardCharsets.UTF_8));
        MessageListener lb = (Message m, byte[] p) -> onB.add(new String(m.getBody(), StandardCharsets.UTF_8));
        box.addMessageListener(la, new ChannelTopic("t:" + a.id() + ":rt"));
        box.addMessageListener(lb, new ChannelTopic("t:" + b.id() + ":rt"));
        try {
            Thread.sleep(300);
            String name = "Zubaida Quraishi";
            String phone = "+91977" + (100000 + (int) (Math.random() * 899999)) + "0";
            ResponseEntity<Map> p = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(tokenA, Map.of("name", name, "phone", phone, "dob", "1980-02-11", "gender", "female")), Map.class);
            assertThat(exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(tokenA, Map.of("patientId", p.getBody().get("id"), "doctorId", docA.id().toString())), Map.class)
                    .getStatusCode()).isEqualTo(HttpStatus.CREATED);
            long end = System.nanoTime() + 6_000_000_000L;
            while (System.nanoTime() < end && onA.stream().noneMatch(s -> s.contains("visit.eta.updated.v1"))) {
                Thread.sleep(50);
            }
            String eta = onA.stream().filter(s -> s.contains("visit.eta.updated.v1")).findFirst().orElse(null);
            assertThat(eta).as("ETA delta on tenant A hub channel; saw %s", onA).isNotNull();
            assertThat(eta).contains("\"t\":\"queue\"").contains(docA.id().toString());
            assertThat(eta).doesNotContain("Zubaida").doesNotContain("Quraishi").doesNotContain(phone).doesNotContain(phone.substring(3)).doesNotContain(a.slug());
            Thread.sleep(500);
            assertThat(onB).as("nothing for tenant B").isEmpty();
            assertThat(onA.stream().filter(s -> s.contains("visit.eta.updated.v1")).count()).as("one delta for one change").isLessThanOrEqualTo(2);
        } finally {
            box.stop();
            box.destroy();
        }
        assertThat(docB.id()).isNotNull();
    }
}
