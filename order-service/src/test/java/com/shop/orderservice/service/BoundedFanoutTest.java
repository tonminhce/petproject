package com.shop.orderservice.service;

import com.shop.common.core.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BoundedFanoutTest {

    @Test
    void saturatedPoolRejectsOverflowWithRetryable503InsteadOfRunningOnCaller() throws Exception {
        ExecutorService pool = BoundedFanout.create("bounded-fanout-test");
        CountDownLatch release = new CountDownLatch(1);
        try {
            int threads = Math.max(2, Runtime.getRuntime().availableProcessors() * 2);
            for (int i = 0; i < threads; i++) {
                pool.execute(() -> await(release));
            }
            for (int i = 0; i < BoundedFanout.QUEUE_CAPACITY; i++) {
                pool.execute(() -> await(release));
            }
            AtomicReference<Thread> ran = new AtomicReference<>();
            BoundedFanout.Batch batch = BoundedFanout.batch(pool, "bounded-fanout-test", Duration.ofSeconds(5));

            assertThatThrownBy(() -> batch.run(() -> ran.set(Thread.currentThread())))
                .isInstanceOfSatisfying(BusinessException.class,
                    ex -> assertThat(ex.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
            assertThat(ran.get()).isNull();
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void awaitFailsWithRetryable503WhenTheOverallDeadlineElapses() {
        ExecutorService pool = BoundedFanout.create("bounded-fanout-deadline");
        try {
            BoundedFanout.Batch batch = BoundedFanout.batch(pool, "bounded-fanout-deadline", Duration.ofMillis(50));
            batch.supply(() -> {
                sleep(Duration.ofMillis(400));
                return 1;
            });
            long started = System.nanoTime();

            assertThatThrownBy(batch::await)
                .isInstanceOfSatisfying(BusinessException.class,
                    ex -> assertThat(ex.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void awaitReturnsOnceEveryTaskHasRun() {
        ExecutorService pool = BoundedFanout.create("bounded-fanout-ok");
        try {
            AtomicInteger runs = new AtomicInteger();
            BoundedFanout.Batch batch = BoundedFanout.batch(pool, "bounded-fanout-ok", Duration.ofSeconds(5));
            for (int i = 0; i < 4; i++) {
                batch.run(runs::incrementAndGet);
            }

            batch.await();

            assertThat(runs.get()).isEqualTo(4);
        } finally {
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

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
