package com.meandr.meandrDataServices.security;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "meandr.tiers")
public class TierProperties {
    private TierCaps guest      = new TierCaps(5,  5,  5,  0,  false, false, false);
    private TierCaps registered = new TierCaps(10, 10, 10, 10, true,  false, true);
    private TierCaps premium    = new TierCaps(-1, -1, 40, -1, true,  true,  true);
}