package com.shop.paymentservice.service.impls;

import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.paymentservice.constant.PaymentStatus;
import com.shop.paymentservice.dto.CreatePaymentRequest;
import com.shop.paymentservice.dto.PaymentResponse;
import com.shop.paymentservice.entity.Payment;
import com.shop.paymentservice.entity.PaymentEvent;
import com.shop.paymentservice.provider.PaymentProvider;
import com.shop.paymentservice.provider.PaymentProvider.ProviderResult;
import com.shop.paymentservice.provider.PaymentProviderFactory;
import com.shop.paymentservice.repository.PaymentRepository;
import com.shop.paymentservice.service.PaymentService;
import com.shop.paymentservice.service.PaymentWriter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Service
@Slf4j
public class PaymentServiceImpl implements PaymentService {

    private static final String CAPTURED_EVENT_TYPE = "payment.captured.v1";

    private final PaymentRepository repository;
    private final PaymentWriter writer;
    private final PaymentProvider defaultProvider;
    private final PaymentProviderFactory providerFactory;

    @Autowired
    public PaymentServiceImpl(PaymentRepository repository, PaymentWriter writer, PaymentProvider defaultProvider,
                              @Autowired(required = false) PaymentProviderFactory providerFactory) {
        this.repository = repository;
        this.writer = writer;
        this.defaultProvider = defaultProvider;
        this.providerFactory = providerFactory;
    }

    public PaymentServiceImpl(PaymentRepository repository, PaymentWriter writer, PaymentProvider defaultProvider) {
        this(repository, writer, defaultProvider, null);
    }

    private PaymentProvider resolveProviderForNewPayment(String requestedProvider) {
        if (requestedProvider == null || requestedProvider.isBlank()) {
            return defaultProvider;
        }
        return resolveRegisteredProvider(requestedProvider);
    }

    private PaymentProvider resolveRegisteredProvider(String requestedProvider) {
        if (requestedProvider == null || requestedProvider.isBlank()) {
            throw BusinessException.of(ErrorCode.PAYMENT_PROVIDER_REJECTED,
                    "A payment provider name is required");
        }
        if (providerFactory != null) {
            return providerFactory.getProvider(requestedProvider);
        }
        String wiredProviderName = defaultProvider.name();
        if (wiredProviderName == null || !wiredProviderName.equalsIgnoreCase(requestedProvider.trim())) {
            throw BusinessException.of(ErrorCode.PAYMENT_PROVIDER_REJECTED,
                    "Payment provider is not registered: " + requestedProvider);
        }
        return defaultProvider;
    }

    @Override
    public PaymentResponse create(CreatePaymentRequest req) {
        Optional<Payment> existing = (req.userId() != null)
                ? repository.findByIdempotencyKeyAndUserId(req.idempotencyKey(), req.userId())
                : repository.findByIdempotencyKey(req.idempotencyKey());
        if (existing.isPresent()) {
            return replay(existing.get(), req);
        }

        Optional<Payment> active = findActiveForOrder(req.orderId());
        if (active.isPresent()) {
            return sameOrderPayment(active.get(), req);
        }

        PaymentProvider provider = resolveProviderForNewPayment(req.provider());

        Payment payment = Payment.builder()
                .orderId(req.orderId())
                .userId(req.userId())
                .amount(req.amount())
                .currency(req.currency())
                .status(PaymentStatus.PENDING)
                .provider(provider.name())
                .idempotencyKey(req.idempotencyKey())
                .build();
        try {
            return PaymentResponse.from(writer.insertIsolated(payment));
        } catch (DataIntegrityViolationException ex) {
            Optional<Payment> winner = repository.findByIdempotencyKey(req.idempotencyKey());
            if (winner.isPresent()) {
                return replay(winner.get(), req);
            }
            return findActiveForOrder(req.orderId())
                    .map(current -> sameOrderPayment(current, req))
                    .orElseThrow(() -> ex);
        }
    }

    private Optional<Payment> findActiveForOrder(UUID orderId) {
        return repository.findFirstByOrderIdAndStatusInOrderByCreatedAtDesc(orderId, PaymentStatus.ACTIVE_ORDER_STATES);
    }

    private PaymentResponse sameOrderPayment(Payment active, CreatePaymentRequest req) {
        boolean sameCustomer = Objects.equals(active.getUserId(), req.userId());
        boolean sameAmount = active.getAmount() != null
                && req.amount() != null
                && active.getAmount().compareTo(req.amount()) == 0;
        boolean sameCurrency = Objects.equals(active.getCurrency(), req.currency());
        boolean sameProvider = providerMatches(active.getProvider(), req.provider());
        if (sameCustomer && sameAmount && sameCurrency && sameProvider) {
            return PaymentResponse.from(active);
        }
        log.warn("Order {} already holds active payment {} (status {}); refusing a second payment for requested amount {}",
                req.orderId(), active.getId(), active.getStatus(), req.amount());
        throw BusinessException.of(ErrorCode.PAYMENT_ALREADY_EXISTS, req.orderId());
    }

    private PaymentResponse replay(Payment payment, CreatePaymentRequest req) {
        if (!samePayload(payment, req)) {
            log.warn("Idempotency key {} reused with a different payload (stored order {} amount {}, requested order {} amount {}) - refusing the replay",
                    req.idempotencyKey(), payment.getOrderId(), payment.getAmount(), req.orderId(), req.amount());
            throw BusinessException.of(ErrorCode.PAYMENT_DUPLICATE_REQUEST, req.idempotencyKey());
        }
        return PaymentResponse.from(payment);
    }

    private boolean samePayload(Payment payment, CreatePaymentRequest req) {
        return Objects.equals(payment.getOrderId(), req.orderId())
                && Objects.equals(payment.getUserId(), req.userId())
                && Objects.equals(payment.getCurrency(), req.currency())
                && payment.getAmount() != null
                && req.amount() != null
                && payment.getAmount().compareTo(req.amount()) == 0
                && providerMatches(payment.getProvider(), req.provider());
    }

    private boolean providerMatches(String storedProvider, String requestedProvider) {
        String requested = requestedProvider == null || requestedProvider.isBlank()
                ? defaultProvider.name()
                : requestedProvider.trim();
        return requested != null && requested.equalsIgnoreCase(storedProvider);
    }

    @Override
    @Transactional
    public PaymentResponse capture(UUID id) {
        Payment payment = requirePayment(id);
        if (payment.getStatus() != PaymentStatus.PENDING) {
            throw BusinessException.of(ErrorCode.PAYMENT_INVALID_STATE, payment.getStatus());
        }
        PaymentProvider provider = resolveRegisteredProvider(payment.getProvider());
        ProviderResult result =
                provider.capture(payment.getId(), payment.getAmount(), payment.getCurrency(), payment.getIdempotencyKey());
        return switch (result.outcome()) {
            case CONFIRMED -> captureConfirmed(payment, result);
            case REQUIRES_CONFIRMATION -> awaitClientConfirmation(payment, result);
            case INDETERMINATE -> throw BusinessException.of(ErrorCode.SERVICE_UNAVAILABLE, result.providerEventId());
            case REJECTED -> throw BusinessException.of(ErrorCode.PAYMENT_PROVIDER_REJECTED, result.providerEventId());
        };
    }

    private PaymentResponse captureConfirmed(Payment payment, ProviderResult result) {
        payment.setPreviousStatus(PaymentStatus.PENDING);
        payment.setStatus(PaymentStatus.CAPTURED);
        if (result.providerEventId() != null && !result.providerEventId().isBlank()) {
            payment.setProviderIntentId(result.providerEventId());
        }
        Payment saved = writer.save(payment);
        writer.insertEvent(captureAuditEvent(payment));
        writer.publishLifecycleEvent(saved, CAPTURED_EVENT_TYPE);
        return PaymentResponse.from(saved);
    }

    private PaymentEvent captureAuditEvent(Payment payment) {
        return PaymentEvent.builder()
                .paymentId(payment.getId())
                .provider(payment.getProvider())
                .providerEventId("capture:" + payment.getId())
                .type(CAPTURED_EVENT_TYPE)
                .payload("status=" + PaymentStatus.CAPTURED + ";amount=" + payment.getAmount().toPlainString()
                        + ";currency=" + payment.getCurrency())
                .status(PaymentEvent.STATUS_PROCESSED)
                .build();
    }

    private PaymentResponse awaitClientConfirmation(Payment payment, ProviderResult result) {
        if (result.providerEventId() != null && !result.providerEventId().isBlank()) {
            payment.setProviderIntentId(result.providerEventId());
        }
        payment.setClientSecret(result.clientSecret());
        return PaymentResponse.from(writer.save(payment));
    }

    @Override
    public PaymentResponse refund(UUID id) {
        Payment before = requirePayment(id);
        if (before.getStatus() != PaymentStatus.CAPTURED && before.getStatus() != PaymentStatus.PARTIALLY_REFUNDED) {
            throw BusinessException.of(ErrorCode.REFUND_INVALID_STATE, before.getStatus());
        }
        PaymentProvider provider = resolveRegisteredProvider(before.getProvider());
        if (writer.claimRefundLease(id) == 0) {
            throw BusinessException.of(ErrorCode.REFUND_IN_PROGRESS, id);
        }
        Payment current = requirePayment(id);
        if (current.getStatus() != PaymentStatus.CAPTURED && current.getStatus() != PaymentStatus.PARTIALLY_REFUNDED) {
            writer.releaseRefundLease(id);
            throw BusinessException.of(ErrorCode.REFUND_INVALID_STATE, current.getStatus());
        }
        BigDecimal remaining = current.getAmount().subtract(current.getRefundedAmount());
        if (remaining.signum() <= 0) {
            writer.releaseRefundLease(id);
            throw BusinessException.of(ErrorCode.REFUND_INVALID_STATE, current.getStatus());
        }
        boolean alreadyRefunded;
        try {
            alreadyRefunded = provider.refundSucceeded(current.getProviderIntentId(), current.getAmount()).orElse(false);
        } catch (RuntimeException ex) {
            writer.releaseRefundLease(id);
            throw ex;
        }
        if (alreadyRefunded) {
            return completeRefundResponse(id);
        }
        ProviderResult result = provider.refund(current.getId(), remaining,
                "comp-" + current.getId() + "-" + remaining.toPlainString(), current.getProviderIntentId());
        switch (result.outcome()) {
            case CONFIRMED -> { }
            case INDETERMINATE -> throw BusinessException.of(ErrorCode.SERVICE_UNAVAILABLE, result.providerEventId());
            case REQUIRES_CONFIRMATION, REJECTED -> {
                writer.releaseRefundLease(id);
                throw BusinessException.of(ErrorCode.PAYMENT_PROVIDER_REJECTED, result.providerEventId());
            }
        }
        return completeRefundResponse(id);
    }

    private PaymentResponse completeRefundResponse(UUID id) {
        return writer.completeRefund(id)
                .map(PaymentResponse::from)
                .orElseGet(() -> PaymentResponse.from(requirePayment(id)));
    }

    @Override
    @Transactional(readOnly = true)
    public Page<PaymentResponse> findAllByOrderId(UUID orderId, Pageable pageable) {
        Page<Payment> page = orderId == null
                ? repository.findAllByOrderByCreatedAtDesc(pageable)
                : repository.findAllByOrderIdOrderByCreatedAtDesc(orderId, pageable);
        return page.map(PaymentResponse::from);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<PaymentResponse> findCapturedByOrderId(UUID orderId) {
        if (orderId == null) {
            return Optional.empty();
        }
        return repository.findFirstByOrderIdAndStatusOrderByCreatedAtDesc(orderId, PaymentStatus.CAPTURED)
                .map(PaymentResponse::from);
    }

    @Override
    @Transactional(readOnly = true)
    public PaymentResponse findById(UUID id) {
        return PaymentResponse.from(requirePayment(id));
    }

    private Payment requirePayment(UUID id) {
        return repository.findById(id)
                .orElseThrow(() -> BusinessException.of(ErrorCode.PAYMENT_NOT_FOUND, id));
    }
}
