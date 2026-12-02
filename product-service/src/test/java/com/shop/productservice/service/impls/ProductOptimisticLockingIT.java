package com.shop.productservice.service.impls;

import com.shop.productservice.constant.ProductStatus;
import com.shop.productservice.entity.Product;
import com.shop.productservice.repository.ProductRepository;
import com.shop.productservice.support.AbstractIntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductOptimisticLockingIT extends AbstractIntegrationTest {

    @Autowired
    ProductRepository repo;

    @Test
    @DisplayName("a stale product snapshot cannot overwrite a newer committed version")
    void staleProductWriteIsRejected() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Product created = repo.saveAndFlush(Product.builder()
            .title("Lock probe").slug("lock-probe-" + suffix).sku("LOCK-" + suffix)
            .priceUnit(new BigDecimal("10.00")).quantity(1).status(ProductStatus.ACTIVE).build());
        UUID id = created.getId();

        Product first = repo.findById(id).orElseThrow();
        Product second = repo.findById(id).orElseThrow();

        first.setTitle("first writer");
        repo.saveAndFlush(first);

        second.setTitle("second writer");
        assertThatThrownBy(() -> repo.saveAndFlush(second))
            .isInstanceOf(ObjectOptimisticLockingFailureException.class);

        assertThat(repo.findById(id).orElseThrow().getTitle()).isEqualTo("first writer");
    }
}
