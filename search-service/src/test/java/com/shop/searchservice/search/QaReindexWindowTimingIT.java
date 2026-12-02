package com.shop.searchservice.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.viewmodel.PageResponse;
import com.shop.searchservice.client.ProductBackofficeClient;
import com.shop.searchservice.kafka.ProductLifecycleEvent;
import com.shop.searchservice.service.ProductSearchService;
import com.shop.searchservice.service.impls.ReindexServiceImpl;
import com.shop.searchservice.support.AbstractSearchIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class QaReindexWindowTimingIT extends AbstractSearchIntegrationTest {

    @Autowired ElasticsearchClient client;

    @Test
    void consumerReadNoWindowThenSnapshotIncludingCommitSurvivesSwap() throws Exception {
        assertLatchedRace("title-v2", "title-v2");
    }

    @Test
    void consumerWriteLostWhenSnapshotPredatesCommit_characterizesRequiredInvariant() throws Exception {
        assertLatchedRace("title-v1", "title-v1");
    }

    @Test
    void liveWriteAfterWindowExpiryAbortsReindexWithoutLoss() throws Exception {
        UUID id = UUID.randomUUID();
        Instant t1 = Instant.now().minusSeconds(120);
        Instant t2 = Instant.now().minusSeconds(60);
        new ProductSearchService(client, new ReindexWindow(client)).index(event(id, "ACTIVE", "title-v1", t1));

        ReindexWindow reindexWindow = new ReindexWindow(client);
        ProductSearchService replica = new ProductSearchService(client, new ReindexWindow(client));
        ProductBackofficeClient backoffice = mock(ProductBackofficeClient.class);
        when(backoffice.fetchAfter(any(), anyInt())).thenAnswer(inv -> {
            int page = inv.getArgument(0) == null ? 0 : 1;
            if (page == 0) {
                return new PageResponse<>(List.of(snapshot(id, "title-v1", t1)), 0, 100, 1, 2, true, false);
            }
            expireWindow(reindexWindow);
            replica.index(event(id, "ACTIVE", "title-v2", t2));
            return new PageResponse<>(List.of(), 1, 100, 1, 2, false, true);
        });

        assertThatThrownBy(() -> new ReindexServiceImpl(client, backoffice, new ReindexLease(client), reindexWindow)
            .reindex(false)).isInstanceOf(BusinessException.class);

        assertThat(title(id))
            .as("a live write accepted after the window expired survives: the reindex aborts instead of swapping")
            .isEqualTo("title-v2");
    }

    @Test
    void tombstoneReplayBoundFailsClosedBeforeAliasSwap() throws Exception {
        UUID id = UUID.randomUUID();
        Instant t1 = Instant.now().minusSeconds(120);
        new ProductSearchService(client, new ReindexWindow(client)).index(event(id, "ACTIVE", "title-v1", t1));
        String aliasBefore = docIndex(id);

        ReindexWindow reindexWindow = new ReindexWindow(client);
        ProductBackofficeClient backoffice = mock(ProductBackofficeClient.class);
        when(backoffice.fetchAfter(any(), anyInt())).thenAnswer(inv -> {
            int page = inv.getArgument(0) == null ? 0 : 1;
            if (page == 0) {
                return new PageResponse<>(List.of(snapshot(id, "title-v1", t1)), 0, 100, 1, 2, true, false);
            }
            insertTombstones(reindexWindow.current().orElseThrow(), 10_000);
            return new PageResponse<>(List.of(), 1, 100, 1, 2, false, true);
        });

        ReindexServiceImpl reindex = new ReindexServiceImpl(client, backoffice, new ReindexLease(client), reindexWindow);
        assertThatThrownBy(() -> reindex.reindex(false)).isInstanceOf(BusinessException.class);
        assertThat(docIndex(id)).as("alias must not move when the replay bound is exceeded").isEqualTo(aliasBefore);
    }

    private void assertLatchedRace(String snapshotTitle, String expectedAfterSwap) throws Exception {
        UUID id = UUID.randomUUID();
        Instant t1 = Instant.now().minusSeconds(120);
        Instant t2 = Instant.now().minusSeconds(60);
        Instant snapshotAt = "title-v2".equals(snapshotTitle) ? t2 : t1;
        new ProductSearchService(client, new ReindexWindow(client)).index(event(id, "ACTIVE", "title-v1", t1));

        CountDownLatch consumerReadClosed = new CountDownLatch(1);
        CountDownLatch releaseConsumer = new CountDownLatch(1);
        CountDownLatch consumerWritten = new CountDownLatch(1);
        ReindexWindow consumerWindow = new ReindexWindow(client) {
            @Override
            public Optional<ReindexWindow.Window> current() {
                Optional<ReindexWindow.Window> read = super.current();
                if (read.isEmpty()) {
                    consumerReadClosed.countDown();
                    await(releaseConsumer);
                }
                return read;
            }
        };
        ProductSearchService consumer = new ProductSearchService(client, consumerWindow);
        ReindexWindow reindexWindow = new ReindexWindow(client);

        ProductBackofficeClient backoffice = mock(ProductBackofficeClient.class);
        when(backoffice.fetchAfter(any(), anyInt())).thenAnswer(inv -> {
            int page = inv.getArgument(0) == null ? 0 : 1;
            if (page == 0) {
                assertThat(reindexWindow.current()).as("window must be open before the first snapshot read").isPresent();
                return new PageResponse<>(List.of(snapshot(id, snapshotTitle, snapshotAt)), 0, 100, 1, 2, true, false);
            }
            releaseConsumer.countDown();
            await(consumerWritten);
            return new PageResponse<>(List.of(), 1, 100, 1, 2, false, true);
        });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> write = pool.submit(() -> {
                try {
                    consumer.index(event(id, "ACTIVE", "title-v2", t2));
                } finally {
                    consumerWritten.countDown();
                }
                return null;
            });
            await(consumerReadClosed);
            new ReindexServiceImpl(client, backoffice, new ReindexLease(client), reindexWindow).reindex(false);
            write.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(title(id)).as("title after swap").isEqualTo(expectedAfterSwap);
    }

    private void expireWindow(ReindexWindow reindexWindow) throws IOException {
        ReindexWindow.Window open = reindexWindow.current().orElseThrow();
        Map<String, Object> control = new HashMap<>();
        control.put("kind", "window");
        control.put("target", open.index());
        control.put("windowId", open.id());
        control.put("expiresAt", Instant.now().minusSeconds(1).toString());
        client.index(i -> i.index(ReindexLease.LOCK_INDEX).id(ReindexWindow.CONTROL_ID).document(control));
    }

    private void insertTombstones(ReindexWindow.Window open, int n) throws IOException {
        BulkRequest.Builder bulk = new BulkRequest.Builder();
        for (int i = 0; i < n; i++) {
            Map<String, Object> doc = new HashMap<>();
            doc.put("kind", "tombstone");
            doc.put("windowId", open.id());
            doc.put("productId", UUID.randomUUID().toString());
            String docId = "qa-bound-" + open.id() + "-" + i;
            bulk.operations(op -> op.index(idx -> idx.index(ReindexLease.LOCK_INDEX).id(docId).document(doc)));
        }
        BulkResponse response = client.bulk(bulk.build());
        assertThat(response.errors()).isFalse();
    }

    private String docIndex(UUID id) throws IOException {
        return client.get(g -> g.index(IndexProvisioner.ALIAS).id(id.toString()), Map.class).index();
    }

    private String title(UUID id) throws IOException {
        Map<String, Object> source = client.get(g -> g.index(IndexProvisioner.ALIAS).id(id.toString()), Map.class).source();
        return source == null ? null : String.valueOf(source.get("title"));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(60, TimeUnit.SECONDS)) {
                throw new AssertionError("latch timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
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
