package com.meandr.meandrDataServices.security;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class TierPolicy {

    private final TierProperties tiers;

    public TierCaps capsFor(String tier) {
        if ("premium".equals(tier)) {
            return tiers.getPremium();
        }
        if ("registered".equals(tier)) {
            return tiers.getRegistered();
        }
        return tiers.getGuest();   // guests (no token) and any unrecognized tier
    }

    public int maxBeautifyStops(String tier) {
        int value = capsFor(tier).getMaxBeautifyStops();
        return value < 0 ? Integer.MAX_VALUE : value;
    }
}