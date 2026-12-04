package com.gift.gift.infrastructure.ai.profiling.amqp;

import java.time.Clock;
import java.util.concurrent.ScheduledExecutorService;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class ProfilingResultListenerMetricsTest {

    private final SimpleMessageListenerContainer container = mock(SimpleMessageListenerContainer.class);
    private final RabbitAdmin admin = mock(RabbitAdmin.class);
    private final Runnable probe = mock(Runnable.class);
    private final ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private ProfilingResultListener listener;

    @BeforeEach
    void setUp() {
        doAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        doAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return null;
        }).when(container).stop(any(Runnable.class));
        listener = new ProfilingResultListener(
                container, admin, probe, executor, () -> 30000L, meters, Clock.systemUTC(), 1
        );
    }

    @ParameterizedTest
    @EnumSource(value = ProfilingResultListener.Reason.class,
            names = {"CONFIGURATION", "UNCLASSIFIED", "AUTO_RESUME_LIMIT", "STOP_FAILURE"})
    @DisplayName("자동 회복 불가 중지의 현재 사유만 1로 노출한다")
    void exposesOnlyCurrentPauseReason(ProfilingResultListener.Reason reason) {
        listener.start();
        listener.halt(reason);
        for (ProfilingResultListener.Reason candidate : ProfilingResultListener.Reason.values()) {
            assertThat(pausedValue(candidate)).isEqualTo(candidate == reason ? 1.0 : 0.0);
        }
    }

    @Test
    @DisplayName("재개 후 이전 중지 사유 지표가 해제된다")
    void clearsPreviousPauseReasonAfterResume() {
        listener.start();
        listener.halt(ProfilingResultListener.Reason.CONFIGURATION);
        assertThat(pausedValue(ProfilingResultListener.Reason.CONFIGURATION)).isEqualTo(1.0);
        listener.resume();
        assertThat(pausedValue(ProfilingResultListener.Reason.CONFIGURATION)).isZero();
    }

    @Test
    @DisplayName("종료 후 과거 중지 상태를 현재 장애로 표시하지 않는다")
    void clearsPauseReasonAfterShutdown() {
        listener.start();
        listener.halt(ProfilingResultListener.Reason.CONFIGURATION);
        listener.stop();
        assertThat(pausedValue(ProfilingResultListener.Reason.CONFIGURATION)).isZero();
    }

    @Test
    @DisplayName("수동 중지는 수동 사유로만 표시한다")
    void distinguishesManualPause() {
        listener.start();
        listener.pause();
        assertThat(pausedValue(ProfilingResultListener.Reason.MANUAL)).isEqualTo(1.0);
        assertThat(pausedValue(ProfilingResultListener.Reason.CONFIGURATION)).isZero();
    }

    private double pausedValue(ProfilingResultListener.Reason reason) {
        return meters.get("profiling.result.consumer.paused")
                .tag("reason", reason.name())
                .gauge()
                .value();
    }
}
