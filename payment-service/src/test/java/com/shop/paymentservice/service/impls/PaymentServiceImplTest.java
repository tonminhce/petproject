package com.shop.paymentservice.service.impls;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.paymentservice.constant.PaymentStatus;
import com.shop.paymentservice.dto.CreatePaymentRequest;
import com.shop.paymentservice.dto.PaymentResponse;
import com.shop.paymentservice.entity.Payment;
import com.shop.paymentservice.entity.PaymentEvent;
import com.shop.paymentservice.provider.MockProvider;
import com.shop.paymentservice.provider.PaymentProvider;
import com.shop.paymentservice.provider.PaymentProviderFactory;
import com.shop.paymentservice.repository.PaymentRepository;
import com.shop.paymentservice.service.PaymentWriter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentServiceImplTest {

    private static final UUID ORDER_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID PAYMENT_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final String IDEMPOTENCY_KEY = "ord-1-pay-1";
    private static final BigDecimal AMOUNT = new BigDecimal("98.00");
    private static final String CURRENCY = "USD";

    @Mock PaymentRepository repository;
    @Mock PaymentWriter writer;
    @Mock PaymentProvider provider;

    private PaymentServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new PaymentServiceImpl(repository, writer, provider);
    }

    private CreatePaymentRequest request() {
        return new CreatePaymentRequest(ORDER_ID, AMOUNT, CURRENCY, IDEMPOTENCY_KEY);
    }

    private Payment payment(PaymentStatus status) {
        return Payment.builder()
                .id(PAYMENT_ID)
                .orderId(ORDER_ID)
                .amount(AMOUNT)
                .currency(CURRENCY)
                .status(status)
                .provider("mock")
                .idempotencyKey(IDEMPOTENCY_KEY)
                .build();
    }

    @Test
    void create_happyPath_insertsPendingPayment() {
        when(repository.findByIdempotencyKey(IDEMPOTENCY_KEY)).thenReturn(Optional.empty());
        when(provider.name()).thenReturn("mock");
        Payment saved = payment(PaymentStatus.PENDING);
        when(writer.insertIsolated(any(Payment.class))).thenReturn(saved);

        PaymentResponse result = service.create(request());

        assertThat(result.id()).isEqualTo(saved.getId());
        assertThat(result.status()).isEqualTo(saved.getStatus());
        ArgumentCaptor<Payment> captor = ArgumentCaptor.forClass(Payment.class);
        verify(writer).insertIsolated(captor.capture());
        Payment inserted = captor.getValue();
        assertThat(inserted.getOrderId()).isEqualTo(ORDER_ID);
        assertThat(inserted.getAmount()).isEqualByComparingTo(AMOUNT);
        assertThat(inserted.getCurrency()).isEqualTo(CURRENCY);
        assertThat(inserted.getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(inserted.getProvider()).isEqualTo("mock");
        assertThat(inserted.getIdempotencyKey()).isEqualTo(IDEMPOTENCY_KEY);
    }

    @Test
    void create_existingIdempotencyKey_returnsExistingRowWithoutInsert() {
        Payment existing = payment(PaymentStatus.PENDING);
        when(repository.findByIdempotencyKey(IDEMPOTENCY_KEY)).thenReturn(Optional.of(existing));
        when(provider.name()).thenReturn("mock");

        PaymentResponse result = service.create(request());

        assertThat(result.id()).isEqualTo(existing.getId());
        assertThat(result.status()).isEqualTo(existing.getStatus());
        verifyNoInteractions(writer);
    }

    @Test
    void capture_nonPendingPayment_throwsPay5004() {
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.of(payment(PaymentStatus.CAPTURED)));

        assertThatThrownBy(() -> service.capture(PAYMENT_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.PAYMENT_INVALID_STATE.getCode()));
        verifyNoInteractions(provider);
    }

    @Test
    void capture_pendingPayment_callsProviderWithPaymentFields() {
        Payment pending = payment(PaymentStatus.PENDING);
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.of(pending));
        when(provider.name()).thenReturn("mock");
        when(provider.capture(PAYMENT_ID, AMOUNT, CURRENCY, IDEMPOTENCY_KEY))
                .thenReturn(PaymentProvider.ProviderResult.confirmed("mock-evt-1"));
        when(writer.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));

        PaymentResponse result = service.capture(PAYMENT_ID);

        verify(provider).capture(PAYMENT_ID, AMOUNT, CURRENCY, IDEMPOTENCY_KEY);
        verify(writer).save(pending);
        verify(writer).publishLifecycleEvent(pending, "payment.captured.v1");
        assertThat(result.id()).isEqualTo(pending.getId());
        assertThat(result.status()).isEqualTo(PaymentStatus.CAPTURED);
        assertThat(pending.getStatus()).isEqualTo(PaymentStatus.CAPTURED);
        assertThat(pending.getPreviousStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(pending.getProviderIntentId()).isEqualTo("mock-evt-1");
    }

    @Test
    void capture_confirmed_writesAPaymentEventAuditRow() {
        Payment pending = payment(PaymentStatus.PENDING);
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.of(pending));
        when(provider.name()).thenReturn("mock");
        when(provider.capture(PAYMENT_ID, AMOUNT, CURRENCY, IDEMPOTENCY_KEY))
                .thenReturn(PaymentProvider.ProviderResult.confirmed("mock-evt-1"));
        when(writer.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));

        service.capture(PAYMENT_ID);

        ArgumentCaptor<PaymentEvent> captor = ArgumentCaptor.forClass(PaymentEvent.class);
        verify(writer).insertEvent(captor.capture());
        PaymentEvent audit = captor.getValue();
        assertThat(audit.getPaymentId()).isEqualTo(PAYMENT_ID);
        assertThat(audit.getProvider()).isEqualTo("mock");
        assertThat(audit.getType()).isEqualTo("payment.captured.v1");
        assertThat(audit.getStatus()).isEqualTo(PaymentEvent.STATUS_PROCESSED);
        assertThat(audit.getProviderEventId()).isEqualTo("capture:" + PAYMENT_ID);
        assertThat(audit.getPayload()).contains("status=CAPTURED").contains("amount=98.00");
    }

    @Test
    void capture_requiresConfirmation_keepsPaymentPendingAndStoresIntentIdAndClientSecret() {
        Payment pending = payment(PaymentStatus.PENDING);
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.of(pending));
        when(provider.name()).thenReturn("mock");
        when(provider.capture(PAYMENT_ID, AMOUNT, CURRENCY, IDEMPOTENCY_KEY))
                .thenReturn(PaymentProvider.ProviderResult.requiresConfirmation("pi_1", "pi_secret_1"));
        when(writer.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));

        PaymentResponse result = service.capture(PAYMENT_ID);

        assertThat(result.status()).isEqualTo(PaymentStatus.PENDING);
        assertThat(result.providerIntentId()).isEqualTo("pi_1");
        assertThat(result.clientSecret()).isEqualTo("pi_secret_1");
        assertThat(pending.getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(pending.getPreviousStatus()).isNull();
        assertThat(pending.getProviderIntentId()).isEqualTo("pi_1");
        assertThat(pending.getClientSecret()).isEqualTo("pi_secret_1");
        verify(writer).save(pending);
        verify(writer, never()).publishLifecycleEvent(any(Payment.class), any(String.class));
    }

    @Test
    void capture_indeterminate_throwsRetryableErrorAndLeavesThePaymentPending() {
        Payment pending = payment(PaymentStatus.PENDING);
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.of(pending));
        when(provider.name()).thenReturn("mock");
        when(provider.capture(PAYMENT_ID, AMOUNT, CURRENCY, IDEMPOTENCY_KEY))
                .thenReturn(PaymentProvider.ProviderResult.indeterminate("stripe-timeout"));

        assertThatThrownBy(() -> service.capture(PAYMENT_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> {
                    BusinessException failure = (BusinessException) e;
                    assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE.getCode());
                    assertThat(failure.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                });
        assertThat(pending.getStatus()).isEqualTo(PaymentStatus.PENDING);
        verifyNoInteractions(writer);
    }

    @Test
    void capture_paymentOfAnUnregisteredProvider_isRejectedAndNeverFallsBackToTheDefaultProvider() {
        PaymentProviderFactory factory = new PaymentProviderFactory(List.of(new MockProvider()), "mock");
        PaymentServiceImpl serviceWithFactory = new PaymentServiceImpl(repository, writer, provider, factory);
        Payment pending = payment(PaymentStatus.PENDING);
        pending.setProvider("absent-psp");
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.of(pending));

        assertThatThrownBy(() -> serviceWithFactory.capture(PAYMENT_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.PAYMENT_PROVIDER_REJECTED.getCode()));
        verifyNoInteractions(provider);
        verifyNoInteractions(writer);
    }

    @Test
    void capture_providerRejected_throwsPaymentProviderRejected() {
        Payment pending = payment(PaymentStatus.PENDING);
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.of(pending));
        when(provider.name()).thenReturn("mock");
        when(provider.capture(PAYMENT_ID, AMOUNT, CURRENCY, IDEMPOTENCY_KEY))
                .thenReturn(PaymentProvider.ProviderResult.rejected("card_declined"));

        assertThatThrownBy(() -> service.capture(PAYMENT_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.PAYMENT_PROVIDER_REJECTED.getCode()));
        verifyNoInteractions(writer);
    }

    @Test
    void refund_pendingPayment_throwsPay5006() {
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.of(payment(PaymentStatus.PENDING)));

        assertThatThrownBy(() -> service.refund(PAYMENT_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.REFUND_INVALID_STATE.getCode()));
        verifyNoInteractions(provider);
    }

    @Test
    void refund_capturedPayment_claimsLeaseAndCallsProviderOnce() {
        Payment captured = payment(PaymentStatus.CAPTURED);
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.of(captured));
        when(writer.claimRefundLease(PAYMENT_ID)).thenReturn(1);
        when(provider.name()).thenReturn("mock");
        when(provider.refund(PAYMENT_ID, AMOUNT, refundKey(), null))
                .thenReturn(PaymentProvider.ProviderResult.confirmed("mock-evt-2"));
        when(writer.completeRefund(PAYMENT_ID)).thenReturn(Optional.of(captured));

        PaymentResponse result = service.refund(PAYMENT_ID);

        verify(provider, times(1)).refund(PAYMENT_ID, AMOUNT, refundKey(), null);
        verify(writer).completeRefund(PAYMENT_ID);
        verify(writer, never()).releaseRefundLease(any());
        assertThat(result.id()).isEqualTo(PAYMENT_ID);
    }

    @Test
    void refund_capturedPayment_passesTheStoredProviderIntentIdToTheOwningProvider() {
        Payment captured = payment(PaymentStatus.CAPTURED);
        captured.setProviderIntentId("pi_stored_1");
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.of(captured));
        when(writer.claimRefundLease(PAYMENT_ID)).thenReturn(1);
        when(provider.name()).thenReturn("mock");
        when(provider.refund(PAYMENT_ID, AMOUNT, refundKey(), "pi_stored_1"))
                .thenReturn(PaymentProvider.ProviderResult.confirmed("mock-evt-3"));
        when(writer.completeRefund(PAYMENT_ID)).thenReturn(Optional.of(payment(PaymentStatus.REFUNDED)));

        PaymentResponse result = service.refund(PAYMENT_ID);

        verify(provider).refund(PAYMENT_ID, AMOUNT, refundKey(), "pi_stored_1");
        assertThat(result.status()).isEqualTo(PaymentStatus.REFUNDED);
    }

    @Test
    void refund_leaseHeld_throwsRefundInProgressWithoutProviderCall() {
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.of(payment(PaymentStatus.CAPTURED)));
        when(writer.claimRefundLease(PAYMENT_ID)).thenReturn(0);
        when(provider.name()).thenReturn("mock");

        assertThatThrownBy(() -> service.refund(PAYMENT_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.REFUND_IN_PROGRESS.getCode()));
        verify(provider, never()).refund(any(), any(), any(), any());
        verify(provider, never()).refundSucceeded(any(), any());
        verify(writer, never()).completeRefund(any());
    }

    @Test
    void refund_providerRejected_releasesLeaseAndThrowsPaymentProviderRejected() {
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.of(payment(PaymentStatus.CAPTURED)));
        when(writer.claimRefundLease(PAYMENT_ID)).thenReturn(1);
        when(provider.name()).thenReturn("mock");
        when(provider.refund(PAYMENT_ID, AMOUNT, refundKey(), null))
                .thenReturn(PaymentProvider.ProviderResult.rejected("refund_failed"));

        assertThatThrownBy(() -> service.refund(PAYMENT_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.PAYMENT_PROVIDER_REJECTED.getCode()));
        verify(writer).releaseRefundLease(PAYMENT_ID);
        verify(writer, never()).completeRefund(any());
    }

    @Test
    void refund_providerException_keepsLeaseHeld() {
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.of(payment(PaymentStatus.CAPTURED)));
        when(writer.claimRefundLease(PAYMENT_ID)).thenReturn(1);
        when(provider.name()).thenReturn("mock");
        when(provider.refund(PAYMENT_ID, AMOUNT, refundKey(), null))
                .thenThrow(new IllegalStateException("provider timeout"));

        assertThatThrownBy(() -> service.refund(PAYMENT_ID)).isInstanceOf(IllegalStateException.class);
        verify(writer, never()).releaseRefundLease(any());
        verify(writer, never()).completeRefund(any());
    }

    @Test
    void refund_providerIndeterminate_throwsRetryableErrorAndLeavesThePaymentCaptured() {
        Payment captured = payment(PaymentStatus.CAPTURED);
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.of(captured));
        when(provider.name()).thenReturn("mock");
        when(writer.claimRefundLease(PAYMENT_ID)).thenReturn(1);
        when(provider.refund(PAYMENT_ID, AMOUNT, refundKey(), null))
                .thenReturn(PaymentProvider.ProviderResult.indeterminate("stripe-timeout"));

        assertThatThrownBy(() -> service.refund(PAYMENT_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> {
                    BusinessException failure = (BusinessException) e;
                    assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE.getCode());
                    assertThat(failure.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                });
        assertThat(captured.getStatus()).isEqualTo(PaymentStatus.CAPTURED);
        verify(writer, never()).completeRefund(any());
        verify(writer, never()).releaseRefundLease(any());
    }

    @Test
    void refund_providerLookupUnknown_refundsWithTheDeterministicKey() {
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.of(payment(PaymentStatus.CAPTURED)));
        when(writer.claimRefundLease(PAYMENT_ID)).thenReturn(1);
        when(provider.name()).thenReturn("mock");
        when(provider.refund(PAYMENT_ID, AMOUNT, refundKey(), null))
                .thenReturn(PaymentProvider.ProviderResult.confirmed("mock-evt-4"));
        when(writer.completeRefund(PAYMENT_ID)).thenReturn(Optional.of(payment(PaymentStatus.REFUNDED)));

        service.refund(PAYMENT_ID);

        verify(provider).refundSucceeded(null, AMOUNT);
        verify(provider).refund(PAYMENT_ID, AMOUNT, refundKey(), null);
    }

    @Test
    void refund_indeterminateBefore_providerSaysSucceeded_completesWithoutProviderRefund() {
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.of(payment(PaymentStatus.CAPTURED)));
        when(writer.claimRefundLease(PAYMENT_ID)).thenReturn(1);
        when(provider.name()).thenReturn("mock");
        when(provider.refundSucceeded(null, AMOUNT)).thenReturn(Optional.of(true));
        when(writer.completeRefund(PAYMENT_ID)).thenReturn(Optional.of(payment(PaymentStatus.REFUNDED)));

        PaymentResponse result = service.refund(PAYMENT_ID);

        verify(provider, never()).refund(any(), any(), any(), any());
        verify(writer).completeRefund(PAYMENT_ID);
        verify(writer, never()).releaseRefundLease(any());
        assertThat(result.status()).isEqualTo(PaymentStatus.REFUNDED);
    }

    @Test
    void refund_indeterminateBefore_providerSaysNotSucceeded_retriesWithTheSameKey() {
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.of(payment(PaymentStatus.CAPTURED)));
        when(writer.claimRefundLease(PAYMENT_ID)).thenReturn(1);
        when(provider.name()).thenReturn("mock");
        when(provider.refundSucceeded(null, AMOUNT)).thenReturn(Optional.of(false));
        when(provider.refund(PAYMENT_ID, AMOUNT, refundKey(), null))
                .thenReturn(PaymentProvider.ProviderResult.confirmed("mock-evt-5"));
        when(writer.completeRefund(PAYMENT_ID)).thenReturn(Optional.of(payment(PaymentStatus.REFUNDED)));

        service.refund(PAYMENT_ID);

        verify(provider).refund(PAYMENT_ID, AMOUNT, refundKey(), null);
        verify(writer).completeRefund(PAYMENT_ID);
    }

    @Test
    void findAllByOrderId_nullOrderId_delegatesToUnfilteredNewestFirstFinder() {
        PageRequest pageable = PageRequest.of(0, 10);
        when(repository.findAllByOrderByCreatedAtDesc(pageable))
                .thenReturn(new PageImpl<>(List.of(payment(PaymentStatus.CAPTURED))));

        Page<PaymentResponse> page = service.findAllByOrderId(null, pageable);

        verify(repository).findAllByOrderByCreatedAtDesc(pageable);
        verify(repository, never()).findAllByOrderIdOrderByCreatedAtDesc(any(), any());
        assertThat(page.getContent()).hasSize(1);
        assertThat(page.getContent().get(0).id()).isEqualTo(PAYMENT_ID);
        assertThat(page.getContent().get(0).orderId()).isEqualTo(ORDER_ID);
    }

    @Test
    void findAllByOrderId_withOrderId_delegatesToDerivedFinder() {
        PageRequest pageable = PageRequest.of(1, 5);
        when(repository.findAllByOrderIdOrderByCreatedAtDesc(ORDER_ID, pageable))
                .thenReturn(new PageImpl<>(List.of(payment(PaymentStatus.CAPTURED))));

        Page<PaymentResponse> page = service.findAllByOrderId(ORDER_ID, pageable);

        verify(repository).findAllByOrderIdOrderByCreatedAtDesc(ORDER_ID, pageable);
        verify(repository, never()).findAllByOrderByCreatedAtDesc(any());
        assertThat(page.getContent()).hasSize(1);
        assertThat(page.getContent().get(0).id()).isEqualTo(PAYMENT_ID);
    }

    @Test
    void findById_existingPayment_mapsEntityToResponse() {
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.of(payment(PaymentStatus.CAPTURED)));

        PaymentResponse response = service.findById(PAYMENT_ID);

        assertThat(response.id()).isEqualTo(PAYMENT_ID);
        assertThat(response.orderId()).isEqualTo(ORDER_ID);
        assertThat(response.amount()).isEqualByComparingTo(AMOUNT);
        assertThat(response.currency()).isEqualTo(CURRENCY);
        assertThat(response.status()).isEqualTo(PaymentStatus.CAPTURED);
        assertThat(response.provider()).isEqualTo("mock");
        assertThat(response.receiptKey()).isNull();
    }

    @Test
    void findById_unknownPayment_throwsPay5002() {
        when(repository.findById(PAYMENT_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.findById(PAYMENT_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                        .isEqualTo(ErrorCode.PAYMENT_NOT_FOUND.getCode()));
    }

    private static String refundKey() {
        return "comp-" + PAYMENT_ID + "-" + AMOUNT.toPlainString();
    }
}
