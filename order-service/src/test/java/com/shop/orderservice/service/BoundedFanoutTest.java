package com.shop.orderservice.service;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class BoundedFanoutTest {

    @Test
    void saturatedPoolRunsOverflowTaskOnCallerThread() throws Exception {
        ExecutorService pool = BoundedFanout.create("bounded-fanout-test");
        CountDownLatch release = new CountDownLatch(1);
        try {
            AtomicReference<Thread> ran = new AtomicReference<>();
            int threads = Math.max(2, Runtime.getRuntime().availableProcessors() * 2);
            for (int i = 0; i < threads; i++) {
                pool.execute(() -> await(release));
            }
            for (int i = 0; i < BoundedFanout.QUEUE_CAPACITY; i++) {
                pool.execute(() -> await(release));
            }
            pool.execute(() -> ran.set(Thread.currentThread()));

            assertThat(ran.get()).isSameAs(Thread.currentThread());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
