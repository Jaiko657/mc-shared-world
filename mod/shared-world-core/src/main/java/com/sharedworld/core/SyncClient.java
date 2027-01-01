package com.sharedworld.core;

import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import com.sharedworld.core.protocol.Protocol;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thin HTTP client for the Shared World sync API. Methods throw
 * {@link SyncException} on protocol/transport failure.
 *
 * <p>Authentication: every request carries {@code Authorization: Bearer <token>}
 * if a non-blank bearer is configured (spec §3.5). Lease-scoped requests
 * additionally carry {@code X-Lease-Token}.
 */
public final class SyncClient {

    private static final Gson GSON = new Gson();
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    /** Give up when no data has moved for this long. */
    private static final Duration STALL_TIMEOUT = Duration.ofSeconds(60);
    /** How long the server may work on a request before it answers. Storing a
     *  batch on a Pi that is busy with other players can take minutes. */
    private static final Duration ANSWER_TIMEOUT = Duration.ofMinutes(5);
    /** A check-in that hangs must fail while there is still time to retry it. */
    private static final Duration RENEW_TIMEOUT = Duration.ofSeconds(10);

    /** When a lease was last asked for. Never the same twice, as the server
     *  goes by it to tell which of two requests is the later one. */
    private static final AtomicLong LAST_REQUEST = new AtomicLong();

    private final HttpClient http;
    private final String baseUrl;
    private final String bearer; // may be empty for dev mode
    /** Uploads or downloads to run at once; 0 = ask the server. */
    private volatile int parallelRequests = 0;
    private final Duration stallTimeout;
    private volatile Manifest lastManifest;

    public SyncClient(String baseUrl, String bearer) {
        this(baseUrl, bearer, STALL_TIMEOUT);
    }

    SyncClient(String baseUrl, String bearer, Duration stallTimeout) {
        this.stallTimeout = stallTimeout;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.bearer = bearer == null ? "" : bearer;
        this.http = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NORMAL)
                // Prefer HTTP/2 when the server supports it (Caddy does
                // over TLS). The JDK negotiates HTTP/2 via ALPN; on a
                // plain-HTTP dev server it transparently falls back to
                // HTTP/1.1, so this is safe everywhere. Win: many
                // small object PUTs during a share/checkpoint share a
                // single TLS connection and are multiplexed rather
                // than re-handshaking per request.
                .version(HttpClient.Version.HTTP_2)
                .build();
    }

    // ----- transfer tuning -----

    /** Most requests {@link WorldSync} will run at once, whatever is asked for. */
    public static final int MAX_PARALLEL_REQUESTS = 16;

    /** Override how many uploads or downloads run at once. 0 (the default)
     *  uses what the server recommends for its hardware. */
    public void setParallelRequests(int requests) {
        this.parallelRequests = requests;
    }

    /** How many uploads or downloads to run at once. A server that doesn't
     *  say (an older one) gets one, which is what it was built for. */
    int parallelRequests() {
        int n = parallelRequests;
        if (n <= 0) {
            try {
                Integer recommended = health().parallel_transfers();
                n = recommended == null ? 1 : recommended;
            } catch (SyncException e) {
                n = 1; // only a speed hint; the transfer reports real problems
            }
        }
        return Math.max(1, Math.min(n, MAX_PARALLEL_REQUESTS));
    }

    // ----- health -----

    /** Unauthenticated probe. Throws {@link SyncException} on any non-2xx
     *  or transport failure — caller can render a setup hint based on
     *  the exception's status code (0 = unreachable). */
    public Protocol.HealthResponse health() {
        return getJson("/api/health", Protocol.HealthResponse.class);
    }

    // ----- world create / status -----

    public Protocol.CreateWorldResponse createWorld(String displayName) {
        return postJson("/api/worlds",
                new Protocol.CreateWorldRequest(displayName),
                null,
                Protocol.CreateWorldResponse.class);
    }

    public Protocol.WorldStatus getWorldStatus(String worldId) {
        return getJson("/api/worlds/" + worldId + "/status", Protocol.WorldStatus.class);
    }

    public Protocol.WorldsListResponse listWorlds() {
        return getJson("/api/worlds", Protocol.WorldsListResponse.class);
    }

    // ----- lease -----

    /**
     * Acquire a lease with a default 45s/180s heartbeat/lease contract.
     * Kept for callers that don't need to surface the agreed cadence
     * (e.g. the {@code /sharedworld claim} command).
     */
    public Lease acquireLease(String worldId, String account, String displayName, long baseVersion) {
        return acquireLeaseWithContract(worldId, account, displayName, baseVersion, 45, 180).lease();
    }

    /**
     * Acquire a lease while explicitly declaring the heartbeat/lease
     * contract. Server clamps to a sane band and returns the agreed
     * values in {@link LeaseGrant} — {@code LeaseManager} must schedule
     * its renew cadence from those, not from the requested values.
     *
     * @throws RecoveryPendingException on HTTP 423 — another account has
     *         unsaved changes for this world and recovery is pending.
     */
    public LeaseGrant acquireLeaseWithContract(
            String worldId, String account, String displayName, long baseVersion,
            int heartbeatSeconds, int leaseSeconds) {
        return acquireLeaseWithContract(worldId, account, displayName, baseVersion,
                heartbeatSeconds, leaseSeconds, null, null);
    }

    /** The same, for a world that is or will be played in {@code game}, and
     *  that needs {@code worldApi} from now on (null to leave that alone). */
    public LeaseGrant acquireLeaseWithContract(
            String worldId, String account, String displayName, long baseVersion,
            int heartbeatSeconds, int leaseSeconds, Protocol.Game game, Integer worldApi) {
        return acquireLease(worldId, account, displayName, baseVersion,
                heartbeatSeconds, leaseSeconds, null, game, false, worldApi);
    }

    /** See {@link WorldClaim}, which keeps the promise in {@code confirms}. */
    LeaseGrant acquireLease(
            String worldId, String account, String displayName, long baseVersion,
            int heartbeatSeconds, int leaseSeconds, Boolean confirms,
            Protocol.Game game, boolean resumes, Integer worldApi) {
        var resp = postJson(
                "/api/worlds/" + worldId + "/lease/acquire",
                new Protocol.LeaseAcquireRequest(account, displayName, baseVersion,
                        heartbeatSeconds, leaseSeconds, confirms,
                        LAST_REQUEST.updateAndGet(last -> Math.max(last + 1, System.currentTimeMillis())),
                        game, resumes, worldApi),
                null,
                Protocol.LeaseAcquireResponse.class);
        Lease lease = new Lease(resp.world_id(), resp.lease_token(), resp.lease_expires_at());
        int agreedHb = resp.heartbeat_interval_seconds() == null
                ? heartbeatSeconds : resp.heartbeat_interval_seconds();
        int agreedLs = resp.lease_seconds() == null
                ? leaseSeconds : resp.lease_seconds();
        boolean recovery = Boolean.TRUE.equals(resp.recovery());
        return new LeaseGrant(lease, agreedHb, agreedLs, recovery, resp.base_manifest_hash());
    }

    public long renewLease(String worldId, String leaseToken) {
        var resp = postJson(
                "/api/worlds/" + worldId + "/lease/renew",
                new Protocol.LeaseRenewRequest(leaseToken, "playing"),
                leaseToken,
                Protocol.LeaseRenewResponse.class,
                RENEW_TIMEOUT);
        return resp.lease_expires_at();
    }

    public void releaseLease(String worldId, String leaseToken) {
        postJson(
                "/api/worlds/" + worldId + "/lease/release",
                new Protocol.LeaseReleaseRequest(leaseToken, null),
                leaseToken,
                Protocol.LeaseReleaseResponse.class);
    }

    /** Give up on a first share: release the lease and delete the world, as
     *  long as it has no saved version. A server older than 1.2.1 only
     *  releases the lease. */
    public void cancelShare(String worldId, String leaseToken) {
        postJson(
                "/api/worlds/" + worldId + "/lease/release",
                new Protocol.LeaseReleaseRequest(leaseToken, true),
                leaseToken,
                Protocol.LeaseReleaseResponse.class);
    }

    /**
     * Discard a DIRTY recovery owned by {@code account}, returning the
     * world to AVAILABLE so any account can resume play. The caller is
     * expected to have already saved/copied the local cache elsewhere
     * if the user picked "Save private copy."
     */
    public void recoveryDiscard(String worldId, String account) {
        postJson(
                "/api/worlds/" + worldId + "/recovery/discard",
                new Protocol.RecoveryDiscardRequest(account),
                null,
                Protocol.RecoveryDiscardResponse.class);
    }

    // ----- content-addressed objects + manifests -----

    /** Server caps {@code /api/objects/missing} at 100k hashes per request
     *  (413 otherwise). Chunk well below that so a single oversized world
     *  still works, with headroom against future cap tightening. */
    static final int MISSING_CHUNK_SIZE = 50_000;

    /** Ask the server which of these hashes it still needs. Empty input
     *  returns empty; oversized inputs are transparently split into
     *  {@link #MISSING_CHUNK_SIZE}-hash POSTs and the results concatenated. */
    public java.util.List<String> objectsMissing(java.util.List<String> hashes) {
        if (hashes.isEmpty()) return java.util.List.of();
        if (hashes.size() <= MISSING_CHUNK_SIZE) {
            var resp = postJson("/api/objects/missing",
                    new Protocol.MissingObjectsRequest(hashes),
                    null,
                    Protocol.MissingObjectsResponse.class);
            return resp.missing() == null ? java.util.List.of() : resp.missing();
        }
        java.util.ArrayList<String> all = new java.util.ArrayList<>();
        for (int i = 0; i < hashes.size(); i += MISSING_CHUNK_SIZE) {
            java.util.List<String> slice = hashes.subList(
                    i, Math.min(i + MISSING_CHUNK_SIZE, hashes.size()));
            var resp = postJson("/api/objects/missing",
                    new Protocol.MissingObjectsRequest(slice),
                    null,
                    Protocol.MissingObjectsResponse.class);
            if (resp.missing() != null) all.addAll(resp.missing());
        }
        return all;
    }

    /** Stream a file's bytes as a single object. Server hashes-on-receive
     *  and rejects with 409 if the bytes don't match the URL hash. */
    public void putObject(String hashHex, Path file) {
        HttpRequest.BodyPublisher body;
        try {
            body = HttpRequest.BodyPublishers.ofFile(file);
        } catch (java.io.FileNotFoundException e) {
            throw new SyncException("object file missing: " + file, e);
        }
        HttpRequest req = baseRequest(
                URI.create(baseUrl + "/api/objects/" + hashHex), null)
                .header("Content-Type", "application/octet-stream")
                .PUT(body)
                .build();
        send(req, Void.class);
    }

    /**
     * Bundle multiple object uploads into a single HTTP request. Saves
     * N HTTP-level round trips when first-sharing a world (small objects
     * are otherwise overhead-bound on Pi hardware). Server processes
     * frames sequentially with the same hash-on-receive validation as
     * the per-object endpoint.
     *
     * <p>Wire format (raw binary):
     * <pre>
     * repeated frames {
     *   32 bytes  raw sha256
     *   8 bytes   uint64 big-endian payload length
     *   N bytes   payload
     * }
     * </pre>
     */
    public void putObjectsBatch(java.util.List<java.util.Map.Entry<String, byte[]>> objects) {
        if (objects.isEmpty()) return;
        java.util.List<byte[]> parts = new java.util.ArrayList<>(objects.size() * 2);
        for (var e : objects) {
            byte[] payload = e.getValue();
            parts.add(java.nio.ByteBuffer.allocate(40)
                    .put(java.util.HexFormat.of().parseHex(e.getKey()))
                    .putLong(payload.length)
                    .array());
            // An empty part would end the request body early.
            if (payload.length > 0) parts.add(payload);
        }
        HttpRequest.BodyPublisher body = HttpRequest.BodyPublishers.ofByteArrays(parts);

        HttpRequest req = baseRequest(URI.create(baseUrl + "/api/objects/_batch"), null)
                .header("Content-Type", "application/octet-stream")
                .POST(body)
                .build();
        // Response body shape is {"results":[…]}; we don't currently use
        // it, but draining is required so the connection is healthy.
        send(req, Object.class);
    }

    /** Batch object download (server v1.1.3+).
     *
     *  <p>Mirrors {@link #putObjectsBatch} — one HTTP round-trip pulls
     *  many objects, amortising the ~38 ms per-request Flask/auth/
     *  middleware overhead on the Pi across the whole batch. Wire
     *  format is the same binary frame stream as the upload side
     *  ({@code 32B sha256 | 8B BE length | N bytes payload}); a
     *  zero-length frame signals "server doesn't have this hash" —
     *  the caller can fall back to {@link #getObject} or treat it
     *  as a 404 for that one entry.
     *
     *  <p>Throws {@link SyncException} with {@code statusCode == 404}
     *  if the server is older than v1.1.3 and doesn't expose this
     *  endpoint at all. Callers downgrade to per-object
     *  {@link #getObject} loops in that case.
     *
     *  <p>Caller is responsible for splitting large fetches into
     *  reasonably-sized batches (~4 MiB or 500 hashes per call is the
     *  matching convention used for uploads). Server caps at 1000
     *  hashes per request.
     */
    public java.util.Map<String, byte[]> fetchObjects(java.util.List<String> hashes) {
        if (hashes.isEmpty()) return java.util.Map.of();
        StringBuilder json = new StringBuilder(32 + hashes.size() * 67);
        json.append("{\"hashes\":[");
        for (int i = 0; i < hashes.size(); i++) {
            if (i > 0) json.append(',');
            json.append('"').append(hashes.get(i)).append('"');
        }
        json.append("]}");
        HttpRequest req = baseRequest(URI.create(baseUrl + "/api/objects/_fetch"), null)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.toString()))
                .build();
        HttpResponse<byte[]> resp;
        try {
            resp = exchange(req, BodyHandlers.ofByteArray(), ANSWER_TIMEOUT);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new SyncException("fetch-objects IO failure", e);
        }
        int status = resp.statusCode();
        if (status == 404) {
            // Surface as a 404 so caller (WorldSync) can downgrade to
            // per-object GETs for backwards compatibility with v1.1.2-
            // server installs.
            throw new SyncException("fetch endpoint not supported (server <1.1.3?)", 404);
        }
        if (status / 100 != 2) {
            throw new SyncException("fetch-objects failed: HTTP " + status, status);
        }

        java.util.Map<String, byte[]> out = new java.util.HashMap<>(hashes.size());
        try (java.io.InputStream in = new java.io.ByteArrayInputStream(resp.body())) {
            byte[] header = new byte[40];
            while (true) {
                int read = in.readNBytes(header, 0, 40);
                if (read == 0) break;
                if (read < 40) throw new IOException("truncated fetch frame header");
                StringBuilder hex = new StringBuilder(64);
                for (int i = 0; i < 32; i++) {
                    int b = header[i] & 0xFF;
                    hex.append(Character.forDigit(b >>> 4, 16));
                    hex.append(Character.forDigit(b & 0x0F, 16));
                }
                long length = 0;
                for (int i = 0; i < 8; i++) {
                    length = (length << 8) | (header[32 + i] & 0xFF);
                }
                if (length < 0 || length > 64L * 1024 * 1024) {
                    throw new IOException("invalid fetch frame length: " + length);
                }
                String hashHex = hex.toString();
                if (length == 0) {
                    out.put(hashHex, null);
                    continue;
                }
                byte[] payload = in.readNBytes((int) length);
                if (payload.length != length) throw new IOException("truncated fetch frame body");
                out.put(hashHex, payload);
            }
        } catch (IOException e) {
            throw new SyncException("fetch-objects parse failure", e);
        }
        return out;
    }

    /** Download an object by hash to {@code dest}, replacing any existing
     *  file. Streams response body straight to a sibling tmp file then
     *  atomically renames into place, so a failed/interrupted download
     *  never leaves a half-written file at {@code dest}. */
    public void getObject(String hashHex, Path dest) {
        HttpRequest req = baseRequest(
                URI.create(baseUrl + "/api/objects/" + hashHex), null)
                .GET()
                .build();
        Path tmp = dest.resolveSibling(dest.getFileName().toString()
                + ".sw-tmp." + Long.toHexString(System.nanoTime()));
        try {
            HttpResponse<Path> resp = exchange(req, BodyHandlers.ofFile(
                    tmp,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.WRITE,
                    java.nio.file.StandardOpenOption.TRUNCATE_EXISTING), ANSWER_TIMEOUT);
            if (resp.statusCode() / 100 != 2) {
                try { java.nio.file.Files.deleteIfExists(tmp); } catch (IOException ignored) {}
                throw new SyncException("get-object " + hashHex + " failed: HTTP "
                        + resp.statusCode(), resp.statusCode());
            }
            java.nio.file.Files.move(tmp, dest,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | InterruptedException e) {
            try { java.nio.file.Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new SyncException("get-object IO failure for " + hashHex, e);
        }
    }

    /** POST the canonical-JSON manifest body. Server verifies hash, sort,
     *  and that every referenced object is already stored.
     *
     *  <p>Bodies above {@value #MANIFEST_GZIP_THRESHOLD} bytes are gzipped
     *  with {@code Content-Encoding: gzip} so chunk-aware manifests (which
     *  can balloon to a few MiB of JSON) don't waste Pi receive time. The
     *  threshold avoids spending CPU on tiny manifests where the saving
     *  would be lost to gzip header overhead. */
    public Protocol.ManifestUploadResponse postManifest(byte[] canonicalJsonBytes) {
        return postGzipped("/api/manifests", canonicalJsonBytes);
    }

    /** Store a manifest by sending only how it differs from one the server
     *  has: {@link Manifest#changesSince}. Any refusal, such as from a server
     *  too old to know this request, means the whole manifest is needed. */
    Protocol.ManifestUploadResponse postManifestChanges(byte[] json) {
        return postGzipped("/api/manifests/_changes", json);
    }

    /** The last manifest this server is known to have stored in full, so that
     *  the next upload can send only what is different. Null if there is none. */
    Manifest lastManifest() {
        return lastManifest;
    }

    void setLastManifest(Manifest manifest) {
        lastManifest = manifest;
    }

    private Protocol.ManifestUploadResponse postGzipped(String path, byte[] json) {
        byte[] body = json;
        String encoding = null;
        if (body.length > MANIFEST_GZIP_THRESHOLD) {
            try {
                java.io.ByteArrayOutputStream baos =
                        new java.io.ByteArrayOutputStream(body.length / 2);
                try (java.util.zip.GZIPOutputStream gz =
                             new java.util.zip.GZIPOutputStream(baos)) {
                    gz.write(body);
                }
                byte[] gzipped = baos.toByteArray();
                if (gzipped.length < body.length) {
                    body = gzipped;
                    encoding = "gzip";
                }
            } catch (IOException e) {
                // gzip is best-effort; fall back to plain
            }
        }
        HttpRequest.Builder b = baseRequest(URI.create(baseUrl + path), null)
                .header("Content-Type", "application/json");
        if (encoding != null) b = b.header("Content-Encoding", encoding);
        HttpRequest req = b.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        return send(req, Protocol.ManifestUploadResponse.class);
    }

    /** Above this body size the manifest POST gets gzipped on the wire. */
    private static final int MANIFEST_GZIP_THRESHOLD = 4 * 1024;

    /** Fetch the canonical-JSON manifest for the given hash. Caller is
     *  responsible for parsing via {@link Manifest#fromCanonicalJson}. */
    public byte[] getManifestBytes(String hashHex) {
        HttpRequest req = baseRequest(URI.create(baseUrl + "/api/manifests/" + hashHex), null)
                .GET()
                .build();
        try {
            HttpResponse<byte[]> resp = exchange(req, BodyHandlers.ofByteArray(), ANSWER_TIMEOUT);
            if (resp.statusCode() / 100 != 2) {
                throw new SyncException("get-manifest " + hashHex + " failed: HTTP "
                        + resp.statusCode(), resp.statusCode());
            }
            return resp.body();
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new SyncException("get-manifest IO failure for " + hashHex, e);
        }
    }

    /** Whether the server still has the version of a world with this hash. */
    public boolean hasManifest(String hashHex) {
        HttpRequest req = baseRequest(URI.create(baseUrl + "/api/manifests/" + hashHex), null)
                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                .build();
        try {
            int status = exchange(req, BodyHandlers.discarding(), ANSWER_TIMEOUT).statusCode();
            if (status == 404) return false;
            if (status / 100 == 2) return true;
            throw new SyncException("has-manifest " + hashHex + " failed: HTTP " + status, status);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new SyncException("has-manifest IO failure for " + hashHex, e);
        }
    }

    /** Finalise a commit. Server atomically bumps the version and clears
     *  the lease in the same transaction. Returns the new version. */
    public Protocol.CommitResponse commit(String worldId, String leaseToken,
                                          long baseVersion, String manifestHash) {
        return commit(worldId, leaseToken, baseVersion, manifestHash, null);
    }

    /** Commit variant that reports the committing client's mod set. */
    public Protocol.CommitResponse commit(String worldId, String leaseToken,
                                          long baseVersion, String manifestHash,
                                          java.util.List<String> modSet) {
        return postJson(
                "/api/worlds/" + worldId + "/commit",
                new Protocol.CommitRequest(leaseToken, baseVersion, manifestHash, modSet),
                leaseToken,
                Protocol.CommitResponse.class);
    }

    /** Mid-play checkpoint: stores an autosave pointer on the server
     *  and extends the lease. Does not bump the published version, so
     *  the next checkpoint or commit still uses the last committed
     *  version as its base. */
    public Protocol.CheckpointResponse checkpoint(String worldId, String leaseToken,
                                                  long baseVersion, String manifestHash) {
        return checkpoint(worldId, leaseToken, baseVersion, manifestHash, null);
    }

    /** Checkpoint variant that reports the playing client's mod set. */
    public Protocol.CheckpointResponse checkpoint(String worldId, String leaseToken,
                                                  long baseVersion, String manifestHash,
                                                  java.util.List<String> modSet) {
        return postJson(
                "/api/worlds/" + worldId + "/checkpoint",
                new Protocol.CheckpointRequest(leaseToken, baseVersion, manifestHash, modSet),
                leaseToken,
                Protocol.CheckpointResponse.class);
    }

    // ----- invites -----

    /** Generate a single-use 5-digit invite code for the given world. The
     *  caller must own the world or be an admin (the server enforces this).
     *  Each successful call invalidates any prior un-redeemed code for the
     *  same world. */
    public Protocol.InviteCreateResponse createInvite(String worldId) {
        return postJson(
                "/api/worlds/" + worldId + "/invites",
                new Protocol.InviteCreateRequest(null),
                null,
                Protocol.InviteCreateResponse.class);
    }

    /** Consume a 5-digit invite code, adding the calling user as a player
     *  on the world the code points at. Returns the world's id + display
     *  name so the UI can confirm what was joined. */
    public Protocol.InviteRedeemResponse redeemInvite(String code) {
        return postJson(
                "/api/invites/redeem",
                new Protocol.InviteRedeemRequest(code),
                null,
                Protocol.InviteRedeemResponse.class);
    }

    // ----- internals -----

    private HttpRequest.Builder baseRequest(URI uri, String leaseToken) {
        var b = HttpRequest.newBuilder(uri)
                .header("X-Shared-World-Api", String.valueOf(Protocol.API));
        if (!bearer.isEmpty()) b.header("Authorization", "Bearer " + bearer);
        if (leaseToken != null && !leaseToken.isEmpty()) b.header("X-Lease-Token", leaseToken);
        return b;
    }

    private <T> T postJson(String path, Object body, String leaseToken, Class<T> responseClass) {
        return postJson(path, body, leaseToken, responseClass, ANSWER_TIMEOUT);
    }

    private <T> T postJson(String path, Object body, String leaseToken, Class<T> responseClass,
                           Duration answerTimeout) {
        String json = body == null ? "{}" : GSON.toJson(body);
        HttpRequest req = baseRequest(URI.create(baseUrl + path), leaseToken)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        return send(req, responseClass, answerTimeout);
    }

    private <T> T getJson(String path, Class<T> responseClass) {
        HttpRequest req = baseRequest(URI.create(baseUrl + path), null)
                .GET()
                .build();
        return send(req, responseClass);
    }

    private <B> HttpResponse<B> exchange(HttpRequest req, HttpResponse.BodyHandler<B> handler,
                                         Duration answerTimeout)
            throws IOException, InterruptedException {
        Duration stall = stallTimeout.compareTo(answerTimeout) < 0 ? stallTimeout : answerTimeout;
        return StallGuard.send(http, req, handler, stall, answerTimeout);
    }

    private <T> T send(HttpRequest req, Class<T> responseClass) {
        return send(req, responseClass, ANSWER_TIMEOUT);
    }

    private <T> T send(HttpRequest req, Class<T> responseClass, Duration answerTimeout) {
        HttpResponse<String> resp;
        try {
            resp = exchange(req, BodyHandlers.ofString(), answerTimeout);
        } catch (IOException e) {
            throw new SyncException("network error talking to " + req.uri(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SyncException("interrupted", e);
        }
        int sc = resp.statusCode();
        if (sc / 100 != 2) {
            // 423 Locked from /lease/acquire carries a structured body the
            // UI uses to render "Sam has unsaved changes — locked pending
            // recovery." Surface it as a typed exception so the caller
            // doesn't have to parse generic error JSON.
            if (sc == 423) {
                try {
                    var rp = GSON.fromJson(resp.body(), Protocol.RecoveryPendingResponse.class);
                    if (rp != null) {
                        throw new RecoveryPendingException(rp.owner_display(), rp.recovery_started_at());
                    }
                } catch (JsonSyntaxException ignore) { /* fall through to generic */ }
            }
            String message = resp.body();
            try {
                var err = GSON.fromJson(message, Protocol.ErrorResponse.class);
                if (err != null && err.message() != null) message = err.message();
            } catch (JsonSyntaxException ignore) { /* keep raw body */ }
            // Servers up to 1.2.0 answer 403 for this, which otherwise means
            // that the player isn't invited.
            if (sc == 403 && "invalid bearer token".equals(message)) sc = 401;
            throw new SyncException("server error " + sc + ": " + message, sc);
        }
        if (responseClass == Void.class) return null;
        try {
            return GSON.fromJson(resp.body(), responseClass);
        } catch (JsonSyntaxException e) {
            throw new SyncException("malformed JSON response", e);
        }
    }
}
