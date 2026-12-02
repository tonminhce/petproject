package com.shop.paymentservice.support;

import com.shop.paymentservice.provider.PaymentProvider;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class ScriptedPaymentProvider implements PaymentProvider {

    private final AtomicReference<ProviderResult> captureResult =
            new AtomicReference<>(ProviderResult.confirmed("scripted-capture"));
    private final AtomicReference<ProviderResult> refundResult =
            new AtomicReference<>(ProviderResult.confirmed("scripted-refund"));
    private final List<String> refundCalls = new CopyOnWriteArrayList<>();
    private final List<BigDecimal> refundAmounts = new CopyOnWriteArrayList<>();
    private final AtomicReference<Duration> refundDelay = new AtomicReference<>(Duration.ZERO);
    private final AtomicReference<Optional<Boolean>> refundLookup = new AtomicReference<>(Optional.empty());
    private final AtomicReference<CountDownLatch> refundRendezvous = new AtomicReference<>();

    @Override
    public String name() {
        return "scripted";
    }

    @Override
    public ProviderResult capture(UUID paymentId, BigDecimal amount, String currency, String idempotencyKey) {
        return captureResult.get();
    }

    @Override
    public ProviderResult refund(UUID paymentId, BigDecimal amount, String idempotencyKey) {
        refundCalls.add(paymentId + ":no-intent-id");
        refundAmounts.add(amount);
        pauseRefund();
        return refundResult.get();
    }

    @Override
    public ProviderResult refund(UUID paymentId, BigDecimal amount, String idempotencyKey, String providerIntentId) {
        refundCalls.add(paymentId + ":" + providerIntentId);
        refundAmounts.add(amount);
        pauseRefund();
        return refundResult.get();
    }

    public void scriptCapture(ProviderResult result) {
        captureResult.set(result);
    }

    @Override
    public Optional<Boolean> refundSucceeded(String providerIntentId, BigDecimal amount) {
        return refundLookup.get();
    }

    public void scriptRefundLookup(Optional<Boolean> succeeded) {
        refundLookup.set(succeeded);
    }

    public void scriptRefund(ProviderResult result) {
        refundResult.set(result);
    }

    public List<BigDecimal> refundAmounts() {
        return List.copyOf(refundAmounts);
    }

    public void scriptRefundDelay(Duration delay) {
        refundDelay.set(delay);
    }

    public void scriptRefundRendezvous(int parties) {
        refundRendezvous.set(new CountDownLatch(parties));
    }

    private void pauseRefund() {
        CountDownLatch rendezvous = refundRendezvous.get();
        if (rendezvous != null) {
            rendezvous.countDown();
            try {
                rendezvous.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        long millis = refundDelay.get().toMillis();
        if (millis > 0) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public List<String> refundCalls() {
        return List.copyOf(refundCalls);
    }

    public void reset() {
        captureResult.set(ProviderResult.confirmed("scripted-capture"));
        refundResult.set(ProviderResult.confirmed("scripted-refund"));
        refundCalls.clear();
        refundAmounts.clear();
        refundDelay.set(Duration.ZERO);
        refundLookup.set(Optional.empty());
        refundRendezvous.set(null);
    }
}
