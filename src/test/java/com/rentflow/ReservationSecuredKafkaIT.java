package com.rentflow;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.errors.TopicAuthorizationException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;

import com.github.dockerjava.api.DockerClient;
import com.rentflow.model.Reservation;
import com.rentflow.model.ReservationCancellationOutbox;
import com.rentflow.model.ReservationStatus;
import com.rentflow.repository.ReservationCancellationOutboxRepository;
import com.rentflow.repository.ReservationRepository;
import com.rentflow.service.ReservationCancellationOutboxRelayService;
import com.rentflow.service.ReservationCancellationOutboxRelayService.Result;
import com.rentflow.service.ReservationCancellationOutboxRelayService.Status;
import com.rentflow.service.ReservationCancellationService;
import com.rentflow.support.PostgresIntegrationTest;
import com.rentflow.support.SignedJwtFixture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
            "spring.kafka.producer.properties.request.timeout.ms=2000",
            "spring.kafka.producer.properties.delivery.timeout.ms=5000",
            "reservation.cancellation.relay.send-timeout=8s",
            "reservation.cancellation.retry.initial-backoff=100ms",
            "reservation.cancellation.retry.jitter=0"
        })
@ActiveProfiles({"test", "local", "kafka-secured"})
@EnabledIfEnvironmentVariable(
        named = "RESERVATION_KAFKA_FIXTURE_PROJECT",
        matches = "rentflow-kafka-fixture-[a-z0-9][a-z0-9-]*")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ReservationSecuredKafkaIT extends PostgresIntegrationTest {
    private static final String TOPIC = "rentflow.reservation.cancelled.v1";
    private static final String DLT = "rentflow.inventory.reservation-cancellation.dlt.v1";
    private static final String GROUP = "rentflow.inventory.reservation-cancellation.v1";

    @Autowired
    private ApplicationContext context;

    @Autowired
    private ReservationRepository reservations;

    @Autowired
    private ReservationCancellationOutboxRepository outboxes;

    @Autowired
    private ReservationCancellationService cancellation;

    @Autowired
    private ReservationCancellationOutboxRelayService relay;

    @Autowired
    private ProducerFactory<byte[], byte[]> producerFactory;

    @Autowired
    private KafkaTemplate<byte[], byte[]> kafka;

    @DynamicPropertySource
    static void fixtureBootstrap(DynamicPropertyRegistry registry) {
        registry.add(
                "spring.kafka.bootstrap-servers", () -> System.getenv("RESERVATION_KAFKA_FIXTURE_BOOTSTRAP_SERVERS"));
    }

    @Test
    void publishesCancellationsAndRecoversPendingExpiryAfterBrokerRestart() throws Exception {
        assertThat(context.getBeansOfType(NewTopic.class)).isEmpty();
        assertThat(producerFactory
                        .getConfigurationProperties()
                        .get("enable.idempotence")
                        .toString())
                .isEqualTo("true");
        assertThat(producerFactory.getConfigurationProperties().get("acks")).isEqualTo("all");
        try (KafkaConsumer<byte[], byte[]> reader = new KafkaConsumer<>(
                inventoryReaderProperties(), new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
            reader.subscribe(List.of(TOPIC));

            Reservation cancelled = saveHold(false);
            cancellation.cancel(cancelled.getId());
            ReservationCancellationOutbox cancellationEvent = pending();
            assertThat(relay.publishOldest().status()).isEqualTo(Status.PUBLISHED);
            assertPublished(cancellationEvent, reader, 1);

            DockerClient docker = DockerClientFactory.instance().client();
            String project = System.getenv("RESERVATION_KAFKA_FIXTURE_PROJECT");
            String broker = docker.inspectContainerCmd(project + "-rentflow-kafka-1")
                    .exec()
                    .getId();
            ReservationCancellationOutbox expiryEvent;
            try {
                docker.stopContainerCmd(broker).withTimeout(10).exec();
                assertThat(docker.inspectContainerCmd(broker).exec().getState().getRunning())
                        .isFalse();
                Reservation expired = saveHold(true);
                assertThat(cancellation.expireOldestHeld())
                        .isEqualTo(ReservationCancellationService.ExpirationResult.EXPIRED);
                assertThat(reservations.findById(expired.getId()).orElseThrow().getStatus())
                        .isEqualTo(ReservationStatus.CANCELLED);
                expiryEvent = pending();
                Result failed = relay.publishOldest();
                assertThat(failed.status()).isEqualTo(Status.FAILED);
                assertThat(failed.eventId()).isEqualTo(expiryEvent.getEventId());
                ReservationCancellationOutbox pending = pending();
                assertThat(pending.getEventId()).isEqualTo(expiryEvent.getEventId());
                assertThat(pending.getPublishedAt()).isNull();
                assertThat(pending.getAttemptCount()).isOne();
                assertThat(pending.getNextAttemptAt()).isNotNull();
            } finally {
                docker.startContainerCmd(broker).exec();
            }
            awaitBroker(docker, broker);
            Result published = relay.publishOldest();
            assertThat(published.status()).isEqualTo(Status.PUBLISHED);
            assertThat(published.recovered()).isTrue();
            assertThat(published.eventId()).isEqualTo(expiryEvent.getEventId());
            assertPublished(expiryEvent, reader, 2);
            assertThat(relay.publishOldest().status()).isEqualTo(Status.EMPTY);

            assertThatThrownBy(() ->
                            kafka.send(DLT, new byte[] {1}, new byte[] {2}).get(10, TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(TopicAuthorizationException.class);
        }
    }

    private Reservation saveHold(boolean expired) {
        String serial = "SECURED-" + UUID.randomUUID().toString().substring(0, 8);
        Instant now = reservations.databaseTime();
        Instant start = expired ? now.minus(Duration.ofMinutes(11)) : now;
        Instant end = expired ? now.minus(Duration.ofMinutes(1)) : now.plus(Duration.ofMinutes(10));
        return reservations.saveAndFlush(new Reservation(
                serial,
                "CUSTOMER-001",
                SignedJwtFixture.SHARED.issuer(),
                "ORDER-" + serial,
                LocalDate.of(2026, 12, 10),
                LocalDate.of(2026, 12, 12),
                start,
                end));
    }

    private ReservationCancellationOutbox pending() {
        return outboxes.findAll().stream()
                .filter(row -> row.getPublishedAt() == null)
                .findFirst()
                .orElseThrow();
    }

    private void assertPublished(
            ReservationCancellationOutbox expected, KafkaConsumer<byte[], byte[]> reader, int attempts) {
        ReservationCancellationOutbox published =
                outboxes.findById(expected.getEventId()).orElseThrow();
        assertThat(published.getPublishedAt()).isNotNull();
        assertThat(published.getNextAttemptAt()).isNull();
        assertThat(published.getAttemptCount()).isEqualTo(attempts);
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            ConsumerRecords<byte[], byte[]> records = reader.poll(Duration.ofMillis(200));
            for (ConsumerRecord<byte[], byte[]> record : records) {
                if (expected.getRecordKey().equals(new String(record.key(), StandardCharsets.UTF_8))) {
                    assertThat(record.value()).isEqualTo(expected.getPayload().getBytes(StandardCharsets.UTF_8));
                    return;
                }
            }
        }
        throw new AssertionError("Cancellation event was not visible to the fixture consumer");
    }

    private static void awaitBroker(DockerClient docker, String broker) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        while (System.nanoTime() < deadline) {
            if ("healthy"
                    .equals(docker.inspectContainerCmd(broker)
                            .exec()
                            .getState()
                            .getHealth()
                            .getStatus())) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Secured Kafka fixture did not recover after restart");
    }

    private static Map<String, Object> inventoryReaderProperties() throws IOException {
        Path directory = Path.of(System.getenv("RESERVATION_KAFKA_CONFIG_DIR"))
                .resolve("../../client")
                .normalize();
        Properties file = new Properties();
        try (Reader reader = Files.newBufferedReader(directory.resolve("inventory-events.properties"))) {
            file.load(reader);
        }
        Map<String, Object> settings = new HashMap<>();
        file.forEach((key, value) -> settings.put(key.toString(), value));
        settings.put("ssl.truststore.location", directory.resolve("ca.pem").toString());
        settings.put("bootstrap.servers", System.getenv("RESERVATION_KAFKA_FIXTURE_BOOTSTRAP_SERVERS"));
        settings.put("group.id", GROUP);
        settings.put("auto.offset.reset", "earliest");
        settings.put("enable.auto.commit", false);
        return settings;
    }
}
