package com.meandr.meandrDataServices.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.http.MediaType;

import com.meandr.meandrDataServices.dto.UserPublicDto;
import com.meandr.meandrDataServices.dto.UserSelfDto;
import com.meandr.meandrDataServices.dto.UsersRegistrationDto;
import com.meandr.meandrDataServices.dto.UsersUpdateDto;
import com.meandr.meandrDataServices.model.Users;
import com.meandr.meandrDataServices.preferences.PreferenceTier;
import com.meandr.meandrDataServices.repository.UsersRepository;
import com.meandr.meandrDataServices.security.JwtUtil;
import com.meandr.meandrDataServices.service.AccountService;
import com.meandr.meandrDataServices.service.EmailVerificationService;
import com.meandr.meandrDataServices.service.EntityPreferenceService;
import com.meandr.meandrDataServices.service.UsersService;
import com.meandr.meandrDataServices.util.Patcher;
import io.jsonwebtoken.JwtException;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

@CrossOrigin(origins = "https://meandr-app.vercel.app")
@Slf4j
@RestController
@RequestMapping("/api/v1/users")
@RequiredArgsConstructor
public class UsersController {

    // private UsersService userService;
    private final UsersService userService;
    private final UsersRepository userRepository;
    private final EmailVerificationService emailVerificationService;
    private final EntityPreferenceService entityPreferenceService;

    private final PasswordEncoder passwordEncoder;

    private final ObjectMapper objectMapper;
    @Autowired
    private Patcher patcher;
    @Autowired
    private JwtUtil jwtUtil;
    @Autowired
    private AccountService accountService;

    /*
     * @GetMapping("/getAllUsers")
     * public ResponseEntity<List<UsersResponseDto>> getAllUsers() {
     * return ResponseEntity.ok(userService.getAllUsers());
     * }
     */
    @GetMapping("/exists/{username}")
    public ResponseEntity<Boolean> existsByUsername(@PathVariable String username) {
        boolean exists = userService.existsByUsername(username);
        return ResponseEntity.ok(exists);
    }

    @GetMapping("/username/{username}")
    public ResponseEntity<UserPublicDto> getByUsername(@PathVariable String username) {
        return ResponseEntity.ok(UserPublicDto.from(userService.getApplicationUserByUsername(username)));
    }

    @PostMapping("/register")
    public ResponseEntity<Map<String, String>> registerUser(@Valid @RequestBody UsersRegistrationDto registrationDto) {

        if (userRepository.existsByEmailIgnoreCase(registrationDto.getEmail())
                || userRepository.existsByUsernameIgnoreCase(registrationDto.getUsername())) {
            return duplicateAccountResponse();
        }

        Users createdUser;
        try {
            createdUser = userService.createUser(registrationDto);
        } catch (DataIntegrityViolationException ex) {
            return duplicateAccountResponse();
        }

        try {
            emailVerificationService.sendVerification(createdUser);
        } catch (Exception e) {
            // The account exists. If the mail server hiccups, the person can ask for
            // another link.
            log.error("Could not send verification email for userId={}", createdUser.getId(), e);
        }
        return new ResponseEntity<>(Map.of("status", "VERIFICATION_SENT"), HttpStatus.CREATED);
    }

    private ResponseEntity<Map<String, String>> duplicateAccountResponse() {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("message",
                        "We couldn't create your account with those details. If you already have an account, click back and try signing in or use Forgot password. Otherwise, try a different username or email."));
    }

    @PutMapping("/model/{userName}")
    public ResponseEntity<UserSelfDto> updateUser(
            @PathVariable String userName,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody UsersUpdateDto updateDto) {

        requireCaller(authHeader, userName);
        Users updatedUser = userService.updateUser(userName, updateDto);
        return ResponseEntity.ok(UserSelfDto.from(updatedUser));
    }

    @PostMapping("/{userName}/preferences")
    public ResponseEntity<Void> savePreferences(
            @PathVariable String userName,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody Map<String, String> prefsMap) {

        requireCaller(authHeader, userName);
        Users user = userRepository.findByUsername(userName)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        List<EntityPreferenceService.PreferenceEntry> entries = prefsMap.entrySet().stream()
                .map(e -> new EntityPreferenceService.PreferenceEntry(
                e.getKey(),
                PreferenceTier.valueOf(e.getValue())))
                .collect(Collectors.toList());
        entityPreferenceService.savePreferences(user.getId(), entries);
        return ResponseEntity.ok().build();
    }

    @PostMapping("/{userName}/change-email")
    public ResponseEntity<Map<String, String>> requestEmailChange(
            @PathVariable String userName,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody Map<String, String> body) {

        requireCaller(authHeader, userName);
        Users user = userRepository.findByUsername(userName)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        String newEmail = body.get("newEmail") == null ? "" : body.get("newEmail").trim();
        String password = body.get("password");

        if (newEmail.length() > 255 || !newEmail.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
            return ResponseEntity.badRequest().body(Map.of("message", "Enter a valid email address."));
        }
        if (password == null || !passwordEncoder.matches(password, user.getPasswordHash())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Password is incorrect."));
        }
        if (!emailVerificationService.requestEmailChange(user, newEmail)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("message", "Please wait a minute before trying again."));
        }
        return ResponseEntity.ok(Map.of("message",
                "If that address can be used, we've sent a confirmation link to it. Your email changes once you open it."));
    }

    private static final Set<String> PATCHABLE_FIELDS = Set.of(
            "firstName", "lastName", "displayName", "phone", "countryCode",
            "navigationApp", "navigationVoice", "avatarUrl", "bio");

    @PatchMapping("/patch/{userName}")
    public ResponseEntity<UserSelfDto> updateFields(
            @PathVariable String userName,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody Map<String, Object> updates) {

        requireCaller(authHeader, userName);

        Map<String, Object> allowed = new HashMap<>();
        for (Map.Entry<String, Object> e : updates.entrySet()) {
            if (PATCHABLE_FIELDS.contains(e.getKey())) {
                allowed.put(e.getKey(), e.getValue());
            }
        }

        Users user = userRepository.findByUsername(userName)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        patcher.applyPatch(user, allowed);
        if (updates.containsKey("vehicleRangeMiles")) {
            user.setVehicleRangeMiles(parseVehicleRange(updates.get("vehicleRangeMiles")));
        }
        if (updates.containsKey("chargerType")) {
            user.setChargerType(parseChargerType(updates.get("chargerType")));
        }
        if (updates.containsKey("rangeBufferPercent")) {
            user.setRangeBufferPercent(parseBuffer(updates.get("rangeBufferPercent")));
        }
        if (updates.containsKey("adapterTypes")) {
            user.setAdapterTypes(parseAdapterTypes(updates.get("adapterTypes")));
        }
        userRepository.save(user);
        return ResponseEntity.ok(UserSelfDto.from(user));
    }

    private static final Set<String> CHARGER_TYPES = Set.of("NACS", "CCS", "CHADEMO", "J1772");

    // Blank clears it. Anything else must be a whole number of miles in a believable range.
    private static Integer parseVehicleRange(Object raw) {
        if (raw == null || raw.toString().isBlank()) {
            return null;
        }
        int miles;
        try {
            miles = raw instanceof Number n ? n.intValue() : Integer.parseInt(raw.toString().trim());
        } catch (NumberFormatException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Vehicle range must be a number of miles.");
        }
        if (miles < 20 || miles > 700) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Vehicle range must be between 20 and 700 miles.");
        }
        return miles;
    }

    // Accepts "CCS,J1772" (or a JSON list); keeps only known types, drops duplicates, null when empty.
    private static String parseAdapterTypes(Object raw) {
        if (raw == null || raw.toString().isBlank()) {
            return null;
        }
        List<String> parts = raw instanceof List<?> l
                ? l.stream().map(String::valueOf).toList()
                : List.of(raw.toString().split(","));
        java.util.LinkedHashSet<String> clean = new java.util.LinkedHashSet<>();
        for (String p : parts) {
            String t = p.trim().toUpperCase();
            if (t.isEmpty()) {
                continue;
            }
            if (!CHARGER_TYPES.contains(t)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown adapter type.");
            }
            clean.add(t);
        }
        return clean.isEmpty() ? null : String.join(",", clean);
    }

    private static Integer parseBuffer(Object raw) {
        if (raw == null || raw.toString().isBlank()) {
            return null;
        }
        int pct;
        try {
            pct = raw instanceof Number n ? n.intValue() : Integer.parseInt(raw.toString().trim());
        } catch (NumberFormatException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Range buffer must be a percentage.");
        }
        if (pct < 0 || pct > 50) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Range buffer must be between 0 and 50 percent.");
        }
        return pct;
    }

    private static String parseChargerType(Object raw) {
        if (raw == null || raw.toString().isBlank()) {
            return null;
        }
        String type = raw.toString().trim().toUpperCase();
        if (!CHARGER_TYPES.contains(type)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown charger type.");
        }
        return type;
    }

    private static final Set<String> SETTING_KEYS = Set.of(
            "mf", "dwell", "restStopCadence", "avoidHighways", "avoidTolls",
            "includeKeywords", "excludeKeywords");
    private static final int MAX_SETTINGS_CHARS = 4000;

    @GetMapping("/{userName}/settings")
    public ResponseEntity<String> getSettings(
            @PathVariable String userName,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {

        requireCaller(authHeader, userName);
        Users user = userRepository.findByUsername(userName)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        String json = user.getSettings() == null ? "{}" : user.getSettings();
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(json);
    }

    @PutMapping("/{userName}/settings")
    public ResponseEntity<Void> saveSettings(
            @PathVariable String userName,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody Map<String, Object> settings) {

        requireCaller(authHeader, userName);
        Map<String, Object> clean = new HashMap<>();
        for (Map.Entry<String, Object> e : settings.entrySet()) {
            if (SETTING_KEYS.contains(e.getKey())) {
                clean.put(e.getKey(), e.getValue());
            }
        }
        String json;
        try {
            json = objectMapper.writeValueAsString(clean);
        } catch (JsonProcessingException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        if (json.length() > MAX_SETTINGS_CHARS) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        }
        Users user = userRepository.findByUsername(userName)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        user.setSettings(json);
        userRepository.save(user);
        return ResponseEntity.ok().build();
    }

    @GetMapping("/me")
    public ResponseEntity<UserSelfDto> getCurrentUser(@RequestHeader("Authorization") String authHeader) {
        String token = authHeader.replace("Bearer ", "");
        String username = jwtUtil.extractUsername(token);
        return ResponseEntity.ok(UserSelfDto.from(userService.getApplicationUserByUsername(username)));
    }

    @DeleteMapping("/me")
    public ResponseEntity<?> deleteMyAccount(@RequestHeader("Authorization") String authHeader,
            @RequestBody Map<String, String> body) {
        String token = authHeader.replace("Bearer ", "");
        String username = jwtUtil.extractUsername(token);
        Users user = userService.getApplicationUserByUsername(username);

        String password = body == null ? null : body.get("password");
        if (password == null || !passwordEncoder.matches(password, user.getPasswordHash())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "That password isn't correct."));
        }

        accountService.cancelBilling(user);
        accountService.deleteAccount(user);
        return ResponseEntity.ok(Map.of("message", "Account deleted."));
    }

    @GetMapping("/{userName}/preferences")
    public ResponseEntity<Map<String, String>> getPreferences(@PathVariable String userName) {
        Users user = userRepository.findByUsername(userName)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        Map<String, String> prefsMap = entityPreferenceService.loadPreferences(user.getId())
                .stream()
                .collect(Collectors.toMap(
                        EntityPreferenceService.PreferenceEntry::getEntityTypeId,
                        e -> e.getTier().name()));
        return ResponseEntity.ok(prefsMap);
    }

    private void requireCaller(String authHeader, String userName) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        String caller;
        try {
            caller = jwtUtil.extractUsername(authHeader.substring(7));
        } catch (JwtException e) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        if (!caller.equals(userName)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }
}
