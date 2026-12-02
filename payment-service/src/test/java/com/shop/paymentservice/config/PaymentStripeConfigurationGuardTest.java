package com.shop.paymentservice.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

class PaymentStripeConfigurationGuardTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(PaymentStripeConfigurationGuard.class, PropsConfig.class);

    @Configuration
    @EnableConfigurationProperties(PaymentStripeProperties.class)
    static class PropsConfig {
    }

    @Test
    void liveKeyWithSandboxFlagIsRejected() {
        contextRunner.withPropertyValues(
                        "shop.payment.provider=stripe",
                        "shop.payment.stripe.secret-key=sk_live_123",
                        "shop.payment.stripe.sandbox=true",
                        "shop.payment.stripe.auto-confirm-sandbox=false")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasStackTraceContaining("live mode secret key");
                });
    }

    @Test
    void liveKeyWithAutoConfirmSandboxIsRejected() {
        contextRunner.withPropertyValues(
                        "shop.payment.provider=stripe",
                        "shop.payment.stripe.secret-key=sk_live_123",
                        "shop.payment.stripe.sandbox=false",
                        "shop.payment.stripe.auto-confirm-sandbox=true")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasStackTraceContaining("live mode secret key");
                });
    }

    @Test
    void testKeyUnderProdProfileIsRejected() {
        contextRunner.withPropertyValues(
                        "spring.profiles.active=prod",
                        "shop.payment.provider=stripe",
                        "shop.payment.stripe.secret-key=sk_test_123")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasStackTraceContaining("test mode Stripe secret key");
                });
    }

    @Test
    void stripeSelectedWithoutSecretKeyIsRejected() {
        contextRunner.withPropertyValues(
                        "shop.payment.provider=stripe",
                        "shop.payment.stripe.secret-key=")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasStackTraceContaining("shop.payment.stripe.secret-key");
                });
    }

    @Test
    void devSandboxWithTestKeyStarts() {
        contextRunner.withPropertyValues(
                        "shop.payment.provider=stripe",
                        "shop.payment.stripe.secret-key=sk_test_123",
                        "shop.payment.stripe.sandbox=true",
                        "shop.payment.stripe.auto-confirm-sandbox=true")
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    void liveKeyWithSandboxDisabledIsNotRejectedByThisGuard() {
        contextRunner.withPropertyValues(
                        "shop.payment.provider=stripe",
                        "shop.payment.stripe.secret-key=sk_live_123",
                        "shop.payment.stripe.sandbox=false",
                        "shop.payment.stripe.auto-confirm-sandbox=false")
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    void placeholderKeyUnderProdProfileIsRejected() {
        contextRunner.withPropertyValues(
                        "spring.profiles.active=prod",
                        "shop.payment.provider=stripe",
                        "shop.payment.stripe.secret-key=stripe_sandbox_key",
                        "shop.payment.stripe.sandbox=false",
                        "shop.payment.stripe.auto-confirm-sandbox=false")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasStackTraceContaining("sk_live_ or rk_live_");
                });
    }

    @Test
    void liveKeyUnderProdProfileStarts() {
        contextRunner.withPropertyValues(
                        "spring.profiles.active=prod",
                        "shop.payment.provider=stripe",
                        "shop.payment.stripe.secret-key=sk_live_123",
                        "shop.payment.stripe.sandbox=false",
                        "shop.payment.stripe.auto-confirm-sandbox=false")
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    void restrictedLiveKeyUnderProdProfileStarts() {
        contextRunner.withPropertyValues(
                        "spring.profiles.active=prod",
                        "shop.payment.provider=stripe",
                        "shop.payment.stripe.secret-key=rk_live_123",
                        "shop.payment.stripe.sandbox=false",
                        "shop.payment.stripe.auto-confirm-sandbox=false")
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    void stripeNotSelectedWithoutSecretKeyStarts() {
        contextRunner.withPropertyValues("shop.payment.provider=mock")
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }
}
