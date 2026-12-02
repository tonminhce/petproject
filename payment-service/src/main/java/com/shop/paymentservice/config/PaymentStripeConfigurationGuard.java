package com.shop.paymentservice.config;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

import java.util.Locale;

@Configuration
public class PaymentStripeConfigurationGuard {

    private static final String STRIPE_PROVIDER = "stripe";
    private static final String TEST_KEY_PREFIX = "sk_test_";
    private static final String PRODUCTION_PROFILE = "prod";

    private final String provider;
    private final PaymentStripeProperties stripeProperties;
    private final Environment environment;

    public PaymentStripeConfigurationGuard(
            @Value("${shop.payment.provider:}") String provider,
            PaymentStripeProperties stripeProperties,
            Environment environment) {
        this.provider = provider;
        this.stripeProperties = stripeProperties;
        this.environment = environment;
    }

    @PostConstruct
    void refuseUnsafeStripeConfiguration() {
        if (STRIPE_PROVIDER.equalsIgnoreCase(provider == null ? "" : provider.trim())
                && !stripeProperties.isConfigured()) {
            throw new IllegalStateException(
                    "Stripe is the selected payment provider but shop.payment.stripe.secret-key "
                            + "(SHOP_PAYMENT_STRIPE_SECRET_KEY) is blank");
        }
        if (stripeProperties.isLiveKey()
                && (stripeProperties.sandbox() || stripeProperties.autoConfirmSandbox())) {
            throw new IllegalStateException(
                    "Stripe sandbox and auto-confirm must be disabled when a live mode secret key is configured "
                            + "(SHOP_PAYMENT_STRIPE_SANDBOX, SHOP_PAYMENT_STRIPE_AUTO_CONFIRM_SANDBOX)");
        }
        if (stripeProperties.secretKey().toLowerCase(Locale.ROOT).startsWith(TEST_KEY_PREFIX)
                && environment.acceptsProfiles(Profiles.of(PRODUCTION_PROFILE))) {
            throw new IllegalStateException(
                    "A test mode Stripe secret key is not allowed under the prod profile");
        }
    }
}
