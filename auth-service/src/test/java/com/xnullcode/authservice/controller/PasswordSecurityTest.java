package com.xnullcode.authservice.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xnullcode.authservice.dto.LoginRequest;
import com.xnullcode.authservice.dto.RegisterRequest;
import com.xnullcode.authservice.entity.User;
import com.xnullcode.authservice.repository.UserRepository;
import com.xnullcode.authservice.security.JwtUtil;
import com.xnullcode.authservice.security.SecurityConfig;
import com.xnullcode.authservice.service.MenuServiceClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PasswordSecurityTest {

    private static final Pattern BCRYPT_PATTERN = Pattern.compile("^\\$2[aby]\\$\\d{2}\\$.{53}$");

    private final ObjectMapper objectMapper = new ObjectMapper();
    private PasswordEncoder passwordEncoder;
    private UserRepository userRepository;
    private AuthController authController;
    private UserController userController;
    private MockMvc mockMvc;
    private Map<Long, User> userStore;
    private AtomicLong idSequence;
    private AtomicInteger saveCount;
    private AtomicInteger deleteCount;

    @BeforeEach
    void setUp() {
        passwordEncoder = new SecurityConfig().passwordEncoder();
        userStore = new HashMap<>();
        idSequence = new AtomicLong(1);
        saveCount = new AtomicInteger();
        deleteCount = new AtomicInteger();

        userRepository = (UserRepository) Proxy.newProxyInstance(
                UserRepository.class.getClassLoader(),
                new Class<?>[]{UserRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "findByUsername" -> {
                        String username = (String) args[0];
                        yield userStore.values().stream()
                                .filter(u -> username.equals(u.getUsername()))
                                .findFirst();
                    }
                    case "save" -> {
                        User user = (User) args[0];
                        if (user.getId() == null) {
                            user.setId(idSequence.getAndIncrement());
                        }
                        userStore.put(user.getId(), user);
                        saveCount.incrementAndGet();
                        yield user;
                    }
                    case "delete" -> {
                        User user = (User) args[0];
                        userStore.remove(user.getId());
                        deleteCount.incrementAndGet();
                        yield null;
                    }
                    case "toString" -> "InMemoryUserRepository";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException("Unexpected call: " + method.getName());
                }
        );

        JwtUtil jwtUtil = new JwtUtil() {
            @Override
            public String generateToken(Long userId, String username) {
                return "test-jwt-token";
            }
        };

        MenuServiceClient menuServiceClient = new MenuServiceClient(null, "http://localhost:0") {
            @Override
            public void seedDefaultMenu(String token) {
                // No-op in tests
            }
        };

        authController = new AuthController(jwtUtil, userRepository, menuServiceClient, passwordEncoder);
        userController = new UserController(userRepository, jwtUtil, passwordEncoder);
        mockMvc = MockMvcBuilders.standaloneSetup(authController, userController).build();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private void authenticateAs(String username) {
        UsernamePasswordAuthenticationToken auth =
                new UsernamePasswordAuthenticationToken(username, null, Collections.emptyList());
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    private User registerViaMvc(String username, String password, String cafeName) throws Exception {
        Map<String, String> payload = Map.of(
                "username", username,
                "password", password,
                "cafeName", cafeName,
                "adminPasscode", "1234",
                "orderPasscode", "5678"
        );
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").value("test-jwt-token"))
                .andExpect(jsonPath("$.cafeName").value(cafeName))
                .andExpect(jsonPath("$.adminPasscode").value("1234"))
                .andExpect(jsonPath("$.orderPasscode").value("5678"));

        Optional<User> saved = userRepository.findByUsername(username);
        assertThat(saved).isPresent();
        return saved.get();
    }

    @Test
    void securityConfigExposesBCryptPasswordEncoder() {
        assertThat(passwordEncoder).isInstanceOf(BCryptPasswordEncoder.class);
    }

    @Test
    void registerStoresBCryptHashNotRawPassword() throws Exception {
        String rawPassword = "correct-horse-battery-staple";
        User saved = registerViaMvc("cafe_owner", rawPassword, "Bean There");

        assertThat(saved.getPassword()).isNotEqualTo(rawPassword);
        assertThat(saved.getPassword()).matches(BCRYPT_PATTERN);
        assertThat(passwordEncoder.matches(rawPassword, saved.getPassword())).isTrue();
    }

    @Test
    void registerRejectsBlankNullAndOverlongPasswords() throws Exception {
        Map<String, String> blankPayload = Map.of(
                "username", "blank_user",
                "password", "   ",
                "cafeName", "Test Cafe"
        );
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(blankPayload)))
                .andExpect(status().isBadRequest());

        RegisterRequest nullPasswordRequest = new RegisterRequest();
        nullPasswordRequest.setUsername("null_user");
        nullPasswordRequest.setPassword(null);
        nullPasswordRequest.setCafeName("Test Cafe");
        ResponseEntity<?> nullPasswordResponse = authController.register(nullPasswordRequest);
        assertThat(nullPasswordResponse.getStatusCode().value()).isEqualTo(400);

        ResponseEntity<?> nullRequestResponse = authController.register(null);
        assertThat(nullRequestResponse.getStatusCode().value()).isEqualTo(400);

        Map<String, String> overlongAsciiPayload = Map.of(
                "username", "long_user",
                "password", "a".repeat(73),
                "cafeName", "Test Cafe"
        );
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(overlongAsciiPayload)))
                .andExpect(status().isBadRequest());

        // 25 3-byte UTF-8 chars = 75 bytes (> 72 byte BCrypt limit) despite length() == 25
        Map<String, String> overlongUtf8Payload = Map.of(
                "username", "utf8_user",
                "password", "€".repeat(25),
                "cafeName", "Test Cafe"
        );
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(overlongUtf8Payload)))
                .andExpect(status().isBadRequest());

        assertThat(saveCount.get()).isZero();
    }

    @Test
    void loginSucceedsWithCorrectPasswordAndReturns401ForInvalidCredentials() throws Exception {
        registerViaMvc("alice", "s3cr3t!", "Alice Cafe");

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "alice",
                                "password", "s3cr3t!"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").value("test-jwt-token"))
                .andExpect(jsonPath("$.adminPasscode").value("1234"))
                .andExpect(jsonPath("$.orderPasscode").value("5678"));

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "alice",
                                "password", "wrong-password"
                        ))))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string("Invalid credentials"));

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "nonexistent",
                                "password", "s3cr3t!"
                        ))))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string("Invalid credentials"));

        // Plaintext legacy rows must be rejected (no plaintext fallback)
        User legacyUser = new User("legacy", "plaintext-pass", "Legacy Cafe");
        userRepository.save(legacyUser);
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "legacy",
                                "password", "plaintext-pass"
                        ))))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string("Invalid credentials"));

        // Direct null / blank / overlong calls must return 401 safely
        assertThat(authController.login(null).getStatusCode().value()).isEqualTo(401);

        LoginRequest nullPasswordLogin = new LoginRequest();
        nullPasswordLogin.setUsername("alice");
        nullPasswordLogin.setPassword(null);
        assertThat(authController.login(nullPasswordLogin).getStatusCode().value()).isEqualTo(401);

        LoginRequest overlongLogin = new LoginRequest();
        overlongLogin.setUsername("alice");
        overlongLogin.setPassword("a".repeat(73));
        assertThat(authController.login(overlongLogin).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void updateSettingsRejectsWrongCurrentPasswordHashesNewPasswordAndUpdatesLogin() throws Exception {
        User user = registerViaMvc("bob", "old-password", "Bob Cafe");
        String originalHash = user.getPassword();
        authenticateAs("bob");

        // Wrong current password
        mockMvc.perform(put("/api/user/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "currentPassword", "wrong-current",
                                "password", "new-password"
                        ))))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string("Incorrect current password"));
        assertThat(user.getPassword()).isEqualTo(originalHash);

        // Missing/null current password
        mockMvc.perform(put("/api/user/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("password", "new-password"))))
                .andExpect(status().isUnauthorized());
        assertThat(userController.updateSettings(null).getStatusCode().value()).isEqualTo(401);
        assertThat(user.getPassword()).isEqualTo(originalHash);

        // Blank whitespace new password rejected without modifying user
        mockMvc.perform(put("/api/user/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "currentPassword", "old-password",
                                "password", "   ",
                                "cafeName", "Should Not Change"
                        ))))
                .andExpect(status().isBadRequest());
        assertThat(user.getPassword()).isEqualTo(originalHash);
        assertThat(user.getCafeName()).isEqualTo("Bob Cafe");

        // Overlong new password rejected without modifying user
        mockMvc.perform(put("/api/user/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "currentPassword", "old-password",
                                "password", "x".repeat(73)
                        ))))
                .andExpect(status().isBadRequest());
        assertThat(user.getPassword()).isEqualTo(originalHash);

        // Empty string password keeps existing password hash (matches frontend behavior)
        mockMvc.perform(put("/api/user/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "currentPassword", "old-password",
                                "password", "",
                                "cafeName", "Bob Espresso"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cafeName").value("Bob Espresso"));
        assertThat(user.getPassword()).isEqualTo(originalHash);
        assertThat(user.getCafeName()).isEqualTo("Bob Espresso");

        // Valid password change hashes new password
        mockMvc.perform(put("/api/user/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "currentPassword", "old-password",
                                "password", "new-password-456"
                        ))))
                .andExpect(status().isOk());

        assertThat(user.getPassword()).isNotEqualTo("new-password-456");
        assertThat(user.getPassword()).isNotEqualTo(originalHash);
        assertThat(user.getPassword()).matches(BCRYPT_PATTERN);

        // Old password fails; new password succeeds
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "bob",
                                "password", "old-password"
                        ))))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "bob",
                                "password", "new-password-456"
                        ))))
                .andExpect(status().isOk());
    }

    @Test
    void deleteAccountRejectsWrongPasswordAndDeletesOnMatchingPassword() throws Exception {
        registerViaMvc("charlie", "delete-me-pass", "Charlie Cafe");
        authenticateAs("charlie");

        mockMvc.perform(post("/api/user/account/delete")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("password", "wrong-pass"))))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string("Incorrect password"));

        mockMvc.perform(post("/api/user/account/delete")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized());

        assertThat(userController.deleteAccount(null).getStatusCode().value()).isEqualTo(401);
        assertThat(deleteCount.get()).isZero();
        assertThat(userRepository.findByUsername("charlie")).isPresent();

        mockMvc.perform(post("/api/user/account/delete")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("password", "delete-me-pass"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Account deleted successfully"));

        assertThat(userRepository.findByUsername("charlie")).isEmpty();

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "charlie",
                                "password", "delete-me-pass"
                        ))))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void userPasswordIsExcludedFromJsonSerialization() throws Exception {
        String hash = passwordEncoder.encode("hidden-secret");
        User user = new User("diana", hash, "Diana Cafe");
        user.setId(42L);

        String json = objectMapper.writeValueAsString(user);

        assertThat(json).doesNotContain("password");
        assertThat(json).doesNotContain(hash);
        assertThat(json).contains("\"username\":\"diana\"");
        assertThat(json).contains("\"cafeName\":\"Diana Cafe\"");
    }

    @Test
    void userControllerHandlesMissingAuthenticationSafely() {
        SecurityContextHolder.clearContext();

        assertThat(userController.updateSettings(Map.of("currentPassword", "pw")).getStatusCode().value())
                .isEqualTo(401);
        assertThat(userController.deleteAccount(Map.of("password", "pw")).getStatusCode().value())
                .isEqualTo(401);
    }
}
