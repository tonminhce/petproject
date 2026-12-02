package com.shop.orderservice.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderReconciliationJobTest {

    @Mock OrderReconciliationScheduler scheduler;
    @Mock OrderJobLease jobLease;

    @Test
    void skipsCycleWhenAnotherReplicaHoldsTheLease() {
        when(jobLease.tryAcquire(eq(OrderReconciliationJob.LEASE_NAME), any())).thenReturn(false);
        OrderReconciliationJob job = new OrderReconciliationJob(scheduler, jobLease);

        job.run();

        verify(scheduler, never()).reconcileStuckOrders();
        verify(jobLease, never()).release(any());
    }

    @Test
    void runsReconciliationUnderLeaseAndReleasesIt() {
        when(jobLease.tryAcquire(eq(OrderReconciliationJob.LEASE_NAME), any())).thenReturn(true);
        OrderReconciliationJob job = new OrderReconciliationJob(scheduler, jobLease);

        job.run();

        verify(scheduler).reconcileStuckOrders();
        verify(jobLease).release(OrderReconciliationJob.LEASE_NAME);
    }

    @Test
    void releasesLeaseEvenWhenReconciliationFails() {
        when(jobLease.tryAcquire(eq(OrderReconciliationJob.LEASE_NAME), any())).thenReturn(true);
        doThrow(new IllegalStateException("boom")).when(scheduler).reconcileStuckOrders();
        OrderReconciliationJob job = new OrderReconciliationJob(scheduler, jobLease);

        assertThatThrownBy(job::run).isInstanceOf(IllegalStateException.class);

        verify(jobLease).release(OrderReconciliationJob.LEASE_NAME);
    }
}
