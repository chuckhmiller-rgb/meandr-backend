package com.meandr.meandrDataServices.controller;

import com.meandr.meandrDataServices.dto.UserPublicDto;
import com.meandr.meandrDataServices.dto.UserSelfDto;
import com.meandr.meandrDataServices.dto.UsersRegistrationDto;
import com.meandr.meandrDataServices.dto.UsersUpdateDto;
import com.meandr.meandrDataServices.model.Users;
import com.meandr.meandrDataServices.preferences.PreferenceTier;
import com.meandr.meandrDataServices.repository.UsersRepository;
import com.meandr.meandrDataServices.security.JwtUtil;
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
    @Autowired
    private Patcher patcher;
    @Autowired
    private JwtUtil jwtUtil;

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
        userRepository.save(user);
        return ResponseEntity.ok(UserSelfDto.from(user));
    }

    @GetMapping("/me")
    public ResponseEntity<UserSelfDto> getCurrentUser(@RequestHeader("Authorization") String authHeader) {
        String token = authHeader.replace("Bearer ", "");
        String username = jwtUtil.extractUsername(token);
        return ResponseEntity.ok(UserSelfDto.from(userService.getApplicationUserByUsername(username)));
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
