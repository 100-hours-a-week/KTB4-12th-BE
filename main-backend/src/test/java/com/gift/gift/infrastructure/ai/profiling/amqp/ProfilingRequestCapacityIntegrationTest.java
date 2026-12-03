package com.gift.gift.infrastructure.ai.profiling.amqp;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import com.gift.gift.domain.recommendation.profiling.entity.RecipientProfile;
import com.gift.gift.domain.recommendation.profiling.repository.ProfilingPublishStore;
import com.gift.gift.domain.recommendation.profiling.repository.RecipientProfileRepository;
import com.gift.gift.domain.user.entity.User;
import com.gift.gift.domain.user.repository.UserRepository;
import com.gift.gift.global.messaging.RabbitManagementProperties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {
        "app.ai-profile.amqp.enabled=false", "app.ai-profile.publish-control.enabled=false",
        "app.ai-profile.scheduling-enabled=false", "app.scheduling.enabled=false", "app.outbox.enabled=false"
})
class ProfilingRequestCapacityIntegrationTest {
    private static final String REQUEST = "profiling.request";
    private static final String RESULT = "profiling.result";
    private static final String EXCHANGE = "profiling.exchange";
    @Autowired ProfilingPublishStore store;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired UserRepository users;
    @Autowired RecipientProfileRepository profiles;
    @Autowired PlatformTransactionManager transactions;

    @Test
    @DisplayName("실제 Quorum 상한200에서 보류·NACK·DB예산 보존·양쪽 Unacked 배출 후 동일 요청 재전송을 검증한다")
    void preservesJobsAcrossRealCapacityRejectionAndRecovery() throws Exception {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("scope", "isolated real RabbitMQ + MySQL; no AI or result-store end-to-end claims");
        evidence.put("request_limit", 200);
        evidence.put("result_limit", 50);
        long[] ids = new long[2];
        String requestId = UUID.randomUUID().toString();
        String pendingId = UUID.randomUUID().toString();
        String body = "";
        try (var broker = new GenericContainer<>("rabbitmq:4.4.0-management")
                .withEnv("RABBITMQ_DEFAULT_USER", "capacity")
                .withEnv("RABBITMQ_DEFAULT_PASS", "capacity-test-only")
                .withEnv("RABBITMQ_DEFAULT_VHOST", "capacity")
                .withExposedPorts(5672, 15672)
                .waitingFor(Wait.forHttp("/api/overview").forPort(15672)
                        .withBasicCredentials("capacity", "capacity-test-only")
                        .withStartupTimeout(Duration.ofMinutes(2)))) {
            broker.start();
            var connection = new CachingConnectionFactory(broker.getHost(), broker.getMappedPort(5672));
            connection.setUsername("capacity");
            connection.setPassword("capacity-test-only");
            connection.setVirtualHost("capacity");
            connection.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
            connection.setPublisherReturns(true);
            var state = new ProfilingPublisherState();
            connection.addConnectionListener(state);
            var admin = new RabbitAdmin(connection);
            var template = new RabbitTemplate(connection);
            template.setMandatory(true);
            var meters = new SimpleMeterRegistry();
            ProfilingJobPublisher publisher = null;
            try {
                for (String queue : List.of(REQUEST, RESULT)) {
                    int limit = queue.equals(REQUEST) ? 200 : 50;
                    var policy = broker.execInContainer("rabbitmqctl", "set_policy", "-p", "capacity",
                            "--apply-to", "quorum_queues", queue + "-capacity", "^" + queue.replace(".", "[.]") + "$",
                            "{\"max-length\":" + limit + ",\"overflow\":\"reject-publish\"}");
                    assertThat(policy.getExitCode()).as(policy.getStderr()).isZero();
                }
                var exchange = new DirectExchange(EXCHANGE, true, false);
                admin.declareExchange(exchange);
                for (String queue : List.of(REQUEST, RESULT)) {
                    var declaration = QueueBuilder.durable(queue).quorum().build();
                    admin.declareQueue(declaration);
                    admin.declareBinding(BindingBuilder.bind(declaration).to(exchange).with(queue));
                }
                var uri = java.net.URI.create("http://" + broker.getHost() + ":" + broker.getMappedPort(15672));
                var client = RestClient.builder().defaultHeaders(h -> h.setBasicAuth("capacity", "capacity-test-only")).build();
                var listener = mock(ProfilingResultListener.class);
                when(listener.isAcceptingResults()).thenReturn(true);
                var milliseconds = new AtomicLong();
                var clock = mock(Clock.class);
                when(clock.millis()).thenAnswer(invocation -> milliseconds.get());
                var control = new ProfilingPublishControl(dataSource, client,
                        new RabbitManagementProperties(uri, "capacity", "capacity-test-only"),
                        connection, listener, state, clock, meters);

                new TransactionTemplate(transactions).executeWithoutResult(status -> {
                    User user = users.saveAndFlush(new User(UUID.randomUUID() + "@capacity.invalid",
                            "$2a$10$" + "a".repeat(53), "포화검증", LocalDate.of(2000, 1, 1)));
                    ids[0] = user.getId();
                    ids[1] = profiles.saveAndFlush(new RecipientProfile(user)).getId();
                });
                body = fixture(requestId, ids[0]);
                insertJob(requestId, ids[1], 1, body, 2);
                insertJob(pendingId, ids[1], 2, fixture(pendingId, ids[0]), 0);

                await("consumer absence statistics", () -> queue(client, uri, REQUEST).path("consumers").isIntegralNumber());
                assertThat(control.allowedBatch(25)).isZero();
                assertThat(control.currentReason()).isEqualTo(ProfilingPublishControl.Reason.CONSUMER);
                assertReady(requestId, 0);
                evidence.put("consumer_absence_preserves_attempts", true);

                var raw = connection.createConnection();
                try (var requestChannel = raw.createChannel(false); var resultChannel = raw.createChannel(false)) {
                    requestChannel.basicQos(1);
                    resultChannel.basicQos(1);
                    var heldRequest = new AtomicReference<com.rabbitmq.client.Delivery>();
                    var heldResult = new AtomicReference<com.rabbitmq.client.Delivery>();
                    requestChannel.basicConsume(REQUEST, false, (tag, delivery) -> heldRequest.set(delivery), tag -> {});
                    resultChannel.basicConsume(RESULT, false, (tag, delivery) -> heldResult.set(delivery), tag -> {});
                    await("both consumers", () -> queue(client, uri, REQUEST).path("consumers").asInt() == 1
                            && queue(client, uri, RESULT).path("consumers").asInt() == 1);
                    assertThat(control.allowedBatch(25)).isZero();
                    milliseconds.addAndGet(15_000);
                    assertThat(control.allowedBatch(25)).isEqualTo(25);

                    Set<String> accepted = new HashSet<>();
                    String heldId = UUID.randomUUID().toString();
                    assertThat(send(template, REQUEST, heldId, fixture(heldId, ids[0]))).isTrue();
                    accepted.add(heldId);
                    await("one held request", () -> heldRequest.get() != null);
                    for (int i = 0; i < 200; i++) {
                        String id = UUID.randomUUID().toString();
                        assertThat(send(template, REQUEST, id, fixture(id, ids[0]))).isTrue();
                        accepted.add(id);
                    }
                    await("ready at least 200", () -> queue(client, uri, REQUEST).path("messages_ready").asInt() >= 200);
                    assertThat(control.allowedBatch(25)).isZero();
                    assertThat(control.currentReason()).isEqualTo(ProfilingPublishControl.Reason.REQUEST_FULL);
                    assertReady(requestId, 0);
                    assertReady(pendingId, 0);
                    evidence.put("pre_send_full_preserves_jobs_and_attempts", true);

                    // Quorum can transiently exceed its configured cap; establish actual rejection with bounded probes.
                    boolean rejected = false;
                    for (int i = 0; i < 32; i++) {
                        String id = UUID.randomUUID().toString();
                        if (!send(template, REQUEST, id, fixture(id, ids[0]))) { rejected = true; break; }
                        accepted.add(id);
                    }
                    assertThat(rejected).as("actual broker rejection within bounded probes").isTrue();
                    publisher = new ProfilingJobPublisher(template, new ProfilingAmqpProperties(30, 1), store, state, meters);
                    assertThat(publisher.publishOne()).isEqualTo(ProfilingJobPublisher.TickResult.STOP);
                    assertThat(value(requestId, "publish_status", String.class)).isEqualTo("RETRY_WAIT");
                    assertThat(value(requestId, "attempt_count", Integer.class)).isEqualTo(1);
                    assertThat(value(requestId, "last_error_code", String.class)).isEqualTo("PUBLISH_NACK");
                    assertThat(value(requestId, "request_body", String.class)).isEqualTo(body);
                    assertReady(pendingId, 0);
                    evidence.put("actual_nack", true);
                    evidence.put("after_nack_status", "RETRY_WAIT");
                    evidence.put("after_nack_attempts", 1);

                    Set<String> drained = new HashSet<>();
                    drained.add(heldRequest.get().getProperties().getMessageId());
                    Message received;
                    while ((received = template.receive(REQUEST, 3000)) != null) drained.add(received.getMessageProperties().getMessageId());
                    assertThat(drained).isEqualTo(accepted);
                    evidence.put("accepted_fixture_messages", accepted.size());
                    evidence.put("all_accepted_fixture_ids_preserved", true);
                    await("request only unacked", () -> queue(client, uri, REQUEST).path("messages_ready").asInt() == 0
                            && queue(client, uri, REQUEST).path("messages_unacknowledged").asInt() == 1);
                    assertThat(control.allowedBatch(25)).isZero();
                    assertThat(control.currentReason()).isEqualTo(ProfilingPublishControl.Reason.DRAINING);
                    requestChannel.basicAck(heldRequest.get().getEnvelope().getDeliveryTag(), false);
                    heldRequest.set(null);

                    String resultId = UUID.randomUUID().toString();
                    assertThat(send(template, RESULT, resultId, "{\"capacityFixture\":true}")).isTrue();
                    await("result held", () -> heldResult.get() != null && queue(client, uri, REQUEST).path("messages_unacknowledged").asInt() == 0
                            && queue(client, uri, RESULT).path("messages_unacknowledged").asInt() == 1);
                    assertThat(control.allowedBatch(25)).isZero();
                    assertThat(control.currentReason()).isEqualTo(ProfilingPublishControl.Reason.DRAINING);
                    resultChannel.basicAck(heldResult.get().getEnvelope().getDeliveryTag(), false);
                    await("both queues empty", () -> empty(queue(client, uri, REQUEST)) && empty(queue(client, uri, RESULT)));
                    assertThat(control.allowedBatch(25)).isZero();
                    milliseconds.addAndGet(14_999);
                    assertThat(control.allowedBatch(25)).isZero();
                    milliseconds.incrementAndGet();
                    assertThat(control.allowedBatch(25)).isEqualTo(25);
                    evidence.put("request_and_result_unacked_block_resume", true);
                    evidence.put("two_checks_and_15s_required", true);

                    // Only the isolated test DB retry deadline is advanced; production policy is unchanged.
                    jdbc.update("UPDATE profiling_jobs SET next_attempt_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE request_id=?", requestId);
                    assertThat(publisher.publishOne()).isEqualTo(ProfilingJobPublisher.TickResult.PROGRESSED);
                    assertThat(value(requestId, "publish_status", String.class)).isEqualTo("PUBLISHED");
                    assertThat(value(requestId, "attempt_count", Integer.class)).isEqualTo(2);
                    assertThat(value(requestId, "request_body", String.class)).isEqualTo(body);
                    await("retry delivered", () -> heldRequest.get() != null);
                    assertThat(heldRequest.get().getProperties().getMessageId()).isEqualTo(requestId);
                    assertThat(new String(heldRequest.get().getBody(), StandardCharsets.UTF_8)).isEqualTo(body);
                    requestChannel.basicAck(heldRequest.get().getEnvelope().getDeliveryTag(), false);
                    evidence.put("retry_same_id_and_body", true);
                    evidence.put("after_recovery_attempts", 2);
                    evidence.put("passed", true);
                }
            } finally {
                if (publisher != null) publisher.stop();
                connection.destroy();
                meters.close();
            }
        } finally {
            if (ids[1] != 0) {
                jdbc.update("DELETE FROM profiling_jobs WHERE profile_id=?", ids[1]);
                profiles.deleteById(ids[1]);
                users.deleteById(ids[0]);
            }
            String output = System.getenv("PROFILING_CAPACITY_ARTIFACT_DIR");
            if (output != null && !output.isBlank()) {
                Path directory = Path.of(output);
                Files.createDirectories(directory);
                Files.writeString(directory.resolve("capacity-evidence.json"), new JsonMapper().writerWithDefaultPrettyPrinter().writeValueAsString(evidence));
            }
        }
    }

    private void insertJob(String id, long profile, long version, String body, int age) {
        jdbc.update("INSERT INTO profiling_jobs(request_id,profile_id,source_version,request_body,created_at,updated_at) VALUES(?,?,?,?,TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(6)),UTC_TIMESTAMP(6))", id, profile, version, body, -age);
    }
    private void assertReady(String id, int attempts) {
        assertThat(value(id, "publish_status", String.class)).isEqualTo("READY");
        assertThat(value(id, "attempt_count", Integer.class)).isEqualTo(attempts);
    }
    private <T> T value(String id, String column, Class<T> type) {
        return jdbc.queryForObject("SELECT " + column + " FROM profiling_jobs WHERE request_id=?", type, id);
    }
    private static String fixture(String id, long user) {
        return "{\"schemaVersion\":1,\"requestId\":\"" + id + "\",\"createdAt\":\"2026-12-03T00:00:00Z\",\"payload\":{\"recipientUserId\":" + user + ",\"sourceVersion\":1,\"dislikedCategories\":[],\"giftPreference\":\"포화 검증\",\"reviews\":[]}}";
    }
    private static boolean send(RabbitTemplate template, String queue, String id, String body) throws Exception {
        var properties = new MessageProperties();
        properties.setMessageId(id);
        var correlation = new CorrelationData(UUID.randomUUID().toString());
        template.send(EXCHANGE, queue, new Message(body.getBytes(StandardCharsets.UTF_8), properties), correlation);
        boolean ack = correlation.getFuture().get(30, TimeUnit.SECONDS).ack();
        assertThat(correlation.getReturned()).isNull();
        return ack;
    }
    private static JsonNode queue(RestClient client, java.net.URI uri, String name) {
        return client.get().uri(uri + "/api/queues/capacity/" + name).retrieve().body(JsonNode.class);
    }
    private static boolean empty(JsonNode queue) {
        return queue.path("messages_ready").asInt(-1) == 0 && queue.path("messages_unacknowledged").asInt(-1) == 0;
    }
    private static void await(String reason, BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        do {
            if (condition.getAsBoolean()) return;
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Timed out: " + reason);
    }
}
