package com.gift.gift.domain.product.cache;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SingleFlightCacheLoaderTest {

    private static final String CACHE_KEY = "product:detail:v1:1";
    private static final String LOCK_KEY = "lock:product:detail:v1:1";

    private RLock lock;
    private SingleFlightCacheLoader singleFlight;
    private SimpleMeterRegistry registry;
    private ProductDetailLockMetrics lockMetrics;
    private Supplier<Optional<String>> cachedReader;
    private Supplier<String> databaseLoader;
    private Consumer<String> cacheWriter;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        registry = new SimpleMeterRegistry();
        lockMetrics = new ProductDetailLockMetrics(registry);
        RedissonClient redisson = mock(RedissonClient.class);
        lock = mock(RLock.class);
        when(redisson.getLock(LOCK_KEY)).thenReturn(lock);

        singleFlight = new SingleFlightCacheLoader(
                redisson,
                Duration.ofMillis(300),
                Duration.ofSeconds(5),
                lockMetrics
        );
        cachedReader = mock(Supplier.class);
        databaseLoader = mock(Supplier.class);
        cacheWriter = mock(Consumer.class);
    }

    @Test
    @DisplayName("락을 얻은 뒤 캐시가 이미 채워져 있으면 DB를 조회하지 않고 캐시 값을 반환한다")
    void lockAcquired_cacheFilled_returnsCachedWithoutLoading() throws Exception {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(cachedReader.get()).thenReturn(Optional.of("cached"));

        String result = singleFlight.loadOnce(CACHE_KEY, cachedReader, databaseLoader, cacheWriter);

        assertThat(result).isEqualTo("cached");
        verify(databaseLoader, never()).get();
        verify(cacheWriter, never()).accept(any());
        verify(lock).unlock();
        assertThat(lockCount("waiter_hit")).isEqualTo(1);
        assertThat(unlockCount("released")).isEqualTo(1);
        assertThat(waitTimerCount()).isEqualTo(1);
        assertThat(holdTimerCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("락을 얻고 캐시도 비어 있으면 DB를 한 번 조회하고 캐시에 저장한 뒤 락을 해제한다")
    void lockAcquired_cacheEmpty_loadsOnceAndWrites() throws Exception {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(cachedReader.get()).thenReturn(Optional.empty());
        when(databaseLoader.get()).thenReturn("loaded");

        String result = singleFlight.loadOnce(CACHE_KEY, cachedReader, databaseLoader, cacheWriter);

        assertThat(result).isEqualTo("loaded");
        verify(databaseLoader, times(1)).get();
        verify(cacheWriter).accept("loaded");
        verify(lock).unlock();
        assertThat(lockCount("leader")).isEqualTo(1);
        assertThat(unlockCount("released")).isEqualTo(1);
        assertThat(waitTimerCount()).isEqualTo(1);
        assertThat(holdTimerCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("락 대기 시간이 지나도 캐시가 이미 채워졌으면 DB를 조회하지 않고 캐시 값을 반환한다")
    void lockWaitTimeout_cacheFilled_returnsCachedWithoutLoading() throws Exception {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(false);
        when(cachedReader.get()).thenReturn(Optional.of("cached"));

        String result = singleFlight.loadOnce(CACHE_KEY, cachedReader, databaseLoader, cacheWriter);

        assertThat(result).isEqualTo("cached");
        verify(databaseLoader, never()).get();
        verify(cacheWriter, never()).accept(any());
        verify(lock, never()).unlock();
        assertThat(lockCount("timeout_hit")).isEqualTo(1);
        assertThat(unlockCount("released")).isZero();
        assertThat(waitTimerCount()).isEqualTo(1);
        assertThat(holdTimerCount()).isZero();
    }

    @Test
    @DisplayName("락 대기 시간이 지나고 캐시도 비어 있으면 DB를 직접 조회하되 캐시에는 저장하지 않는다")
    void lockWaitTimeout_cacheEmpty_loadsWithoutWriting() throws Exception {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(false);
        when(cachedReader.get()).thenReturn(Optional.empty());
        when(databaseLoader.get()).thenReturn("loaded");

        String result = singleFlight.loadOnce(CACHE_KEY, cachedReader, databaseLoader, cacheWriter);

        assertThat(result).isEqualTo("loaded");
        verify(cacheWriter, never()).accept(any());
        verify(lock, never()).unlock();
        assertThat(lockCount("timeout_db")).isEqualTo(1);
        assertThat(waitTimerCount()).isEqualTo(1);
        assertThat(holdTimerCount()).isZero();
    }

    @Test
    @DisplayName("락 획득 중 Redis 오류가 나면 캐시를 다시 읽지 않고 DB를 직접 조회한다")
    void lockFailure_loadsDirectlyWithoutReReadingCache() throws Exception {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class)))
                .thenThrow(new RedisException("Redis unavailable"));
        when(databaseLoader.get()).thenReturn("loaded");

        String result = singleFlight.loadOnce(CACHE_KEY, cachedReader, databaseLoader, cacheWriter);

        assertThat(result).isEqualTo("loaded");
        verify(cachedReader, never()).get();
        verify(cacheWriter, never()).accept(any());
        assertThat(lockCount("lock_error")).isEqualTo(1);
        assertThat(waitTimerCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("락 대기 중 인터럽트가 발생하면 인터럽트 상태를 복원하고 DB를 직접 조회한다")
    void interrupted_restoresFlagAndLoadsDirectly() throws Exception {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class)))
                .thenThrow(new InterruptedException());
        when(databaseLoader.get()).thenReturn("loaded");

        try {
            String result = singleFlight.loadOnce(CACHE_KEY, cachedReader, databaseLoader, cacheWriter);

            assertThat(result).isEqualTo("loaded");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verify(cacheWriter, never()).accept(any());
            assertThat(lockCount("lock_error")).isEqualTo(1);
            assertThat(waitTimerCount()).isEqualTo(1);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("DB 조회가 실패하면 예외를 그대로 전달하고 락은 해제한다")
    void databaseLoadFailure_releasesLockAndPropagates() throws Exception {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(cachedReader.get()).thenReturn(Optional.empty());
        IllegalStateException failure = new IllegalStateException("db failure");
        when(databaseLoader.get()).thenThrow(failure);

        assertThatThrownBy(() ->
                singleFlight.loadOnce(CACHE_KEY, cachedReader, databaseLoader, cacheWriter))
                .isSameAs(failure);

        verify(cacheWriter, never()).accept(any());
        verify(lock).unlock();
    }

    @Test
    @DisplayName("락 유지 시간이 먼저 끝나 해제가 실패해도 로더 결과를 그대로 반환한다")
    void leaseExpired_unlockFailureDoesNotHideResult() throws Exception {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(cachedReader.get()).thenReturn(Optional.empty());
        when(databaseLoader.get()).thenReturn("loaded");
        doThrow(new IllegalMonitorStateException()).when(lock).unlock();

        String result = singleFlight.loadOnce(CACHE_KEY, cachedReader, databaseLoader, cacheWriter);

        assertThat(result).isEqualTo("loaded");
        verify(cacheWriter).accept("loaded");
        assertThat(lockCount("leader")).isEqualTo(1);
        assertThat(unlockCount("lease_expired")).isEqualTo(1);
        assertThat(unlockCount("released")).isZero();
        assertThat(waitTimerCount()).isEqualTo(1);
        assertThat(holdTimerCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("락 대기 시간 또는 유지 시간이 0 이하이면 생성할 수 없다")
    void nonPositiveDurations_areRejected() {
        RedissonClient redisson = mock(RedissonClient.class);

        assertThatThrownBy(() -> new SingleFlightCacheLoader(
                redisson, Duration.ZERO, Duration.ofSeconds(5), lockMetrics))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SingleFlightCacheLoader(
                redisson, Duration.ofMillis(300), Duration.ofSeconds(-1), lockMetrics))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("락 결과 카운터와 대기·유지 타이머를 초기값 0으로 등록한다")
    void lockMetrics_registersMetersBeforeFirstUse() {
        for (String result : List.of("leader", "waiter_hit", "timeout_hit", "timeout_db", "lock_error")) {
            assertThat(lockCount(result)).isZero();
        }
        for (String result : List.of("released", "lease_expired", "unlock_error")) {
            assertThat(unlockCount(result)).isZero();
        }

        assertThat(waitTimerCount()).isZero();
        assertThat(holdTimerCount()).isZero();
        assertThat(registry.get("gift.product.detail.lock.wait").timer().max(TimeUnit.MILLISECONDS))
                .isZero();
        assertThat(registry.get("gift.product.detail.lock.hold").timer().max(TimeUnit.MILLISECONDS))
                .isZero();
    }

    @Test
    @DisplayName("일반 락 해제 예외를 unlock_error로 한 번 기록하고 로더 결과는 반환한다")
    void unlockError_isRecordedWithoutHidingLoadedValue() throws Exception {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(cachedReader.get()).thenReturn(Optional.empty());
        when(databaseLoader.get()).thenReturn("loaded");
        doThrow(new IllegalStateException("unlock failure")).when(lock).unlock();

        String result = singleFlight.loadOnce(CACHE_KEY, cachedReader, databaseLoader, cacheWriter);

        assertThat(result).isEqualTo("loaded");
        assertThat(lockCount("leader")).isEqualTo(1);
        assertThat(unlockCount("unlock_error")).isEqualTo(1);
        assertThat(unlockCount("released")).isZero();
        assertThat(waitTimerCount()).isEqualTo(1);
        assertThat(holdTimerCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("같은 키에 동시 요청 20건이 경쟁해도 DB 조회는 한 번만 실행된다")
    void concurrentRequests_loadOnlyOnce() throws Exception {
        ReentrantLock sharedLock = new ReentrantLock();
        RLock concurrentLock = mock(RLock.class);
        when(concurrentLock.tryLock(anyLong(), anyLong(), any(TimeUnit.class)))
                .thenAnswer(call -> sharedLock.tryLock((Long) call.getArgument(0), TimeUnit.MILLISECONDS));
        doAnswer(call -> {
            sharedLock.unlock();
            return null;
        }).when(concurrentLock).unlock();
        RedissonClient redisson = mock(RedissonClient.class);
        when(redisson.getLock(LOCK_KEY)).thenReturn(concurrentLock);
        SingleFlightCacheLoader concurrentLoader = new SingleFlightCacheLoader(
                redisson,
                Duration.ofSeconds(3),
                Duration.ofSeconds(5),
                lockMetrics
        );

        AtomicReference<String> cachedValue = new AtomicReference<>();
        AtomicInteger databaseLoads = new AtomicInteger();
        int requestCount = 20;
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(requestCount);

        try {
            List<Future<String>> futures = new ArrayList<>();

            for (int i = 0; i < requestCount; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return concurrentLoader.loadOnce(
                            CACHE_KEY,
                            () -> Optional.ofNullable(cachedValue.get()),
                            () -> {
                                databaseLoads.incrementAndGet();
                                pause(100);
                                return "loaded";
                            },
                            cachedValue::set
                    );
                }));
            }

            ready.await();
            start.countDown();

            for (Future<String> future : futures) {
                assertThat(future.get(5, TimeUnit.SECONDS)).isEqualTo("loaded");
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(databaseLoads).hasValue(1);
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    private double lockCount(String result) {
        return registry.get("gift.product.detail.lock").tag("result", result).counter().count();
    }

    private double unlockCount(String result) {
        return registry.get("gift.product.detail.lock.unlock").tag("result", result).counter().count();
    }

    private long waitTimerCount() {
        return registry.get("gift.product.detail.lock.wait").timer().count();
    }

    private long holdTimerCount() {
        return registry.get("gift.product.detail.lock.hold").timer().count();
    }
}
