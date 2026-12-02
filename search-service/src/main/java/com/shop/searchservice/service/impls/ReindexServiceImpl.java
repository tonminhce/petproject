package com.shop.searchservice.service.impls;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.VersionType;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import co.elastic.clients.elasticsearch.indices.update_aliases.Action;
import com.shop.common.core.constants.PageableConstant;
import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.searchservice.client.ProductBackofficeClient;
import com.shop.searchservice.dto.response.ReindexResponse;
import com.shop.searchservice.search.IndexProvisioner;
import com.shop.searchservice.search.ProductEventVersion;
import com.shop.searchservice.search.ReindexLease;
import com.shop.searchservice.search.ReindexWindow;
import com.shop.searchservice.service.ProductDocuments;
import com.shop.searchservice.service.ReindexService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

@Service
@RequiredArgsConstructor
@Slf4j
public class ReindexServiceImpl implements ReindexService {

    static final int SOURCE_PAGE_SIZE = PageableConstant.MAX_PAGE_SIZE;

    private static final int VERSION_CONFLICT = 409;
    private static final int NOT_FOUND = 404;

    private final ElasticsearchClient client;
    private final ProductBackofficeClient productClient;
    private final ReindexLease lease;
    private final ReindexWindow window;

    @Override
    public ReindexResponse reindex(boolean dryRun) {
        ReindexLease.Held held = lease.tryAcquire()
            .orElseThrow(() -> BusinessException.of(ErrorCode.SEARCH_REINDEX_IN_PROGRESS));
        long start = System.currentTimeMillis();
        try {
            return dryRun ? dryRun(start) : fullReindex(start);
        } finally {
            lease.release(held);
        }
    }

    private ReindexResponse dryRun(long start) {
        long count = streamSource(snapshots -> {});
        return new ReindexResponse(count, currentAliasTarget(), System.currentTimeMillis() - start);
    }

    private ReindexResponse fullReindex(long start) {
        String newIndex = nextIndexName();
        createIndex(newIndex);
        ReindexWindow.Window open = window.open(newIndex);
        try {
            long indexed = streamSource(snapshots -> {
                bulkIndex(newIndex, snapshots);
                if (!window.renew(open)) {
                    throw windowLost(newIndex, open);
                }
            });
            replayDeletions(newIndex, open);
            refresh(newIndex);
            if (!window.isOpen(open)) {
                throw windowLost(newIndex, open);
            }

            swapAlias(newIndex);
            deleteSupersededIndices(newIndex);

            log.info("Reindex complete: {} docs into {} in {}ms", indexed, newIndex,
                System.currentTimeMillis() - start);
            return new ReindexResponse(indexed, newIndex, System.currentTimeMillis() - start);
        } finally {
            window.close(open);
        }
    }

    private BusinessException windowLost(String newIndex, ReindexWindow.Window open) {
        log.error("Reindex window {} expired or was taken over — aborting before alias swap", open.id());
        deleteAbandonedIndex(newIndex);
        return BusinessException.of(ErrorCode.SEARCH_QUERY_FAILED);
    }

    private void deleteAbandonedIndex(String newIndex) {
        try {
            client.indices().delete(d -> d.index(newIndex));
            log.warn("Deleted abandoned reindex index {}", newIndex);
        } catch (IOException | ElasticsearchException ex) {
            log.error("Deleting abandoned index {} failed", newIndex, ex);
        }
    }

    private void replayDeletions(String newIndex, ReindexWindow.Window open) {
        window.deletions(open).forEach(deletion ->
            deleteSuperseded(newIndex, deletion.productId(), deletion.version()));
    }

    private void deleteSuperseded(String newIndex, UUID productId, Long version) {
        try {
            if (version == null) {
                client.delete(d -> d.index(newIndex).id(productId.toString()));
            } else {
                client.delete(d -> d.index(newIndex)
                    .id(productId.toString())
                    .version(version)
                    .versionType(VersionType.External));
            }
        } catch (ElasticsearchException ex) {
            if (ex.status() == NOT_FOUND || ex.status() == VERSION_CONFLICT) {
                return;
            }
            throw replayFailure(newIndex, productId, ex);
        } catch (IOException ex) {
            throw replayFailure(newIndex, productId, ex);
        }
    }

    private BusinessException replayFailure(String newIndex, UUID productId, Exception ex) {
        log.error("Replaying the delete of {} into {} failed — aborting before alias swap", productId, newIndex, ex);
        return BusinessException.of(ErrorCode.SEARCH_QUERY_FAILED);
    }

    private long streamSource(Consumer<List<ProductBackofficeClient.ProductSnapshot>> sink) {
        long count = 0;
        UUID after = null;
        while (true) {
            var current = productClient.fetchAfter(after, SOURCE_PAGE_SIZE);
            sink.accept(current.content());
            count += current.content().size();
            if (Boolean.TRUE.equals(current.last()) || current.content().isEmpty()) {
                return count;
            }
            after = current.content().get(current.content().size() - 1).id();
        }
    }

    private void bulkIndex(String newIndex, List<ProductBackofficeClient.ProductSnapshot> snapshots) {
        if (snapshots.isEmpty()) {
            return;
        }
        try {
            BulkRequest.Builder builder = new BulkRequest.Builder();
            for (ProductBackofficeClient.ProductSnapshot snapshot : snapshots) {
                Map<String, Object> document = ProductDocuments.of(snapshot);
                Long version = ProductEventVersion.forTimestamp(snapshot.updatedAt());
                builder.operations(op -> op.index(idx -> {
                    var indexOperation = idx.index(newIndex)
                        .id(document.get("id").toString())
                        .document(document);
                    return version == null
                        ? indexOperation
                        : indexOperation.version(version).versionType(VersionType.External);
                }));
            }
            BulkResponse response = client.bulk(builder.build());
            List<BulkResponseItem> failures = response.items().stream()
                .filter(item -> item.error() != null && item.status() != VERSION_CONFLICT)
                .toList();
            if (!failures.isEmpty()) {
                failures.forEach(item -> log.error("Bulk item failure for doc {}: {}", item.id(),
                    item.error().reason()));
                throw BusinessException.of(ErrorCode.SEARCH_QUERY_FAILED);
            }
        } catch (IOException | ElasticsearchException ex) {
            log.error("Bulk indexing into {} failed — aborting before alias swap", newIndex, ex);
            throw BusinessException.of(ErrorCode.SEARCH_QUERY_FAILED);
        }
    }

    private String nextIndexName() {
        try {
            int max = 0;
            for (String name : listGenerationIndices()) {
                String suffix = name.substring("products-v".length());
                try {
                    max = Math.max(max, Integer.parseInt(suffix));
                } catch (NumberFormatException nfe) {
                    log.warn("Skipping unparseable index name '{}' — expected products-v<N>", name);
                }
            }
            return "products-v" + (max + 1);
        } catch (IOException | ElasticsearchException ex) {
            log.error("Resolving the next products-v(n+1) index failed", ex);
            throw BusinessException.of(ErrorCode.SEARCH_QUERY_FAILED);
        }
    }

    private List<String> listGenerationIndices() throws IOException {
        return client.indices().get(g -> g.index(IndexProvisioner.INDEX_PATTERN)).indices().keySet().stream().toList();
    }

    private void createIndex(String newIndex) {
        try {
            client.indices().create(c -> c.index(newIndex));
        } catch (IOException | ElasticsearchException ex) {
            log.error("Creating index {} failed — aborting before alias swap", newIndex, ex);
            throw BusinessException.of(ErrorCode.SEARCH_QUERY_FAILED);
        }
    }

    private void refresh(String index) {
        try {
            client.indices().refresh(r -> r.index(index));
        } catch (IOException | ElasticsearchException ex) {
            log.error("Refreshing {} failed — aborting before alias swap", index, ex);
            throw BusinessException.of(ErrorCode.SEARCH_QUERY_FAILED);
        }
    }

    private void swapAlias(String newIndex) {
        try {
            client.indices().updateAliases(u -> u.actions(List.of(
                Action.of(a -> a.remove(r -> r.index(IndexProvisioner.INDEX_PATTERN)
                    .alias(IndexProvisioner.ALIAS))),
                Action.of(a -> a.add(ad -> ad.index(newIndex).alias(IndexProvisioner.ALIAS))))));
        } catch (IOException | ElasticsearchException ex) {
            log.error("Alias swap to {} failed — old alias target kept", newIndex, ex);
            throw BusinessException.of(ErrorCode.SEARCH_QUERY_FAILED);
        }
    }

    private void deleteSupersededIndices(String newIndex) {
        try {
            for (String name : listGenerationIndices()) {
                if (!name.equals(newIndex)) {
                    client.indices().delete(d -> d.index(name));
                    log.info("Deleted superseded index {}", name);
                }
            }
        } catch (IOException | ElasticsearchException ex) {
            log.error("Cleaning up superseded products-v* indices failed after alias swap", ex);
            throw BusinessException.of(ErrorCode.SEARCH_REINDEX_CLEANUP_FAILED);
        }
    }

    private String currentAliasTarget() {
        try {
            return client.indices().getAlias(a -> a.name(IndexProvisioner.ALIAS))
                .aliases().keySet().stream().findFirst().orElse("none");
        } catch (ElasticsearchException ex) {
            if (ex.status() == 404) {
                return "none";
            }
            log.error("Resolving the current alias target failed", ex);
            throw BusinessException.of(ErrorCode.SEARCH_QUERY_FAILED);
        } catch (IOException ex) {
            log.error("Resolving the current alias target failed", ex);
            throw BusinessException.of(ErrorCode.SEARCH_QUERY_FAILED);
        }
    }
}
