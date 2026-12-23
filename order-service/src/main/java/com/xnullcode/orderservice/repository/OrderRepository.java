package com.xnullcode.orderservice.repository;

import com.xnullcode.orderservice.entity.Order;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface OrderRepository extends JpaRepository<Order, Long> {
    List<Order> findAllByOwnerIdOrderByTimestampDesc(Long ownerId);

    Optional<Order> findByIdempotencyKey(String idempotencyKey);

    Optional<Order> findByRazorpayPaymentId(String razorpayPaymentId);

    @Query(value = """
            INSERT INTO owner_order_counters (owner_id, last_number)
            VALUES (:ownerId, 1)
            ON CONFLICT (owner_id)
            DO UPDATE SET last_number = owner_order_counters.last_number + 1
            RETURNING last_number
            """, nativeQuery = true)
    Long nextOrderNumber(@Param("ownerId") Long ownerId);
}
