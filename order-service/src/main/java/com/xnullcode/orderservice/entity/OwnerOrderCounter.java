package com.xnullcode.orderservice.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "owner_order_counters")
public class OwnerOrderCounter {

    @Id
    @Column(name = "owner_id")
    private Long ownerId;

    @Column(name = "last_number", nullable = false)
    private Long lastNumber;

    public OwnerOrderCounter() {}

    public OwnerOrderCounter(Long ownerId, Long lastNumber) {
        this.ownerId = ownerId;
        this.lastNumber = lastNumber;
    }

    public Long getOwnerId() { return ownerId; }
    public void setOwnerId(Long ownerId) { this.ownerId = ownerId; }

    public Long getLastNumber() { return lastNumber; }
    public void setLastNumber(Long lastNumber) { this.lastNumber = lastNumber; }
}
