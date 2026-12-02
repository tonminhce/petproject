package com.shop.orderservice.service;

import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

public final class BoundedFanout {

    static final int QUEUE_CAPACITY = 256;

    private BoundedFanout() {
    }

    public static ExecutorService create(String threadName) {
        int threads = Math.max(2, Runtime.getRuntime().availableProcessors() * 2);
        return new ThreadPoolExecutor(threads, threads, 60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(QUEUE_CAPACITY),
            r -> {
                Thread t = new Thread(r, threadName);
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.AbortPolicy());
    }

    public static Batch batch(ExecutorService pool, String name, Duration deadline) {
        return new Batch(pool, name, deadline);
    }

    public static final class Batch {

        private final ExecutorService pool;
        private final String name;
        private final Duration deadline;
        private final AtomicBoolean abandoned = new AtomicBoolean();
        private final List<CompletableFuture<?>> submitted = new ArrayList<>();

        private Batch(ExecutorService pool, String name, Duration deadline) {
            this.pool = pool;
            this.name = name;
            this.deadline = deadline;
        }

        public <T> CompletableFuture<T> supply(Supplier<T> task) {
            try {
                CompletableFuture<T> future = CompletableFuture.supplyAsync(() -> {
                    if (abandoned.get()) {
                        throw new CancellationException("fan-out batch abandoned");
                    }
                    return task.get();
                }, pool);
                submitted.add(future);
                return future;
            } catch (RejectedExecutionException ex) {
                abandon();
                throw saturated();
            }
        }

        public CompletableFuture<Void> run(Runnable task) {
            try {
                CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
                    if (!abandoned.get()) {
                        task.run();
                    }
                }, pool);
                submitted.add(future);
                return future;
            } catch (RejectedExecutionException ex) {
                abandon();
                throw saturated();
            }
        }

        public void await() {
            try {
                CompletableFuture.allOf(submitted.toArray(CompletableFuture[]::new))
                    .get(deadline.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException ex) {
                abandon();
                throw BusinessException.of(ErrorCode.SERVICE_UNAVAILABLE, name);
            } catch (ExecutionException ex) {
                return;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                abandon();
                throw BusinessException.of(ErrorCode.SERVICE_UNAVAILABLE, name);
            }
        }

        public void abandon() {
            abandoned.set(true);
            for (CompletableFuture<?> future : submitted) {
                future.handle((value, error) -> null).join();
            }
        }

        private BusinessException saturated() {
            return BusinessException.of(ErrorCode.SERVICE_UNAVAILABLE, name);
        }
    }
}
