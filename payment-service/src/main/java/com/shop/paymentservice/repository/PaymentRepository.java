package com.shop.paymentservice.repository;

import com.shop.paymentservice.constant.PaymentStatus;
import com.shop.paymentservice.entity.Payment;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.time.Instant;
import java.util.UUID;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    Optional<Payment> findById(UUID id);

    Optional<Payment> findByIdempotencyKey(String idempotencyKey);

    Optional<Payment> findByIdempotencyKeyAndUserId(String idempotencyKey, UUID userId);

    Page<Payment> findAllByOrderByCreatedAtDesc(Pageable pageable);

    Page<Payment> findAllByOrderIdOrderByCreatedAtDesc(UUID orderId, Pageable pageable);

    Optional<Payment> findFirstByOrderIdAndStatusOrderByCreatedAtDesc(UUID orderId, PaymentStatus status);

    boolean existsByOrderId(UUID orderId);

    Optional<Payment> findFirstByOrderIdAndStatusInOrderByCreatedAtDesc(UUID orderId, Collection<PaymentStatus> statuses);

    @Query(value = "SELECT count(*) FROM (SELECT pg_advisory_xact_lock(hashtext(:key))) AS order_lock", nativeQuery = true)
    Long lockOrderForPaymentCreation(@Param("key") String key);

    @Modifying
    @Query(value = "UPDATE payments SET refund_lease_until = now() + interval '2 minutes' WHERE id = :id AND status IN ('CAPTURED', 'PARTIALLY_REFUNDED') AND deleted = false AND (refund_lease_until IS NULL OR refund_lease_until < now())", nativeQuery = true)
    int claimRefundLease(@Param("id") UUID id);

    @Modifying
    @Query(value = "UPDATE payments SET refund_lease_until = NULL WHERE id = :id", nativeQuery = true)
    int releaseRefundLease(@Param("id") UUID id);

    @Query(value = """
            SELECT p.id FROM payments p
            JOIN payment_order_cancellation c ON c.order_id = p.order_id
            WHERE p.status IN ('CAPTURED', 'PARTIALLY_REFUNDED')
              AND p.deleted = false
              AND c.refund_eligible
              AND NOT p.compensation_manual_review
              AND (p.compensation_next_attempt_at IS NULL OR p.compensation_next_attempt_at <= now())
              AND (p.refund_lease_until IS NULL OR p.refund_lease_until < now())
            ORDER BY p.created_at
            LIMIT :batch
            FOR UPDATE OF p SKIP LOCKED
            """, nativeQuery = true)
    List<UUID> findDueCompensationIds(@Param("batch") int batch);

    @Modifying
    @Query(value = "UPDATE payments SET compensation_next_attempt_at = now() + interval '2 minutes' WHERE id IN (:ids)", nativeQuery = true)
    int leaseCompensation(@Param("ids") Collection<UUID> ids);

    @Modifying
    @Query(value = """
            UPDATE payments SET
              compensation_attempts = compensation_attempts + 1,
              compensation_next_attempt_at = now() + make_interval(secs => LEAST(1800, 30 * POWER(2, compensation_attempts))),
              compensation_last_error = LEFT(:error, 500),
              compensation_manual_review = (compensation_attempts + 1 >= 5)
            WHERE id = :id
            """, nativeQuery = true)
    int recordCompensationFailure(@Param("id") UUID id, @Param("error") String error);

    @Modifying
    @Query(value = """
            INSERT INTO payment_order_cancellation (order_id, previous_status, refund_eligible, cancelled_at, created_at)
            VALUES (:orderId, :previousStatus, :refundEligible, :cancelledAt, now())
            ON CONFLICT (order_id) DO NOTHING
            """, nativeQuery = true)
    int recordOrderCancellation(@Param("orderId") UUID orderId, @Param("previousStatus") String previousStatus,
                                @Param("refundEligible") boolean refundEligible,
                                @Param("cancelledAt") Instant cancelledAt);

    @Query(value = """
            SELECT count(*) FROM payments p
            JOIN payment_order_cancellation c ON c.order_id = p.order_id
            WHERE p.status IN ('CAPTURED', 'PARTIALLY_REFUNDED') AND p.deleted = false
              AND c.refund_eligible AND NOT p.compensation_manual_review
              AND COALESCE(c.cancelled_at, c.created_at) < now() - interval '10 minutes'
            """, nativeQuery = true)
    Long countCompensationPending();

    @Query(value = """
            SELECT count(*) FROM payments p
            JOIN payment_order_cancellation c ON c.order_id = p.order_id
            WHERE p.status IN ('CAPTURED', 'PARTIALLY_REFUNDED') AND p.deleted = false
              AND (NOT c.refund_eligible OR p.compensation_manual_review)
            """, nativeQuery = true)
    Long countCompensationManualReview();
}
