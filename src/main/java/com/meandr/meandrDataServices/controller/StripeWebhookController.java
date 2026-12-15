package com.meandr.meandrDataServices.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meandr.meandrDataServices.model.Users;
import com.meandr.meandrDataServices.repository.UsersRepository;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.model.Event;
import com.stripe.net.Webhook;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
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
public class StripeWebhookController {

    private final UsersRepository usersRepository;
    private final ObjectMapper objectMapper;

    @Value("${stripe.webhook-secret:}")
    private String webhookSecret;

    @PostMapping("/webhook")
    public ResponseEntity<String> handle(@RequestBody byte[] rawBody,
            @RequestHeader(value = "Stripe-Signature", required = false) String signature) {

        if (webhookSecret.isBlank()) {
            return ResponseEntity.status(503).body("not configured");
        }
        String payload = new String(rawBody, StandardCharsets.UTF_8);

        Event event;
        try {
            event = Webhook.constructEvent(payload, signature, webhookSecret);
        } catch (SignatureVerificationException | IllegalArgumentException e) {
            log.warn("Rejected Stripe webhook: bad signature");
            return ResponseEntity.badRequest().body("bad signature");
        }

        try {
            JsonNode object = objectMapper.readTree(payload).path("data").path("object");
            switch (event.getType()) {
                case "checkout.session.completed" -> onCheckoutCompleted(object);
                case "customer.subscription.created",
                     "customer.subscription.updated",
                     "customer.subscription.deleted" -> onSubscriptionChanged(object);
                default -> { /* other events are ignored */ }
            }
        } catch (Exception e) {
            log.error("Stripe webhook {} failed: {}", event.getType(), e.getMessage(), e);
            return ResponseEntity.status(500).body("error"); // Stripe retries
        }
        return ResponseEntity.ok("ok");
    }

    private void onCheckoutCompleted(JsonNode session) {
        String customerId = text(session, "customer");
        String subscriptionId = text(session, "subscription");
        Optional<Users> found = findUser(customerId, text(session, "client_reference_id"));
        if (found.isEmpty()) {
            log.warn("Checkout completed but no matching user (customer={})", customerId);
            return;
        }
        Users user = found.get();
        if (customerId != null) {
            user.setStripeCustomerId(customerId);
        }
        if (subscriptionId != null) {
            user.setStripeSubscriptionId(subscriptionId);
        }
        usersRepository.save(user);
    }

    private void onSubscriptionChanged(JsonNode sub) {
        String customerId = text(sub, "customer");
        String subscriptionId = text(sub, "id");
        String status = text(sub, "status");
        Optional<Users> found = findUser(customerId, text(sub.path("metadata"), "userId"));
        if (found.isEmpty()) {
            log.warn("Subscription event but no matching user (customer={})", customerId);
            return;
        }
        Users user = found.get();
        if (user.getStripeCustomerId() == null && customerId != null) {
            user.setStripeCustomerId(customerId);
        }

        // Newer Stripe API versions put the period end on the item; older ones on the subscription.
        long periodEnd = sub.path("items").path("data").path(0).path("current_period_end").asLong(0);
        if (periodEnd == 0) {
            periodEnd = sub.path("current_period_end").asLong(0);
        }
        if (periodEnd == 0 || status == null) {
            log.warn("Subscription {} has no period end or status; ignoring", subscriptionId);
            return;
        }
        LocalDateTime paidThrough = LocalDateTime.ofEpochSecond(periodEnd, 0, ZoneOffset.UTC);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        switch (status) {
            case "active", "trialing", "past_due" -> {
                user.setPremiumUntil(paidThrough);
                user.setStripeSubscriptionId(subscriptionId);
            }
            case "canceled", "unpaid", "incomplete_expired" -> {
                // Ignore the end of an old subscription if the user has since started a newer one.
                String current = user.getStripeSubscriptionId();
                if (current != null && subscriptionId != null && !current.equals(subscriptionId)) {
                    log.info("Ignoring cancel for old subscription {}", subscriptionId);
                    return;
                }
                user.setPremiumUntil(paidThrough.isBefore(now) ? paidThrough : now);
            }
            default -> {
                return; // incomplete, paused, etc.: leave things as they are
            }
        }
        usersRepository.save(user);
        log.info("Subscription {} for user {} is {} (premium until {})",
                subscriptionId, user.getId(), status, user.getPremiumUntil());
    }

    private Optional<Users> findUser(String customerId, String userIdText) {
        if (customerId != null && !customerId.isBlank()) {
            Optional<Users> byCustomer = usersRepository.findByStripeCustomerId(customerId);
            if (byCustomer.isPresent()) {
                return byCustomer;
            }
        }
        if (userIdText != null && userIdText.matches("\\d+")) {
            return usersRepository.findById(Long.parseLong(userIdText));
        }
        return Optional.empty();
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isMissingNode() || v.isNull() ? null : v.asText();
    }
}