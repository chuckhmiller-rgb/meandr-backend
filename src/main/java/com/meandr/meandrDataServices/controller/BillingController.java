package com.meandr.meandrDataServices.controller;

import com.meandr.meandrDataServices.model.Users;
import com.meandr.meandrDataServices.security.CurrentUserResolver;
import com.meandr.meandrDataServices.security.TierPolicy;
import com.stripe.exception.StripeException;
import com.stripe.model.checkout.Session;
import com.stripe.param.checkout.SessionCreateParams;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Slf4j
@RestController
@RequestMapping("/api/v1/billing")
@RequiredArgsConstructor
public class BillingController {

    private final CurrentUserResolver currentUserResolver;

    @Value("${stripe.secret-key:}")
    private String secretKey;
    @Value("${stripe.price-monthly:}")
    private String priceMonthly;
    @Value("${stripe.price-yearly:}")
    private String priceYearly;
    @Value("${stripe.return-base-url:https://meandr.app}")
    private String returnBaseUrl;

    @PostMapping("/checkout")
    public ResponseEntity<?> checkout(@RequestBody Map<String, String> body,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {

        Users user = currentUserResolver.from(authHeader);
        if (secretKey.isBlank()) {
            return ResponseEntity.status(503).body(Map.of("message", "Billing is not available right now."));
        }

        String plan = body == null ? null : body.get("plan");
        String priceId = "monthly".equals(plan) ? priceMonthly : "yearly".equals(plan) ? priceYearly : null;
        if (priceId == null || priceId.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("message", "Unknown plan."));
        }
        if ("premium".equals(TierPolicy.effectiveTier(user))) {
            return ResponseEntity.status(409).body(Map.of("message",
                    "You're already premium. Use Manage subscription to make changes."));
        }

        try {
            String userId = String.valueOf(user.getId());
            SessionCreateParams.Builder params = SessionCreateParams.builder()
                    .setMode(SessionCreateParams.Mode.SUBSCRIPTION)
                    .addLineItem(SessionCreateParams.LineItem.builder()
                            .setPrice(priceId).setQuantity(1L).build())
                    .setSuccessUrl(returnBaseUrl + "/?billing=success")
                    .setCancelUrl(returnBaseUrl + "/?billing=cancel")
                    .setClientReferenceId(userId)
                    .putMetadata("userId", userId)
                    .setSubscriptionData(SessionCreateParams.SubscriptionData.builder()
                            .putMetadata("userId", userId).build());

            String existing = user.getStripeCustomerId();
            if (existing != null && !existing.isBlank()) {
                params.setCustomer(existing);
            } else {
                params.setCustomerEmail(user.getEmail());
            }

            Session session = Session.create(params.build());
            return ResponseEntity.ok(Map.of("url", session.getUrl()));
        } catch (StripeException e) {
            log.error("Stripe checkout failed for user {}: {}", user.getId(), e.getMessage());
            return ResponseEntity.status(502).body(Map.of("message", "Could not start checkout. Please try again."));
        }
    }

    @PostMapping("/portal")
    public ResponseEntity<?> portal(
            @RequestHeader(value = "Authorization", required = false) String authHeader) {

        Users user = currentUserResolver.from(authHeader);
        if (secretKey.isBlank()) {
            return ResponseEntity.status(503).body(Map.of("message", "Billing is not available right now."));
        }
        String customerId = user.getStripeCustomerId();
        if (customerId == null || customerId.isBlank()) {
            return ResponseEntity.status(404).body(Map.of("message", "There's no subscription to manage."));
        }
        try {
            com.stripe.param.billingportal.SessionCreateParams params
                    = com.stripe.param.billingportal.SessionCreateParams.builder()
                            .setCustomer(customerId).setReturnUrl(returnBaseUrl).build();
            com.stripe.model.billingportal.Session session
                    = com.stripe.model.billingportal.Session.create(params);
            return ResponseEntity.ok(Map.of("url", session.getUrl()));
        } catch (StripeException e) {
            log.error("Stripe portal failed for user {}: {}", user.getId(), e.getMessage());
            return ResponseEntity.status(502).body(Map.of("message", "Could not open billing. Please try again."));
        }
    }
}