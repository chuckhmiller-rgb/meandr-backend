/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 * Click nbfs://nbhost/SystemFileSystem/Templates/Classes/Class.java to edit this template
 */
package com.meandr.meandrDataServices.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meandr.meandrDataServices.config.MeandrConstants;
import com.meandr.meandrDataServices.dto.CoordinateDto;
import com.meandr.meandrDataServices.model.ScenicSpot;
import com.meandr.meandrDataServices.model.Users;
import com.meandr.meandrDataServices.security.CurrentUserResolver;
import com.meandr.meandrDataServices.service.PlacesCacheService;
import com.meandr.meandrDataServices.util.GooglePlacesTypeMapper;
import com.meandr.meandrDataServices.util.KeywordUtil;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestTemplate;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.retry.annotation.Backoff;
import org.springframework.retry.annotation.Retryable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.client.RestClientException;

import org.springframework.cache.annotation.Cacheable;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCache;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.server.ResponseStatusException;

/**
 *
 * @author chuck
 */
@CrossOrigin(origins = "https://meandr-app.vercel.app")
@Slf4j
@RestController
@RequestMapping("/api/v1/places")
@RequiredArgsConstructor
public class GoogleApiProxyController {

    @Value("${google.api.key}")
    private String apiKey;

    private static final Set<String> EXCLUDED_PLACE_TYPES = MeandrConstants.EXCLUDED_PLACE_TYPES;
    private static final List<String> MOST_RELEVANT_TYPES = MeandrConstants.MOST_RELEVANT_TYPES;
    private static final Map<String, String> ENTITY_KEYWORDS = MeandrConstants.ENTITY_KEYWORDS;

    private static final String FIELD_MASK_FIELDS = MeandrConstants.FIELD_MASK_FIELDS;

    private static final int MIN_REVIEWS_OPEN_SEARCH = 5;

    private final Map<String, Long> photoFailures = new ConcurrentHashMap<>();
    private static final long PHOTO_RETRY_MS = 6 * 60 * 60 * 1000L;

    @Autowired
    private PlacesCacheService placesCacheService;

    private String placesSearchTextUrl = "https://places.googleapis.com/v1/places:searchText";
    private String placesSearchNearbyUrl = "https://places.googleapis.com/v1/places:searchNearby";

    private final RestTemplate restTemplate = new RestTemplate();

    private String geocodeUrl = "https://maps.googleapis.com/maps/api/geocode/json";

    @Value("${app.admin-username:}")
    private String adminUsername;

    private final CurrentUserResolver currentUserResolver;
    private final com.meandr.meandrDataServices.service.BeautifyProgressService beautifyProgress;

    private void requireAdmin(String authHeader) {
        Users caller = currentUserResolver.from(authHeader);
        if (adminUsername.isBlank() || !adminUsername.equals(caller.getUsername())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    private final AtomicLong mysqlHits = new AtomicLong();
    private final AtomicLong googleTextCalls = new AtomicLong();
    private final AtomicLong googleNearbyCalls = new AtomicLong();
    private final AtomicLong photoCacheHits = new AtomicLong();
    private final AtomicLong photoGoogleFetches = new AtomicLong();
    private final long startedAt = System.currentTimeMillis();

    @Autowired
    private CacheManager cacheManager;

    public String cacheKey(double lat, double lng, double radius, List<String> entityTypes) {
        return cacheKey(lat, lng, radius, entityTypes, null);
    }

    public String cacheKey(double lat, double lng, double radius, List<String> entityTypes, String keyword) {
        double gridLat = Math.round(lat / 0.05) * 0.05;
        double gridLng = Math.round(lng / 0.05) * 0.05;
        String types = (entityTypes == null || entityTypes.isEmpty())
                ? "none"
                : entityTypes.stream().sorted().collect(Collectors.joining(","));
        String kw = (keyword == null || keyword.isBlank()) ? "none" : keyword.trim().toLowerCase();
        return String.format("%.2f|%.2f|%.0f|%s|%s", gridLat, gridLng, radius, types, kw);
    }

    @GetMapping("/cache/stats")
    public ResponseEntity<Map<String, Object>> cacheStats(
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        requireAdmin(authHeader);
        CaffeineCache cache = (CaffeineCache) cacheManager.getCache("scenicSpots");
        var stats = cache.getNativeCache().stats();

        long memHits = stats.hitCount();
        long mysql = mysqlHits.get();
        long text = googleTextCalls.get();
        long nearby = googleNearbyCalls.get();
        long google = text + nearby;
        long lookups = memHits + mysql + google;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("uptimeMinutes", (System.currentTimeMillis() - startedAt) / 60000);
        out.put("memoryHits", memHits);
        out.put("memoryMisses", stats.missCount());
        out.put("memoryEntries", cache.getNativeCache().estimatedSize());
        out.put("mysqlHits", mysql);
        out.put("googleTextSearchCalls", text);
        out.put("googleNearbyCalls", nearby);
        out.put("percentAnsweredWithoutGoogle", lookups == 0 ? null : Math.round(100.0 * (memHits + mysql) / lookups));
        out.put("photoCacheHits", photoCacheHits.get());
        out.put("photoGoogleFetches", photoGoogleFetches.get());
        return ResponseEntity.ok(out);
    }

    @Cacheable(value = "scenicSpots", key = "#root.target.cacheKey(#lat, #lng, #radius, #googleTypes, #keyword)")
    public List<ScenicSpot> searchTextScenic(double lat, double lng, int radius, String keyword,
            List<String> googleTypes) {

        // --- Tier 1: MySQL persistent cache ---
        List<String> cachedIds = placesCacheService.findKeywordSearchCache(lat, lng, radius, keyword);
        if (cachedIds != null) {
            List<ScenicSpot> cached = placesCacheService.findByPlaceIds(cachedIds);
            if (!cached.isEmpty()) {
                log.info("Keyword search cache hit: {} spots for keyword={}", cached.size(), keyword);
                mysqlHits.incrementAndGet();
                return cached;
            }
        }
        log.info("MySQL cache miss — calling Google Places searchText near ({},{}) keyword={}", lat, lng, keyword);

        googleTextCalls.incrementAndGet();

        Map<String, Object> requestBody = new HashMap<>();
        requestBody.put("textQuery", keyword);
        requestBody.put("maxResultCount", 20);
        if (googleTypes != null && !googleTypes.isEmpty()) {
            requestBody.put("includedType", googleTypes.get(0)); // searchText only allows one type
        }
        requestBody.put("locationBias", Map.of(
                "circle", Map.of(
                        "center", Map.of("latitude", lat, "longitude", lng),
                        "radius", (double) radius)));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Goog-Api-Key", apiKey);
        headers.set("X-Goog-FieldMask", FIELD_MASK_FIELDS);

        try {
            JsonNode response = restTemplate.postForObject(
                    "https://places.googleapis.com/v1/places:searchText",
                    new HttpEntity<>(requestBody, headers),
                    JsonNode.class);
            if (response == null || !response.has("places")) {
                return Collections.emptyList();
            }
            List<ScenicSpot> spots = new ArrayList<>();
            for (JsonNode node : response.get("places")) {
                ScenicSpot spot = mapToScenicSpot(node, true);
                if (spot != null) {
                    spot.setName(spot.getName());
                    spots.add(spot);
                }
            }

            // --- Backfill MySQL cache ---
            if (!spots.isEmpty()) {
                placesCacheService.saveAll(spots);
                placesCacheService.saveKeywordSearchCache(lat, lng, radius, keyword,
                        spots.stream().map(ScenicSpot::getPlaceId).collect(Collectors.toList()));
                log.info("Backfilled {} keyword spots to MySQL cache", spots.size());
            }
            return spots;
        } catch (Exception e) {
            log.error("Google searchText error near ({},{}): {}", lat, lng, e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * Builds the charging overlay for a route: chargers spaced along the polyline, ordered by distance from
     * the start. Premium only (it makes many nearby searches). Range and plug default to the caller's profile.
     */
    @PostMapping("/ev-overlay")
    public ResponseEntity<?> evOverlay(
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {

        Users caller = currentUserResolver.from(authHeader);
        if (!"premium".equals(com.meandr.meandrDataServices.security.TierPolicy.effectiveTier(caller))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "error", "PREMIUM_REQUIRED",
                    "message", "The charging overlay is a premium feature."));
        }

        Object polylineRaw = body.get("polyline");
        if (!(polylineRaw instanceof String polyline) || polyline.isBlank() || polyline.length() > 400_000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A route polyline is required.");
        }

        double rangeMiles = body.get("rangeMiles") instanceof Number n ? n.doubleValue()
                : (caller.getVehicleRangeMiles() != null ? caller.getVehicleRangeMiles() : 200);
        rangeMiles = Math.max(20, Math.min(700, rangeMiles));

        double bufferPercent = body.get("bufferPercent") instanceof Number b ? b.doubleValue()
                : (caller.getRangeBufferPercent() != null ? caller.getRangeBufferPercent() : 15);

        String chargerType = body.get("chargerType") instanceof String t && !t.isBlank() ? t : caller.getChargerType();

        String adapterCsv = body.get("adapterTypes") instanceof String a ? a : caller.getAdapterTypes();
        Set<String> adapters = new HashSet<>();
        if (adapterCsv != null) {
            for (String t : adapterCsv.split(",")) {
                if (!t.isBlank()) {
                    adapters.add(t.trim().toUpperCase());
                }
            }
        }

        List<com.google.maps.model.LatLng> route;
        try {
            route = com.google.maps.internal.PolylineEncoding.decode(polyline);
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Could not read the route polyline.");
        }

        // The app polls /route/progress/{requestId} to draw a progress bar.
        String requestId = body.get("requestId") instanceof String r && r.length() <= 64 ? r : null;
        com.meandr.meandrDataServices.service.EvOverlayPlanner.Progress progress =
                (phase, percent) -> beautifyProgress.update(requestId, phase, percent);

        Map<String, Object> plan = com.meandr.meandrDataServices.service.EvOverlayPlanner.plan(
                route, rangeMiles, bufferPercent, chargerType, adapters,
                (lat, lng, radius) -> {
                    ResponseEntity<List<Map<String, Object>>> res = restStopNearby(lat, lng, radius, "ev_charging");
                    return res.getBody() == null ? List.<Map<String, Object>>of() : res.getBody();
                }, progress);
        return ResponseEntity.ok(plan);
    }

    @GetMapping("/rest-stop/nearby")
    public ResponseEntity<List<Map<String, Object>>> restStopNearby(
            @RequestParam double lat,
            @RequestParam double lng,
            @RequestParam(defaultValue = "7500") int radius,
            @RequestParam(defaultValue = "all") String category) {

        List<String> includedTypes = switch (category) {
            case "food" ->
                List.of("restaurant", "cafe", "bar", "bakery", "brewery", "winery",
                        "beer_garden", "farmers_market", "night_club", "meal_takeaway", "convenience_store");
            case "fuel" ->
                List.of("gas_station");
            case "lodging" ->
                List.of("lodging");
            case "campground" ->
                List.of("campground");
            case "rv_park" ->
                List.of("rv_park");
            case "ev_charging" ->
                List.of("electric_vehicle_charging_station");
            default ->
                List.of("restaurant", "cafe", "bar", "bakery", "brewery", "winery",
                        "beer_garden", "farmers_market", "night_club", "meal_takeaway",
                        "gas_station", "lodging", "convenience_store", "rest_stop",
                        "electric_vehicle_charging_station", "ev_charging", "campground", "rv_park");
        };

        String cacheCategoryKey = "category:" + category;
        List<String> cachedIds = placesCacheService.findKeywordSearchCache(lat, lng, radius, cacheCategoryKey);
        if (cachedIds != null && !cachedIds.isEmpty()) {
            List<ScenicSpot> cachedSpots = placesCacheService.findByPlaceIds(cachedIds);
            if (!cachedSpots.isEmpty()) {
                log.info("rest-stop cache hit: {} spots for {} near ({},{})", cachedSpots.size(), category, lat, lng);
                mysqlHits.incrementAndGet();
                // The cached list can include text-search extras from beyond the circle, so apply the radius here too.
                return ResponseEntity.ok(cachedSpots.stream().map(this::scenicSpotToMap)
                        .filter(m -> distanceMeters(lat, lng,
                                ((Number) m.get("lat")).doubleValue(),
                                ((Number) m.get("lng")).doubleValue()) <= radius)
                        .collect(Collectors.toList()));
            }
        }
        log.info("rest-stop cache miss for {} near ({},{})", category, lat, lng);
        googleNearbyCalls.incrementAndGet();

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Goog-Api-Key", apiKey);
        headers.set("X-Goog-FieldMask", MeandrConstants.FIELD_MASK_FIELDS);

        Map<String, Object> requestBody = new HashMap<>();
        requestBody.put("includedTypes", includedTypes);
        requestBody.put("maxResultCount", 20);
        requestBody.put("rankPreference", "POPULARITY");
        requestBody.put("locationRestriction", Map.of(
                "circle", Map.of(
                        "center", Map.of("latitude", lat, "longitude", lng),
                        "radius", (double) radius)));
        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(requestBody, headers);
        try {
            ResponseEntity<String> response = restTemplate.exchange(placesSearchNearbyUrl, HttpMethod.POST, entity,
                    String.class);
            ObjectMapper mapper = new ObjectMapper();
            JsonNode root = mapper.readTree(response.getBody());
            JsonNode places = root.path("places");
            List<Map<String, Object>> results = new ArrayList<>();
            Set<String> seenIds = new HashSet<>();
            for (JsonNode place : places) {
                Map<String, Object> p = mapPlace(place, false);
                if (p != null) {
                    results.add(p);
                    seenIds.add((String) p.get("placeId"));
                }
            }

            // EV text-search fallback — only relevant for ev_charging / all
            if (category.equals("ev_charging") || category.equals("all")) {
                HttpHeaders textHeaders = new HttpHeaders();
                textHeaders.setContentType(MediaType.APPLICATION_JSON);
                textHeaders.set("X-Goog-Api-Key", apiKey);
                textHeaders.set("X-Goog-FieldMask", MeandrConstants.FIELD_MASK_FIELDS);
                Map<String, Object> textBody = new HashMap<>();
                textBody.put("textQuery", "EV charging station");
                textBody.put("locationBias", Map.of(
                        "circle", Map.of(
                                "center", Map.of("latitude", lat, "longitude", lng),
                                "radius", (double) radius)));
                textBody.put("maxResultCount", 10);
                HttpEntity<Map<String, Object>> textEntity = new HttpEntity<>(textBody, textHeaders);
                ResponseEntity<String> textResponse = restTemplate.exchange(placesSearchTextUrl, HttpMethod.POST,
                        textEntity, String.class);
                JsonNode textRoot = mapper.readTree(textResponse.getBody());
                for (JsonNode place : textRoot.path("places")) {
                    String id = place.path("id").asText();
                    if (!seenIds.contains(id)) {
                        Map<String, Object> p = mapPlace(place, false);
                        if (p == null) {
                            continue;
                        }
                        p.put("entityType", "electric_vehicle_charging_station");
                        results.add(p);
                        seenIds.add(id);
                    }
                }
            }

            // caching, same as before
            List<ScenicSpot> toCache = results.stream().map(p -> {
                ScenicSpot spot = new ScenicSpot();
                spot.setPlaceId((String) p.get("placeId"));
                spot.setName((String) p.get("name"));
                spot.setAddress((String) p.get("address"));
                spot.setLat((double) p.get("lat"));
                spot.setLng((double) p.get("lng"));
                spot.setRating(p.get("rating") != null ? (double) p.get("rating") : 0.0);
                spot.setUserRatingsTotal(p.get("userRatingsTotal") != null ? (int) p.get("userRatingsTotal") : 0);
                spot.setEntityType((String) p.get("entityType"));
                spot.setOpeningHoursJson((String) p.get("openingHoursJson"));
                spot.setEvChargeOptions((String) p.get("evChargeOptions"));
                spot.setUtcOffsetMinutes((Integer) p.get("utcOffsetMinutes"));
                spot.setGooglePhoto((String) p.get("googlePhoto"));
                spot.setEvChargeOptions((String) p.get("evChargeOptions"));
                spot.setNationalPhoneNumber((String) p.get("nationalPhoneNumber"));
                spot.setInternationalPhoneNumber((String) p.get("internationalPhoneNumber"));

                return spot;
            }).collect(Collectors.toList());

            if (!toCache.isEmpty()) {
                placesCacheService.saveAll(toCache);
                placesCacheService.saveKeywordSearchCache(lat, lng, radius, cacheCategoryKey,
                        toCache.stream().map(ScenicSpot::getPlaceId).collect(Collectors.toList()));
            }

            results.removeIf(p -> distanceMeters(lat, lng,
                    ((Number) p.get("lat")).doubleValue(),
                    ((Number) p.get("lng")).doubleValue()) > radius);

            return ResponseEntity.ok(results);
        } catch (Exception e) {
            log.error("Error calling rest stop nearby search: {}", e.getMessage());
            return ResponseEntity.status(500).body(null);
        }
    }

    @PostMapping("/nearby")
    public ResponseEntity<Map<String, Object>> nearby(@RequestBody Map<String, Object> request) {
        double lat = ((Number) request.get("lat")).doubleValue();
        double lng = ((Number) request.get("lng")).doubleValue();
        int requestedRadius = request.containsKey("radius") ? ((Number) request.get("radius")).intValue() : 40000;
        int radius = Math.min(requestedRadius, 40000);
        List<String> entityPreferences = (List<String>) request.getOrDefault("entityPreferences", new ArrayList<>());
        List<String> includeKeywords = KeywordUtil.sanitize((List<String>) request.get("includeKeywords"),
                KeywordUtil.MAX_INCLUDE_KEYWORDS);

        List<Map<String, Object>> results = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();
        ObjectMapper mapper = new ObjectMapper();

        Map<String, Object> rectangle = radiusToRectangle(lat, lng, radius);

        List<String> prefTypes = new ArrayList<>();
        for (String pref : entityPreferences) {
            List<String> googleTypes = GooglePlacesTypeMapper.toGoogleTypes(List.of(pref.toLowerCase()));
            prefTypes.addAll(googleTypes);
        }
        prefTypes = prefTypes.stream().distinct().collect(Collectors.toList());

        try {
            // Entity preference types via Nearby Search (type-restricted, not free text)
            if (!prefTypes.isEmpty()) {
                HttpHeaders nearbyHeaders = new HttpHeaders();
                nearbyHeaders.setContentType(MediaType.APPLICATION_JSON);
                nearbyHeaders.set("X-Goog-Api-Key", apiKey);
                nearbyHeaders.set("X-Goog-FieldMask", FIELD_MASK_FIELDS);

                Map<String, Object> nearbyBody = new HashMap<>();
                nearbyBody.put("includedTypes", prefTypes);
                nearbyBody.put("maxResultCount", 20);
                nearbyBody.put("locationRestriction", Map.of(
                        "circle",
                        Map.of("center", Map.of("latitude", lat, "longitude", lng), "radius", (double) radius)));

                HttpEntity<Map<String, Object>> nearbyEntity = new HttpEntity<>(nearbyBody, nearbyHeaders);
                try {
                    googleNearbyCalls.incrementAndGet();
                    ResponseEntity<String> nearbyResponse = restTemplate.exchange(placesSearchNearbyUrl,
                            HttpMethod.POST, nearbyEntity, String.class);
                    for (JsonNode place : mapper.readTree(nearbyResponse.getBody()).path("places")) {
                        String id = place.path("id").asText();
                        if (!seenIds.contains(id)) {
                            Map<String, Object> p = mapPlace(place, true);
                            if (p != null) {
                                results.add(p);
                                seenIds.add(id);
                            }
                        }
                    }
                } catch (Exception ex) {
                    log.warn("Nearby search failed for prefTypes {}: {}", prefTypes, ex.getMessage());
                }
            }

            // Include keyword searches — free text, kept as Text Search
            for (String keyword : includeKeywords) {
                HttpHeaders textHeaders = new HttpHeaders();
                textHeaders.setContentType(MediaType.APPLICATION_JSON);
                textHeaders.set("X-Goog-Api-Key", apiKey);
                textHeaders.set("X-Goog-FieldMask", FIELD_MASK_FIELDS.toString());

                Map<String, Object> textBody = new HashMap<>();
                textBody.put("textQuery", keyword);
                textBody.put("maxResultCount", 10);
                textBody.put("locationRestriction", Map.of("rectangle", rectangle));

                HttpEntity<Map<String, Object>> textEntity = new HttpEntity<>(textBody, textHeaders);
                try {
                    googleTextCalls.incrementAndGet();
                    ResponseEntity<String> textResponse = restTemplate.exchange(placesSearchTextUrl, HttpMethod.POST,
                            textEntity, String.class);
                    for (JsonNode place : mapper.readTree(textResponse.getBody()).path("places")) {
                        String id = place.path("id").asText();
                        if (!seenIds.contains(id)) {
                            Map<String, Object> p = mapPlace(place, true);
                            if (p != null) {
                                results.add(p);
                                seenIds.add(id);
                            }
                        }
                    }
                } catch (Exception ex) {
                    log.warn("Text search failed for keyword {}: {}", keyword, ex.getMessage());
                }
            }

            Map<String, Object> response = new HashMap<>();
            response.put("results", results);
            response.put("searchRectangle", rectangle);
            return ResponseEntity.ok(response);

        } catch (Exception e) {
            log.error("Error calling nearby search: {}", e.getMessage());
            return ResponseEntity.status(500).body(null);
        }
    }

    @PostMapping("/open-search")
    public ResponseEntity<Map<String, Object>> openSearch(@RequestBody Map<String, Object> request) {
        double lat = ((Number) request.get("lat")).doubleValue();
        double lng = ((Number) request.get("lng")).doubleValue();
        int requestedRadius = ((Number) request.get("radius")).intValue();
        int radius = Math.min(requestedRadius, 50000); // cap at 50km regardless of client input
        List<String> includeKeywords = KeywordUtil.sanitize((List<String>) request.get("includeKeywords"),
                KeywordUtil.MAX_INCLUDE_KEYWORDS);
        List<String> excludeKeywords = KeywordUtil.sanitize((List<String>) request.get("excludeKeywords"),
                KeywordUtil.MAX_EXCLUDE_KEYWORDS);

        log.info("Open search request: includeKeywords={}", includeKeywords);

        List<Map<String, Object>> results = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();

        for (String keyword : includeKeywords) {
            List<ScenicSpot> spots = searchTextScenic(lat, lng, radius, keyword, null);
            for (ScenicSpot spot : spots) {
                if (seenIds.contains(spot.getPlaceId())) {
                    continue;
                }
                if (distanceMeters(lat, lng, spot.getLat(), spot.getLng()) > radius) {
                    continue;
                }

                boolean excluded = excludeKeywords.stream()
                        .anyMatch(ex -> spot.getName().toLowerCase().contains(ex.toLowerCase())
                                || (spot.getEntityType() != null
                                        && spot.getEntityType().toLowerCase().contains(ex.toLowerCase())));
                if (excluded) {
                    continue;
                }

                seenIds.add(spot.getPlaceId());
                results.add(scenicSpotToMap(spot));
            }
        }

        Map<String, Object> response = new HashMap<>();
        response.put("results", results);
        return ResponseEntity.ok(response);
    }

    @GetMapping("/googlePhoto")
    public ResponseEntity<byte[]> googlePhoto(@RequestParam String name,
            @RequestParam(defaultValue = "400") int maxHeightPx) {
        String placeId = extractPlaceId(name);

        if (placeId != null) {
            byte[] cached = placesCacheService.findPhotoBytes(placeId, maxHeightPx);
            if (cached != null) {
                log.info("Photo cache hit for placeId={}", placeId);
                photoCacheHits.incrementAndGet();
                return jpeg(cached);
            }
            Long failedAt = photoFailures.get(placeId);
            if (failedAt != null && System.currentTimeMillis() - failedAt < PHOTO_RETRY_MS) {
                return ResponseEntity.notFound().build();
            }
        }

        ResponseEntity<byte[]> response;
        try {
            response = fetchPhotoFromGoogle(name, maxHeightPx);
        } catch (HttpClientErrorException e) {
            int status = e.getStatusCode().value();
            if (placeId == null || (status != 400 && status != 404)) {
                throw e;
            }

            String fresh = fetchFreshPhotoName(placeId);
            if (fresh == null || fresh.equals(name)) {
                photoFailures.put(placeId, System.currentTimeMillis());
                return ResponseEntity.notFound().build();
            }
            try {
                response = fetchPhotoFromGoogle(fresh, maxHeightPx);
            } catch (HttpClientErrorException e2) {
                photoFailures.put(placeId, System.currentTimeMillis());
                return ResponseEntity.notFound().build();
            }
            placesCacheService.updateGooglePhoto(placeId, fresh);
            log.info("Refreshed stale photo name for placeId={}", placeId);
        }

        byte[] imageBytes = response.getBody();
        if (placeId != null && imageBytes != null) {
            placesCacheService.savePhotoBytes(placeId, maxHeightPx, imageBytes);
        }
        MediaType type = response.getHeaders().getContentType() != null
                ? response.getHeaders().getContentType()
                : MediaType.IMAGE_JPEG;
        return ResponseEntity.ok()
                .contentType(type)
                .cacheControl(CacheControl.maxAge(30, TimeUnit.DAYS))
                .body(imageBytes);
    }

    private ResponseEntity<byte[]> jpeg(byte[] bytes) {
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .cacheControl(CacheControl.maxAge(30, TimeUnit.DAYS))
                .body(bytes);
    }

    private ResponseEntity<byte[]> fetchPhotoFromGoogle(String photoName, int maxHeightPx) {
        photoGoogleFetches.incrementAndGet();
        // Step 1: ask Places for the image address instead of following the redirect.
        String url = "https://places.googleapis.com/v1/" + photoName
                + "/media?maxHeightPx=" + maxHeightPx + "&skipHttpRedirect=true";
        HttpHeaders keyHeaders = new HttpHeaders();
        keyHeaders.set("X-Goog-Api-Key", apiKey); // header, not query string, so it can't leak into URLs or logs
        ResponseEntity<Map> meta = restTemplate.exchange(
                url, HttpMethod.GET, new HttpEntity<>(keyHeaders), Map.class);

        Object uri = meta.getBody() == null ? null : meta.getBody().get("photoUri");
        if (!(uri instanceof String photoUri) || !isGoogleImageHost(photoUri)) {
            throw HttpClientErrorException.create(HttpStatus.NOT_FOUND, "No usable photoUri",
                    new HttpHeaders(), new byte[0], null);
        }

        // Step 2: download the image with no API key and a normal User-Agent.
        HttpHeaders imgHeaders = new HttpHeaders();
        imgHeaders.set(HttpHeaders.USER_AGENT, "Mozilla/5.0 (compatible; MeandrServer/1.0)");
        imgHeaders.setAccept(List.of(MediaType.IMAGE_JPEG, MediaType.ALL));
        return restTemplate.exchange(URI.create(photoUri), HttpMethod.GET,
                new HttpEntity<>(imgHeaders), byte[].class);
    }

    private static boolean isGoogleImageHost(String photoUri) {
        try {
            URI u = URI.create(photoUri);
            String host = u.getHost();
            return "https".equals(u.getScheme()) && host != null
                    && (host.endsWith(".googleusercontent.com") || host.endsWith(".ggpht.com"));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private String fetchFreshPhotoName(String placeId) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Goog-Api-Key", apiKey);
            headers.set("X-Goog-FieldMask", "photos.name");
            ResponseEntity<JsonNode> resp = restTemplate.exchange(
                    "https://places.googleapis.com/v1/places/" + placeId,
                    HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
            JsonNode photos = resp.getBody() == null ? null : resp.getBody().path("photos");
            return (photos != null && photos.isArray() && photos.size() > 0)
                    ? photos.get(0).path("name").asText(null)
                    : null;
        } catch (Exception e) {
            log.warn("Could not refresh photo name for {}: {}", placeId, e.getMessage());
            return null;
        }
    }

    private String extractPlaceId(String photoName) {
        // photoName looks like: places/PLACE_ID/photos/PHOTO_ID
        String[] parts = photoName.split("/");
        return parts.length >= 2 ? parts[1] : null;
    }

    private Map<String, Object> radiusToRectangle(double lat, double lng, int radiusMeters) {
        double latDelta = radiusMeters / 111320.0;
        double lngDelta = radiusMeters / (111320.0 * Math.cos(Math.toRadians(lat)));
        return Map.of(
                "low", Map.of("latitude", lat - latDelta, "longitude", lng - lngDelta),
                "high", Map.of("latitude", lat + latDelta, "longitude", lng + lngDelta));
    }

    @GetMapping("/test-arch")
    public ResponseEntity<?> testArch(
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        requireAdmin(authHeader);
        String url = "https://places.googleapis.com/v1/places:searchNearby";

        Map<String, Object> body = new HashMap<>();
        body.put("includedTypes", List.of("national_park", "park", "monument", "tourist_attraction"));
        body.put("maxResultCount", 20);
        body.put("locationRestriction", Map.of(
                "circle", Map.of(
                        "center", Map.of("latitude", 38.6247, "longitude", -90.1848),
                        "radius", 5000.0)));

        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Goog-Api-Key", apiKey); // whatever your @Value field is named
        headers.set("X-Goog-FieldMask", "places.displayName,places.types,places.rating");
        headers.setContentType(MediaType.APPLICATION_JSON);

        HttpEntity<Map<String, Object>> request = new HttpEntity<>(body, headers);
        ResponseEntity<String> response = restTemplate.postForEntity(url, request, String.class);

        return ResponseEntity.ok(response.getBody());
    }

    @Cacheable(value = "scenicSpots", key = "#root.target.cacheKey(#lat, #lng, #radius, #entityTypes)")
    public List<ScenicSpot> searchNearbyScenic(double lat, double lng, double radius, List<String> entityTypes) {

        // --- Tier 1: MySQL persistent cache ---
        List<ScenicSpot> cached = placesCacheService.findNearbySearch(lat, lng, (int) radius, entityTypes);
        if (cached != null) {
            log.info("MySQL cache hit: {} spots near ({},{})", cached.size(), lat, lng);
            mysqlHits.incrementAndGet();
            return cached;
        }

        log.info("MySQL cache miss — calling Google Places API near ({},{})", lat, lng);
        googleNearbyCalls.incrementAndGet();

        // --- Tier 2: Google Places API ---
        List<String> googleTypes = GooglePlacesTypeMapper.toGoogleTypes(entityTypes);
        if (googleTypes == null || googleTypes.isEmpty()) {
            log.warn("No valid Google types found for entity types: {}", entityTypes);
            return Collections.emptyList();
        }

        List<String> safeExcluded = EXCLUDED_PLACE_TYPES.stream()
                .filter(t -> !googleTypes.contains(t))
                .filter(t -> !"store".equals(t)) // attractions with gift shops carry it too; see isExcluded
                .collect(Collectors.toList());

        Map<String, Object> requestBody = Map.of(
                "includedTypes", googleTypes,
                "excludedTypes", safeExcluded,
                "excludedPrimaryTypes", List.of("store"),
                "maxResultCount", 20,
                "locationRestriction", Map.of(
                        "circle", Map.of(
                                "center", Map.of("latitude", lat, "longitude", lng),
                                "radius", radius)));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Goog-Api-Key", apiKey);
        headers.set("X-Goog-FieldMask", FIELD_MASK_FIELDS);

        try {
            JsonNode response = restTemplate.postForObject(placesSearchNearbyUrl,
                    new HttpEntity<>(requestBody, headers),
                    JsonNode.class);

            if (response == null || !response.has("places")) {
                log.info("No scenic spots found near ({},{})", lat, lng);
                placesCacheService.saveNearbySearch(lat, lng, (int) radius, entityTypes, List.of());
                return Collections.emptyList();
            }

            List<ScenicSpot> spots = new ArrayList<>();
            for (JsonNode node : response.get("places")) {
                ScenicSpot spot = mapToScenicSpot(node, true);
                if (spot != null) {
                    spots.add(spot);
                }
            }

            // --- Backfill MySQL cache ---
            if (!spots.isEmpty()) {
                placesCacheService.saveAll(spots);
                log.info("Backfilled {} spots to MySQL cache", spots.size());
            }
            placesCacheService.saveNearbySearch(lat, lng, (int) radius, entityTypes, spots);

            return spots;

        } catch (Exception e) {
            log.error("Google API error near ({},{}): {}", lat, lng, e.getMessage());
            return Collections.emptyList();
        }
    }

    private Map<String, Object> mapPlace(JsonNode place, boolean applyExclusions) {
        ScenicSpot spot = mapToScenicSpot(place, applyExclusions);
        if (spot == null) {
            return null;
        }
        Map<String, Object> p = new HashMap<>();
        p.put("placeId", spot.getPlaceId());
        p.put("name", spot.getName());
        p.put("address", spot.getAddress());
        p.put("lat", spot.getLat());
        p.put("lng", spot.getLng());
        p.put("rating", spot.getRating());
        p.put("userRatingsTotal", spot.getUserRatingsTotal());
        p.put("openingHoursJson", spot.getOpeningHoursJson());
        p.put("entityType", spot.getEntityType());
        p.put("utcOffsetMinutes", spot.getUtcOffsetMinutes());
        p.put("nationalPhoneNumber", spot.getNationalPhoneNumber());
        p.put("internationalPhoneNumber", spot.getInternationalPhoneNumber());

        putEvChargeFields(p, place.path("evChargeOptions"));

        JsonNode photos = place.path("photos");
        log.debug("Raw photos node for {}: {}", place.path("displayName").path("text").asText(), photos.toString());
        if (photos.isArray() && photos.size() > 0) {
            p.put("googlePhoto", photos.get(0).path("name").asText(null));
        } else {
            p.put("googlePhoto", null);
        }

        return p;
    }

    private void putEvChargeFields(Map<String, Object> p, JsonNode evCharge) {
        if (evCharge != null && !evCharge.isMissingNode() && !evCharge.isNull()) {
            p.put("evChargeOptions", evCharge.toString());
            List<Map<String, Object>> connectorDetails = new ArrayList<>();
            for (JsonNode conn : evCharge.path("connectorAggregation")) {
                Map<String, Object> c = new HashMap<>();
                c.put("type", formatConnectorType(conn.path("type").asText("")));
                c.put("maxChargeRateKw", conn.path("maxChargeRateKw").asDouble(0));
                c.put("count", conn.path("count").asInt(0));
                if (conn.has("availableCount")) {
                    c.put("availableCount", conn.path("availableCount").asInt());
                }
                connectorDetails.add(c);
            }
            p.put("connectorDetails", connectorDetails);
            p.put("connectorCount", evCharge.path("connectorCount").asInt(0));
        } else {
            p.put("evChargeOptions", null);
            p.put("connectorDetails", List.of());
            p.put("connectorCount", 0);
        }
    }

    private String formatConnectorType(String raw) {
        return switch (raw) {
            case "EV_CONNECTOR_TYPE_J1772" ->
                "J1772";
            case "EV_CONNECTOR_TYPE_CCS_COMBO_1", "EV_CONNECTOR_TYPE_CCS_COMBO_2" ->
                "CCS Combo";
            case "EV_CONNECTOR_TYPE_CHADEMO" ->
                "CHAdeMO";
            case "EV_CONNECTOR_TYPE_TESLA" ->
                "Tesla";
            case "EV_CONNECTOR_TYPE_NACS" ->
                "NACS";
            case "EV_CONNECTOR_TYPE_TYPE_2" ->
                "Type 2";
            case "EV_CONNECTOR_TYPE_OTHER", "EV_CONNECTOR_TYPE_UNSPECIFIED" ->
                "Other";
            default ->
                raw.replace("EV_CONNECTOR_TYPE_", "").replace("_", " ");
        };
    }

    private Map<String, Object> scenicSpotToMap(ScenicSpot spot) {
        Map<String, Object> p = new HashMap<>();
        p.put("placeId", spot.getPlaceId());
        p.put("name", spot.getName());
        p.put("address", spot.getAddress());
        p.put("lat", spot.getLat());
        p.put("lng", spot.getLng());
        p.put("rating", spot.getRating());
        p.put("userRatingsTotal", spot.getUserRatingsTotal());
        p.put("openingHoursJson", spot.getOpeningHoursJson());
        p.put("entityType", spot.getEntityType());
        p.put("utcOffsetMinutes", spot.getUtcOffsetMinutes());
        p.put("nationalPhoneNumber", spot.getNationalPhoneNumber());
        p.put("internationalPhoneNumber", spot.getInternationalPhoneNumber());
        p.put("googlePhoto", spot.getGooglePhoto());
        JsonNode evCharge = null;
        if (spot.getEvChargeOptions() != null) {
            try {
                evCharge = new ObjectMapper().readTree(spot.getEvChargeOptions());
            } catch (Exception e) {
                log.warn("Could not parse evChargeOptions for {}: {}", spot.getName(), e.getMessage());
            }
        }
        putEvChargeFields(p, evCharge);
        return p;
    }

    private static boolean isExcluded(JsonNode node) {
        List<String> types = new ArrayList<>();
        node.path("types").forEach(t -> types.add(t.asText()));
        String primary = node.path("primaryType").asText("");
        boolean attraction = types.stream().anyMatch(MeandrConstants.ATTRACTIONS_WITH_SHOPS::contains)
                && !primary.endsWith("store") && !primary.endsWith("shop") && !primary.endsWith("market")
                && !primary.equals("shopping_mall");
        for (String type : types) {
            if (EXCLUDED_PLACE_TYPES.contains(type) && !(attraction && "store".equals(type))) {
                log.info("Excluding place '{}' due to type: {}",
                        node.path("displayName").path("text").asText(), type);
                return true;
            }
        }
        return false;
    }

    private ScenicSpot mapToScenicSpot(JsonNode node, boolean applyExclusions) {
        if (applyExclusions && isExcluded(node)) {
            return null;
        }

        String name = node.path("displayName").path("text").asText("Unknown Location");
        String address = node.path("formattedAddress").asText();
        String id = node.path("id").asText();
        boolean openNow = node.path("openNow").asBoolean();
        String businessStatus = node.path("businessStatus").asText();
        double rating = node.path("rating").asDouble(0.0);
        int userRatingsTotal = node.path("userRatingCount").asInt(0);
        double lat = node.path("location").path("latitude").asDouble();
        double lng = node.path("location").path("longitude").asDouble();
        String nationalPhoneNumber = node.path("nationalPhoneNumber").asText();
        String internationalPhoneNumber = node.path("internationalPhoneNumber").asText();

        ScenicSpot spot = new ScenicSpot();
        spot.setName(name);
        spot.setAddress(address);
        spot.setPlaceId(id);
        spot.setOpenNow(openNow);
        spot.setBusinessStatus(businessStatus);
        spot.setRating(rating);
        spot.setUserRatingsTotal(userRatingsTotal);
        spot.setNationalPhoneNumber(nationalPhoneNumber);
        spot.setInternationalPhoneNumber(internationalPhoneNumber);
        spot.setLat(lat);
        spot.setLng(lng);

        if (node.has("types") && node.get("types").isArray() && node.get("types").size() > 0) {
            List<String> placeTypes = new ArrayList<>();
            node.get("types").forEach(t -> placeTypes.add(t.asText()));
            log.info("Place types for {}: {}", name, placeTypes);
            String bestType = MOST_RELEVANT_TYPES.stream()
                    .filter(placeTypes::contains)
                    .findFirst()
                    .orElse(placeTypes.get(0));
            spot.setEntityType(bestType);
        }

        String openingHoursJson = null;
        if (node.has("currentOpeningHours")) {
            openingHoursJson = node.get("currentOpeningHours").toString();
        } else if (node.has("regularOpeningHours")) {
            openingHoursJson = node.get("regularOpeningHours").toString();
        }
        spot.setOpeningHoursJson(openingHoursJson);

        if (node.has("utcOffsetMinutes")) {
            spot.setUtcOffsetMinutes(node.get("utcOffsetMinutes").asInt());
        }

        JsonNode photos = node.path("photos");
        if (photos.isArray() && photos.size() > 0) {
            spot.setGooglePhoto(photos.get(0).path("name").asText(null));
        }

        JsonNode evCharge = node.path("evChargeOptions");
        if (!evCharge.isMissingNode() && !evCharge.isNull()) {
            spot.setEvChargeOptions(evCharge.toString());
        }

        spot.setScore(0.0);
        spot.setDetour(0);
        spot.setDistFromStart(0.0);

        log.info("Mapped: {}, Rating: {}, Reviews: {}, EntityType: {}",
                name, rating, userRatingsTotal, spot.getEntityType());
        return spot;
    }

    private static double distanceMeters(double lat1, double lng1, double lat2, double lng2) {
        final double R = 6371000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                        * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return R * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }
}
