package com.meandr.meandrDataServices.service;

import com.meandr.meandrDataServices.model.UserRoute;
import com.meandr.meandrDataServices.repository.RouteRatingRepository;
import com.meandr.meandrDataServices.repository.UserRouteRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Service
@RequiredArgsConstructor
public class RouteCleanupService {

    public static final int MAX_RECENT_PER_USER = 30;

    private final UserRouteRepository userRouteRepository;
    private final RouteRatingRepository routeRatingRepository;

    /** Ratings first (they point at the route), then the routes; the stops go with them through the cascade. */
    @Transactional
    public int deleteRoutes(List<UserRoute> routes) {
        if (routes.isEmpty()) return 0;
        List<Long> ids = routes.stream().map(UserRoute::getId).toList();
        routeRatingRepository.deleteByRouteIdIn(ids);
        userRouteRepository.deleteAll(routes);
        return routes.size();
    }

    @Transactional
    public int cleanupExpired() {
        return deleteRoutes(userRouteRepository.findByIsSavedFalseAndExpiresAtBefore(LocalDateTime.now()));
    }

    @Transactional
    public int cleanupOwnerless() {
        return deleteRoutes(userRouteRepository.findOwnerlessUnsavedBefore(LocalDateTime.now().minusDays(1)));
    }

    /** Keeps a user's newest MAX_RECENT_PER_USER unsaved routes. Saved routes are never touched. */
    @Transactional
    public int trimRecent(String userName) {
        List<UserRoute> recent = userRouteRepository.findByUserNameAndIsSavedFalseOrderByCreatedAtDesc(userName);
        if (recent.size() <= MAX_RECENT_PER_USER) return 0;
        return deleteRoutes(new ArrayList<>(recent.subList(MAX_RECENT_PER_USER, recent.size())));
    }
}