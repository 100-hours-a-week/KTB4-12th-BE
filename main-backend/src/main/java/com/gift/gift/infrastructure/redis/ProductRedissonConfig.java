package com.gift.gift.infrastructure.redis;

import java.time.Duration;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.redisson.config.ReadMode;
import org.redisson.config.SentinelServersConfig;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

@Configuration
public class ProductRedissonConfig {

    private static final String REDIS_SCHEME = "redis://";

    @Bean(name = "productRedissonClient", destroyMethod = "shutdown")
    public RedissonClient productRedissonClient(
            @Value("${app.redis.product.host}") String host,
            @Value("${app.redis.product.port}") int port,
            @Value("${app.redis.product.password:}") String password,
            @Value("${app.redis.product.command-timeout:2s}") Duration commandTimeout,
            @Value("${app.redis.product.connect-timeout:2s}") Duration connectTimeout,
            @Value("${app.redis.product.sentinel.enabled:false}") boolean sentinelEnabled,
            @Value("${app.redis.product.sentinel.master:}") String sentinelMaster,
            @Value("${app.redis.product.sentinel.nodes:}") String sentinelNodes,
            @Value("${app.redis.product.sentinel.password:}") String sentinelPassword
    ) {
        int commandTimeoutMillis = Math.toIntExact(commandTimeout.toMillis());
        int connectTimeoutMillis = Math.toIntExact(connectTimeout.toMillis());
        String redisPassword = StringUtils.hasText(password) ? password : null;

        Config config = new Config();
        config.setLazyInitialization(true);

        if (sentinelEnabled) {
            Assert.hasText(sentinelMaster, "Redis Sentinel master 설정이 필요합니다.");
            Assert.hasText(sentinelNodes, "Redis Sentinel nodes 설정이 필요합니다.");

            SentinelServersConfig sentinelConfig = config.useSentinelServers()
                    .setMasterName(sentinelMaster.trim())
                    .setReadMode(ReadMode.MASTER)
                    .setPassword(redisPassword)
                    .setSentinelPassword(StringUtils.hasText(sentinelPassword) ? sentinelPassword : null)
                    .setTimeout(commandTimeoutMillis)
                    .setConnectTimeout(connectTimeoutMillis)
                    .setRetryAttempts(0);

            for (String node : sentinelNodes.split(",")) {
                sentinelConfig.addSentinelAddress(REDIS_SCHEME + node.trim());
            }
        } else {
            config.useSingleServer()
                    .setAddress(REDIS_SCHEME + host + ":" + port)
                    .setPassword(redisPassword)
                    .setTimeout(commandTimeoutMillis)
                    .setConnectTimeout(connectTimeoutMillis)
                    .setRetryAttempts(0);
        }

        return Redisson.create(config);
    }
}
