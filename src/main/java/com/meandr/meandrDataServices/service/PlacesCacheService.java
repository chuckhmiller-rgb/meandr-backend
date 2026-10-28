package com.meandr.meandrDataServices.service;

import com.meandr.meandrDataServices.model.ScenicSpot;
import java.util.Arrays;
import java.util.Collections;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.stream.Collectors;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.dao.EmptyResultDataAccessException;

@Slf4j
@Service
@RequiredArgsConstructor
public class PlacesCacheService {

    private final JdbcTemplate jdbcTemplate;

    private static final int CACHE_TTL_DAYS = 60;

    private final RowMapper<ScenicSpot> spotRowMapper = (rs, rowNum) -> {
        ScenicSpot spot = new ScenicSpot();
        spot.setPlaceId(rs.getString("place_id"));
        spot.setName(rs.getString("name"));
        spot.setLat(rs.getDouble("lat"));
        spot.setLng(rs.getDouble("lng"));
        spot.setRating(rs.getDouble("rating"));
        spot.setUserRatingsTotal(rs.getInt("user_ratings_total"));
        spot.setEntityType(rs.getString("entity_type"));
        spot.setAddress(rs.getString("address"));
        spot.setOpeningHoursJson(rs.getString("opening_hours_json"));
        int utcOffset = rs.getInt("utc_offset_minutes");
        spot.setUtcOffsetMinutes(rs.wasNull() ? null : utcOffset);
        spot.setGooglePhoto(rs.getString("google_photo"));
        spot.setEvChargeOptions(rs.getString("ev_charge_options"));
        spot.setNationalPhoneNumber(rs.getString("national_phone_number"));
        spot.setInternationalPhoneNumber(rs.getString("international_phone_number"));
        return spot;
    };

    public List<ScenicSpot> findNearby(
            double lat,
            double lng,
            int radiusMeters,
            List<String> entityTypes
    ) {
        double latDelta = (radiusMeters / 1000.0) / 111.0;
        double lngDelta = (radiusMeters / 1000.0) / (111.0 * Math.cos(Math.toRadians(lat)));

        double minLat = lat - latDelta;
        double maxLat = lat + latDelta;
        double minLng = lng - lngDelta;
        double maxLng = lng + lngDelta;

        if (entityTypes == null || entityTypes.isEmpty()) {
            // Skip entity type filter — return all cached spots in radius
            String sql = String.format("""
            SELECT place_id, name, lat, lng, rating, user_ratings_total,
                   entity_type, address, opening_hours_json, utc_offset_minutes, google_photo, ev_charge_options, national_phone_number, international_phone_number
            FROM places_cache
            WHERE lat BETWEEN ? AND ?
              AND lng BETWEEN ? AND ?
              AND cached_at > NOW() - INTERVAL %d DAY
            """, CACHE_TTL_DAYS);
            List<ScenicSpot> results = jdbcTemplate.query(sql, spotRowMapper,
                    minLat, maxLat, minLng, maxLng);
            log.info("findNearby places_cache non entity_type lookup near ({},{}) radius={} types={}: {} rows", lat, lng, radiusMeters, entityTypes, results.size());
            return results;
        }

        String placeholders = String.join(",",
                entityTypes.stream().map(t -> "?").toArray(String[]::new));

        String sql = String.format("""
                SELECT place_id, name, lat, lng, rating, user_ratings_total,
                       entity_type, address, opening_hours_json, utc_offset_minutes, google_photo, ev_charge_options, national_phone_number, international_phone_number
                FROM places_cache
                WHERE lat BETWEEN ? AND ?
                  AND lng BETWEEN ? AND ?
                  AND entity_type IN (%s)
                  AND cached_at > NOW() - INTERVAL %d DAY
                """, placeholders, CACHE_TTL_DAYS);

        Object[] params = buildParams(minLat, maxLat, minLng, maxLng, entityTypes);
        List<ScenicSpot> results = jdbcTemplate.query(sql, spotRowMapper, params);
        log.info("findNearby places_cache entity type? search lookup near ({},{}) radius={} types={}: {} rows", lat, lng, radiusMeters, entityTypes, results.size());
        return results;
    }

    public void saveAll(List<ScenicSpot> spots) {
        String sql = """
                INSERT INTO places_cache
                    (place_id, name, lat, lng, rating, user_ratings_total,
                     entity_type, address, opening_hours_json, utc_offset_minutes, google_photo, ev_charge_options, national_phone_number, international_phone_number, cached_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW())
                ON DUPLICATE KEY UPDATE
                        rating              = VALUES(rating),
                        user_ratings_total  = VALUES(user_ratings_total),
                        opening_hours_json  = VALUES(opening_hours_json),
                        utc_offset_minutes  = VALUES(utc_offset_minutes),
                        google_photo        = COALESCE(NULLIF(VALUES(google_photo), ''), google_photo),
                        ev_charge_options   = COALESCE(NULLIF(VALUES(ev_charge_options), ''), ev_charge_options),
                        national_phone_number        = COALESCE(NULLIF(VALUES(national_phone_number), ''), national_phone_number),
                        international_phone_number   = COALESCE(NULLIF(VALUES(international_phone_number), ''), international_phone_number),
                        cached_at           = NOW()
                """;

        int saved = 0;
        for (ScenicSpot spot : spots) {
            if (spot.getPlaceId() == null || spot.getPlaceId().isBlank()) {
                continue;
            }
            jdbcTemplate.update(sql,
                    spot.getPlaceId(),
                    spot.getName(),
                    spot.getLat(),
                    spot.getLng(),
                    spot.getRating(),
                    spot.getUserRatingsTotal(),
                    spot.getEntityType(),
                    spot.getAddress(),
                    spot.getOpeningHoursJson(),
                    spot.getUtcOffsetMinutes(),
                    spot.getGooglePhoto(),
                    spot.getEvChargeOptions(),
                    spot.getNationalPhoneNumber(),
                    spot.getInternationalPhoneNumber()
            );
            saved++;
        }
        log.info("Saved {} spots to places_cache", saved);
    }

    public List<String> findKeywordSearchCache(double lat, double lng, int radiusMeters, String keyword) {
        double gridLat = roundToGrid(lat);
        double gridLng = roundToGrid(lng);
        String normalizedKeyword = keyword.trim().toLowerCase();

        String sql = String.format("""
        SELECT place_ids FROM keyword_search_cache
        WHERE grid_lat = ? AND grid_lng = ? AND radius = ? AND keyword = ?
          AND cached_at > NOW() - INTERVAL %d DAY
        """, CACHE_TTL_DAYS);

        try {
            String placeIdsCsv = jdbcTemplate.queryForObject(sql, String.class, gridLat, gridLng, radiusMeters, normalizedKeyword);
            return placeIdsCsv == null || placeIdsCsv.isBlank()
                    ? Collections.emptyList()
                    : Arrays.asList(placeIdsCsv.split(","));
        } catch (EmptyResultDataAccessException e) {
            return null; // null means "no cache entry at all", distinct from an empty list of results
        }
    }

    public List<ScenicSpot> findByPlaceIds(List<String> placeIds) {
        if (placeIds == null || placeIds.isEmpty()) {
            return Collections.emptyList();
        }

        String inClause = placeIds.stream().map(id -> "?").collect(Collectors.joining(","));
        String sql = String.format("SELECT * FROM places_cache WHERE place_id IN (%s)", inClause);

        return jdbcTemplate.query(sql, spotRowMapper, placeIds.toArray());
    }

    public void saveKeywordSearchCache(double lat, double lng, int radiusMeters, String keyword, List<String> placeIds) {
        double gridLat = roundToGrid(lat);
        double gridLng = roundToGrid(lng);
        String normalizedKeyword = keyword.trim().toLowerCase();
        String placeIdsCsv = String.join(",", placeIds);

        String sql = """
        INSERT INTO keyword_search_cache (grid_lat, grid_lng, radius, keyword, place_ids, cached_at)
        VALUES (?, ?, ?, ?, ?, NOW())
        ON DUPLICATE KEY UPDATE place_ids = VALUES(place_ids), cached_at = NOW()
        """;

        jdbcTemplate.update(sql, gridLat, gridLng, radiusMeters, normalizedKeyword, placeIdsCsv);
    }

    private double roundToGrid(double coord) {
        return Math.round(coord / 0.05) * 0.05;
    }

    public int purgeExpired() {
        String sql = "DELETE FROM places_cache WHERE cached_at < NOW() - INTERVAL ? DAY";
        int deleted = jdbcTemplate.update(sql, CACHE_TTL_DAYS);
        log.info("Purged {} expired entries from places_cache", deleted);
        return deleted;
    }

    private Object[] buildParams(
            double minLat, double maxLat,
            double minLng, double maxLng,
            List<String> entityTypes
    ) {
        Object[] params = new Object[4 + entityTypes.size()];
        params[0] = minLat;
        params[1] = maxLat;
        params[2] = minLng;
        params[3] = maxLng;
        for (int i = 0; i < entityTypes.size(); i++) {
            params[4 + i] = entityTypes.get(i);
        }
        return params;
    }

    public byte[] findPhotoBytes(String placeId, int maxHeightPx) {
        String sql = String.format("""
        SELECT photo_bytes FROM places_cache
        WHERE place_id = ? AND photo_bytes_height_px = ?
          AND cached_at > NOW() - INTERVAL %d DAY
        """, CACHE_TTL_DAYS);
        try {
            return jdbcTemplate.queryForObject(sql, byte[].class, placeId, maxHeightPx);
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }

    public void savePhotoBytes(String placeId, int maxHeightPx, byte[] photoBytes) {
        String sql = "UPDATE places_cache SET photo_bytes = ?, photo_bytes_height_px = ? WHERE place_id = ?";
        jdbcTemplate.update(sql, photoBytes, maxHeightPx, placeId);
    }
    
    public void updateGooglePhoto(String placeId, String photoName) {
        jdbcTemplate.update("UPDATE places_cache SET google_photo = ? WHERE place_id = ?", photoName, placeId);
    }
}
