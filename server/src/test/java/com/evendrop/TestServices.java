package com.evendrop;

import java.io.IOException;
import java.util.List;

import com.evendrop.fake.FakeDrand;
import com.evendrop.fake.FakeStripe;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/** A real Postgres and Redis, a local SQS, and fakes for Stripe and drand. */
@TestConfiguration
@Import(TestAccounts.class)
public class TestServices {

    public static final String WEBHOOK_SECRET = "whsec_test";

    static {
        // The AWS client insists on these, although the local queue ignores them.
        System.setProperty("aws.region", "us-east-1");
        System.setProperty("aws.accessKeyId", "local");
        System.setProperty("aws.secretAccessKey", "local");
    }

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return new PostgreSQLContainer("postgres:18-alpine");
    }

    @Bean
    GenericContainer<?> sqs() {
        return new GenericContainer<>("softwaremill/elasticmq-native:1.7.1")
                .withExposedPorts(9324)
                .withCopyFileToContainer(MountableFile.forHostPath("../local/elasticmq.conf"), "/opt/elasticmq.conf")
                .waitingFor(Wait.forListeningPort());
    }

    @Bean
    @ServiceConnection(name = "redis")
    GenericContainer<?> redis() {
        return new GenericContainer<>("redis:8-alpine").withExposedPorts(6379);
    }

    @Bean
    FakeDrand fakeDrand() throws IOException {
        return new FakeDrand(0);
    }

    @Bean
    FakeStripe stripe() throws IOException {
        return new FakeStripe(0, WEBHOOK_SECRET, List.of(), 1);
    }

    @Bean
    DynamicPropertyRegistrar serviceAddresses(GenericContainer<?> sqs, FakeStripe stripe, FakeDrand fakeDrand) {
        return registry -> {
            String endpoint = "http://" + sqs.getHost() + ":" + sqs.getMappedPort(9324);
            registry.add("evendrop.queue.endpoint", () -> endpoint);
            registry.add("evendrop.queue.url", () -> endpoint + "/000000000000/payment-events");
            registry.add("evendrop.waiting-room.drand-urls", () -> "http://localhost:" + fakeDrand.port());
            registry.add("evendrop.stripe.api-base", () -> "http://localhost:" + stripe.port());
            registry.add("evendrop.stripe.api-key", () -> "sk_test_fake");
            registry.add("evendrop.stripe.webhook-secret", () -> WEBHOOK_SECRET);
        };
    }
}
