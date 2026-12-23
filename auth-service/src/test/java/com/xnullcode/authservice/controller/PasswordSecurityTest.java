package com.xnullcode.authservice.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xnullcode.authservice.dto.LoginRequest;
import com.xnullcode.authservice.dto.RegisterRequest;
import com.xnullcode.authservice.entity.User;
import com.xnullcode.authservice.repository.UserRepository;
import com.xnullcode.authservice.security.JwtFilter;
import com.xnullcode.authservice.security.JwtUtil;
import com.xnullcode.authservice.security.SecurityConfig;
import com.xnullcode.authservice.service.MenuServiceClient;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.lang.reflect.Proxy;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PasswordSecurityTest {

    private static final Pattern BCRYPT_PATTERN = Pattern.compile("^\\$2[aby]\\$\\d{2}\\$.{53}$");
    private static final long BASE_TTL_MS = 86_400_000L;
    private static final long PANEL_TTL_MS = 1_800_000L;

    private static KeyPair keyPair;
    private static JwtUtil jwtUtil;
    private static Map<Long, User> userStore;
    private static AtomicLong idSequence;
    private static AtomicInteger saveCount;
    private static AtomicInteger deleteCount;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private AnnotationConfigWebApplicationContext context;
    private MockMvc mockMvc;
    private PasswordEncoder passwordEncoder;
    private UserRepository userRepository;
    private AuthController authController;
    private UserController userController;

    @Configuration
    @EnableWebMvc
    static class TestConfig {
        @Bean
        JwtUtil jwtUtil() {
            return jwtUtil;
        }

        @Bean
        JwtFilter jwtFilter(JwtUtil util) {
            return new JwtFilter(util);
        }

        @Bean
        UserRepository userRepository() {
            return (UserRepository) Proxy.newProxyInstance(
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
        }

        @Bean
        MenuServiceClient menuServiceClient() {
            return new MenuServiceClient(null, "http://localhost:0") {
                @Override
                public void seedDefaultMenu(String token) {
                    // No-op in tests
                }
            };
        }

        @Bean
        AuthController authController(JwtUtil util,
                                      UserRepository repo,
                                      MenuServiceClient client,
                                      PasswordEncoder encoder) {
            return new AuthController(util, repo, client, encoder);
        }

        @Bean
        UserController userController(UserRepository repo,
                                      JwtUtil util,
                                      PasswordEncoder encoder) {
            return new UserController(repo, util, encoder);
        }
    }

    @BeforeAll
    static void initKeys() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keyPair = generator.generateKeyPair();
        jwtUtil = new JwtUtil(keyPair.getPrivate(), keyPair.getPublic(), BASE_TTL_MS, PANEL_TTL_MS);
    }

    @BeforeEach
    void setUp() {
        userStore = new HashMap<>();
        idSequence = new AtomicLong(1);
        saveCount = new AtomicInteger();
        deleteCount = new AtomicInteger();

        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(SecurityConfig.class, TestConfig.class);
        context.refresh();

        passwordEncoder = context.getBean(PasswordEncoder.class);
        userRepository = context.getBean(UserRepository.class);
        authController = context.getBean(AuthController.class);
        userController = context.getBean(UserController.class);
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(springSecurity())
                .build();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        if (context != null) {
            context.close();
        }
    }

    private String bearer(String token) {
        return "Bearer " + token;
    }

    private MvcResult registerViaMvc(String username, String password, String cafeName, String adminPin, String orderPin)
            throws Exception {
        Map<String, String> payload = new HashMap<>();
        payload.put("username", username);
        payload.put("password", password);
        payload.put("cafeName", cafeName);
        if (adminPin != null) payload.put("adminPasscode", adminPin);
        if (orderPin != null) payload.put("orderPasscode", orderPin);

        return mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope").value("KIOSK"))
                .andExpect(jsonPath("$.adminPasscode").doesNotExist())
                .andExpect(jsonPath("$.orderPasscode").doesNotExist())
                .andReturn();
    }

    private String extractToken(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("token").asText();
    }

    private String createUnscopedToken(Long userId, String username) {
        long now = System.currentTimeMillis();
        return Jwts.builder()
                .subject(username)
                .claim("userId", userId)
                .issuedAt(new Date(now))
                .expiration(new Date(now + 60_000L))
                .signWith(keyPair.getPrivate(), Jwts.SIG.RS256)
                .compact();
    }

    @Test
    void securityConfigExposesBCryptPasswordEncoder() {
        assertThat(passwordEncoder).isInstanceOf(BCryptPasswordEncoder.class);
    }

    @Test
    void registerStoresBCryptHashesAndNeverReturnsRawPasscodes() throws Exception {
        String rawPassword = "correct-horse-battery-staple";
        MvcResult result = registerViaMvc("cafe_owner", rawPassword, "Bean There", "admin-9876", "orders-4321");

        String responseBody = result.getResponse().getContentAsString();
        assertThat(responseBody).doesNotContain("admin-9876").doesNotContain("orders-4321");
        assertThat(responseBody).contains("\"hasAdminPasscode\":true");
        assertThat(responseBody).contains("\"hasOrderPasscode\":true");
        assertThat(responseBody).contains("\"scope\":\"KIOSK\"");

        Optional<User> savedOpt = userRepository.findByUsername("cafe_owner");
        assertThat(savedOpt).isPresent();
        User saved = savedOpt.get();
        assertThat(saved.getPassword()).isNotEqualTo(rawPassword).matches(BCRYPT_PATTERN);
        assertThat(saved.getAdminPasscode()).isNotEqualTo("admin-9876").matches(BCRYPT_PATTERN);
        assertThat(saved.getOrderPasscode()).isNotEqualTo("orders-4321").matches(BCRYPT_PATTERN);
        assertThat(passwordEncoder.matches(rawPassword, saved.getPassword())).isTrue();
        assertThat(passwordEncoder.matches("admin-9876", saved.getAdminPasscode())).isTrue();
        assertThat(passwordEncoder.matches("orders-4321", saved.getOrderPasscode())).isTrue();

        String token = extractToken(result);
        Claims claims = jwtUtil.extractAllClaims(token);
        assertThat(claims.getSubject()).isEqualTo("cafe_owner");
        assertThat(claims.get("userId", Long.class)).isEqualTo(saved.getId());
        assertThat(claims.get("scope", String.class)).isEqualTo("KIOSK");
    }

    @Test
    void registerRejectsBlankNullAndOverlongPasswordsAndPasscodes() throws Exception {
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "blank_user",
                                "password", "   ",
                                "cafeName", "Test Cafe"
                        ))))
                .andExpect(status().isBadRequest());

        RegisterRequest nullPasswordRequest = new RegisterRequest();
        nullPasswordRequest.setUsername("null_user");
        nullPasswordRequest.setPassword(null);
        nullPasswordRequest.setCafeName("Test Cafe");
        ResponseEntity<?> nullPasswordResponse = authController.register(nullPasswordRequest);
        assertThat(nullPasswordResponse.getStatusCode().value()).isEqualTo(400);
        assertThat(authController.register(null).getStatusCode().value()).isEqualTo(400);

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "long_user",
                                "password", "a".repeat(73),
                                "cafeName", "Test Cafe"
                        ))))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "utf8_user",
                                "password", "€".repeat(25),
                                "cafeName", "Test Cafe"
                        ))))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "long_admin_pin",
                                "password", "validpass",
                                "cafeName", "Test Cafe",
                                "adminPasscode", "p".repeat(73)
                        ))))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "long_order_pin",
                                "password", "validpass",
                                "cafeName", "Test Cafe",
                                "orderPasscode", "q".repeat(73)
                        ))))
                .andExpect(status().isBadRequest());

        assertThat(saveCount.get()).isZero();
    }

    @Test
    void loginIssuesKioskTokenAndRejectsInvalidOrPlaintextCredentials() throws Exception {
        registerViaMvc("alice", "s3cr3t!", "Alice Cafe", "1111", "2222");

        MvcResult loginResult = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "alice",
                                "password", "s3cr3t!"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope").value("KIOSK"))
                .andExpect(jsonPath("$.hasAdminPasscode").value(true))
                .andExpect(jsonPath("$.hasOrderPasscode").value(true))
                .andExpect(jsonPath("$.adminPasscode").doesNotExist())
                .andExpect(jsonPath("$.orderPasscode").doesNotExist())
                .andReturn();

        assertThat(loginResult.getResponse().getContentAsString())
                .doesNotContain("1111")
                .doesNotContain("2222");
        assertThat(jwtUtil.extractScope(extractToken(loginResult))).isEqualTo("KIOSK");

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

        assertThat(authController.login(null).getStatusCode().value()).isEqualTo(401);
        LoginRequest nullPasswordLogin = new LoginRequest();
        nullPasswordLogin.setUsername("alice");
        assertThat(authController.login(nullPasswordLogin).getStatusCode().value()).isEqualTo(401);
        LoginRequest overlongLogin = new LoginRequest();
        overlongLogin.setUsername("alice");
        overlongLogin.setPassword("a".repeat(73));
        assertThat(authController.login(overlongLogin).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void unlockVerifiesPasscodesAndIssuesShortLivedScopedJwt() throws Exception {
        MvcResult reg = registerViaMvc("charlie", "owner-pass", "Charlie Cafe", "adm-5555", "ord-6666");
        String kioskToken = extractToken(reg);

        mockMvc.perform(post("/api/auth/unlock")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "panel", "ADMIN",
                                "passcode", "adm-5555"
                        ))))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/auth/unlock")
                        .header("Authorization", bearer(kioskToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "panel", "SUPERADMIN",
                                "passcode", "adm-5555"
                        ))))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/auth/unlock")
                        .header("Authorization", bearer(kioskToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "panel", "ADMIN",
                                "passcode", "wrong-pin"
                        ))))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string("Invalid passcode"));

        mockMvc.perform(post("/api/auth/unlock")
                        .header("Authorization", bearer(kioskToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "panel", "ORDERS",
                                "passcode", "adm-5555"
                        ))))
                .andExpect(status().isUnauthorized());

        MvcResult ordersUnlock = mockMvc.perform(post("/api/auth/unlock")
                        .header("Authorization", bearer(kioskToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "panel", "ORDERS",
                                "passcode", "ord-6666"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope").value("ORDERS"))
                .andExpect(jsonPath("$.adminPasscode").doesNotExist())
                .andExpect(jsonPath("$.orderPasscode").doesNotExist())
                .andReturn();

        String ordersToken = extractToken(ordersUnlock);
        Claims ordersClaims = jwtUtil.extractAllClaims(ordersToken);
        assertThat(ordersClaims.get("scope", String.class)).isEqualTo("ORDERS");
        long ordersTtl = ordersClaims.getExpiration().getTime() - ordersClaims.getIssuedAt().getTime();
        assertThat(ordersTtl).isEqualTo(PANEL_TTL_MS);

        MvcResult adminUnlock = mockMvc.perform(post("/api/auth/unlock")
                        .header("Authorization", bearer(kioskToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "panel", "ADMIN",
                                "passcode", "adm-5555"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope").value("ADMIN"))
                .andExpect(jsonPath("$.adminPasscode").doesNotExist())
                .andExpect(jsonPath("$.orderPasscode").doesNotExist())
                .andReturn();

        String adminToken = extractToken(adminUnlock);
        Claims adminClaims = jwtUtil.extractAllClaims(adminToken);
        assertThat(adminClaims.get("scope", String.class)).isEqualTo("ADMIN");
        long adminTtl = adminClaims.getExpiration().getTime() - adminClaims.getIssuedAt().getTime();
        assertThat(adminTtl).isEqualTo(PANEL_TTL_MS);
    }

    @Test
    void unlockHandlesUnsetPasscodesExplicitly() throws Exception {
        MvcResult reg = registerViaMvc("nopins", "owner-pw-123", "NoPin Cafe", "   ", "");
        String kioskToken = extractToken(reg);

        String regBody = reg.getResponse().getContentAsString();
        assertThat(regBody).contains("\"hasAdminPasscode\":false");
        assertThat(regBody).contains("\"hasOrderPasscode\":false");

        User saved = userRepository.findByUsername("nopins").orElseThrow();
        assertThat(saved.getAdminPasscode()).isNull();
        assertThat(saved.getOrderPasscode()).isNull();

        mockMvc.perform(post("/api/auth/unlock")
                        .header("Authorization", bearer(kioskToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "panel", "ORDERS",
                                "passcode", "anything"
                        ))))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/auth/unlock")
                        .header("Authorization", bearer(kioskToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "panel", "ADMIN",
                                "passcode", "wrong-owner-pw"
                        ))))
                .andExpect(status().isUnauthorized());

        MvcResult adminUnlock = mockMvc.perform(post("/api/auth/unlock")
                        .header("Authorization", bearer(kioskToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "panel", "ADMIN",
                                "passcode", "owner-pw-123"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope").value("ADMIN"))
                .andReturn();

        assertThat(jwtUtil.extractScope(extractToken(adminUnlock))).isEqualTo("ADMIN");
    }

    @Test
    void userEndpointsRequireAdminScopeAndHashUpdatedSecrets() throws Exception {
        MvcResult reg = registerViaMvc("bob", "old-password", "Bob Cafe", "old-admin", "old-order");
        String kioskToken = extractToken(reg);
        User user = userRepository.findByUsername("bob").orElseThrow();

        String ordersToken = jwtUtil.generatePanelToken(user.getId(), "bob", JwtUtil.SCOPE_ORDERS);
        String adminToken = jwtUtil.generatePanelToken(user.getId(), "bob", JwtUtil.SCOPE_ADMIN);
        String unscopedToken = createUnscopedToken(user.getId(), "bob");

        // KIOSK, ORDERS, and unscoped tokens must get 403 on settings and delete
        for (String forbiddenToken : new String[]{kioskToken, ordersToken, unscopedToken}) {
            mockMvc.perform(put("/api/user/settings")
                            .header("Authorization", bearer(forbiddenToken))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "currentPassword", "old-password",
                                    "cafeName", "Hacked"
                            ))))
                    .andExpect(status().isForbidden());

            mockMvc.perform(post("/api/user/account/delete")
                            .header("Authorization", bearer(forbiddenToken))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "password", "old-password"
                            ))))
                    .andExpect(status().isForbidden());
        }

        // Wrong currentPassword rejected
        String originalHash = user.getPassword();
        mockMvc.perform(put("/api/user/settings")
                        .header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "currentPassword", "wrong-current",
                                "password", "new-password"
                        ))))
                .andExpect(status().isUnauthorized());
        assertThat(user.getPassword()).isEqualTo(originalHash);

        // Blank whitespace new secret rejected before mutating user
        mockMvc.perform(put("/api/user/settings")
                        .header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "currentPassword", "old-password",
                                "adminPasscode", "   ",
                                "cafeName", "Should Not Change"
                        ))))
                .andExpect(status().isBadRequest());
        assertThat(user.getCafeName()).isEqualTo("Bob Cafe");

        // Update password and both passcodes
        MvcResult updateResult = mockMvc.perform(put("/api/user/settings")
                        .header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "currentPassword", "old-password",
                                "password", "new-password-456",
                                "adminPasscode", "new-admin-789",
                                "orderPasscode", "new-order-101"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope").value("ADMIN"))
                .andExpect(jsonPath("$.hasAdminPasscode").value(true))
                .andExpect(jsonPath("$.hasOrderPasscode").value(true))
                .andExpect(jsonPath("$.adminPasscode").doesNotExist())
                .andExpect(jsonPath("$.orderPasscode").doesNotExist())
                .andReturn();

        assertThat(updateResult.getResponse().getContentAsString())
                .doesNotContain("new-admin-789")
                .doesNotContain("new-order-101");

        assertThat(user.getPassword()).isNotEqualTo("new-password-456").matches(BCRYPT_PATTERN);
        assertThat(user.getAdminPasscode()).isNotEqualTo("new-admin-789").matches(BCRYPT_PATTERN);
        assertThat(user.getOrderPasscode()).isNotEqualTo("new-order-101").matches(BCRYPT_PATTERN);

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

        // Old adminPasscode fails unlock; new adminPasscode succeeds
        mockMvc.perform(post("/api/auth/unlock")
                        .header("Authorization", bearer(kioskToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "panel", "ADMIN",
                                "passcode", "old-admin"
                        ))))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/auth/unlock")
                        .header("Authorization", bearer(kioskToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "panel", "ADMIN",
                                "passcode", "new-admin-789"
                        ))))
                .andExpect(status().isOk());

        // Delete rejects wrong password, deletes on matching password
        mockMvc.perform(post("/api/user/account/delete")
                        .header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("password", "wrong-pass"))))
                .andExpect(status().isUnauthorized());
        assertThat(deleteCount.get()).isZero();

        mockMvc.perform(post("/api/user/account/delete")
                        .header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("password", "new-password-456"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Account deleted successfully"));
        assertThat(userRepository.findByUsername("bob")).isEmpty();
    }

    @Test
    void userSensitiveFieldsAreExcludedFromJsonSerialization() throws Exception {
        String pwHash = passwordEncoder.encode("hidden-secret");
        String adminHash = passwordEncoder.encode("hidden-admin");
        String orderHash = passwordEncoder.encode("hidden-order");
        User user = new User("diana", pwHash, "Diana Cafe");
        user.setId(42L);
        user.setAdminPasscode(adminHash);
        user.setOrderPasscode(orderHash);

        String json = objectMapper.writeValueAsString(user);

        assertThat(json)
                .doesNotContain("password")
                .doesNotContain("adminPasscode")
                .doesNotContain("orderPasscode")
                .doesNotContain(pwHash)
                .doesNotContain(adminHash)
                .doesNotContain(orderHash)
                .contains("\"username\":\"diana\"")
                .contains("\"cafeName\":\"Diana Cafe\"");
    }

    @Test
    void userControllerHandlesMissingAuthenticationSafely() {
        SecurityContextHolder.clearContext();

        assertThat(userController.updateSettings(Map.of("currentPassword", "pw")).getStatusCode().value())
                .isEqualTo(401);
        assertThat(userController.deleteAccount(Map.of("password", "pw")).getStatusCode().value())
                .isEqualTo(401);
    }

    @Test
    void jwtUtilFailsFastWhenKeysAreMissing() {
        JwtUtil missingKeys = new JwtUtil();
        assertThatThrownBy(missingKeys::init)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_PRIVATE_KEY");
    }
}
