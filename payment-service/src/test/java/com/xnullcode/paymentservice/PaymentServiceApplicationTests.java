package com.xnullcode.paymentservice;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.security.KeyPairGenerator;
import java.util.Base64;

@SpringBootTest
class PaymentServiceApplicationTests {

    @DynamicPropertySource
    static void registerTestProperties(DynamicPropertyRegistry registry) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        String publicKeyBase64 = Base64.getEncoder().encodeToString(generator.generateKeyPair().getPublic().getEncoded());
        registry.add("jwt.public-key", () -> "-----BEGIN PUBLIC KEY-----" + publicKeyBase64 + "-----END PUBLIC KEY-----");
        registry.add("razorpay.key.id", () -> "unit_test_key_id");
        registry.add("razorpay.key.secret", () -> "unit_test_key_secret");
        registry.add("internal.payment.secret", () -> "unit_test_internal_secret");
    }

    @Test
    void contextLoads() {
    }
}
