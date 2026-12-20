package com.meandr.meandrDataServices.dto;

import lombok.Data;
import lombok.NoArgsConstructor;
import java.util.List;
import java.util.Map;

@Data
@NoArgsConstructor
public class UpdateRouteRequestDto {
    private String masterPolyline;
    private Integer baseTripMins;
    private Integer addedMins;
    private Double budgetUtilization;
    private List<StopDto> stops;
    private List<StopDto> rejectedStops;
    private List<Map<String, Double>> restStopZones;
    private String restStopCadence;
    private String routeName;
    private String originName;
    private String destinationName;
    private Double originLat;
    private Double originLng;
    private Double destLat;
    private Double destLng;

    @Data
    @NoArgsConstructor
    public static class StopDto {
        private String placeId;
        private String placeName;
        private String placeAddress;
        private Float placeLat;
        private Float placeLon;
        private String entityType;
        private Integer detourMins;
        private Double rating;
        private Integer reviewsTotal;
        private String openingHoursJson;
        private String evChargeOptions;
        private String utcOffsetMinutes;
        private String googlePhoto;
        private String nationalPhoneNumber;
        private String internationalPhoneNumber;
        private Double distFromStart;
        private Boolean isRestZoneAddition;
        private String overlayKind;
        private Double score;
        private Boolean isManuallyAdded;
    }
}