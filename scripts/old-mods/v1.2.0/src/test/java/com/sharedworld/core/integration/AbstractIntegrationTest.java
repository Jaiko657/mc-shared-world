package com.sharedworld.core.integration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assumptions.abort;

/**
 * Boots a fresh {@link IntegrationHarness} for each test. Subclasses get a
 * clean Python subprocess + empty {@code DATA_DIR} + ready
 * {@link com.sharedworld.core.SyncClient}.
 *
 * <p>When the environment can't run the harness (no Python on PATH, no
 * sync_server.py reachable) the {@link IntegrationHarness.SkipException}
 * is caught here and converted into a JUnit "test aborted" — that surfaces
 * as a skip rather than a failure, so plain unit-test runs on machines
 * without Python still pass cleanly.
 */
public abstract class AbstractIntegrationTest {

    @TempDir Path tmpRoot;

    protected IntegrationHarness harness;

    @BeforeEach
    void launchServer() throws Exception {
        Path dataDir = tmpRoot.resolve("server-data");
        java.nio.file.Files.createDirectories(dataDir);
        harness = new IntegrationHarness(dataDir, extraServerEnv());
        try {
            harness.start();
        } catch (IntegrationHarness.SkipException skip) {
            abort("integration harness unavailable: " + skip.getMessage());
        }
    }

    /** Hook for tests that need non-default server tunables — override
     *  to return a map of extra env vars (e.g.
     *  {@code SHARED_WORLD_RETAIN_VERSIONS=1}). */
    protected java.util.Map<String, String> extraServerEnv() {
        return java.util.Collections.emptyMap();
    }

    @AfterEach
    void stopServer() {
        if (harness != null) harness.close();
    }

    /** Convenience: a fresh tmpdir scoped to the current test. */
    protected Path tmp(String name) throws Exception {
        Path p = tmpRoot.resolve(name);
        java.nio.file.Files.createDirectories(p);
        return p;
    }
}
