package com.sharedworld.core;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class ParallelTest {

    private static final List<Integer> ITEMS = IntStream.range(0, 50).boxed().toList();

    @Test
    void one_at_a_time_runs_in_order_on_the_calling_thread() throws IOException {
        List<Integer> seen = new ArrayList<>();
        Thread caller = Thread.currentThread();
        Parallel.forEach(ITEMS, 1, i -> {
            assertSame(caller, Thread.currentThread());
            seen.add(i);
        });
        assertEquals(ITEMS, seen);
    }

    @Test
    void runs_every_item_and_really_overlaps() throws IOException {
        var seen = ConcurrentHashMap.newKeySet();
        CountDownLatch four = new CountDownLatch(4);
        Parallel.forEach(ITEMS, 4, i -> {
            four.countDown();
            try {
                assertTrue(four.await(5, TimeUnit.SECONDS), "4 tasks should run at once");
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            seen.add(i);
        });
        assertEquals(ITEMS.size(), seen.size());
    }

    @Test
    void first_failure_is_rethrown_and_nothing_is_left_running() {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger started = new AtomicInteger();
        IOException thrown = assertThrows(IOException.class, () -> Parallel.forEach(ITEMS, 4, i -> {
            started.incrementAndGet();
            running.incrementAndGet();
            try {
                if (i == 3) throw new IOException("boom");
                Thread.sleep(200);
            } catch (InterruptedException e) {
                throw new IOException(e);
            } finally {
                running.decrementAndGet();
            }
        }));
        assertEquals("boom", thrown.getMessage());
        assertEquals(0, running.get());
        assertTrue(started.get() < ITEMS.size(), "remaining items should be skipped");
    }
}
