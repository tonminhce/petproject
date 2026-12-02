package com.shop.searchservice.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.shop.searchservice.kafka.ProductLifecycleEvent;
import com.shop.searchservice.search.ProductEventVersion;
import com.shop.searchservice.search.ReindexWindow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProductSearchServiceDualWriteTest {

    private final ElasticsearchClient client = mock(ElasticsearchClient.class);
    private final ReindexWindow window = mock(ReindexWindow.class);
    private final ProductSearchService service = new ProductSearchService(client, window);

    private ProductLifecycleEvent activeEvent() {
        return new ProductLifecycleEvent("evt-1", "ProductUpdated", "2026-01-01T10:00:00Z",
            UUID.fromString("00000000-0000-0000-0000-0000000000c1"), "phone", "ACTIVE", "Phone", "d",
            null, null, null, null, new BigDecimal("1.00"), null, null, null, "2026-01-01T10:00:00Z");
    }

    @Test
    @DisplayName("outside a reindex the live write goes only to the alias")
    void outsideReindexOnlyTheAliasIsWritten() throws Exception {
        service.index(activeEvent());

        verify(client, times(1)).index(any(Function.class));
    }

    @Test
    @DisplayName("during a reindex the live write also reaches the new generation, so the swap cannot lose it")
    void duringReindexTheNewGenerationIsWrittenToo() throws Exception {
        ReindexWindow.Window open = new ReindexWindow.Window("products-v2", 1L);
        when(window.current()).thenReturn(Optional.of(open));

        service.index(activeEvent());

        verify(client, times(2)).index(any(Function.class));
        verify(window).clearDeletion(open, UUID.fromString("00000000-0000-0000-0000-0000000000c1"),
            ProductEventVersion.forEvent(activeEvent()));
    }
}
