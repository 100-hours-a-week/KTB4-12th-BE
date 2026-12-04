package com.gift.gift.domain.product.cache;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class SingleFlightCacheLoader {

    private static final String LOCK_KEY_PREFIX = "lock:";

    private final RedissonClient redissonClient;
    private final long waitMillis;
    private final long leaseMillis;
    private final ProductDetailLockMetrics lockMetrics;

    public SingleFlightCacheLoader(
            @Qualifier("productRedissonClient") RedissonClient redissonClient,
            @Value("${app.redis.product.single-flight.wait-time:300ms}") Duration waitTime,
            @Value("${app.redis.product.single-flight.lease-time:5s}") Duration leaseTime,
            ProductDetailLockMetrics lockMetrics
    ) {
        if (waitTime == null || waitTime.isZero() || waitTime.isNegative()) {
            throw new IllegalArgumentException("락 대기 시간은 0보다 커야 합니다.");
        }

        if (leaseTime == null || leaseTime.isZero() || leaseTime.isNegative()) {
            throw new IllegalArgumentException("락 유지 시간은 0보다 커야 합니다.");
        }

        this.redissonClient = redissonClient;
        this.waitMillis = waitTime.toMillis();
        this.leaseMillis = leaseTime.toMillis();
        this.lockMetrics = lockMetrics;
    }

    public <T> T loadOnce(
            String cacheKey,
            Supplier<Optional<T>> cachedReader,
            Supplier<T> loader,
            Consumer<T> cacheWriter
    ) {
        RLock lock = redissonClient.getLock(LOCK_KEY_PREFIX + cacheKey);
        boolean acquired;
        Timer.Sample waitSample = lockMetrics.startWait();

        try {
            acquired = lock.tryLock(waitMillis, leaseMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            lockMetrics.stopWait(waitSample);
            lockMetrics.recordLockResult(ProductDetailLockMetrics.LockResult.LOCK_ERROR);
            Thread.currentThread().interrupt();
            log.warn("락 대기 중 인터럽트가 발생했습니다. DB로 직접 조회합니다. cacheKey={}", cacheKey);
            return loader.get();
        } catch (RuntimeException exception) {
            lockMetrics.stopWait(waitSample);
            lockMetrics.recordLockResult(ProductDetailLockMetrics.LockResult.LOCK_ERROR);
            log.warn("분산 락 획득에 실패했습니다. DB로 직접 조회합니다. cacheKey={}", cacheKey, exception);
            return loader.get();
        }
        lockMetrics.stopWait(waitSample);

        if (!acquired) {
            Optional<T> cached = cachedReader.get();

            if (cached.isPresent()) {
                lockMetrics.recordLockResult(ProductDetailLockMetrics.LockResult.TIMEOUT_HIT);
                return cached.get();
            }

            lockMetrics.recordLockResult(ProductDetailLockMetrics.LockResult.TIMEOUT_DB);
            return loader.get();
        }

        Timer.Sample holdSample = lockMetrics.startHold();
        try {
            Optional<T> cached = cachedReader.get();

            if (cached.isPresent()) {
                lockMetrics.recordLockResult(ProductDetailLockMetrics.LockResult.WAITER_HIT);
                return cached.get();
            }

            lockMetrics.recordLockResult(ProductDetailLockMetrics.LockResult.LEADER);
            T loaded = loader.get();
            cacheWriter.accept(loaded);

            return loaded;
        } finally {
            unlock(lock, cacheKey, holdSample);
        }
    }

    private void unlock(RLock lock, String cacheKey, Timer.Sample holdSample) {
        try {
            lock.unlock();
        } catch (IllegalMonitorStateException exception) {
            lockMetrics.stopHold(holdSample);
            lockMetrics.recordUnlockResult(ProductDetailLockMetrics.UnlockResult.LEASE_EXPIRED);
            log.warn("락 유지 시간이 먼저 끝나 이미 해제된 락입니다. cacheKey={}", cacheKey);
            return;
        } catch (RuntimeException exception) {
            lockMetrics.stopHold(holdSample);
            lockMetrics.recordUnlockResult(ProductDetailLockMetrics.UnlockResult.UNLOCK_ERROR);
            log.warn("분산 락 해제에 실패했습니다. cacheKey={}", cacheKey, exception);
            return;
        }
        lockMetrics.stopHold(holdSample);
        lockMetrics.recordUnlockResult(ProductDetailLockMetrics.UnlockResult.RELEASED);
    }
}
