package com.shop.productservice.service.impls;

import com.shop.common.core.exception.BusinessException;
import com.shop.productservice.constant.ProductStatus;
import com.shop.productservice.dto.request.ProductUpdateRequest;
import com.shop.productservice.entity.Product;
import com.shop.productservice.repository.ProductRepository;
import com.shop.productservice.service.ProductService;
import com.shop.productservice.support.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class QaProductConcurrentUpdateIT extends AbstractIntegrationTest {

    private static final int PARTIES = 16;
    private static final int MAX_ROUNDS = 5;

    @Autowired ProductService productService;
    @Autowired ProductRepository repo;
    @Autowired JdbcTemplate jdbc;

    @Test
    void concurrentUpdatesAreSerializedByVersionAndLosersGet409Code() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Product seeded = repo.saveAndFlush(Product.builder()
            .title("Concurrent seed").slug("qa-conc-" + suffix).sku("QA-CONC-" + suffix)
            .priceUnit(new BigDecimal("10.00")).quantity(1).status(ProductStatus.ACTIVE).build());
        UUID id = seeded.getId();

        int conflictsSeen = 0;
        for (int round = 0; round < MAX_ROUNDS && conflictsSeen == 0; round++) {
            long versionBefore = version(id);
            List<String> outcomes = runRound(id, round);
            long ok = outcomes.stream().filter("OK"::equals).count();
            long conflicts = outcomes.stream().filter("PRD-2012"::equals).count();
            assertThat(outcomes).as("round %d: every outcome is success or PRD-2012", round)
                .allMatch(o -> o.equals("OK") || o.equals("PRD-2012"));
            assertThat(ok + conflicts).isEqualTo(PARTIES);
            assertThat(version(id)).as("round %d: one version bump per successful update", round)
                .isEqualTo(versionBefore + ok);
            conflictsSeen += (int) conflicts;
        }
        assertThat(conflictsSeen).as("at least one stale writer was rejected with PRD-2012 (409)").isPositive();
    }

    private List<String> runRound(UUID id, int round) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(PARTIES);
        CyclicBarrier barrier = new CyclicBarrier(PARTIES);
        ConcurrentLinkedQueue<String> outcomes = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Throwable> other = new ConcurrentLinkedQueue<>();
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < PARTIES; i++) {
                final int n = i;
                futures.add(pool.submit(() -> {
                    try {
                        barrier.await(30, TimeUnit.SECONDS);
                        productService.update(id, new ProductUpdateRequest("title-" + round + "-" + n,
                            null, null, null, null, null, null, null, null, null, null, null, null, null));
                        outcomes.add("OK");
                    } catch (BusinessException ex) {
                        outcomes.add(ex.getErrorCode());
                    } catch (Throwable t) {
                        other.add(t);
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get(120, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(other).as("no non-business failure (lock timeout, 500) surfaced").isEmpty();
        return new ArrayList<>(outcomes);
    }

    private long version(UUID id) {
        Long v = jdbc.queryForObject("select version from products where id = ?", Long.class, id);
        return v == null ? -1L : v;
    }
}
