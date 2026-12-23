package com.xnullcode.authservice.controller;

import com.xnullcode.authservice.dto.AuthResponse;
import com.xnullcode.authservice.entity.User;
import com.xnullcode.authservice.repository.UserRepository;
import com.xnullcode.authservice.security.JwtUtil;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api/user")
public class UserController {

    private static final int MAX_BCRYPT_BYTES = 72;

    private final UserRepository userRepository;
    private final JwtUtil jwtUtil;
    private final PasswordEncoder passwordEncoder;

    public UserController(UserRepository userRepository, JwtUtil jwtUtil, PasswordEncoder passwordEncoder) {
        this.userRepository = userRepository;
        this.jwtUtil = jwtUtil;
        this.passwordEncoder = passwordEncoder;
    }

    private boolean matchesPassword(String rawPassword, String encodedPassword) {
        if (rawPassword == null || rawPassword.isBlank() || encodedPassword == null || encodedPassword.isBlank()) {
            return false;
        }
        if (rawPassword.getBytes(StandardCharsets.UTF_8).length > MAX_BCRYPT_BYTES) {
            return false;
        }
        return passwordEncoder.matches(rawPassword, encodedPassword);
    }

    private boolean hasPasscode(String encodedPasscode) {
        return encodedPasscode != null && !encodedPasscode.isBlank();
    }

    private String validateOptionalSecret(String value, String label) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        if (value.isBlank()) {
            return label + " cannot be blank";
        }
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_BCRYPT_BYTES) {
            return label + " must not exceed 72 bytes";
        }
        return null;
    }

    @PutMapping("/settings")
    public ResponseEntity<?> updateSettings(@RequestBody Map<String, String> request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || authentication.getName() == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }
        String currentUsername = authentication.getName();
        Optional<User> userOpt = userRepository.findByUsername(currentUsername);

        if (userOpt.isEmpty()) {
            return ResponseEntity.badRequest().body("User not found");
        }

        User user = userOpt.get();
        String currentPassword = request != null ? request.get("currentPassword") : null;

        if (!matchesPassword(currentPassword, user.getPassword())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Incorrect current password");
        }

        String newUsername = request.get("username");
        String newPassword = request.get("password");
        String newCafeName = request.get("cafeName");
        String newAdminPasscode = request.get("adminPasscode");
        String newOrderPasscode = request.get("orderPasscode");

        String passwordError = validateOptionalSecret(newPassword, "Password");
        if (passwordError != null) {
            return ResponseEntity.badRequest().body(passwordError);
        }

        String adminPasscodeError = validateOptionalSecret(newAdminPasscode, "Admin passcode");
        if (adminPasscodeError != null) {
            return ResponseEntity.badRequest().body(adminPasscodeError);
        }

        String orderPasscodeError = validateOptionalSecret(newOrderPasscode, "Order passcode");
        if (orderPasscodeError != null) {
            return ResponseEntity.badRequest().body(orderPasscodeError);
        }

        if (newUsername != null && !newUsername.trim().isEmpty() && !newUsername.equals(currentUsername)) {
            if (userRepository.findByUsername(newUsername).isPresent()) {
                return ResponseEntity.badRequest().body("Username already exists");
            }
            user.setUsername(newUsername);
        }

        if (newCafeName != null && !newCafeName.trim().isEmpty()) {
            user.setCafeName(newCafeName);
        }

        if (newPassword != null && !newPassword.isEmpty()) {
            user.setPassword(passwordEncoder.encode(newPassword));
        }

        if (newAdminPasscode != null && !newAdminPasscode.isEmpty()) {
            user.setAdminPasscode(passwordEncoder.encode(newAdminPasscode));
        }

        if (newOrderPasscode != null && !newOrderPasscode.isEmpty()) {
            user.setOrderPasscode(passwordEncoder.encode(newOrderPasscode));
        }

        userRepository.save(user);

        String token = jwtUtil.generatePanelToken(user.getId(), user.getUsername(), JwtUtil.SCOPE_ADMIN);
        return ResponseEntity.ok(new AuthResponse(
                token,
                user.getCafeName(),
                hasPasscode(user.getAdminPasscode()),
                hasPasscode(user.getOrderPasscode()),
                JwtUtil.SCOPE_ADMIN
        ));
    }

    @PostMapping("/account/delete")
    public ResponseEntity<?> deleteAccount(@RequestBody Map<String, String> request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || authentication.getName() == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }
        String currentUsername = authentication.getName();
        Optional<User> userOpt = userRepository.findByUsername(currentUsername);

        if (userOpt.isEmpty()) {
            return ResponseEntity.badRequest().body("User not found");
        }

        User user = userOpt.get();
        String password = request != null ? request.get("password") : null;

        if (!matchesPassword(password, user.getPassword())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Incorrect password");
        }

        userRepository.delete(user);
        // NOTE: Downstream menu_items (menu-service) and orders (order-service) keyed by owner_id
        // should be cleaned up/tombstoned asynchronously (e.g., via an outbox event or internal
        // cascade delete endpoint) as a follow-up. Because auth uses stateless RS256 JWTs,
        // already-issued KIOSK tokens (24h TTL) and panel tokens (30m TTL) remain valid against
        // downstream services until expiration unless a revocation/token-version check is added.
        return ResponseEntity.ok(Map.of("message", "Account deleted successfully"));
    }
}
