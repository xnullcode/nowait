package com.xnullcode.paymentservice.controller;

import com.xnullcode.paymentservice.entity.PaymentIntent;
import com.xnullcode.paymentservice.repository.PaymentIntentRepository;
import com.xnullcode.paymentservice.security.CafeUserDetails;
import com.xnullcode.paymentservice.service.MenuServiceClient;
import com.xnullcode.paymentservice.service.OrderServiceClient;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class PaymentControllerTest {

    private static final String KEY_ID = "dev_key_placeholder";
    private static final String KEY_SECRET = "super-secret-hmac-key";
    private static final String INTERNAL_SECRET = "internal-shared-secret";

    private String computeHmac(String orderId, String paymentId) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(KEY_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] hash = mac.doFinal((orderId + "|" + paymentId).getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(hash);
    }

    private PaymentIntentRepository createInMemoryIntentRepo(Map<String, PaymentIntent> store) {
        AtomicLong seq = new AtomicLong(1);
        return (PaymentIntentRepository) Proxy.newProxyInstance(
                PaymentIntentRepository.class.getClassLoader(),
                new Class<?>[]{PaymentIntentRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "findByRazorpayOrderId" ->
                            java.util.Optional.ofNullable(store.get((String) args[0]));
                    case "save" -> {
                        PaymentIntent intent = (PaymentIntent) args[0];
                        if (intent.getId() == null) {
                            intent.setId(seq.getAndIncrement());
                        }
                        store.put(intent.getRazorpayOrderId(), intent);
                        yield intent;
                    }
                    case "toString" -> "InMemoryPaymentIntentRepository";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException("Unexpected call: " + method.getName());
                }
        );
    }

    private MenuServiceClient sampleMenuClient() {
        return new MenuServiceClient(null, "http://menu.local") {
            @Override
            public List<MenuItemInfo> getMenu(String token) {
                MenuItemInfo chai = new MenuItemInfo();
                chai.id = 1L;
                chai.name = "Masala Chai";
                chai.price = new BigDecimal("120.50");
                chai.stock = 5;
                chai.ownerId = 10L;

                MenuItemInfo cake = new MenuItemInfo();
                cake.id = 2L;
                cake.name = "Mawa Cake";
                cake.price = new BigDecimal("50.00");
                cake.stock = 1;
                cake.ownerId = 10L;

                return List.of(chai, cake);
            }
        };
    }

    @Test
    @SuppressWarnings("unchecked")
    void createOrderRecomputesAmountBindsIntentAndChecksStock() {
        Map<String, PaymentIntent> intents = new HashMap<>();
        AtomicInteger capturedPaise = new AtomicInteger();

        OrderServiceClient orderClient = new OrderServiceClient(new RestTemplate(), "http://order.local", INTERNAL_SECRET);
        PaymentController controller = new PaymentController(
                KEY_ID, KEY_SECRET, orderClient, sampleMenuClient(), createInMemoryIntentRepo(intents)) {
            @Override
            protected String createExternalRazorpayOrder(int amountInPaise) {
                capturedPaise.set(amountInPaise);
                return "order_RZP_TEST";
            }
        };

        CafeUserDetails user = new CafeUserDetails(10L, "owner");

        // Insufficient stock rejected BEFORE calling Razorpay
        ResponseEntity<?> outOfStock = controller.createRazorpayOrder(user, "Bearer token", Map.of(
                "items", List.of(Map.of("menuItemId", 2, "quantity", 2))
        ));
        assertThat(outOfStock.getStatusCode().value()).isEqualTo(409);
        assertThat(capturedPaise.get()).isZero();

        // Tampered client amount ignored; merged duplicates priced server-side
        ResponseEntity<?> response = controller.createRazorpayOrder(user, "Bearer token", Map.of(
                "amount", 0.01,
                "customerName", "Alice",
                "items", List.of(
                        Map.of("menuItemId", 1, "quantity", 2),
                        Map.of("menuItemId", 1, "quantity", 1),
                        Map.of("menuItemId", 2, "quantity", 1)
                )
        ));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        // 3 * 120.50 + 1 * 50.00 = 411.50 INR = 41150 paise
        assertThat(capturedPaise.get()).isEqualTo(41150);
        assertThat((Map<String, Object>) response.getBody())
                .containsEntry("razorpayOrderId", "order_RZP_TEST")
                .containsEntry("amount", 41150);

        PaymentIntent stored = intents.get("order_RZP_TEST");
        assertThat(stored).isNotNull();
        assertThat(stored.getOwnerId()).isEqualTo(10L);
        assertThat(stored.getAmountInPaise()).isEqualTo(41150);
        assertThat(stored.getStatus()).isEqualTo("CREATED");
    }

    @Test
    @SuppressWarnings("unchecked")
    void verifyAndPlaceUsesStoredItemsBlocksSwappingAndReplaysIdempotently() throws Exception {
        Map<String, PaymentIntent> intents = new HashMap<>();
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        OrderServiceClient orderClient = new OrderServiceClient(restTemplate, "http://order.local", INTERNAL_SECRET);

        PaymentController controller = new PaymentController(
                KEY_ID, KEY_SECRET, orderClient, sampleMenuClient(), createInMemoryIntentRepo(intents)) {
            @Override
            protected String createExternalRazorpayOrder(int amountInPaise) {
                return "order_123";
            }
        };

        CafeUserDetails owner = new CafeUserDetails(10L, "owner");
        CafeUserDetails intruder = new CafeUserDetails(99L, "other");

        // Create intent for 1x Mawa Cake (50.00)
        controller.createRazorpayOrder(owner, "Bearer t", Map.of(
                "customerName", "Alice",
                "items", List.of(Map.of("menuItemId", 2, "quantity", 1))
        ));

        String validSig = computeHmac("order_123", "pay_456");

        // Unknown orderId -> 404
        assertThat(controller.verifyAndPlaceOrder(owner, "Bearer t", Map.of(
                "razorpayOrderId", "order_missing",
                "razorpayPaymentId", "pay_456",
                "razorpaySignature", validSig
        )).getStatusCode().value()).isEqualTo(404);

        // Wrong tenant -> 403
        assertThat(controller.verifyAndPlaceOrder(intruder, "Bearer t", Map.of(
                "razorpayOrderId", "order_123",
                "razorpayPaymentId", "pay_456",
                "razorpaySignature", validSig
        )).getStatusCode().value()).isEqualTo(403);

        // Bad signature -> 400
        assertThat(controller.verifyAndPlaceOrder(owner, "Bearer t", Map.of(
                "razorpayOrderId", "order_123",
                "razorpayPaymentId", "pay_456",
                "razorpaySignature", "deadbeef"
        )).getStatusCode().value()).isEqualTo(400);

        // Client attempts to swap cheap item 2 for expensive item 1 qty 5 — server MUST forward stored item 2 qty 1!
        server.expect(requestTo("http://order.local/api/checkout"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer t"))
                .andExpect(header(OrderServiceClient.IDEMPOTENCY_KEY_HEADER, "pay_456"))
                .andExpect(header(OrderServiceClient.INTERNAL_PAYMENT_SECRET_HEADER, INTERNAL_SECRET))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.items[0].menuItemId").value(2))
                .andExpect(jsonPath("$.items[0].quantity").value(1))
                .andRespond(withSuccess("{\"orderId\":7,\"orderNumber\":3}", MediaType.APPLICATION_JSON));

        ResponseEntity<?> ok = controller.verifyAndPlaceOrder(owner, "Bearer t", Map.of(
                "razorpayOrderId", "order_123",
                "razorpayPaymentId", "pay_456",
                "razorpaySignature", validSig,
                "customerName", "Alice",
                "items", List.of(Map.of("menuItemId", 1, "quantity", 5))
        ));

        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        assertThat((Map<String, Object>) ok.getBody())
                .containsEntry("orderId", 7)
                .containsEntry("razorpayPaymentId", "pay_456");
        assertThat(intents.get("order_123").getStatus()).isEqualTo("COMPLETED");
        server.verify();

        // Replay returns stored order without calling order-service again
        ResponseEntity<?> replay = controller.verifyAndPlaceOrder(owner, "Bearer t", Map.of(
                "razorpayOrderId", "order_123",
                "razorpayPaymentId", "pay_456",
                "razorpaySignature", validSig
        ));
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat((Map<String, Object>) replay.getBody()).containsEntry("duplicate", true);

        // Different paymentId on completed order -> 409
        String otherSig = computeHmac("order_123", "pay_999");
        assertThat(controller.verifyAndPlaceOrder(owner, "Bearer t", Map.of(
                "razorpayOrderId", "order_123",
                "razorpayPaymentId", "pay_999",
                "razorpaySignature", otherSig
        )).getStatusCode().value()).isEqualTo(409);
    }

    @Test
    @SuppressWarnings("unchecked")
    void postCaptureOrderFailureTriggersRefundOrMarksReconciliationRequired() throws Exception {
        Map<String, PaymentIntent> intents = new HashMap<>();
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        OrderServiceClient orderClient = new OrderServiceClient(restTemplate, "http://order.local", INTERNAL_SECRET);
        AtomicBoolean refundShouldSucceed = new AtomicBoolean(true);

        PaymentController controller = new PaymentController(
                KEY_ID, KEY_SECRET, orderClient, sampleMenuClient(), createInMemoryIntentRepo(intents)) {
            @Override
            protected String createExternalRazorpayOrder(int amountInPaise) {
                return "order_fail";
            }

            @Override
            protected boolean refundExternalPayment(String razorpayPaymentId, int amountInPaise) {
                return refundShouldSucceed.get();
            }
        };

        CafeUserDetails owner = new CafeUserDetails(10L, "owner");
        controller.createRazorpayOrder(owner, "Bearer t", Map.of(
                "items", List.of(Map.of("menuItemId", 2, "quantity", 1))
        ));

        String sig = computeHmac("order_fail", "pay_fail_1");
        server.expect(requestTo("http://order.local/api/checkout"))
                .andRespond(withStatus(HttpStatus.CONFLICT).body("Insufficient stock"));

        ResponseEntity<?> refundedResp = controller.verifyAndPlaceOrder(owner, "Bearer t", Map.of(
                "razorpayOrderId", "order_fail",
                "razorpayPaymentId", "pay_fail_1",
                "razorpaySignature", sig
        ));
        assertThat(refundedResp.getStatusCode().value()).isEqualTo(409);
        assertThat((Map<String, Object>) refundedResp.getBody()).containsEntry("refundStatus", "REFUNDED");
        assertThat(intents.get("order_fail").getStatus()).isEqualTo("REFUNDED");

        // Now test refund failure -> REFUND_REQUIRED
        refundShouldSucceed.set(false);
        server.reset();
        server.expect(requestTo("http://order.local/api/checkout"))
                .andRespond(withStatus(HttpStatus.CONFLICT).body("Insufficient stock"));

        ResponseEntity<?> needsReconcile = controller.verifyAndPlaceOrder(owner, "Bearer t", Map.of(
                "razorpayOrderId", "order_fail",
                "razorpayPaymentId", "pay_fail_1",
                "razorpaySignature", sig
        ));
        assertThat(needsReconcile.getStatusCode().value()).isEqualTo(409);
        assertThat((Map<String, Object>) needsReconcile.getBody()).containsEntry("refundStatus", "REFUND_REQUIRED");
        assertThat(intents.get("order_fail").getStatus()).isEqualTo("REFUND_REQUIRED");
    }

    @Test
    void orderServiceClientFailsFastWhenInternalPaymentSecretIsBlank() {
        assertThatThrownBy(() -> new OrderServiceClient(new RestTemplate(), "http://order.local", "  "))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("INTERNAL_PAYMENT_SECRET");
    }
}
