package com.shop.paymentservice;

import com.shop.paymentservice.constant.PaymentStatus;
import com.shop.paymentservice.dto.CreatePaymentRequest;
import com.shop.paymentservice.dto.PaymentResponse;
import com.shop.paymentservice.entity.PaymentEvent;
import com.shop.paymentservice.outbox.PaymentEventPublisher;
import com.shop.paymentservice.repository.PaymentEventRepository;
import com.shop.paymentservice.repository.PaymentRepository;
import com.shop.paymentservice.service.PaymentService;
import com.shop.paymentservice.support.AbstractIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;

class QaT04CaptureRollbackIT extends AbstractIntegrationTest {

    @Autowired
    private PaymentService paymentService;
    @Autowired
    private PaymentRepository paymentRepository;
    @Autowired
    private PaymentEventRepository paymentEventRepository;
    @MockitoSpyBean
    private PaymentEventPublisher publisher;

    @AfterEach
    void resetSpy() {
        Mockito.reset(publisher);
    }

    @Test
    void qaP04_failureAfterTheAuditInsertRollsBackBothTheCaptureAndTheAuditRow() {
        PaymentResponse created = paymentService.create(new CreatePaymentRequest(
                UUID.randomUUID(), new BigDecimal("7.00"), "USD", "qa-t04-rb-" + UUID.randomUUID()));
        UUID id = created.id();
        doThrow(new IllegalStateException("qa-injected outbox failure")).when(publisher).publish(any(), anyString());

        assertThatThrownBy(() -> paymentService.capture(id)).hasStackTraceContaining("qa-injected outbox failure");

        assertThat(paymentRepository.findById(id).orElseThrow().getStatus()).isEqualTo(PaymentStatus.PENDING);
        List<PaymentEvent> rows = paymentEventRepository.findAll().stream()
                .filter(e -> ("capture:" + id).equals(e.getProviderEventId())).toList();
        assertThat(rows).isEmpty();
    }
}
