package com.gift.gift.infrastructure.ai.profiling.amqp;

import java.net.URI;
import java.time.Clock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import javax.sql.DataSource;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import tools.jackson.databind.JsonNode;

import com.gift.gift.global.messaging.RabbitManagementConfiguration;
import com.gift.gift.global.messaging.RabbitManagementProperties;

@Component
@Import(RabbitManagementConfiguration.class)
@ConditionalOnProperty(
        prefix = "app.ai-profile.publish-control",
        name = "enabled",
        havingValue = "true"
)
public class ProfilingPublishControl {

    // shortcut: 실험 보호 기준이며 결과 소비 중단 실측 후 재검토한다.
    private static final int RESULT_PAUSE_READY = 25;

    private static final long CHECK_INTERVAL_MILLIS = 15_000;

    enum Reason {
        STARTUP,
        NONE,
        DB,
        MANAGEMENT,
        INFRASTRUCTURE,
        CONSUMER,
        REQUEST_FULL,
        RESULT_BACKLOG,
        DRAINING,
        PUBLISH_STOP
    }

    record Queue(
            long ready,
            long unacked,
            long consumers,
            long limit
    ) {
        boolean empty() {
            return ready == 0 && unacked == 0;
        }
    }

    record Queues(
            Queue request,
            Queue result
    ) {
    }

    private final Runnable checkDatabase;
    private final Supplier<Queues> readQueues;
    private final BooleanSupplier infrastructureReady;
    private final Clock clock;
    private final MeterRegistry meters;

    private boolean paused = true;
    private Reason reason = Reason.STARTUP;
    private int healthyChecks;
    private long lastHealthyAt = Long.MIN_VALUE;
    private long pausedAt;

    @Autowired
    public ProfilingPublishControl(
            DataSource dataSource,

            @Qualifier("rabbitManagementRestClient")
            RestClient client,

            RabbitManagementProperties management,

            @Qualifier("rabbitConnectionFactory")
            CachingConnectionFactory connection,

            ProfilingResultListener listener,
            ProfilingPublisherState publisher,
            Clock clock,
            MeterRegistry meters
    ) {
        this(
                databaseProbe(dataSource),

                () -> new Queues(
                        readQueue(
                                client,
                                management.url(),
                                connection.getVirtualHost(),
                                ProfilingAmqpConfiguration.REQUEST_QUEUE,
                                true
                        ),
                        readQueue(
                                client,
                                management.url(),
                                connection.getVirtualHost(),
                                ProfilingAmqpConfiguration.RESULT_QUEUE,
                                false
                        )
                ),

                () -> !publisher.unavailable()
                        && listener.isAcceptingResults(),

                clock,
                meters
        );
    }

    ProfilingPublishControl(
            Runnable checkDatabase,
            Supplier<Queues> readQueues,
            BooleanSupplier infrastructureReady,
            Clock clock,
            MeterRegistry meters
    ) {
        this.checkDatabase = checkDatabase;
        this.readQueues = readQueues;
        this.infrastructureReady = infrastructureReady;
        this.clock = clock;
        this.meters = meters;
        this.pausedAt = clock.millis();

        meters.gauge(
                "profiling.publish.control.paused",
                this,
                control -> control.isPaused() ? 1 : 0
        );

        meters.gauge(
                "profiling.publish.control.pause.seconds",
                this,
                ProfilingPublishControl::pausedSeconds
        );

        for (Reason candidate : Reason.values()) {
            Gauge.builder(
                            "profiling.publish.control.reason",
                            this,
                            control ->
                                    control.currentReason() == candidate
                                            ? 1 : 0
                    )
                    .tag("reason", candidate.name())
                    .register(meters);
        }
    }

    public synchronized int allowedBatch(int requested) {
        try {
            checkDatabase.run();
        } catch (RuntimeException failure) {
            pause(Reason.DB);
            return 0;
        }

        Queues queues;

        try {
            queues = readQueues.get();
        } catch (RuntimeException failure) {
            pause(Reason.MANAGEMENT);
            return 0;
        }

        if (!infrastructureReady.getAsBoolean()) {
            pause(Reason.INFRASTRUCTURE);
            return 0;
        }

        if (queues.request().consumers() == 0
                || queues.result().consumers() == 0) {
            pause(Reason.CONSUMER);
            return 0;
        }

        if (queues.request().ready() >= queues.request().limit()) {
            pause(Reason.REQUEST_FULL);
            return 0;
        }

        if (queues.result().ready() >= RESULT_PAUSE_READY) {
            pause(Reason.RESULT_BACKLOG);
            return 0;
        }

        if (paused) {
            if (!queues.request().empty()
                    || !queues.result().empty()) {
                pause(Reason.DRAINING);
                return 0;
            }

            long now = clock.millis();

            if (healthyChecks == 0
                    || now - lastHealthyAt >= CHECK_INTERVAL_MILLIS) {
                healthyChecks++;
                lastHealthyAt = now;
            }

            if (healthyChecks < 2) {
                return 0;
            }

            paused = false;
            reason = Reason.NONE;
            healthyChecks = 0;

            meters.counter(
                    "profiling.publish.control.transitions",
                    "action",
                    "resume"
            ).increment();
        }

        long remaining =
                queues.request().limit() - queues.request().ready();

        return (int) Math.min(requested, remaining);
    }

    public synchronized void pauseAfterPublishStop() {
        pause(Reason.PUBLISH_STOP);
    }

    public synchronized void pauseAfterDatabaseFailure() {
        pause(Reason.DB);
    }

    private void pause(Reason next) {
        if (!paused) {
            pausedAt = clock.millis();

            meters.counter(
                    "profiling.publish.control.transitions",
                    "action",
                    "pause"
            ).increment();
        }

        paused = true;
        reason = next;
        healthyChecks = 0;
        lastHealthyAt = Long.MIN_VALUE;
    }

    synchronized boolean isPaused() {
        return paused;
    }

    synchronized Reason currentReason() {
        return reason;
    }

    synchronized double pausedSeconds() {
        return paused
                ? Math.max(0, clock.millis() - pausedAt) / 1000.0
                : 0;
    }

    private static Runnable databaseProbe(DataSource source) {
        JdbcTemplate jdbc = new JdbcTemplate(source);
        jdbc.setQueryTimeout(3);

        return () -> jdbc.queryForList(
                "SELECT request_id FROM profiling_jobs WHERE 1 = 0"
        );
    }

    private static Queue readQueue(
            RestClient client,
            URI base,
            String vhost,
            String name,
            boolean requireLimit
    ) {
        URI uri = UriComponentsBuilder
                .fromUri(base)
                .pathSegment("api", "queues", vhost, name)
                .build()
                .encode()
                .toUri();

        JsonNode node = client.get()
                .uri(uri)
                .retrieve()
                .body(JsonNode.class);

        if (node == null
                || !"running".equals(node.path("state").asText())) {
            throw new IllegalStateException(
                    "큐 상태를 확인할 수 없습니다."
            );
        }

        long limit = requireLimit
                ? positive(
                node.path("effective_policy_definition")
                        .path("max-length")
        )
                : Long.MAX_VALUE;

        if (requireLimit
                && node.path("arguments").has("x-max-length")) {
            limit = Math.min(
                    limit,
                    positive(
                            node.path("arguments")
                                    .path("x-max-length")
                    )
            );
        }

        return new Queue(
                nonnegative(node.path("messages_ready")),
                nonnegative(node.path("messages_unacknowledged")),
                nonnegative(node.path("consumers")),
                limit
        );
    }

    private static long nonnegative(JsonNode value) {
        if (!value.isIntegralNumber()
                || !value.canConvertToLong()
                || value.asLong() < 0) {
            throw new IllegalStateException(
                    "큐 통계가 없거나 유효하지 않습니다."
            );
        }

        return value.asLong();
    }

    private static long positive(JsonNode value) {
        long result = nonnegative(value);

        if (result == 0) {
            throw new IllegalStateException(
                    "양수 큐 상한이 필요합니다."
            );
        }

        return result;
    }
}
