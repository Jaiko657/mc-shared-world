package com.sharedworld.core;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Runs a transfer step over a list, several items at a time. */
final class Parallel {

    @FunctionalInterface
    interface Task<T> {
        void run(T item) throws IOException;
    }

    private Parallel() {}

    /**
     * Run {@code task} on every item, at most {@code limit} at once. With a
     * limit of 1 everything runs in order on the calling thread.
     *
     * <p>The first failure stops the rest and is rethrown. No task is still
     * running when this returns, so callers can safely delete the files the
     * tasks were reading.
     */
    static <T> void forEach(List<T> items, int limit, Task<T> task) throws IOException {
        int threads = Math.min(limit, items.size());
        if (threads <= 1) {
            for (T item : items) task.run(item);
            return;
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "sharedworld-transfer");
            t.setDaemon(true);
            return t;
        });
        try {
            var finished = new ExecutorCompletionService<Void>(pool);
            for (T item : items) {
                finished.submit(() -> {
                    task.run(item);
                    return null;
                });
            }
            for (int i = 0; i < items.size(); i++) finished.take().get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) throw io;
            if (cause instanceof RuntimeException re) throw re;
            if (cause instanceof Error err) throw err;
            throw new IOException(cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SyncException("interrupted", e);
        } finally {
            stop(pool);
        }
    }

    /** Interrupt whatever is still running and wait for it to end. */
    private static void stop(ExecutorService pool) {
        pool.shutdownNow();
        boolean interrupted = false;
        try {
            while (!pool.isTerminated()) {
                try {
                    pool.awaitTermination(1, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
