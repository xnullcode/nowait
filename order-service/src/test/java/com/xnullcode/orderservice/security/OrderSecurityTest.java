package com.xnullcode.orderservice.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xnullcode.orderservice.controller.OrderController;
import com.xnullcode.orderservice.entity.Order;
import com.xnullcode.orderservice.repository.OrderRepository;
import com.xnullcode.orderservice.service.MenuServiceClient;
import com.xnullcode.orderservice.service.OrderPersistenceService;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OrderSecurityTest {

    private static KeyPair keyPair;
    private static JwtUtil jwtUtil;
    private static Map<Long, Order> orderStore;
    private static AtomicLong idSequence;
    private static Map<Long, AtomicLong> ownerCounters;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private AnnotationConfigWebApplicationContext context;
    private MockMvc mockMvc;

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
        OrderRepository orderRepository() {
            return (OrderRepository) Proxy.newProxyInstance(
                    OrderRepository.class.getClassLoader(),
                    new Class<?>[]{OrderRepository.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "findById" -> Optional.ofNullable(orderStore.get((Long) args[0]));
                        case "findByIdempotencyKey" -> {
                            String key = (String) args[0];
                            yield orderStore.values().stream()
                                    .filter(o -> key.equals(o.getIdempotencyKey()))
                                    .findFirst();
                        }
                        case "findByRazorpayPaymentId" -> {
                            String payId = (String) args[0];
                            yield orderStore.values().stream()
                                    .filter(o -> payId.equals(o.getRazorpayPaymentId()))
                                    .findFirst();
                        }
                        case "findAllByOwnerIdOrderByTimestampDesc" -> {
                            Long ownerId = (Long) args[0];
                            yield orderStore.values().stream()
                                    .filter(order -> ownerId.equals(order.getOwnerId()))
                                    .toList();
                        }
                        case "nextOrderNumber" -> {
                            Long ownerId = (Long) args[0];
                            yield ownerCounters.computeIfAbsent(ownerId, k -> new AtomicLong(1)).incrementAndGet();
                        }
                        case "save", "saveAndFlush" -> {
                            Order order = (Order) args[0];
                            if (order.getId() == null) {
                                order.setId(idSequence.getAndIncrement());
                            }
                            orderStore.put(order.getId(), order);
                            yield order;
                        }
                        case "toString" -> "InMemoryOrderRepository";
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
                public MenuItemInfo getMenuItemAndDeductStock(Long menuItemId, Integer quantityToDeduct, String token) {
                    MenuItemInfo info = new MenuItemInfo();
                    info.id = menuItemId;
                    info.name = "Espresso";
                    info.price = BigDecimal.valueOf(120);
                    info.stock = 10;
                    info.ownerId = 10L;
                    return info;
                }

                @Override
                public void restoreStock(Long menuItemId, Integer quantityToRestore, String token) {}
            };
        }

        @Bean
        OrderPersistenceService orderPersistenceService(OrderRepository repo) {
            return new OrderPersistenceService(repo);
        }

        @Bean
        OrderController orderController(OrderRepository repo, MenuServiceClient client, OrderPersistenceService persistence) {
            return new OrderController(repo, client, persistence, "test-internal-secret");
        }
    }

    @BeforeAll
    static void initKeys() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keyPair = generator.generateKeyPair();
        jwtUtil = new JwtUtil(keyPair.getPublic());
    }

    @BeforeEach
    void setUp() {
        orderStore = new HashMap<>();
        idSequence = new AtomicLong(1);
        ownerCounters = new HashMap<>();

        Order existing = new Order();
        existing.setId(1L);
        existing.setOwnerId(10L);
        existing.setOrderNumber(1L);
        existing.setCustomerName("Alice");
        existing.setPaymentMode("CASH");
        existing.setPaymentVerified(false);
        existing.setStatus("PENDING");
        existing.setTotalPrice(BigDecimal.valueOf(120));
        orderStore.put(1L, existing);
        idSequence.set(2);

        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(SecurityConfig.class, TestConfig.class);
        context.refresh();

        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(springSecurity())
                .build();
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    private String issueToken(Long userId, String username, String scope, long ttlMs) {
        long now = System.currentTimeMillis();
        var builder = Jwts.builder()
                .subject(username)
                .claim("userId", userId)
                .issuedAt(new Date(now))
                .expiration(new Date(now + ttlMs));
        if (scope != null) {
            builder.claim("scope", scope);
        }
        return "Bearer " + builder.signWith(keyPair.getPrivate(), Jwts.SIG.RS256).compact();
    }

    private String orderPayload() throws Exception {
        return objectMapper.writeValueAsString(Map.of(
                "customerName", "Bob",
                "paymentMode", "CASH",
                "items", List.of(Map.of("menuItemId", 5, "quantity", 2))
        ));
    }

    @Test
    void kioskTokenCanPlaceOrdersAndCheckoutButGets403OnStaffEndpoints() throws Exception {
        String kioskToken = issueToken(10L, "owner", "KIOSK", 60_000L);

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", kioskToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderNumber").value(2));

        mockMvc.perform(post("/api/checkout")
                        .header("Authorization", kioskToken)
                        .header("Idempotency-Key", "chk-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderNumber").value(3));

        mockMvc.perform(get("/api/orders").header("Authorization", kioskToken))
                .andExpect(status().isForbidden());

        mockMvc.perform(patch("/api/orders/1/status")
                        .header("Authorization", kioskToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("status", "PREPARING"))))
                .andExpect(status().isForbidden());

        mockMvc.perform(patch("/api/orders/1/verify-payment")
                        .header("Authorization", kioskToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void ordersAndAdminTokensCanManageOrders() throws Exception {
        String[][] cases = {
                {"ORDERS", "PREPARING"},
                {"ADMIN", "FINISHED"}
        };
        for (String[] pair : cases) {
            String token = issueToken(10L, "owner", pair[0], 60_000L);

            mockMvc.perform(get("/api/orders").header("Authorization", token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].customerName").value("Alice"));

            mockMvc.perform(patch("/api/orders/1/verify-payment").header("Authorization", token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.paymentVerified").value(true));

            mockMvc.perform(patch("/api/orders/1/status")
                            .header("Authorization", token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("status", pair[1]))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value(pair[1]));
        }
    }

    @Test
    void missingInvalidOrExpiredScopeTokensAreRejected() throws Exception {
        String unscoped = issueToken(10L, "owner", null, 60_000L);
        String invalid = issueToken(10L, "owner", "GUEST", 60_000L);
        String expired = issueToken(10L, "owner", "ORDERS", -60_000L);

        for (String token : new String[]{unscoped, invalid, expired}) {
            mockMvc.perform(get("/api/orders").header("Authorization", token))
                    .andExpect(status().isForbidden());
            mockMvc.perform(post("/api/orders")
                            .header("Authorization", token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(orderPayload()))
                    .andExpect(status().isForbidden());
        }
    }
}
