package com.meandr.meandrDataServices.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meandr.meandrDataServices.dto.SaveRouteRequestDto;
import com.meandr.meandrDataServices.dto.SaveRouteRequestDto.StopDto;
import com.meandr.meandrDataServices.dto.UpdateRouteRequestDto;
import com.meandr.meandrDataServices.dto.UserRouteSummaryDto;
import com.meandr.meandrDataServices.model.RouteStop;
import com.meandr.meandrDataServices.model.UserRoute;
import com.meandr.meandrDataServices.model.Users;
import com.meandr.meandrDataServices.repository.UserRouteRepository;
import com.meandr.meandrDataServices.security.CurrentUserResolver;
import com.meandr.meandrDataServices.security.TierPolicy;
import com.meandr.meandrDataServices.service.RouteCleanupService;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/user-routes")
@RequiredArgsConstructor
@Slf4j
// @CrossOrigin(origins = "https://meandr-app.vercel.app")
public class UserRouteController {

    private final UserRouteRepository userRouteRepository;

    private static final int MAX_STOPS_PER_ROUTE = 100;

    private final CurrentUserResolver currentUserResolver;

    private final TierPolicy tierPolicy;

    private final RouteCleanupService routeCleanupService;

    @Value("${app.sample-route-id}")
    private long sampleRouteId;

    private final ObjectMapper objectMapper;

    // For endpoints with a username in the path: the path must be the caller's own.
    private Users requireSelf(String authHeader, String userName) {
        Users caller = currentUserResolver.from(authHeader);
        if (!caller.getUsername().equals(userName)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return caller;
    }

    // For endpoints with a route id: the route must belong to the caller.
    // A route that belongs to someone else answers 404, so ids can't be probed.
    private UserRoute ownedRoute(Long id, Users caller) {
        UserRoute route = userRouteRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!caller.getUsername().equals(route.getUserName())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return route;
    }

    // Answers 403 with a machine-readable body when the caller is already at their tier's saved-route limit.
    private ResponseEntity<Map<String, Object>> savedLimitResponse(Users caller) {
        int cap = tierPolicy.maxSavedRoutes(caller);
        long saved = userRouteRepository.countByUserNameAndIsSavedTrueAndDeletedFalse(caller.getUsername());
        if (saved < cap) {
            return null;
        }
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                "error", "SAVED_ROUTE_LIMIT",
                "limit", cap,
                "message", "You've reached your limit of " + cap + " saved routes. Upgrade to save more."));
    }

    private static String defaultRouteName(String routeType, String origin, String destination) {
        boolean custom = "customroute".equals(routeType) || "custom".equals(routeType);
        return (custom ? "[Custom route] " : "[Auto route] ") + origin + " → " + destination;
    }

    // Save a new route (temporary by default)
    @PostMapping
    public ResponseEntity<UserRoute> saveRoute(
            @RequestBody SaveRouteRequestDto request,
            @RequestHeader(value = "Authorization", required = false) String authHeader)
            throws JsonProcessingException {

        Users caller = currentUserResolver.from(authHeader);
        if (request.getStops() != null && request.getStops().size() > MAX_STOPS_PER_ROUTE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Too many stops");
        }
        String routeType = request.getRouteType() != null ? request.getRouteType() : "autoroute";
        String routeName = (request.getRouteName() != null && !request.getRouteName().isBlank())
                ? request.getRouteName()
                : defaultRouteName(routeType, request.getOriginName(), request.getDestinationName());
        UserRoute route = UserRoute.builder()
                .userName(caller.getUsername())
                .routeName(routeName)
                .routeType(routeType)
                .originName(request.getOriginName())
                .destinationName(request.getDestinationName())
                .originLat(request.getOriginLat())
                .originLng(request.getOriginLng())
                .destLat(request.getDestLat())
                .destLng(request.getDestLng())
                .masterPolyline(request.getMasterPolyline())
                .baseTripMins(request.getBaseTripMins())
                .addedMins(request.getAddedMins())
                .budgetUtilization(request.getBudgetUtilization())
                .mf(request.getMf())
                .avoidHighways(request.getAvoidHighways())
                .avoidTolls(request.getAvoidTolls())
                .excludeOrigin(request.getExcludeOrigin())
                .excludeDest(request.getExcludeDest())
                .entityPreferences(request.getEntityPreferences() != null
                        ? new ObjectMapper().writeValueAsString(request.getEntityPreferences())
                        : null)
                .rejectedStops(request.getRejectedStops() != null
                        ? new ObjectMapper().writeValueAsString(request.getRejectedStops())
                        : null)
                .restStopZones(request.getRestStopZones() != null
                        ? new ObjectMapper().writeValueAsString(request.getRestStopZones())
                        : null)
                .restStopCadence(request.getRestStopCadence())
                .includeKeywords(request.getIncludeKeywords() != null
                        ? new ObjectMapper().writeValueAsString(request.getIncludeKeywords())
                        : null)
                .excludeKeywords(request.getExcludeKeywords() != null
                        ? new ObjectMapper().writeValueAsString(request.getExcludeKeywords())
                        : null)
                .isSaved(false)
                .build();

        // Add stops
        if (request.getStops() != null) {
            List<RouteStop> stops = IntStream.range(0, request.getStops().size())
                    .mapToObj(i -> {
                        SaveRouteRequestDto.StopDto s = request.getStops().get(i);
                        RouteStop stop = new RouteStop();
                        stop.setStopOrder(i);
                        stop.setPlaceId(s.getPlaceId());
                        stop.setPlaceName(s.getPlaceName());
                        stop.setPlaceAddress(s.getPlaceAddress());
                        stop.setPlaceLat(s.getPlaceLat());
                        stop.setPlaceLon(s.getPlaceLon());
                        stop.setEntityType(s.getEntityType());
                        stop.setDetourMins(s.getDetourMins());
                        stop.setRating(s.getRating());
                        stop.setDistFromStart(s.getDistFromStart());
                        stop.setIsRestZoneAddition(s.getIsRestZoneAddition());
                        stop.setOverlayKind(s.getOverlayKind());
                        stop.setIsManuallyAdded(s.getIsManuallyAdded());
                        stop.setReviewsTotal(s.getReviewsTotal());
                        stop.setOpeningHoursJson(s.getOpeningHoursJson());
                        stop.setEvChargeOptions(s.getEvChargeOptions());
                        stop.setUtcOffsetMinutes(s.getUtcOffsetMinutes());
                        stop.setGooglePhoto(s.getGooglePhoto());
                        stop.setNationalPhoneNumber(s.getNationalPhoneNumber());
                        stop.setInternationalPhoneNumber(s.getInternationalPhoneNumber());
                        stop.setScore(s.getScore());
                        stop.setRoute(route);
                        return stop;
                    })
                    .toList();
            route.setStops(stops);
        }

        UserRoute saved = userRouteRepository.save(route);
        log.info("Saved route {} for user {}", saved.getId(), saved.getUserName());
        // Rolling recent list: keep this tier's newest N unsaved routes, drop the oldest.
        int dropped = routeCleanupService.trimRecent(caller.getUsername(), tierPolicy.maxRecentRoutes(caller));
        if (dropped > 0) {
            log.info("Dropped {} oldest recent route(s) for user {}", dropped, caller.getUsername());
        }
        return ResponseEntity.ok(saved);
    }

    @GetMapping("/sample")
    public ResponseEntity<?> getSampleRoute() {
        return userRouteRepository.findById(sampleRouteId)
                .<ResponseEntity<?>>map(route -> {
                    Map<String, Object> body = objectMapper.convertValue(route,
                            new TypeReference<Map<String, Object>>() {
                            });
                    body.remove("userName"); // guests must not see who owns the sample
                    return ResponseEntity.ok(body);
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{userName}/summary")
    public ResponseEntity<List<UserRouteSummaryDto>> getRouteSummaries(
            @PathVariable String userName,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        requireSelf(authHeader, userName);
        List<UserRoute> routes = userRouteRepository.findByUserNameAndDeletedFalseOrderByCreatedAtDesc(userName);
        List<UserRouteSummaryDto> summaries = routes.stream().map(r -> UserRouteSummaryDto.builder()
                .id(r.getId())
                .routeName(r.getRouteName())
                .originName(r.getOriginName())
                .destinationName(r.getDestinationName())
                .baseTripMins(r.getBaseTripMins())
                .addedMins(r.getAddedMins())
                .isSaved(r.getIsSaved())
                .createdAt(r.getCreatedAt())
                .expiresAt(r.getExpiresAt())
                .stopCount(r.getStops() != null ? (int) r.getStops().stream().filter(s -> s.getOverlayKind() == null).count() : 0)
                .build())
                .collect(Collectors.toList());
        return ResponseEntity.ok(summaries);
    }

    // Get all routes for a user (recent + saved)
    @GetMapping("/{userName}")
    public ResponseEntity<?> getRoutes(@PathVariable String userName,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        requireSelf(authHeader, userName);
        return ResponseEntity.ok(userRouteRepository.findByUserNameAndDeletedFalseOrderByCreatedAtDesc(userName));
    }

    // Get only saved routes
    @GetMapping("/{userName}/saved")
    public ResponseEntity<List<UserRoute>> getSavedRoutes(@PathVariable String userName,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        requireSelf(authHeader, userName);
        return ResponseEntity.ok(userRouteRepository.findByUserNameAndIsSavedTrueAndDeletedFalseOrderByCreatedAtDesc(userName));
    }

    @GetMapping("/route/{id}")
    public ResponseEntity<UserRoute> getRoute(
            @PathVariable Long id,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        Users caller = currentUserResolver.from(authHeader);
        return ResponseEntity.ok(ownedRoute(id, caller));
    }

    @PatchMapping("/{id}/save")
    public ResponseEntity<?> promoteToSaved(
            @PathVariable Long id,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody Map<String, String> body) {
        Users caller = currentUserResolver.from(authHeader);
        UserRoute route = ownedRoute(id, caller);
        // Renaming a route that is already saved doesn't add to the count.
        if (!Boolean.TRUE.equals(route.getIsSaved())) {
            ResponseEntity<Map<String, Object>> over = savedLimitResponse(caller);
            if (over != null) {
                return over;
            }
        }
        route.setIsSaved(true);
        route.setExpiresAt(null);
        if (body.containsKey("routeName")) {
            route.setRouteName(body.get("routeName"));
        }
        return ResponseEntity.ok(userRouteRepository.save(route));
    }

    // Make a second saved route from an existing one, with a new name.
    @PostMapping("/{id}/copy")
    @Transactional
    public ResponseEntity<?> copyRoute(
            @PathVariable Long id,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody Map<String, String> body) {
        Users caller = currentUserResolver.from(authHeader);
        UserRoute src = ownedRoute(id, caller);
        ResponseEntity<Map<String, Object>> over = savedLimitResponse(caller);
        if (over != null) {
            return over;
        }

        String name = body.get("routeName");
        if (name == null || name.isBlank()) {
            name = src.getRouteName();
        }

        UserRoute copy = UserRoute.builder()
                .userName(src.getUserName())
                .routeName(name)
                .routeType(src.getRouteType())
                .originName(src.getOriginName())
                .destinationName(src.getDestinationName())
                .originLat(src.getOriginLat())
                .originLng(src.getOriginLng())
                .destLat(src.getDestLat())
                .destLng(src.getDestLng())
                .masterPolyline(src.getMasterPolyline())
                .baseTripMins(src.getBaseTripMins())
                .addedMins(src.getAddedMins())
                .budgetUtilization(src.getBudgetUtilization())
                .mf(src.getMf())
                .avoidHighways(src.getAvoidHighways())
                .avoidTolls(src.getAvoidTolls())
                .excludeOrigin(src.getExcludeOrigin())
                .excludeDest(src.getExcludeDest())
                .entityPreferences(src.getEntityPreferences())
                .rejectedStops(src.getRejectedStops())
                .restStopZones(src.getRestStopZones())
                .restStopCadence(src.getRestStopCadence())
                .isSaved(true)
                .build();
        copy.setExpiresAt(null);

        List<RouteStop> stops = src.getStops().stream().map(s -> {
            RouteStop c = new RouteStop();
            c.setStopOrder(s.getStopOrder());
            c.setPlaceId(s.getPlaceId());
            c.setPlaceName(s.getPlaceName());
            c.setPlaceAddress(s.getPlaceAddress());
            c.setPlaceLat(s.getPlaceLat());
            c.setPlaceLon(s.getPlaceLon());
            c.setEntityType(s.getEntityType());
            c.setDetourMins(s.getDetourMins());
            c.setRating(s.getRating());
            c.setDistFromStart(s.getDistFromStart());
            c.setIsRestZoneAddition(s.getIsRestZoneAddition());
            c.setOverlayKind(s.getOverlayKind());
            c.setIsManuallyAdded(s.getIsManuallyAdded());
            c.setReviewsTotal(s.getReviewsTotal());
            c.setOpeningHoursJson(s.getOpeningHoursJson());
            c.setEvChargeOptions(s.getEvChargeOptions());
            c.setUtcOffsetMinutes(s.getUtcOffsetMinutes());
            c.setGooglePhoto(s.getGooglePhoto());
            c.setNationalPhoneNumber(s.getNationalPhoneNumber());
            c.setInternationalPhoneNumber(s.getInternationalPhoneNumber());
            c.setScore(s.getScore());
            c.setRoute(copy);
            return c;
        }).collect(Collectors.toList());
        copy.setStops(new ArrayList<>(stops));

        return ResponseEntity.ok(userRouteRepository.save(copy));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> deleteRoute(
            @PathVariable Long id,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        UserRoute route = ownedRoute(id, currentUserResolver.from(authHeader));
        // Really delete it: ratings first, then the route (its stops go with it).
        routeCleanupService.deleteRoutes(List.of(route));
        return ResponseEntity.ok(Map.of("success", true));
    }

    private static final Set<String> OVERLAY_KINDS = Set.of("ev_charging", "fuel", "lodging", "food", "rv_park");
    private static final int MAX_OVERLAY_STOPS = 60;

    /** Replaces this route's overlay stops of one kind (for example ev_charging). Premium only. */
    @PutMapping("/{id}/overlay/{kind}")
    @Transactional
    public ResponseEntity<?> saveOverlay(
            @PathVariable Long id,
            @PathVariable String kind,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody List<UpdateRouteRequestDto.StopDto> body) {

        Users caller = currentUserResolver.from(authHeader);
        UserRoute route = ownedRoute(id, caller);
        if (!"premium".equals(TierPolicy.effectiveTier(caller))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "error", "PREMIUM_REQUIRED", "message", "Overlay stops are a premium feature."));
        }
        if (!OVERLAY_KINDS.contains(kind)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown overlay kind");
        }
        if (body == null || body.size() > MAX_OVERLAY_STOPS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Too many overlay stops");
        }

        route.getStops().removeIf(s -> kind.equals(s.getOverlayKind()));
        for (int i = 0; i < body.size(); i++) {
            UpdateRouteRequestDto.StopDto s = body.get(i);
            RouteStop stop = new RouteStop();
            stop.setStopOrder(i);
            stop.setRoute(route);
            stop.setOverlayKind(kind);
            stop.setPlaceId(s.getPlaceId());
            stop.setPlaceName(s.getPlaceName());
            stop.setPlaceLat(s.getPlaceLat());
            stop.setPlaceLon(s.getPlaceLon());
            stop.setPlaceAddress(s.getPlaceAddress());
            stop.setEntityType(s.getEntityType());
            stop.setDetourMins(s.getDetourMins());
            stop.setRating(s.getRating());
            stop.setDistFromStart(s.getDistFromStart());
            stop.setReviewsTotal(s.getReviewsTotal());
            stop.setOpeningHoursJson(s.getOpeningHoursJson());
            stop.setEvChargeOptions(s.getEvChargeOptions());
            stop.setUtcOffsetMinutes(s.getUtcOffsetMinutes());
            stop.setGooglePhoto(s.getGooglePhoto());
            stop.setNationalPhoneNumber(s.getNationalPhoneNumber());
            stop.setInternationalPhoneNumber(s.getInternationalPhoneNumber());
            route.getStops().add(stop);
        }
        userRouteRepository.save(route);
        return ResponseEntity.ok(Map.of("saved", body.size()));
    }

    @PatchMapping("/{id}/update-route")
    @Transactional
    public ResponseEntity<UserRoute> updateRoute(
            @PathVariable Long id,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody UpdateRouteRequestDto body) throws JsonProcessingException {

        UserRoute route = ownedRoute(id, currentUserResolver.from(authHeader));

        if (body.getStops() != null && body.getStops().size() > MAX_STOPS_PER_ROUTE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Too many stops");
        }

        if (body.getRouteName() != null && !body.getRouteName().isBlank()) {
            route.setRouteName(body.getRouteName());
        }
        if (body.getOriginName() != null) {
            route.setOriginName(body.getOriginName());
        }
        if (body.getDestinationName() != null) {
            route.setDestinationName(body.getDestinationName());
        }
        if (body.getOriginLat() != null) {
            route.setOriginLat(body.getOriginLat());
        }
        if (body.getOriginLng() != null) {
            route.setOriginLng(body.getOriginLng());
        }
        if (body.getDestLat() != null) {
            route.setDestLat(body.getDestLat());
        }
        if (body.getDestLng() != null) {
            route.setDestLng(body.getDestLng());
        }

        if (body.getMasterPolyline() != null) {
            route.setMasterPolyline(body.getMasterPolyline());
        }
        if (body.getBaseTripMins() != null) {
            route.setBaseTripMins(body.getBaseTripMins());
        }
        if (body.getAddedMins() != null) {
            route.setAddedMins(body.getAddedMins());
        }
        if (body.getBudgetUtilization() != null) {
            route.setBudgetUtilization(body.getBudgetUtilization());
        }
        if (body.getRejectedStops() != null) {
            route.setRejectedStops(new ObjectMapper().writeValueAsString(body.getRejectedStops()));
        }
        if (body.getRestStopZones() != null) {
            route.setRestStopZones(new ObjectMapper().writeValueAsString(body.getRestStopZones()));
        }
        if (body.getRestStopCadence() != null) {
            route.setRestStopCadence(body.getRestStopCadence());
        }
        // Replace stops
        // Replace the main stops only; overlay stops (charging etc.) are saved through /overlay/{kind}.
        route.getStops().removeIf(s -> s.getOverlayKind() == null); // orphanRemoval handles the deletes
        if (body.getStops() != null) {
            List<RouteStop> newStops = IntStream.range(0, body.getStops().size())
                    .mapToObj(i -> {
                        UpdateRouteRequestDto.StopDto s = body.getStops().get(i);
                        RouteStop stop = new RouteStop();
                        stop.setStopOrder(i);
                        stop.setPlaceId(s.getPlaceId());
                        stop.setPlaceName(s.getPlaceName());
                        stop.setPlaceLat(s.getPlaceLat());
                        stop.setPlaceLon(s.getPlaceLon());
                        stop.setRoute(route);
                        stop.setEntityType(s.getEntityType());
                        stop.setPlaceAddress(s.getPlaceAddress());
                        stop.setDetourMins(s.getDetourMins());
                        stop.setRating(s.getRating());
                        stop.setDistFromStart(s.getDistFromStart());
                        stop.setIsRestZoneAddition(s.getIsRestZoneAddition());
                        stop.setOverlayKind(s.getOverlayKind());
                        stop.setIsManuallyAdded(s.getIsManuallyAdded());
                        stop.setReviewsTotal(s.getReviewsTotal());
                        stop.setOpeningHoursJson(s.getOpeningHoursJson());
                        stop.setEvChargeOptions(s.getEvChargeOptions());
                        stop.setUtcOffsetMinutes(s.getUtcOffsetMinutes());
                        stop.setGooglePhoto(s.getGooglePhoto());
                        stop.setNationalPhoneNumber(s.getNationalPhoneNumber());
                        stop.setInternationalPhoneNumber(s.getInternationalPhoneNumber());

                        return stop;
                    }).toList();
            route.getStops().addAll(newStops);
        }
        return ResponseEntity.ok(userRouteRepository.save(route));
    }
}
