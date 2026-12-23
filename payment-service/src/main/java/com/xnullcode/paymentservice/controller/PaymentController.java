package com.xnullcode.paymentservice.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.razorpay.RazorpayClient;
import com.razorpay.RazorpayException;
import com.xnullcode.paymentservice.entity.PaymentIntent;
import com.xnullcode.paymentservice.repository.PaymentIntentRepository;
import com.xnullcode.paymentservice.security.CafeUserDetails;
import com.xnullcode.paymentservice.service.MenuServiceClient;
import com.xnullcode.paymentservice.service.OrderServiceClient;
import jakarta.annotation.PostConstruct;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

@RestController
@RequestMapping("/api/payment")
public class PaymentController {

    private static final Logger log = LoggerFactory.getLogger(PaymentController.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final String keyId;
    private final String keySecret;
    private final OrderServiceClient orderServiceClient;
    private final MenuServiceClient menuServiceClient;
    private final PaymentIntentRepository paymentIntentRepository;

    private RazorpayClient razorpayClient;

    @Autowired
    public PaymentController(
            @Value("${razorpay.key.id}") String keyId,
            @Value("${razorpay.key.secret}") String keySecret,
            OrderServiceClient orderServiceClient,
            MenuServiceClient menuServiceClient,
            PaymentIntentRepository paymentIntentRepository) {
        this.keyId = keyId;
        this.keySecret = keySecret;
        this.orderServiceClient = orderServiceClient;
        this.menuServiceClient = menuServiceClient;
        this.paymentIntentRepository = paymentIntentRepository;
    }

    @PostConstruct
    public void init() throws RazorpayException {
        if (keyId == null || keyId.isBlank() || keySecret == null || keySecret.isBlank()) {
            throw new IllegalStateException("RAZORPAY_KEY_ID and RAZORPAY_KEY_SECRET must be configured");
        }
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

    protected boolean refundExternalPayment(String razorpayPaymentId, int amountInPaise) {
        try {
            JSONObject refundRequest = new JSONObject();
            refundRequest.put("amount", amountInPaise);
            razorpayClient.payments.refund(razorpayPaymentId, refundRequest);
            return true;
        } catch (Exception e) {
            log.error("Automatic refund failed for paymentId={} amountInPaise={}: {}",
                    razorpayPaymentId, amountInPaise, e.getMessage(), e);
            return false;
        }
    }

    private record ValidatedOrder(Map<Long, Integer> mergedItems, BigDecimal totalInRupees) {}

    private static class InsufficientStockException extends RuntimeException {
        InsufficientStockException(String message) {
            super(message);
        }
    }

    private ValidatedOrder validateAndPriceItems(List<?> rawItems, List<MenuServiceClient.MenuItemInfo> menu, Long ownerId) {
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
            if (info.stock != null && info.stock < entry.getValue()) {
                throw new InsufficientStockException("Insufficient stock for menu item ID: " + entry.getKey());
            }
            total = total.add(info.price.multiply(BigDecimal.valueOf(entry.getValue())));
        }
        return new ValidatedOrder(mergedItems, total);
    }

    private String serializeCanonicalItems(Map<Long, Integer> mergedItems) throws Exception {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map.Entry<Long, Integer> entry : mergedItems.entrySet()) {
            list.add(Map.of("menuItemId", entry.getKey(), "quantity", entry.getValue()));
        }
        return OBJECT_MAPPER.writeValueAsString(list);
    }

    private List<Map<String, Object>> deserializeCanonicalItems(String itemsJson) throws Exception {
        return OBJECT_MAPPER.readValue(itemsJson, new TypeReference<>() {});
    }

    @PostMapping("/create-order")
    public ResponseEntity<?> createRazorpayOrder(
            @AuthenticationPrincipal CafeUserDetails userDetails,
            @RequestHeader("Authorization") String token,
            @RequestBody Map<String, Object> body) {

        if (userDetails == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Unauthorized"));
        }
        if (body == null || !(body.get("items") instanceof List<?> rawItems) || rawItems.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Order items are required"));
        }

        try {
            // Recompute total server-side and check stock availability before charging the customer.
            List<MenuServiceClient.MenuItemInfo> menu = menuServiceClient.getMenu(token);
            ValidatedOrder validated = validateAndPriceItems(rawItems, menu, userDetails.getId());
            int amountInPaise = validated.totalInRupees()
                    .multiply(BigDecimal.valueOf(100))
                    .setScale(0, RoundingMode.HALF_UP)
                    .intValueExact();
            if (amountInPaise <= 0) {
                return ResponseEntity.badRequest().body(Map.of("error", "Order total must be greater than 0"));
            }

            String razorpayOrderId = createExternalRazorpayOrder(amountInPaise);

            // Bind the razorpayOrderId to the canonical items & server-computed total.
            PaymentIntent intent = new PaymentIntent();
            intent.setRazorpayOrderId(razorpayOrderId);
            intent.setOwnerId(userDetails.getId());
            if (body.get("customerName") instanceof String name && !name.isBlank()) {
                intent.setCustomerName(name.trim());
            }
            intent.setItemsJson(serializeCanonicalItems(validated.mergedItems()));
            intent.setTotalAmount(validated.totalInRupees().setScale(2, RoundingMode.HALF_UP));
            intent.setAmountInPaise(amountInPaise);
            intent.setCurrency("INR");
            intent.setStatus("CREATED");
            paymentIntentRepository.save(intent);

            return ResponseEntity.ok(Map.of(
                "razorpayOrderId", razorpayOrderId,
                "amount", amountInPaise,
                "currency", "INR",
                "keyId", keyId
            ));
        } catch (InsufficientStockException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (ArithmeticException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid order total"));
        } catch (RazorpayException e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Failed to create payment order: " + e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("error", "Failed to prepare payment order: " + e.getMessage()));
        }
    }

    @PostMapping("/verify-and-place")
    public ResponseEntity<?> verifyAndPlaceOrder(
            @AuthenticationPrincipal CafeUserDetails userDetails,
            @RequestHeader("Authorization") String token,
            @RequestBody Map<String, Object> body) {

        if (userDetails == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Unauthorized"));
        }

        String razorpayOrderId = body != null && body.get("razorpayOrderId") instanceof String s ? s.trim() : null;
        String razorpayPaymentId = body != null && body.get("razorpayPaymentId") instanceof String s ? s.trim() : null;
        String razorpaySignature = body != null && body.get("razorpaySignature") instanceof String s ? s.trim() : null;

        if (razorpayOrderId == null || razorpayOrderId.isEmpty()
                || razorpayPaymentId == null || razorpayPaymentId.isEmpty()
                || razorpaySignature == null || razorpaySignature.isEmpty()) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "razorpayOrderId, razorpayPaymentId, and razorpaySignature are required"));
        }

        Optional<PaymentIntent> intentOpt = paymentIntentRepository.findByRazorpayOrderId(razorpayOrderId);
        if (intentOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "Unknown payment order"));
        }

        PaymentIntent intent = intentOpt.get();
        if (!userDetails.getId().equals(intent.getOwnerId())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("error", "Unauthorized payment order"));
        }

        try {
            String payload = intent.getRazorpayOrderId() + "|" + razorpayPaymentId;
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

        if ("COMPLETED".equals(intent.getStatus()) && razorpayPaymentId.equals(intent.getRazorpayPaymentId())) {
            Map<String, Object> existing = new HashMap<>();
            existing.put("orderId", intent.getOrderId());
            existing.put("orderNumber", intent.getOrderNumber());
            existing.put("razorpayPaymentId", razorpayPaymentId);
            existing.put("duplicate", true);
            return ResponseEntity.ok(existing);
        }

        if (intent.getRazorpayPaymentId() != null && !razorpayPaymentId.equals(intent.getRazorpayPaymentId())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "Payment order is already bound to a different payment ID"));
        }

        // Always place the order using the stored items bound to this razorpayOrderId (prevents item swapping).
        try {
            List<Map<String, Object>> storedItems = deserializeCanonicalItems(intent.getItemsJson());
            String customerName = body.get("customerName") instanceof String s && !s.isBlank()
                    ? s.trim()
                    : (intent.getCustomerName() != null ? intent.getCustomerName() : "Customer");

            Map<String, Object> forwardPayload = new HashMap<>();
            forwardPayload.put("customerName", customerName);
            forwardPayload.put("items", storedItems);
            forwardPayload.put("paymentMode", "ONLINE");
            forwardPayload.put("razorpayPaymentId", razorpayPaymentId);

            ResponseEntity<Map> response = orderServiceClient.placeOrder(forwardPayload, token, razorpayPaymentId);

            if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
                Map<String, Object> responseBody = new HashMap<>(response.getBody());
                responseBody.put("razorpayPaymentId", razorpayPaymentId);

                intent.setRazorpayPaymentId(razorpayPaymentId);
                if (responseBody.get("orderId") instanceof Number n) {
                    intent.setOrderId(n.longValue());
                }
                if (responseBody.get("orderNumber") instanceof Number n) {
                    intent.setOrderNumber(n.longValue());
                }
                intent.setStatus("COMPLETED");
                paymentIntentRepository.save(intent);

                return ResponseEntity.ok(responseBody);
            }

            return handlePostCaptureFailure(intent, razorpayPaymentId, response.getStatusCode().value(),
                    "Failed to place order via order-service");
        } catch (HttpStatusCodeException e) {
            return handlePostCaptureFailure(intent, razorpayPaymentId, e.getStatusCode().value(),
                    "Order placement failed: " + e.getResponseBodyAsString());
        } catch (Exception e) {
            return handlePostCaptureFailure(intent, razorpayPaymentId, HttpStatus.INTERNAL_SERVER_ERROR.value(),
                    "Order placement failed: " + e.getMessage());
        }
    }

    private ResponseEntity<?> handlePostCaptureFailure(
            PaymentIntent intent, String razorpayPaymentId, int statusCode, String message) {
        intent.setRazorpayPaymentId(razorpayPaymentId);
        boolean refunded = refundExternalPayment(razorpayPaymentId, intent.getAmountInPaise());
        intent.setStatus(refunded ? "REFUNDED" : "REFUND_REQUIRED");
        paymentIntentRepository.save(intent);

        if (!refunded) {
            log.error("RECONCILIATION REQUIRED: razorpayOrderId={} razorpayPaymentId={} ownerId={} amountInPaise={}",
                    intent.getRazorpayOrderId(), razorpayPaymentId, intent.getOwnerId(), intent.getAmountInPaise());
        }

        return ResponseEntity.status(statusCode).body(Map.of(
                "error", message,
                "refundStatus", intent.getStatus(),
                "razorpayPaymentId", razorpayPaymentId
        ));
    }
}
