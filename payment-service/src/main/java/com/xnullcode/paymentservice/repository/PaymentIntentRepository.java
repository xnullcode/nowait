package com.xnullcode.paymentservice.repository;

import com.xnullcode.paymentservice.entity.PaymentIntent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface PaymentIntentRepository extends JpaRepository<PaymentIntent, Long> {
    Optional<PaymentIntent> findByRazorpayOrderId(String razorpayOrderId);
}
