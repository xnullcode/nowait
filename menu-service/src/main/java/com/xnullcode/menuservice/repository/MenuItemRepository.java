package com.xnullcode.menuservice.repository;

import com.xnullcode.menuservice.entity.MenuItem;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface MenuItemRepository extends JpaRepository<MenuItem, Long> {
    List<MenuItem> findByOwnerId(Long ownerId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE MenuItem m SET m.stock = m.stock - :qty WHERE m.id = :id AND m.ownerId = :ownerId AND m.stock >= :qty")
    int deductStockIfAvailable(@Param("id") Long id, @Param("ownerId") Long ownerId, @Param("qty") Integer qty);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE MenuItem m SET m.stock = m.stock + :qty WHERE m.id = :id AND m.ownerId = :ownerId")
    int restoreStock(@Param("id") Long id, @Param("ownerId") Long ownerId, @Param("qty") Integer qty);
}
