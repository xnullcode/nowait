package com.xnullcode.menuservice.security;

import com.xnullcode.menuservice.controller.ProductController;
import com.xnullcode.menuservice.entity.MenuItem;
import com.xnullcode.menuservice.repository.MenuItemRepository;
import com.xnullcode.menuservice.service.DefaultMenuSeeder;
import com.xnullcode.menuservice.service.StorageService;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class StockConcurrencyAndSeedingTest {

    private static KeyPair keyPair;
    private static JwtUtil jwtUtil;
    private static final Object STOCK_LOCK = new Object();
    private static Map<Long, MenuItem> itemStore;
    private static AtomicLong idSequence;

    private AnnotationConfigWebApplicationContext context;
    private MockMvc mockMvc;
    private DefaultMenuSeeder seeder;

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
        MenuItemRepository menuItemRepository() {
            return (MenuItemRepository) Proxy.newProxyInstance(
                    MenuItemRepository.class.getClassLoader(),
                    new Class<?>[]{MenuItemRepository.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "findByOwnerId" -> {
                            Long ownerId = (Long) args[0];
                            synchronized (STOCK_LOCK) {
                                yield itemStore.values().stream()
                                        .filter(item -> ownerId.equals(item.getOwnerId()))
                                        .toList();
                            }
                        }
                        case "findById" -> {
                            synchronized (STOCK_LOCK) {
                                yield Optional.ofNullable(itemStore.get((Long) args[0]));
                            }
                        }
                        case "deductStockIfAvailable" -> {
                            Long id = (Long) args[0];
                            Long ownerId = (Long) args[1];
                            Integer qty = (Integer) args[2];
                            synchronized (STOCK_LOCK) {
                                MenuItem item = itemStore.get(id);
                                if (item == null || !ownerId.equals(item.getOwnerId()) || item.getStock() < qty) {
                                    yield 0;
                                }
                                item.setStock(item.getStock() - qty);
                                yield 1;
                            }
                        }
                        case "restoreStock" -> {
                            Long id = (Long) args[0];
                            Long ownerId = (Long) args[1];
                            Integer qty = (Integer) args[2];
                            synchronized (STOCK_LOCK) {
                                MenuItem item = itemStore.get(id);
                                if (item == null || !ownerId.equals(item.getOwnerId())) {
                                    yield 0;
                                }
                                item.setStock(item.getStock() + qty);
                                yield 1;
                            }
                        }
                        case "save", "saveAndFlush" -> {
                            MenuItem item = (MenuItem) args[0];
                            synchronized (STOCK_LOCK) {
                                boolean duplicate = itemStore.values().stream()
                                        .anyMatch(existing -> existing.getOwnerId().equals(item.getOwnerId())
                                                && existing.getName().equals(item.getName())
                                                && (item.getId() == null || !item.getId().equals(existing.getId())));
                                if (duplicate) {
                                    throw new DataIntegrityViolationException("uk_menu_items_owner_name");
                                }
                                if (item.getId() == null) {
                                    item.setId(idSequence.getAndIncrement());
                                }
                                itemStore.put(item.getId(), item);
                                yield item;
                            }
                        }
                        case "toString" -> "ConcurrentInMemoryMenuItemRepository";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> throw new UnsupportedOperationException("Unexpected call: " + method.getName());
                    }
            );
        }

        @Bean
        StorageService storageService() {
            return new StorageService() {
                @Override
                public String storeFile(Long ownerId, MultipartFile file) {
                    return "/uploads/test.png";
                }

                @Override
                public void deleteFile(Long ownerId, String fileName) {}
            };
        }

        @Bean
        ProductController productController(MenuItemRepository repo, StorageService storageService) {
            ProductController controller = new ProductController();
            ReflectionTestUtils.setField(controller, "menuItemRepository", repo);
            ReflectionTestUtils.setField(controller, "fileStorageService", storageService);
            return controller;
        }

        @Bean
        DefaultMenuSeeder defaultMenuSeeder(MenuItemRepository repo) {
            DefaultMenuSeeder defaultMenuSeeder = new DefaultMenuSeeder();
            ReflectionTestUtils.setField(defaultMenuSeeder, "menuItemRepository", repo);
            return defaultMenuSeeder;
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
        itemStore = new ConcurrentHashMap<>();
        idSequence = new AtomicLong(1);

        MenuItem item = new MenuItem();
        item.setId(1L);
        item.setOwnerId(10L);
        item.setName("Cold Brew");
        item.setPrice(BigDecimal.valueOf(150));
        item.setCategory("Beverages");
        item.setStock(5);
        itemStore.put(1L, item);
        idSequence.set(2);

        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(SecurityConfig.class, TestConfig.class);
        context.refresh();

        seeder = context.getBean(DefaultMenuSeeder.class);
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
    void concurrentDeductStockNeverGoesNegative() throws Exception {
        String kioskToken = issueToken(10L, "KIOSK");
        int threads = 20;
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        AtomicInteger okCount = new AtomicInteger();
        AtomicInteger conflictCount = new AtomicInteger();

        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(() -> {
                    startGate.await();
                    MvcResult result = mockMvc.perform(post("/api/products/1/deduct-stock")
                                    .header("Authorization", kioskToken)
                                    .param("quantity", "1"))
                            .andReturn();
                    int code = result.getResponse().getStatus();
                    if (code == 200) {
                        okCount.incrementAndGet();
                    } else if (code == 409) {
                        conflictCount.incrementAndGet();
                    } else {
                        throw new AssertionError("Unexpected HTTP status: " + code);
                    }
                    return null;
                }));
            }
            startGate.countDown();
            for (Future<Void> future : futures) {
                future.get();
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(okCount.get()).isEqualTo(5);
        assertThat(conflictCount.get()).isEqualTo(15);
        assertThat(itemStore.get(1L).getStock()).isEqualTo(0);
    }

    @Test
    void rejectsNonPositiveQuantityAndNegativeStockWith400() throws Exception {
        String kioskToken = issueToken(10L, "KIOSK");
        String adminToken = issueToken(10L, "ADMIN");

        for (String badQty : new String[]{"0", "-1", "-50"}) {
            mockMvc.perform(post("/api/products/1/deduct-stock")
                            .header("Authorization", kioskToken)
                            .param("quantity", badQty))
                    .andExpect(status().isBadRequest());

            mockMvc.perform(post("/api/products/1/restore-stock")
                            .header("Authorization", kioskToken)
                            .param("quantity", badQty))
                    .andExpect(status().isBadRequest());
        }

        mockMvc.perform(multipart("/api/products")
                        .header("Authorization", adminToken)
                        .param("name", "Bad Item")
                        .param("price", "100")
                        .param("category", "Beverages")
                        .param("stock", "-1"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(multipart("/api/products")
                        .header("Authorization", adminToken)
                        .param("name", "Negative Price")
                        .param("price", "-5.00")
                        .param("category", "Beverages")
                        .param("stock", "10"))
                .andExpect(status().isBadRequest());

        assertThat(itemStore.get(1L).getStock()).isEqualTo(5);
    }

    @Test
    void restoreStockRestoresAndChecksOwnershipAndMissing() throws Exception {
        String kioskToken = issueToken(10L, "KIOSK");
        String otherOwnerToken = issueToken(99L, "KIOSK");

        mockMvc.perform(post("/api/products/1/restore-stock")
                        .header("Authorization", kioskToken)
                        .param("quantity", "3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stock").value(8));

        mockMvc.perform(post("/api/products/1/restore-stock")
                        .header("Authorization", otherOwnerToken)
                        .param("quantity", "2"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/products/999/restore-stock")
                        .header("Authorization", kioskToken)
                        .param("quantity", "2"))
                .andExpect(status().isNotFound());
    }

    @Test
    void concurrentSeedDefaultItemsDoesNotCreateDuplicates() throws Exception {
        int threads = 8;
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(() -> {
                    startGate.await();
                    seeder.seedDefaultItems(42L);
                    return null;
                }));
            }
            startGate.countDown();
            for (Future<Void> future : futures) {
                future.get();
            }
        } finally {
            executor.shutdownNow();
        }

        long countForOwner42 = itemStore.values().stream()
                .filter(i -> Long.valueOf(42L).equals(i.getOwnerId()))
                .count();
        assertThat(countForOwner42).isEqualTo(6);
    }
}
