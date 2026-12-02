package com.shop.paymentservice;

import com.shop.common.core.exception.BusinessException;
import com.shop.common.kafka.contract.KafkaTopicContract;
import com.shop.paymentservice.constant.PaymentStatus;
import com.shop.paymentservice.dto.CreatePaymentRequest;
import com.shop.paymentservice.entity.Payment;
import com.shop.paymentservice.kafka.OrderCancellationConsumer;
import com.shop.paymentservice.provider.PaymentProvider;
import com.shop.paymentservice.repository.PaymentRepository;
import com.shop.paymentservice.scheduler.PaymentCompensationScheduler;
import com.shop.paymentservice.service.PaymentService;
import com.shop.paymentservice.service.PaymentWriter;
import com.shop.paymentservice.service.WebhookEventService;
import com.shop.paymentservice.support.AbstractIntegrationTest;
import com.shop.paymentservice.support.ScriptedPaymentProvider;
import com.stripe.net.Webhook;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.messaging.MessageHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * QA-T02 R2 independent checks (QA-only, added by the QA agent for the Opus-fix re-verification). Scheduler interval is set high so the
 * only compensation runs are the explicit scheduler.compensate() calls made by these tests.
 */
class QaR2T02IT extends AbstractIntegrationTest {

    private static final String SCRIPTED = "scripted";
    private static final String REFUND_EVENT = "payment.refunded.v1";
    private static final String REFUND_METRIC = "payment_compensation_refund_total";
    private static final String ORDER_TOPIC = KafkaTopicContract.SHOP_ORDER_LIFECYCLE;
    private static final BigDecimal AMOUNT = new BigDecimal("100.00");
    private static final String WEBHOOK_SECRET = "whsec_qa_t02";
    private static final List<String> ALLOWED_ADMIN_OUTCOMES = List.of("OK", "PAY-5009", "PAY-5006");

    @TestConfiguration(proxyBeanMethods = false)
    static class QaScriptedProviderConfig {

        @Bean
        ScriptedPaymentProvider qaScriptedPaymentProvider() {
            return new ScriptedPaymentProvider();
        }
    }

    @DynamicPropertySource
    static void qaProperties(DynamicPropertyRegistry registry) {
        registry.add("shop.payment.stripe.webhook-secret", () -> WEBHOOK_SECRET);
        registry.add("payment.compensation.interval-ms", () -> "3600000");
    }

    @Autowired private PaymentService paymentService;
    @Autowired private PaymentRepository paymentRepository;
    @Autowired private PaymentWriter writer;
    @Autowired private PaymentCompensationScheduler scheduler;
    @Autowired private ScriptedPaymentProvider scriptedProvider;
    @Autowired private WebhookEventService webhookEventService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MeterRegistry meterRegistry;
    @Autowired private OrderCancellationConsumer orderCancellationConsumer;
    @Autowired @Qualifier("stringKafkaTemplate") private KafkaTemplate<String, String> kafkaTemplate;
    @Autowired @Qualifier("orderLifecycleListenerFactory")
    private ConcurrentKafkaListenerContainerFactory<String, String> listenerFactory;

    @BeforeEach
    void resetScriptedProvider() {
        scriptedProvider.reset();
    }

    @Test
    void r2_t8_immediateAdminRetryAfterIndeterminate_withRealLease_isRejectedUntilLeaseExpires() {
        scriptedProvider.scriptCapture(PaymentProvider.ProviderResult.confirmed("pi_qa_r2_t8"));
        scriptedProvider.scriptRefund(PaymentProvider.ProviderResult.indeterminate("stripe-timeout"));
        UUID paymentId = createCaptured(UUID.randomUUID());
        String first = adminRefund(paymentId);
        System.out.println("QA-R2 T8 first=" + first + " lease=" + leaseUntil(paymentId));
        assertThat(first).isNotEqualTo("OK");
        scriptedProvider.scriptRefundLookup(Optional.of(true));
        String second = adminRefund(paymentId);
        System.out.println("QA-R2 T8 immediate second=" + second + " refundCalls=" + scriptedProvider.refundCalls().size());
        assertThat(scriptedProvider.refundCalls()).hasSize(1);
    }

    @Test
    void r2_t9_cumulativeZeroOnCaptured_isNoOp_eventProcessed_statusCaptured() {
        UUID paymentId = createCaptured(UUID.randomUUID());
        sendChargeRefunded("evt_r2_t9_" + paymentId, paymentId, 0L);
        Payment after = reload(paymentId);
        assertThat(after.getStatus()).isEqualTo(PaymentStatus.CAPTURED);
        assertThat(after.getRefundedAmount() == null || after.getRefundedAmount().signum() == 0).isTrue();
        assertThat(eventStatus("evt_r2_t9_" + paymentId)).isEqualTo("PROCESSED");
        assertThat(outboxCount(paymentId, "payment.partially_refunded.v1")).isZero();
    }

    private String eventStatus(String providerEventId) {
        return jdbc.queryForObject("SELECT status FROM payment_events WHERE provider_event_id = ?", String.class, providerEventId);
    }

    @Test
    void r2_t1_cumulative40then60_staysPartiallyRefunded_twoPartialOutboxRows_noRefundedRow() {
        UUID paymentId = createCaptured(UUID.randomUUID());
        sendChargeRefunded("evt_r2_t1_a_" + paymentId, paymentId, 4000L);
        sendChargeRefunded("evt_r2_t1_b_" + paymentId, paymentId, 6000L);
        Payment after = reload(paymentId);
        System.out.println("QA-R2 T1 status=" + after.getStatus() + " refunded=" + after.getRefundedAmount());
        assertThat(after.getStatus()).isEqualTo(PaymentStatus.PARTIALLY_REFUNDED);
        assertThat(after.getRefundedAmount()).isEqualByComparingTo("60.00");
        assertThat(outboxCount(paymentId, "payment.partially_refunded.v1")).isEqualTo(2);
        assertThat(outboxCount(paymentId, REFUND_EVENT)).isZero();
        assertThat(eventStatus("evt_r2_t1_b_" + paymentId)).isEqualTo("PROCESSED");
        assertThat(scriptedProvider.refundCalls()).isEmpty();
    }

    @Test
    void r2_t2_cumulative40then100_endsRefunded_exactlyOnePaymentRefundedEvent() {
        UUID paymentId = createCaptured(UUID.randomUUID());
        sendChargeRefunded("evt_r2_t2_a_" + paymentId, paymentId, 4000L);
        sendChargeRefunded("evt_r2_t2_b_" + paymentId, paymentId, 10000L);
        Payment after = reload(paymentId);
        System.out.println("QA-R2 T2 status=" + after.getStatus() + " refunded=" + after.getRefundedAmount());
        assertThat(after.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(after.getRefundedAmount()).isEqualByComparingTo("100.00");
        assertThat(outboxCount(paymentId, REFUND_EVENT)).as("payment.refunded.v1 rows").isEqualTo(1);
        assertThat(outboxCount(paymentId, "payment.partially_refunded.v1")).isEqualTo(1);
        assertThat(eventStatus("evt_r2_t2_b_" + paymentId)).isEqualTo("PROCESSED");
        scheduler.compensate();
        assertThat(scriptedProvider.refundCalls()).as("no provider refund after webhook-driven REFUNDED").isEmpty();
        assertThat(outboxCount(paymentId, REFUND_EVENT)).isEqualTo(1);
    }

    @Test
    void r2_t3_cumulative60then40_isNoOp_eventProcessed_refundedStays60() {
        UUID paymentId = createCaptured(UUID.randomUUID());
        sendChargeRefunded("evt_r2_t3_a_" + paymentId, paymentId, 6000L);
        sendChargeRefunded("evt_r2_t3_b_" + paymentId, paymentId, 4000L);
        Payment after = reload(paymentId);
        assertThat(after.getStatus()).isEqualTo(PaymentStatus.PARTIALLY_REFUNDED);
        assertThat(after.getRefundedAmount()).isEqualByComparingTo("60.00");
        assertThat(eventStatus("evt_r2_t3_b_" + paymentId)).isEqualTo("PROCESSED");
        assertThat(outboxCount(paymentId, "payment.partially_refunded.v1")).isEqualTo(1);
        assertThat(outboxCount(paymentId, REFUND_EVENT)).isZero();
    }

    @Test
    void r2_t4_duplicateCumulative60_isNoOp_secondEventProcessed() {
        UUID paymentId = createCaptured(UUID.randomUUID());
        sendChargeRefunded("evt_r2_t4_a_" + paymentId, paymentId, 6000L);
        sendChargeRefunded("evt_r2_t4_b_" + paymentId, paymentId, 6000L);
        assertThat(reload(paymentId).getRefundedAmount()).isEqualByComparingTo("60.00");
        assertThat(eventStatus("evt_r2_t4_b_" + paymentId)).isEqualTo("PROCESSED");
        assertThat(outboxCount(paymentId, "payment.partially_refunded.v1")).isEqualTo(1);
    }

    @Test
    void r2_t5_firstAdminRefund_lookupSaysSucceeded_noProviderRefundCall() {
        scriptedProvider.scriptRefundLookup(Optional.of(true));
        UUID paymentId = createCaptured(UUID.randomUUID());
        String outcome = adminRefund(paymentId);
        System.out.println("QA-R2 T5 outcome=" + outcome + " refundCalls=" + scriptedProvider.refundCalls().size());
        assertThat(outcome).isEqualTo("OK");
        assertThat(scriptedProvider.refundCalls()).as("lookup-resolved refund must not call provider").isEmpty();
        assertThat(reload(paymentId).getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(outboxCount(paymentId, REFUND_EVENT)).isEqualTo(1);
        assertThat(leaseUntil(paymentId)).isNull();
    }

    @Test
    void r2_t5b_firstAdminRefund_lookupEmpty_callsProviderOnce() {
        UUID paymentId = createCaptured(UUID.randomUUID());
        assertThat(adminRefund(paymentId)).isEqualTo("OK");
        assertThat(scriptedProvider.refundCalls()).hasSize(1);
        assertThat(reload(paymentId).getStatus()).isEqualTo(PaymentStatus.REFUNDED);
    }

    @Test
    void r2_t6_providerResolutionFailure_leavesNoLease() {
        UUID paymentId = createCaptured(UUID.randomUUID());
        jdbc.update("UPDATE payments SET provider = 'NOPE' WHERE id = ?", paymentId);
        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(() -> paymentService.refund(paymentId));
        System.out.println("QA-R2 T6 thrown=" + (thrown == null ? "none" : thrown.getClass().getSimpleName() + ": " + thrown.getMessage()));
        assertThat(thrown).as("unregistered provider must fail").isNotNull();
        assertThat(leaseUntil(paymentId)).as("no lease after provider resolution failure").isNull();
        assertThat(scriptedProvider.refundCalls()).isEmpty();
        assertThat(reload(paymentId).getStatus()).isEqualTo(PaymentStatus.CAPTURED);
        jdbc.update("UPDATE payments SET provider = ? WHERE id = ?", SCRIPTED, paymentId);
        assertThat(adminRefund(paymentId)).as("retry after resolution works (no stale lease)").isEqualTo("OK");
    }

    @Test
    void r2_t7_manualReviewRow_isNotClaimedByScheduler_controlRowIs() {
        UUID manualOrder = UUID.randomUUID();
        UUID manualPayment = createCaptured(manualOrder);
        cancel(manualOrder, "PENDING");
        jdbc.update("UPDATE payments SET compensation_manual_review = true WHERE id = ?", manualPayment);
        UUID controlOrder = UUID.randomUUID();
        UUID controlPayment = createCaptured(controlOrder);
        cancel(controlOrder, "PENDING");
        double failedBefore = counter("failed");

        assertThat(paymentRepository.findDueCompensationIds(50)).doesNotContain(manualPayment).contains(controlPayment);
        scheduler.compensate();

        assertThat(reload(manualPayment).getStatus()).as("manual-review row untouched").isEqualTo(PaymentStatus.CAPTURED);
        assertThat(leaseUntil(manualPayment)).as("manual-review row has no lease").isNull();
        assertThat(reload(controlPayment).getStatus()).as("control row refunded").isEqualTo(PaymentStatus.REFUNDED);
        assertThat(scriptedProvider.refundCalls()).as("provider only called for control").hasSize(1);
        assertThat(counter("failed") - failedBefore).isZero();
    }

    private String adminRefund(UUID paymentId) {
        try {
            paymentService.refund(paymentId);
            return "OK";
        } catch (BusinessException ex) {
            return ex.getErrorCode();
        } catch (RuntimeException ex) {
            return "EXC:" + ex.getClass().getSimpleName();
        }
    }

    private UUID createCaptured(UUID orderId) {
        UUID id = paymentService.create(new CreatePaymentRequest(
                orderId, AMOUNT, "USD", UUID.randomUUID().toString(), null, SCRIPTED)).id();
        paymentService.capture(id);
        return id;
    }

    private void cancel(UUID orderId, String previousStatus) {
        writer.recordOrderCancellation(orderId, previousStatus, true, Instant.now());
    }

    private Payment reload(UUID paymentId) {
        return paymentRepository.findById(paymentId).orElseThrow();
    }

    private Object leaseUntil(UUID paymentId) {
        return jdbc.queryForObject("SELECT refund_lease_until FROM payments WHERE id = ?", Object.class, paymentId);
    }

    private int outboxCount(UUID aggregateId, String eventType) {
        Integer n = jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = ?",
                Integer.class, aggregateId, eventType);
        return n == null ? 0 : n;
    }

    private int cancellationRows(UUID orderId) {
        Integer n = jdbc.queryForObject(
                "SELECT count(*) FROM payment_order_cancellation WHERE order_id = ?", Integer.class, orderId);
        return n == null ? 0 : n;
    }

    private double counter(String outcome) {
        io.micrometer.core.instrument.Counter c = meterRegistry.find(REFUND_METRIC).tag("outcome", outcome).counter();
        return c == null ? 0d : c.count();
    }

    private void sendChargeRefunded(String eventId, UUID paymentId, long amountRefundedMinor) {
        byte[] raw = chargeRefundedBody(eventId, paymentId, amountRefundedMinor);
        webhookEventService.handleStripe(raw, signedHeader(raw));
    }

    private byte[] chargeRefundedBody(String eventId, UUID paymentId, long amountRefundedMinor) {
        return ("{\"id\":\"" + eventId + "\",\"object\":\"event\",\"type\":\"charge.refunded\","
                + "\"data\":{\"object\":{\"id\":\"ch_qa_t02\",\"object\":\"charge\",\"amount\":10000,"
                + "\"currency\":\"usd\",\"amount_refunded\":" + amountRefundedMinor + ","
                + "\"metadata\":{\"payment_id\":\"" + paymentId + "\"}}}}").getBytes(StandardCharsets.UTF_8);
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

    private static String cancelledJson(String eventId, UUID orderId, String previousStatus) {
        return "{\"eventId\":\"" + eventId + "\",\"eventType\":\"order.cancelled.v1\","
                + "\"occurredAt\":\"2026-12-01T10:00:00Z\",\"orderId\":\"" + orderId + "\","
                + "\"previousStatus\":\"" + previousStatus + "\",\"cancelledAt\":\"2026-12-01T10:00:01Z\","
                + "\"refunded\":false}";
    }

    private static void awaitTrue(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("condition not met within " + timeoutMs + " ms");
            }
            Thread.sleep(20);
        }
    }
}
