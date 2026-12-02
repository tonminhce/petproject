package com.shop.paymentservice.provider;

import com.shop.paymentservice.config.PaymentStripeProperties;
import com.stripe.exception.ApiConnectionException;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Refund;
import com.stripe.model.RefundCollection;
import com.stripe.net.RequestOptions;
import com.stripe.param.RefundListParams;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;

class QaR2StripeLookupFailureTest {

    private static final BigDecimal AMOUNT = new BigDecimal("100.00");

    private MockedStatic<PaymentIntent> paymentIntentStatic;
    private MockedStatic<Refund> refundStatic;
    private StripeProvider provider;

    @BeforeEach
    void setUp() {
        paymentIntentStatic = mockStatic(PaymentIntent.class);
        refundStatic = mockStatic(Refund.class);
        provider = new StripeProvider(PaymentStripeProperties.of("sk_test_123", "whsec_123", "2024-06-20", "", false));
    }

    @AfterEach
    void tearDown() {
        paymentIntentStatic.close();
        refundStatic.close();
    }

    private static PaymentIntent intent() {
        PaymentIntent intent = new PaymentIntent();
        intent.setId("pi_qa");
        intent.setStatus("succeeded");
        intent.setCurrency("usd");
        intent.setAmount(10000L);
        return intent;
    }

    @Test
    void stripeApiConnectionFailure_isSwallowed_returnsEmpty_soRefundIsNotBlocked() throws Exception {
        paymentIntentStatic.when(() -> PaymentIntent.retrieve(eq("pi_qa"), any(RequestOptions.class)))
                .thenThrow(new ApiConnectionException("qa-simulated network failure"));
        Optional<Boolean> result = provider.refundSucceeded("pi_qa", AMOUNT);
        assertThat(result).isEmpty();
    }

    @Test
    void nonStripeRuntimeFailureInLookup_propagates_outsideStripeCatch() throws Exception {
        paymentIntentStatic.when(() -> PaymentIntent.retrieve(eq("pi_qa"), any(RequestOptions.class)))
                .thenThrow(new IllegalStateException("qa-simulated runtime failure"));
        assertThatThrownBy(() -> provider.refundSucceeded("pi_qa", AMOUNT))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void perRefundCost_isTwoReadCallsBeforeAnyRefund() throws Exception {
        paymentIntentStatic.when(() -> PaymentIntent.retrieve(eq("pi_qa"), any(RequestOptions.class)))
                .thenReturn(intent());
        RefundCollection page = new RefundCollection();
        page.setData(List.of());
        refundStatic.when(() -> Refund.list(any(RefundListParams.class), any(RequestOptions.class)))
                .thenReturn(page);
        assertThat(provider.refundSucceeded("pi_qa", AMOUNT)).contains(false);
        paymentIntentStatic.verify(() -> PaymentIntent.retrieve(eq("pi_qa"), any(RequestOptions.class)), times(1));
        refundStatic.verify(() -> Refund.list(any(RefundListParams.class), any(RequestOptions.class)), times(1));
    }
}
