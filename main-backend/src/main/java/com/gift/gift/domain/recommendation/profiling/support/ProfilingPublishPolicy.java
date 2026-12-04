package com.gift.gift.domain.recommendation.profiling.support;

import java.util.concurrent.ThreadLocalRandom;

public final class ProfilingPublishPolicy {

    public static final int MAX_ATTEMPTS = 3;
    public static final int CLAIM_SECONDS = 120;

    private ProfilingPublishPolicy() {
    }

    public static boolean exhausted(int attempts) {
        return attempts >= MAX_ATTEMPTS;
    }

    public static long retryDelayMillis(int attempts) {
        // 1회 실패 후 1분, 2회 실패 후 2분.
        long baseMillis = Math.min(
                300_000L,
                60_000L * (1L << Math.min(
                        Math.max(attempts - 1, 0),
                        2
                ))
        );

        double jitter = ThreadLocalRandom.current()
                .nextDouble(0.8, 1.2);

        return Math.round(baseMillis * jitter);
    }
}
