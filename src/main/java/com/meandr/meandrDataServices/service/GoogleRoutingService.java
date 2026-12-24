package com.meandr.meandrDataServices.service;

import com.google.maps.DirectionsApi;
import com.google.maps.GeoApiContext;
import com.google.maps.model.DirectionsLeg;
import com.google.maps.model.DirectionsResult;
import com.google.maps.model.LatLng;
import com.google.maps.model.TravelMode;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** Plain point-to-point driving estimates from Google Directions. */
@Slf4j
@Service
@RequiredArgsConstructor
public class GoogleRoutingService {

    public record DriveEstimate(long durationSeconds, long distanceMeters) {
    }

    private final GeoApiContext context;

    /** The fastest drive between two points, or empty when there isn't one or Google can't be reached. */
    public Optional<DriveEstimate> estimateDrive(double originLat, double originLng, double destLat, double destLng) {
        try {
            DirectionsResult result = DirectionsApi.newRequest(context)
                    .origin(new LatLng(originLat, originLng))
                    .destination(new LatLng(destLat, destLng))
                    .mode(TravelMode.DRIVING)
                    .await();
            if (result.routes == null || result.routes.length == 0) {
                return Optional.empty();
            }
            long seconds = 0;
            long meters = 0;
            for (DirectionsLeg leg : result.routes[0].legs) {
                seconds += leg.duration.inSeconds;
                meters += leg.distance.inMeters;
            }
            return Optional.of(new DriveEstimate(seconds, meters));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            log.error("Drive estimate failed: {}", e.getMessage());
            return Optional.empty();
        }
    }
}
