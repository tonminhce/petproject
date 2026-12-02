package com.shop.productservice.job;

import com.shop.productservice.client.MediaHeadClient;
import com.shop.productservice.config.ProductMediaSweepProperties;
import com.shop.productservice.entity.Product;
import com.shop.productservice.repository.ProductRepository;
import com.shop.productservice.service.ProductMediaService;
import com.shop.productservice.service.ProductMetrics;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Component
@RequiredArgsConstructor
@Slf4j
public class ProductMediaSweepJob {

    static final String LEASE_NAME = "product-media-sweep";
    static final Duration LEASE_TTL = Duration.ofMinutes(20);
    private static final String ACQUIRE_LEASE_SQL =
        "UPDATE job_lease SET holder = ?, locked_until = ? WHERE name = ? AND locked_until < ?";
    private static final String RELEASE_LEASE_SQL =
        "UPDATE job_lease SET locked_until = ? WHERE name = ? AND holder = ?";

    private final ProductRepository productRepository;
    private final MediaHeadClient mediaHeadClient;
    private final ProductMediaService productMediaService;
    private final ProductMediaSweepProperties properties;
    private final ProductMetrics metrics;
    private final JdbcTemplate jdbcTemplate;
    private final String replicaId = UUID.randomUUID().toString();
    private UUID cursor;

    @Scheduled(cron = "${shop.product.media-sweep.cron:0 */30 * * * *}")
    public void sweep() {
        if (!properties.enabled()) {
            return;
        }
        Instant now = Instant.now();
        if (!acquireLease(now)) {
            log.debug("Media sweep lease is held by another replica — skipping this cycle");
            return;
        }
        int checked = 0;
        int cleared = 0;
        try {
            PageRequest pageRequest = PageRequest.of(0, properties.limit());
            Slice<Product> page = cursor == null
                ? productRepository.findByMediaIdIsNotNullOrderByIdAsc(pageRequest)
                : productRepository.findByMediaIdIsNotNullAndIdGreaterThanOrderByIdAsc(cursor, pageRequest);
            List<Product> rows = page.getContent();
            for (Product product : rows) {
                UUID mediaId = product.getMediaId();
                checked++;
                metrics.recordSweepChecked();
                if (mediaHeadClient.exists(mediaId)) {
                    continue;
                }
                try {
                    long removed = productMediaService.clearReference(mediaId);
                    cleared += removed;
                    metrics.recordSweepCleared(removed);
                } catch (OptimisticLockingFailureException conflict) {
                    log.info("Media sweep skipped media {} after an optimistic-lock conflict; continuing", mediaId);
                }
            }
            cursor = page.hasNext() && !rows.isEmpty() ? rows.getLast().getId() : null;
            log.info("Media sweep cycle complete: checked {} product(s), cleared {} reference(s), limit {}",
                checked, cleared, properties.limit());
        } catch (Exception ex) {
            log.warn("Media sweep cycle SKIPPED after checked={} cleared={} — media integrity " +
                "verification failed, remaining rows left untouched (fail-safe, will retry next cycle)",
                checked, cleared, ex);
        } finally {
            releaseLease();
        }
    }

    private boolean acquireLease(Instant now) {
        Timestamp until = Timestamp.from(now.plus(LEASE_TTL));
        return jdbcTemplate.update(ACQUIRE_LEASE_SQL, replicaId, until, LEASE_NAME, Timestamp.from(now)) == 1;
    }

    private void releaseLease() {
        jdbcTemplate.update(RELEASE_LEASE_SQL, Timestamp.from(Instant.EPOCH), LEASE_NAME, replicaId);
    }
}
