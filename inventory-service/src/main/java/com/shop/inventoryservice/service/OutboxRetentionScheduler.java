package com.shop.inventoryservice.service;

import com.shop.common.core.constants.OutboxStatus;
import com.shop.inventoryservice.repository.OutboxEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

@Component
@RequiredArgsConstructor
@Slf4j
public class OutboxRetentionScheduler {

    private final OutboxEventRepository outboxRepository;
    private final PlatformTransactionManager txManager;

    @Value("${inventory.outbox.retention-batch-size:500}")
    private int batchSize;

    @Scheduled(cron = "${inventory.outbox.retention-cron:0 0 3 * * *}")
    public void purgeOldSentEvents() {
        Instant cutoff = Instant.now().minus(7, ChronoUnit.DAYS);
        TransactionTemplate txTemplate = new TransactionTemplate(txManager);
        try {
            int total = 0;
            while (true) {
                Integer deleted = txTemplate.execute(status ->
                    outboxRepository.deleteSentBatch(OutboxStatus.SENT.name(), cutoff, batchSize));
                int count = deleted == null ? 0 : deleted;
                total += count;
                if (count < batchSize) {
                    break;
                }
            }
            if (total > 0) {
                log.info("Purged {} SENT outbox events older than 7 days", total);
            }
        } catch (Exception ex) {
            log.error("Outbox retention purge failed - needs ops attention", ex);
        }
    }
}
