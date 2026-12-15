package com.meandr.meandrDataServices.security;

import com.meandr.meandrDataServices.model.Users;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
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
    
        /** The tier that actually applies right now, computed from the user's data.*/
    
    public static String effectiveTier(Users user) {
        if (user == null) {
            return "guest";
        }
        // A tier set to premium by hand (your test accounts, comped users) has no expiry.
        if ("premium".equals(user.getTier())) {
            return "premium";
        }
        LocalDateTime until = user.getPremiumUntil();
        if (until != null && until.isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
            return "premium";
        }
        return "registered";
    }

    public TierCaps capsFor(Users user) {
        return capsFor(effectiveTier(user));
    }

    public int maxBeautifyStops(Users user) {
        return maxBeautifyStops(effectiveTier(user));
    }
}