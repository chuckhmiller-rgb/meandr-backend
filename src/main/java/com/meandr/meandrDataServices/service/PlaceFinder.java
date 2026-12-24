package com.meandr.meandrDataServices.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.meandr.meandrDataServices.config.MeandrConstants;
import com.meandr.meandrDataServices.controller.GoogleApiProxyController;
import com.meandr.meandrDataServices.model.ScenicSpot;
import com.meandr.meandrDataServices.util.GooglePlacesTypeMapper;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

/**
 * Finds the places worth considering along a route, using Google.
 *
 * Google lets us keep place IDs but not names, ratings, hours or photos, so those are always fetched live and
 * never stored.
 *
 * - Nearby search returns the 20 most popular places around a point, with ratings and hours included in the
 *   price of the search. It is what finds a city's landmarks. Paid per search.
 * - Text search is what finds waterfalls and overlooks. It is free when it returns only IDs, and the IDs are
 *   saved. Places the nearby searches didn't already return are then looked up one by one, which is paid per
 *   place, so there is a limit per route (see budget).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PlaceFinder {

    public record Point(double lat, double lng, double km) {
    }

    /** @param entityTypes the keyword categories whose search returned it; empty for popular places */
    public record Found(ScenicSpot spot, String source, Set<String> entityTypes) {
    }

    private static final String DETAIL_FIELDS = "id,displayName,formattedAddress,types,primaryType,location,rating,"
            + "userRatingCount,regularOpeningHours,utcOffsetMinutes,photos,nationalPhoneNumber,internationalPhoneNumber";
    private static final String NEARBY_FIELDS = java.util.Arrays.stream(DETAIL_FIELDS.split(","))
            .map(f -> "places." + f).collect(Collectors.joining(","));

    private static final int MAX_TYPES_PER_SEARCH = 50;     // Google's limit
    private static final int MAX_DETAILS = 40;
    private static final int MAX_KEYWORDS_PER_POINT = 6;
    private static final int MAX_DEPTH = 10;                // places looked at from any one list
    private static final int BATCH = 8;
    private static final double GROUP_KM = 60.0;            // text results are pooled per stretch of this length
    private static final double WORTH_DIGGING = 35.0;       // about 4.5 stars with 160 reviews

    /** Plain search phrases. Anything not listed is the category name in the plural. */
    private static final Map<String, String> PHRASES = Map.of(
            "RUINS", "ruins", "ARTWORK", "public art", "BIRD_HIDE", "birding spots",
            "DARK_SKY_AREA", "stargazing spots", "RIVER_ACCESS", "river access", "PEAK", "mountain peaks",
            "TRAILHEAD", "hiking trails", "DISTILLERY", "distilleries", "OBSERVATORY", "observatories",
            "MILESTONE", "historic markers");

    private final GoogleApiProxyController googleProxy;
    private final PlacesCacheService placesCacheService;

    @Value("${google.api.key}")
    private String apiKey;

    @Value("${google.places.base-url:https://places.googleapis.com/v1}")
    private String baseUrl;

    private final RestTemplate http = new RestTemplate(timeouts());

    private static SimpleClientHttpRequestFactory timeouts() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(10000);
        return factory;
    }

    /** Google calls made for one route, for the cost line in the log. */
    private static class Usage {

        final AtomicInteger nearby = new AtomicInteger();
        final AtomicInteger text = new AtomicInteger();
        final AtomicInteger saved = new AtomicInteger();
        final AtomicInteger details = new AtomicInteger();
    }

    /** IDs in order, best first. `promise` decides which list gets the next lookup. */
    private static class IdList {

        final String source;
        final List<String> ids;
        int next = 0;
        double promise;

        IdList(String source, List<String> ids, double promise) {
            this.source = source;
            this.ids = ids;
            this.promise = promise;
        }

        /** One weak place shouldn't end a good list, so expectations fall gradually. */
        void learn(double quality) {
            boolean usersOwnWords = "KW-USER".equals(source) && next < 3;
            promise = usersOwnWords ? 1000 - next : Math.max(quality, Math.min(60.0, promise) * 0.8);
        }
    }

    /**
     * @param popularTypes  categories Google has types for
     * @param keywordTypes  categories that need a text search
     * @param userKeywords  the user's own search words
     * @param acceptable    whether a place may be used; others are dropped and don't lead to more lookups
     * @param progress      called with 0 to 100
     */
    public List<Found> find(List<Point> points, int radiusMeters, List<String> popularTypes, List<String> keywordTypes,
            List<String> userKeywords, Predicate<Found> acceptable, java.util.function.IntConsumer progress) {

        Usage usage = new Usage();
        ExecutorService pool = Executors.newFixedThreadPool(BATCH);
        try {
            // ── 1. Searches ──
            List<Callable<Void>> searches = new ArrayList<>();
            Map<Integer, List<ScenicSpot>> popular = new java.util.concurrent.ConcurrentHashMap<>();
            Map<String, List<String>> byKeyword = new java.util.concurrent.ConcurrentHashMap<>();
            for (int i = 0; i < points.size(); i++) {
                final int n = i;
                Point p = points.get(i);
                if (!popularTypes.isEmpty()) {
                    searches.add(() -> {
                        popular.put(n, popularPlaces(p, radiusMeters, popularTypes, usage));
                        return null;
                    });
                }
                for (int k = 0; k < Math.min(MAX_KEYWORDS_PER_POINT, keywordTypes.size()); k++) {
                    String type = keywordTypes.get((n * MAX_KEYWORDS_PER_POINT + k) % keywordTypes.size());
                    searches.add(() -> {
                        byKeyword.put(n + "|" + type, textIds(p, radiusMeters, phraseFor(type), usage));
                        return null;
                    });
                }
                for (String word : userKeywords) {
                    searches.add(() -> {
                        byKeyword.put(n + "|USER " + word, textIds(p, radiusMeters, word, usage));
                        return null;
                    });
                }
            }
            runAll(pool, searches, done -> progress.accept(done * 60 / Math.max(1, searches.size())));

            // ── 2. Which searches returned each place ──
            // The user's words count first. A landmark that fails the name check for a text search must still
            // count as a popular place.
            Map<String, Set<String>> typesOf = new HashMap<>();
            List<IdList> lists = new ArrayList<>(pooled(points, byKeyword, true, typesOf));
            Map<String, ScenicSpot> known = new LinkedHashMap<>();
            for (int n = 0; n < points.size(); n++) {
                popular.getOrDefault(n, List.of()).forEach(spot -> known.putIfAbsent(spot.getPlaceId(), spot));
            }
            Map<String, Set<String>> sourcesOf = new HashMap<>();
            lists.forEach(l -> l.ids.forEach(id -> addSource(sourcesOf, id, l.source)));
            known.keySet().forEach(id -> addSource(sourcesOf, id, "NB"));
            List<IdList> categoryLists = pooled(points, byKeyword, false, typesOf);
            categoryLists.forEach(l -> l.ids.forEach(id -> addSource(sourcesOf, id, l.source)));
            lists.addAll(categoryLists);

            Map<String, Found> found = new LinkedHashMap<>();
            known.forEach((id, spot) -> judge(id, spot, sourcesOf, typesOf, acceptable, found));

            // ── 3. Look up what only the text searches returned, best prospects first ──
            lists.forEach(l -> l.ids.removeIf(known::containsKey));
            boolean textMatters = popularTypes.isEmpty() || !userKeywords.isEmpty();
            int budget = Math.min(MAX_DETAILS, textMatters ? 10 + 2 * points.size() : 4 + points.size() / 3);
            Map<String, Double> quality = new HashMap<>();      // every place looked up so far
            while (quality.size() < budget) {
                Map<String, IdList> batch = new LinkedHashMap<>();
                List<IdList> best = lists.stream()
                        .filter(l -> l.promise >= WORTH_DIGGING)
                        .sorted(Comparator.comparingDouble((IdList l) -> l.promise).reversed())
                        .collect(Collectors.toList());
                for (IdList list : best) {
                    if (batch.size() >= Math.min(BATCH, budget - quality.size())) {
                        break;
                    }
                    // Skip past places another list already led to, learning from them on the way.
                    while (list.next < Math.min(MAX_DEPTH, list.ids.size()) && quality.containsKey(list.ids.get(list.next))) {
                        list.learn(quality.get(list.ids.get(list.next++)));
                    }
                    if (list.next >= Math.min(MAX_DEPTH, list.ids.size())) {
                        list.promise = -1;
                    } else if (list.promise >= WORTH_DIGGING && !batch.containsKey(list.ids.get(list.next))) {
                        batch.put(list.ids.get(list.next++), list);
                    }
                }
                if (batch.isEmpty()) {
                    if (lists.stream().noneMatch(l -> l.promise >= WORTH_DIGGING)) {
                        break;
                    }
                    continue;       // only skipped known places this time round
                }

                Map<String, ScenicSpot> details = new java.util.concurrent.ConcurrentHashMap<>();
                List<Callable<Void>> lookups = new ArrayList<>();
                for (String id : batch.keySet()) {
                    lookups.add(() -> {
                        ScenicSpot spot = lookUp(id, usage);
                        if (spot != null) {
                            details.put(id, spot);
                        }
                        return null;
                    });
                }
                runAll(pool, lookups, done -> {
                });
                batch.forEach((id, list) -> {
                    double seen = judge(id, details.get(id), sourcesOf, typesOf, acceptable, found);
                    quality.put(id, seen);
                    list.learn(seen);
                });
                progress.accept(60 + 40 * quality.size() / budget);
            }

            log.info("Places: {} points, {} popular places, {} usable in all. Google calls: {} nearby, {} text (free), {} details, "
                    + "{} searches from saved IDs. At most ${} before free allowances",
                    points.size(), known.size(), found.size(), usage.nearby.get(), usage.text.get(), usage.details.get(),
                    usage.saved.get(), String.format("%.2f", usage.nearby.get() * 0.035 + usage.details.get() * 0.020));
            return new ArrayList<>(found.values());
        } finally {
            pool.shutdownNow();
        }
    }

    private static void addSource(Map<String, Set<String>> sourcesOf, String id, String source) {
        sourcesOf.computeIfAbsent(id, k -> new java.util.LinkedHashSet<>()).add(source);
    }

    /** Keeps the place if it is acceptable for any search that returned it. Returns its quality, or 0. */
    private static double judge(String id, ScenicSpot spot, Map<String, Set<String>> sourcesOf,
            Map<String, Set<String>> typesOf, Predicate<Found> acceptable, Map<String, Found> found) {
        if (spot != null) {
            for (String source : sourcesOf.get(id)) {
                Found place = new Found(spot, source, typesOf.getOrDefault(id, Set.of()));
                if (acceptable.test(place)) {
                    spot.setSearchSource(source);
                    found.put(id, place);
                    return quality(spot);
                }
            }
        }
        return 0;
    }

    /** Pools text results per stretch of road. Places several searches agree on, near the top, come first. */
    private static List<IdList> pooled(List<Point> points, Map<String, List<String>> byKeyword, boolean user,
            Map<String, Set<String>> typesOf) {
        Map<Integer, Map<String, Double>> groups = new java.util.TreeMap<>();
        byKeyword.forEach((key, ids) -> {
            int bar = key.indexOf('|');
            String type = key.substring(bar + 1);
            if (type.startsWith("USER ") != user) {
                return;
            }
            int group = (int) (points.get(Integer.parseInt(key.substring(0, bar))).km() / GROUP_KM);
            for (int rank = 0; rank < ids.size(); rank++) {
                groups.computeIfAbsent(group, g -> new HashMap<>()).merge(ids.get(rank), 1.0 / (10 + rank), Double::sum);
                if (!user) {
                    typesOf.computeIfAbsent(ids.get(rank), id -> new java.util.TreeSet<>()).add(type);
                }
            }
        });
        return groups.values().stream()
                .map(votes -> new IdList(user ? "KW-USER" : "KW", votes.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .map(Map.Entry::getKey).collect(Collectors.toList()), user ? 1000 : 400))
                .collect(Collectors.toList());
    }

    static double quality(ScenicSpot s) {
        return Math.min(1.0, s.getRating() * Math.log10(s.getUserRatingsTotal() + 1) / (5.0 * Math.log10(10_001))) * 70.0;
    }

    static String phraseFor(String entityType) {
        String name = entityType.toLowerCase().replace('_', ' ');
        return PHRASES.getOrDefault(entityType, name.endsWith("s") ? name : name + "s");
    }

    private static void runAll(ExecutorService pool, List<Callable<Void>> jobs, java.util.function.IntConsumer onDone) {
        List<Future<Void>> futures = jobs.stream().map(pool::submit).collect(Collectors.toList());
        int done = 0;
        for (Future<Void> f : futures) {
            try {
                f.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.warn("Place search failed: {}", e.getMessage());
            }
            onDone.accept(++done);
        }
    }

    // ── Google calls ─────────────────────────────────────────────────────────
    private List<ScenicSpot> popularPlaces(Point p, int radius, List<String> types, Usage usage) {
        List<String> googleTypes = GooglePlacesTypeMapper.toGoogleTypes(types);
        List<String> excluded = MeandrConstants.EXCLUDED_PLACE_TYPES.stream()
                .filter(t -> !googleTypes.contains(t) && !"store".equals(t))
                .collect(Collectors.toList());
        List<ScenicSpot> places = new ArrayList<>();
        for (int from = 0; from < googleTypes.size(); from += MAX_TYPES_PER_SEARCH) {
            usage.nearby.incrementAndGet();
            JsonNode response = post("nearby search", "/places:searchNearby", NEARBY_FIELDS, Map.of(
                    "includedTypes", googleTypes.subList(from, Math.min(googleTypes.size(), from + MAX_TYPES_PER_SEARCH)),
                    "excludedTypes", excluded,
                    "excludedPrimaryTypes", List.of("store"),
                    "rankPreference", "POPULARITY",
                    "maxResultCount", 20,
                    "locationRestriction", Map.of("circle", Map.of(
                            "center", Map.of("latitude", p.lat(), "longitude", p.lng()), "radius", (double) radius))));
            if (response != null) {
                for (JsonNode node : response.path("places")) {
                    ScenicSpot spot = googleProxy.mapToScenicSpot(node, true);
                    if (spot != null) {
                        places.add(spot);
                    }
                }
            }
        }
        return places;
    }

    private List<String> textIds(Point p, int radius, String phrase, Usage usage) {
        double dLat = radius / 111_320.0;
        double dLng = dLat / Math.max(0.2, Math.cos(Math.toRadians(p.lat())));
        return savedOr(p, radius, "ids:" + phrase, usage, () -> {
            usage.text.incrementAndGet();
            JsonNode response = post("text search", "/places:searchText", "places.id", Map.of(
                    "textQuery", phrase,
                    "pageSize", 20,
                    "locationRestriction", Map.of("rectangle", Map.of(
                            "low", Map.of("latitude", p.lat() - dLat, "longitude", p.lng() - dLng),
                            "high", Map.of("latitude", p.lat() + dLat, "longitude", p.lng() + dLng)))));
            if (response == null) {
                return null;
            }
            List<String> ids = new ArrayList<>();
            response.path("places").forEach(place -> ids.add(place.path("id").asText()));
            return ids;
        });
    }

    /** Only IDs are ever saved. A failed search returns nothing and isn't saved, so it is tried again next time. */
    private List<String> savedOr(Point p, int radius, String key, Usage usage, java.util.function.Supplier<List<String>> search) {
        List<String> saved = placesCacheService.findKeywordSearchCache(p.lat(), p.lng(), radius, key);
        if (saved != null) {
            usage.saved.incrementAndGet();
            return saved;
        }
        List<String> ids = search.get();
        if (ids == null) {
            return List.of();
        }
        placesCacheService.saveKeywordSearchCache(p.lat(), p.lng(), radius, key, ids);
        return ids;
    }

    /** Google's answer, or null when the call failed. */
    private JsonNode post(String what, String path, String fields, Map<String, Object> body) {
        try {
            JsonNode response = http.postForObject(baseUrl + path, new HttpEntity<>(body, headers(fields)), JsonNode.class);
            return response == null ? com.fasterxml.jackson.databind.node.MissingNode.getInstance() : response;
        } catch (Exception e) {
            log.error("Google {} failed: {}", what, e.getMessage());
            return null;
        }
    }

    /** Live details for one place, or null when it is gone, not suitable, or the call failed. */
    private ScenicSpot lookUp(String placeId, Usage usage) {
        usage.details.incrementAndGet();
        return fetchDetails(placeId);
    }

    public ScenicSpot fetchDetails(String placeId) {
        try {
            JsonNode node = http.exchange(baseUrl + "/places/{id}", HttpMethod.GET,
                    new HttpEntity<>(headers(DETAIL_FIELDS)), JsonNode.class, placeId).getBody();
            return node == null ? null : googleProxy.mapToScenicSpot(node, true);
        } catch (HttpClientErrorException.NotFound e) {
            return null;
        } catch (Exception e) {
            log.error("Google place details failed: {}", e.getMessage());
            return null;
        }
    }

    private HttpHeaders headers(String fields) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Goog-Api-Key", apiKey);
        headers.set("X-Goog-FieldMask", fields);
        return headers;
    }
}
