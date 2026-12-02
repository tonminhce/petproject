package com.shop.paymentservice.service;

import com.shop.paymentservice.constant.PaymentStatus;
import com.shop.paymentservice.entity.Payment;
import com.shop.paymentservice.entity.PaymentEvent;
import com.shop.paymentservice.repository.PaymentEventRepository;
import com.shop.paymentservice.repository.PaymentRepository;
import com.shop.paymentservice.webhook.WebhookPayload;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** QA-T02 unit check: Stripe amount_refunded is cumulative; the carrier payload for charge.refunded uses it as the amount. */
class QaWebhookCumulativePartialRefundTest {

    private static final UUID PAYMENT_ID = UUID.fromString("44444444-4444-4444-4444-444444444444");

    private PaymentRepository paymentRepository;
    private PaymentWriter writer;
    private WebhookEventService service;
    private Payment payment;

    private void setUp(BigDecimal alreadyRefunded) {
        paymentRepository = mock(PaymentRepository.class);
        writer = mock(PaymentWriter.class);
        service = new WebhookEventService(paymentRepository, mock(PaymentEventRepository.class), writer,
                null, null, null);
        payment = Payment.builder()
                .amount(new BigDecimal("100.00"))
                .currency("USD")
                .status(alreadyRefunded == null ? PaymentStatus.CAPTURED : PaymentStatus.PARTIALLY_REFUNDED)
                .provider("scripted")
                .build();
        payment.setId(PAYMENT_ID);
        payment.setRefundedAmount(alreadyRefunded);
        when(paymentRepository.findById(PAYMENT_ID)).thenReturn(Optional.of(payment));
    }

    private static WebhookPayload partial(String amount) {
        return WebhookPayload.builder()
                .eventId("evt")
                .eventType("charge.refunded")
                .paymentId(PAYMENT_ID.toString())
                .amount(new BigDecimal(amount))
                .currency("USD")
                .status("PARTIALLY_REFUNDED")
                .providerEventId("evt")
                .build();
    }

    @Test
    void firstPartialWebhook_amountRefunded40_recordsRefundedAmount40() {
        setUp(null);
        service.process(partial("40.00"), new PaymentEvent());
        assertThat(payment.getRefundedAmount()).isEqualByComparingTo("40.00");
    }

    @Test
    void secondCumulativeWebhook_amountRefunded60_shouldRecordRefundedAmount60_notAddToIt() {
        setUp(new BigDecimal("40.00"));
        service.process(partial("60.00"), new PaymentEvent());
        assertThat(payment.getRefundedAmount())
                .as("amount_refunded=6000 is the cumulative total, so refundedAmount must become 60.00")
                .isEqualByComparingTo("60.00");
    }
}
