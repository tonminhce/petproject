package com.shop.paymentservice;

import com.shop.common.core.exception.BusinessException;
import com.shop.paymentservice.constant.PaymentStatus;
import com.shop.paymentservice.dto.CreatePaymentRequest;
import com.shop.paymentservice.entity.Payment;
import com.shop.paymentservice.outbox.OutboxEvent;
import com.shop.paymentservice.outbox.OutboxEventRepository;
import com.shop.paymentservice.provider.PaymentProvider;
import com.shop.paymentservice.repository.PaymentRepository;
import com.shop.paymentservice.scheduler.PaymentCompensationScheduler;
import com.shop.paymentservice.service.PaymentService;
import com.shop.paymentservice.service.PaymentWriter;
import com.shop.paymentservice.service.WebhookEventService;
import com.shop.paymentservice.support.AbstractIntegrationTest;
import com.shop.paymentservice.support.ScriptedPaymentProvider;
import com.stripe.net.Webhook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

class PaymentCompensationIT extends AbstractIntegrationTest {

    private static final String SCRIPTED = "scripted";
    private static final String COD = "COD";
    private static final String REFUND_EVENT = "payment.refunded.v1";
    private static final BigDecimal AMOUNT = new BigDecimal("100.00");
    private static final String WEBHOOK_SECRET = "whsec_it_compensation";

    @TestConfiguration(proxyBeanMethods = false)
    static class ScriptedProviderConfig {

        @Bean
        ScriptedPaymentProvider scriptedPaymentProvider() {
            return new ScriptedPaymentProvider();
        }
    }

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private PaymentWriter writer;

    @Autowired
    private PaymentCompensationScheduler scheduler;

    @Autowired
    private OutboxEventRepository outboxRepository;

    @Autowired
    private ScriptedPaymentProvider scriptedProvider;

    @Autowired
    private WebhookEventService webhookEventService;

    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void stripeWebhookSecret(DynamicPropertyRegistry registry) {
        registry.add("shop.payment.stripe.webhook-secret", () -> WEBHOOK_SECRET);
    }

    @BeforeEach
    void resetScriptedProvider() {
        scriptedProvider.reset();
    }

    @Test
    @DisplayName("1. admin refund and two scheduler runs on one CAPTURED payment invoke the provider once and publish one refund event")
    void concurrentAdminAndTwoSchedulerRunsRefundExactlyOnce() throws Exception {
        scriptedProvider.scriptCapture(PaymentProvider.ProviderResult.confirmed("pi_conc"));
        scriptedProvider.scriptRefund(PaymentProvider.ProviderResult.confirmed("re_conc"));
        scriptedProvider.scriptRefundDelay(Duration.ofMillis(500));
        UUID orderId = UUID.randomUUID();
        UUID paymentId = createCaptured(SCRIPTED, orderId);
        cancel(orderId, "PENDING");

        ExecutorService pool = Executors.newFixedThreadPool(3);
        CyclicBarrier barrier = new CyclicBarrier(3);
        try {
            Future<Void> admin = pool.submit(refundAs(barrier, () -> refundTolerant(paymentId)));
            Future<Void> first = pool.submit(refundAs(barrier, scheduler::compensate));
            Future<Void> second = pool.submit(refundAs(barrier, scheduler::compensate));
            admin.get();
            first.get();
            second.get();
        } finally {
            pool.shutdownNow();
        }

        assertThat(scriptedProvider.refundCalls()).hasSize(1);
        assertThat(reload(paymentId).getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(refundEvents(paymentId)).hasSize(1);
    }

    @Test
    @DisplayName("2. duplicate order.cancelled with a different previousStatus keeps one cancellation row per order")
    void duplicateCancellationsKeepOneRowPerOrder() {
        UUID orderId = UUID.randomUUID();
        cancel(orderId, "PENDING");
        cancel(orderId, "CONFIRMED");

        Integer rows = jdbc.queryForObject(
                "SELECT count(*) FROM payment_order_cancellation WHERE order_id = ?", Integer.class, orderId);
        String previous = jdbc.queryForObject(
                "SELECT previous_status FROM payment_order_cancellation WHERE order_id = ?", String.class, orderId);
        assertThat(rows).isEqualTo(1);
        assertThat(previous).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("3. a partially refunded payment cancelled afterwards refunds only the remainder and reaches REFUNDED")
    void partialRefundThenCancelRefundsTheRemainder() {
        scriptedProvider.scriptCapture(PaymentProvider.ProviderResult.confirmed("pi_partial"));
        UUID orderId = UUID.randomUUID();
        UUID paymentId = createCaptured(SCRIPTED, orderId);
        Payment row = reload(paymentId);
        row.setStatus(PaymentStatus.PARTIALLY_REFUNDED);
        row.setRefundedAmount(new BigDecimal("40.00"));
        paymentRepository.saveAndFlush(row);
        cancel(orderId, "CONFIRMED");

        scheduler.compensate();

        Payment after = reload(paymentId);
        assertThat(after.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(after.getRefundedAmount()).isEqualByComparingTo(AMOUNT);
        assertThat(scriptedProvider.refundAmounts()).containsExactly(new BigDecimal("60.00"));
        assertThat(refundEvents(paymentId)).hasSize(1);
    }

    @Test
    @DisplayName("4. an INDETERMINATE refund is resolved by the provider lookup on the next attempt without a second refund")
    void indeterminateRefundIsResolvedByLookupWithoutSecondRefund() {
        scriptedProvider.scriptCapture(PaymentProvider.ProviderResult.confirmed("pi_indet"));
        scriptedProvider.scriptRefund(PaymentProvider.ProviderResult.indeterminate("stripe-timeout"));
        UUID orderId = UUID.randomUUID();
        UUID paymentId = createCaptured(SCRIPTED, orderId);
        cancel(orderId, "PENDING");

        scheduler.compensate();
        assertThat(reload(paymentId).getStatus()).isEqualTo(PaymentStatus.CAPTURED);
        assertThat(attempts(paymentId)).isEqualTo(1);

        scriptedProvider.scriptRefundLookup(Optional.of(true));
        makeDue(paymentId);
        scheduler.compensate();

        assertThat(reload(paymentId).getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(scriptedProvider.refundCalls()).hasSize(1);
        assertThat(refundEvents(paymentId)).hasSize(1);
    }

    @Test
    @DisplayName("5. five failed attempts set compensation_manual_review")
    void fiveFailedAttemptsRaiseManualReview() {
        scriptedProvider.scriptCapture(PaymentProvider.ProviderResult.confirmed("pi_manual"));
        scriptedProvider.scriptRefund(PaymentProvider.ProviderResult.indeterminate("stripe-timeout"));
        UUID orderId = UUID.randomUUID();
        UUID paymentId = createCaptured(SCRIPTED, orderId);
        cancel(orderId, "PENDING");

        for (int i = 0; i < 5; i++) {
            makeDue(paymentId);
            scheduler.compensate();
        }

        assertThat(attempts(paymentId)).isEqualTo(5);
        assertThat(manualReview(paymentId)).isTrue();
        assertThat(reload(paymentId).getStatus()).isEqualTo(PaymentStatus.CAPTURED);
        assertThat(refundEvents(paymentId)).isEmpty();
    }

    @Test
    @DisplayName("6. a charge.refunded webhook after compensation is a no-op and leaves one refunded outbox row")
    void webhookAfterCompensationKeepsOneRefundedRow() {
        scriptedProvider.scriptCapture(PaymentProvider.ProviderResult.confirmed("pi_hook"));
        scriptedProvider.scriptRefund(PaymentProvider.ProviderResult.confirmed("re_hook"));
        UUID orderId = UUID.randomUUID();
        UUID paymentId = createCaptured(SCRIPTED, orderId);
        cancel(orderId, "PENDING");
        scheduler.compensate();
        assertThat(reload(paymentId).getStatus()).isEqualTo(PaymentStatus.REFUNDED);

        byte[] raw = chargeRefundedBody("evt_it_refund_" + paymentId, paymentId);
        webhookEventService.handleStripe(raw, signedHeader(raw));

        assertThat(reload(paymentId).getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(refundEvents(paymentId)).hasSize(1);
        assertThat(scriptedProvider.refundCalls()).hasSize(1);
    }

    @Test
    @DisplayName("7. a captured COD payment on a cancelled order reaches REFUNDED and publishes one refund event")
    void codCapturedThenCancelledReachesRefunded() {
        UUID orderId = UUID.randomUUID();
        UUID paymentId = createCaptured(COD, orderId);
        cancel(orderId, "CONFIRMED");

        scheduler.compensate();

        assertThat(reload(paymentId).getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(refundEvents(paymentId)).hasSize(1);
    }

    @Test
    @DisplayName("8. two overlapping admin refunds on one CAPTURED payment reach the provider once")
    void overlappingAdminRefundsReachProviderOnce() throws Exception {
        scriptedProvider.scriptCapture(PaymentProvider.ProviderResult.confirmed("pi_overlap"));
        scriptedProvider.scriptRefund(PaymentProvider.ProviderResult.confirmed("re_overlap"));
        scriptedProvider.scriptRefundRendezvous(2);
        UUID orderId = UUID.randomUUID();
        UUID paymentId = createCaptured(SCRIPTED, orderId);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier barrier = new CyclicBarrier(2);
        try {
            Future<Void> first = pool.submit(refundAs(barrier, refundTolerant(paymentId)));
            Future<Void> second = pool.submit(refundAs(barrier, refundTolerant(paymentId)));
            first.get();
            second.get();
        } finally {
            pool.shutdownNow();
        }

        assertThat(scriptedProvider.refundCalls()).hasSize(1);
        assertThat(reload(paymentId).getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(refundEvents(paymentId)).hasSize(1);
    }

    private Callable<Void> refundAs(CyclicBarrier barrier, Runnable action) {
        return () -> {
            barrier.await();
            action.run();
            return null;
        };
    }

    private Runnable refundTolerant(UUID paymentId) {
        return () -> {
            try {
                paymentService.refund(paymentId);
            } catch (BusinessException expected) {
                return;
            }
        };
    }

    private UUID createCaptured(String provider, UUID orderId) {
        UUID id = paymentService.create(new CreatePaymentRequest(
                orderId, AMOUNT, "USD", UUID.randomUUID().toString(), null, provider)).id();
        paymentService.capture(id);
        return id;
    }

    private void cancel(UUID orderId, String previousStatus) {
        writer.recordOrderCancellation(orderId, previousStatus, true, Instant.now());
    }

    private void makeDue(UUID paymentId) {
        jdbc.update("UPDATE payments SET compensation_next_attempt_at = NULL, refund_lease_until = NULL WHERE id = ?",
                paymentId);
    }

    private int attempts(UUID paymentId) {
        return jdbc.queryForObject("SELECT compensation_attempts FROM payments WHERE id = ?", Integer.class, paymentId);
    }

    private boolean manualReview(UUID paymentId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT compensation_manual_review FROM payments WHERE id = ?", Boolean.class, paymentId));
    }

    private Payment reload(UUID paymentId) {
        return paymentRepository.findById(paymentId).orElseThrow();
    }

    private List<OutboxEvent> refundEvents(UUID paymentId) {
        return outboxRepository.findAll().stream()
                .filter(event -> paymentId.equals(event.getAggregateId()) && REFUND_EVENT.equals(event.getEventType()))
                .toList();
    }

    private byte[] chargeRefundedBody(String eventId, UUID paymentId) {
        return ("{\"id\":\"" + eventId + "\",\"object\":\"event\",\"type\":\"charge.refunded\","
                + "\"data\":{\"object\":{\"id\":\"ch_it_refund\",\"object\":\"charge\",\"amount\":10000,"
                + "\"currency\":\"usd\",\"amount_refunded\":10000,\"metadata\":{\"payment_id\":\""
                + paymentId + "\"}}}}").getBytes(StandardCharsets.UTF_8);
    }

    private String signedHeader(byte[] rawBody) {
        long timestamp = Webhook.Util.getTimeNow();
        String signedPayload = timestamp + "." + new String(rawBody, StandardCharsets.UTF_8);
        try {
            return "t=" + timestamp + ",v1=" + Webhook.Util.computeHmacSha256(WEBHOOK_SECRET, signedPayload);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
