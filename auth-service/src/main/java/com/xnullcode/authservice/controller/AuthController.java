package com.xnullcode.authservice.controller;

import com.xnullcode.authservice.dto.AuthResponse;
import com.xnullcode.authservice.dto.LoginRequest;
import com.xnullcode.authservice.dto.RegisterRequest;
import com.xnullcode.authservice.entity.User;
import com.xnullcode.authservice.repository.UserRepository;
import com.xnullcode.authservice.security.JwtUtil;
import com.xnullcode.authservice.service.MenuServiceClient;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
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

        if (userRepository.findByUsername(request.getUsername()).isPresent()) {
            return ResponseEntity.badRequest().body("Username already exists");
        }

        User user = new User(request.getUsername(), passwordEncoder.encode(request.getPassword()), request.getCafeName());
        user.setAdminPasscode(request.getAdminPasscode() != null ? request.getAdminPasscode() : "");
        user.setOrderPasscode(request.getOrderPasscode() != null ? request.getOrderPasscode() : "");
        userRepository.save(user);

        String token = jwtUtil.generateToken(user.getId(), user.getUsername());
        
        // Asynchronously seed the default menu by calling menu-service
        new Thread(() -> menuServiceClient.seedDefaultMenu(token)).start();

        return ResponseEntity.ok(new AuthResponse(token, user.getCafeName(), user.getAdminPasscode(), user.getOrderPasscode()));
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
            String storedPassword = user.getPassword();
            if (storedPassword != null && !storedPassword.isBlank()
                    && passwordEncoder.matches(request.getPassword(), storedPassword)) {
                String token = jwtUtil.generateToken(user.getId(), user.getUsername());
                return ResponseEntity.ok(new AuthResponse(token, user.getCafeName(), user.getAdminPasscode(), user.getOrderPasscode()));
            }
        }

        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Invalid credentials");
    }
}
