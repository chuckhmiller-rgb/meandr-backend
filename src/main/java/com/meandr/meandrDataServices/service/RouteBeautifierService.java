package com.meandr.meandrDataServices.service;

import com.google.maps.DirectionsApi;
import com.google.maps.DirectionsApiRequest;
import com.google.maps.GeoApiContext;
import com.google.maps.internal.PolylineEncoding;
import com.google.maps.model.DirectionsLeg;
import com.google.maps.model.DirectionsResult;
import com.google.maps.model.DirectionsRoute;
import com.google.maps.model.DirectionsStep;
import com.google.maps.model.TravelMode;
import com.meandr.meandrDataServices.config.DebugConfig;
import com.meandr.meandrDataServices.config.MeandrConstants;
import com.meandr.meandrDataServices.dto.*;
import com.meandr.meandrDataServices.model.ScenicSpot;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;

import com.meandr.meandrDataServices.osm.service.OsmService;
import com.meandr.meandrDataServices.osm.model.OsmSearchRequest;
import com.meandr.meandrDataServices.osm.model.OsmEntityType;
import com.meandr.meandrDataServices.osm.model.OsmPlace;
import com.meandr.meandrDataServices.scoring.WaypointScoringService;
import com.meandr.meandrDataServices.service.RouteBeautifierService.LatLng;
import com.meandr.meandrDataServices.scoring.ScoredWaypoint;
import com.meandr.meandrDataServices.scoring.GooglePlaceCandidate;
import com.meandr.meandrDataServices.util.GooglePlacesTypeMapper;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import com.meandr.meandrDataServices.controller.RouteBeautifierController;
import com.meandr.meandrDataServices.util.KeywordUtil;

@Slf4j
@Service
@RequiredArgsConstructor
public class RouteBeautifierService {

    private final PlaceFinder placeFinder;
    private final OsmService osmService;
    private final WaypointScoringService waypointScoringService;
    private final GeoApiContext context;

    private static final double FILL_IN_MIN_RATING = 4.3;
    private static final int FILL_IN_MIN_REVIEWS = 50;
    // Below this, a stop can still fill leftover time, but it can't claim time ahead of better places.
    private static final double MIN_ANCHOR_SCORE = 50.0;

    @Autowired
    private BeautifyProgressService beautifyProgress;

    private static final double MIN_QUALITY_SCORE = 25;

    // FIX 2: Cap candidates per segment to prevent urban density monopoly
    private static final int MAX_CANDIDATES_PER_SEGMENT = 10;
    private static final Map<String, Integer> MIN_REVIEWS = Map.ofEntries(
            // Major institutions — high bar
            Map.entry("university", 100),
            Map.entry("stadium", 100),
            Map.entry("aquarium", 100),
            Map.entry("zoo", 100),
            Map.entry("amusement_park", 100),
            // Museums & culture — medium-high bar
            Map.entry("museum", 50),
            Map.entry("art_gallery", 25),
            Map.entry("performing_arts_theater", 25),
            Map.entry("historical_landmark", 25),
            Map.entry("cultural_landmark", 25),
            // Food & drink — low bar
            Map.entry("restaurant", 15),
            Map.entry("fast_food_restaurant", 15),
            Map.entry("cafe", 10),
            Map.entry("bar", 10),
            Map.entry("bakery", 10),
            // Parks & outdoors — very low bar (remote areas have few reviews)
            Map.entry("national_park", 10),
            Map.entry("park", 5),
            Map.entry("campground", 5),
            Map.entry("hiking_area", 5),
            // Civic — medium bar
            Map.entry("courthouse", 25),
            Map.entry("city_hall", 25),
            Map.entry("town_square", 25),
            // Worship — higher bar due to member reviews
            Map.entry("church", 50),
            Map.entry("synagogue", 40),
            Map.entry("mosque", 10),
            Map.entry("hindu_temple", 10),
            // Lodging & gas — low bar
            Map.entry("lodging", 10),
            Map.entry("gas_station", 5),
            // Tourist attractions — medium bar
            Map.entry("tourist_attraction", 35),
            Map.entry("dog_park", 10),
            Map.entry("botanical_garden", 25));

    LatLng originPoint;
    LatLng destinationPoint;

    @Value("${google.api.key}")
    private String googleMapsApiKey;

    private List<ScenicSpot> capStops(List<ScenicSpot> selected, int maxStops) {
        if (maxStops >= selected.size()) {
            return selected;
        }
        Set<String> keep = selected.stream()
                .sorted(Comparator.comparingDouble((ScenicSpot s) -> spotScore(s)).reversed())
                .limit(maxStops)
                .map(ScenicSpot::getPlaceId)
                .collect(Collectors.toSet());
        return selected.stream()
                .filter(s -> keep.contains(s.getPlaceId()))
                .collect(Collectors.toList());
    }

    private double spotScore(ScenicSpot s) {
        return s.getScore() != 0
                ? s.getScore()
                : s.getRating() * Math.log(Math.max(1, s.getUserRatingsTotal()));
    }

    /**
     * Inner class to hold both routing result and the waypoints that were
     * actually used.
     */
    @Data
    @AllArgsConstructor
    public static class RoutingResultWithWaypoints {

        private String polyline;
        private String debugUrl;
        private List<RouteStepSummaryDto> steps;
        private List<ScenicSpot> actualWaypoints;
    }

    /**
     * Decode Google polyline into list of coordinates.
     */
    private List<CoordinateDto> decodePolylineToCoordinates(String encodedPolyline) {
        List<com.google.maps.model.LatLng> decoded = com.google.maps.internal.PolylineEncoding.decode(encodedPolyline);

        return decoded.stream()
                .map(point -> new CoordinateDto(point.lat, point.lng))
                .collect(Collectors.toList());
    }

    public BeautifiedRouteResponseDto beautifyRouteWithScenicRoads(
            CoordinateDto origin,
            CoordinateDto dest,
            double routeEnhancementThreshold,
            int radius,
            List<String> entityPreferences,
            boolean avoidHighways,
            boolean avoidTolls,
            boolean excludeOrigin,
            boolean excludeDest,
            String restStopCadence,
            int dwellTimePerStop,
            List<List<Double>> selectedRouteCoords,
            List<String> includeKeywordsRaw,
            List<String> excludeKeywordsRaw,
            String requestId,
            int maxStops) throws Exception {

        final List<String> includeKeywords = KeywordUtil.sanitize(includeKeywordsRaw, KeywordUtil.MAX_INCLUDE_KEYWORDS);
        final List<String> excludeKeywords = KeywordUtil.sanitize(excludeKeywordsRaw, KeywordUtil.MAX_EXCLUDE_KEYWORDS);

        log.info(
                "Beautifying route: enhancementThreshold={}, avoidHighways={}, avoidTolls={}, excludeOrigin={}, excludeDest={}, includeKeywords={}, excludeKeywords={}, entityPreferences={}, hasSelectedCoords={}",
                routeEnhancementThreshold, avoidHighways, avoidTolls, excludeOrigin, excludeDest, includeKeywords,
                excludeKeywords, entityPreferences,
                selectedRouteCoords != null && !selectedRouteCoords.isEmpty());

        beautifyProgress.update(requestId, "Getting your route", 2);

        if (selectedRouteCoords != null && !selectedRouteCoords.isEmpty()) {
            log.info("selectedRouteCoords received: size={}, first={},{}, middle={},{}",
                    selectedRouteCoords.size(),
                    selectedRouteCoords.get(0).get(1), selectedRouteCoords.get(0).get(0),
                    selectedRouteCoords.get(selectedRouteCoords.size() / 2).get(1),
                    selectedRouteCoords.get(selectedRouteCoords.size() / 2).get(0));
        }

        List<CoordinateDto> routeCoords;
        long baselineDurationMins;
        int meandrFactorBase = 250;
        String encodedPolyline;

        if (selectedRouteCoords != null && !selectedRouteCoords.isEmpty()) {
            // Use pre-selected route coordinates from frontend
            routeCoords = selectedRouteCoords.stream()
                    .map(c -> new CoordinateDto(c.get(1), c.get(0))) // GeoJSON is [lng, lat]
                    .collect(Collectors.toList());
            baselineDurationMins = estimateDuration(routeCoords);
            encodedPolyline = encodePolyline(routeCoords);
            log.info("Using pre-selected route: {} coords, estimated {} mins", routeCoords.size(),
                    baselineDurationMins);

        } else {
            // Fetch routes from Directions API
            com.google.maps.model.LatLng googleOrigin = new com.google.maps.model.LatLng(origin.getLat(),
                    origin.getLng());
            com.google.maps.model.LatLng googleDest = new com.google.maps.model.LatLng(dest.getLat(), dest.getLng());

            // Always fetch fastest route for reference
            DirectionsResult fastestResult;
            try {
                fastestResult = DirectionsApi.newRequest(context)
                        .origin(googleOrigin).destination(googleDest)
                        .alternatives(false).mode(TravelMode.DRIVING).await();

            } catch (com.google.maps.errors.ZeroResultsException e) {
                throw new RuntimeException("No fastest route found between origin and destination.", e);
            }

            if (fastestResult.routes == null || fastestResult.routes.length == 0) {
                throw new RuntimeException("No fastest route found between origin and destination");
            }

            long fastestRouteMins = fastestResult.routes[0].legs[0].duration.inSeconds / 60;
            log.info("Fastest route duration: {} mins", fastestRouteMins);

            // Fetch base route with restrictions
            DirectionsApiRequest baseRequest = DirectionsApi.newRequest(context)
                    .origin(googleOrigin).destination(googleDest)
                    .alternatives(true).mode(TravelMode.DRIVING);

            List<DirectionsApi.RouteRestriction> restrictions = new ArrayList<>();
            if (avoidHighways) {
                restrictions.add(DirectionsApi.RouteRestriction.HIGHWAYS);
            }
            if (avoidTolls) {
                restrictions.add(DirectionsApi.RouteRestriction.TOLLS);
            }
            if (!restrictions.isEmpty()) {
                baseRequest.avoid(restrictions.toArray(new DirectionsApi.RouteRestriction[0]));
            }

            DirectionsResult baseResult = baseRequest.await();
            if (baseResult.routes == null || baseResult.routes.length == 0) {
                throw new RuntimeException("No base routes with restrictions found for beautification");
            }

            try {
                baseResult = DirectionsApi.newRequest(context)
                        .origin(googleOrigin).destination(googleDest)
                        .alternatives(false).mode(TravelMode.DRIVING).await();
            } catch (com.google.maps.errors.ZeroResultsException e) {
                throw new RuntimeException("No base routes with restrictions found between origin and destination.", e);
            }

            if (fastestResult.routes == null || fastestResult.routes.length == 0) {
                throw new RuntimeException("No base routes with restrictions found between origin and destination");
            }

            baselineDurationMins = baseResult.routes[0].legs[0].duration.inSeconds / 60;
            log.info("Base route with restrictions duration: {} mins (fastest was {} mins)", baselineDurationMins,
                    fastestRouteMins);

            double enhancementPct = (routeEnhancementThreshold / baselineDurationMins) * 100.0;
            double maxAcceptableMins = baselineDurationMins * (1 + enhancementPct / 100.0);

            com.google.maps.model.DirectionsRoute selectedRoute = Arrays.stream(baseResult.routes)
                    .filter(r -> (r.legs[0].duration.inSeconds / 60.0) <= maxAcceptableMins)
                    .findFirst()
                    .orElseThrow(() -> new RuntimeException(String.format(
                    "No routes available within your enhancement budget of %.0f mins.", maxAcceptableMins)));

            long totalSeconds = Arrays.stream(selectedRoute.legs)
                    .mapToLong(l -> l.duration.inSeconds)
                    .sum();
            log.info("Selected route: {} mins", totalSeconds / 60);

            String fullPolyline = concatenateLegsPolyline(selectedRoute);
            routeCoords = decodePolylineToCoordinates(fullPolyline);
            encodedPolyline = fullPolyline;
        }

        double enhancementPct = routeEnhancementThreshold;
        log.info("Enhancement: {}% of base route", String.format("%.1f", enhancementPct));
        log.info("Decoded route into {} coordinate points", routeCoords.size());

        beautifyProgress.update(requestId, "Searching for places", 10);

        return beautifyRoute(routeCoords, baselineDurationMins, enhancementPct,
                radius, entityPreferences, excludeOrigin, excludeDest, restStopCadence, dwellTimePerStop,
                encodedPolyline, avoidHighways, avoidTolls, includeKeywords, excludeKeywords, requestId, maxStops);
    }

    public Map<String, Object> routeWithWaypoints(
            CoordinateDto origin,
            CoordinateDto dest,
            List<ScenicSpot> waypoints,
            boolean avoidHighways,
            boolean avoidTolls) throws Exception {

        com.google.maps.model.LatLng googleOrigin = new com.google.maps.model.LatLng(origin.getLat(), origin.getLng());
        com.google.maps.model.LatLng googleDest = new com.google.maps.model.LatLng(dest.getLat(), dest.getLng());

        List<ScenicSpot> mutableWaypoints = new ArrayList<>(waypoints);

        while (!mutableWaypoints.isEmpty()) {
            DirectionsApiRequest request = DirectionsApi.newRequest(context)
                    .origin(googleOrigin)
                    .destination(googleDest)
                    .mode(TravelMode.DRIVING);

            List<DirectionsApi.RouteRestriction> restrictions = new ArrayList<>();
            if (avoidHighways) {
                restrictions.add(DirectionsApi.RouteRestriction.HIGHWAYS);
            }
            if (avoidTolls) {
                restrictions.add(DirectionsApi.RouteRestriction.TOLLS);
            }
            if (!restrictions.isEmpty()) {
                request.avoid(restrictions.toArray(new DirectionsApi.RouteRestriction[0]));
            }

            String[] waypointStrings = mutableWaypoints.stream()
                    .map(s -> s.getPlaceId() != null && !s.getPlaceId().isEmpty()
                    ? "place_id:" + s.getPlaceId()
                    : s.getLat() + "," + s.getLng())
                    .toArray(String[]::new);
            request.waypoints(waypointStrings);

            try {
                DirectionsResult result = request.await();
                if (result.routes.length > 0) {
                    String polyline = concatenateLegsPolyline(result.routes[0]);
                    long totalSeconds = Arrays.stream(result.routes[0].legs)
                            .mapToLong(l -> l.duration.inSeconds)
                            .sum();
                    return Map.of(
                            "encodedPolyline", polyline,
                            "durationMins", totalSeconds / 60.0);
                }
            } catch (com.google.maps.errors.ZeroResultsException e) {
                ScenicSpot removed = mutableWaypoints.stream()
                        .min(Comparator.comparingDouble(ScenicSpot::getScore))
                        .get();
                mutableWaypoints.remove(removed);
                log.warn("Reroute: removed lowest-scoring waypoint '{}'. {} remaining.",
                        removed.getName(), mutableWaypoints.size());
            }
        }
        throw new RuntimeException("Could not find a valid route with any waypoints");
    }

    private long estimateDuration(List<CoordinateDto> coords) {
        double totalKm = 0;
        for (int i = 0; i < coords.size() - 1; i++) {
            totalKm += haversine(coords.get(i).getLat(), coords.get(i).getLng(),
                    coords.get(i + 1).getLat(), coords.get(i + 1).getLng());
        }
        return (long) (totalKm / 80.0 * 60.0);
    }

    private String encodePolyline(List<CoordinateDto> coords) {
        List<com.google.maps.model.LatLng> points = coords.stream()
                .map(c -> new com.google.maps.model.LatLng(c.getLat(), c.getLng()))
                .collect(Collectors.toList());
        return com.google.maps.internal.PolylineEncoding.encode(points);
    }

    /**
     * Encode coordinates to Google polyline format.
     */
    /**
     * Generate Google Maps debug URL for scenic route.
     */
    /**
     * Main beautifyRoute method.
     */
    /**
     * Core beautification engine. Fed Google route geometry, scores and selects
     * scenic waypoints within the enhancement budget.
     *
     * @param routeCoords
     * @param baselineDurationMins
     * @param routeEnhancementThreshold
     * @param radius
     * @param entityPreferences
     * @param restStopCadence
     * @param dwellTimePerStop
     * @param encodedPolyline
     * @param excludeOrigin
     * @param excludeDest
     * @param avoidHighways
     * @param avoidTolls
     * @param includeKeywords
     * @param excludeKeywords
     * @return
     */
    public BeautifiedRouteResponseDto beautifyRoute(
            List<CoordinateDto> routeCoords,
            long baselineDurationMins,
            double routeEnhancementThreshold,
            int radius,
            List<String> entityPreferences,
            boolean excludeOrigin,
            boolean excludeDest,
            String restStopCadence,
            int dwellTimePerStop,
            String encodedPolyline,
            boolean avoidHighways,
            boolean avoidTolls,
            List<String> includeKeywords,
            List<String> excludeKeywords,
            String requestId,
            int maxStops) {

        long beautifyStart = System.currentTimeMillis();
        List<LatLng> path = routeCoords.stream()
                .map(coord -> new LatLng(coord.getLat(), coord.getLng()))
                .collect(Collectors.toList());

        double totalPathLength = calculateTotalPathLength(path);
        originPoint = path.get(0);
        destinationPoint = path.get(path.size() - 1);

        // Increase sample density — aim for one search every ~25km
        int samplingStep = Math.max(1, (int) (path.size() / (totalPathLength / 25.0)));
        log.info("Sampling: {} points, step={}, ~{} km between samples",
                path.size(), samplingStep,
                String.format("%.1f", totalPathLength / (path.size() / (double) samplingStep)));
        int dynamicRadius = Math.min(10000, (int) (radius * (1 + (routeEnhancementThreshold / 1000.0))));

        List<ScenicSpot> candidates = findScenicSpotsAlongPath(
                path,
                samplingStep,
                dynamicRadius,
                entityPreferences,
                totalPathLength,
                destinationPoint,
                (int) routeEnhancementThreshold,
                includeKeywords,
                excludeKeywords,
                requestId);

        beautifyProgress.update(requestId, "Choosing your stops", 94);
        List<ScenicSpot> selectedByBudget = getEscalatedSelection(
                candidates,
                totalPathLength,
                baselineDurationMins,
                routeEnhancementThreshold,
                dwellTimePerStop,
                excludeOrigin,
                excludeDest,
                entityPreferences,
                routeCoords,
                includeKeywords,
                excludeKeywords);

        List<ScenicSpot> topCandidates = capStops(selectedByBudget, maxStops);
        boolean stopsCapped = topCandidates.size() < selectedByBudget.size();
        if (stopsCapped) {
            log.info("Capped stops from {} to {} for this tier", selectedByBudget.size(), topCandidates.size());
        }

        log.info("Selected {} waypoints from {} candidates", topCandidates.size(), candidates.size());

        // Attempt routing with self-healing, fall back to polyline-only on failure
        beautifyProgress.update(requestId, "Routing through your stops", 96);
        RoutingResultWithWaypoints routing;
        try {
            routing = fetchBeautifiedPathDetails(originPoint, destinationPoint, topCandidates, avoidHighways,
                    avoidTolls);
            log.info("Routed with {} waypoints ({} removed during self-healing)",
                    routing.getActualWaypoints().size(),
                    topCandidates.size() - routing.getActualWaypoints().size());
        } catch (Exception e) {
            log.error("Routing failed, returning polyline-only result: {}", e.getMessage());
            routing = new RoutingResultWithWaypoints(encodedPolyline, "", new ArrayList<>(), topCandidates);
        }

        List<ScenicSpot> actualWaypoints = routing.getActualWaypoints();
        Set<String> routedIds = actualWaypoints.stream()
                .map(ScenicSpot::getPlaceId)
                .collect(Collectors.toSet());
        for (ScenicSpot spot : candidates) {
            if (spot.getScore() == 0) {
                spot.setScore(spot.getRating() * Math.log(Math.max(1, spot.getUserRatingsTotal())));
            }
        }
        List<ScenicSpot> rejectedWaypoints = candidates.stream()
                .filter(spot -> !routedIds.contains(spot.getPlaceId()))
                .sorted(Comparator.comparingDouble(ScenicSpot::getScore).reversed())
                .collect(Collectors.toList());
        double totalDetourMins = actualWaypoints.stream()
                .mapToDouble(s -> s.getDetour() + dwellTimePerStop)
                .sum();
        double actualEnhancement = baselineDurationMins > 0
                ? (totalDetourMins / baselineDurationMins) * 100.0
                : 0.0;
        double enhancementBudgetMins = baselineDurationMins * (routeEnhancementThreshold / 100.0);
        String warningMessage = null;
        if (!stopsCapped && Math.abs(actualEnhancement - routeEnhancementThreshold) > 15) {
            warningMessage = String.format(
                    "Could not meet your enhancement target of %.0f%%. "
                    + "Delivered %.1f%% enhancement (%.0f of %.0f mins budget used).",
                    routeEnhancementThreshold, actualEnhancement,
                    totalDetourMins, enhancementBudgetMins);
            log.warn(warningMessage);
        }
        beautifyProgress.update(requestId, "Finishing up", 98);

        // Compute rest stop zones from final polyline
        long rszStart = System.currentTimeMillis();

        // Compute rest stop zones from final polyline
        List<Map<String, Double>> restStopZones = new ArrayList<>();
        if (restStopCadence != null && !restStopCadence.equals("none")) {
            String finalPolyline = routing.getPolyline().isEmpty() ? encodedPolyline : routing.getPolyline();
            List<LatLng> polylinePath = PolylineEncoding.decode(finalPolyline).stream()
                    .map(ll -> new LatLng(ll.lat, ll.lng))
                    .collect(Collectors.toList());

            int denom = switch (restStopCadence) {
                case "midpoint" ->
                    2;
                case "thirds" ->
                    3;
                case "quarters" ->
                    4;
                case "eighths" ->
                    8;
                case "tenths" ->
                    10;
                case "twelfths" ->
                    12;
                default ->
                    0;
            };

            double totalLen = 0;
            for (int i = 0; i < polylinePath.size() - 1; i++) {
                totalLen += haversine(polylinePath.get(i).lat, polylinePath.get(i).lng,
                        polylinePath.get(i + 1).lat, polylinePath.get(i + 1).lng);
            }
            for (int s = 1; s < denom; s++) {
                double distFromStart = totalLen * s / denom;
                LatLng pt = findPointAtDistance(polylinePath, distFromStart);
                restStopZones.add(Map.of("lat", pt.lat, "lng", pt.lng, "distFromStart", distFromStart));
            }
        }

        log.info("Rest stop zone computation took {}ms", System.currentTimeMillis() - rszStart);

        BeautifiedRouteResponseDto dto = new BeautifiedRouteResponseDto(
                actualWaypoints.size(),
                routing.getPolyline().isEmpty() ? encodedPolyline : routing.getPolyline(),
                routing.getDebugUrl(),
                actualWaypoints,
                rejectedWaypoints,
                routing.getSteps(),
                totalDetourMins,
                baselineDurationMins,
                restStopCadence,
                routeEnhancementThreshold,
                warningMessage,
                restStopZones);

        dto.setStopsCapped(stopsCapped);

        log.info("Total beautifyRoute took {}ms", System.currentTimeMillis() - beautifyStart);
        beautifyProgress.update(requestId, "Done", 100);
        return dto;
    }

    private LatLng findPointAtDistance(List<LatLng> path, double target) {
        double cum = 0;
        for (int i = 0; i < path.size() - 1; i++) {
            double seg = haversine(path.get(i).lat, path.get(i).lng, path.get(i + 1).lat, path.get(i + 1).lng);
            if (cum + seg >= target) {
                double fraction = (target - cum) / seg;
                double lat = path.get(i).lat + fraction * (path.get(i + 1).lat - path.get(i).lat);
                double lng = path.get(i).lng + fraction * (path.get(i + 1).lng - path.get(i).lng);
                return new LatLng(lat, lng);
            }
            cum += seg;
        }
        return path.get(path.size() - 1);
    }

    /* Fetch route details with self-healing that removes problematic waypoints.
     Google accepts up to 25 intermediate waypoints. Meandr caps routes at 23
     (TierPolicy.MAX_NAVIGABLE_STOPS) so in-app navigation, which takes 25
     coordinates including origin and destination, can always run them.
     Self-healing removes the lowest-scoring waypoint on rejection, not the
     highest-detour one. */
     
    private RoutingResultWithWaypoints fetchBeautifiedPathDetails(
            LatLng origin,
            LatLng dest,
            List<ScenicSpot> waypoints,
            boolean avoidHighways,
            boolean avoidTolls) throws Exception {

        waypoints.forEach(s -> log.info("Waypoint: {} placeId={}", s.getName(), s.getPlaceId()));

        com.google.maps.model.LatLng googleOrigin = new com.google.maps.model.LatLng(origin.lat, origin.lng);
        com.google.maps.model.LatLng googleDest = new com.google.maps.model.LatLng(dest.lat, dest.lng);

        while (!waypoints.isEmpty()) {
            DirectionsApiRequest request = DirectionsApi.newRequest(context)
                    .origin(googleOrigin)
                    .destination(googleDest)
                    .mode(TravelMode.DRIVING);

            List<DirectionsApi.RouteRestriction> restrictions = new ArrayList<>();
            if (avoidHighways) {
                restrictions.add(DirectionsApi.RouteRestriction.HIGHWAYS);
            }
            if (avoidTolls) {
                restrictions.add(DirectionsApi.RouteRestriction.TOLLS);
            }
            if (!restrictions.isEmpty()) {
                request.avoid(restrictions.toArray(new DirectionsApi.RouteRestriction[0]));
            }

            String[] waypointStrings = waypoints.stream()
                    .map(s -> s.getPlaceId() != null && !s.getPlaceId().isEmpty()
                    ? "place_id:" + s.getPlaceId()
                    : s.getLat() + "," + s.getLng())
                    .toArray(String[]::new);
            request.waypoints(waypointStrings);

            try {
                DirectionsResult result = request.await();
                if (result.routes.length > 0) {
                    log.info("Routing succeeded with {} waypoints", waypoints.size());
                    return new RoutingResultWithWaypoints(
                            concatenateLegsPolyline(result.routes[0]),
                            generateDebugUrl(origin, dest, waypoints),
                            processSteps(result),
                            waypoints);
                }
            } catch (com.google.maps.errors.ZeroResultsException e) {
                // Remove lowest-scoring waypoint and retry
                ScenicSpot removed = waypoints.stream()
                        .min(Comparator.comparingDouble(ScenicSpot::getScore))
                        .get();
                waypoints.remove(removed);
                log.warn("Google rejected route — removed lowest-scoring waypoint '{}' (score={}). {} remaining.",
                        removed.getName(), String.format("%.1f", removed.getScore()), waypoints.size());
            }
        }

        // Last attempt: direct route with no waypoints
        try {
            List<DirectionsApi.RouteRestriction> fallbackRestrictions = new ArrayList<>();
            if (avoidHighways) {
                fallbackRestrictions.add(DirectionsApi.RouteRestriction.HIGHWAYS);
            }
            if (avoidTolls) {
                fallbackRestrictions.add(DirectionsApi.RouteRestriction.TOLLS);
            }

            DirectionsApiRequest fallbackRequest = DirectionsApi.newRequest(context)
                    .origin(googleOrigin)
                    .destination(googleDest)
                    .mode(TravelMode.DRIVING);
            if (!fallbackRestrictions.isEmpty()) {
                fallbackRequest.avoid(fallbackRestrictions.toArray(new DirectionsApi.RouteRestriction[0]));
            }

            DirectionsResult result = fallbackRequest.await();
            if (result.routes.length > 0) {
                log.warn("Fell back to direct route — all waypoints rejected");
                return new RoutingResultWithWaypoints(
                        concatenateLegsPolyline(result.routes[0]),
                        generateDebugUrl(origin, dest, new ArrayList<>()),
                        processSteps(result),
                        new ArrayList<>());
            }
        } catch (Exception ex) {
            log.error("Direct route fallback also failed: {}", ex.getMessage());
        }
        log.error("Could not generate route even after removing all waypoints");
        return new RoutingResultWithWaypoints("", "", new ArrayList<>(), new ArrayList<>());
    }

    public List<ScenicSpot> getEscalatedSelection(
            List<ScenicSpot> allFoundSpots,
            double totalPathLength,
            long originalTripMins,
            double routeEnhancementThreshold,
            int dwellTimePerStop,
            boolean excludeOrigin,
            boolean excludeDest,
            List<String> entityPreferences,
            List<CoordinateDto> routeCoords,
            List<String> includeKeywords,
            List<String> excludeKeywords) {
        double totalTimeBudget = originalTripMins * (routeEnhancementThreshold / 100.0);
        int numSegments = Math.max(2, Math.min(10, (int) (totalPathLength / 60.0)));
        double segmentLength = totalPathLength / numSegments;

        double avgStopCostMins = 5.0 + (totalPathLength / 3000.0) * 15.0;
        double minSegmentBudget = avgStopCostMins + dwellTimePerStop;
        double budgetPerSegment = Math.max(minSegmentBudget, totalTimeBudget / numSegments);

        double[] segmentBudget = new double[numSegments];
        double[] segmentSpent = new double[numSegments];
        Arrays.fill(segmentBudget, budgetPerSegment);

        List<ScenicSpot> finalSelection = new ArrayList<>();
        Set<String> selectedPlaceIds = new HashSet<>();
        int[] segmentCount = new int[numSegments];

        log.info("=== ESCALATED SELECTION START ===");
        log.info("Route: totalLength={} km, baseTrip={} mins, enhancement={}%, totalBudget={} mins",
                String.format("%.1f", totalPathLength), originalTripMins,
                routeEnhancementThreshold, String.format("%.1f", totalTimeBudget));
        log.info("Segments: count={}, {} km each, {} mins budget each",
                numSegments, String.format("%.1f", segmentLength), String.format("%.1f", budgetPerSegment));
        log.info("Candidates: {} total spots to evaluate", allFoundSpots.size());
        log.info("Keywords — include: {} | exclude: {}",
                includeKeywords != null ? includeKeywords : "none",
                excludeKeywords != null ? excludeKeywords : "none");

        // ── Exclude origin/destination radius ────────────────────────────────
        if (excludeOrigin || excludeDest) {
            final double EXCLUDE_RADIUS_KM = 40.0;
            final double originLat = originPoint.lat;
            final double originLng = originPoint.lng;
            final double destLat = destinationPoint.lat;
            final double destLng = destinationPoint.lng;
            allFoundSpots = allFoundSpots.stream()
                    .filter(wp -> {
                        if (excludeOrigin
                                && haversineKm(wp.getLat(), wp.getLng(), originLat, originLng) < EXCLUDE_RADIUS_KM) {
                            return false;
                        }
                        if (excludeDest
                                && haversineKm(wp.getLat(), wp.getLng(), destLat, destLng) < EXCLUDE_RADIUS_KM) {
                            return false;
                        }
                        return true;
                    })
                    .collect(Collectors.toList());
            log.info("After origin/dest exclude: {} candidates remain", allFoundSpots.size());
        }

        // ── Exclude keywords filter ───────────────────────────────────────────
        if (excludeKeywords != null && !excludeKeywords.isEmpty()) {
            List<String> lowerExcludes = excludeKeywords.stream()
                    .map(String::toLowerCase).collect(Collectors.toList());
            allFoundSpots = allFoundSpots.stream()
                    .filter(wp -> {
                        String nameLower = wp.getName() != null ? wp.getName().toLowerCase() : "";
                        String addrLower = wp.getAddress() != null ? wp.getAddress().toLowerCase() : "";
                        boolean excluded = lowerExcludes.stream()
                                .anyMatch(kw -> nameLower.contains(kw) || addrLower.contains(kw));
                        if (excluded) {
                            log.info("Exclude keyword filter rejected: {}", wp.getName());
                        }
                        return !excluded;
                    })
                    .collect(Collectors.toList());
            log.info("After exclude keyword filter: {} candidates remain", allFoundSpots.size());
        }

        final List<ScenicSpot> frozenSpots = Collections.unmodifiableList(allFoundSpots);

        // ── Preferred Google types ────────────────────────────────────────────
        Set<String> preferredGoogleTypes = entityPreferences.stream()
                .flatMap(p -> GooglePlacesTypeMapper.toGoogleTypes(List.of(p)).stream())
                .collect(Collectors.toSet());
        log.info("preferredGoogleTypes: {} hasStrictPrefs={}", preferredGoogleTypes, !preferredGoogleTypes.isEmpty());

        java.util.function.Predicate<ScenicSpot> isUserKW = wp -> "KW-USER".equals(wp.getSearchSource());
        java.util.function.ToIntFunction<ScenicSpot> segmentOf = wp -> Math.max(0,
                Math.min((int) (wp.getDistFromStart() / segmentLength), numSegments - 1));
        java.util.function.ToDoubleFunction<ScenicSpot> costOf = wp -> wp.getDetour() + dwellTimePerStop;
        java.util.function.DoubleSupplier spentSoFar = () -> finalSelection.stream().mapToDouble(costOf).sum();
        // The same place listed twice under one name
        java.util.function.Predicate<ScenicSpot> isDuplicate = wp -> finalSelection.stream()
                .anyMatch(sel -> sel.getName().equalsIgnoreCase(wp.getName())
                && haversineKm(sel.getLat(), sel.getLng(), wp.getLat(), wp.getLng()) < 5.0);

        java.util.function.BiConsumer<ScenicSpot, String> select = (spot, phase) -> {
            int seg = segmentOf.applyAsInt(spot);
            spot.setSegmentIndex(seg);
            if (DebugConfig.SHOW_SELECTION_DEBUG) {
                spot.setSelectionDebugCode(phase + (spot.getSearchSource() == null ? "" : "/" + spot.getSearchSource()));
            }
            finalSelection.add(spot);
            selectedPlaceIds.add(spot.getPlaceId());
            segmentCount[seg]++;
            segmentSpent[seg] += costOf.applyAsDouble(spot);
            log.info("  {}: seg={} added='{}' score={} cost={} src={}", phase, seg, spot.getName(),
                    String.format("%.1f", spot.getScore()), String.format("%.1f", costOf.applyAsDouble(spot)),
                    spot.getSearchSource());
        };

        // ── Anchors: the best stop in each segment, among places in that segment ──
        // Anchors come before any second stops, and the strongest anchors claim the time budget first, so
        // ordinary places early in the drive can't use up the minutes a great stop near the end needs.
        record AnchorPass(String phase, java.util.function.Predicate<ScenicSpot> eligible) {
        }
        List<AnchorPass> passes = new ArrayList<>();
        if (includeKeywords != null && !includeKeywords.isEmpty()) {
            passes.add(new AnchorPass("P0", wp -> isUserKW.test(wp)
                    && wp.getRating() >= 3.5 && wp.getUserRatingsTotal() >= 10));
        }
        passes.add(new AnchorPass("P1", wp -> wp.getRating() >= 4.5 && wp.getUserRatingsTotal() >= 100
                && wp.getScore() >= MIN_ANCHOR_SCORE));

        List<ScenicSpot> anchors = new ArrayList<>();
        for (AnchorPass pass : passes) {
            log.info("--- Anchors {} ---", pass.phase());
            while (true) {
                double left = totalTimeBudget - spentSoFar.getAsDouble();
                Optional<ScenicSpot> best = frozenSpots.stream()
                        .filter(wp -> segmentCount[segmentOf.applyAsInt(wp)] == 0)
                        .filter(pass.eligible())
                        .filter(wp -> !selectedPlaceIds.contains(wp.getPlaceId()))
                        .filter(isDuplicate.negate())
                        .filter(wp -> costOf.applyAsDouble(wp) <= Math.min(segmentBudget[segmentOf.applyAsInt(wp)], left))
                        .max(Comparator.comparingDouble(ScenicSpot::getScore));
                if (best.isEmpty()) {
                    break;
                }
                select.accept(best.get(), pass.phase());
                anchors.add(best.get());
            }
        }

        // ── Companions: strong places close to an anchor, the user's own keywords first, then the best ──
        List<ScenicSpot> companions = frozenSpots.stream()
                .filter(wp -> !selectedPlaceIds.contains(wp.getPlaceId()))
                .filter(wp -> wp.getRating() >= 4.3 && wp.getUserRatingsTotal() >= 500)
                .filter(wp -> anchors.stream().anyMatch(a -> a.getSegmentIndex() == segmentOf.applyAsInt(wp)
                && haversineKm(a.getLat(), a.getLng(), wp.getLat(), wp.getLng()) <= 10.0))
                .sorted(Comparator.comparing((ScenicSpot wp) -> !isUserKW.test(wp))
                        .thenComparing(Comparator.comparingDouble(ScenicSpot::getScore).reversed()))
                .collect(Collectors.toList());
        for (ScenicSpot companion : companions) {
            if (segmentCount[segmentOf.applyAsInt(companion)] < 3
                    && !isDuplicate.test(companion)
                    && spentSoFar.getAsDouble() + costOf.applyAsDouble(companion) <= totalTimeBudget) {
                select.accept(companion, "Pc");
            }
        }

        long prePass4Count = finalSelection.size();
        double prePass4Spent = finalSelection.stream().mapToDouble(s -> s.getDetour() + dwellTimePerStop).sum();
        log.info("After anchors and companions: {} waypoints selected, {}/{} mins budget used ({}%)",
                prePass4Count, String.format("%.1f", prePass4Spent), String.format("%.1f", totalTimeBudget),
                Math.round((prePass4Spent / totalTimeBudget) * 100));

        // =================================================================
        // PASS 4: Budget diffusion — the user's own keywords first, then by score
        // =================================================================
        log.info("--- PASS 4: Budget diffusion ---");

        List<ScenicSpot> diffusionPool = frozenSpots.stream()
                .filter(wp -> !selectedPlaceIds.contains(wp.getPlaceId()))
                .sorted(Comparator.comparing((ScenicSpot wp) -> !isUserKW.test(wp))
                        .thenComparing(Comparator.comparingDouble(ScenicSpot::getScore).reversed()))
                .collect(Collectors.toList());

        for (ScenicSpot candidate : diffusionPool) {
            if (finalSelection.size() >= 23) {
                break;
            }
            double globalSpent = finalSelection.stream().mapToDouble(s -> s.getDetour() + dwellTimePerStop).sum();
            if (globalSpent >= totalTimeBudget) {
                break;
            }
            if (selectedPlaceIds.contains(candidate.getPlaceId())) {
                continue;
            }

            // Fill-in stops must clear a quality bar. Results for the user's own keywords are exempt.
            if (!isUserKW.test(candidate)
                    && (candidate.getRating() < FILL_IN_MIN_RATING
                    || candidate.getUserRatingsTotal() < FILL_IN_MIN_REVIEWS)) {
                continue;
            }

            int seg = Math.min((int) (candidate.getDistFromStart() / segmentLength), numSegments - 1);
            if (segmentCount[seg] >= 3) {
                continue;
            }

            double cost = candidate.getDetour() + dwellTimePerStop;
            if (globalSpent + cost > totalTimeBudget) {
                continue;
            }

            if (segmentSpent[seg] + cost > segmentBudget[seg]) {
                continue; // keep one stop from eating its segment's share
            }

            if (!isSpaceAvailable(finalSelection, candidate, totalPathLength)) {
                log.info("  Pass 4: skipped (too close): {}", candidate.getName());
                continue;
            }

            candidate.setSegmentIndex(seg);
            if (DebugConfig.SHOW_SELECTION_DEBUG) {
                String src = candidate.getSearchSource() != null ? candidate.getSearchSource() : "";
                candidate.setSelectionDebugCode("P4" + (src.isEmpty() ? "" : "/" + src));
            }
            finalSelection.add(candidate);
            selectedPlaceIds.add(candidate.getPlaceId());
            segmentCount[seg]++;
            segmentSpent[seg] += cost;
            log.info("  Pass 4: added='{}' score={} cost={} src={}",
                    candidate.getName(),
                    String.format("%.1f", candidate.getScore()),
                    String.format("%.1f", cost),
                    candidate.getSearchSource());
        }

        // ── Final stats ───────────────────────────────────────────────────────
        double finalSpent = finalSelection.stream().mapToDouble(s -> s.getDetour() + dwellTimePerStop).sum();
        log.info("=== ESCALATED SELECTION COMPLETE ===");
        log.info("Total: {} waypoints | {}/{} mins ({}%) | Pass 4 added: {}",
                finalSelection.size(),
                String.format("%.1f", finalSpent),
                String.format("%.1f", totalTimeBudget),
                Math.round((finalSpent / totalTimeBudget) * 100),
                finalSelection.size() - prePass4Count);

        for (int seg = 0; seg < numSegments; seg++) {
            final int currentSeg = seg;
            log.info("  Segment {}: {} waypoints, {}/{} mins",
                    seg,
                    finalSelection.stream().filter(s -> s.getSegmentIndex() == currentSeg).count(),
                    String.format("%.1f", segmentSpent[seg]),
                    String.format("%.1f", segmentBudget[seg]));
        }

        // ── Corridor filter ───────────────────────────────────────────────────
        if (routeCoords != null && !routeCoords.isEmpty()) {
            final double MAX_CORRIDOR_KM = 35.0;
            List<ScenicSpot> filtered = finalSelection.stream()
                    .filter(spot -> {
                        double dist = minDistanceFromPathKm(spot.getLat(), spot.getLng(), routeCoords);
                        if (dist > MAX_CORRIDOR_KM) {
                            log.info("Corridor filter rejected: {} ({}km off route)", spot.getName(),
                                    String.format("%.1f", dist));
                            return false;
                        }
                        return true;
                    })
                    .collect(Collectors.toList());
            finalSelection.clear();
            finalSelection.addAll(filtered);
        }

        finalSelection.sort(Comparator.comparingDouble(ScenicSpot::getDistFromStart));
        log.info("Final waypoints: {}", finalSelection.stream()
                .map(s -> s.getName() + " [" + s.getSelectionDebugCode() + "]")
                .collect(Collectors.joining(", ")));
        return finalSelection;
    }

    private double runSegmentSelection(
            int segIndex,
            List<ScenicSpot> candidates,
            double budget,
            List<ScenicSpot> finalSelection,
            int dwellTimePerStop,
            double alreadySpent,
            double totalPathLengthKm,
            String phase // "P1" or "P2"
    ) {
        double spent = alreadySpent;
        log.info("    runSegmentSelection seg={} budget={} alreadySpent={} candidates={}",
                segIndex,
                String.format("%.1f", budget),
                String.format("%.1f", alreadySpent),
                candidates.size());
        for (ScenicSpot spot : candidates) {
            if (finalSelection.contains(spot)) {
                continue;
            }
            if (finalSelection.size() >= 23) {
                break;
            }

            double qualityScore = Math.max(0, (spot.getRating() - 2.5) / 2.5 * 60.0)
                    + Math.min(30.0, Math.log10(spot.getUserRatingsTotal() + 1) / Math.log10(100000) * 30.0);
            if (qualityScore < MIN_QUALITY_SCORE) {
                log.info("      ~ skipped (low quality): {} (quality={})",
                        spot.getName(), String.format("%.1f", qualityScore));
                break;
            }
            double cost = spot.getDetour() + dwellTimePerStop;
            if (spent + cost <= budget) {
                if (isSpaceAvailable(finalSelection, spot, totalPathLengthKm)) {
                    if (DebugConfig.SHOW_SELECTION_DEBUG && spot.getSelectionPhase() == null) {
                        spot.setSelectionPhase(phase);
                        String src = spot.getSearchSource() != null ? spot.getSearchSource() : "";
                        spot.setSelectionDebugCode(phase + (src.isEmpty() ? "" : "/" + src));
                    }
                    finalSelection.add(spot);
                    spent += cost;
                    log.info("      + added: {} (cost={}, spent={}/{})",
                            spot.getName(),
                            String.format("%.1f", cost),
                            String.format("%.1f", spent),
                            String.format("%.1f", budget));
                } else {
                    log.info("      ~ skipped (too close): {}", spot.getName());
                }
            } else {
                log.info("      ~ skipped (over budget): {} (cost={}, would be {}/{})",
                        spot.getName(),
                        String.format("%.1f", cost),
                        String.format("%.1f", spent + cost),
                        String.format("%.1f", budget));
            }
        }
        return spent;
    }

    private static final double MIN_SEARCH_INTERVAL_KM = 24.0;
    private static final int MIN_SEARCH_RADIUS_M = 16_000;
    private static final int MAX_SEARCH_POINTS = 30;    // each one is a paid search the first time

    private record SearchPlan(List<PlaceFinder.Point> points, int radius) {

    }

    private SearchPlan planSearchPoints(List<LatLng> path, double totalDist, int baseRadius) {

        double intervalKm = Math.max(MIN_SEARCH_INTERVAL_KM, totalDist / (MAX_SEARCH_POINTS - 1));

        // A wider radius costs nothing extra, so overlap a little between points (Google's
        // maximum is 50 km).
        int searchRadius = (int) Math.min(50000,
                Math.max(Math.max(baseRadius, MIN_SEARCH_RADIUS_M), intervalKm * 1000.0 * 0.6));

        // Walk the line and drop a point every intervalKm, then always finish on the destination, so no
        // stretch is wider than one search and the last city is never missed.
        List<PlaceFinder.Point> points = new ArrayList<>();
        double odometer = 0;
        double next = 0;
        for (int i = 0; i < path.size(); i++) {
            LatLng p = path.get(i);
            if (i > 0) {
                LatLng prev = path.get(i - 1);
                odometer += haversine(prev.lat, prev.lng, p.lat, p.lng);
            }
            if (odometer >= next) {
                points.add(new PlaceFinder.Point(p.lat, p.lng, odometer));
                next = odometer + intervalKm;
            }
        }
        LatLng end = path.get(path.size() - 1);
        PlaceFinder.Point lastPoint = points.get(points.size() - 1);
        if (points.size() > 1 && odometer - lastPoint.km() < intervalKm / 2) {
            points.set(points.size() - 1, new PlaceFinder.Point(end.lat, end.lng, odometer));
        } else {
            points.add(new PlaceFinder.Point(end.lat, end.lng, odometer));
        }
        log.info("Search plan: {} points every {} km, radius {} m",
                points.size(), String.format("%.1f", intervalKm), searchRadius);
        return new SearchPlan(points, searchRadius);
    }

    /**
     * Finds scenic spots along the path (see PlaceFinder), then scores and interleaves them per segment via
     * WaypointScoringService.
     */
    private List<ScenicSpot> findScenicSpotsAlongPath(
            List<LatLng> path,
            int samplingStep,
            int radius,
            List<String> entityPreferences,
            double totalDist,
            LatLng dest,
            double routeEnhancementThreshold,
            List<String> includeKeywords,
            List<String> excludeKeywords,
            String requestId) {

        log.info(
                "findScenicSpotsAlongPath: path size={}, first={},{}, middle={},{}, last={},{}, routeEnhancementThreshold={}",
                path.size(),
                path.get(0).lat, path.get(0).lng,
                path.get(path.size() / 2).lat, path.get(path.size() / 2).lng,
                path.get(path.size() - 1).lat, path.get(path.size() - 1).lng);
        log.info("routeEnhancementThreshold is " + routeEnhancementThreshold);
        List<ScenicSpot> candidates = new ArrayList<>();

        // Split entity prefs into keyword vs non-keyword types (done once, reused in
        // all passes)
        List<String> keywordTypes = entityPreferences.stream()
                .filter(MeandrConstants.ENTITY_KEYWORDS::containsKey)
                .collect(Collectors.toList());
        List<String> nearbyTypes = entityPreferences.stream()
                .filter(e -> !MeandrConstants.ENTITY_KEYWORDS.containsKey(e))
                .collect(Collectors.toList());

        SearchPlan plan = planSearchPoints(path, totalDist, radius);
        beautifyProgress.update(requestId, "Finding places along your route", 20);
        List<ScenicSpot> rawGoogleSpots = placeFinder.find(plan.points(), plan.radius(), nearbyTypes, keywordTypes,
                includeKeywords == null ? List.of() : includeKeywords,
                place -> isUsable(place, includeKeywords, excludeKeywords),
                percent -> beautifyProgress.update(requestId, "Finding places along your route", 20 + percent * 70 / 100))
                .stream().map(PlaceFinder.Found::spot).collect(Collectors.toList());
        rawGoogleSpots.forEach(spot -> locateAlongPath(spot, path));

        // ── Convert Google spots → GooglePlaceCandidate ───────────────────────
        List<GooglePlaceCandidate> googleCandidates = rawGoogleSpots.stream().map(s -> {
            GooglePlaceCandidate c = new GooglePlaceCandidate();
            c.setPlaceId(s.getPlaceId());
            c.setName(s.getName());
            c.setLatitude(s.getLat());
            c.setLongitude(s.getLng());
            c.setAddress(s.getAddress());
            c.setRating(s.getRating());
            c.setUserRatingCount(s.getUserRatingsTotal());
            c.setDetourMinutes((double) s.getDetour());
            c.setDistFromStart(s.getDistFromStart());
            c.setEntityType(s.getEntityType());
            c.setOpeningHoursJson(s.getOpeningHoursJson());
            c.setEvChargeOptions(s.getEvChargeOptions());
            c.setUtcOffsetMinutes(s.getUtcOffsetMinutes());
            c.setGooglePhoto(s.getGooglePhoto());
            c.setNationalPhoneNumber(s.getNationalPhoneNumber());
            c.setInternationalPhoneNumber(s.getInternationalPhoneNumber());
            c.setSelectionDebugCode(DebugConfig.SHOW_SELECTION_DEBUG ? s.getSearchSource() : null);
            c.setSearchSource(s.getSearchSource());
            return c;
        }).collect(Collectors.toList());

        // ── Score & interleave per segment ────────────────────────────────────
        beautifyProgress.update(requestId, "Ranking places", 92);
        int numSegments = Math.max(2, Math.min(10, (int) (totalDist / 60.0)));
        double segmentLength = totalDist / numSegments;

        Map<Integer, List<GooglePlaceCandidate>> googleBySegment = new HashMap<>();
        for (int i = 0; i < numSegments; i++) {
            googleBySegment.put(i, new ArrayList<>());
        }
        for (GooglePlaceCandidate c : googleCandidates) {
            int seg = Math.min((int) (c.getDistFromStart() / segmentLength), numSegments - 1);
            googleBySegment.get(seg).add(c);
        }

        Map<Integer, List<OsmPlace>> osmBySegment = new HashMap<>();
        for (int i = 0; i < numSegments; i++) {
            osmBySegment.put(i, new ArrayList<>());
        }

        Set<String> addedIds = new HashSet<>();
        for (int seg = 0; seg < numSegments; seg++) {
            List<ScoredWaypoint> scored = waypointScoringService.scoreAndInterleave(
                    googleBySegment.get(seg), osmBySegment.get(seg), entityPreferences, 50);
            for (ScoredWaypoint sw : scored) {
                String uid = sw.getId() != null ? sw.getId() : sw.getName();
                if (uid == null || addedIds.contains(uid)) {
                    continue;
                }
                addedIds.add(uid);
                ScenicSpot spot = new ScenicSpot();
                spot.setName(sw.getName());
                spot.setAddress(sw.getAddress() != null ? sw.getAddress() : "");
                spot.setPlaceId(sw.getId() != null ? sw.getId() : "osm_" + sw.getName().hashCode());
                spot.setLat(sw.getLatitude() != null ? sw.getLatitude() : 0.0);
                spot.setLng(sw.getLongitude() != null ? sw.getLongitude() : 0.0);
                spot.setOpeningHoursJson(sw.getOpeningHoursJson());
                spot.setEvChargeOptions(sw.getEvChargeOptions());
                spot.setUtcOffsetMinutes(sw.getUtcOffsetMinutes());
                spot.setGooglePhoto(sw.getGooglePhoto());
                spot.setNationalPhoneNumber(sw.getNationalPhoneNumber());
                spot.setInternationalPhoneNumber(sw.getInternationalPhoneNumber());
                spot.setRating(sw.getRating() != null ? sw.getRating() : 0.0);
                spot.setUserRatingsTotal(sw.getUserRatingCount() != null ? sw.getUserRatingCount() : 0);
                spot.setScore(sw.getScore());
                spot.setDetour(sw.getDetourMinutes() != null ? sw.getDetourMinutes().intValue() : 0);
                spot.setEntityType(sw.getEntityType());
                spot.setDistFromStart(sw.getDistFromStart() != null ? sw.getDistFromStart() : 0.0);
                spot.setSelectionDebugCode(sw.getSelectionDebugCode());
                spot.setSearchSource(sw.getSearchSource());
                candidates.add(spot);
            }
        }

        log.info("findScenicSpotsAlongPath: {} total candidates (Google={}, segments={})",
                candidates.size(), googleCandidates.size(), numSegments);
        return candidates;
    }

    private static boolean isUsable(PlaceFinder.Found place, List<String> includeKeywords, List<String> excludeKeywords) {
        ScenicSpot spot = place.spot();
        String name = spot.getName() == null ? "" : spot.getName().toLowerCase();
        String address = spot.getAddress() == null ? "" : spot.getAddress().toLowerCase();
        String type = spot.getEntityType() == null ? "" : spot.getEntityType().toLowerCase();

        if (spot.getUserRatingsTotal() < MIN_REVIEWS.getOrDefault(spot.getEntityType(), 5)
                || MeandrConstants.EXCLUDED_PLACE_TYPES.stream().anyMatch(type::contains)
                || (excludeKeywords != null && excludeKeywords.stream().map(String::toLowerCase)
                        .anyMatch(kw -> name.contains(kw) || address.contains(kw)))) {
            return false;
        }

        // Text searches match loosely, so the name has to back them up.
        Stream<String> words = switch (place.source()) {
            case "KW-USER" ->
                includeKeywords.stream().flatMap(kw -> Arrays.stream(kw.toLowerCase().split("\\s+")))
                .filter(word -> word.length() > 2);
            case "KW" ->
                place.entityTypes().stream()
                .flatMap(t -> Arrays.stream(MeandrConstants.ENTITY_KEYWORDS.get(t).toLowerCase().split("\\s+")));
            default ->
                null;
        };
        return words == null || words.anyMatch(name::contains);
    }

    private void locateAlongPath(ScenicSpot spot, List<LatLng> path) {
        if (path == null || path.isEmpty()) {
            return;
        }

        double minDistKm = Double.MAX_VALUE;
        double alongKm = 0.0; // running distance from the path start to the current point
        double alongAtNearestKm = 0.0; // running distance at the point closest to the spot

        log.info("locateAlongPath: {} alongKm={} nearestKm={}", spot.getName(), alongAtNearestKm, minDistKm);

        LatLng prev = null;

        for (LatLng point : path) {
            if (prev != null) {
                alongKm += haversineKm(prev.lat, prev.lng, point.lat, point.lng);
            }
            double d = haversineKm(spot.getLat(), spot.getLng(), point.lat, point.lng);
            if (d < minDistKm) {
                minDistKm = d;
                alongAtNearestKm = alongKm;
            }
            prev = point;
        }

        log.info("locateAlongPath:before spot.setDtour {} alongKm={} nearestKm={}", spot.getName(), alongAtNearestKm,
                minDistKm);
        spot.setDetour((int) ((minDistKm * 2.0 / 80.0) * 60.0));
        spot.setDistFromStart(alongAtNearestKm);
    }

    /**
     * Check if there's space for a new waypoint. Min distance scales with route
     * length — short routes use 1.5km floor, longer routes spread stops more
     * evenly (e.g. ~12km for a 600km route).
     */
    private boolean isSpaceAvailable(List<ScenicSpot> existing, ScenicSpot candidate, double totalPathLengthKm) {
        double minDistKm = Math.min(30.0, Math.max(1.5, totalPathLengthKm / 50.0)); // ← cap at 30km
        for (ScenicSpot s : existing) {
            double dist = haversine(s.getLat(), s.getLng(), candidate.getLat(), candidate.getLng());
            if (dist < minDistKm) {
                log.debug("      ~ too close to {}: {}km < {}km min",
                        s.getName(), String.format("%.1f", dist), String.format("%.1f", minDistKm));
                return false;
            }
        }
        return true;
    }

    /**
     * Calculate total path length in km.
     */
    private double calculateTotalPathLength(List<LatLng> path) {
        double total = 0;
        for (int i = 0; i < path.size() - 1; i++) {
            total += haversine(path.get(i).lat, path.get(i).lng,
                    path.get(i + 1).lat, path.get(i + 1).lng);
        }
        return total;
    }

    private String concatenateLegsPolyline(DirectionsRoute route) {
        List<com.google.maps.model.LatLng> allPoints = new ArrayList<>();
        for (DirectionsLeg leg : route.legs) {
            for (DirectionsStep step : leg.steps) {
                allPoints.addAll(step.polyline.decodePath());
            }
        }
        return new com.google.maps.model.EncodedPolyline(allPoints).getEncodedPath();
    }

    /**
     * Haversine distance calculation.
     */
    private double haversine(double lat1, double lon1, double lat2, double lon2) {
        final double R = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return R * c;
    }

    private double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        double R = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return R * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    /**
     * Generate Google Maps debug URL.
     */
    private String generateDebugUrl(LatLng origin, LatLng dest, List<ScenicSpot> waypoints) {
        StringBuilder url = new StringBuilder("https://www.google.com/maps/embed/v1/directions?");
        url.append("key=").append(googleMapsApiKey);
        url.append("&origin=").append(origin.lat).append(",").append(origin.lng);
        url.append("&destination=").append(dest.lat).append(",").append(dest.lng);
        url.append("&mode=driving");

        if (waypoints != null && !waypoints.isEmpty()) {
            String waypointStr = waypoints.stream()
                    .map(w -> (w.getName() + ", " + w.getAddress())
                    .replace(" ", "+")
                    .replace(",", "%2C")
                    .replace("&", "%26")
                    .replace("(", "%28")
                    .replace(")", "%29"))
                    .collect(Collectors.joining("|"));
            url.append("&waypoints=").append(waypointStr);
        }

        return url.toString();
    }

    private double minDistanceFromPathKm(double lat, double lng, List<CoordinateDto> path) {
        double minDist = Double.MAX_VALUE;
        for (CoordinateDto point : path) {
            double d = haversineKm(lat, lng, point.getLat(), point.getLng());
            if (d < minDist) {
                minDist = d;
            }
        }
        return minDist;
    }

    /**
     * Process steps from DirectionsResult.
     */
    private List<RouteStepSummaryDto> processSteps(DirectionsResult result) {
        List<RouteStepSummaryDto> steps = new ArrayList<>();

        if (result.routes != null && result.routes.length > 0) {
            var legs = result.routes[0].legs;

            for (var leg : legs) {
                for (var step : leg.steps) {
                    RouteStepSummaryDto stepDto = new RouteStepSummaryDto(
                            step.htmlInstructions,
                            step.distance.humanReadable,
                            step.duration.humanReadable);
                    steps.add(stepDto);
                }
            }
        }

        return steps;
    }

    /**
     * Simple LatLng helper class.
     */
    @Data
    @AllArgsConstructor
    public static class LatLng {

        public double lat;
        public double lng;
    }
}
