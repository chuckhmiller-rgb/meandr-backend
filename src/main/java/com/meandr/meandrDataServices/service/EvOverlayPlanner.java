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
    /** Told how far along the planning is, so the app can show a progress bar. */
    public interface Progress {
        void report(String phase, int percent);
    }

    private static final int SEARCH_RADIUS_M = 10000;
    private static final double UNVERIFIED_PENALTY = 35;   // miles of progress an unverified station gives up
    private static final double WEAK_PENALTY = 60;         // same for a single port or slow charging
    private static final double MIN_FAST_KW = 50;          // below this a fast-charge plug is not much use on a trip
    private static final int MAX_SEARCHES = 700;         // safety cap on Google calls per overlay (long cross-country routes need many)
    private static final double SAMPLE_EVERY_MILES = 10;  // how often we look for chargers inside a window
    private static final double SLACK_FRACTION = 0;        // no hidden allowance: a leg never uses more than range minus the reserve
    private static final double MAX_DETOUR_MILES = 12;
    private static final int WIDE_RADIUS_M = 35000;            // last attempt where chargers are scarce
    private static final double WIDE_SAMPLE_EVERY_MILES = 25;
    private static final double WIDE_MAX_DETOUR_MILES = 30;
    private static final double MIN_LEG_FRACTION = 0.5;   // first look this far out, so stops aren't bunched

    private EvOverlayPlanner() {
    }

    /**
     * Plans charging stops assuming the trip starts on a full charge and each stop charges back to full.
     * From the last charge point it looks for the farthest compatible charger the car can reach while
     * keeping bufferPercent of its range in reserve, then repeats from there until the destination is
     * within reach.
     */
    public static Map<String, Object> plan(List<LatLng> route, double rangeMiles, double bufferPercent,
            String chargerType, Set<String> adapterTypes, ChargerSearch search, Progress progress) {
        Map<String, Object> out = new HashMap<>();
        double buffer = Math.max(0, Math.min(50, bufferPercent));
        double usableMiles = rangeMiles * (1 - buffer / 100.0);
        out.put("bufferPercent", buffer);
        out.put("usableRangeMiles", round1(usableMiles));
        if (route == null || route.size() < 2) {
            out.put("stops", List.of());
            return out;
        }

        double[] cum = cumulativeMeters(route);
        double totalMiles = cum[cum.length - 1] / METERS_PER_MILE;
        progress.report("Reading your route", 3);
        out.put("totalMiles", round1(totalMiles));

        List<Map<String, Object>> chosen = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Map<String, List<Map<String, Object>>> searchCache = new HashMap<>();
        int searches = 0;
        boolean incomplete = false;
        double maxGapMiles = 0;
        double here = 0;   // miles along the route where we last had a full charge

        while (totalMiles - here > usableMiles) {
            double slackMiles = rangeMiles * SLACK_FRACTION;
            double reachTo = here + usableMiles + slackMiles;
            Map<String, Object> best = null;
            double bestScore = -Double.MAX_VALUE;
            double bestAlong = 0;
            double bestDetour = 0;
            int bestTier = 9;
            // Why candidates were turned away, for the log when a stretch has no charger.
            int[] why = new int[7];   // seen/invalid, not a charger, wrong plug, too far off the road, too close, out of range, kept
            int looked = 0;
            double nearestMissMiles = Double.MAX_VALUE;   // the closest station that was still too far from the road
            String nearestMiss = "none";
            double bestPorts = -1;

            // Look in the far part of the reachable stretch first, then widen if nothing fits.
            // Passes, from the usual search to a wide last attempt for sparse country:
            // {shortest leg, search radius in metres, miles between searches, farthest a station may sit from the road}
            double[][] passes = {
                { usableMiles * MIN_LEG_FRACTION, SEARCH_RADIUS_M, SAMPLE_EVERY_MILES, MAX_DETOUR_MILES },
                { Math.min(20, usableMiles * 0.2), SEARCH_RADIUS_M, SAMPLE_EVERY_MILES, MAX_DETOUR_MILES },
                { 2, WIDE_RADIUS_M, WIDE_SAMPLE_EVERY_MILES, WIDE_MAX_DETOUR_MILES },   // last resort: even a short hop can reach the next charger
            };
            for (double[] pass : passes) {
                double minLeg = pass[0];
                int radiusM = (int) pass[1];
                double stepMiles = pass[2];
                double maxDetour = pass[3];
                double from = here + minLeg;
                for (double look = reachTo; look >= from && searches <= MAX_SEARCHES; look -= stepMiles) {
                    // Once a charger is found, anything much farther back can't beat it, so stop looking.
                    // The weak-station penalty is at most 60 miles, so look that far back before giving up.
                    if (best != null && look < bestAlong - 70) {
                        break;
                    }
                    // Progress is how far along the trip we have planned, plus how much of this stretch is scanned.
                    double scanned = (reachTo - look) / Math.max(1, reachTo - from);
                    double planned = here + scanned * usableMiles * 0.9;
                    progress.report("Finding chargers (stop " + (chosen.size() + 1) + ")",
                            (int) Math.min(95, 5 + planned / totalMiles * 90));
                    int centre = indexAtDistance(cum, look * METERS_PER_MILE);
                    LatLng c = route.get(centre);
                    String cacheKey = Math.round(c.lat * 1000) + "," + Math.round(c.lng * 1000) + "," + radiusM;
                    List<Map<String, Object>> candidates = searchCache.get(cacheKey);
                    if (candidates == null) {
                        candidates = search.near(c.lat, c.lng, radiusM);
                        searchCache.put(cacheKey, candidates);
                        searches++;
                    }
                    for (Map<String, Object> cand : candidates) {
                        Object id = cand.get("placeId");
                        Double lat = number(cand.get("lat"));
                        Double lng = number(cand.get("lng"));
                        looked++;
                        if (id == null || lat == null || lng == null || seen.contains(id.toString())) {
                            why[0]++;
                            continue;
                        }
                        if (!looksLikeCharger(cand)) {
                            why[1]++;
                            continue;   // the search can return hotels and shops that only mention chargers
                        }
                        int compat = compatibility(cand, chargerType, adapterTypes);
                        if (compat == 0) {
                            why[2]++;
                            continue;
                        }
                        // Where along the road this station is, and how far it sits from the road itself.
                        double[] spot = locateOnRoute(route, cum, lat, lng,
                                look * METERS_PER_MILE - radiusM - 10_000, look * METERS_PER_MILE + radiusM + 10_000);
                        double along = spot[0] / METERS_PER_MILE;
                        double detour = spot[1] / METERS_PER_MILE;
                        // Getting there and back to the road uses range too.
                        double legUsed = (along - here) + detour * 2;
                        if (detour > maxDetour) {
                            why[3]++;
                            if (detour < nearestMissMiles) {
                                nearestMissMiles = detour;
                                nearestMiss = cand.get("name") + " (" + String.format("%.4f,%.4f", lat, lng) + ") at mile " + Math.round(along)
                                        + ", found searching near mile " + Math.round(look);
                            }
                            continue;   // really belongs to another stretch of road; its position here would be wrong
                        }
                        if (along < from) {
                            why[4]++;
                            continue;   // the match can land a few miles short of the window; keep legs at least the minimum
                        }
                        if (along <= here + 1 || legUsed > usableMiles + slackMiles) {
                            why[5]++;
                            continue;
                        }
                        why[6]++;
                        double rating = number(cand.get("rating")) == null ? 0 : number(cand.get("rating"));

                        // Ports and speed that fit this car. One port, or a slow charger for a fast-charge plug,
                        // makes a station a last resort: used only when nothing better is in range.
                        double[] pk = portsAndKw(cand, chargerType, adapterTypes);
                        boolean known = pk[0] >= 0;
                        boolean fastPlug = chargerType != null
                                && Set.of("NACS", "CCS", "CHADEMO").contains(chargerType.toUpperCase());
                        // 0 = verified good, 1 = no connector data (a gamble), 2 = known to be weak.
                        int tier = 0;
                        if (!known) {
                            tier = 1;
                        } else if (pk[0] < 2 || (fastPlug && pk[1] > 0 && pk[1] < MIN_FAST_KW)) {
                            tier = 2;
                        }

                        // Farther is better (fewer stops); plug match, ports, speed, small detour and rating break near-ties.
                        double intoReserve = Math.max(0, legUsed - usableMiles);
                        // Unverified and weak stations are penalized, not excluded, so a verified station
                        // only wins when it is not much earlier along the route.
                        double tierPenalty = tier == 1 ? UNVERIFIED_PENALTY : tier == 2 ? WEAK_PENALTY : 0;
                        double score = along + compat * 40
                                + (known ? Math.min(pk[0], 6) * 6 + Math.min(pk[1], 250) * 0.1 : 0)
                                - detour * 8 + rating * 2 - intoReserve * 3 - tierPenalty;
                        if (best == null || score > bestScore) {
                            bestTier = tier;
                            bestPorts = pk[0];
                            bestScore = score;
                            best = cand;
                            bestAlong = along;
                            bestDetour = detour;
                        }
                    }
                }
                if (best != null) {
                    break;   // only widen the search when nothing at all was in range
                }
            }

            if (best == null) {
                java.util.logging.Logger.getLogger("EvOverlayPlanner").info(String.format(
                        "EV plan stuck at %.0f of %.0f mi (usable %.0f): %d candidates seen; skipped %d already used or invalid, %d not chargers, %d wrong plug, %d too far from the road, %d too close, %d out of range; searches %d; closest rejected: %s, %.1f mi off the road",
                        here, totalMiles, usableMiles, looked, why[0], why[1], why[2], why[3], why[4], why[5], searches,
                        nearestMiss, nearestMissMiles == Double.MAX_VALUE ? 0 : nearestMissMiles));
                incomplete = true;   // nothing reachable: there is a stretch longer than the car's range
                // Don't stop here: find the nearest charger beyond reach, so the stations past the gap still
                // get planned and the app can mark the stretch that is too long.
                double beyondFrom = here + usableMiles + slackMiles;
                Map<String, Object> beyond = null;
                double beyondAlong = Double.MAX_VALUE;
                double beyondDetour = 0;
                double beyondPorts = -1;
                for (double look = beyondFrom; look <= totalMiles + WIDE_SAMPLE_EVERY_MILES
                        && look <= here + 900 && searches <= MAX_SEARCHES && beyond == null;
                        look += WIDE_SAMPLE_EVERY_MILES) {
                    double lookAt = Math.min(look, totalMiles);
                    LatLng c = route.get(indexAtDistance(cum, lookAt * METERS_PER_MILE));
                    String cacheKey = Math.round(c.lat * 1000) + "," + Math.round(c.lng * 1000) + "," + WIDE_RADIUS_M;
                    List<Map<String, Object>> candidates = searchCache.get(cacheKey);
                    if (candidates == null) {
                        candidates = search.near(c.lat, c.lng, WIDE_RADIUS_M);
                        searchCache.put(cacheKey, candidates);
                        searches++;
                    }
                    for (Map<String, Object> cand : candidates) {
                        Object id = cand.get("placeId");
                        Double lat = number(cand.get("lat"));
                        Double lng = number(cand.get("lng"));
                        if (id == null || lat == null || lng == null || seen.contains(id.toString())
                                || !looksLikeCharger(cand) || compatibility(cand, chargerType, adapterTypes) == 0) {
                            continue;
                        }
                        double[] spot = locateOnRoute(route, cum, lat, lng,
                                lookAt * METERS_PER_MILE - WIDE_RADIUS_M - 10_000,
                                lookAt * METERS_PER_MILE + WIDE_RADIUS_M + 10_000);
                        double along = spot[0] / METERS_PER_MILE;
                        double detour = spot[1] / METERS_PER_MILE;
                        if (detour > WIDE_MAX_DETOUR_MILES || along < beyondFrom - 1 || along >= beyondAlong) {
                            continue;
                        }
                        beyond = cand;
                        beyondAlong = along;
                        beyondDetour = detour;
                        beyondPorts = portsAndKw(cand, chargerType, adapterTypes)[0];
                    }
                }
                if (beyond == null) {
                    maxGapMiles = Math.max(maxGapMiles, totalMiles - here);
                    break;
                }
                Map<String, Object> stop = new HashMap<>(beyond);
                stop.put("distFromStart", round1(beyondAlong));
                stop.put("detourMiles", round1(beyondDetour));
                stop.put("arrivalReservePercent", round1(
                        (rangeMiles - (beyondAlong - here) - beyondDetour * 2) / rangeMiles * 100));
                stop.put("overlayKind", "ev_charging");
                stop.put("compatiblePorts", beyondPorts < 0 ? null : (int) beyondPorts);
                stop.put("lastResort", true);
                stop.put("portDataMissing", beyondPorts < 0);
                stop.put("beyondRange", true);   // the leg to this stop is longer than the car can drive
                java.util.logging.Logger.getLogger("EvOverlayPlanner").info(String.format(
                        "EV stop %d is past a gap: %s, %.0f mi along, %.0f mi after the last stop (usable %.0f)",
                        chosen.size() + 1, beyond.get("name"), beyondAlong, beyondAlong - here, usableMiles));
                chosen.add(stop);
                seen.add(beyond.get("placeId").toString());
                maxGapMiles = Math.max(maxGapMiles, beyondAlong - here);
                here = beyondAlong;
                continue;
            }

            Map<String, Object> stop = new HashMap<>(best);
            stop.put("distFromStart", round1(bestAlong));
            stop.put("detourMiles", round1(bestDetour));
            stop.put("arrivalReservePercent", round1(
                    (rangeMiles - (bestAlong - here) - bestDetour * 2) / rangeMiles * 100));
            stop.put("overlayKind", "ev_charging");
            stop.put("compatiblePorts", bestPorts < 0 ? null : (int) bestPorts);
            stop.put("lastResort", bestTier > 0);
            stop.put("portDataMissing", bestPorts < 0);
            java.util.logging.Logger.getLogger("EvOverlayPlanner").info(String.format(
                    "EV stop %d: %s (%.1f mi off the road), %.0f mi along, %.0f mi after the last stop (minimum %.0f, usable %.0f), tier %d, searches so far %d",
                    chosen.size() + 1, best.get("name"), bestDetour, bestAlong, bestAlong - here,
                    usableMiles * MIN_LEG_FRACTION, usableMiles, bestTier, searches));
            chosen.add(stop);
            seen.add(best.get("placeId").toString());
            maxGapMiles = Math.max(maxGapMiles, bestAlong - here);
            here = bestAlong;
        }
        if (!incomplete) {
            maxGapMiles = Math.max(maxGapMiles, totalMiles - here);
        }

        progress.report("Done", 100);
        out.put("stops", chosen);
        out.put("maxGapMiles", round1(maxGapMiles));
        out.put("incomplete", incomplete);
        out.put("lastResortCount", chosen.stream().filter(c -> Boolean.TRUE.equals(c.get("lastResort"))).count());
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

    /** A real charging station: typed as one, or it lists connectors. A hotel with neither is not. */
    static boolean looksLikeCharger(Map<String, Object> place) {
        if (place.get("connectorDetails") instanceof List<?> list && !list.isEmpty()) {
            return true;
        }
        String type = String.valueOf(place.get("entityType")).toLowerCase();
        return type.contains("charg") || type.contains("electric_vehicle") || type.startsWith("ev_");
    }

    /**
     * Ports and top speed among the connectors this car can use (its own plug, or an adapter's).
     * Returns {-1, 0} when the station lists no connector data.
     */
    static double[] portsAndKw(Map<String, Object> place, String chargerType, Set<String> adapterTypes) {
        if (!(place.get("connectorDetails") instanceof List<?> list) || list.isEmpty()) {
            return new double[] { -1, 0 };
        }
        double ports = 0;
        double kw = 0;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                continue;
            }
            String type = String.valueOf(m.get("type"));
            boolean fits = chargerType == null || chargerType.isBlank() || connectorMatches(type, chargerType);
            if (!fits && adapterTypes != null) {
                for (String a : adapterTypes) {
                    if (connectorMatches(type, a)) {
                        fits = true;
                    }
                }
            }
            if (fits) {
                Double count = number(m.get("count"));
                Double rate = number(m.get("maxChargeRateKw"));
                ports += count == null ? 0 : count;
                kw = Math.max(kw, rate == null ? 0 : rate);
            }
        }
        return new double[] { ports, kw };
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

    /**
     * The closest point on the road to a station, measured to the line between vertices and not just to the
     * vertices themselves (on long straight roads they can be many miles apart). Returns {metres along, metres off}.
     */
    private static double[] locateOnRoute(List<LatLng> route, double[] cum, double lat, double lng,
            double fromM, double toM) {
        int from = Math.max(0, indexAtDistance(cum, Math.max(0, fromM)) - 1);
        int to = Math.min(route.size() - 1, indexAtDistance(cum, Math.min(cum[cum.length - 1], toM)) + 1);
        double bestOff = Double.MAX_VALUE;
        double bestAlong = cum[Math.min(from, cum.length - 1)];
        for (int i = from; i < to; i++) {
            LatLng a = route.get(i);
            LatLng b = route.get(i + 1);
            double kx = Math.cos(Math.toRadians(a.lat)) * 111_320;
            double sx = (b.lng - a.lng) * kx;
            double sy = (b.lat - a.lat) * 110_574;
            double px = (lng - a.lng) * kx;
            double py = (lat - a.lat) * 110_574;
            double len2 = sx * sx + sy * sy;
            double t = len2 == 0 ? 0 : Math.max(0, Math.min(1, (px * sx + py * sy) / len2));
            double off = Math.hypot(px - t * sx, py - t * sy);
            if (off < bestOff) {
                bestOff = off;
                bestAlong = cum[i] + t * (cum[i + 1] - cum[i]);
            }
        }
        return new double[] { bestAlong, bestOff };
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
