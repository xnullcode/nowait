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
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OrderReliabilityTest {

    private static final String INTERNAL_SECRET = "test-internal-payment-secret";

    private static KeyPair keyPair;
    private static JwtUtil jwtUtil;
    private static final Object DB_LOCK = new Object();
    private static Map<Long, Order> orderStore;
    private static Map<Long, AtomicLong> ownerCounters;
    private static AtomicLong idSequence;
    private static Map<Long, AtomicInteger> stockByItem;
    private static List<String> menuEvents;
    private static AtomicInteger deductCalls;
    private static AtomicBoolean failSaveOnce;
    private static AtomicBoolean simulateConcurrentIdempotencyRace;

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
                            synchronized (DB_LOCK) {
                                yield orderStore.values().stream()
                                        .filter(o -> key.equals(o.getIdempotencyKey()))
                                        .findFirst();
                            }
                        }
                        case "findByRazorpayPaymentId" -> {
                            String payId = (String) args[0];
                            synchronized (DB_LOCK) {
                                yield orderStore.values().stream()
                                        .filter(o -> payId.equals(o.getRazorpayPaymentId()))
                                        .findFirst();
                            }
                        }
                        case "nextOrderNumber" -> {
                            Long ownerId = (Long) args[0];
                            synchronized (DB_LOCK) {
                                yield ownerCounters.computeIfAbsent(ownerId, k -> new AtomicLong(0)).incrementAndGet();
                            }
                        }
                        case "save", "saveAndFlush" -> {
                            Order order = (Order) args[0];
                            synchronized (DB_LOCK) {
                                if (failSaveOnce.compareAndSet(true, false)) {
                                    throw new RuntimeException("Simulated DB write failure");
                                }
                                if (simulateConcurrentIdempotencyRace.compareAndSet(true, false)) {
                                    Order winner = new Order();
                                    winner.setId(idSequence.getAndIncrement());
                                    winner.setOwnerId(order.getOwnerId());
                                    winner.setOrderNumber(order.getOrderNumber());
                                    winner.setCustomerName(order.getCustomerName());
                                    winner.setPaymentMode(order.getPaymentMode());
                                    winner.setPaymentVerified(order.getPaymentVerified());
                                    winner.setTotalPrice(order.getTotalPrice());
                                    winner.setIdempotencyKey(order.getIdempotencyKey());
                                    winner.setRazorpayPaymentId(order.getRazorpayPaymentId());
                                    orderStore.put(winner.getId(), winner);
                                    throw new DataIntegrityViolationException("uk_orders_idempotency_key");
                                }
                                if (order.getIdempotencyKey() != null) {
                                    boolean dupKey = orderStore.values().stream()
                                            .anyMatch(o -> order.getIdempotencyKey().equals(o.getIdempotencyKey()));
                                    if (dupKey) {
                                        throw new DataIntegrityViolationException("uk_orders_idempotency_key");
                                    }
                                }
                                if (order.getRazorpayPaymentId() != null) {
                                    boolean dupPay = orderStore.values().stream()
                                            .anyMatch(o -> order.getRazorpayPaymentId().equals(o.getRazorpayPaymentId()));
                                    if (dupPay) {
                                        throw new DataIntegrityViolationException("uk_orders_razorpay_payment_id");
                                    }
                                }
                                if (order.getId() == null) {
                                    order.setId(idSequence.getAndIncrement());
                                }
                                orderStore.put(order.getId(), order);
                                yield order;
                            }
                        }
                        case "toString" -> "ReliableInMemoryOrderRepository";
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
                    deductCalls.incrementAndGet();
                    menuEvents.add("deduct:" + menuItemId + ":" + quantityToDeduct);
                    AtomicInteger stock = stockByItem.get(menuItemId);
                    if (stock == null) {
                        throw HttpClientErrorException.create(
                                HttpStatus.NOT_FOUND, "Not Found", null, "missing".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
                    }
                    synchronized (DB_LOCK) {
                        if (stock.get() < quantityToDeduct) {
                            throw HttpClientErrorException.create(
                                    HttpStatus.CONFLICT, "Conflict", null, "Insufficient stock".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
                        }
                        int remaining = stock.addAndGet(-quantityToDeduct);
                        MenuItemInfo info = new MenuItemInfo();
                        info.id = menuItemId;
                        info.name = "Item-" + menuItemId;
                        info.price = BigDecimal.valueOf(100);
                        info.stock = remaining;
                        info.ownerId = 10L;
                        return info;
                    }
                }

                @Override
                public void restoreStock(Long menuItemId, Integer quantityToRestore, String token) {
                    menuEvents.add("restore:" + menuItemId + ":" + quantityToRestore);
                    synchronized (DB_LOCK) {
                        stockByItem.get(menuItemId).addAndGet(quantityToRestore);
                    }
                }
            };
        }

        @Bean
        OrderPersistenceService orderPersistenceService(OrderRepository repo) {
            return new OrderPersistenceService(repo);
        }

        @Bean
        OrderController orderController(OrderRepository repo, MenuServiceClient client, OrderPersistenceService persistence) {
            return new OrderController(repo, client, persistence, INTERNAL_SECRET);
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
        orderStore = new ConcurrentHashMap<>();
        ownerCounters = new ConcurrentHashMap<>();
        idSequence = new AtomicLong(1);
        stockByItem = new ConcurrentHashMap<>();
        stockByItem.put(1L, new AtomicInteger(5));
        stockByItem.put(2L, new AtomicInteger(1));
        menuEvents = Collections.synchronizedList(new ArrayList<>());
        deductCalls = new AtomicInteger();
        failSaveOnce = new AtomicBoolean(false);
        simulateConcurrentIdempotencyRace = new AtomicBoolean(false);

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

    private String issueToken(Long userId, String scope) {
        long now = System.currentTimeMillis();
        return "Bearer " + Jwts.builder()
                .subject("owner")
                .claim("userId", userId)
                .claim("scope", scope)
                .issuedAt(new Date(now))
                .expiration(new Date(now + 60_000L))
                .signWith(keyPair.getPrivate(), Jwts.SIG.RS256)
                .compact();
    }

    @Test
    void multiItemCheckoutMergesSortsAndRestoresItem1WhenItem2Fails() throws Exception {
        String kioskToken = issueToken(10L, "KIOSK");
        String payload = objectMapper.writeValueAsString(Map.of(
                "customerName", "Bob",
                "paymentMode", "CASH",
                "items", List.of(
                        Map.of("menuItemId", 2, "quantity", 2), // item 2 only has stock 1 -> 409
                        Map.of("menuItemId", 1, "quantity", 2),
                        Map.of("menuItemId", 1, "quantity", 1)  // merged with above -> qty 3
                )
        ));

        mockMvc.perform(post("/api/checkout")
                        .header("Authorization", kioskToken)
                        .header("Idempotency-Key", "idem-comp-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isConflict());

        assertThat(menuEvents).containsExactly("deduct:1:3", "deduct:2:2", "restore:1:3");
        assertThat(stockByItem.get(1L).get()).isEqualTo(5);
        assertThat(stockByItem.get(2L).get()).isEqualTo(1);
        assertThat(orderStore).isEmpty();
    }

    @Test
    void saveFailureCompensatesAllDeductedItemsInReverseOrder() throws Exception {
        String kioskToken = issueToken(10L, "KIOSK");
        failSaveOnce.set(true);

        String payload = objectMapper.writeValueAsString(Map.of(
                "customerName", "Carol",
                "items", List.of(
                        Map.of("menuItemId", 2, "quantity", 1),
                        Map.of("menuItemId", 1, "quantity", 2)
                )
        ));

        mockMvc.perform(post("/api/checkout")
                        .header("Authorization", kioskToken)
                        .header("Idempotency-Key", "idem-dbfail")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isBadRequest());

        assertThat(menuEvents).containsExactly("deduct:1:2", "deduct:2:1", "restore:2:1", "restore:1:2");
        assertThat(stockByItem.get(1L).get()).isEqualTo(5);
        assertThat(stockByItem.get(2L).get()).isEqualTo(1);
        assertThat(orderStore).isEmpty();
    }

    @Test
    void concurrentOrdersReceiveStrictlyUniqueSequentialOrderNumbers() throws Exception {
        stockByItem.get(1L).set(100);
        String kioskToken = issueToken(10L, "KIOSK");
        int threads = 16;
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        Set<Long> assignedNumbers = Collections.synchronizedSet(new TreeSet<>());

        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(executor.submit(() -> {
                    startGate.await();
                    String payload = objectMapper.writeValueAsString(Map.of(
                            "customerName", "Customer-" + idx,
                            "items", List.of(Map.of("menuItemId", 1, "quantity", 1))
                    ));
                    MvcResult result = mockMvc.perform(post("/api/checkout")
                                    .header("Authorization", kioskToken)
                                    .header("Idempotency-Key", "seq-key-" + idx)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(payload))
                            .andExpect(status().isOk())
                            .andReturn();
                    long num = objectMapper.readTree(result.getResponse().getContentAsString())
                            .get("orderNumber").asLong();
                    assignedNumbers.add(num);
                    return null;
                }));
            }
            startGate.countDown();
            for (Future<Void> f : futures) {
                f.get();
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(assignedNumbers).hasSize(threads);
        assertThat(assignedNumbers).containsExactly(
                1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 11L, 12L, 13L, 14L, 15L, 16L
        );
    }

    @Test
    void idempotencyKeyAndReplayedRazorpayPaymentReturnExistingOrderWithoutDoubleDeduction() throws Exception {
        String kioskToken = issueToken(10L, "KIOSK");
        String otherOwnerToken = issueToken(77L, "KIOSK");
        String payload = objectMapper.writeValueAsString(Map.of(
                "customerName", "Dan",
                "paymentMode", "ONLINE",
                "razorpayPaymentId", "pay_RZP_001",
                "items", List.of(Map.of("menuItemId", 1, "quantity", 1))
        ));

        // Missing Idempotency-Key on /api/checkout must be rejected with 400
        mockMvc.perform(post("/api/checkout")
                        .header("Authorization", kioskToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isBadRequest());

        // Verified payment from payment-service
        MvcResult first = mockMvc.perform(post("/api/checkout")
                        .header("Authorization", kioskToken)
                        .header("Idempotency-Key", "pay_RZP_001")
                        .header("X-Internal-Payment-Secret", INTERNAL_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderNumber").value(1))
                .andExpect(jsonPath("$.razorpayPaymentId").value("pay_RZP_001"))
                .andReturn();

        long firstOrderId = objectMapper.readTree(first.getResponse().getContentAsString()).get("orderId").asLong();
        assertThat(orderStore.get(firstOrderId).getPaymentVerified()).isTrue();
        assertThat(deductCalls.get()).isEqualTo(1);

        // Duplicate Idempotency-Key returns same order without deducting again
        mockMvc.perform(post("/api/checkout")
                        .header("Authorization", kioskToken)
                        .header("Idempotency-Key", "pay_RZP_001")
                        .header("X-Internal-Payment-Secret", INTERNAL_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").value(firstOrderId))
                .andExpect(jsonPath("$.duplicate").value(true));
        assertThat(deductCalls.get()).isEqualTo(1);

        // Replayed razorpayPaymentId with a different Idempotency-Key still returns same order
        mockMvc.perform(post("/api/checkout")
                        .header("Authorization", kioskToken)
                        .header("Idempotency-Key", "different-key")
                        .header("X-Internal-Payment-Secret", INTERNAL_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").value(firstOrderId))
                .andExpect(jsonPath("$.duplicate").value(true));
        assertThat(deductCalls.get()).isEqualTo(1);

        // Different tenant cannot read another tenant's idempotent order
        mockMvc.perform(post("/api/checkout")
                        .header("Authorization", otherOwnerToken)
                        .header("Idempotency-Key", "pay_RZP_001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isConflict());
    }

    @Test
    void publicRequestCannotSpoofOnlinePaymentVerification() throws Exception {
        String kioskToken = issueToken(10L, "KIOSK");
        String spoofPayload = objectMapper.writeValueAsString(Map.of(
                "customerName", "Mallory",
                "paymentMode", "ONLINE",
                "razorpayPaymentId", "pay_SPOOF_999",
                "items", List.of(Map.of("menuItemId", 1, "quantity", 1))
        ));

        MvcResult result = mockMvc.perform(post("/api/orders")
                        .header("Authorization", kioskToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(spoofPayload))
                .andExpect(status().isOk())
                .andReturn();

        long orderId = objectMapper.readTree(result.getResponse().getContentAsString()).get("orderId").asLong();
        Order stored = orderStore.get(orderId);
        assertThat(stored.getPaymentVerified()).isFalse();
        assertThat(stored.getRazorpayPaymentId()).isNull();
    }

    @Test
    void concurrentDuplicateSaveRaceCompensatesStockAndReturnsWinningOrder() throws Exception {
        String kioskToken = issueToken(10L, "KIOSK");
        simulateConcurrentIdempotencyRace.set(true);

        String payload = objectMapper.writeValueAsString(Map.of(
                "customerName", "Eve",
                "items", List.of(Map.of("menuItemId", 1, "quantity", 2))
        ));

        mockMvc.perform(post("/api/checkout")
                        .header("Authorization", kioskToken)
                        .header("Idempotency-Key", "race-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true));

        assertThat(menuEvents).containsExactly("deduct:1:2", "restore:1:2");
        assertThat(stockByItem.get(1L).get()).isEqualTo(5);
        assertThat(orderStore).hasSize(1);
    }

    @Test
    void enforcesStatusAllowlistAndValidForwardTransitions() throws Exception {
        String ordersToken = issueToken(10L, "ORDERS");
        Order order = new Order();
        order.setId(55L);
        order.setOwnerId(10L);
        order.setOrderNumber(1L);
        order.setCustomerName("Taylor");
        order.setStatus("PENDING");
        order.setTotalPrice(BigDecimal.valueOf(100));
        orderStore.put(55L, order);

        // Unknown status -> 400
        mockMvc.perform(patch("/api/orders/55/status")
                        .header("Authorization", ordersToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("status", "BOGUS"))))
                .andExpect(status().isBadRequest());

        // Skipping PENDING -> COMPLETED -> 409
        mockMvc.perform(patch("/api/orders/55/status")
                        .header("Authorization", ordersToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("status", "COMPLETED"))))
                .andExpect(status().isConflict());

        // Valid forward transitions
        for (String next : new String[]{"PREPARING", "FINISHED", "COMPLETED"}) {
            mockMvc.perform(patch("/api/orders/55/status")
                            .header("Authorization", ordersToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("status", next))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value(next));
        }

        // Backward/leaving terminal COMPLETED -> 409
        mockMvc.perform(patch("/api/orders/55/status")
                        .header("Authorization", ordersToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("status", "PREPARING"))))
                .andExpect(status().isConflict());
    }

    @Test
    void orderControllerFailsFastWhenInternalPaymentSecretIsBlank() {
        OrderRepository repo = context.getBean(OrderRepository.class);
        MenuServiceClient client = context.getBean(MenuServiceClient.class);
        OrderPersistenceService persistence = context.getBean(OrderPersistenceService.class);

        assertThatThrownBy(() -> new OrderController(repo, client, persistence, "   "))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("INTERNAL_PAYMENT_SECRET");
    }
}
