package com.shop.paymentservice.provider;

import com.shop.paymentservice.config.PaymentStripeProperties;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;

class QaStripeRefundLookupTest {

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

    private static Refund refund(String id, String status, long amount) {
        Refund refund = new Refund();
        refund.setId(id);
        refund.setStatus(status);
        refund.setAmount(amount);
        return refund;
    }

    private static RefundCollection page(Refund... items) {
        RefundCollection page = new RefundCollection();
        page.setData(List.of(items));
        return page;
    }

    private void stub(Refund... refunds) throws Exception {
        paymentIntentStatic.when(() -> PaymentIntent.retrieve(eq("pi_qa"), any(RequestOptions.class)))
                .thenReturn(intent());
        refundStatic.when(() -> Refund.list(any(RefundListParams.class), any(RequestOptions.class)))
                .thenReturn(page(refunds));
    }

    @Test
    void partialSucceededRefundOf40Of100_isNotReportedAsSucceeded() throws Exception {
        stub(refund("re_40", "succeeded", 4000L));
        assertThat(provider.refundSucceeded("pi_qa", AMOUNT)).contains(false);
    }

    @Test
    void twoSucceededRefundsSummingTo100_areReportedAsSucceeded() throws Exception {
        stub(refund("re_40", "succeeded", 4000L), refund("re_60", "succeeded", 6000L));
        assertThat(provider.refundSucceeded("pi_qa", AMOUNT)).contains(true);
    }

    @Test
    void failedRefundOf100_isNotReportedAsSucceeded() throws Exception {
        stub(refund("re_f", "failed", 10000L));
        assertThat(provider.refundSucceeded("pi_qa", AMOUNT)).contains(false);
    }
}
