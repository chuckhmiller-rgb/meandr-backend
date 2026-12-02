
package com.meandr.meandrDataServices.scheduler;

import com.meandr.meandrDataServices.model.UserRoute;
import com.meandr.meandrDataServices.repository.UserRouteRepository;
import com.meandr.meandrDataServices.service.RouteCleanupService;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.LocalDateTime;
import java.util.List;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
@RequiredArgsConstructor
public class RouteCleanupScheduler {

    private final UserRouteRepository userRouteRepository;
    private final RouteCleanupService cleanupService;

    @Scheduled(cron = "0 0 2 * * *") // daily at 2am
    public void cleanupExpiredRoutes() {
        int expired = cleanupService.cleanupExpired();
        int ownerless = cleanupService.cleanupOwnerless();
        int trimmed = 0;
        for (String userName : userRouteRepository.findUserNamesWithUnsavedRoutes()) {
            trimmed += cleanupService.trimRecent(userName);
        }
        log.info("RouteCleanup: removed {} expired, {} ownerless, {} over-cap unsaved routes", expired, ownerless, trimmed);
    }

    @Scheduled(cron = "0 5 2 * * *") // daily at 2:05am
    public void hardDeleteOldRoutes() {
        LocalDateTime cutoff = LocalDateTime.now().minusDays(90);
        int softDeleted = cleanupService.deleteRoutes(userRouteRepository.findSoftDeletedBefore(cutoff));
        int oldRecent = cleanupService.deleteRoutes(userRouteRepository.findByIsSavedFalseAndCreatedAtBefore(cutoff));
        log.info("RouteCleanup: hard deleted {} soft-deleted and {} old recent routes older than 90 days", softDeleted, oldRecent);
    }
}