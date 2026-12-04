package com.gift.gift.domain.recommendation.profiling.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class ProfilingPublishPolicyTest {

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    @DisplayName("최대 시도 횟수 미만이면 발행 예산이 남는다")
    void allowsRemainingAttempts(int attempts) {
        assertThat(
                ProfilingPublishPolicy.exhausted(attempts)
        ).isFalse();
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 4})
    @DisplayName("최초 시도 포함 3회부터 발행 예산을 소진한다")
    void exhaustsAtThirdAttempt(int attempts) {
        assertThat(
                ProfilingPublishPolicy.exhausted(attempts)
        ).isTrue();
    }

    @Test
    @DisplayName("재시도 지연은 1분·2분의 ±20% 범위를 유지한다")
    void retryDelay_staysWithinJitterBounds() {
        for (int i = 0; i < 100; i++) {
            assertThat(
                    ProfilingPublishPolicy.retryDelayMillis(1)
            ).isBetween(48_000L, 72_000L);

            assertThat(
                    ProfilingPublishPolicy.retryDelayMillis(2)
            ).isBetween(96_000L, 144_000L);
        }
    }
}
