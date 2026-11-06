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

    /** Sends a fresh link. Returns false when one was sent less than a minute ago. */
    @Transactional
    public boolean sendVerification(Users user) {
        boolean tooSoon = tokenRepository.findTopByUserIdOrderByCreatedAtDesc(user.getId())
                .map(last -> last.getCreatedAt().isAfter(LocalDateTime.now().minus(RESEND_COOLDOWN)))
                .orElse(false);
        if (tooSoon) return false;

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

    /** Marks the account verified when the token is valid, unused and unexpired. */
    @Transactional
    public boolean verify(String token) {
        if (token == null || token.isBlank()) return false;
        return tokenRepository.findByTokenHash(sha256Hex(token))
                .filter(t -> t.getUsedAt() == null && t.getExpiresAt().isAfter(LocalDateTime.now()))
                .map(t -> {
                    t.setUsedAt(LocalDateTime.now());
                    Users u = usersRepository.findById(t.getUserId()).orElseThrow();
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
