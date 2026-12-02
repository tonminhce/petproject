package com.shop.productservice.service.impls;

import com.shop.common.core.exception.BusinessException;
import com.shop.productservice.client.InventoryReservationClient;
import com.shop.productservice.client.MediaHeadClient;
import com.shop.productservice.constant.ProductStatus;
import com.shop.productservice.dto.request.ProductUpdateRequest;
import com.shop.productservice.entity.Product;
import com.shop.productservice.mapper.ProductMapper;
import com.shop.productservice.repository.BrandRepository;
import com.shop.productservice.repository.CategoryRepository;
import com.shop.productservice.repository.ProductRepository;
import com.shop.productservice.service.ProductEventPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.CacheManager;
import org.springframework.data.domain.AuditorAware;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class QaProductPrecedenceAndDeleteRaceTest {

    @Mock ProductRepository repo;
    @Mock CategoryRepository categoryRepo;
    @Mock BrandRepository brandRepo;
    @Mock ProductMapper mapper;
    @Mock ProductEventPublisher publisher;
    @Mock AuditorAware<String> auditorAware;
    @Mock MediaHeadClient mediaHeadClient;
    @Mock InventoryReservationClient inventoryReservationClient;
    @Mock CacheManager cacheManager;
    @Mock TransactionTemplate transactionTemplate;
    @InjectMocks ProductServiceImpl service;

    private static final UUID ID = UUID.fromString("00000000-0000-0000-0000-0000000000b1");
    private static final UUID MEDIA_ID = UUID.fromString("00000000-0000-0000-0000-0000000000c1");

    @BeforeEach
    void runCallbacksInline() {
        lenient().when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(null);
        });
        lenient().doAnswer(invocation -> {
            Consumer<TransactionStatus> callback = invocation.getArgument(0);
            callback.accept(null);
            return null;
        }).when(transactionTemplate).executeWithoutResult(any());
    }

    private Product sampleProduct() {
        return Product.builder().id(ID).title("iPhone 15").slug("iphone-15").sku("IP15-002")
            .priceUnit(new BigDecimal("999.00")).quantity(10).status(ProductStatus.ACTIVE)
            .avgRating(new BigDecimal("0.00")).ratingCount(0).build();
    }

    @Test
    void update_duplicateSku_rejectedBeforeMediaCheck_PRD2005() {
        ProductUpdateRequest req = new ProductUpdateRequest(null, null, null, "TAKEN-SKU", null, null, null, null,
            MEDIA_ID, null, null, null, null, false);
        when(repo.findById(ID)).thenReturn(Optional.of(sampleProduct()));
        when(repo.existsBySkuAndIdNot("TAKEN-SKU", ID)).thenReturn(true);

        assertThatThrownBy(() -> service.update(ID, req))
            .isInstanceOfSatisfying(BusinessException.class,
                ex -> assertThat(ex.getErrorCode()).isEqualTo("PRD-2005"));
        verifyNoInteractions(mediaHeadClient);
    }

    @Test
    void delete_reservationCommittedAfterCheck_stillSoftDeletes_residualPROD003() {
        Product product = sampleProduct();
        AtomicBoolean reservationCommittedBeforeLock = new AtomicBoolean(false);
        when(repo.findById(ID)).thenReturn(Optional.of(product));
        when(inventoryReservationClient.activeReservationCount(ID)).thenReturn(OptionalLong.of(0));
        when(repo.findByIdForUpdate(ID)).thenAnswer(invocation -> {
            reservationCommittedBeforeLock.set(true);
            return Optional.of(product);
        });
        when(auditorAware.getCurrentAuditor()).thenReturn(Optional.of("admin@example.com"));
        when(repo.save(any(Product.class))).thenAnswer(invocation -> invocation.getArgument(0));

        service.delete(ID);

        assertThat(reservationCommittedBeforeLock)
            .as("inventory committed a live reservation between the check and the row lock").isTrue();
        verify(inventoryReservationClient, times(1)).activeReservationCount(ID);
        verify(publisher).publishDeleted(product);
    }
}
