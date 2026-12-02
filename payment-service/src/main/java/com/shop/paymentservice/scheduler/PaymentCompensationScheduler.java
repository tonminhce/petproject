package com.shop.paymentservice.scheduler;

import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.paymentservice.repository.PaymentRepository;
import com.shop.paymentservice.service.PaymentService;
import com.shop.paymentservice.service.PaymentWriter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

@Slf4j
@Component
@ConditionalOnProperty(name = "payment.compensation.enabled", havingValue = "true", matchIfMissing = true)
public class PaymentCompensationScheduler {

    static final String REFUND_METRIC = "payment_compensation_refund_total";
    static final String PENDING_GAUGE = "payment_compensation_pending";
    static final String MANUAL_REVIEW_GAUGE = "payment_compensation_manual_review";

    private final PaymentRepository repository;
    private final PaymentWriter writer;
    private final PaymentService paymentService;
    private final TransactionTemplate transactionTemplate;
    private final MeterRegistry meterRegistry;
    private final int batchSize;

    public PaymentCompensationScheduler(PaymentRepository repository,
                                        PaymentWriter writer,
                                        PaymentService paymentService,
                                        PlatformTransactionManager transactionManager,
                                        MeterRegistry meterRegistry,
                                        @Value("${payment.compensation.batch-size:20}") int batchSize) {
        this.repository = repository;
        this.writer = writer;
        this.paymentService = paymentService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.meterRegistry = meterRegistry;
        this.batchSize = batchSize;
        meterRegistry.gauge(PENDING_GAUGE, this, PaymentCompensationScheduler::pendingCount);
        meterRegistry.gauge(MANUAL_REVIEW_GAUGE, this, PaymentCompensationScheduler::manualReviewCount);
    }

    @Scheduled(fixedDelayString = "${payment.compensation.interval-ms:30000}",
            initialDelayString = "${payment.compensation.interval-ms:30000}")
    public void compensate() {
        List<UUID> due = transactionTemplate.execute(status -> {
            List<UUID> ids = repository.findDueCompensationIds(batchSize);
            if (!ids.isEmpty()) {
                repository.leaseCompensation(ids);
            }
            return ids;
        });
        if (due == null) {
            return;
        }
        for (UUID id : due) {
            refundOne(id);
        }
    }

    private void refundOne(UUID id) {
        try {
            paymentService.refund(id);
            count("refunded");
        } catch (BusinessException ex) {
            if (ErrorCode.REFUND_INVALID_STATE.getCode().equals(ex.getErrorCode())) {
                count("already_refunded");
            } else if (ErrorCode.REFUND_IN_PROGRESS.getCode().equals(ex.getErrorCode())) {
                count("in_progress");
            } else {
                recordFailure(id, ex);
            }
        } catch (RuntimeException ex) {
            recordFailure(id, ex);
        }
    }

    private void recordFailure(UUID id, RuntimeException ex) {
        count("failed");
        String message = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        log.warn("Compensation refund failed for payment {}: {}", id, message);
        writer.recordCompensationFailure(id, message);
    }

    private void count(String outcome) {
        Counter counter = meterRegistry.counter(REFUND_METRIC, "outcome", outcome);
        counter.increment();
    }

    double pendingCount() {
        return safeCount(repository::countCompensationPending);
    }

    double manualReviewCount() {
        return safeCount(repository::countCompensationManualReview);
    }

    private static double safeCount(java.util.function.Supplier<Long> query) {
        try {
            Long value = query.get();
            return value == null ? 0d : value.doubleValue();
        } catch (RuntimeException ex) {
            return Double.NaN;
        }
    }
}
