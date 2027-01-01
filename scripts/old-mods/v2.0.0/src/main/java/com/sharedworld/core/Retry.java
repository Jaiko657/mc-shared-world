package com.sharedworld.core;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.FileSystemException;
import java.util.function.Consumer;

/** Repeats a request that failed for a reason that may pass, such as a
 *  dropped connection. Only for requests that are safe to send twice. */
final class Retry {

    @FunctionalInterface
    interface Call<T> {
        T run() throws IOException;
    }

    /** How long to keep trying after the first failure. */
    private static final long GIVE_UP_AFTER_MILLIS = 60_000;
    private static final long FIRST_WAIT_MILLIS = 1_000;
    private static final long LONGEST_WAIT_MILLIS = 10_000;

    /** Where the time comes from. Tests replace it to skip the waits. */
    interface Clock {
        long nanoTime();

        void sleep(long millis) throws InterruptedException;
    }

    static final Clock REAL_TIME = new Clock() {
        @Override
        public long nanoTime() {
            return System.nanoTime();
        }

        @Override
        public void sleep(long millis) throws InterruptedException {
            Thread.sleep(millis);
        }
    };

    static volatile Clock clock = REAL_TIME;

    private Retry() {}

    static <T> T run(Consumer<String> progress, Call<T> call) throws IOException {
        long failedAt = 0;
        long wait = FIRST_WAIT_MILLIS;
        while (true) {
            try {
                return call.run();
            } catch (SyncException e) {
                if (!isTemporary(e)) throw e;
                long now = clock.nanoTime();
                if (failedAt == 0) failedAt = now;
                if ((now - failedAt) / 1_000_000 + wait > GIVE_UP_AFTER_MILLIS) throw e;
                progress.accept("Connection problem, trying again…");
                try {
                    clock.sleep(wait);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
                wait = Math.min(wait * 2, LONGEST_WAIT_MILLIS);
            }
        }
    }

    /** True for no answer, a cut-off answer, or a server that is restarting
     *  or overloaded. */
    static boolean isTemporary(SyncException e) {
        return switch (e.statusCode()) {
            case 500, 502, 503, 504 -> true;
            case 0 -> e.getCause() instanceof IOException io
                    // Problems with the local files, not the network.
                    && !(io instanceof FileSystemException)
                    && !(io instanceof FileNotFoundException);
            default -> false;
        };
    }
}
