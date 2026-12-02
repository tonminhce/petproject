package com.shop.paymentservice.provider;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shop.paymentservice.config.PaymentVNPayProperties;
import com.shop.paymentservice.webhook.VNPayCallbackVerifier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class QaT04VNPayRefundTest {

    private static final String API_URL = "https://sandbox.vnpayment.vn";
    private static final String TRANSACTION_URL = API_URL + "/merchant_webapi/api/transaction";
    private static final String HASH_SECRET = "HASHSECRET";

    private MockRestServiceServer server;
    private VNPayProvider provider;
    private VNPayCallbackVerifier ipnVerifier;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        PaymentVNPayProperties properties = new PaymentVNPayProperties(
                "https://sandbox.vnpayment.vn/paymentv2/vpcpay.html", API_URL, "TMNCODE", HASH_SECRET,
                "https://shop.test/vnpay/return", "https://shop.test/vnpay/ipn", "", "Payment", "127.0.0.1", "",
                "partial", "", 30000L);
        provider = new VNPayProvider(properties, builder.build(), new ObjectMapper());
        ipnVerifier = new VNPayCallbackVerifier(properties);
    }

    @Test
    void qaV01_requestIdIs32HexCharsEvenForAnOversizedIdempotencyKey() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        server.expect(requestTo(TRANSACTION_URL))
                .andExpect(req -> body.set(((MockClientHttpRequest) req).getBodyAsString()))
                .andRespond(withSuccess(json(withHash(Map.of("vnp_ResponseCode", "00", "vnp_TxnRef", "123"))),
                        MediaType.APPLICATION_JSON));

        provider.refund(UUID.randomUUID(), BigDecimal.TEN, "k".repeat(300), "123");

        Matcher m = Pattern.compile("vnp_RequestId=([^&]+)").matcher(body.get());
        assertThat(m.find()).isTrue();
        assertThat(m.group(1)).matches("[0-9a-f]{32}");
        server.verify();
    }

    @Test
    void qaV02_responseSignedOverItsFieldsIsConfirmedAndAgreesWithTheIpnVerifier() throws Exception {
        Map<String, String> signed = withHash(Map.of("vnp_ResponseCode", "00", "vnp_TxnRef", "txn1",
                "vnp_Amount", "1000000", "vnp_TransactionNo", "55"));
        server.expect(requestTo(TRANSACTION_URL))
                .andRespond(withSuccess(json(signed), MediaType.APPLICATION_JSON));

        var result = provider.refund(UUID.randomUUID(), BigDecimal.TEN, "key-1", "txn1");

        assertThat(result.outcome()).isEqualTo(PaymentProvider.Outcome.CONFIRMED);
        assertThat(ipnVerifier.verify(signed)).isTrue();
    }

    @Test
    void qaV03_fieldTamperedAfterSigningIsIndeterminate() throws Exception {
        Map<String, String> tampered = new LinkedHashMap<>(withHash(Map.of("vnp_ResponseCode", "00",
                "vnp_TxnRef", "txn1", "vnp_Amount", "1000000")));
        tampered.put("vnp_Amount", "1");
        server.expect(requestTo(TRANSACTION_URL))
                .andRespond(withSuccess(json(tampered), MediaType.APPLICATION_JSON));

        var result = provider.refund(UUID.randomUUID(), BigDecimal.TEN, "key-1", "txn1");

        assertThat(result.outcome()).isEqualTo(PaymentProvider.Outcome.INDETERMINATE);
        assertThat(result.providerEventId()).isEqualTo("VNPAY_REFUND_SIGNATURE_INVALID");
    }

    @Test
    void qaV04_secureHashTypeIsOutsideTheHashAsInTheIpnVerifier() throws Exception {
        Map<String, String> signed = new LinkedHashMap<>(withHash(Map.of("vnp_ResponseCode", "00",
                "vnp_TxnRef", "txn1")));
        signed.put("vnp_SecureHashType", "SHA512");
        server.expect(requestTo(TRANSACTION_URL))
                .andRespond(withSuccess(json(signed), MediaType.APPLICATION_JSON));

        var result = provider.refund(UUID.randomUUID(), BigDecimal.TEN, "key-1", "txn1");

        assertThat(result.outcome()).isEqualTo(PaymentProvider.Outcome.CONFIRMED);
        assertThat(ipnVerifier.verify(signed)).isTrue();
    }

    private static Map<String, String> withHash(Map<String, String> fields) {
        TreeMap<String, String> sorted = new TreeMap<>(fields);
        StringBuilder data = new StringBuilder();
        sorted.forEach((k, v) -> {
            if (data.length() > 0) {
                data.append('&');
            }
            data.append(VNPayEncoding.encode(k)).append('=').append(VNPayEncoding.encode(v));
        });
        Map<String, String> out = new LinkedHashMap<>(sorted);
        out.put("vnp_SecureHash", VNPayProvider.hmacSHA512(HASH_SECRET, data.toString()));
        return out;
    }

    private static String json(Map<String, String> fields) throws JsonProcessingException {
        return new ObjectMapper().writeValueAsString(fields);
    }
}
