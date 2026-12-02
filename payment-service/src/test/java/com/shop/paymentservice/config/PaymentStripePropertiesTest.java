package com.shop.paymentservice.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PaymentStripePropertiesTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(PaymentStripePropertiesTest.PropsConfig.class);

    @Test
    void bindsEveryKeyFromShopPaymentStripeBlock() {
        contextRunner.withPropertyValues(
                        "shop.payment.stripe.secret-key=sk_test_123",
                        "shop.payment.stripe.webhook-secret=whsec_123",
                        "shop.payment.stripe.api-version=2024-06-20",
                        "shop.payment.stripe.api-base=http://stripe-mock:12111",
                        "shop.payment.stripe.connect=true")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(PaymentStripeProperties.class);
                    PaymentStripeProperties props = ctx.getBean(PaymentStripeProperties.class);
                    assertThat(props.secretKey()).isEqualTo("sk_test_123");
                    assertThat(props.webhookSecret()).isEqualTo("whsec_123");
                    assertThat(props.apiVersion()).isEqualTo("2024-06-20");
                    assertThat(props.apiBase()).isEqualTo("http://stripe-mock:12111");
                    assertThat(props.connect()).isTrue();
                });
    }

    @Test
    void defaultsAreBlankKeysAndPinnedVersionAndNoConnect() {
        contextRunner.run(ctx -> {
            PaymentStripeProperties props = ctx.getBean(PaymentStripeProperties.class);
            assertThat(props.secretKey()).isEmpty();
            assertThat(props.webhookSecret()).isEmpty();
            assertThat(props.apiVersion()).isEqualTo("2024-06-20");
            assertThat(props.apiBase()).isEmpty();
            assertThat(props.connect()).isFalse();
        });
    }

    @Test
    void configuredKeyMeansStripeActivating() {
        PaymentStripeProperties configured = PaymentStripeProperties.of(
                "sk_test_123", "whsec_123", "2024-06-20", "", false);
        PaymentStripeProperties blank = PaymentStripeProperties.of(
                "", "whsec_123", "2024-06-20", "", false);
        assertThat(configured.isConfigured()).isTrue();
        assertThat(blank.isConfigured()).isFalse();
    }

    @Test
    void apiVersionDriftFromSdkConstantIsDetected() {
        String sdkVersion = com.stripe.Stripe.API_VERSION;
        PaymentStripeProperties drifted = PaymentStripeProperties.of(
                "sk_test_123", "whsec_123", "1900-01-01", "", false);
        PaymentStripeProperties aligned = PaymentStripeProperties.of(
                "sk_test_123", "whsec_123", sdkVersion, "", false);
        PaymentStripeProperties blankKey = PaymentStripeProperties.of(
                "", "whsec_123", "1900-01-01", "", false);
        assertThat(drifted.isVersionDriftedFromSdk()).isTrue();
        assertThat(aligned.isVersionDriftedFromSdk()).isFalse();
        assertThat(blankKey.isVersionDriftedFromSdk()).isFalse();
    }

    @Test
    void blankApiBaseKeepsTheProviderEndpointUntouched() {
        PaymentStripeProperties props = PaymentStripeProperties.of(
                "sk_test_123", "whsec_123", "2024-06-20", "  ", false);
        assertThat(props.apiBase()).isEmpty();
    }

    @Test
    void blankApiVersionFallsBackToFleetPinnedVersion() {
        PaymentStripeProperties props = PaymentStripeProperties.of(
                "sk_test_123", "whsec_123", " ", "", false);
        assertThat(props.apiVersion()).isEqualTo("2024-06-20");
    }

    @Test
    void liveKeyIsNeverTreatedAsSandbox() {
        PaymentStripeProperties live = new PaymentStripeProperties(
                "sk_live_123", "whsec_123", "2024-06-20", "", false, true, true, "pm_card_visa");
        assertThat(live.isSandbox()).isFalse();
    }

    @Test
    void shippedYamlDefaultsDisableSandboxAndAutoConfirm() throws IOException {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"));
        PropertySource<?> yaml = sources.get(0);
        assertThat(yaml.getProperty("shop.payment.stripe.sandbox"))
                .isEqualTo("${SHOP_PAYMENT_STRIPE_SANDBOX:false}");
        assertThat(yaml.getProperty("shop.payment.stripe.auto-confirm-sandbox"))
                .isEqualTo("${SHOP_PAYMENT_STRIPE_AUTO_CONFIRM_SANDBOX:false}");
    }

    @EnableConfigurationProperties(PaymentStripeProperties.class)
    static class PropsConfig {
    }
}
