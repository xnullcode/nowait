package com.xnullcode.authservice.controller;

import com.xnullcode.authservice.dto.AuthResponse;
import com.xnullcode.authservice.dto.LoginRequest;
import com.xnullcode.authservice.dto.RegisterRequest;
import com.xnullcode.authservice.dto.UnlockRequest;
import com.xnullcode.authservice.entity.User;
import com.xnullcode.authservice.repository.UserRepository;
import com.xnullcode.authservice.security.JwtUtil;
import com.xnullcode.authservice.service.MenuServiceClient;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final int MAX_BCRYPT_BYTES = 72;

    private final JwtUtil jwtUtil;
    private final UserRepository userRepository;
    private final MenuServiceClient menuServiceClient;
    private final PasswordEncoder passwordEncoder;

    public AuthController(JwtUtil jwtUtil,
                          UserRepository userRepository,
                          MenuServiceClient menuServiceClient,
                          PasswordEncoder passwordEncoder) {
        this.jwtUtil = jwtUtil;
        this.userRepository = userRepository;
        this.menuServiceClient = menuServiceClient;
        this.passwordEncoder = passwordEncoder;
    }

    private boolean matchesSecret(String rawSecret, String encodedSecret) {
        if (rawSecret == null || rawSecret.isBlank() || encodedSecret == null || encodedSecret.isBlank()) {
            return false;
        }
        if (rawSecret.getBytes(StandardCharsets.UTF_8).length > MAX_BCRYPT_BYTES) {
            return false;
        }
        return passwordEncoder.matches(rawSecret, encodedSecret);
    }

    private boolean hasPasscode(String encodedPasscode) {
        return encodedPasscode != null && !encodedPasscode.isBlank();
    }

    private AuthResponse buildAuthResponse(User user, String token, String scope) {
        return new AuthResponse(
                token,
                user.getCafeName(),
                hasPasscode(user.getAdminPasscode()),
                hasPasscode(user.getOrderPasscode()),
                scope
        );
    }

    @PostMapping("/register")
    public ResponseEntity<?> register(@Valid @RequestBody RegisterRequest request) {
        if (request == null || request.getUsername() == null || request.getUsername().isBlank()
                || request.getPassword() == null || request.getPassword().isBlank()
                || request.getCafeName() == null || request.getCafeName().isBlank()) {
            return ResponseEntity.badRequest().body("Username, password, and cafe name are required");
        }

        if (request.getPassword().getBytes(StandardCharsets.UTF_8).length > MAX_BCRYPT_BYTES) {
            return ResponseEntity.badRequest().body("Password must not exceed 72 bytes");
        }

        String rawAdminPasscode = request.getAdminPasscode();
        String rawOrderPasscode = request.getOrderPasscode();

        if (rawAdminPasscode != null && !rawAdminPasscode.isBlank()
                && rawAdminPasscode.getBytes(StandardCharsets.UTF_8).length > MAX_BCRYPT_BYTES) {
            return ResponseEntity.badRequest().body("Admin passcode must not exceed 72 bytes");
        }

        if (rawOrderPasscode != null && !rawOrderPasscode.isBlank()
                && rawOrderPasscode.getBytes(StandardCharsets.UTF_8).length > MAX_BCRYPT_BYTES) {
            return ResponseEntity.badRequest().body("Order passcode must not exceed 72 bytes");
        }

        if (userRepository.findByUsername(request.getUsername()).isPresent()) {
            return ResponseEntity.badRequest().body("Username already exists");
        }

        User user = new User(request.getUsername(), passwordEncoder.encode(request.getPassword()), request.getCafeName());
        user.setAdminPasscode(rawAdminPasscode != null && !rawAdminPasscode.isBlank()
                ? passwordEncoder.encode(rawAdminPasscode)
                : null);
        user.setOrderPasscode(rawOrderPasscode != null && !rawOrderPasscode.isBlank()
                ? passwordEncoder.encode(rawOrderPasscode)
                : null);
        userRepository.save(user);

        // Base session is always least-privilege KIOSK scope
        String token = jwtUtil.generateToken(user.getId(), user.getUsername(), JwtUtil.SCOPE_KIOSK);

        // Asynchronously seed the default menu by calling menu-service
        new Thread(() -> menuServiceClient.seedDefaultMenu(token)).start();

        return ResponseEntity.ok(buildAuthResponse(user, token, JwtUtil.SCOPE_KIOSK));
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@Valid @RequestBody LoginRequest request) {
        if (request == null || request.getUsername() == null || request.getUsername().isBlank()
                || request.getPassword() == null || request.getPassword().isBlank()
                || request.getPassword().getBytes(StandardCharsets.UTF_8).length > MAX_BCRYPT_BYTES) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Invalid credentials");
        }

        Optional<User> optionalUser = userRepository.findByUsername(request.getUsername());

        if (optionalUser.isPresent()) {
            User user = optionalUser.get();
            if (matchesSecret(request.getPassword(), user.getPassword())) {
                // Login always issues a base KIOSK token; elevated panels require /api/auth/unlock
                String token = jwtUtil.generateToken(user.getId(), user.getUsername(), JwtUtil.SCOPE_KIOSK);
                return ResponseEntity.ok(buildAuthResponse(user, token, JwtUtil.SCOPE_KIOSK));
            }
        }

        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Invalid credentials");
    }

    @PostMapping("/unlock")
    public ResponseEntity<?> unlock(@RequestBody UnlockRequest request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || authentication.getName() == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }

        if (request == null || request.getPanel() == null || request.getPanel().isBlank()) {
            return ResponseEntity.badRequest().body("Invalid panel");
        }

        String panel = request.getPanel().trim().toUpperCase(Locale.ROOT);
        if (!JwtUtil.SCOPE_ADMIN.equals(panel) && !JwtUtil.SCOPE_ORDERS.equals(panel)) {
            return ResponseEntity.badRequest().body("Invalid panel");
        }

        Optional<User> userOpt = userRepository.findByUsername(authentication.getName());
        if (userOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("User not found");
        }

        User user = userOpt.get();
        String passcode = request.getPasscode();

        if (JwtUtil.SCOPE_ADMIN.equals(panel)) {
            // If no adminPasscode is configured yet, verify against the owner's account password
            // so the owner is never locked out of Admin Settings while kiosk login stays KIOSK-scoped.
            String targetHash = hasPasscode(user.getAdminPasscode()) ? user.getAdminPasscode() : user.getPassword();
            if (!matchesSecret(passcode, targetHash)) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Invalid passcode");
            }
        } else {
            if (!hasPasscode(user.getOrderPasscode())) {
                return ResponseEntity.badRequest().body("Order passcode is not configured. Set it in Admin Settings.");
            }
            if (!matchesSecret(passcode, user.getOrderPasscode())) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Invalid passcode");
            }
        }

        String panelToken = jwtUtil.generatePanelToken(user.getId(), user.getUsername(), panel);
        return ResponseEntity.ok(buildAuthResponse(user, panelToken, panel));
    }
}
