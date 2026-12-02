package com.shop.orderservice.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
@RequiredArgsConstructor
@Slf4j
public class OrderReconciliationJob {

    static final String LEASE_NAME = "order-reconciliation";
    static final Duration LEASE_TTL = Duration.ofMinutes(10);

    private final OrderReconciliationScheduler scheduler;
    private final OrderJobLease jobLease;

    @Scheduled(fixedDelayString = "${order.reconciliation.interval-ms:300000}")
    public void run() {
        if (!jobLease.tryAcquire(LEASE_NAME, LEASE_TTL)) {
            log.debug("Reconciliation lease is held by another replica — skipping this cycle");
            return;
        }
        try {
            scheduler.reconcileStuckOrders();
        } finally {
            jobLease.release(LEASE_NAME);
        }
    }
}
