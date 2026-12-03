package com.gift.gift.infrastructure.ai.profiling.amqp;

import java.time.Clock;

import javax.sql.DataSource;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.gift.gift.global.messaging.RabbitManagementProperties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ProfilingPublishControlConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ProfilingPublishControl.class);

    @Test
    @DisplayName("발행 제어 기본 OFF이면 관리 API 접속 설정을 요구하지 않는다")
    void disabledDoesNotRequireDependencies() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(ProfilingPublishControl.class);
            assertThat(context).doesNotHaveBean(RabbitManagementProperties.class);
        });
    }

    private ApplicationContextRunner enabled() {
        return runner.withPropertyValues(
                        "app.ai-profile.publish-control.enabled=true",
                        "app.ai-profile.amqp.enabled=true",
                        "app.ai-profile.result-consumer.enabled=true",
                        "app.rabbitmq.management.url=http://127.0.0.1:15672",
                        "app.rabbitmq.management.username=reader",
                        "app.rabbitmq.management.password=test-password")
                .withBean(DataSource.class, () -> mock(DataSource.class))
                .withBean("rabbitConnectionFactory", CachingConnectionFactory.class,
                        CachingConnectionFactory::new)
                .withBean(ProfilingPublisherState.class, () -> mock(ProfilingPublisherState.class))
                .withBean(Clock.class, Clock::systemUTC)
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new);
    }

    @Test
    @DisplayName("제어 ON에서 실제 구성으로 관리 클라이언트·결과 소비 의존성을 연결한다")
    void enabledWiresProductionConstructor() {
        enabled().withBean(ProfilingResultListener.class, () -> mock(ProfilingResultListener.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(ProfilingPublishControl.class);
                    assertThat(context).hasBean("rabbitManagementRestClient");
                });
    }

    @Test
    @DisplayName("제어 ON인데 결과 소비자가 없으면 제어 없이 실행하지 않고 기동을 실패시킨다")
    void enabledRequiresResultConsumer() {
        enabled().run(context -> assertThat(context).hasFailed());
    }
}
