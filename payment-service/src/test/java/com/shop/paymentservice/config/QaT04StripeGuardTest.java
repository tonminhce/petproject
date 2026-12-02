package com.shop.paymentservice.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

class QaT04StripeGuardTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PaymentStripeConfigurationGuard.class, PaymentProviderProductionGuard.class,
                    PropsConfig.class);

    @Configuration
    @EnableConfigurationProperties({PaymentStripeProperties.class, PaymentMoMoProperties.class,
            PaymentVNPayProperties.class})
    static class PropsConfig {
    }

    @Test
    void qaG01_restrictedLiveKeyWithSandboxFlagIsRefused() {
        runner.withPropertyValues("shop.payment.provider=stripe", "shop.payment.stripe.secret-key=rk_live_QA123",
                        "shop.payment.stripe.sandbox=true", "shop.payment.stripe.auto-confirm-sandbox=false")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void qaG02_restrictedLiveKeyWithAutoConfirmIsRefused() {
        runner.withPropertyValues("shop.payment.provider=stripe", "shop.payment.stripe.secret-key=rk_live_QA123",
                        "shop.payment.stripe.sandbox=false", "shop.payment.stripe.auto-confirm-sandbox=true")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void qaG03_secretLiveKeyWithSandboxFlagIsRefused() {
        runner.withPropertyValues("shop.payment.provider=stripe", "shop.payment.stripe.secret-key=sk_live_QA123",
                        "shop.payment.stripe.sandbox=true", "shop.payment.stripe.auto-confirm-sandbox=false")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void qaG04_productionModeWithPlaceholderKeyNoProfileIsRefused() {
        runner.withPropertyValues("shop.payment.provider=stripe", "shop.payment.production-mode=true",
                        "shop.payment.stripe.secret-key=stripe_sandbox_key",
                        "shop.payment.stripe.sandbox=false", "shop.payment.stripe.auto-confirm-sandbox=false")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void qaG05_productionModeWithTestKeyNoProfileIsRefused() {
        runner.withPropertyValues("shop.payment.provider=stripe", "shop.payment.production-mode=true",
                        "shop.payment.stripe.secret-key=sk_test_QA123",
                        "shop.payment.stripe.sandbox=false", "shop.payment.stripe.auto-confirm-sandbox=false")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void qaG06_prodProfileWithPlaceholderKeyIsRefused() {
        runner.withPropertyValues("spring.profiles.active=prod", "shop.payment.provider=stripe",
                        "shop.payment.stripe.secret-key=stripe_sandbox_key",
                        "shop.payment.stripe.sandbox=false", "shop.payment.stripe.auto-confirm-sandbox=false")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void qaG07_prodProfileWithTestKeyIsRefused() {
        runner.withPropertyValues("spring.profiles.active=prod", "shop.payment.provider=stripe",
                        "shop.payment.stripe.secret-key=sk_test_QA123",
                        "shop.payment.stripe.sandbox=false", "shop.payment.stripe.auto-confirm-sandbox=false")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void qaG08_prodProfileWithLiveKeyStarts() {
        runner.withPropertyValues("spring.profiles.active=prod", "shop.payment.provider=stripe",
                        "shop.payment.production-mode=true",
                        "shop.payment.stripe.secret-key=sk_live_QA123",
                        "shop.payment.stripe.sandbox=false", "shop.payment.stripe.auto-confirm-sandbox=false")
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    void qaG09_prodProfileWithRestrictedLiveKeyStarts() {
        runner.withPropertyValues("spring.profiles.active=prod", "shop.payment.provider=stripe",
                        "shop.payment.production-mode=true",
                        "shop.payment.stripe.secret-key=rk_live_QA123",
                        "shop.payment.stripe.sandbox=false", "shop.payment.stripe.auto-confirm-sandbox=false")
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    void qaG10_devPlaceholderWithSandboxFlagsStarts() {
        runner.withPropertyValues("shop.payment.provider=stripe",
                        "shop.payment.stripe.secret-key=stripe_sandbox_key",
                        "shop.payment.stripe.sandbox=true", "shop.payment.stripe.auto-confirm-sandbox=true")
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }
}
