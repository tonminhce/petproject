package com.shop.paymentservice;

import com.shop.common.core.exception.BusinessException;
import com.shop.paymentservice.constant.PaymentStatus;
import com.shop.paymentservice.dto.CreatePaymentRequest;
import com.shop.paymentservice.dto.PaymentResponse;
import com.shop.paymentservice.entity.Payment;
import com.shop.paymentservice.repository.PaymentRepository;
import com.shop.paymentservice.service.PaymentService;
import com.shop.paymentservice.support.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;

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
import static org.assertj.core.api.Assertions.catchThrowable;

class QaR2T05DbIndexAndConcurrencyIT extends AbstractIntegrationTest {

    private static final String INDEX = "uk_payments_one_active_per_order";
    private static final String INDEX_DDL = "CREATE UNIQUE INDEX uk_payments_one_active_per_order ON payments (order_id)"
            + " WHERE deleted = false AND status IN ('PENDING', 'CAPTURED', 'PARTIALLY_REFUNDED', 'REFUNDED')";
    private static final String PRECHECK_SQL = "SELECT count(*) FROM (SELECT order_id FROM payments"
            + " WHERE deleted = false AND status IN ('PENDING', 'CAPTURED', 'PARTIALLY_REFUNDED', 'REFUNDED')"
            + " GROUP BY order_id HAVING count(*) > 1) duplicate_active_orders";

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private JdbcTemplate jdbc;

    private static Payment row(UUID orderId, UUID user, PaymentStatus status, String provider, String amount) {
        return Payment.builder()
                .orderId(orderId)
                .userId(user)
                .amount(new BigDecimal(amount))
                .currency("VND")
                .status(status)
                .provider(provider)
                .idempotencyKey("qa-r2-" + UUID.randomUUID())
                .build();
    }

    @Test
    void indexDefinitionMatchesTheActiveStatusSetAndIsPartialOnDeletedFalse() {
        String def = jdbc.queryForObject("SELECT indexdef FROM pg_indexes WHERE indexname = ?", String.class, INDEX);
        System.out.println("QA-R2 indexdef: " + def);
        assertThat(def).startsWith("CREATE UNIQUE INDEX").contains("(order_id)").contains("deleted = false");
        assertThat(def).contains("'PENDING'").contains("'CAPTURED'").contains("'PARTIALLY_REFUNDED'").contains("'REFUNDED'");
        assertThat(def).doesNotContain("'FAILED'");
    }

    @Test
    void databaseRejectsASecondActiveRowForOneOrderEvenWithoutTheServiceLock() {
        UUID order = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        paymentRepository.saveAndFlush(row(order, user, PaymentStatus.PENDING, "mock", "98"));

        assertThatThrownBy(() -> paymentRepository.saveAndFlush(row(order, user, PaymentStatus.CAPTURED, "mock", "98")))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void databaseAllowsAFailedRowAlongsideAPendingRow() {
        UUID order = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        paymentRepository.saveAndFlush(row(order, user, PaymentStatus.FAILED, "mock", "98"));
        paymentRepository.saveAndFlush(row(order, user, PaymentStatus.PENDING, "mock", "98"));

        assertThat(paymentService.findAllByOrderId(order, PageRequest.of(0, 10)).getTotalElements()).isEqualTo(2);
    }

    @Test
    void thirtyConcurrentDifferentKeyCreatesOnOneOrderYieldOneRowAndNoInfrastructureErrors() throws Exception {
        int n = 30;
        UUID order = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        CyclicBarrier barrier = new CyclicBarrier(n);
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            Callable<Object> task = () -> {
                barrier.await(30, TimeUnit.SECONDS);
                try {
                    return paymentService.create(new CreatePaymentRequest(order, new BigDecimal("98.00"), "VND",
                            "qa-r2-" + UUID.randomUUID(), user, "mock"));
                } catch (Throwable ex) {
                    return ex;
                }
            };
            List<Future<Object>> futures = new ArrayList<>();
            long started = System.nanoTime();
            for (int i = 0; i < n; i++) {
                futures.add(pool.submit(task));
            }
            List<Object> outcomes = new ArrayList<>();
            for (Future<Object> f : futures) {
                outcomes.add(f.get(120, TimeUnit.SECONDS));
            }
            long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
            long ok = outcomes.stream().filter(PaymentResponse.class::isInstance).count();
            List<String> failures = outcomes.stream().filter(o -> o instanceof Throwable)
                    .map(o -> o.getClass().getName() + ": " + ((Throwable) o).getMessage()).toList();
            System.out.println("QA-R2 30-way ok=" + ok + " failed=" + failures.size() + " elapsedMs=" + elapsedMs
                    + " sample=" + failures.stream().limit(3).toList());
            assertThat(failures).isEmpty();
            assertThat(ok).isEqualTo(n);
            assertThat(paymentService.findAllByOrderId(order, PageRequest.of(0, 10)).getTotalElements()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void stalePendingStripeRowIsNotReturnedToAMockProviderRetryWithTheSameAmount() {
        UUID order = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        paymentRepository.saveAndFlush(row(order, user, PaymentStatus.PENDING, "stripe", "98"));

        Throwable thrown = catchThrowable(() -> paymentService.create(new CreatePaymentRequest(order,
                new BigDecimal("98.00"), "VND", "qa-r2-retry-" + UUID.randomUUID(), user, "mock")));
        System.out.println("QA-R2 stale-same-amount-other-provider: " + thrown);
        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) thrown).getErrorCode()).isEqualTo("PAY-5010");
        assertThat(paymentService.findAllByOrderId(order, PageRequest.of(0, 10)).getTotalElements()).isEqualTo(1);
    }

    @Test
    void stalePendingRowWithADifferentAmountBlocksTheRetryWithConflict() {
        UUID order = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        paymentRepository.saveAndFlush(row(order, user, PaymentStatus.PENDING, "stripe", "98"));

        Throwable thrown = catchThrowable(() -> paymentService.create(new CreatePaymentRequest(order,
                new BigDecimal("99.00"), "VND", "qa-r2-retry-" + UUID.randomUUID(), user, "mock")));
        System.out.println("QA-R2 stale-different-amount: " + thrown);
        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) thrown).getErrorCode()).isEqualTo("PAY-5010");
    }

    @Test
    void precheckSqlFlagsDuplicateActiveRowsAndIndexRecreationFailsUntilResolved() {
        UUID clean = UUID.randomUUID();
        UUID dirty = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        jdbc.execute("DROP INDEX " + INDEX);
        try {
            paymentRepository.saveAndFlush(row(clean, user, PaymentStatus.FAILED, "mock", "98"));
            paymentRepository.saveAndFlush(row(clean, user, PaymentStatus.PENDING, "mock", "98"));
            assertThat(jdbc.queryForObject(PRECHECK_SQL, Long.class)).isZero();

            paymentRepository.saveAndFlush(row(dirty, user, PaymentStatus.PENDING, "mock", "98"));
            paymentRepository.saveAndFlush(row(dirty, user, PaymentStatus.CAPTURED, "mock", "98"));
            assertThat(jdbc.queryForObject(PRECHECK_SQL, Long.class)).isEqualTo(1L);
            assertThatThrownBy(() -> jdbc.execute(INDEX_DDL)).isInstanceOf(DataAccessException.class);
        } finally {
            jdbc.update("DELETE FROM payments WHERE order_id IN (?, ?)", clean, dirty);
            jdbc.execute(INDEX_DDL);
        }
        String def = jdbc.queryForObject("SELECT indexdef FROM pg_indexes WHERE indexname = ?", String.class, INDEX);
        assertThat(def).isNotNull();
    }
}
