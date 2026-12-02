package com.shop.orderservice.service;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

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
            new ThreadPoolExecutor.CallerRunsPolicy());
    }
}
