package com.meandr.meandrDataServices.service;

import com.google.maps.model.LatLng;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Picks EV chargers along a route to form the "charging overlay": a second list of stops, ordered by
 * distance along the route, so a driver can always be sent to the next charger ahead.
 *
 * Pure logic: the nearby search is passed in, so this has no Spring or network dependencies.
 */
public final class EvOverlayPlanner {

    /** Finds chargers near a point. Each result is a place map with lat, lng, rating and connectorDetails. */
    public interface ChargerSearch {
        List<Map<String, Object>> near(double lat, double lng, int radiusMeters);
    }

    private static final double METERS_PER_MILE = 1609.344;
    private static final double EARTH_RADIUS_M = 6_371_000.0;
    private static final int SEARCH_RADIUS_M = 8000;
    private static final int MAX_QUERY_POINTS = 40;     // caps Google calls per overlay
    private static final double USABLE_RANGE_FRACTION = 0.8;   // keep a 20% battery buffer

    private EvOverlayPlanner() {
    }

    public static Map<String, Object> plan(List<LatLng> route, double rangeMiles, String chargerType,
            Set<String> adapterTypes, ChargerSearch search) {
        Map<String, Object> out = new HashMap<>();
        if (route == null || route.size() < 2) {
            out.put("stops", List.of());
            return out;
        }

        double[] cum = cumulativeMeters(route);
        double totalM = cum[cum.length - 1];
        double usableMiles = rangeMiles * USABLE_RANGE_FRACTION;

        // A charger window every quarter of the usable range, between 20 and 60 miles.
        double spacingMiles = Math.max(20, Math.min(60, usableMiles / 4));
        double spacingM = spacingMiles * METERS_PER_MILE;
        if (totalM / spacingM > MAX_QUERY_POINTS) {
            spacingM = totalM / MAX_QUERY_POINTS;
        }

        List<Map<String, Object>> chosen = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        for (double d = spacingM; d < totalM - 5 * METERS_PER_MILE; d += spacingM) {
            int centre = indexAtDistance(cum, d);
            LatLng c = route.get(centre);
            List<Map<String, Object>> candidates = search.near(c.lat, c.lng, SEARCH_RADIUS_M);

            Map<String, Object> best = null;
            double bestScore = -Double.MAX_VALUE;
            double bestAlong = 0;
            double bestDetourMiles = 0;

            for (Map<String, Object> cand : candidates) {
                Object id = cand.get("placeId");
                if (id == null || seen.contains(id.toString())) {
                    continue;
                }
                Double lat = number(cand.get("lat"));
                Double lng = number(cand.get("lng"));
                if (lat == null || lng == null) {
                    continue;
                }
                int compat = compatibility(cand, chargerType, adapterTypes);   // 0 = no, 1 = unknown or adapter, 2 = native
                if (compat == 0) {
                    continue;
                }

                // Nearest point on the route, searched within 15 km (along the route) of the window centre.
                int nearest = nearestVertex(route, cum, lat, lng, d - 15_000, d + 15_000);
                double detourMiles = haversine(lat, lng, route.get(nearest).lat, route.get(nearest).lng)
                        / METERS_PER_MILE;
                double rating = number(cand.get("rating")) == null ? 0 : number(cand.get("rating"));
                double score = compat * 1000 + Math.min(maxKw(cand), 250) - detourMiles * 20 + rating * 3;
                if (score > bestScore) {
                    bestScore = score;
                    best = cand;
                    bestAlong = cum[nearest];
                    bestDetourMiles = detourMiles;
                }
            }

            if (best != null) {
                Map<String, Object> stop = new HashMap<>(best);
                stop.put("distFromStart", round1(bestAlong / METERS_PER_MILE));
                stop.put("detourMiles", round1(bestDetourMiles));
                stop.put("overlayKind", "ev_charging");
                chosen.add(stop);
                seen.add(best.get("placeId").toString());
            }
        }

        chosen.sort((a, b) -> Double.compare(number(a.get("distFromStart")), number(b.get("distFromStart"))));

        // The longest stretch with no charger, so the app can warn when it is more than the car can do.
        double prev = 0;
        double maxGapMiles = 0;
        for (Map<String, Object> s : chosen) {
            double at = number(s.get("distFromStart"));
            maxGapMiles = Math.max(maxGapMiles, at - prev);
            prev = at;
        }
        maxGapMiles = Math.max(maxGapMiles, totalM / METERS_PER_MILE - prev);

        out.put("stops", chosen);
        out.put("totalMiles", round1(totalM / METERS_PER_MILE));
        out.put("usableRangeMiles", round1(usableMiles));
        out.put("maxGapMiles", round1(maxGapMiles));
        return out;
    }

    /**
     * 0 = connector data exists and nothing fits, 1 = no connector data or only usable with an adapter,
     * 2 = a connector that matches the car's own plug.
     */
    static int compatibility(Map<String, Object> place, String chargerType, Set<String> adapterTypes) {
        if (chargerType == null || chargerType.isBlank()) {
            return 2;
        }
        Object details = place.get("connectorDetails");
        if (!(details instanceof List<?> list) || list.isEmpty()) {
            return 1;
        }
        boolean viaAdapter = false;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                continue;
            }
            String type = String.valueOf(m.get("type"));
            if (connectorMatches(type, chargerType)) {
                return 2;
            }
            if (adapterTypes != null) {
                for (String a : adapterTypes) {
                    if (connectorMatches(type, a)) {
                        viaAdapter = true;
                    }
                }
            }
        }
        return viaAdapter ? 1 : 0;
    }

    static boolean connectorMatches(String connectorType, String chargerType) {
        String t = connectorType.toLowerCase();
        return switch (chargerType.toUpperCase()) {
            case "NACS" -> t.contains("nacs") || t.contains("tesla");
            case "CCS" -> t.contains("ccs");
            case "CHADEMO" -> t.contains("chademo");
            case "J1772" -> t.contains("j1772") || t.contains("j-1772");
            default -> true;
        };
    }

    private static double maxKw(Map<String, Object> place) {
        double max = 0;
        if (place.get("connectorDetails") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    Double kw = number(m.get("maxChargeRateKw"));
                    if (kw != null) {
                        max = Math.max(max, kw);
                    }
                }
            }
        }
        return max;
    }

    private static Double number(Object o) {
        return o instanceof Number n ? n.doubleValue() : null;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double[] cumulativeMeters(List<LatLng> route) {
        double[] cum = new double[route.size()];
        for (int i = 1; i < route.size(); i++) {
            cum[i] = cum[i - 1] + haversine(route.get(i - 1).lat, route.get(i - 1).lng,
                    route.get(i).lat, route.get(i).lng);
        }
        return cum;
    }

    private static int indexAtDistance(double[] cum, double d) {
        int lo = 0;
        int hi = cum.length - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cum[mid] < d) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    private static int nearestVertex(List<LatLng> route, double[] cum, double lat, double lng,
            double fromM, double toM) {
        int from = indexAtDistance(cum, Math.max(0, fromM));
        int to = indexAtDistance(cum, Math.min(cum[cum.length - 1], toM));
        int best = from;
        double bestD = Double.MAX_VALUE;
        for (int i = from; i <= to; i++) {
            double dist = haversine(lat, lng, route.get(i).lat, route.get(i).lng);
            if (dist < bestD) {
                bestD = dist;
                best = i;
            }
        }
        return best;
    }

    static double haversine(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * EARTH_RADIUS_M * Math.asin(Math.sqrt(a));
    }
}
