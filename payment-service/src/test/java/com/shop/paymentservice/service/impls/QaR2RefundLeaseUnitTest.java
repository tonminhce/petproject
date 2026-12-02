package com.shop.paymentservice.service.impls;

import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.paymentservice.constant.PaymentStatus;
import com.shop.paymentservice.entity.Payment;
import com.shop.paymentservice.provider.PaymentProvider;
import com.shop.paymentservice.repository.PaymentRepository;
import com.shop.paymentservice.service.PaymentWriter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class QaR2RefundLeaseUnitTest {

    private static final UUID ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final BigDecimal AMOUNT = new BigDecimal("100.00");

    @Mock PaymentRepository repository;
    @Mock PaymentWriter writer;
    @Mock PaymentProvider provider;

    private PaymentServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new PaymentServiceImpl(repository, writer, provider);
    }

    private Payment captured() {
        Payment p = Payment.builder()
                .id(ID).orderId(UUID.randomUUID()).amount(AMOUNT).currency("USD")
                .status(PaymentStatus.CAPTURED).provider("mock").idempotencyKey("qa-r2")
                .build();
        p.setRefundedAmount(BigDecimal.ZERO);
        p.setProviderIntentId("pi_qa_r2");
        return p;
    }

    @Test
    void lookupThrowsRuntimeException_propagates_andReleasesLease() {
        when(provider.name()).thenReturn("mock");
        when(writer.claimRefundLease(ID)).thenReturn(1);
        when(repository.findById(ID)).thenReturn(Optional.of(captured()));
        when(provider.refundSucceeded(eq("pi_qa_r2"), any())).thenThrow(new IllegalStateException("qa lookup failure"));

        assertThatThrownBy(() -> service.refund(ID)).isInstanceOf(IllegalStateException.class);
        verify(provider, never()).refund(any(), any(), anyString(), any());
        verify(writer).releaseRefundLease(ID);
    }

    @Test
    void indeterminateRefund_leaseIsHeldAfterSurfacingError() {
        when(provider.name()).thenReturn("mock");
        when(writer.claimRefundLease(ID)).thenReturn(1);
        when(repository.findById(ID)).thenReturn(Optional.of(captured()));
        when(provider.refundSucceeded(eq("pi_qa_r2"), any())).thenReturn(Optional.empty());
        when(provider.refund(eq(ID), any(), anyString(), eq("pi_qa_r2")))
                .thenReturn(PaymentProvider.ProviderResult.indeterminate("qa-timeout"));

        BusinessException ex = (BusinessException) org.assertj.core.api.Assertions
                .catchThrowable(() -> service.refund(ID));
        assertThat(ex).isNotNull();
        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE.getCode());
        verify(writer, never()).releaseRefundLease(ID);
    }

    @Test
    void lookupSaysSucceeded_completesWithoutProviderRefund() {
        when(provider.name()).thenReturn("mock");
        when(writer.claimRefundLease(ID)).thenReturn(1);
        when(repository.findById(ID)).thenReturn(Optional.of(captured()));
        when(provider.refundSucceeded(eq("pi_qa_r2"), any())).thenReturn(Optional.of(true));
        when(writer.completeRefund(ID)).thenReturn(Optional.of(captured()));

        service.refund(ID);
        verify(provider, never()).refund(any(), any(), anyString(), any());
    }
}
