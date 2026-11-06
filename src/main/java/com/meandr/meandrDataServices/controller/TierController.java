package com.meandr.meandrDataServices.controller;

import com.meandr.meandrDataServices.security.TierCaps;
import com.meandr.meandrDataServices.security.TierProperties;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/tiers")
@RequiredArgsConstructor
public class TierController {

    private final TierProperties tiers;

    @GetMapping
    public Map<String, TierCaps> getTiers() {
        return Map.of(
                "guest", tiers.getGuest(),
                "registered", tiers.getRegistered(),
                "premium", tiers.getPremium());
    }
}