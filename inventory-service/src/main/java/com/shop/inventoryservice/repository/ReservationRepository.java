package com.shop.inventoryservice.repository;

import com.shop.inventoryservice.entity.Reservation;
import com.shop.inventoryservice.constant.ReservationStatus;
import org.springframework.data.domain.Pageable;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ReservationRepository extends JpaRepository<Reservation, UUID> {

    List<Reservation> findByProductIdAndStatusAndExpiresAtBefore(
            UUID productId, ReservationStatus status, Instant expiresBefore);

    List<Reservation> findByStatusAndExpiresAtBefore(
            ReservationStatus status, Instant expiresBefore, Pageable pageable);

    @Modifying(clearAutomatically = true)
    @Query(value = "DELETE FROM reservations WHERE id IN (SELECT id FROM reservations "
         + "WHERE status IN (:statuses) AND created_at < :cutoff "
         + "ORDER BY created_at LIMIT :limit FOR UPDATE SKIP LOCKED)", nativeQuery = true)
    int deleteRetentionBatch(@Param("statuses") Collection<String> statuses,
                             @Param("cutoff") Instant cutoff,
                             @Param("limit") int limit);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Reservation r WHERE r.id = :id")
    Optional<Reservation> findByIdForUpdate(@Param("id") UUID id);

    long countByProductIdAndStatusIn(UUID productId, List<ReservationStatus> statuses);

    Optional<Reservation> findByIdempotencyKey(String idempotencyKey);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Reservation r SET r.status = :expired, r.version = r.version + 1 "
         + "WHERE r.id = :id AND r.status = :pending")
    int claimForExpiry(@Param("id") UUID id,
                        @Param("pending") ReservationStatus pending,
                        @Param("expired") ReservationStatus expired);
}
