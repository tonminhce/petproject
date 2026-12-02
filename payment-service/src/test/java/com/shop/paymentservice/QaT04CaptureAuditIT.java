package com.shop.paymentservice;

import com.shop.paymentservice.constant.PaymentStatus;
import com.shop.paymentservice.dto.CreatePaymentRequest;
import com.shop.paymentservice.dto.PaymentResponse;
import com.shop.paymentservice.entity.PaymentEvent;
import com.shop.paymentservice.repository.PaymentEventRepository;
import com.shop.paymentservice.repository.PaymentRepository;
import com.shop.paymentservice.service.PaymentService;
import com.shop.paymentservice.support.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class QaT04CaptureAuditIT extends AbstractIntegrationTest {

    @Autowired
    private PaymentService paymentService;
    @Autowired
    private PaymentRepository paymentRepository;
    @Autowired
    private PaymentEventRepository paymentEventRepository;

    private UUID newPendingPayment() {
        PaymentResponse created = paymentService.create(new CreatePaymentRequest(
                UUID.randomUUID(), new BigDecimal("12.00"), "USD", "qa-t04-" + UUID.randomUUID()));
        return created.id();
    }

    private List<PaymentEvent> captureRows(UUID id) {
        return paymentEventRepository.findAll().stream()
                .filter(e -> ("capture:" + id).equals(e.getProviderEventId()))
                .toList();
    }

    @Test
    void qaP01_captureCommitsOneProcessedAuditRowToTheDatabase() {
        UUID id = newPendingPayment();

        PaymentResponse captured = paymentService.capture(id);

        assertThat(captured.status()).isEqualTo(PaymentStatus.CAPTURED);
        assertThat(paymentRepository.findById(id).orElseThrow().getStatus()).isEqualTo(PaymentStatus.CAPTURED);
        List<PaymentEvent> rows = captureRows(id);
        assertThat(rows).hasSize(1);
        PaymentEvent row = rows.get(0);
        assertThat(row.getPaymentId()).isEqualTo(id);
        assertThat(row.getType()).isEqualTo("payment.captured.v1");
        assertThat(row.getStatus()).isEqualTo("PROCESSED");
        assertThat(row.getPayload()).contains("status=CAPTURED", "amount=12", "currency=USD");
    }

    @Test
    void qaP02_secondCaptureIsRejectedAndAddsNoSecondAuditRow() {
        UUID id = newPendingPayment();
        paymentService.capture(id);

        assertThatThrownBy(() -> paymentService.capture(id)).isInstanceOf(RuntimeException.class);

        assertThat(captureRows(id)).hasSize(1);
    }

    @Test
    void qaP03_concurrentCapturesOfOnePendingPaymentYieldExactlyOneAuditRow() throws Exception {
        UUID id = newPendingPayment();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier barrier = new CyclicBarrier(2);
        List<Future<String>> futures = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Callable<String> attempt = () -> {
                barrier.await(15, TimeUnit.SECONDS);
                try {
                    paymentService.capture(id);
                    return "OK";
                } catch (RuntimeException e) {
                    return "FAIL:" + e.getClass().getSimpleName();
                }
            };
            futures.add(pool.submit(attempt));
        }
        List<String> outcomes = new ArrayList<>();
        for (Future<String> f : futures) {
            outcomes.add(f.get(60, TimeUnit.SECONDS));
        }
        pool.shutdownNow();
        System.out.println("QA-P03 outcomes=" + outcomes);

        assertThat(outcomes.stream().filter("OK"::equals).count()).isEqualTo(1);
        assertThat(captureRows(id)).hasSize(1);
    }
}
