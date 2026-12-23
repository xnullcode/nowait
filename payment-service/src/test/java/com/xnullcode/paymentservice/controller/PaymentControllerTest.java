package com.xnullcode.paymentservice.controller;

import com.xnullcode.paymentservice.security.CafeUserDetails;
import com.xnullcode.paymentservice.service.MenuServiceClient;
import com.xnullcode.paymentservice.service.OrderServiceClient;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class PaymentControllerTest {

    private static final String KEY_ID = "rzp_test_key";
    private static final String KEY_SECRET = "super-secret-hmac-key";
    private static final String INTERNAL_SECRET = "internal-shared-secret";

    private String computeHmac(String orderId, String paymentId) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(KEY_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] hash = mac.doFinal((orderId + "|" + paymentId).getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(hash);
    }

    @Test
    void createOrderRecomputesAmountFromMenuServiceAndIgnoresClientAmount() {
        AtomicInteger capturedPaise = new AtomicInteger();

        MenuServiceClient menuClient = new MenuServiceClient(null, "http://menu.local") {
            @Override
            public List<MenuItemInfo> getMenu(String token) {
                MenuItemInfo chai = new MenuItemInfo();
                chai.id = 1L;
                chai.name = "Masala Chai";
                chai.price = new BigDecimal("120.50");
                chai.ownerId = 10L;

                MenuItemInfo cake = new MenuItemInfo();
                cake.id = 2L;
                cake.name = "Mawa Cake";
                cake.price = new BigDecimal("50.00");
                cake.ownerId = 10L;

                return List.of(chai, cake);
            }
        };

        OrderServiceClient orderClient = new OrderServiceClient(new RestTemplate(), "http://order.local", INTERNAL_SECRET);

        PaymentController controller = new PaymentController(KEY_ID, KEY_SECRET, orderClient, menuClient) {
            @Override
            protected String createExternalRazorpayOrder(int amountInPaise) {
                capturedPaise.set(amountInPaise);
                return "order_RZP_TEST";
            }
        };

        CafeUserDetails user = new CafeUserDetails(10L, "owner");
        Map<String, Object> requestBody = Map.of(
                "amount", 0.01, // tampered client amount must be ignored
                "items", List.of(
                        Map.of("menuItemId", 1, "quantity", 2),
                        Map.of("menuItemId", 1, "quantity", 1),
                        Map.of("menuItemId", 2, "quantity", 1)
                )
        );

        ResponseEntity<?> response = controller.createRazorpayOrder(user, "Bearer token", requestBody);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        // 3 * 120.50 + 1 * 50.00 = 411.50 INR = 41150 paise
        assertThat(capturedPaise.get()).isEqualTo(41150);
        assertThat((Map<String, Object>) response.getBody())
                .containsEntry("razorpayOrderId", "order_RZP_TEST")
                .containsEntry("amount", 41150);
    }

    @Test
    void createOrderRejectsMissingItemsAndNonPositiveQuantity() {
        MenuServiceClient menuClient = new MenuServiceClient(null, "http://menu.local") {
            @Override
            public List<MenuItemInfo> getMenu(String token) {
                MenuItemInfo chai = new MenuItemInfo();
                chai.id = 1L;
                chai.price = new BigDecimal("100.00");
                chai.ownerId = 10L;
                return List.of(chai);
            }
        };
        OrderServiceClient orderClient = new OrderServiceClient(new RestTemplate(), "http://order.local", INTERNAL_SECRET);
        PaymentController controller = new PaymentController(KEY_ID, KEY_SECRET, orderClient, menuClient) {
            @Override
            protected String createExternalRazorpayOrder(int amountInPaise) {
                throw new AssertionError("Should not invoke Razorpay on invalid input");
            }
        };

        CafeUserDetails user = new CafeUserDetails(10L, "owner");
        assertThat(controller.createRazorpayOrder(user, "Bearer t", Map.of("amount", 10)).getStatusCode().value())
                .isEqualTo(400);
        assertThat(controller.createRazorpayOrder(user, "Bearer t",
                Map.of("items", List.of(Map.of("menuItemId", 1, "quantity", 0)))).getStatusCode().value())
                .isEqualTo(400);
    }

    @Test
    void verifyAndPlaceRejectsBadSignatureAndForwardsIdempotencyKeyAndInternalSecret() throws Exception {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        OrderServiceClient orderClient = new OrderServiceClient(restTemplate, "http://order.local", INTERNAL_SECRET);
        MenuServiceClient menuClient = new MenuServiceClient(null, "http://menu.local");

        PaymentController controller = new PaymentController(KEY_ID, KEY_SECRET, orderClient, menuClient);
        CafeUserDetails user = new CafeUserDetails(10L, "owner");

        // Missing fields -> 400
        assertThat(controller.verifyAndPlaceOrder(user, "Bearer t", Map.of()).getStatusCode().value())
                .isEqualTo(400);

        // Invalid signature -> 400 and order-service is never called
        assertThat(controller.verifyAndPlaceOrder(user, "Bearer t", Map.of(
                "razorpayOrderId", "order_123",
                "razorpayPaymentId", "pay_456",
                "razorpaySignature", "deadbeef"
        )).getStatusCode().value()).isEqualTo(400);

        // Valid signature -> forwards Idempotency-Key and X-Internal-Payment-Secret
        String validSig = computeHmac("order_123", "pay_456");
        server.expect(requestTo("http://order.local/api/checkout"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer t"))
                .andExpect(header(OrderServiceClient.IDEMPOTENCY_KEY_HEADER, "pay_456"))
                .andExpect(header(OrderServiceClient.INTERNAL_PAYMENT_SECRET_HEADER, INTERNAL_SECRET))
                .andRespond(withSuccess("{\"orderId\":7,\"orderNumber\":3}", MediaType.APPLICATION_JSON));

        ResponseEntity<?> okResponse = controller.verifyAndPlaceOrder(user, "Bearer t", Map.of(
                "razorpayOrderId", "order_123",
                "razorpayPaymentId", "pay_456",
                "razorpaySignature", validSig,
                "customerName", "Alice",
                "items", List.of(Map.of("menuItemId", 1, "quantity", 1))
        ));

        assertThat(okResponse.getStatusCode().value()).isEqualTo(200);
        assertThat((Map<String, Object>) okResponse.getBody())
                .containsEntry("orderId", 7)
                .containsEntry("razorpayPaymentId", "pay_456");
        server.verify();
    }
}
