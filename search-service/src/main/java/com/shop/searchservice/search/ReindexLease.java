package com.shop.searchservice.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch.core.CreateResponse;
import co.elastic.clients.elasticsearch.core.GetResponse;
import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

@Component
@RequiredArgsConstructor
@Slf4j
public class ReindexLease {

    static final String LOCK_INDEX = "products-reindex-lock";
    static final String LOCK_ID = "products-reindex";
    static final Duration TTL = Duration.ofMinutes(30);
    private static final int CONFLICT = 409;

    private final ElasticsearchClient client;

    public record Held(long seqNo, long primaryTerm) {
    }

    public Optional<Held> tryAcquire() {
        try {
            Optional<Held> created = create();
            if (created.isPresent()) {
                return created;
            }
            return takeOverIfExpired();
        } catch (IOException | ElasticsearchException ex) {
            log.error("Acquiring the distributed reindex lease failed", ex);
            throw BusinessException.of(ErrorCode.SEARCH_QUERY_FAILED);
        }
    }

    public void release(Held held) {
        try {
            client.delete(d -> d.index(LOCK_INDEX).id(LOCK_ID)
                .ifSeqNo(held.seqNo())
                .ifPrimaryTerm(held.primaryTerm()));
        } catch (IOException | ElasticsearchException ex) {
            log.warn("Releasing the reindex lease failed — it expires after {}", TTL, ex);
        }
    }

    private Optional<Held> create() throws IOException {
        try {
            CreateResponse response = client.create(c -> c.index(LOCK_INDEX).id(LOCK_ID)
                .document(Map.of("expiresAt", Instant.now().plus(TTL).toString())));
            return Optional.of(new Held(response.seqNo(), response.primaryTerm()));
        } catch (ElasticsearchException ex) {
            if (ex.status() == CONFLICT) {
                return Optional.empty();
            }
            throw ex;
        }
    }

    private Optional<Held> takeOverIfExpired() throws IOException {
        GetResponse<Map> current = client.get(g -> g.index(LOCK_INDEX).id(LOCK_ID), Map.class);
        if (!current.found()) {
            return Optional.empty();
        }
        Instant expiresAt = Instant.parse(String.valueOf(current.source().get("expiresAt")));
        if (expiresAt.isAfter(Instant.now())) {
            return Optional.empty();
        }
        try {
            client.delete(d -> d.index(LOCK_INDEX).id(LOCK_ID)
                .ifSeqNo(current.seqNo())
                .ifPrimaryTerm(current.primaryTerm()));
        } catch (ElasticsearchException ex) {
            if (ex.status() == CONFLICT) {
                return Optional.empty();
            }
            throw ex;
        }
        return create();
    }
}
