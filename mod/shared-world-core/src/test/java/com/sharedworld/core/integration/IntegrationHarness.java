package com.sharedworld.core.integration;

import com.sharedworld.core.SyncClient;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Spins up the real {@code sync_server.py} in a Python subprocess pointed
 * at a tmpdir DATA_DIR, then exposes a {@link SyncClient} aimed at it.
 *
 * <p>Used by integration tests that exercise the full upload / commit /
 * recovery state machine end-to-end. The server has no Java equivalent
 * we could embed; running the production code in a subprocess is closer
 * to what an actual deployment does than any mock we could build.
 *
 * <p><b>Skip condition.</b> If Python isn't on PATH (typical on
 * fresh CI runners that haven't been provisioned for these tests) the
 * harness throws {@link SkipException} from {@link #start}, which
 * {@link com.sharedworld.core.integration.AbstractIntegrationTest}
 * translates into a JUnit "assumption failed" — the test reports as
 * skipped, not failed.
 */
public final class IntegrationHarness implements AutoCloseable {

    /** Marker for "we couldn't run this test in the current environment". */
    public static final class SkipException extends RuntimeException {
        public SkipException(String message) { super(message); }
    }

    private final Path serverScript;
    private final Path dataDir;
    private Process process;
    private int port;
    private SyncClient client;

    public IntegrationHarness(Path dataDir) {
        this(dataDir, java.util.Collections.emptyMap());
    }

    /** Variant that injects extra env vars into the server subprocess.
     *  Used by tests that need non-default tunables — e.g. setting
     *  SHARED_WORLD_RETAIN_VERSIONS=1 to force retention to fire
     *  after a single commit. */
    public IntegrationHarness(Path dataDir, java.util.Map<String, String> extraEnv) {
        this.dataDir = dataDir;
        this.extraEnv = extraEnv == null ? java.util.Collections.emptyMap() : extraEnv;
        // Resolve sync_server.py relative to this file's repo layout:
        // shared-world-core/build/.. -> shared-world-core -> mod -> repo root.
        // The "user.dir" gradle sets while running tests is the module dir
        // (shared-world-core), so two parents up is the repo root.
        Path repoRoot = Paths.get(System.getProperty("user.dir")).resolve("..").resolve("..").normalize();
        this.serverScript = repoRoot.resolve("server").resolve("sync_server.py");
    }

    /** Variant that launches the server through a script in
     *  {@code src/test/python} instead of directly. */
    public IntegrationHarness(Path dataDir, java.util.Map<String, String> extraEnv, String launcher) {
        this.dataDir = dataDir;
        this.extraEnv = extraEnv;
        this.serverScript = Paths.get(System.getProperty("user.dir"))
                .resolve("src/test/python").resolve(launcher);
    }

    private final java.util.Map<String, String> extraEnv;

    public SyncClient client() { return client; }
    public Path dataDir()      { return dataDir; }
    public String baseUrl()    { return "http://127.0.0.1:" + port; }
    public int port()          { return port; }

    /** Run one of the server's commands, such as {@code backup}, on the same
     *  data. Returns what it printed. */
    public String runCommand(String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of(pickPython(), Paths.get(System.getProperty("user.dir"))
                .resolve("../../server/sync_server.py").normalize().toString()));
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command).redirectErrorStream(true);
        pb.environment().put("SHARED_WORLD_DATA", dataDir.toString());
        Process p = pb.start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) throw new IOException(String.join(" ", args) + " failed: " + output);
        return output;
    }

    /** End the server the way a power cut would. {@link #start} brings it
     *  back with the same data. */
    public void kill() throws InterruptedException {
        process.destroyForcibly().waitFor();
    }

    /** Launch the server. Picks a free port, waits for /api/health to
     *  respond before returning. */
    public void start() throws IOException, InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                startOnce();
                return;
            } catch (DiedException e) {
                // Another program can take the free port before the server does.
                if (attempt == 3) throw e;
            }
        }
    }

    private static final class DiedException extends IOException {
        DiedException() { super("sync_server.py died during startup"); }
    }

    private void startOnce() throws IOException, InterruptedException {
        if (!Files.exists(serverScript)) {
            throw new SkipException("sync_server.py not found at " + serverScript);
        }
        this.port = pickFreePort();

        String python = pickPython();
        if (python == null) {
            throw new SkipException("python 3 not found on PATH");
        }

        ProcessBuilder pb = new ProcessBuilder(
                python, serverScript.toString(),
                "--host", "127.0.0.1", "--port", String.valueOf(port))
                .redirectErrorStream(true);
        pb.environment().put("SHARED_WORLD_DATA", dataDir.toString());
        pb.environment().put("PYTHONUNBUFFERED", "1");
        for (var e : extraEnv.entrySet()) pb.environment().put(e.getKey(), e.getValue());
        // Bind cwd to the server dir so relative imports / paths in
        // sync_server.py behave the same as when launched normally.
        pb.directory(serverScript.getParent().toFile());

        this.process = pb.start();
        drainStreamAsync(process.getInputStream(), "[server] ");

        // Wait up to 20s for /api/health to respond. Hashing+migrate on
        // a fresh DB is fast (~100 ms); the bulk of this is interpreter
        // start. CI machines sometimes need a bit more.
        long deadline = System.currentTimeMillis() + 20_000;
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(500))
                .build();
        HttpRequest healthReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/health"))
                .timeout(Duration.ofSeconds(1))
                .GET()
                .build();
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive()) {
                throw new DiedException();
            }
            try {
                HttpResponse<String> r = http.send(healthReq, HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 200) {
                    this.client = new SyncClient(baseUrl(), "");
                    return;
                }
            } catch (IOException ignored) {
                // Connection refused while the server still binding — retry.
            }
            Thread.sleep(150);
        }
        process.destroyForcibly();
        throw new IOException("sync_server.py never answered /api/health on port " + port);
    }

    @Override
    public void close() {
        if (process != null && process.isAlive()) {
            process.destroy();
            try {
                if (!process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
        }
        // On Windows, TerminateProcess returns before the OS releases the
        // process's file handles. The sqlite file the test was using stays
        // locked briefly after Python is gone, which makes JUnit's @TempDir
        // cleanup throw "file in use". Proactively delete the data dir
        // ourselves with a short retry loop so the @TempDir scan finds an
        // already-empty tree.
        if (dataDir != null) {
            for (int retry = 0; retry < 15; retry++) {
                try {
                    deleteRecursive(dataDir);
                    break;
                } catch (IOException ignored) {
                    try { Thread.sleep(100); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
    }

    private static void deleteRecursive(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder())
                .forEach(p -> {
                    try { Files.delete(p); }
                    catch (IOException e) { throw new java.io.UncheckedIOException(e); }
                });
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
    }

    // ------- internals -------

    private static String pickPython() {
        // Honour an explicit override first — CI can point at a specific
        // interpreter (e.g. a venv) without needing to reorder PATH.
        String env = System.getenv("SHAREDWORLD_TEST_PYTHON");
        if (env != null && !env.isBlank() && Files.isExecutable(Paths.get(env))) {
            return env;
        }
        // The Pi/dev windows venv at server/.venv/Scripts/python.exe is the
        // canonical interpreter for this repo. Prefer it because it has
        // Flask installed; the system PATH python may not.
        Path repoRoot = Paths.get(System.getProperty("user.dir")).resolve("..").resolve("..").normalize();
        Path venvWin = repoRoot.resolve("server").resolve(".venv").resolve("Scripts").resolve("python.exe");
        Path venvNix = repoRoot.resolve("server").resolve(".venv").resolve("bin").resolve("python");
        if (Files.isExecutable(venvWin)) return venvWin.toString();
        if (Files.isExecutable(venvNix)) return venvNix.toString();
        // Fallback: system python (must have flask + waitress reachable).
        for (String candidate : List.of("python3", "python", "python.exe")) {
            try {
                Process p = new ProcessBuilder(candidate, "--version")
                        .redirectErrorStream(true).start();
                if (p.waitFor() == 0) return candidate;
            } catch (IOException | InterruptedException ignored) {}
        }
        return null;
    }

    private static int pickFreePort() throws IOException {
        try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private final AtomicBoolean drainerStop = new AtomicBoolean(false);

    private void drainStreamAsync(InputStream in, String prefix) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while (!drainerStop.get() && (line = r.readLine()) != null) {
                    // Stream server logs through to stderr so a test
                    // failure has the server's last words attached.
                    System.err.println(prefix + line);
                }
            } catch (IOException ignored) {}
        }, "sharedworld-integration-server-log");
        t.setDaemon(true);
        t.start();
    }

    /** Build a small fake "world" directory tree at {@code root} with
     *  {@code numFiles} content files of pseudo-random bytes. Returns the
     *  list of relative paths inserted. Used so tests can drive
     *  WorldSync.uploadFromDir without needing a real Minecraft save. */
    public static List<String> populateFakeWorld(Path root, int numFiles, long seed) throws IOException {
        Files.createDirectories(root);
        Files.createDirectories(root.resolve("region"));
        java.util.Random rng = new java.util.Random(seed);
        List<String> paths = new ArrayList<>();
        // level.dat-ish small file
        byte[] levelDat = new byte[64];
        rng.nextBytes(levelDat);
        Files.write(root.resolve("level.dat"), levelDat);
        paths.add("level.dat");
        // a handful of region files of varying size
        for (int i = 0; i < numFiles; i++) {
            int size = 256 + rng.nextInt(2048);
            byte[] b = new byte[size];
            rng.nextBytes(b);
            String name = "region/r." + i + ".0.mca";
            Files.write(root.resolve(name), b);
            paths.add(name);
        }
        return paths;
    }
}
