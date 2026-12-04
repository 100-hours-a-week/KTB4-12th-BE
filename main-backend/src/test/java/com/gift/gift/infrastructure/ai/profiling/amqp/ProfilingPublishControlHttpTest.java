package com.gift.gift.infrastructure.ai.profiling.amqp;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import com.gift.gift.global.messaging.RabbitManagementProperties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class ProfilingPublishControlHttpTest {
    private final DataSource database = mock(DataSource.class);
    private final Clock clock = mock(Clock.class);
    private final AtomicInteger hits = new AtomicInteger();
    private final AtomicInteger responseStatus = new AtomicInteger(200);
    private final AtomicReference<String> request = new AtomicReference<>(queue(0));
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private final AtomicReference<String> query = new AtomicReference<>();
    private HttpServer server;
    private CachingConnectionFactory connection;
    private Statement statement;
    private ProfilingPublishControl control;

    private static String queue(long ready) {
        return """
                {"state":"running","messages_ready":%d,"messages_unacknowledged":0,
                 "consumers":1,"effective_policy_definition":{"max-length":200},"arguments":{}}
                """.formatted(ready);
    }

    @BeforeEach
    void setUp() throws Exception {
        Connection sql = mock(Connection.class);
        statement = mock(Statement.class);
        when(database.getConnection()).thenReturn(sql);
        when(sql.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(mock(ResultSet.class));

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/queues/gift/", exchange -> {
            hits.incrementAndGet();
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            query.set(exchange.getRequestURI().getRawQuery());
            String body = exchange.getRequestURI().getPath().endsWith("profiling.request")
                    ? request.get() : queue(0);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(responseStatus.get(), bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();

        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1000);
        factory.setReadTimeout(1000);
        RestClient client = RestClient.builder().requestFactory(factory)
                .defaultHeaders(headers -> headers.setBasicAuth("reader", "test-password"))
                .build();
        connection = new CachingConnectionFactory();
        connection.setVirtualHost("gift");
        var listener = mock(ProfilingResultListener.class);
        when(listener.isAcceptingResults()).thenReturn(true);
        control = new ProfilingPublishControl(database, client,
                new RabbitManagementProperties(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                        "reader", "test-password"), connection, listener,
                mock(ProfilingPublisherState.class), clock, new SimpleMeterRegistry());
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
        if (connection != null) connection.destroy();
    }

    @Test
    @DisplayName("실제 HTTP·인증·JSON 조회와 DB 점검을 거쳐 남은 발행 용량을 계산한다")
    void readsQueuesOverHttpAndLimitsBatch() throws Exception {
        assertThat(control.allowedBatch(25)).isZero();
        when(clock.millis()).thenReturn(15_000L);
        assertThat(control.allowedBatch(25)).isEqualTo(25);
        request.set(queue(195));
        assertThat(control.allowedBatch(25)).isEqualTo(5);
        assertThat(hits.get()).isEqualTo(6);
        assertThat(authorization.get()).isEqualTo("Basic " + Base64.getEncoder()
                .encodeToString("reader:test-password".getBytes(StandardCharsets.UTF_8)));
        assertThat(query.get()).isNull();
        verify(statement, times(3)).executeQuery("SELECT request_id FROM profiling_jobs WHERE 1 = 0");
    }

    @Test
    @DisplayName("실제 HTTP 응답에 미확인 건수가 없으면 빈 큐로 간주하지 않는다")
    void missingQueueStatisticsPauses() {
        request.set("""
                {"state":"running","messages_ready":0,"consumers":1,
                 "effective_policy_definition":{"max-length":200},"arguments":{}}
                """);
        assertThat(control.allowedBatch(25)).isZero();
        assertThat(control.currentReason()).isEqualTo(ProfilingPublishControl.Reason.MANAGEMENT);
    }

    @Test
    @DisplayName("관리 API 권한 거부 응답이면 발행을 보류한다")
    void managementForbiddenPauses() {
        responseStatus.set(403);
        assertThat(control.allowedBatch(25)).isZero();
        assertThat(control.currentReason()).isEqualTo(ProfilingPublishControl.Reason.MANAGEMENT);
    }

    @Test
    @DisplayName("관리 API 연결이 끊기면 발행을 보류한다")
    void managementConnectionFailurePauses() {
        server.stop(0);
        assertThat(control.allowedBatch(25)).isZero();
        assertThat(control.currentReason()).isEqualTo(ProfilingPublishControl.Reason.MANAGEMENT);
    }

    @Test
    @DisplayName("실제 DB 점검 경로의 연결 획득이 실패하면 HTTP 조회·발행을 진행하지 않는다")
    void databaseConnectionFailurePausesBeforeHttp() throws Exception {
        when(database.getConnection()).thenThrow(new SQLException("test database unavailable"));
        assertThat(control.allowedBatch(25)).isZero();
        assertThat(control.currentReason()).isEqualTo(ProfilingPublishControl.Reason.DB);
        assertThat(hits.get()).isZero();
    }
}
