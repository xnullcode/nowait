package com.xnullcode.paymentservice.controller;

import com.razorpay.RazorpayClient;
import com.razorpay.RazorpayException;
import com.xnullcode.paymentservice.security.CafeUserDetails;
import com.xnullcode.paymentservice.service.MenuServiceClient;
import com.xnullcode.paymentservice.service.OrderServiceClient;
import jakarta.annotation.PostConstruct;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.HttpStatusCodeException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

@RestController
@RequestMapping("/api/payment")
public class PaymentController {

    private final String keyId;
    private final String keySecret;
    private final OrderServiceClient orderServiceClient;
    private final MenuServiceClient menuServiceClient;

    private RazorpayClient razorpayClient;

    @Autowired
    public PaymentController(
            @Value("${razorpay.key.id}") String keyId,
            @Value("${razorpay.key.secret}") String keySecret,
            OrderServiceClient orderServiceClient,
            MenuServiceClient menuServiceClient) {
        this.keyId = keyId;
        this.keySecret = keySecret;
        this.orderServiceClient = orderServiceClient;
        this.menuServiceClient = menuServiceClient;
    }

    @PostConstruct
    public void init() throws RazorpayException {
        if (this.razorpayClient == null) {
            this.razorpayClient = new RazorpayClient(keyId, keySecret);
        }
    }

    protected String createExternalRazorpayOrder(int amountInPaise) throws RazorpayException {
        JSONObject orderRequest = new JSONObject();
        orderRequest.put("amount", amountInPaise);
        orderRequest.put("currency", "INR");
        orderRequest.put("receipt", "rcpt_" + System.currentTimeMillis());

        com.razorpay.Order rzpOrder = razorpayClient.orders.create(orderRequest);
        return rzpOrder.get("id").toString();
    }

    private BigDecimal computeServerTotal(List<?> rawItems, List<MenuServiceClient.MenuItemInfo> menu, Long ownerId) {
        Map<Long, MenuServiceClient.MenuItemInfo> menuById = new HashMap<>();
        for (MenuServiceClient.MenuItemInfo info : menu) {
            if (info != null && info.id != null && ownerId.equals(info.ownerId)) {
                menuById.put(info.id, info);
            }
        }

        Map<Long, Integer> mergedItems = new TreeMap<>();
        for (Object rawEntry : rawItems) {
            if (!(rawEntry instanceof Map<?, ?> itemMap)) {
                throw new IllegalArgumentException("Invalid item entry");
            }
            Object idObj = itemMap.get("menuItemId");
            Object qtyObj = itemMap.get("quantity");
            if (idObj == null || qtyObj == null) {
                throw new IllegalArgumentException("Each item requires menuItemId and quantity");
            }
            long menuItemId = Long.parseLong(idObj.toString());
            int quantity = Integer.parseInt(qtyObj.toString());
            if (quantity <= 0) {
                throw new IllegalArgumentException("Quantity must be greater than 0");
            }
            mergedItems.merge(menuItemId, quantity, Integer::sum);
        }

        BigDecimal total = BigDecimal.ZERO;
        for (Map.Entry<Long, Integer> entry : mergedItems.entrySet()) {
            MenuServiceClient.MenuItemInfo info = menuById.get(entry.getKey());
            if (info == null || info.price == null || info.price.signum() < 0) {
                throw new IllegalArgumentException("Invalid menu item ID: " + entry.getKey());
            }
            total = total.add(info.price.multiply(BigDecimal.valueOf(entry.getValue())));
        }
        return total;
    }

    @PostMapping("/create-order")
    public ResponseEntity<?> createRazorpayOrder(
            @AuthenticationPrincipal CafeUserDetails userDetails,
            @RequestHeader("Authorization") String token,
            @RequestBody Map<String, Object> body) {

        if (body == null || !(body.get("items") instanceof List<?> rawItems) || rawItems.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Order items are required"));
        }

        try {
            // Always recompute amount server-side from authoritative menu-service prices.
            List<MenuServiceClient.MenuItemInfo> menu = menuServiceClient.getMenu(token);
            BigDecimal totalInRupees = computeServerTotal(rawItems, menu, userDetails.getId());
            int amountInPaise = totalInRupees
                    .multiply(BigDecimal.valueOf(100))
                    .setScale(0, RoundingMode.HALF_UP)
                    .intValueExact();
            if (amountInPaise <= 0) {
                return ResponseEntity.badRequest().body(Map.of("error", "Order total must be greater than 0"));
            }

            String razorpayOrderId = createExternalRazorpayOrder(amountInPaise);
            return ResponseEntity.ok(Map.of(
                "razorpayOrderId", razorpayOrderId,
                "amount", amountInPaise,
                "currency", "INR",
                "keyId", keyId
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (ArithmeticException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid order total"));
        } catch (RazorpayException e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Failed to create payment order: " + e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("error", "Failed to fetch menu prices: " + e.getMessage()));
        }
    }

    @PostMapping("/verify-and-place")
    public ResponseEntity<?> verifyAndPlaceOrder(
            @AuthenticationPrincipal CafeUserDetails userDetails,
            @RequestHeader("Authorization") String token,
            @RequestBody Map<String, Object> body) {

        String razorpayOrderId = body != null && body.get("razorpayOrderId") instanceof String s ? s.trim() : null;
        String razorpayPaymentId = body != null && body.get("razorpayPaymentId") instanceof String s ? s.trim() : null;
        String razorpaySignature = body != null && body.get("razorpaySignature") instanceof String s ? s.trim() : null;

        if (razorpayOrderId == null || razorpayOrderId.isEmpty()
                || razorpayPaymentId == null || razorpayPaymentId.isEmpty()
                || razorpaySignature == null || razorpaySignature.isEmpty()) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "razorpayOrderId, razorpayPaymentId, and razorpaySignature are required"));
        }

        try {
            String payload = razorpayOrderId + "|" + razorpayPaymentId;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keySecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] hash = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            String computedSignature = HexFormat.of().formatHex(hash);

            if (!MessageDigest.isEqual(
                    computedSignature.getBytes(StandardCharsets.UTF_8),
                    razorpaySignature.getBytes(StandardCharsets.UTF_8))) {
                return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                        .body(Map.of("error", "Payment verification failed: invalid signature"));
            }
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Signature verification error: " + e.getMessage()));
        }

        // Signature valid — forward with deterministic Idempotency-Key derived from razorpayPaymentId
        try {
            Map<String, Object> forwardPayload = new HashMap<>(body);
            forwardPayload.put("paymentMode", "ONLINE");
            forwardPayload.put("razorpayPaymentId", razorpayPaymentId);

            ResponseEntity<Map> response = orderServiceClient.placeOrder(forwardPayload, token, razorpayPaymentId);

            if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
                Map<String, Object> responseBody = new HashMap<>(response.getBody());
                responseBody.put("razorpayPaymentId", razorpayPaymentId);
                return ResponseEntity.ok(responseBody);
            }
            return ResponseEntity.status(response.getStatusCode())
                    .body(Map.of("error", "Failed to place order via order-service"));
        } catch (HttpStatusCodeException e) {
            return ResponseEntity.status(e.getStatusCode())
                    .body(Map.of("error", "Order placement failed: " + e.getResponseBodyAsString()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Order placement failed: " + e.getMessage()));
        }
    }
}
