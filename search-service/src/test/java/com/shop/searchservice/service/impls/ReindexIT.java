package com.shop.searchservice.service.impls;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.searchservice.dto.response.ReindexResponse;
import com.shop.searchservice.kafka.ProductLifecycleEvent;
import com.shop.searchservice.service.ProductSearchService;
import com.shop.searchservice.service.ReindexService;
import com.shop.searchservice.support.AbstractSearchIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.serverError;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class ReindexIT extends AbstractSearchIntegrationTest {

    private static final String SNAPSHOT_UPDATED_AT = "2026-08-31T09:30:00Z";

    static final WireMockServer productServer = new WireMockServer(0);
    static final WireMockServer keycloakServer = new WireMockServer(0);

    static {
        productServer.start();
        keycloakServer.start();
        keycloakServer.stubFor(post(urlMatching("/realms/.*/protocol/openid-connect/token"))
            .willReturn(okJson(
                "{\"access_token\":\"dummy-jwt\",\"expires_in\":3600,\"token_type\":\"Bearer\"}")));
    }

    @DynamicPropertySource
    static void downstreamProps(DynamicPropertyRegistry r) {
        r.add("shop.services.product.url", productServer::baseUrl);
        r.add("shop.services.keycloak.token-url",
            () -> keycloakServer.url("/realms/test/protocol/openid-connect/token"));
    }

    @Autowired
    private ElasticsearchClient client;

    @Autowired
    private ReindexService reindexService;

    @Autowired
    private ProductSearchService productSearchService;

    @BeforeEach
    void resetDownstreamStubs() {
        productServer.resetAll();
    }

    @Test
    @DisplayName("full reindex streams 2 pages, swaps alias to v(n+1), deletes old indices, docs queryable")
    void fullReindexStreamsPagesSwapsAliasAndDeletesOld() throws Exception {
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        UUID p3 = UUID.randomUUID();
        int beforeMax = maxGeneration();
        stubPage(0, false, 2, snapshotJson(p1, "iPhone 15"), snapshotJson(p2, "Galaxy S25"));
        stubPage(1, true, 2, snapshotJson(p3, "Pixel 10"));

        ReindexResponse response = reindexService.reindex(false);

        String newIndex = "products-v" + (beforeMax + 1);
        assertThat(response.indexed()).isEqualTo(3);
        assertThat(response.indexName()).isEqualTo(newIndex);
        assertThat(response.tookMs()).isGreaterThanOrEqualTo(0);

        client.indices().refresh(r -> r.index("products"));

        assertThat(aliasIndices()).containsExactly(newIndex);
        assertThat(generationIndices()).containsExactly(newIndex);

        Map<String, Object> doc = docViaAlias(p1);
        assertThat(doc)
            .containsEntry("id", p1.toString())
            .containsEntry("title", "iPhone 15")
            .containsEntry("description", "Apple smartphone")
            .containsEntry("brandName", "Apple")
            .containsEntry("brandId", "11111111-1111-1111-1111-111111111111")
            .containsEntry("categoryId", "22222222-2222-2222-2222-222222222222")
            .containsEntry("categoryName", "Phones")
            .containsEntry("slug", "iphone-15")
            .containsEntry("imageUrl", "http://img/iphone.png")
            .containsEntry("status", "ACTIVE")
            .containsEntry("updatedAt", "2026-08-31T09:30:00Z");
        assertThat(((Number) doc.get("price")).doubleValue()).isEqualTo(999.00d);
        assertThat(((Number) doc.get("avgRating")).doubleValue()).isEqualTo(4.50d);
        assertThat(((Number) doc.get("ratingCount")).intValue()).isEqualTo(12);

        productServer.verify(getRequestedFor(urlPathEqualTo(KEYSET_PATH)).withQueryParam("afterId", absent()));
        productServer.verify(getRequestedFor(urlPathEqualTo(KEYSET_PATH)).withQueryParam("afterId", matching(".+")));
    }

    @Test
    @DisplayName("dryRun counts ACTIVE source rows only — no index creation, no alias change")
    void dryRunCountsOnlyWithoutCreatingIndexOrSwapping() throws Exception {
        int beforeMax = maxGeneration();
        Set<String> aliasBefore = aliasIndices();
        stubPage(0, true, 1, snapshotJson(UUID.randomUUID(), "iPhone 15"),
            snapshotJson(UUID.randomUUID(), "Galaxy S25"));

        ReindexResponse response = reindexService.reindex(true);

        assertThat(response.indexed()).isEqualTo(2);
        assertThat(response.indexName()).isEqualTo(aliasBefore.iterator().next());
        assertThat(maxGeneration()).isEqualTo(beforeMax);
        assertThat(aliasIndices()).isEqualTo(aliasBefore);
    }

    @Test
    @DisplayName("second concurrent call is rejected with 409 SRH-12001 (in-process lock)")
    void concurrentSecondCallReturns409() throws Exception {
        stubPage(0, true, 1, snapshotJson(UUID.randomUUID(), "Slow Phone"));
        productServer.stubFor(get(urlPathEqualTo(KEYSET_PATH)).withQueryParam("afterId", absent())
            .willReturn(okJson(pageJson(0, 1, true, snapshotJson(UUID.randomUUID(), "Slow Phone")))
                .withFixedDelay(800)));

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<ReindexResponse> first = executor.submit(() -> reindexService.reindex(false));
            await().atMost(java.time.Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(productServer.getAllServeEvents()).hasSize(1));

            assertThatThrownBy(() -> reindexService.reindex(false))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                    assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.SEARCH_REINDEX_IN_PROGRESS.getCode()));

            assertThat(first.get(20, TimeUnit.SECONDS).indexed()).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("source 500 mid-stream → 503 SRH-12002, alias untouched (no swap)")
    void sourceFailureMidStreamKeepsAliasAndReturns503() throws Exception {
        Set<String> aliasBefore = aliasIndices();
        stubPage(0, false, 2, snapshotJson(UUID.randomUUID(), "iPhone 15"));
        productServer.stubFor(get(urlPathEqualTo(KEYSET_PATH)).withQueryParam("afterId", matching(".+"))
            .willReturn(serverError()));

        assertThatThrownBy(() -> reindexService.reindex(false))
            .isInstanceOfSatisfying(BusinessException.class, ex ->
                assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.SEARCH_QUERY_FAILED.getCode()));

        assertThat(aliasIndices()).isEqualTo(aliasBefore);
    }

    @Test
    @DisplayName("orphan index from a failed run is skipped (max+1) and reaped by the next success")
    void orphanFromFailedRunIsSkippedAndReapedByNextSuccess() throws Exception {
        int beforeMax = maxGeneration();
        stubPage(0, false, 2, snapshotJson(UUID.randomUUID(), "iPhone 15"));
        productServer.stubFor(get(urlPathEqualTo(KEYSET_PATH)).withQueryParam("afterId", matching(".+"))
            .willReturn(serverError()));
        assertThatThrownBy(() -> reindexService.reindex(false))
            .isInstanceOf(BusinessException.class);
        assertThat(maxGeneration()).isEqualTo(beforeMax + 1);

        productServer.resetAll();
        stubPage(0, true, 1, snapshotJson(UUID.randomUUID(), "iPhone 15"));

        ReindexResponse response = reindexService.reindex(false);

        assertThat(response.indexName()).isEqualTo("products-v" + (beforeMax + 2));
        assertThat(generationIndices()).containsExactly(response.indexName());
        assertThat(aliasIndices()).containsExactly(response.indexName());
    }


    @Test
    @DisplayName("reindexed doc carries the external version: a stale event is refused, a newer one is applied")
    void reindexedDocumentKeepsMonotonicProjection() throws Exception {
        UUID p1 = UUID.randomUUID();
        int beforeMax = maxGeneration();
        stubPage(0, true, 1, snapshotJson(p1, "iPhone 15"));

        ReindexResponse response = reindexService.reindex(false);

        assertThat(response.indexed()).isEqualTo(1);
        assertThat(response.indexName()).isEqualTo("products-v" + (beforeMax + 1));

        client.indices().refresh(r -> r.index("products"));
        assertThat(docVersionViaAlias(p1)).isEqualTo(externalVersion(SNAPSHOT_UPDATED_AT));

        productSearchService.index(lifecycleEvent(p1, "2026-08-31T08:00:00Z", "Stale iPhone 15"));
        client.indices().refresh(r -> r.index("products"));
        assertThat(docViaAlias(p1)).containsEntry("title", "iPhone 15");

        productSearchService.index(lifecycleEvent(p1, "2026-08-31T10:30:00Z", "Fresh iPhone 15"));
        client.indices().refresh(r -> r.index("products"));
        assertThat(docViaAlias(p1)).containsEntry("title", "Fresh iPhone 15");
    }

    private ProductLifecycleEvent lifecycleEvent(UUID productId, String occurredAt, String title) {
        return new ProductLifecycleEvent(
            UUID.randomUUID().toString(), "ProductUpdated", occurredAt, productId, "iphone-15",
            "ACTIVE", title, "Apple smartphone",
            UUID.fromString("11111111-1111-1111-1111-111111111111"), "Apple",
            UUID.fromString("22222222-2222-2222-2222-222222222222"), "Phones",
            new BigDecimal("999.00"), "http://img/iphone.png",
            new BigDecimal("4.50"), 12, occurredAt);
    }

    private long externalVersion(String timestamp) {
        Instant instant = Instant.parse(timestamp);
        return instant.getEpochSecond() * 1_000_000_000L + instant.getNano();
    }

    private long docVersionViaAlias(UUID productId) throws Exception {
        return client.get(g -> g.index("products").id(productId.toString()), Map.class).version();
    }

    private static final String KEYSET_PATH = "/api/v1/backoffice/products/keyset";

    private void stubPage(int page, boolean last, int totalPages, String... snapshots) {
        productServer.stubFor(get(urlPathEqualTo(KEYSET_PATH))
            .withQueryParam("afterId", page == 0 ? absent() : matching(".+"))
            .willReturn(okJson(pageJson(page, totalPages, last, snapshots))));
    }

    private static String snapshotJson(UUID id, String title) {
        return """
            {"id":"%s","title":"%s","slug":"%s","description":"Apple smartphone",
             "priceUnit":999.00,"status":"ACTIVE","imageUrl":"http://img/iphone.png",
             "avgRating":4.50,"ratingCount":12,
             "categoryId":"22222222-2222-2222-2222-222222222222","categoryTitle":"Phones",
             "brandId":"11111111-1111-1111-1111-111111111111","brandName":"Apple",
             "updatedAt":"%s","sku":"IGNORED","quantity":9}
            """.formatted(id, title, title.toLowerCase().replace(" ", "-"), SNAPSHOT_UPDATED_AT)
            .replace("\n", " ");
    }

    private static String pageJson(int page, int totalPages, boolean last, String... snapshots) {
        return """
            {"success":true,"code":"OK","data":{"content":[%s],"page":%d,"size":200,
             "totalElements":%d,"totalPages":%d,"first":%s,"last":%s}}
            """.formatted(String.join(",", snapshots), page, snapshots.length, totalPages,
                page == 0, last).replace("\n", " ");
    }

    private int maxGeneration() throws Exception {
        return generationIndices().stream()
            .mapToInt(name -> Integer.parseInt(name.substring("products-v".length())))
            .max().orElse(0);
    }

    private List<String> generationIndices() throws Exception {
        return client.indices().get(g -> g.index("products-v*")).indices().keySet().stream().sorted().toList();
    }

    private Set<String> aliasIndices() throws Exception {
        return client.indices().getAlias(a -> a.name("products")).aliases().keySet();
    }

    private Map<String, Object> docViaAlias(UUID productId) throws Exception {
        var response = client.get(g -> g.index("products").id(productId.toString()), Map.class);
        return response.found() ? response.source() : null;
    }
}
