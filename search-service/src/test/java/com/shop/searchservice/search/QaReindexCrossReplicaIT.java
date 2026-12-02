package com.shop.searchservice.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.shop.common.core.viewmodel.PageResponse;
import com.shop.searchservice.client.ProductBackofficeClient;
import com.shop.searchservice.kafka.ProductLifecycleEvent;
import com.shop.searchservice.service.ProductSearchService;
import com.shop.searchservice.service.impls.ReindexServiceImpl;
import com.shop.searchservice.support.AbstractSearchIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class QaReindexCrossReplicaIT extends AbstractSearchIntegrationTest {

    @Autowired ElasticsearchClient client;

    @Test
    void sameReplicaUpdateDuringReindexSurvivesSwap() throws Exception {
        scenario(true, Kind.UPDATE);
    }

    @Test
    void otherReplicaUpdateDuringReindexSurvivesSwap() throws Exception {
        scenario(false, Kind.UPDATE);
    }

    @Test
    void sameReplicaDeleteDuringReindexStaysDeleted() throws Exception {
        scenario(true, Kind.DELETE);
    }

    @Test
    void otherReplicaDeleteDuringReindexStaysDeleted() throws Exception {
        scenario(false, Kind.DELETE);
    }

    private enum Kind { UPDATE, DELETE }

    private void scenario(boolean liveEventOnReindexingReplica, Kind kind) throws Exception {
        UUID id = UUID.randomUUID();
        Instant t1 = Instant.now().minusSeconds(120);
        Instant t2 = Instant.now().minusSeconds(60);

        ReindexWindow windowA = new ReindexWindow(client);
        ReindexWindow windowB = new ReindexWindow(client);
        ProductSearchService replicaA = new ProductSearchService(client, windowA);
        ProductSearchService replicaB = new ProductSearchService(client, windowB);
        replicaA.index(event(id, "ACTIVE", "title-v1", t1));

        String aliasBefore = docIndex(id);

        ProductBackofficeClient backoffice = mock(ProductBackofficeClient.class);
        ProductBackofficeClient.ProductSnapshot stale = snapshot(id, "title-v1", t1);
        ProductSearchService liveReplica = liveEventOnReindexingReplica ? replicaA : replicaB;
        when(backoffice.fetchAfter(any(), anyInt())).thenAnswer(inv -> {
            int page = inv.getArgument(0) == null ? 0 : 1;
            if (page == 0) {
                return new PageResponse<>(List.of(stale), 0, 100, 1, 2, true, false);
            }
            if (kind == Kind.DELETE) {
                liveReplica.delete(event(id, "DELETED", "title-v2", t2));
            } else {
                liveReplica.index(event(id, "ACTIVE", "title-v2", t2));
            }
            return new PageResponse<>(List.of(), 1, 100, 1, 2, false, true);
        });

        ReindexServiceImpl reindex = new ReindexServiceImpl(client, backoffice, new ReindexLease(client), windowA);
        reindex.reindex(false);

        assertThat(docIndex(id)).as("alias swapped to the new generation").isNotEqualTo(aliasBefore);
        Map<String, Object> doc = client.get(g -> g.index(IndexProvisioner.ALIAS).id(id.toString()), Map.class)
            .source();
        if (kind == Kind.DELETE) {
            assertThat(client.exists(e -> e.index(IndexProvisioner.ALIAS).id(id.toString())).value())
                .as("a product deleted during reindex must not be searchable after the swap").isFalse();
        } else {
            assertThat(doc).as("live update must survive the swap").isNotNull();
            assertThat(String.valueOf(doc.get("title")))
                .as("title after swap must be the live (newer) version").isEqualTo("title-v2");
        }
    }

    private String docIndex(UUID id) throws Exception {
        return client.get(g -> g.index(IndexProvisioner.ALIAS).id(id.toString()), Map.class).index();
    }

    private static ProductLifecycleEvent event(UUID id, String status, String title, Instant at) {
        String ts = at.toString();
        return new ProductLifecycleEvent(UUID.randomUUID().toString(), "PRODUCT_CHANGED", ts, id,
            "slug-" + id, status, title, "desc", null, null, null, null, new BigDecimal("10.00"), null,
            null, 0, ts);
    }

    private static ProductBackofficeClient.ProductSnapshot snapshot(UUID id, String title, Instant at) {
        return new ProductBackofficeClient.ProductSnapshot(id, title, "slug-" + id, "desc",
            new BigDecimal("10.00"), "ACTIVE", null, null, null, null, null, null, null, at.toString());
    }
}
