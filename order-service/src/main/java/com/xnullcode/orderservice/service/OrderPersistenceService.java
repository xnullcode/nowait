package com.xnullcode.orderservice.service;

import com.xnullcode.orderservice.entity.Order;
import com.xnullcode.orderservice.repository.OrderRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderPersistenceService {

    private final OrderRepository orderRepository;

    public OrderPersistenceService(OrderRepository orderRepository) {
        this.orderRepository = orderRepository;
    }

    // Runs strictly for the DB write so no JDBC connection is held across HTTP calls to menu-service.
    @Transactional
    public Order saveWithNextOrderNumber(Order order) {
        Long nextNumber = orderRepository.nextOrderNumber(order.getOwnerId());
        order.setOrderNumber(nextNumber);
        return orderRepository.saveAndFlush(order);
    }
}
