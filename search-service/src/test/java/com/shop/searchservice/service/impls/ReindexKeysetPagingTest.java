package com.shop.searchservice.service.impls;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesClient;
import co.elastic.clients.elasticsearch.indices.GetAliasResponse;
import com.shop.common.core.viewmodel.PageResponse;
import com.shop.searchservice.client.ProductBackofficeClient;
import com.shop.searchservice.dto.response.ReindexResponse;
import com.shop.searchservice.search.ReindexLease;
import com.shop.searchservice.search.ReindexWindow;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ReindexKeysetPagingTest {

    private static final int PAGE = 3;

    private final ElasticsearchClient client = mock(ElasticsearchClient.class);
    private final ProductBackofficeClient productClient = mock(ProductBackofficeClient.class);
    private final ReindexLease lease = mock(ReindexLease.class);
    private final ReindexServiceImpl service = new ReindexServiceImpl(client, productClient, lease,
        new ReindexWindow(client));

    @Test
    void rowDeletedBehindCursorBetweenPagesDoesNotSkipUnreadRows() throws IOException {
        when(lease.tryAcquire()).thenReturn(Optional.of(new ReindexLease.Held(1L, 1L)));
        stubAliasLookup();
        List<UUID> rows = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            rows.add(UUID.fromString(String.format("00000000-0000-0000-0000-%012d", i)));
        }
        List<UUID> cursors = new ArrayList<>();
        int[] calls = {0};
        when(productClient.fetchAfter(any(), anyInt())).thenAnswer(inv -> {
            UUID after = inv.getArgument(0);
            cursors.add(after);
            calls[0]++;
            if (calls[0] == 2) {
                rows.remove(1);
            }
            List<UUID> unread = rows.stream()
                .filter(id -> after == null || id.compareTo(after) > 0)
                .toList();
            List<ProductBackofficeClient.ProductSnapshot> batch = unread.stream()
                .limit(PAGE)
                .map(this::snapshot)
                .toList();
            return new PageResponse<>(batch, 0, PAGE, 0, 0, false, unread.size() <= PAGE);
        });

        ReindexResponse response = service.reindex(true);

        assertThat(cursors)
            .as("paging must advance by keyset cursor, not by offset")
            .containsExactly(null, id(3), id(6), id(9));
        assertThat(response.indexed())
            .as("a row deleted behind the cursor must not cause unread rows to be skipped")
            .isEqualTo(10);
    }

    private void stubAliasLookup() throws IOException {
        ElasticsearchIndicesClient indices = mock(ElasticsearchIndicesClient.class);
        GetAliasResponse aliases = mock(GetAliasResponse.class);
        when(client.indices()).thenReturn(indices);
        when(indices.getAlias(any(Function.class))).thenReturn(aliases);
        when(aliases.aliases()).thenReturn(Map.of());
    }

    private UUID id(int n) {
        return UUID.fromString(String.format("00000000-0000-0000-0000-%012d", n));
    }

    private ProductBackofficeClient.ProductSnapshot snapshot(UUID id) {
        return new ProductBackofficeClient.ProductSnapshot(id, "title", "slug", "desc",
            new BigDecimal("10.00"), "ACTIVE", null, null, null, null, null, null, null, null);
    }
}
