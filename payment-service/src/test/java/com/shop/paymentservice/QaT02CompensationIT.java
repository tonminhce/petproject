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
 * QA-T02 independent checks (QA-only, added by the QA agent). Scheduler interval is set high so the
 * only compensation runs are the explicit scheduler.compensate() calls made by these tests.
 */
class QaT02CompensationIT extends AbstractIntegrationTest {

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
    void r7_twentyIterations_adminPlusTwoSchedulerRuns_oneProviderCall_oneRefundRow_leaseCleared() throws Exception {
        List<String> adminOutcomes = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            for (int i = 1; i <= 20; i++) {
                scriptedProvider.reset();
                scriptedProvider.scriptCapture(PaymentProvider.ProviderResult.confirmed("pi_r7_" + i));
                scriptedProvider.scriptRefund(PaymentProvider.ProviderResult.confirmed("re_r7_" + i));
                scriptedProvider.scriptRefundDelay(Duration.ofMillis(150));
                UUID orderId = UUID.randomUUID();
                UUID paymentId = createCaptured(orderId);
                cancel(orderId, "PENDING");
                double failedBefore = counter("failed");

                CyclicBarrier barrier = new CyclicBarrier(3);
                Future<String> admin = pool.submit(() -> {
                    barrier.await();
                    return adminRefund(paymentId);
                });
                Future<Void> first = pool.submit(() -> {
                    barrier.await();
                    scheduler.compensate();
                    return null;
                });
                Future<Void> second = pool.submit(() -> {
                    barrier.await();
                    scheduler.compensate();
                    return null;
                });
                String outcome = admin.get(60, TimeUnit.SECONDS);
                first.get(60, TimeUnit.SECONDS);
                second.get(60, TimeUnit.SECONDS);
                adminOutcomes.add(i + ":" + outcome);

                assertThat(outcome).as("iteration %d admin outcome", i).isIn(ALLOWED_ADMIN_OUTCOMES);
                assertThat(scriptedProvider.refundCalls()).as("iteration %d provider invocations", i).hasSize(1);
                assertThat(scriptedProvider.refundAmounts()).as("iteration %d", i).hasSize(1);
                assertThat(scriptedProvider.refundAmounts().get(0)).as("iteration %d refund amount", i)
                        .isEqualByComparingTo(AMOUNT);
                Payment after = reload(paymentId);
                assertThat(after.getStatus()).as("iteration %d status", i).isEqualTo(PaymentStatus.REFUNDED);
                assertThat(after.getRefundedAmount()).as("iteration %d refunded amount", i)
                        .isEqualByComparingTo(AMOUNT);
                assertThat(leaseUntil(paymentId)).as("iteration %d lease cleared", i).isNull();
                assertThat(outboxCount(paymentId, REFUND_EVENT)).as("iteration %d refund outbox rows", i).isEqualTo(1);
                assertThat(counter("failed") - failedBefore).as("iteration %d scheduler failures", i).isZero();
            }
        } finally {
            pool.shutdownNow();
        }
        Path out = Path.of("target", "qa-t02", "r7-admin-outcomes.txt");
        Files.createDirectories(out.getParent());
        Files.writeString(out, String.join("\n", adminOutcomes) + "\n");
        System.out.println("QA-T02 R7 admin outcomes over 20 iterations: " + adminOutcomes);
    }

    @Test
    void r7_loserWhileWinnerInFlight_gets409_PAY5009_thenLateLoserGets409() throws Exception {
        scriptedProvider.scriptRefundDelay(Duration.ofMillis(1500));
        UUID orderId = UUID.randomUUID();
        UUID paymentId = createCaptured(orderId);
        cancel(orderId, "PENDING");

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Void> winner = pool.submit(() -> {
                scheduler.compensate();
                return null;
            });
            awaitTrue(() -> scriptedProvider.refundCalls().size() == 1, 15_000);
            assertThat(leaseUntil(paymentId)).as("lease held while provider call is in flight").isNotNull();

            BusinessException inFlight = catchThrowableOfType(() -> paymentService.refund(paymentId),
                    BusinessException.class);
            assertThat(inFlight).as("in-flight loser must be rejected").isNotNull();
            assertThat(inFlight.getErrorCode()).as("in-flight loser code").isEqualTo("PAY-5009");
            assertThat(inFlight.getStatus()).as("in-flight loser HTTP status").isEqualTo(HttpStatus.CONFLICT);
            winner.get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        BusinessException late = catchThrowableOfType(() -> paymentService.refund(paymentId), BusinessException.class);
        assertThat(late).as("late caller after completion must be rejected").isNotNull();
        System.out.println("QA-T02 R7 late loser code after completion: " + late.getErrorCode()
                + " status " + late.getStatus());
        assertThat(late.getStatus()).as("late loser HTTP status").isEqualTo(HttpStatus.CONFLICT);
        assertThat(scriptedProvider.refundCalls()).as("provider invocations").hasSize(1);
        assertThat(reload(paymentId).getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(leaseUntil(paymentId)).as("lease cleared").isNull();
        assertThat(outboxCount(paymentId, REFUND_EVENT)).isEqualTo(1);
    }

    @Test
    void r4_partialRefundThenCancel_refundsRemainderOnly_andReachesRefunded() {
        UUID orderId = UUID.randomUUID();
        UUID paymentId = createCaptured(orderId);
        sendChargeRefunded("evt_qa_r4_single_" + paymentId, paymentId, 4000L);
        assertThat(reload(paymentId).getStatus()).isEqualTo(PaymentStatus.PARTIALLY_REFUNDED);

        cancel(orderId, "CONFIRMED");
        scheduler.compensate();

        Payment after = reload(paymentId);
        assertThat(after.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(after.getRefundedAmount()).isEqualByComparingTo(AMOUNT);
        assertThat(scriptedProvider.refundAmounts()).hasSize(1);
        assertThat(scriptedProvider.refundAmounts().get(0)).isEqualByComparingTo(new BigDecimal("60.00"));
        assertThat(outboxCount(paymentId, REFUND_EVENT)).isEqualTo(1);
    }

    @Test
    void r4_twoCumulativePartialWebhooks_refundedAmountMatchesStripeCumulativeTotal() {
        UUID orderId = UUID.randomUUID();
        UUID paymentId = createCaptured(orderId);
        sendChargeRefunded("evt_qa_r4_a_" + paymentId, paymentId, 4000L);
        assertThat(reload(paymentId).getRefundedAmount()).isEqualByComparingTo("40.00");
        sendChargeRefunded("evt_qa_r4_b_" + paymentId, paymentId, 6000L);
        Payment after = reload(paymentId);
        System.out.println("QA-T02 R4 after cumulative webhooks 40 then 60: status=" + after.getStatus()
                + " refunded=" + after.getRefundedAmount());
        assertThat(after.getRefundedAmount())
                .as("amount_refunded is cumulative (Stripe): second webhook must set 60.00, not add to 40.00")
                .isEqualByComparingTo("60.00");
    }

    @Test
    void r5_chargeRefundedAfterCompensation_marksWebhookProcessed_andAddsNoRefundRow() {
        scriptedProvider.scriptCapture(PaymentProvider.ProviderResult.confirmed("pi_qa_r5"));
        UUID orderId = UUID.randomUUID();
        UUID paymentId = createCaptured(orderId);
        cancel(orderId, "PENDING");
        scheduler.compensate();
        assertThat(reload(paymentId).getStatus()).isEqualTo(PaymentStatus.REFUNDED);

        String eventId = "evt_qa_r5_" + paymentId;
        sendChargeRefunded(eventId, paymentId, 10000L);

        String eventStatus = jdbc.queryForObject(
                "SELECT status FROM payment_events WHERE provider_event_id = ?", String.class, eventId);
        assertThat(eventStatus).as("webhook event row status").isEqualTo("PROCESSED");
        assertThat(outboxCount(paymentId, REFUND_EVENT)).as("refund outbox rows").isEqualTo(1);
        assertThat(scriptedProvider.refundCalls()).as("provider invocations").hasSize(1);
    }

    @Test
    void r8_adminRetryAfterIndeterminate_resolvesByLookupBeforeSecondProviderCall() {
        scriptedProvider.scriptCapture(PaymentProvider.ProviderResult.confirmed("pi_qa_r8"));
        scriptedProvider.scriptRefund(PaymentProvider.ProviderResult.indeterminate("stripe-timeout"));
        UUID orderId = UUID.randomUUID();
        UUID paymentId = createCaptured(orderId);

        BusinessException first = catchThrowableOfType(() -> paymentService.refund(paymentId), BusinessException.class);
        assertThat(first).as("first admin attempt surfaces INDETERMINATE").isNotNull();
        assertThat(scriptedProvider.refundCalls()).hasSize(1);

        jdbc.update("UPDATE payments SET refund_lease_until = NULL WHERE id = ?", paymentId);
        scriptedProvider.scriptRefundLookup(Optional.of(true));
        scriptedProvider.scriptRefund(PaymentProvider.ProviderResult.confirmed("re_qa_r8"));
        paymentService.refund(paymentId);

        assertThat(scriptedProvider.refundCalls())
                .as("R8: lookup must resolve the INDETERMINATE refund before a second provider call")
                .hasSize(1);
        assertThat(reload(paymentId).getStatus()).isEqualTo(PaymentStatus.REFUNDED);
    }

    @Test
    void r13_realKafka_twoCancelledEventsDifferentEventIds_produceOneRow_keepingFirstPreviousStatus() throws Exception {
        UUID orderId = UUID.randomUUID();
        kafkaTemplate.send(ORDER_TOPIC, orderId.toString(),
                cancelledJson("evt-" + UUID.randomUUID(), orderId, "PENDING")).get(30, TimeUnit.SECONDS);
        kafkaTemplate.send(ORDER_TOPIC, orderId.toString(),
                cancelledJson("evt-" + UUID.randomUUID(), orderId, "CONFIRMED")).get(30, TimeUnit.SECONDS);

        awaitTrue(() -> cancellationRows(orderId) >= 1, 90_000);
        Thread.sleep(5_000);
        assertThat(cancellationRows(orderId)).as("rows for order").isEqualTo(1);
        String previous = jdbc.queryForObject(
                "SELECT previous_status FROM payment_order_cancellation WHERE order_id = ?", String.class, orderId);
        assertThat(previous).isEqualTo("PENDING");
    }

    @Test
    void r12_listenerIsBoundToPaymentGroupAndTopic_andFactoryUsesEarliest() throws Exception {
        KafkaListener ann = OrderCancellationConsumer.class
                .getMethod("onMessage", String.class, MessageHeaders.class)
                .getAnnotation(KafkaListener.class);
        assertThat(ann).isNotNull();
        assertThat(ann.groupId()).isEqualTo("payment-service-order-group");
        assertThat(ann.topics()).containsExactly(ORDER_TOPIC);
        assertThat(ann.containerFactory()).isEqualTo("orderLifecycleListenerFactory");
        Map<String, Object> props = listenerFactory.getConsumerFactory().getConfigurationProperties();
        assertThat(props.get(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG)).isEqualTo("earliest");
        assertThat(orderCancellationConsumer).isNotNull();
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
