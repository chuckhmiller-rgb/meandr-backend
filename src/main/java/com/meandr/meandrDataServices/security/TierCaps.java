package com.meandr.meandrDataServices.security;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class TierCaps {
    private int maxBeautifyStops;
    private int maxCustomStops;
    private int maxBeautifyIterationsPerDay;
    private int savedRoutes;
    private int recentRoutes;   // unsaved "recent" routes kept per user, oldest dropped first; -1 = unlimited
    private boolean customRoutes;
    private boolean avatars;
    private boolean photos;
}