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
    private static final String LIVE_KEY_PREFIX = "sk_live_";
    private static final String RESTRICTED_LIVE_KEY_PREFIX = "rk_live_";
    private static final String PRODUCTION_PROFILE = "prod";

    private final String provider;
    private final boolean productionMode;
    private final PaymentStripeProperties stripeProperties;
    private final Environment environment;

    public PaymentStripeConfigurationGuard(
            @Value("${shop.payment.provider:}") String provider,
            @Value("${shop.payment.production-mode:false}") boolean productionMode,
            PaymentStripeProperties stripeProperties,
            Environment environment) {
        this.provider = provider;
        this.productionMode = productionMode;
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
        boolean production = productionMode || environment.acceptsProfiles(Profiles.of(PRODUCTION_PROFILE));
        if (stripeProperties.secretKey().toLowerCase(Locale.ROOT).startsWith(TEST_KEY_PREFIX) && production) {
            throw new IllegalStateException(
                    "A test mode Stripe secret key is not allowed in production (prod profile or shop.payment.production-mode)");
        }
        if (production && stripeProperties.isConfigured() && !isLiveSecretKey(stripeProperties.secretKey())) {
            throw new IllegalStateException(
                    "A Stripe secret key in production (prod profile or shop.payment.production-mode) must start with sk_live_ or rk_live_");
        }
    }

    private static boolean isLiveSecretKey(String key) {
        String normalized = key.toLowerCase(Locale.ROOT);
        return normalized.startsWith(LIVE_KEY_PREFIX) || normalized.startsWith(RESTRICTED_LIVE_KEY_PREFIX);
    }
}
