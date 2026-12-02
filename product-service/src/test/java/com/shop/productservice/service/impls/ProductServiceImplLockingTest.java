package com.shop.productservice.service.impls;

import com.shop.productservice.client.InventoryReservationClient;
import com.shop.productservice.client.MediaHeadClient;
import com.shop.productservice.constant.ProductStatus;
import com.shop.productservice.dto.request.ProductUpdateRequest;
import com.shop.productservice.dto.response.ProductDetailResponse;
import com.shop.productservice.entity.Product;
import com.shop.productservice.mapper.ProductMapper;
import com.shop.productservice.repository.BrandRepository;
import com.shop.productservice.repository.CategoryRepository;
import com.shop.productservice.repository.ProductRepository;
import com.shop.productservice.service.ProductEventPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ProductServiceImplLockingTest {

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
    private final AtomicBoolean inTransaction = new AtomicBoolean(false);

    @BeforeEach
    void runCallbacksAndTrackTransactionScope() {
        lenient().when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return runTracked(() -> callback.doInTransaction(null));
        });
        lenient().doAnswer(invocation -> {
            Consumer<TransactionStatus> callback = invocation.getArgument(0);
            runTracked(() -> {
                callback.accept(null);
                return null;
            });
            return null;
        }).when(transactionTemplate).executeWithoutResult(any());
    }

    private <T> T runTracked(java.util.concurrent.Callable<T> body) {
        inTransaction.set(true);
        try {
            return body.call();
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        } finally {
            inTransaction.set(false);
        }
    }

    private Product sampleProduct() {
        return Product.builder().id(ID).title("iPhone 15").slug("iphone-15").sku("IP15-002")
                .priceUnit(new BigDecimal("999.00")).quantity(10).status(ProductStatus.ACTIVE)
                .avgRating(new BigDecimal("0.00")).ratingCount(0).build();
    }

    @Test
    @DisplayName("the product is loaded inside the update transaction, never before it")
    void updateLoadsTheProductInsideTheTransaction() {
        Product product = sampleProduct();
        when(repo.findById(ID)).thenAnswer(invocation -> {
            assertThat(inTransaction.get()).as("the entity load must run inside the transaction").isTrue();
            return Optional.of(product);
        });
        when(repo.save(any(Product.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(mapper.toDetailResponse(any(Product.class))).thenReturn(mock(ProductDetailResponse.class));

        service.update(ID, new ProductUpdateRequest(null, null, null, null, null, null, null, null,
            null, null, null, null, null, null));

        verify(publisher).publishUpdated(product);
    }

    @Test
    @DisplayName("the live-reservation check runs before the delete transaction, never while the row is locked")
    void deleteChecksLiveReservationsOutsideTheLockedTransaction() {
        Product product = sampleProduct();
        when(repo.findById(ID)).thenReturn(Optional.of(product));
        when(inventoryReservationClient.activeReservationCount(ID)).thenAnswer(invocation -> {
            assertThat(inTransaction.get()).as("the reservation check must not hold the row lock").isFalse();
            return OptionalLong.of(0);
        });
        when(repo.findByIdForUpdate(ID)).thenAnswer(invocation -> {
            assertThat(inTransaction.get()).as("the row lock must be taken inside the transaction").isTrue();
            return Optional.of(product);
        });
        when(auditorAware.getCurrentAuditor()).thenReturn(Optional.of("admin@example.com"));
        when(repo.save(any(Product.class))).thenAnswer(invocation -> invocation.getArgument(0));

        service.delete(ID);

        verify(publisher).publishDeleted(product);
    }
}
