package com.gift.gift.domain.product.cache;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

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

    public SingleFlightCacheLoader(
            @Qualifier("productRedissonClient") RedissonClient redissonClient,
            @Value("${app.redis.product.single-flight.wait-time:300ms}") Duration waitTime,
            @Value("${app.redis.product.single-flight.lease-time:5s}") Duration leaseTime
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
    }

    public <T> T loadOnce(
            String cacheKey,
            Supplier<Optional<T>> cachedReader,
            Supplier<T> loader,
            Consumer<T> cacheWriter
    ) {
        RLock lock = redissonClient.getLock(LOCK_KEY_PREFIX + cacheKey);
        boolean acquired;

        try {
            acquired = lock.tryLock(waitMillis, leaseMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            log.warn("락 대기 중 인터럽트가 발생했습니다. DB로 직접 조회합니다. cacheKey={}", cacheKey);
            return loader.get();
        } catch (RuntimeException exception) {
            log.warn("분산 락 획득에 실패했습니다. DB로 직접 조회합니다. cacheKey={}", cacheKey, exception);
            return loader.get();
        }

        if (!acquired) {
            return cachedReader.get().orElseGet(loader);
        }

        try {
            Optional<T> cached = cachedReader.get();

            if (cached.isPresent()) {
                return cached.get();
            }

            T loaded = loader.get();
            cacheWriter.accept(loaded);

            return loaded;
        } finally {
            unlock(lock, cacheKey);
        }
    }

    private void unlock(RLock lock, String cacheKey) {
        try {
            lock.unlock();
        } catch (IllegalMonitorStateException exception) {
            log.warn("락 유지 시간이 먼저 끝나 이미 해제된 락입니다. cacheKey={}", cacheKey);
        } catch (RuntimeException exception) {
            log.warn("분산 락 해제에 실패했습니다. cacheKey={}", cacheKey, exception);
        }
    }
}
