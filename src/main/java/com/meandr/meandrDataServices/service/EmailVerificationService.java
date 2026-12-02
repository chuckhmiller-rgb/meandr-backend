package com.meandr.meandrDataServices.service;

import com.meandr.meandrDataServices.model.EmailVerificationToken;
import com.meandr.meandrDataServices.model.Users;
import com.meandr.meandrDataServices.repository.EmailVerificationTokenRepository;
import com.meandr.meandrDataServices.repository.UsersRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;

@Service
@RequiredArgsConstructor
@Slf4j
public class EmailVerificationService {

    private static final Duration TOKEN_LIFETIME = Duration.ofHours(24);
    private static final Duration RESEND_COOLDOWN = Duration.ofSeconds(60);

    private final UsersRepository usersRepository;
    private final EmailVerificationTokenRepository tokenRepository;
    private final JavaMailSender mailSender;
    private final SecureRandom random = new SecureRandom();

    @Value("${app.email-verification.base-url}")
    private String baseUrl;                    // e.g. https://meandr.app/verify-email

    /**
     * Sends a fresh link. Returns false when one was sent less than a minute
     * ago.
     */
    @Transactional
    public boolean sendVerification(Users user) {
        boolean tooSoon = tokenRepository.findTopByUserIdOrderByCreatedAtDesc(user.getId())
                .map(last -> last.getCreatedAt().isAfter(LocalDateTime.now().minus(RESEND_COOLDOWN)))
                .orElse(false);
        if (tooSoon) {
            return false;
        }

        tokenRepository.invalidateAllForUser(user.getId());   // older links stop working

        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);

        EmailVerificationToken row = new EmailVerificationToken();
        row.setUserId(user.getId());
        row.setTokenHash(sha256Hex(token));
        row.setExpiresAt(LocalDateTime.now().plus(TOKEN_LIFETIME));
        tokenRepository.save(row);

        SimpleMailMessage msg = new SimpleMailMessage();
        msg.setTo(user.getEmail());
        msg.setSubject("Confirm your meandr email");
        msg.setText("Welcome to meandr!\n\nConfirm your email address by opening this link "
                + "(it works for 24 hours):\n\n" + baseUrl + "?token=" + token
                + "\n\nIf you didn't create a meandr account, you can ignore this message.");
        mailSender.send(msg);
        log.info("Verification email sent to userId={}", user.getId());
        return true;
    }

    private static final Duration CHANGE_TOKEN_LIFETIME = Duration.ofHours(1);

    /**
     * Starts an email change. The link goes only to the NEW address, and the
     * account keeps its current email until it's clicked. Returns false only
     * when asked again within the cooldown. Returns true even when nothing is
     * sent (new address already taken), so callers can't use this to discover
     * which addresses have accounts.
     */
    @Transactional
    public boolean requestEmailChange(Users user, String newEmail) {
        boolean tooSoon = tokenRepository.findTopByUserIdOrderByCreatedAtDesc(user.getId())
                .map(last -> last.getCreatedAt().isAfter(LocalDateTime.now().minus(RESEND_COOLDOWN)))
                .orElse(false);
        if (tooSoon) {
            return false;
        }

        if (newEmail.equalsIgnoreCase(user.getEmail()) || usersRepository.existsByEmailIgnoreCase(newEmail)) {
            log.info("Email change not sent for userId={} (address unavailable)", user.getId());
            return true;
        }

        tokenRepository.invalidateAllForUser(user.getId());

        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);

        EmailVerificationToken row = new EmailVerificationToken();
        row.setUserId(user.getId());
        row.setTokenHash(sha256Hex(token));
        row.setNewEmail(newEmail);
        row.setExpiresAt(LocalDateTime.now().plus(CHANGE_TOKEN_LIFETIME));
        tokenRepository.save(row);

        SimpleMailMessage toNew = new SimpleMailMessage();
        toNew.setTo(newEmail);
        toNew.setSubject("Confirm your new meandr email");
        toNew.setText("Confirm this as the email address for your meandr account by opening this link "
                + "(it works for 1 hour):\n\n" + baseUrl + "?token=" + token
                + "\n\nIf you didn't ask to change your email, you can ignore this message.");
        mailSender.send(toNew);

        SimpleMailMessage toOld = new SimpleMailMessage();
        toOld.setTo(user.getEmail());
        toOld.setSubject("A change to your meandr email was requested");
        toOld.setText("Someone asked to change the email on your meandr account. Nothing has changed yet, "
                + "and your current email still works for signing in.\n\n"
                + "If this wasn't you, change your password right away.");
        mailSender.send(toOld);

        log.info("Email change link sent for userId={}", user.getId());
        return true;
    }

    /**
     * Marks the account verified when the token is valid, unused and unexpired.
     */
        @Transactional
    public boolean verify(String token) {
        if (token == null || token.isBlank()) return false;
        return tokenRepository.findByTokenHash(sha256Hex(token))
                .filter(t -> t.getUsedAt() == null && t.getExpiresAt().isAfter(LocalDateTime.now()))
                .map(t -> {
                    t.setUsedAt(LocalDateTime.now());
                    Users u = usersRepository.findById(t.getUserId()).orElseThrow();
                    String newEmail = t.getNewEmail();
                    if (newEmail != null && !newEmail.isBlank()) {
                        if (usersRepository.existsByEmailIgnoreCase(newEmail)) {
                            return false;                  // someone registered it while the link was out
                        }
                        u.setEmail(newEmail);
                    }
                    u.setEmailVerified(true);
                    u.setEmailVerifiedAt(LocalDateTime.now());
                    return true;
                }).orElse(false);
    }

    private static String sha256Hex(String s) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
