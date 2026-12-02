package com.shop.productservice.service;

import com.shop.productservice.constant.ProductStatus;
import com.shop.productservice.dto.ProductFilter;
import com.shop.productservice.entity.Product;
import com.shop.productservice.repository.ProductRepository;
import com.shop.productservice.support.AbstractIntegrationTest;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ProductServiceFilterSpecIT extends AbstractIntegrationTest {

    @Autowired ProductService productService;
    @Autowired ProductRepository productRepository;

    @Test
    void findAllDetailAfter_keysetPaging_doesNotSkipRowsWhenAReadRowIsDeleted() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        List<UUID> ours = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ours.add(productRepository.save(Product.builder()
                .title("Keyset-" + i + "-" + suffix)
                .slug("keyset-" + i + "-" + suffix)
                .sku("KS-" + i + "-" + suffix)
                .priceUnit(new BigDecimal("10.00"))
                .quantity(1)
                .status(ProductStatus.ACTIVE)
                .build()).getId());
        }

        Set<UUID> seen = new HashSet<>();
        UUID removed = null;
        UUID after = null;
        while (true) {
            var page = productService.findAllDetailAfter(new ProductFilter(null, null, null), after, 2);
            if (page.content().isEmpty()) {
                break;
            }
            for (var row : page.content()) {
                assertThat(seen.add(row.id())).as("keyset paging must not repeat rows").isTrue();
                after = row.id();
            }
            if (removed == null) {
                removed = ours.stream().filter(seen::contains).findFirst().orElse(null);
                if (removed != null) {
                    productRepository.deleteById(removed);
                }
            }
            if (page.last()) {
                break;
            }
        }

        assertThat(removed).as("a row of this test must have been read before the deletion").isNotNull();
        for (UUID id : ours) {
            if (!id.equals(removed)) {
                assertThat(seen).as("unread row %s must not be skipped", id).contains(id);
            }
        }
    }

    @Test
    void findAll_withNullStatus_defaultsToActive_andHidesDraftRows() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        UUID activeId = productRepository.save(Product.builder()
            .title("Active-" + suffix)
            .slug("active-" + suffix)
            .sku("ACT-" + suffix)
            .priceUnit(new BigDecimal("10.00"))
            .quantity(1)
            .status(ProductStatus.ACTIVE)
            .build()).getId();
        UUID draftId = productRepository.save(Product.builder()
            .title("Draft-" + suffix)
            .slug("draft-" + suffix)
            .sku("DRF-" + suffix)
            .priceUnit(new BigDecimal("10.00"))
            .quantity(1)
            .status(ProductStatus.DRAFT)
            .build()).getId();

        var page = productService.findAll(
            new ProductFilter(null, null, null),
            PageRequest.of(0, 50));

        assertThat(page.content())
            .as("storefront findAll with null status must return only ACTIVE rows")
            .extracting(com.shop.productservice.dto.response.ProductSummaryResponse::id,
                com.shop.productservice.dto.response.ProductSummaryResponse::status)
            .contains(Tuple.tuple(activeId, ProductStatus.ACTIVE))
            .doesNotContain(Tuple.tuple(draftId, ProductStatus.DRAFT));
    }

    @Test
    void findAllDetail_withNullStatus_keepsAllStatuses_forBackofficeAndReindex() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        UUID activeId = productRepository.save(Product.builder()
            .title("Active2-" + suffix)
            .slug("active2-" + suffix)
            .sku("ACT2-" + suffix)
            .priceUnit(new BigDecimal("10.00"))
            .quantity(1)
            .status(ProductStatus.ACTIVE)
            .build()).getId();
        UUID draftId = productRepository.save(Product.builder()
            .title("Draft2-" + suffix)
            .slug("draft2-" + suffix)
            .sku("DRF2-" + suffix)
            .priceUnit(new BigDecimal("10.00"))
            .quantity(1)
            .status(ProductStatus.DRAFT)
            .build()).getId();

        var page = productService.findAllDetail(
            new ProductFilter(null, null, null),
            PageRequest.of(0, 50));

        assertThat(page.content())
            .as("backoffice findAllDetail with null status must return ALL statuses")
            .extracting(com.shop.productservice.dto.response.ProductDetailResponse::id,
                com.shop.productservice.dto.response.ProductDetailResponse::status)
            .contains(
                Tuple.tuple(activeId, ProductStatus.ACTIVE),
                Tuple.tuple(draftId, ProductStatus.DRAFT));
    }
}
