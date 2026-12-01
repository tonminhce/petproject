package com.shop.paymentservice.service;

import com.shop.paymentservice.constant.PaymentStatus;
import com.shop.paymentservice.entity.Payment;
import com.shop.paymentservice.entity.PaymentEvent;
import com.shop.paymentservice.outbox.PaymentEventPublisher;
import com.shop.paymentservice.repository.PaymentEventRepository;
import com.shop.paymentservice.repository.PaymentRepository;
import lombok.RequiredArgsConstructor;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
public class PaymentWriter {

    private final PaymentRepository repository;
    private final PaymentEventRepository eventRepository;
    private final PaymentEventPublisher publisher;

    @Transactional
    public Payment insert(Payment payment) {
        return repository.saveAndFlush(payment);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Payment insertIsolated(Payment payment) {
        return repository.saveAndFlush(payment);
    }

    @Transactional
    public Payment save(Payment payment) {
        return repository.save(payment);
    }

    @Transactional
    public Payment saveAndFlush(Payment payment) {
        return repository.saveAndFlush(payment);
    }

    public void publishLifecycleEvent(Payment payment, String eventType) {
        publisher.publish(payment, eventType);
    }

    @Transactional
    public PaymentEvent insertEvent(PaymentEvent event) {
        return eventRepository.saveAndFlush(event);
    }

    @Transactional
    public PaymentEvent markEventFailed(PaymentEvent event) {
        event.setStatus(PaymentEvent.STATUS_FAILED);
        return eventRepository.saveAndFlush(event);
    }

    @Transactional
    public PaymentEvent saveEvent(PaymentEvent event) {
        return eventRepository.saveAndFlush(event);
    }

    @Transactional
    public Payment completeWithEvent(Payment payment, PaymentEvent event, String outboxEventType) {
        event.setStatus(PaymentEvent.STATUS_PROCESSED);
        eventRepository.saveAndFlush(event);
        Payment saved = repository.saveAndFlush(payment);
        publisher.publish(saved, outboxEventType);
        return saved;
    }

    @Transactional
    public int claimRefundLease(UUID id) {
        return repository.claimRefundLease(id);
    }

    @Transactional
    public void releaseRefundLease(UUID id) {
        repository.releaseRefundLease(id);
    }

    @Transactional
    public Optional<Payment> completeRefund(UUID id) {
        Optional<Payment> loaded = repository.findById(id);
        if (loaded.isEmpty() || loaded.get().getStatus() == PaymentStatus.REFUNDED) {
            repository.releaseRefundLease(id);
            return Optional.empty();
        }
        Payment payment = loaded.get();
        payment.setPreviousStatus(payment.getStatus());
        payment.setStatus(PaymentStatus.REFUNDED);
        payment.setRefundedAmount(payment.getAmount());
        Payment saved = repository.saveAndFlush(payment);
        repository.releaseRefundLease(id);
        publishLifecycleEvent(saved, "payment.refunded.v1");
        return Optional.of(saved);
    }

    @Transactional
    public int recordCompensationFailure(UUID id, String error) {
        return repository.recordCompensationFailure(id, error);
    }

    @Transactional
    public int recordOrderCancellation(UUID orderId, String previousStatus, boolean refundEligible, Instant cancelledAt) {
        return repository.recordOrderCancellation(orderId, previousStatus, refundEligible, cancelledAt);
    }
}
