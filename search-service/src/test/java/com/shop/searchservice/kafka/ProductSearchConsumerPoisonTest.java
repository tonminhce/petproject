package com.shop.searchservice.kafka;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shop.common.kafka.consumer.PoisonRecordException;
import com.shop.searchservice.service.ProductSearchService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.MessageHeaders;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class ProductSearchConsumerPoisonTest {

    private final ProductSearchService service = mock(ProductSearchService.class);
    private final ProductSearchConsumer consumer = new ProductSearchConsumer(service, new ObjectMapper());

    @Test
    @DisplayName("an undecodable lifecycle payload is routed to the dead-letter path, not silently acknowledged")
    void undecodablePayloadIsRoutedToTheDeadLetterPath() {
        assertThatThrownBy(() -> consumer.onMessage("{not-json", new MessageHeaders(Map.of())))
            .isInstanceOf(PoisonRecordException.class);

        verifyNoInteractions(service);
    }
}
