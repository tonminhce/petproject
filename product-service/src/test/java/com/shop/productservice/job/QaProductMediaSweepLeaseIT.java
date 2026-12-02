package com.shop.productservice.job;

import com.shop.productservice.client.MediaHeadClient;
import com.shop.productservice.config.ProductMediaSweepProperties;
import com.shop.productservice.constant.ProductStatus;
import com.shop.productservice.entity.Product;
import com.shop.productservice.repository.ProductRepository;
import com.shop.productservice.service.ProductMediaService;
import com.shop.productservice.service.ProductMetrics;
import com.shop.productservice.support.AbstractIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class QaProductMediaSweepLeaseIT extends AbstractIntegrationTest {

    private static final String LEASE = "product-media-sweep";

    @Autowired ProductRepository repo;
    @Autowired JdbcTemplate jdbc;
    @Autowired ProductMediaService productMediaService;
    @Autowired ProductMetrics metrics;

    @BeforeEach
    void freeLeaseAndSeedProducts() {
        jdbc.update("UPDATE job_lease SET locked_until = TIMESTAMPTZ '1970-01-01 00:00:00+00', holder = NULL "
            + "WHERE name = ?", LEASE);
        for (int i = 0; i < 3; i++) {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            repo.saveAndFlush(Product.builder().title("Lease probe " + suffix).slug("lease-" + suffix)
                .sku("LEASE-" + suffix).priceUnit(new BigDecimal("1.00")).quantity(1)
                .status(ProductStatus.ACTIVE).mediaId(UUID.randomUUID()).build());
        }
    }

    private ProductMediaSweepJob job(MediaHeadClient head) {
        return new ProductMediaSweepJob(repo, head, productMediaService,
            new ProductMediaSweepProperties(true, "0 */30 * * * *", 100), metrics, jdbc);
    }

    private MediaHeadClient healthyHead() {
        MediaHeadClient head = mock(MediaHeadClient.class);
        when(head.exists(any())).thenReturn(true);
        return head;
    }

    private boolean leaseFreeNow() {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "select locked_until < now() from job_lease where name = ?", Boolean.class, LEASE));
    }

    @Test
    void secondReplicaIsExcludedWhileLeaseIsHeldAndRunsAfterRelease() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        MediaHeadClient headA = mock(MediaHeadClient.class);
        when(headA.exists(any())).thenAnswer(inv -> {
            entered.countDown();
            release.await(60, TimeUnit.SECONDS);
            return true;
        });
        Thread a = new Thread(() -> job(headA).sweep());
        a.start();
        assertThat(entered.await(60, TimeUnit.SECONDS)).isTrue();

        MediaHeadClient headB = healthyHead();
        job(headB).sweep();
        verifyNoInteractions(headB);

        release.countDown();
        a.join(60_000);
        assertThat(leaseFreeNow()).as("lease released in finally after the holder finished").isTrue();

        MediaHeadClient headC = healthyHead();
        job(headC).sweep();
        verify(headC, atLeastOnce()).exists(any());
    }

    @Test
    void leaseIsReleasedWhenTheCycleFailsSoAnotherReplicaRunsImmediately() {
        MediaHeadClient failing = mock(MediaHeadClient.class);
        when(failing.exists(any())).thenThrow(new IllegalStateException("media head outage"));
        job(failing).sweep();
        assertThat(leaseFreeNow()).as("finally released the lease after the failed cycle").isTrue();

        MediaHeadClient next = healthyHead();
        job(next).sweep();
        verify(next, atLeastOnce()).exists(any());
    }

    @Test
    void expiredLeaseIsTakenOverAndFormerHolderCannotReleaseTheNewLease() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        MediaHeadClient headA = mock(MediaHeadClient.class);
        when(headA.exists(any())).thenAnswer(inv -> {
            entered.countDown();
            releaseA.await(60, TimeUnit.SECONDS);
            return true;
        });
        Thread a = new Thread(() -> job(headA).sweep());
        a.start();
        assertThat(entered.await(60, TimeUnit.SECONDS)).isTrue();

        jdbc.update("UPDATE job_lease SET locked_until = now() - interval '1 minute' WHERE name = ?", LEASE);

        CountDownLatch enteredB = new CountDownLatch(1);
        CountDownLatch releaseB = new CountDownLatch(1);
        MediaHeadClient headB = mock(MediaHeadClient.class);
        when(headB.exists(any())).thenAnswer(inv -> {
            enteredB.countDown();
            releaseB.await(60, TimeUnit.SECONDS);
            return true;
        });
        Thread b = new Thread(() -> job(headB).sweep());
        b.start();
        assertThat(enteredB.await(60, TimeUnit.SECONDS)).as("replica B takes over the expired lease").isTrue();

        releaseA.countDown();
        a.join(60_000);
        assertThat(leaseFreeNow()).as("former holder's release must not free the new holder's lease").isFalse();

        MediaHeadClient headC = healthyHead();
        job(headC).sweep();
        verifyNoInteractions(headC);

        releaseB.countDown();
        b.join(60_000);
    }
}
