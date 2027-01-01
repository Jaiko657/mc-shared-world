package com.sharedworld.core;

import com.sharedworld.core.integration.IntegrationHarness;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assumptions.abort;

/**
 * Plays many random {@link TwoPlayerGame}s, different ones each time. A
 * failure names its seed and lists everything that happened. To repeat it:
 *
 * <pre>TWO_PLAYERS_SEED=123 ./gradlew :shared-world-core:test --tests '*TwoPlayersIT'</pre>
 *
 * {@code TWO_PLAYERS_MINUTES} plays for longer than the usual minute.
 */
class TwoPlayersIT {

    private static final int STEPS = 400;

    @TempDir Path tmp;

    @BeforeEach
    void skipWaits() {
        Retry.clock = SteeredNetwork.CLOCK;
    }

    @AfterEach
    void useRealTime() {
        Retry.clock = Retry.REAL_TIME;
    }

    @Test
    void nobody_loses_a_build_or_is_locked_out() throws Exception {
        String seed = System.getenv("TWO_PLAYERS_SEED");
        if (seed != null && !seed.isBlank()) {
            play(Long.parseLong(seed.strip()), true);
            return;
        }
        String minutes = System.getenv("TWO_PLAYERS_MINUTES");
        long millis = minutes == null || minutes.isBlank() ? 60_000
                : (long) (Double.parseDouble(minutes) * 60_000);
        long end = System.currentTimeMillis() + millis;
        long first = System.currentTimeMillis() * 1000;
        var next = new AtomicLong(first);
        var saves = new AtomicInteger();
        List<Integer> threads = IntStream.range(0, Runtime.getRuntime().availableProcessors()).boxed().toList();
        Parallel.forEach(threads, threads.size(), thread -> {
            while (System.currentTimeMillis() < end) {
                saves.addAndGet(play(next.getAndIncrement(), false));
            }
        });
        System.out.println((next.get() - first) + " games with " + saves + " saves");
    }

    private int play(long seed, boolean printLog) {
        try (var game = new TwoPlayerGame(seed, tmp.resolve("game-" + seed))) {
            try {
                game.run(STEPS);
            } catch (Throwable t) {
                throw new AssertionError("Seed " + seed + ": " + t.getMessage()
                        + "\nRepeat it with TWO_PLAYERS_SEED=" + seed + ". What happened:\n"
                        + String.join("\n", game.log()), t);
            }
            if (printLog) game.log().forEach(System.out::println);
            return game.saves;
        } catch (IntegrationHarness.SkipException noPython) {
            abort(noPython.getMessage());
            return 0;
        } catch (Exception e) {
            throw new AssertionError("Seed " + seed + " could not start or stop", e);
        }
    }
}
