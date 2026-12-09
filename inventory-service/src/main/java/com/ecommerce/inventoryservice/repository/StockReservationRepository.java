package com.ecommerce.inventoryservice.repository;

import com.ecommerce.inventoryservice.domain.ReservationStatus;
import com.ecommerce.inventoryservice.domain.StockReservation;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface StockReservationRepository extends JpaRepository<StockReservation, UUID> {
    List<StockReservation> findAllByOrderId(String orderId);

    List<StockReservation> findAllByOrderIdAndStatus(String orderId, ReservationStatus status);

    boolean existsByOrderIdAndStatus(String orderId, ReservationStatus status);

    /**
     * Захват блокировки на уровне PostgreSQL по orderId до конца транзакции.
     * Контролируем конкурирование reserveStock/releaseStock/commitStock для одного заказа.
     * Использование SELECT 1 FROM..., чтобы Hibernate корректно получил int
     */
    @Query(value = "SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(:orderId, 0))", nativeQuery = true)
    Integer lockByOrderId(@Param("orderId") String orderId);
}
