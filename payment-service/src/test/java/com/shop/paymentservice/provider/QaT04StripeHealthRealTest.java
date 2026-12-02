package com.shop.paymentservice.provider;

import com.shop.paymentservice.config.PaymentStripeProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import static org.assertj.core.api.Assertions.assertThat;

@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "QA_STRIPE_NETWORK", matches = "true")
class QaT04StripeHealthRealTest {

    private static final String FAKE_TEST_KEY = "sk_test_QAINVALID0123456789abcdefGHIJ";

    @Test
    void qaH01_realStripeRejectsFakeTestKeyHealthIsDownWithoutFullKey() {
        Health health = new StripeHealthIndicator(
                PaymentStripeProperties.of(FAKE_TEST_KEY, "whsec_QA", "2024-06-20", "", false)).health();
        String details = String.valueOf(health.getDetails());
        System.out.println("QA-H01 status=" + health.getStatus() + " details=" + details);
        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).containsEntry("auth", "rejected");
        assertThat(details).doesNotContain(FAKE_TEST_KEY).doesNotContain("0123456789abcdefGHIJ");
    }

    @Test
    void qaH02_realStripeRejectsPlaceholderHealthIsDownWithAuthRejected() {
        Health health = new StripeHealthIndicator(
                PaymentStripeProperties.of("stripe_sandbox_key", "whsec_QA", "2024-06-20", "", false)).health();
        String details = String.valueOf(health.getDetails());
        System.out.println("QA-H02 status=" + health.getStatus() + " details=" + details);
        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).containsEntry("auth", "rejected");
        assertThat(details).doesNotContain("stripe_sandbox_key");
    }
}
