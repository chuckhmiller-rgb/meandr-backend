package com.meandr.meandrDataServices.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;
import java.util.List;
import java.util.ArrayList;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;

@Entity
@Table(name = "user_routes")
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserRoute {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_name")
    private String userName;

    @Column(name = "route_name")
    private String routeName;
    
    @Column(name = "route_type")
    private String routeType;

    @Column(name = "origin_name")
    private String originName;

    @Column(name = "destination_name")
    private String destinationName;

    @Column(name = "origin_lat")
    private Double originLat;

    @Column(name = "origin_lng")
    private Double originLng;

    @Column(name = "dest_lat")
    private Double destLat;

    @Column(name = "dest_lng")
    private Double destLng;

    @Column(name = "master_polyline", columnDefinition = "MEDIUMTEXT")
    private String masterPolyline;

    @Column(name = "base_trip_mins")
    private Integer baseTripMins;

    @Column(name = "added_mins")
    private Integer addedMins;

    @Column(name = "mf")
    private Integer mf;

    @Column(name = "avoid_highways")
    private Boolean avoidHighways = false;

    @Column(name = "avoid_tolls")
    private Boolean avoidTolls = false;

    @Column(name = "exclude_origin")
    private Boolean excludeOrigin = false;

    @Column(name = "exclude_dest")
    private Boolean excludeDest = false;
    
    @Column(name = "exclude_closed_now")
    private Boolean excludeClosedNow = false;
    
    @Column(name = "include_keywords", columnDefinition = "TEXT")
    private String includeKeywords;
    
    @Column(name = "exclude_keywords", columnDefinition = "TEXT")
    private String excludeKeywords;

    @Column(name = "entity_preferences", columnDefinition = "TEXT")
    private String entityPreferences;

    @Column(name = "is_saved")
    private Boolean isSaved = false;

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @Column(name = "expires_at")
    private LocalDateTime expiresAt;

    @Column(name = "rejected_stops", columnDefinition = "JSON")
    private String rejectedStops;
    
    @Column(name = "rest_stop_zones", columnDefinition = "JSON")
    private String restStopZones;
    
    @Column(name = "rest_stop_cadence", columnDefinition = "TEXT")
    private String restStopCadence;
    
    @Column(name = "budget_utilization")
    private Double budgetUtilization;

    @Column(nullable = false)
    private boolean deleted = false;

    @Column
    private LocalDateTime deletedAt;

    @OneToMany(mappedBy = "route", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("stop_order ASC")
    @Builder.Default
    @JsonIgnore
    private List<RouteStop> stops = new ArrayList<>();

    /** The route's own stops. Overlay stops (charging, lodging...) are sent separately as overlayStops. */
    @JsonProperty("stops")
    public List<RouteStop> getMainStops() {
        return stops.stream().filter(s -> s.getOverlayKind() == null).toList();
    }

    @JsonProperty("overlayStops")
    public List<RouteStop> getOverlayStops() {
        return stops.stream().filter(s -> s.getOverlayKind() != null).toList();
    }

    @PrePersist
    public void prePersist() {
        createdAt = LocalDateTime.now();
        if (!Boolean.TRUE.equals(isSaved)) {
            expiresAt = LocalDateTime.now().plusDays(30);
        }
    }
}
