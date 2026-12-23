package com.xnullcode.paymentservice.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.util.Map;

@Service
public class OrderServiceClient {

    public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    public static final String INTERNAL_PAYMENT_SECRET_HEADER = "X-Internal-Payment-Secret";

    private final RestTemplate restTemplate;
    private final String orderServiceUrl;
    private final String internalPaymentSecret;

    public OrderServiceClient(
            RestTemplate restTemplate,
            @Value("${order.service.url:http://localhost:8083}") String orderServiceUrl,
            @Value("${internal.payment.secret}") String internalPaymentSecret) {
        if (internalPaymentSecret == null || internalPaymentSecret.isBlank()) {
            throw new IllegalStateException("INTERNAL_PAYMENT_SECRET environment variable (internal.payment.secret) is required");
        }
        this.restTemplate = restTemplate;
        this.orderServiceUrl = orderServiceUrl;
        this.internalPaymentSecret = internalPaymentSecret;
    }

    public ResponseEntity<Map> placeOrder(Map<String, Object> orderPayload, String token, String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(IDEMPOTENCY_KEY_HEADER, idempotencyKey);
        headers.set(INTERNAL_PAYMENT_SECRET_HEADER, internalPaymentSecret);

        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(orderPayload, headers);

        return restTemplate.exchange(
                orderServiceUrl + "/api/checkout",
                HttpMethod.POST,
                entity,
                Map.class
        );
    }
}
