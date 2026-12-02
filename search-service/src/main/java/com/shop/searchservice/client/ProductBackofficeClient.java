package com.shop.searchservice.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.shop.common.core.constants.ApiPaths;
import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.common.core.viewmodel.ApiResponse;
import com.shop.common.core.viewmodel.PageResponse;
import com.shop.searchservice.config.ShopServicesProperties;
import com.shop.searchservice.security.ServiceTokenProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriBuilder;

import java.math.BigDecimal;
import java.net.URI;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

@Component
@RequiredArgsConstructor
@Slf4j
public class ProductBackofficeClient {

    private static final ParameterizedTypeReference<ApiResponse<PageResponse<ProductSnapshot>>> RESPONSE_TYPE =
        new ParameterizedTypeReference<>() {};

    private final ShopServicesProperties props;

    @Qualifier("productRestClient")
    private final RestClient restClient;

    private final ServiceTokenProvider serviceTokenProvider;

    public PageResponse<ProductSnapshot> fetchPage(int page, int size) {
        return fetch("page " + page, uriBuilder -> uriBuilder.path(ApiPaths.BACKOFFICE_PRODUCTS)
            .queryParam("page", page)
            .queryParam("size", size)
            .queryParam("status", "ACTIVE")
            .build());
    }

    public PageResponse<ProductSnapshot> fetchAfter(UUID afterId, int size) {
        return fetch("after " + afterId, uriBuilder -> uriBuilder.path(ApiPaths.BACKOFFICE_PRODUCTS + "/keyset")
            .queryParamIfPresent("afterId", Optional.ofNullable(afterId))
            .queryParam("size", size)
            .queryParam("status", "ACTIVE")
            .build());
    }

    private PageResponse<ProductSnapshot> fetch(String cursor, Function<UriBuilder, URI> uri) {
        try {
            ApiResponse<PageResponse<ProductSnapshot>> resp = restClient.get()
                .uri(uri)
                .header("Authorization", "Bearer " + serviceTokenProvider.getToken())
                .retrieve()
                .body(RESPONSE_TYPE);
            if (resp == null || resp.data() == null) {
                log.error("Reindex source {} returned no data — failing fast", cursor);
                throw BusinessException.of(ErrorCode.SEARCH_QUERY_FAILED);
            }
            return resp.data();
        } catch (RestClientException ex) {
            log.error("Reindex source {} fetch failed — failing fast", cursor, ex);
            throw BusinessException.of(ErrorCode.SEARCH_QUERY_FAILED);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ProductSnapshot(
        UUID id,
        String title,
        String slug,
        String description,
        BigDecimal priceUnit,
        String status,
        String imageUrl,
        BigDecimal avgRating,
        Integer ratingCount,
        UUID categoryId,
        String categoryTitle,
        UUID brandId,
        String brandName,
        String updatedAt
    ) {}
}
