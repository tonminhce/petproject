package com.shop.searchservice.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.viewmodel.PageResponse;
import com.shop.searchservice.client.ProductBackofficeClient;
import com.shop.searchservice.kafka.ProductLifecycleEvent;
import com.shop.searchservice.service.ProductSearchService;
import com.shop.searchservice.service.impls.ReindexServiceImpl;
import com.shop.searchservice.support.AbstractSearchIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ReindexWindowRenewalIT extends AbstractSearchIntegrationTest {

    private static final Duration SHORT_TTL = Duration.ofSeconds(3);
    private static final long PAGE_PAUSE_MS = 1_200;

    @Autowired ElasticsearchClient client;

    @Test
    void copyLongerThanTtlKeepsDualWriteAliveThroughRenewal() throws Exception {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        UUID c = UUID.randomUUID();
        Instant t1 = Instant.now().minusSeconds(120);
        Instant t2 = Instant.now().minusSeconds(60);
        new ProductSearchService(client, new ReindexWindow(client)).index(event(a, "title-v1", t1));
        ProductSearchService replica = new ProductSearchService(client, new ReindexWindow(client));
        AtomicInteger calls = new AtomicInteger();

        ProductBackofficeClient backoffice = mock(ProductBackofficeClient.class);
        when(backoffice.fetchAfter(any(), anyInt())).thenAnswer(inv -> {
            int call = calls.incrementAndGet();
            pause(PAGE_PAUSE_MS);
            return switch (call) {
                case 1 -> page(false, snapshot(a, "title-v1", t1));
                case 2 -> page(false, snapshot(b, "b", t1));
                default -> {
                    replica.index(event(a, "title-v2", t2));
                    yield page(true, snapshot(c, "c", t1));
                }
            };
        });

        String aliasBefore = docIndex(a);
        new ReindexServiceImpl(client, backoffice, new ReindexLease(client), new ReindexWindow(client, SHORT_TTL))
            .reindex(false);

        assertThat(docIndex(a)).as("alias moved to the new generation").isNotEqualTo(aliasBefore);
        assertThat(title(a))
            .as("live write after the original TTL must be dual-written and survive the swap")
            .isEqualTo("title-v2");
    }

    @Test
    void copyLongerThanTtlWithoutRenewalAbortsSwapAndDropsGeneration() throws Exception {
        UUID a = UUID.randomUUID();
        Instant t1 = Instant.now().minusSeconds(120);
        new ProductSearchService(client, new ReindexWindow(client)).index(event(a, "title-v1", t1));
        String aliasBefore = docIndex(a);
        Set<String> generationsBefore = generations();
        AtomicInteger calls = new AtomicInteger();

        ProductBackofficeClient backoffice = mock(ProductBackofficeClient.class);
        when(backoffice.fetchAfter(any(), anyInt())).thenAnswer(inv -> {
            if (calls.incrementAndGet() == 1) {
                return page(false, snapshot(a, "title-v1", t1));
            }
            pause(SHORT_TTL.toMillis() + 1_000);
            return page(true, null);
        });

        ReindexServiceImpl reindex = new ReindexServiceImpl(client, backoffice, new ReindexLease(client),
            new ReindexWindow(client, SHORT_TTL));
        assertThatThrownBy(() -> reindex.reindex(false)).isInstanceOf(BusinessException.class);

        assertThat(docIndex(a)).as("alias must not move when the window lapsed during the copy").isEqualTo(aliasBefore);
        assertThat(generations()).as("the abandoned generation must be deleted").isEqualTo(generationsBefore);
    }

    private static PageResponse<ProductBackofficeClient.ProductSnapshot> page(boolean last,
                                                                             ProductBackofficeClient.ProductSnapshot snapshot) {
        List<ProductBackofficeClient.ProductSnapshot> content = snapshot == null ? List.of() : List.of(snapshot);
        return new PageResponse<>(content, 0, 100, content.size(), 1, true, last);
    }

    private Set<String> generations() throws Exception {
        return new HashSet<>(client.indices().get(g -> g.index(IndexProvisioner.INDEX_PATTERN)).indices().keySet());
    }

    private String docIndex(UUID id) throws Exception {
        return client.get(g -> g.index(IndexProvisioner.ALIAS).id(id.toString()), Map.class).index();
    }

    private String title(UUID id) throws Exception {
        Map<String, Object> source = client.get(g -> g.index(IndexProvisioner.ALIAS).id(id.toString()), Map.class).source();
        return source == null ? null : String.valueOf(source.get("title"));
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static ProductLifecycleEvent event(UUID id, String title, Instant at) {
        String ts = at.toString();
        return new ProductLifecycleEvent(UUID.randomUUID().toString(), "PRODUCT_CHANGED", ts, id,
            "slug-" + id, "ACTIVE", title, "desc", null, null, null, null, new BigDecimal("10.00"), null,
            null, 0, ts);
    }

    private static ProductBackofficeClient.ProductSnapshot snapshot(UUID id, String title, Instant at) {
        return snapshot(id, title, at.toString());
    }

    private static ProductBackofficeClient.ProductSnapshot snapshot(UUID id, String title, String at) {
        return new ProductBackofficeClient.ProductSnapshot(id, title, "slug-" + id, "desc",
            new BigDecimal("10.00"), "ACTIVE", null, null, null, null, null, null, null, at);
    }
}
