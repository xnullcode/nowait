package com.xnullcode.menuservice.security;

import com.xnullcode.menuservice.controller.MenuController;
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
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MenuSecurityTest {

    private static KeyPair keyPair;
    private static JwtUtil jwtUtil;
    private static Map<Long, MenuItem> itemStore;
    private static AtomicLong idSequence;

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
        MenuItemRepository menuItemRepository() {
            return (MenuItemRepository) Proxy.newProxyInstance(
                    MenuItemRepository.class.getClassLoader(),
                    new Class<?>[]{MenuItemRepository.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "findByOwnerId" -> {
                            Long ownerId = (Long) args[0];
                            yield itemStore.values().stream()
                                    .filter(item -> ownerId.equals(item.getOwnerId()))
                                    .toList();
                        }
                        case "findById" -> Optional.ofNullable(itemStore.get((Long) args[0]));
                        case "deductStockIfAvailable" -> {
                            Long id = (Long) args[0];
                            Long ownerId = (Long) args[1];
                            Integer qty = (Integer) args[2];
                            synchronized (itemStore) {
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
                            synchronized (itemStore) {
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
                            if (item.getId() == null) {
                                item.setId(idSequence.getAndIncrement());
                            }
                            itemStore.put(item.getId(), item);
                            yield item;
                        }
                        case "delete" -> {
                            MenuItem item = (MenuItem) args[0];
                            itemStore.remove(item.getId());
                            yield null;
                        }
                        case "toString" -> "InMemoryMenuItemRepository";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> throw new UnsupportedOperationException("Unexpected call: " + method.getName());
                    }
            );
        }

        @Bean
        DefaultMenuSeeder defaultMenuSeeder() {
            return new DefaultMenuSeeder() {
                @Override
                public void seedDefaultItems(Long ownerId) {
                    // No-op in tests
                }
            };
        }

        @Bean
        StorageService storageService() {
            return new StorageService() {
                @Override
                public String storeFile(Long ownerId, MultipartFile file) {
                    return "/uploads/test.png";
                }

                @Override
                public void deleteFile(Long ownerId, String fileName) {
                    // No-op in tests
                }
            };
        }

        @Bean
        MenuController menuController(MenuItemRepository repo, DefaultMenuSeeder seeder) {
            MenuController controller = new MenuController();
            ReflectionTestUtils.setField(controller, "menuItemRepository", repo);
            ReflectionTestUtils.setField(controller, "defaultMenuSeeder", seeder);
            return controller;
        }

        @Bean
        ProductController productController(MenuItemRepository repo, StorageService storageService) {
            ProductController controller = new ProductController();
            ReflectionTestUtils.setField(controller, "menuItemRepository", repo);
            ReflectionTestUtils.setField(controller, "fileStorageService", storageService);
            return controller;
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
        itemStore = new HashMap<>();
        idSequence = new AtomicLong(1);

        MenuItem existing = new MenuItem();
        existing.setId(1L);
        existing.setOwnerId(10L);
        existing.setName("Espresso");
        existing.setPrice(BigDecimal.valueOf(120));
        existing.setCategory("Beverages");
        existing.setStock(20);
        itemStore.put(1L, existing);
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

    @Test
    void kioskTokenAllowsMenuSeedAndDeductStockButBlocksAdminMutations() throws Exception {
        String kioskToken = issueToken(10L, "owner", "KIOSK", 60_000L);

        mockMvc.perform(get("/api/menu").header("Authorization", kioskToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].name").value("Espresso"));

        mockMvc.perform(post("/api/menu/seed").header("Authorization", kioskToken))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/products/1/deduct-stock")
                        .header("Authorization", kioskToken)
                        .param("quantity", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stock").value(18));

        mockMvc.perform(multipart("/api/products")
                        .header("Authorization", kioskToken)
                        .param("name", "Latte")
                        .param("price", "150")
                        .param("category", "Beverages")
                        .param("stock", "10"))
                .andExpect(status().isForbidden());

        mockMvc.perform(put("/api/products/1")
                        .header("Authorization", kioskToken)
                        .param("name", "Hacked Espresso")
                        .param("price", "1")
                        .param("category", "Beverages")
                        .param("stock", "99"))
                .andExpect(status().isForbidden());

        mockMvc.perform(delete("/api/products/1").header("Authorization", kioskToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void ordersTokenAllowsReadAndDeductStockButBlocksSeedAndAdminMutations() throws Exception {
        String ordersToken = issueToken(10L, "owner", "ORDERS", 60_000L);

        mockMvc.perform(get("/api/menu").header("Authorization", ordersToken))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/products/1/deduct-stock")
                        .header("Authorization", ordersToken)
                        .param("quantity", "1"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/menu/seed").header("Authorization", ordersToken))
                .andExpect(status().isForbidden());

        mockMvc.perform(put("/api/products/1")
                        .header("Authorization", ordersToken)
                        .param("name", "Nope")
                        .param("price", "10")
                        .param("category", "Beverages")
                        .param("stock", "1"))
                .andExpect(status().isForbidden());

        mockMvc.perform(delete("/api/products/1").header("Authorization", ordersToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void adminTokenAllowsAllMenuAndProductOperations() throws Exception {
        String adminToken = issueToken(10L, "owner", "ADMIN", 60_000L);

        mockMvc.perform(multipart("/api/products")
                        .header("Authorization", adminToken)
                        .param("name", "Mocha")
                        .param("price", "180")
                        .param("category", "Beverages")
                        .param("stock", "15"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Mocha"));

        mockMvc.perform(put("/api/products/1")
                        .header("Authorization", adminToken)
                        .param("name", "Double Espresso")
                        .param("price", "140")
                        .param("category", "Beverages")
                        .param("stock", "25"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Double Espresso"));

        mockMvc.perform(delete("/api/products/1").header("Authorization", adminToken))
                .andExpect(status().isOk());
    }

    @Test
    void missingInvalidOrExpiredScopeTokensAreRejected() throws Exception {
        String unscoped = issueToken(10L, "owner", null, 60_000L);
        String unknownScope = issueToken(10L, "owner", "ROOT", 60_000L);
        String expired = issueToken(10L, "owner", "ADMIN", -60_000L);

        for (String token : new String[]{unscoped, unknownScope, expired}) {
            mockMvc.perform(get("/api/menu").header("Authorization", token))
                    .andExpect(status().isForbidden());
        }
    }
}
