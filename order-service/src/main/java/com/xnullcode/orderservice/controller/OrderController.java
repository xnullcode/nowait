package com.xnullcode.orderservice.controller;

import com.xnullcode.orderservice.dto.OrderItemRequest;
import com.xnullcode.orderservice.dto.OrderRequest;
import com.xnullcode.orderservice.entity.Order;
import com.xnullcode.orderservice.entity.OrderItem;
import com.xnullcode.orderservice.repository.OrderRepository;
import com.xnullcode.orderservice.security.CafeUserDetails;
import com.xnullcode.orderservice.service.MenuServiceClient;
import com.xnullcode.orderservice.service.OrderPersistenceService;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.HttpClientErrorException;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

@RestController
@RequestMapping("/api")
public class OrderController {

    public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    public static final String INTERNAL_PAYMENT_SECRET_HEADER = "X-Internal-Payment-Secret";

    private static final Logger log = LoggerFactory.getLogger(OrderController.class);
    private static final Map<String, Set<String>> ALLOWED_STATUS_TRANSITIONS = Map.of(
            "PENDING", Set.of("PREPARING"),
            "PREPARING", Set.of("FINISHED"),
            "FINISHED", Set.of("COMPLETED"),
            "COMPLETED", Set.of()
    );

    private final OrderRepository orderRepository;
    private final MenuServiceClient menuServiceClient;
    private final OrderPersistenceService orderPersistenceService;
    private final String internalPaymentSecret;

    public OrderController(OrderRepository orderRepository,
                           MenuServiceClient menuServiceClient,
                           OrderPersistenceService orderPersistenceService,
                           @Value("${internal.payment.secret}") String internalPaymentSecret) {
        if (internalPaymentSecret == null || internalPaymentSecret.isBlank()) {
            throw new IllegalStateException("INTERNAL_PAYMENT_SECRET environment variable (internal.payment.secret) is required");
        }
        this.orderRepository = orderRepository;
        this.menuServiceClient = menuServiceClient;
        this.orderPersistenceService = orderPersistenceService;
        this.internalPaymentSecret = internalPaymentSecret;
    }

    private boolean isVerifiedInternalPayment(String providedSecret) {
        if (internalPaymentSecret == null || internalPaymentSecret.isBlank()
                || providedSecret == null || providedSecret.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(
                internalPaymentSecret.getBytes(StandardCharsets.UTF_8),
                providedSecret.getBytes(StandardCharsets.UTF_8)
        );
    }

    private Map<String, Object> buildOrderResponse(Order order, boolean duplicate) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("orderId", order.getId());
        response.put("orderNumber", order.getOrderNumber());
        response.put("message", "Order placed successfully!");
        if (order.getRazorpayPaymentId() != null) {
            response.put("razorpayPaymentId", order.getRazorpayPaymentId());
        }
        if (duplicate) {
            response.put("duplicate", true);
        }
        return response;
    }

    private Optional<Order> findExistingOrder(String idempotencyKey, String razorpayPaymentId) {
        if (idempotencyKey != null) {
            Optional<Order> byKey = orderRepository.findByIdempotencyKey(idempotencyKey);
            if (byKey.isPresent()) {
                return byKey;
            }
        }
        if (razorpayPaymentId != null) {
            return orderRepository.findByRazorpayPaymentId(razorpayPaymentId);
        }
        return Optional.empty();
    }

    private ResponseEntity<?> handleExistingOrder(Order existing, Long ownerId) {
        if (!existing.getOwnerId().equals(ownerId)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body("Idempotency-Key already used");
        }
        return ResponseEntity.ok(buildOrderResponse(existing, true));
    }

    private void compensateDeductions(List<Map.Entry<Long, Integer>> deducted, String token) {
        for (int i = deducted.size() - 1; i >= 0; i--) {
            Map.Entry<Long, Integer> entry = deducted.get(i);
            try {
                menuServiceClient.restoreStock(entry.getKey(), entry.getValue(), token);
            } catch (Exception ex) {
                log.error("CRITICAL: Failed to compensate stock deduction for menuItemId={} quantity={}: {}",
                        entry.getKey(), entry.getValue(), ex.getMessage(), ex);
            }
        }
    }

    private ResponseEntity<?> createOrderInternal(
            CafeUserDetails userDetails,
            String token,
            String rawIdempotencyKey,
            String providedInternalSecret,
            OrderRequest request,
            boolean requireIdempotencyKey) {

        String idempotencyKey = (rawIdempotencyKey != null && !rawIdempotencyKey.isBlank())
                ? rawIdempotencyKey.trim()
                : null;
        if (requireIdempotencyKey && idempotencyKey == null) {
            return ResponseEntity.badRequest().body("Idempotency-Key header is required");
        }

        boolean verifiedOnlinePayment = isVerifiedInternalPayment(providedInternalSecret);
        String razorpayPaymentId = null;
        if (verifiedOnlinePayment && request.getRazorpayPaymentId() != null && !request.getRazorpayPaymentId().isBlank()) {
            razorpayPaymentId = request.getRazorpayPaymentId().trim();
        }

        Optional<Order> existingBeforeDeduct = findExistingOrder(idempotencyKey, razorpayPaymentId);
        if (existingBeforeDeduct.isPresent()) {
            return handleExistingOrder(existingBeforeDeduct.get(), userDetails.getId());
        }

        // Merge duplicate menuItemId entries and sort deterministically by menuItemId.
        TreeMap<Long, Integer> mergedItems = new TreeMap<>();
        for (OrderItemRequest itemReq : request.getItems()) {
            if (itemReq == null || itemReq.getMenuItemId() == null
                    || itemReq.getQuantity() == null || itemReq.getQuantity() <= 0) {
                return ResponseEntity.badRequest().body("Each item must have a valid menuItemId and quantity > 0");
            }
            mergedItems.merge(itemReq.getMenuItemId(), itemReq.getQuantity(), Integer::sum);
        }

        Order order = new Order();
        order.setOwnerId(userDetails.getId());
        order.setCustomerName(request.getCustomerName());
        if (verifiedOnlinePayment) {
            order.setPaymentMode("ONLINE");
            order.setPaymentVerified(true);
            order.setRazorpayPaymentId(razorpayPaymentId);
        } else {
            // Never trust client-supplied paymentMode="ONLINE" to mark an order verified.
            order.setPaymentMode(request.getPaymentMode() != null && "ONLINE".equalsIgnoreCase(request.getPaymentMode())
                    ? "ONLINE"
                    : "CASH");
            order.setPaymentVerified(false);
        }
        order.setIdempotencyKey(idempotencyKey);

        List<Map.Entry<Long, Integer>> deducted = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;

        try {
            for (Map.Entry<Long, Integer> entry : mergedItems.entrySet()) {
                Long menuItemId = entry.getKey();
                Integer quantity = entry.getValue();

                MenuServiceClient.MenuItemInfo menuItem =
                        menuServiceClient.getMenuItemAndDeductStock(menuItemId, quantity, token);
                deducted.add(new AbstractMap.SimpleImmutableEntry<>(menuItemId, quantity));

                if (menuItem == null || menuItem.ownerId == null || !menuItem.ownerId.equals(userDetails.getId())) {
                    throw new IllegalArgumentException("Invalid menu item ID or unauthorized: " + menuItemId);
                }

                OrderItem orderItem = new OrderItem();
                orderItem.setMenuItemId(menuItem.id);
                orderItem.setProductName(menuItem.name);
                orderItem.setQuantity(quantity);
                orderItem.setPriceAtTimeOfOrder(menuItem.price);

                BigDecimal itemTotal = menuItem.price.multiply(BigDecimal.valueOf(quantity));
                total = total.add(itemTotal);

                order.addItem(orderItem);
            }

            order.setTotalPrice(total);
            Order savedOrder = orderPersistenceService.saveWithNextOrderNumber(order);
            return ResponseEntity.ok(buildOrderResponse(savedOrder, false));
        } catch (DataIntegrityViolationException e) {
            compensateDeductions(deducted, token);
            Optional<Order> winner = findExistingOrder(idempotencyKey, razorpayPaymentId);
            if (winner.isPresent()) {
                return handleExistingOrder(winner.get(), userDetails.getId());
            }
            log.error("Order constraint violation without matching existing idempotent order: {}", e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.CONFLICT).body("Order conflict; please retry");
        } catch (HttpClientErrorException.Conflict e) {
            compensateDeductions(deducted, token);
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body("Insufficient stock: " + e.getResponseBodyAsString());
        } catch (Exception e) {
            compensateDeductions(deducted, token);
            return ResponseEntity.badRequest()
                    .body("Error validating stock or saving order: " + e.getMessage());
        }
    }

    @PostMapping("/orders")
    public ResponseEntity<?> placeOrder(
            @AuthenticationPrincipal CafeUserDetails userDetails,
            @RequestHeader("Authorization") String token,
            @RequestHeader(value = IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestHeader(value = INTERNAL_PAYMENT_SECRET_HEADER, required = false) String internalSecret,
            @Valid @RequestBody OrderRequest request) {
        return createOrderInternal(userDetails, token, idempotencyKey, internalSecret, request, false);
    }

    @PostMapping("/checkout")
    public ResponseEntity<?> checkout(
            @AuthenticationPrincipal CafeUserDetails userDetails,
            @RequestHeader("Authorization") String token,
            @RequestHeader(value = IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestHeader(value = INTERNAL_PAYMENT_SECRET_HEADER, required = false) String internalSecret,
            @Valid @RequestBody OrderRequest request) {
        return createOrderInternal(userDetails, token, idempotencyKey, internalSecret, request, true);
    }

    @GetMapping("/orders")
    public ResponseEntity<List<Order>> getOrders(@AuthenticationPrincipal CafeUserDetails userDetails) {
        return ResponseEntity.ok(orderRepository.findAllByOwnerIdOrderByTimestampDesc(userDetails.getId()));
    }

    @PatchMapping("/orders/{id}/status")
    public ResponseEntity<?> updateOrderStatus(
            @AuthenticationPrincipal CafeUserDetails userDetails,
            @PathVariable Long id,
            @RequestBody Map<String, String> statusUpdate) {

        Optional<Order> orderOpt = orderRepository.findById(id);
        if (orderOpt.isEmpty() || !orderOpt.get().getOwnerId().equals(userDetails.getId())) {
            return ResponseEntity.status(403).body("Unauthorized or not found");
        }

        String rawStatus = statusUpdate != null ? statusUpdate.get("status") : null;
        if (rawStatus == null || rawStatus.isBlank()) {
            return ResponseEntity.badRequest().body("Status is required");
        }

        String newStatus = rawStatus.trim().toUpperCase();
        if (!ALLOWED_STATUS_TRANSITIONS.containsKey(newStatus)) {
            return ResponseEntity.badRequest().body("Invalid order status: " + newStatus);
        }

        Order order = orderOpt.get();
        String currentStatus = order.getStatus() != null ? order.getStatus().trim().toUpperCase() : "PENDING";
        Set<String> allowedNext = ALLOWED_STATUS_TRANSITIONS.getOrDefault(currentStatus, Set.of());
        if (!allowedNext.contains(newStatus)) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body("Invalid status transition from " + currentStatus + " to " + newStatus);
        }

        order.setStatus(newStatus);
        orderRepository.save(order);

        return ResponseEntity.ok(order);
    }

    @PatchMapping("/orders/{id}/verify-payment")
    public ResponseEntity<?> verifyPayment(
            @AuthenticationPrincipal CafeUserDetails userDetails,
            @PathVariable Long id) {

        Optional<Order> orderOpt = orderRepository.findById(id);
        if (orderOpt.isEmpty() || !orderOpt.get().getOwnerId().equals(userDetails.getId())) {
            return ResponseEntity.status(403).body("Unauthorized or not found");
        }

        Order order = orderOpt.get();
        order.setPaymentVerified(true);
        orderRepository.save(order);

        return ResponseEntity.ok(order);
    }
}
