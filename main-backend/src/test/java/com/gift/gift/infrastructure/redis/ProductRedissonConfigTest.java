package com.gift.gift.infrastructure.redis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class ProductRedissonConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(context -> context.getBeanFactory()
                    .setConversionService(ApplicationConversionService.getSharedInstance()))
            .withUserConfiguration(ProductRedissonConfig.class)
            .withPropertyValues(
                    "app.redis.product.host=product.invalid",
                    "app.redis.product.port=6380",
                    "app.redis.product.password=product-data-test-password"
            );

    @Test
    @DisplayName("Sentinel 설정이 없으면 접속 없이 단일 서버 Redisson 클라이언트를 만든다")
    void defaultsToSingleServerWithoutConnecting() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            RedissonClient client = context.getBean("productRedissonClient", RedissonClient.class);
            assertThat(client.isShutdown()).isFalse();
        });
    }

    @Test
    @DisplayName("Sentinel master와 nodes가 모두 있으면 Sentinel 클라이언트를 만든다")
    void createsClientWhenSentinelConfigured() {
        runner.withPropertyValues(
                "app.redis.product.sentinel.enabled=true",
                "app.redis.product.sentinel.master=redis-product",
                "app.redis.product.sentinel.nodes=sentinel-0.invalid:26379,sentinel-1.invalid:26379"
        ).run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("Sentinel이 켜졌는데 master가 없으면 기동을 거부한다")
    void rejectsSentinelWithoutMaster() {
        runner.withPropertyValues(
                "app.redis.product.sentinel.enabled=true",
                "app.redis.product.sentinel.nodes=sentinel-0.invalid:26379"
        ).run(context -> assertThat(context).getFailure()
                .hasMessageContaining("Sentinel master"));
    }

    @Test
    @DisplayName("Sentinel이 켜졌는데 nodes가 없으면 기동을 거부한다")
    void rejectsSentinelWithoutNodes() {
        runner.withPropertyValues(
                "app.redis.product.sentinel.enabled=true",
                "app.redis.product.sentinel.master=redis-product"
        ).run(context -> assertThat(context).getFailure()
                .hasMessageContaining("Sentinel nodes"));
    }
}
