package com.shop.searchservice.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.VersionType;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.GetResponse;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Component
@RequiredArgsConstructor
@Slf4j
public class ReindexWindow {

    static final String CONTROL_ID = "products-reindex-window";
    static final int MAX_TOMBSTONES = 10_000;
    private static final String KIND_WINDOW = "window";
    private static final String KIND_TOMBSTONE = "tombstone";
    private static final String TOMBSTONE_PREFIX = "products-reindex-tombstone-";
    private static final int NOT_FOUND = 404;
    private static final int CONFLICT = 409;

    private final ElasticsearchClient client;

    public record Window(String index, long id) {
    }

    public record Deletion(UUID productId, Long version) {
    }

    public Window open(String index) {
        long id = System.currentTimeMillis();
        Map<String, Object> control = new HashMap<>();
        control.put("kind", KIND_WINDOW);
        control.put("target", index);
        control.put("windowId", id);
        control.put("expiresAt", Instant.now().plus(ReindexLease.TTL).toString());
        try {
            client.index(i -> i.index(ReindexLease.LOCK_INDEX).id(CONTROL_ID).document(control));
        } catch (IOException | ElasticsearchException ex) {
            throw failure("Opening the reindex window failed", ex);
        }
        return new Window(index, id);
    }

    public void close(Window open) {
        try {
            client.delete(d -> d.index(ReindexLease.LOCK_INDEX).id(CONTROL_ID));
        } catch (ElasticsearchException ex) {
            if (ex.status() != NOT_FOUND) {
                log.warn("Closing the reindex window control document failed — it expires after {}",
                    ReindexLease.TTL, ex);
            }
        } catch (IOException ex) {
            log.warn("Closing the reindex window control document failed — it expires after {}",
                ReindexLease.TTL, ex);
        }
        try {
            client.deleteByQuery(d -> d.index(ReindexLease.LOCK_INDEX)
                .query(tombstonesOf(open))
                .refresh(true));
        } catch (IOException | ElasticsearchException ex) {
            log.warn("Removing the tombstones of reindex window {} failed", open.id(), ex);
        }
    }

    public Optional<Window> current() {
        GetResponse<Map> control;
        try {
            control = client.get(g -> g.index(ReindexLease.LOCK_INDEX).id(CONTROL_ID), Map.class);
        } catch (ElasticsearchException ex) {
            if (ex.status() == NOT_FOUND) {
                return Optional.empty();
            }
            throw failure("Reading the reindex window failed", ex);
        } catch (IOException ex) {
            throw failure("Reading the reindex window failed", ex);
        }
        if (!control.found()) {
            return Optional.empty();
        }
        Map<?, ?> source = control.source();
        if (Instant.parse(String.valueOf(source.get("expiresAt"))).isBefore(Instant.now())) {
            return Optional.empty();
        }
        return Optional.of(new Window(String.valueOf(source.get("target")),
            ((Number) source.get("windowId")).longValue()));
    }

    public void recordDeletion(Window open, UUID productId, Long version) {
        Map<String, Object> tombstone = new HashMap<>();
        tombstone.put("kind", KIND_TOMBSTONE);
        tombstone.put("windowId", open.id());
        tombstone.put("productId", productId.toString());
        tombstone.put("version", version);
        String id = tombstoneId(open, productId);
        try {
            if (version == null) {
                client.index(i -> i.index(ReindexLease.LOCK_INDEX).id(id).document(tombstone));
            } else {
                client.index(i -> i.index(ReindexLease.LOCK_INDEX).id(id)
                    .version(version)
                    .versionType(VersionType.External)
                    .document(tombstone));
            }
        } catch (ElasticsearchException ex) {
            if (ex.status() == CONFLICT) {
                return;
            }
            throw failure("Recording a deletion during the reindex failed", ex);
        } catch (IOException ex) {
            throw failure("Recording a deletion during the reindex failed", ex);
        }
    }

    public void clearDeletion(Window open, UUID productId, Long version) {
        String id = tombstoneId(open, productId);
        try {
            GetResponse<Map> tombstone = client.get(g -> g.index(ReindexLease.LOCK_INDEX).id(id), Map.class);
            if (!tombstone.found()) {
                return;
            }
            Object recorded = tombstone.source().get("version");
            if (version != null && recorded != null && version <= ((Number) recorded).longValue()) {
                return;
            }
            client.delete(d -> d.index(ReindexLease.LOCK_INDEX).id(id)
                .ifSeqNo(tombstone.seqNo())
                .ifPrimaryTerm(tombstone.primaryTerm()));
        } catch (ElasticsearchException ex) {
            if (ex.status() == NOT_FOUND || ex.status() == CONFLICT) {
                return;
            }
            throw failure("Clearing a superseded deletion failed", ex);
        } catch (IOException ex) {
            throw failure("Clearing a superseded deletion failed", ex);
        }
    }

    public List<Deletion> deletions(Window open) {
        SearchResponse<Map> response;
        try {
            client.indices().refresh(r -> r.index(ReindexLease.LOCK_INDEX));
            response = client.search(s -> s.index(ReindexLease.LOCK_INDEX)
                .ignoreUnavailable(true)
                .size(MAX_TOMBSTONES)
                .query(tombstonesOf(open)), Map.class);
        } catch (IOException | ElasticsearchException ex) {
            throw failure("Reading the deletions recorded during the reindex failed", ex);
        }
        List<Hit<Map>> hits = response.hits().hits();
        if (hits.size() >= MAX_TOMBSTONES) {
            log.error("Reindex window {} recorded {} deletions — exceeds the replay bound", open.id(), hits.size());
            throw BusinessException.of(ErrorCode.SEARCH_QUERY_FAILED);
        }
        List<Deletion> deletions = new ArrayList<>(hits.size());
        for (Hit<Map> hit : hits) {
            Map<?, ?> source = hit.source();
            Object version = source.get("version");
            deletions.add(new Deletion(UUID.fromString(String.valueOf(source.get("productId"))),
                version == null ? null : ((Number) version).longValue()));
        }
        return deletions;
    }

    private static Query tombstonesOf(Window open) {
        return Query.of(q -> q.bool(b -> b
            .filter(f -> f.term(t -> t.field("kind").value(KIND_TOMBSTONE)))
            .filter(f -> f.term(t -> t.field("windowId").value(open.id())))));
    }

    private static String tombstoneId(Window open, UUID productId) {
        return TOMBSTONE_PREFIX + open.id() + "-" + productId;
    }

    private static BusinessException failure(String message, Exception ex) {
        log.error(message, ex);
        return BusinessException.of(ErrorCode.SEARCH_QUERY_FAILED);
    }
}
