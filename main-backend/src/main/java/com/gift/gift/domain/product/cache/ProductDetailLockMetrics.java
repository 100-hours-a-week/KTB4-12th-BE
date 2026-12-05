package com.gift.gift.domain.product.cache;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

@Component
public class ProductDetailLockMetrics {

    public enum LockResult {
        LEADER("leader"), WAITER_HIT("waiter_hit"), TIMEOUT_HIT("timeout_hit"),
        TIMEOUT_DB("timeout_db"), LOCK_ERROR("lock_error");

        private final String tag;

        LockResult(String tag) {
            this.tag = tag;
        }
    }

    public enum UnlockResult {
        RELEASED("released"), LEASE_EXPIRED("lease_expired"), UNLOCK_ERROR("unlock_error");

        private final String tag;

        UnlockResult(String tag) {
            this.tag = tag;
        }
    }

    private static final Duration[] WAIT_BUCKETS = {
            Duration.ofMillis(10), Duration.ofMillis(50), Duration.ofMillis(100),
            Duration.ofMillis(200), Duration.ofMillis(300), Duration.ofMillis(500),
            Duration.ofSeconds(1), Duration.ofSeconds(2)
    };

    private final MeterRegistry registry;
    private final Map<LockResult, Counter> lockResults = new EnumMap<>(LockResult.class);
    private final Map<UnlockResult, Counter> unlockResults = new EnumMap<>(UnlockResult.class);
    private final Timer waitTimer;
    private final Timer holdTimer;

    public ProductDetailLockMetrics(MeterRegistry registry) {
        this.registry = registry;

        for (LockResult result : LockResult.values()) {
            lockResults.put(result, Counter.builder("gift.product.detail.lock")
                    .description("Product detail single-flight lock outcomes")
                    .tag("result", result.tag)
                    .register(registry));
        }
        for (UnlockResult result : UnlockResult.values()) {
            unlockResults.put(result, Counter.builder("gift.product.detail.lock.unlock")
                    .description("Product detail single-flight lock release outcomes")
                    .tag("result", result.tag)
                    .register(registry));
        }

        waitTimer = Timer.builder("gift.product.detail.lock.wait")
                .description("Time spent in Redisson tryLock")
                .publishPercentileHistogram()
                .serviceLevelObjectives(WAIT_BUCKETS)
                .register(registry);
        holdTimer = Timer.builder("gift.product.detail.lock.hold")
                .description("Time from acquiring to releasing the product detail lock")
                .publishPercentileHistogram()
                .register(registry);
    }

    public Timer.Sample startWait() {
        return Timer.start(registry);
    }

    public void stopWait(Timer.Sample sample) {
        sample.stop(waitTimer);
    }

    public void recordLockResult(LockResult result) {
        lockResults.get(result).increment();
    }

    public Timer.Sample startHold() {
        return Timer.start(registry);
    }

    public void stopHold(Timer.Sample sample) {
        sample.stop(holdTimer);
    }

    public void recordUnlockResult(UnlockResult result) {
        unlockResults.get(result).increment();
    }
}
