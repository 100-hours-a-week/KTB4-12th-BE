package com.gift.gift.domain.product.cache;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.gift.gift.domain.product.repository.ProductRepository;
import com.gift.gift.domain.product.support.ImageUrlProvider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = "spring.jpa.open-in-view=false")
class ProductDetailSingleFlightIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ProductDetailCacheService cacheService;
    @Autowired @Qualifier("productRedisTemplate")
    private StringRedisTemplate redis;
    @MockitoSpyBean private ProductRepository products;
    @MockitoSpyBean private ProductDetailCacheRepository cache;
    @Autowired @Qualifier("productRedissonClient")
    private RedissonClient redissonClient;
    @MockitoBean private ImageUrlProvider imageUrls;

    private Long categoryId;
    private Long productId;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO categories (name, created_at, updated_at)
                VALUES (?, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6))
                """, suffix);
        categoryId = jdbc.queryForObject(
                "SELECT id FROM categories WHERE name = ?", Long.class, suffix);
        jdbc.update("""
                INSERT INTO products
                (category_id, name, brand, description, price, quantity, sales,
                 created_at, updated_at)
                VALUES (?, ?, '브랜드', NULL, 12345, 7, 0,
                        CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6))
                """, categoryId, suffix);
        productId = jdbc.queryForObject(
                "SELECT id FROM products WHERE name = ?", Long.class, suffix);
        redissonClient.getLock("lock:warm-up").isLocked();
    }

    @AfterEach
    void tearDown() {
        reset(products, cache);

        if (productId != null) {
            redis.delete(ProductCacheKeys.detail(productId));
            jdbc.update("DELETE FROM products WHERE id = ?", productId);
        }

        if (categoryId != null) {
            jdbc.update("DELETE FROM categories WHERE id = ?", categoryId);
        }
    }

    @Test
    @DisplayName("캐시 키가 없을 때 동시 요청 20건이 와도 DB 상세 조회는 한 번만 실행되고 락 키가 남지 않는다")
    void concurrentMiss_loadsDatabaseOnceAndReleasesLock() throws Exception {
        doAnswer(call -> {
            Thread.sleep(100);
            return call.callRealMethod();
        }).when(cache).save(any());

        int requestCount = 20;
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(requestCount);

        try {
            List<Future<Long>> futures = new ArrayList<>();

            for (int i = 0; i < requestCount; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return cacheService.getProductDetail(productId).product().productId();
                }));
            }

            ready.await();
            start.countDown();

            for (Future<Long> future : futures) {
                assertThat(future.get(10, TimeUnit.SECONDS)).isEqualTo(productId);
            }
        } finally {
            executor.shutdownNow();
        }

        verify(products, times(1)).findActiveDetail(productId);
        assertThat(redis.hasKey(ProductCacheKeys.detail(productId))).isTrue();
        assertThat(redis.hasKey("lock:" + ProductCacheKeys.detail(productId))).isFalse();
    }
}
