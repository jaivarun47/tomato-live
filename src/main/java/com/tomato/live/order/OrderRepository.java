package com.tomato.live.order;

import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

interface OrderRepository extends Repository<CustomerOrder, UUID> {

    Optional<CustomerOrder> findById(UUID id);

    Optional<CustomerOrder> findByCustomerIdAndIdempotencyKey(UUID customerId, String key);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from CustomerOrder o where o.id = :id")
    Optional<CustomerOrder> findByIdForUpdate(@Param("id") UUID id);

    @Modifying
    @Query(value = """
            INSERT INTO tomato.orders
                (id, customer_id, restaurant_id, total, delivery_lat, delivery_lng, status, idempotency_key)
            VALUES (:id, :customerId, :restaurantId, :total, :lat, :lng, 'PLACED', :key)
            ON CONFLICT (customer_id, idempotency_key) DO NOTHING
            """, nativeQuery = true)
    int insertIfNew(@Param("id") UUID id, @Param("customerId") UUID customerId,
                    @Param("restaurantId") UUID restaurantId, @Param("total") BigDecimal total,
                    @Param("lat") BigDecimal lat, @Param("lng") BigDecimal lng, @Param("key") String key);
}
