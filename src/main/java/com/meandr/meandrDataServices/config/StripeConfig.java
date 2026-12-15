package com.meandr.meandrDataServices.config;

import com.stripe.Stripe;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

@Configuration
public class StripeConfig {

    @Value("${stripe.secret-key:}")
    private String secretKey;

    @PostConstruct
    void init() {
        if (!secretKey.isBlank()) {
            Stripe.apiKey = secretKey;
        }
    }
}