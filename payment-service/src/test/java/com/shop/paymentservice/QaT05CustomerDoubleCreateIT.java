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
import org.springframework.data.domain.PageRequest;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class QaT05CustomerDoubleCreateIT extends AbstractIntegrationTest {

    private static final String ALREADY_EXISTS = "PAY-5010";

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private PaymentRepository paymentRepository;

    private static CreatePaymentRequest customerRequest(UUID orderId, UUID user, String key, String amount) {
        return new CreatePaymentRequest(orderId, new BigDecimal(amount), "VND", key, user, "mock");
    }

    private static CreatePaymentRequest customerRequest(UUID orderId, UUID user, String key) {
        return customerRequest(orderId, user, key, "98.00");
    }

    private static String newKey(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    private Callable<Object> attempt(CyclicBarrier barrier, UUID orderId, UUID user, String amount) {
        return () -> {
            barrier.await(10, TimeUnit.SECONDS);
            try {
                return paymentService.create(customerRequest(orderId, user, newKey("qa-f"), amount));
            } catch (BusinessException ex) {
                return ex;
            }
        };
    }

    private long countForOrder(UUID orderId) {
        return paymentService.findAllByOrderId(orderId, PageRequest.of(0, 10)).getTotalElements();
    }

    @Test
    void sameCustomerSameAmountWithANewKeyReplaysTheExistingPayment() {
        UUID orderId = UUID.randomUUID();
        UUID user = UUID.randomUUID();

        PaymentResponse first = paymentService.create(customerRequest(orderId, user, newKey("qa-a")));
        PaymentResponse second = paymentService.create(customerRequest(orderId, user, newKey("qa-b")));

        assertThat(second.id()).isEqualTo(first.id());
        assertThat(countForOrder(orderId)).isEqualTo(1);
    }

    @Test
    void otherCustomerOnTheSameOrderIsRefusedWithConflict() {
        UUID orderId = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        UUID intruder = UUID.randomUUID();
        paymentService.create(customerRequest(orderId, owner, newKey("qa-owner")));

        Throwable thrown = catchThrowable(() ->
                paymentService.create(customerRequest(orderId, intruder, newKey("qa-intruder"))));

        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) thrown).getErrorCode()).isEqualTo(ALREADY_EXISTS);
        assertThat(countForOrder(orderId)).isEqualTo(1);
    }

    @Test
    void sameCustomerDifferentAmountIsRefusedWithConflict() {
        UUID orderId = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        paymentService.create(customerRequest(orderId, user, newKey("qa-amount-a"), "98.00"));

        Throwable thrown = catchThrowable(() ->
                paymentService.create(customerRequest(orderId, user, newKey("qa-amount-b"), "99.00")));

        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) thrown).getErrorCode()).isEqualTo(ALREADY_EXISTS);
        assertThat(countForOrder(orderId)).isEqualTo(1);
    }

    @Test
    void capturedPaymentStillBlocksANewCreateForTheOrder() {
        UUID orderId = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        PaymentResponse first = paymentService.create(customerRequest(orderId, user, newKey("qa-c")));
        paymentService.capture(first.id());

        PaymentResponse replay = paymentService.create(customerRequest(orderId, user, newKey("qa-d")));

        assertThat(replay.id()).isEqualTo(first.id());
        assertThat(replay.status()).isEqualTo(PaymentStatus.CAPTURED);
        assertThat(countForOrder(orderId)).isEqualTo(1);
    }

    @Test
    void failedPaymentDoesNotBlockANewCreateForTheOrder() {
        UUID orderId = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        Payment failed = paymentRepository.save(Payment.builder()
                .orderId(orderId)
                .userId(user)
                .amount(new BigDecimal("98.00"))
                .currency("VND")
                .status(PaymentStatus.FAILED)
                .provider("mock")
                .idempotencyKey(newKey("qa-failed"))
                .build());

        PaymentResponse fresh = paymentService.create(customerRequest(orderId, user, newKey("qa-fresh")));

        assertThat(fresh.id()).isNotEqualTo(failed.getId());
        assertThat(fresh.status()).isEqualTo(PaymentStatus.PENDING);
        assertThat(countForOrder(orderId)).isEqualTo(2);
    }

    @Test
    void concurrentDifferentKeysSameAmountPersistExactlyOnePayment() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<PaymentResponse> call = () -> {
                barrier.await(10, TimeUnit.SECONDS);
                return paymentService.create(customerRequest(orderId, user, newKey("qa-e")));
            };
            Future<PaymentResponse> f1 = pool.submit(call);
            Future<PaymentResponse> f2 = pool.submit(call);
            List<PaymentResponse> results = List.of(f1.get(30, TimeUnit.SECONDS), f2.get(30, TimeUnit.SECONDS));

            assertThat(results).extracting(PaymentResponse::id).containsOnly(results.get(0).id());
            assertThat(countForOrder(orderId)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentDifferentAmountsPersistOnePaymentAndRefuseTheOther() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Object> f1 = pool.submit(attempt(barrier, orderId, user, "98.00"));
            Future<Object> f2 = pool.submit(attempt(barrier, orderId, user, "99.00"));
            List<Object> outcomes = List.of(f1.get(30, TimeUnit.SECONDS), f2.get(30, TimeUnit.SECONDS));

            long created = outcomes.stream().filter(PaymentResponse.class::isInstance).count();
            List<BusinessException> refused = outcomes.stream()
                    .filter(BusinessException.class::isInstance)
                    .map(BusinessException.class::cast)
                    .toList();
            assertThat(created).isEqualTo(1);
            assertThat(refused).hasSize(1);
            assertThat(refused.get(0).getErrorCode()).isEqualTo(ALREADY_EXISTS);
            assertThat(countForOrder(orderId)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void customerKeyCollisionAcrossUsersIsRefusedBecauseKeyUniquenessIsGlobal() {
        UUID orderA = UUID.randomUUID();
        UUID orderB = UUID.randomUUID();
        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        String sharedKey = newKey("qa-shared");

        paymentService.create(customerRequest(orderA, userA, sharedKey));

        Throwable thrown = catchThrowable(() -> paymentService.create(customerRequest(orderB, userB, sharedKey)));
        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(countForOrder(orderB)).isZero();
    }
}
