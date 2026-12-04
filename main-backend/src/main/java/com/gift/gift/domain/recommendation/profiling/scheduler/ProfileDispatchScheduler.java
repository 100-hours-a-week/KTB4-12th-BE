package com.gift.gift.domain.recommendation.profiling.scheduler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.gift.gift.domain.recommendation.profiling.service.ProfileDispatchService;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(
        name = {
                "app.ai-profile.scheduling-enabled",
                "app.ai-profile.amqp.enabled"
        },
        havingValue = "true"
)
public class ProfileDispatchScheduler {

    private final ProfileDispatchService profileDispatchService;

    @Scheduled(
            fixedDelayString =
                    "${app.ai-profile.dispatch-interval:PT15S}"
    )
    public void dispatchProfiles() {
        try {
            profileDispatchService.dispatchDueProfiles();
        } catch (RuntimeException exception) {
            log.error(
                    "프로파일링 MQ 작업 준비·발행에 실패했습니다.",
                    exception
            );
        }
    }
}
