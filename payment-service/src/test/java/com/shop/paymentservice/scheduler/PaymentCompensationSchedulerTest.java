package com.shop.paymentservice.scheduler;

import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.paymentservice.repository.PaymentRepository;
import com.shop.paymentservice.service.PaymentService;
import com.shop.paymentservice.service.PaymentWriter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentCompensationSchedulerTest {

    private static final UUID ID = UUID.fromString("44444444-4444-4444-4444-444444444444");

    @Mock PaymentRepository repository;
    @Mock PaymentWriter writer;
    @Mock PaymentService paymentService;
    @Mock PlatformTransactionManager transactionManager;

    private SimpleMeterRegistry meterRegistry;
    private PaymentCompensationScheduler scheduler;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        scheduler = new PaymentCompensationScheduler(repository, writer, paymentService,
                transactionManager, meterRegistry, 20);
    }

    @Test
    void dueRow_isLeasedBeforeRefundAndRefunded() {
        when(repository.findDueCompensationIds(20)).thenReturn(List.of(ID));

        scheduler.compensate();

        verify(repository).leaseCompensation(List.of(ID));
        verify(paymentService).refund(ID);
        assertThat(count("refunded")).isEqualTo(1.0);
    }

    @Test
    void providerFailure_recordsBackoffFailure() {
        when(repository.findDueCompensationIds(20)).thenReturn(List.of(ID));
        when(paymentService.refund(ID)).thenThrow(new IllegalStateException("boom"));

        scheduler.compensate();

        verify(writer).recordCompensationFailure(ID, "boom");
        assertThat(count("failed")).isEqualTo(1.0);
    }

    @Test
    void alreadyRefunded_isNotAFailure() {
        when(repository.findDueCompensationIds(20)).thenReturn(List.of(ID));
        when(paymentService.refund(ID)).thenThrow(BusinessException.of(ErrorCode.REFUND_INVALID_STATE, "REFUNDED"));

        scheduler.compensate();

        verify(writer, never()).recordCompensationFailure(any(), anyString());
        assertThat(count("already_refunded")).isEqualTo(1.0);
    }

    @Test
    void leaseHeld_isInProgressAndNotAFailure() {
        when(repository.findDueCompensationIds(20)).thenReturn(List.of(ID));
        when(paymentService.refund(ID)).thenThrow(BusinessException.of(ErrorCode.REFUND_IN_PROGRESS, ID));

        scheduler.compensate();

        verify(writer, never()).recordCompensationFailure(any(), anyString());
        assertThat(count("in_progress")).isEqualTo(1.0);
    }

    @Test
    void gauges_readPendingAndManualReviewCounts() {
        when(repository.countCompensationPending()).thenReturn(3L);
        when(repository.countCompensationManualReview()).thenReturn(1L);

        assertThat(meterRegistry.get("payment_compensation_pending").gauge().value()).isEqualTo(3.0);
        assertThat(meterRegistry.get("payment_compensation_manual_review").gauge().value()).isEqualTo(1.0);
    }

    private double count(String outcome) {
        return meterRegistry.get("payment_compensation_refund_total").tag("outcome", outcome).counter().count();
    }
}
