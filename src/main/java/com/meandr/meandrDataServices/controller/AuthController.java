package com.meandr.meandrDataServices.controller;

import com.meandr.meandrDataServices.model.Users;
import com.meandr.meandrDataServices.security.JwtUtil;
import com.meandr.meandrDataServices.service.EmailVerificationService;
import com.meandr.meandrDataServices.service.UsersService;
import io.jsonwebtoken.Claims;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;
import java.util.Map;
import java.lang.ArithmeticException;
import lombok.extern.slf4j.Slf4j;

//@CrossOrigin(origins = "https://meandr-app.vercel.app")
@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
@Slf4j
public class AuthController {

    private final UsersService usersService;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtil jwtUtil;
    private final EmailVerificationService emailVerificationService;

    // Username first, then email. Throws RuntimeException when neither matches.
    private Users findByLogin(String login) {
        try {
            return usersService.getApplicationUserByUsername(login);
        } catch (RuntimeException e) {
            return usersService.getApplicationUserByEmail(login);
        }
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody Map<String, String> body) {
        String login = body.get("login");    // username or email
        String password = body.get("password");

        try {
            Users user = findByLogin(login);

            // Password first, so this endpoint never reveals which accounts exist or their status
            if (!passwordEncoder.matches(password, user.getPasswordHash())) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(Map.of("message", "Invalid credentials"));
            }

            if (!user.isEmailVerified()) {
                try {
                    emailVerificationService.sendVerification(user);   // a fresh link, unless one was just sent
                } catch (Exception e) {
                    log.error("Could not send verification email for userId={}", user.getId(), e);
                }
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                        "error", "EMAIL_NOT_VERIFIED",
                        "message", "Please confirm your email address. We've sent you a new link."));
            }

            String token = jwtUtil.generateToken(user.getUsername());
            return ResponseEntity.ok(Map.of(
                    "token", token,
                    "id", user.getId(),
                    "username", user.getUsername(),
                    "navigationApp", user.getNavigationApp() != null ? user.getNavigationApp() : "",
                    "navigationVoice", user.getNavigationVoice() != null ? user.getNavigationVoice() : "",
                    "email", user.getEmail() != null ? user.getEmail() : "",
                    "displayName", user.getDisplayName() != null ? user.getDisplayName() : "",
                    "avatarUrl", user.getAvatarUrl() != null ? user.getAvatarUrl() : "",
                    "tier", com.meandr.meandrDataServices.security.TierPolicy.effectiveTier(user)
            ));

        } catch (RuntimeException e) {
            log.debug("Login failed: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Invalid credentials"));
        }
    }

    @PostMapping("/verify-email")
    public ResponseEntity<Map<String, String>> verifyEmail(@RequestBody Map<String, String> body) {
        boolean ok = emailVerificationService.verify(body.get("token"));
        return ok
                ? ResponseEntity.ok(Map.of("status", "VERIFIED"))
                : ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", "INVALID_OR_EXPIRED"));
    }

    @PostMapping("/resend-verification")
    public ResponseEntity<Map<String, String>> resendVerification(@RequestBody Map<String, String> body) {
        try {
            Users user = findByLogin(body.get("login"));
            if (!user.isEmailVerified()) {
                emailVerificationService.sendVerification(user);
            }
        } catch (RuntimeException e) {
            // same answer whether or not the account exists
        }
        return ResponseEntity.ok(Map.of("status", "IF_ACCOUNT_EXISTS_EMAIL_SENT"));
    }
}
