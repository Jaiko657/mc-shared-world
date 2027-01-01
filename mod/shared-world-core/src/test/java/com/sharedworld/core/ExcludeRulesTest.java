package com.sharedworld.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExcludeRulesTest {

    @Test
    void includesCoreWorldContent() {
        assertFalse(ExcludeRules.isExcluded("level.dat"));
        assertFalse(ExcludeRules.isExcluded("level.dat_old"));
        assertFalse(ExcludeRules.isExcluded("region/r.0.0.mca"));
        assertFalse(ExcludeRules.isExcluded("DIM-1/region/r.0.0.mca"));
        assertFalse(ExcludeRules.isExcluded("playerdata/abc.dat"));
        assertFalse(ExcludeRules.isExcluded("datapacks/my_pack/pack.mcmeta"));
        assertFalse(ExcludeRules.isExcluded("advancements/uuid.json"));
        assertFalse(ExcludeRules.isExcluded("stats/uuid.json"));
    }

    @Test
    void excludesSessionLockAndMarkers() {
        assertTrue(ExcludeRules.isExcluded("session.lock"));
        assertTrue(ExcludeRules.isExcluded("sharedworld.json"));
    }

    @Test
    void excludesCrashReportsAndLogs() {
        assertTrue(ExcludeRules.isExcluded("crash-reports/crash.txt"));
        assertTrue(ExcludeRules.isExcluded("logs/latest.log"));
    }

    @Test
    void excludesDistantHorizonsCacheInEveryDimension() {
        for (String dir : new String[] {"data/", "DIM-1/data/", "dimensions/a/b/data/"}) {
            for (String end : new String[] {"", "-wal", "-shm", "-journal"}) {
                assertTrue(ExcludeRules.isExcluded(dir + "DistantHorizons.sqlite" + end));
            }
        }
        assertFalse(ExcludeRules.isExcluded("data/other.sqlite"));
    }

    @Test
    void excludesStagingDir() {
        assertTrue(ExcludeRules.isExcluded(".sharedworld-temp/in-flight.bin"));
    }

    @Test
    void normalizesBackslashesForWindowsPaths() {
        assertTrue(ExcludeRules.isExcluded("crash-reports\\crash.txt"));
        assertTrue(ExcludeRules.isExcluded("logs\\latest.log"));
        assertFalse(ExcludeRules.isExcluded("region\\r.0.0.mca"));
    }

    @Test
    void doesNotMisfireOnSimilarNames() {
        // "logs" is excluded as a directory prefix; a file *named* logsomething.dat
        // at the root is not.
        assertFalse(ExcludeRules.isExcluded("logbook.dat"));
        // session.lock as a filename, not a path component, is the case we care about
        assertFalse(ExcludeRules.isExcluded("subdir/sessionlockfile"));
    }
}
