package com.gift.gift.infrastructure.ai.profiling.amqp;

import java.time.Clock;
import java.util.concurrent.atomic.AtomicReference;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ProfilingPublishControlTest {

    private final Clock clock = mock(Clock.class);

    private final AtomicReference<ProfilingPublishControl.Queues> queues =
            new AtomicReference<>(snapshot(0, 0, 0));

    private final Runnable db = mock(Runnable.class);

    private final ProfilingPublishControl control =
            new ProfilingPublishControl(
                    db,
                    queues::get,
                    () -> true,
                    clock,
                    new SimpleMeterRegistry()
            );

    private static ProfilingPublishControl.Queues snapshot(
            long ready,
            long unacked,
            long resultReady
    ) {
        return new ProfilingPublishControl.Queues(
                new ProfilingPublishControl.Queue(
                        ready, unacked, 1, 200
                ),
                new ProfilingPublishControl.Queue(
                        resultReady, 0, 1, Long.MAX_VALUE
                )
        );
    }

    private void start() {
        assertThat(control.allowedBatch(25)).isZero();

        when(clock.millis()).thenReturn(15_000L);

        assertThat(control.allowedBatch(25)).isEqualTo(25);
    }

    @Test
    @DisplayName("정상 상태를 두 번 확인하고 15초가 지나면 발행을 허용한다")
    void waitsForTwoHealthyChecksAndFifteenSeconds() {
        assertThat(control.allowedBatch(25)).isZero();
        assertThat(control.allowedBatch(25)).isZero();

        when(clock.millis()).thenReturn(14_999L);
        assertThat(control.allowedBatch(25)).isZero();

        when(clock.millis()).thenReturn(15_000L);
        assertThat(control.allowedBatch(25)).isEqualTo(25);
    }

    @Test
    @DisplayName("요청 큐의 남은 용량만큼 발행 배치 크기를 제한한다")
    void limitsBatchToRemainingCapacity() {
        start();
        queues.set(snapshot(195, 8, 0));

        assertThat(control.allowedBatch(25)).isEqualTo(5);
    }

    @Test
    @DisplayName("요청 큐가 가득 차면 미확인 메시지까지 모두 소진되고 복구 조건을 충족할 때까지 발행을 중단한다")
    void fullQueuePausesUntilUnackedAlsoDrains() {
        start();
        queues.set(snapshot(200, 8, 0));

        assertThat(control.allowedBatch(25)).isZero();

        queues.set(snapshot(0, 1, 0));
        assertThat(control.allowedBatch(25)).isZero();

        queues.set(snapshot(0, 0, 0));
        assertThat(control.allowedBatch(25)).isZero();

        when(clock.millis()).thenReturn(30_000L);
        assertThat(control.allowedBatch(25)).isEqualTo(25);
    }

    @Test
    @DisplayName("결과 큐에 메시지가 적체되면 발행을 중단한다")
    void resultBacklogPauses() {
        start();
        queues.set(snapshot(0, 0, 25));

        assertThat(control.allowedBatch(25)).isZero();
    }

    @Test
    @DisplayName("DB 상태 확인에 실패하면 발행을 중단하고 DB 중단 사유를 기록한다")
    void databaseFailurePauses() {
        start();

        doThrow(new IllegalStateException())
                .when(db).run();

        assertThat(control.allowedBatch(25)).isZero();
        assertThat(control.currentReason())
                .isEqualTo(ProfilingPublishControl.Reason.DB);
    }

    @Test
    @DisplayName("큐 관리 정보 조회에 실패하면 발행을 중단하고 MANAGEMENT 중단 사유를 기록한다")
    void managementFailurePauses() {
        var failed = new ProfilingPublishControl(
                () -> {},
                () -> {
                    throw new IllegalStateException();
                },
                () -> true,
                clock,
                new SimpleMeterRegistry()
        );

        assertThat(failed.allowedBatch(25)).isZero();
        assertThat(failed.currentReason())
                .isEqualTo(
                        ProfilingPublishControl.Reason.MANAGEMENT
                );
    }

    @Test
    @DisplayName("결과 컨슈머가 비정상이면 발행을 중단한다")
    void resultConsumerFailurePauses() {
        var failed = new ProfilingPublishControl(
                () -> {},
                queues::get,
                () -> false,
                clock,
                new SimpleMeterRegistry()
        );

        assertThat(failed.allowedBatch(25)).isZero();
    }
}
