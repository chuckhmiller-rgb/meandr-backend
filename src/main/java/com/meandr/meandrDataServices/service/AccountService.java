package com.meandr.meandrDataServices.service;

import com.meandr.meandrDataServices.model.Users;
import com.stripe.exception.StripeException;
import com.stripe.model.Subscription;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Slf4j
@Service
@RequiredArgsConstructor
public class AccountService {

    private final JdbcTemplate jdbc;

    @Value("${stripe.secret-key:}")
    private String stripeSecretKey;

    /** Stops billing first. If Stripe fails, nothing is deleted, so nobody is billed for a deleted account. */
    public void cancelBilling(Users user) {
        String subId = user.getStripeSubscriptionId();
        if (subId == null || subId.isBlank() || stripeSecretKey == null || stripeSecretKey.isBlank()) {
            return;
        }
        try {
            Subscription sub = Subscription.retrieve(subId);
            if (!"canceled".equals(sub.getStatus())) {
                sub.cancel();
            }
        } catch (StripeException e) {
            if ("resource_missing".equals(e.getCode())) {
                return; // already gone on Stripe's side
            }
            log.error("Could not cancel Stripe subscription {} for user {}: {}", subId, user.getId(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "We couldn't cancel your subscription just now, so nothing was deleted. Please try again.");
        }
    }

    @Transactional
    public void deleteAccount(Users user) {
        Long id = user.getId();
        String name = user.getUsername();
        jdbc.update("DELETE FROM route_ratings WHERE user_id = ? OR route_id IN (SELECT id FROM user_routes WHERE user_name = ?)", id, name);
        jdbc.update("DELETE FROM route_stops WHERE route_id IN (SELECT id FROM user_routes WHERE user_name = ?)", name);
        jdbc.update("DELETE FROM user_routes WHERE user_name = ?", name);
        jdbc.update("DELETE FROM waypoint_photos WHERE user_id = ?", id);
        jdbc.update("DELETE FROM user_entity_preferences WHERE user_id = ?", id);
        jdbc.update("DELETE FROM email_verification_tokens WHERE user_id = ?", id);
        jdbc.update("DELETE FROM password_reset_tokens WHERE user_id = ?", id);
        jdbc.update("DELETE FROM application_users WHERE username = ?", name);
        log.info("Deleted account for user id {}", id);
    }
}