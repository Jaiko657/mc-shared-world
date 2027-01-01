package com.sharedworld.core;

import com.sharedworld.core.protocol.Protocol;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;

/**
 * One player's game, without the game: what the mod does when somebody shares,
 * opens, plays, saves, recovers or discards a world.
 *
 * <p>All the talking to the server is done by the real {@link SyncClient},
 * {@link WorldSync}, {@link LeaseHealth} and {@link LocalCacheMetadata}. The
 * steps around them live in classes that need Minecraft, so they are repeated
 * here. Each method names the class it follows; keep the two alike.
 */
final class SimulatedPlayer {

    private static final int HEARTBEAT_SECONDS = 45;
    private static final int LEASE_SECONDS = 180;
    private static final int HEARTBEAT_RETRY_SECONDS = 5;
    private static final int AUTOSAVE_SECONDS = 300;
    private static final Set<String> PRESERVED = Set.of("sharedworld.json", "session.lock");

    /** What the player sees next to the world in the world list. */
    enum Badge { NOT_HERE, UNKNOWN, IN_SYNC, UPDATE_NEEDED, HELD_BY_SELF, TAKEN, RECOVERY_OURS, RECOVERY_LOCKED }

    /** A world that is open, or about to be. */
    private final class Session {
        LocalCacheMetadata metadata;
        final Lease lease;
        final LeaseHealth health;
        final int heartbeatSeconds;
        long lastAutosaveAt = net.now();
        boolean playing;
        /** A restore ends sessions, and nobody can help that. */
        final int restoresBefore = game.restores;

        Session(LocalCacheMetadata metadata, WorldClaim claim) {
            LeaseGrant grant = claim.grant();
            this.metadata = metadata;
            this.lease = grant.lease();
            this.heartbeatSeconds = grant.agreedHeartbeatSeconds();
            this.health = new LeaseHealth(grant.agreedLeaseSeconds(), claim.checkedInAtNanos());
        }
    }

    final String name;
    private final TwoPlayerGame game;
    private final SteeredNetwork net;
    private final Random random;
    private final Path home;
    final Path world;
    final SteeredNetwork.Line main;
    private final SteeredNetwork.Line heartbeat;
    private final SteeredNetwork.Line autosave;
    private final SyncClient client;

    private volatile Session session;
    Badge badge = Badge.NOT_HERE;
    private int changes;
    private int copies;

    SimulatedPlayer(TwoPlayerGame game, String name, Path home, long seed) throws IOException {
        this.game = game;
        this.net = game.net;
        this.name = name;
        this.home = home;
        this.world = home.resolve("world");
        this.random = new Random(seed);
        this.main = net.line(name);
        this.heartbeat = net.line(name + "'s check-in");
        this.autosave = net.line(name + "'s autosave");
        this.client = main.client;
    }

    boolean hasWorld() {
        return Files.exists(world);
    }

    /** True while the player is in the world and the mod tells them all is
     *  well with the lease. */
    boolean thinksWorldIsTheirs() {
        Session s = session;
        return s != null && s.playing && s.restoresBefore == game.restores
                && s.health.state(net.nanoTime()) != LeaseHealth.State.LOST;
    }

    boolean knowsNothingToSave() throws IOException {
        return LocalCacheMetadata.read(world).nothingToSave();
    }

    boolean isPlaying() {
        return session != null;
    }

    /** The game process dies. Returns the requests that had left it. */
    List<SteeredNetwork.Message> crash() {
        List<SteeredNetwork.Message> sent = new ArrayList<>();
        for (var line : List.of(main, heartbeat, autosave)) {
            var m = line.kill();
            if (m != null) sent.add(m);
        }
        session = null;
        badge = hasWorld() ? Badge.UNKNOWN : Badge.NOT_HERE;
        return sent;
    }

    // ----- sharing: ShareWorkflow -----

    void share() {
        try {
            if (!Files.exists(world)) edit();
            String worldId = client.createWorld("World").world_id();
            var meta = new LocalCacheMetadata(worldId, "", "World", 0, "", true);
            meta.write(world);
            LeaseGrant grant = null;
            boolean committed = false;
            try {
                grant = client.acquireLeaseWithContract(worldId, name, name, 0, 45, 180);
                keepLease(grant);
                Path staging = stage();
                Manifest manifest = WorldSync.uploadFromDir(client, staging, this::progress);
                game.uploaded(manifest.hash(), Build.read(staging));
                game.sharing(worldId);
                var saved = WorldSync.commit(client, worldId, grant.lease().token(), 0,
                        manifest.hash(), List.of(), this::progress);
                committed = true;
                meta.withVersion(saved.new_version(), saved.manifest_hash()).write(world);
                badge = Badge.IN_SYNC;
                game.saved(this, saved);
            } catch (RuntimeException | IOException e) {
                net.checkAlive();
                if (grant != null) {
                    try {
                        client.cancelShare(worldId, grant.lease().token());
                    } catch (RuntimeException ignored) {
                        net.checkAlive();
                    }
                }
                if (!committed) LocalCacheMetadata.delete(world);
                throw e;
            } finally {
                stop(heartbeat);
            }
        } catch (RuntimeException | IOException e) {
            failed("share", e);
        }
    }

    // ----- joining: LocalUpdater.checkoutFresh -----

    void join() {
        try {
            var status = client.getWorldStatus(game.worldId());
            Path partial = home.resolve("world.partial");
            delete(partial);
            Files.createDirectories(partial);
            Manifest applied = WorldSync.downloadToDir(client, status.current_manifest_hash(),
                    partial, PRESERVED, this::progress);
            new LocalCacheMetadata(status.world_id(), "", "World", 0, "", true)
                    .withVersion(status.current_version(), applied.hash()).write(partial);
            Files.move(partial, world, StandardCopyOption.ATOMIC_MOVE);
            badge = Badge.IN_SYNC;
            game.downloaded(this, status.current_manifest_hash(), world);
        } catch (RuntimeException | IOException e) {
            failed("join", e);
        }
    }

    // ----- the world list: WorldStateCache.refreshOne -----

    void lookAtWorldList() {
        try {
            var meta = LocalCacheMetadata.read(world);
            if (meta == null) return;
            var s = client.getWorldStatus(meta.world_id());
            if (meta.discard_pending() && "DIRTY".equals(s.state())
                    && name.equals(s.recovery_owner_account())) {
                tellServerOfDiscard(s);
                s = client.getWorldStatus(meta.world_id());
            }
            if (WorldClaim.nothingToRecover(s, meta, name)) {
                client.recoveryDiscard(meta.world_id(), name);
                s = client.getWorldStatus(meta.world_id());
            }
            if (!"LEASED".equals(s.state())) game.sawWorldList(this);
            if (!"DIRTY".equals(s.state())
                    && !(meta.discard_pending() && "LEASED".equals(s.state())
                         && name.equals(s.lease_owner_account()))
                    && meta.needsDownload(s)) {
                update(meta, s);
                meta = LocalCacheMetadata.read(world);
            }
            badge = classify(s, meta);
        } catch (RuntimeException | IOException e) {
            failed("refresh", e);
            badge = Badge.UNKNOWN;
        }
    }

    private Badge classify(Protocol.WorldStatus s, LocalCacheMetadata meta) {
        return switch (s.state()) {
            case "DIRTY" -> name.equals(s.recovery_owner_account())
                    ? Badge.RECOVERY_OURS : Badge.RECOVERY_LOCKED;
            case "LEASED" -> name.equals(s.lease_owner_account()) ? Badge.HELD_BY_SELF : Badge.TAKEN;
            default -> meta.needsDownload(s) ? Badge.UPDATE_NEEDED : Badge.IN_SYNC;
        };
    }

    /** LocalUpdater.applyVersion, except that it only notes when a private
     *  copy would be kept. */
    private void update(LocalCacheMetadata meta, Protocol.WorldStatus s) throws IOException {
        if (!meta.discard_pending()) {
            boolean keepsCopy = meta.needsPrivateCopy(client);
            game.replacing(this, keepsCopy);
            if (keepsCopy) meta.withDiscardPending(true).write(world);
        }
        Manifest applied = WorldSync.downloadToDir(client, s.current_manifest_hash(), world,
                PRESERVED, this::progress);
        meta.withVersion(s.current_version(), applied.hash()).write(world);
        game.downloaded(this, s.current_manifest_hash(), world);
    }

    // ----- playing: PreLaunchScreen, LeaseManager, CheckpointScheduler -----

    void play() {
        play(1 + random.nextInt(6), true);
    }

    /** Open the world, make some changes, and save and quit. */
    void play(int edits, boolean mayChangeMind) {
        if (!open()) return;
        if (mayChangeMind && random.nextInt(20) == 0) {
            releaseUnused();
            return;
        }
        Session s = session;
        s.metadata = s.metadata.withOpened();
        s.metadata.write(world);
        s.playing = true;
        try {
            for (int i = 0; i < edits; i++) {
                edit();
                net.sleep(1000L * (1 + random.nextInt(i == 0 ? 20 : 150)));
                maybeAutosave(s);
                if (s.health.state(net.nanoTime()) == LeaseHealth.State.LOST) {
                    game.log(name + " is told the lease is lost");
                    if (mayChangeMind && random.nextInt(3) == 0) {
                        discardAndQuit(s);
                        return;
                    }
                    break;
                }
            }
            saveAndQuit(s);
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean open() {
        try {
            var meta = LocalCacheMetadata.read(world);
            WorldClaim claim = null;
            for (int attempt = 0; claim == null; attempt++) {
                if (attempt == 3) return false;
                var status = client.getWorldStatus(meta.world_id());
                if (meta.needsDownload(status)) {
                    update(meta, status);
                    meta = LocalCacheMetadata.read(world);
                }
                claim = WorldClaim.claim(client, meta, name, name,
                        HEARTBEAT_SECONDS, LEASE_SECONDS, null, false, null, this::progress).orElse(null);
            }
            session = new Session(meta, claim);
            startHeartbeat(session);
            game.log(name + " opens v" + meta.local_version());
            return true;
        } catch (RuntimeException | IOException e) {
            failed("open", e);
            if (e instanceof RecoveryPendingException locked) game.lockedOut(this, locked.ownerDisplay());
            return false;
        }
    }

    private void edit() throws IOException {
        Build.change(world, name + ++changes);
    }

    private void startHeartbeat(Session s) {
        heartbeat.run(() -> {
            int wait = s.heartbeatSeconds;
            while (true) {
                sleep(wait);
                long sentAt = net.nanoTime();
                try {
                    heartbeat.client.renewLease(s.lease.worldId(), s.lease.token());
                    s.health.renewed(sentAt);
                    wait = s.heartbeatSeconds;
                } catch (SyncException e) {
                    net.checkAlive();
                    boolean stillOurs = s.health.state(net.nanoTime()) != LeaseHealth.State.LOST;
                    s.health.failed(e.statusCode());
                    if (s.playing && s.restoresBefore == game.restores && stillOurs && e.statusCode() != 0
                            && s.health.state(net.nanoTime()) == LeaseHealth.State.LOST) {
                        game.refused(this, "check-in", e);
                    }
                    wait = HEARTBEAT_RETRY_SECONDS;
                }
            }
        });
    }

    /** LeaseKeeper, which can't be used here because it counts real seconds. */
    private void keepLease(LeaseGrant grant) {
        heartbeat.run(() -> {
            while (true) {
                sleep(grant.agreedHeartbeatSeconds());
                try {
                    heartbeat.client.renewLease(grant.lease().worldId(), grant.lease().token());
                } catch (RuntimeException e) {
                    net.checkAlive();
                }
            }
        });
    }

    private void maybeAutosave(Session s) throws IOException {
        if (net.now() - s.lastAutosaveAt < AUTOSAVE_SECONDS * 1000L || autosave.busy()
                || s.health.state(net.nanoTime()) != LeaseHealth.State.HEALTHY) return;
        Path staging = stage();
        autosave.run(() -> {
            try {
                Manifest manifest = WorldSync.uploadFromDir(autosave.client, staging,
                        s.metadata.last_manifest_hash(), this::progress);
                autosave.client.checkpoint(s.lease.worldId(), s.lease.token(),
                        s.metadata.local_version(), manifest.hash());
                game.log(name + " autosaved");
            } catch (RuntimeException | IOException e) {
                failed("autosave", e);
            } finally {
                s.lastAutosaveAt = net.now();
            }
        });
    }

    // ----- leaving: SharedWorldEvents.onServerStopped, LeaseLostScreen -----

    private void saveAndQuit(Session s) {
        s.playing = false;
        try {
            if (s.health.state(net.nanoTime()) == LeaseHealth.State.LOST) {
                game.log(name + " quits without the lease, changes kept");
                return;
            }
            Path staging = stage();
            Build build = Build.read(staging);
            Manifest manifest = WorldSync.uploadFromDir(client, staging,
                    s.metadata.last_manifest_hash(), this::progress);
            game.uploaded(manifest.hash(), build);
            var saved = WorldSync.commit(client, s.lease.worldId(), s.lease.token(),
                    s.metadata.local_version(), manifest.hash(), List.of(), this::progress);
            s.metadata.withVersion(saved.new_version(), saved.manifest_hash()).write(world);
            badge = Badge.IN_SYNC;
            game.saved(this, saved);
        } catch (RuntimeException | IOException e) {
            net.checkAlive();
            if (e instanceof SyncException se && se.statusCode() != 0
                    && s.restoresBefore == game.restores
                    && s.health.state(net.nanoTime()) != LeaseHealth.State.LOST) {
                game.refused(this, "save", se);
            }
            failed("save", e);
        } finally {
            endSession();
        }
    }

    private void discardAndQuit(Session s) throws IOException {
        s.playing = false;
        game.discarded(this);
        s.metadata.withDiscardPending(true).write(world);
        endSession();
        try {
            try {
                client.releaseLease(s.lease.worldId(), s.lease.token());
            } catch (SyncException e) {
                if (e.statusCode() != 409) throw e;
                client.recoveryDiscard(s.lease.worldId(), name);
            }
        } catch (RuntimeException e) {
            failed("release after discarding", e);
        }
    }

    /** LeaseManager.releaseUnused. */
    private void releaseUnused() {
        Session s = session;
        endSession();
        game.log(name + " changes their mind before the world opens");
        WorldClaim.giveBack(client, s.metadata, s.lease);
    }

    /** LeaseManager.clear. */
    private void endSession() {
        session = null;
        stop(heartbeat);
    }

    // ----- unsaved changes from last time: RecoveryScreen -----

    void resume() {
        try {
            var meta = LocalCacheMetadata.read(world);
            game.keeps(this);
            meta.withDiscardPending(false).write(world);
            LeaseGrant grant = WorldClaim.claim(client, meta, name, name,
                    HEARTBEAT_SECONDS, LEASE_SECONDS, null, true, null, this::progress).orElseThrow().grant();
            Path staging = stage();
            keepLease(grant);
            try {
                Build build = Build.read(staging);
                Manifest manifest = WorldSync.uploadFromDir(client, staging, this::progress);
                game.uploaded(manifest.hash(), build);
                var saved = WorldSync.commit(client, meta.world_id(), grant.lease().token(),
                        meta.local_version(), manifest.hash(), List.of(), this::progress);
                meta.withVersion(saved.new_version(), saved.manifest_hash()).write(world);
                badge = Badge.IN_SYNC;
                game.saved(this, saved);
            } finally {
                stop(heartbeat);
            }
        } catch (RuntimeException | IOException e) {
            failed("resume", e);
        }
    }

    void discard() {
        try {
            var meta = LocalCacheMetadata.read(world);
            game.discarded(this);
            meta.withDiscardPending(true).write(world);
            tellServerOfDiscard(client.getWorldStatus(meta.world_id()));
            update(LocalCacheMetadata.read(world), client.getWorldStatus(meta.world_id()));
            badge = Badge.IN_SYNC;
        } catch (RuntimeException | IOException e) {
            failed("discard", e);
        }
    }

    private void tellServerOfDiscard(Protocol.WorldStatus s) {
        if ("DIRTY".equals(s.state()) && name.equals(s.recovery_owner_account())) {
            client.recoveryDiscard(s.world_id(), name);
        }
    }

    // ----- plumbing -----

    private void stop(SteeredNetwork.Line line) {
        var unsent = line.kill();
        if (unsent != null) game.abandoned(unsent);
    }

    private void sleep(int seconds) {
        try {
            net.sleep(seconds * 1000L);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private void progress(String ignored) {
        net.checkAlive();
    }

    private void failed(String what, Exception e) {
        net.checkAlive();
        game.log(name + " couldn't " + what + ": " + e.getMessage()
                .replaceAll("http://\\S+", "the server"));
    }

    /** WorldStripper.stageStripped: upload from a copy. */
    private Path stage() throws IOException {
        Path copy = home.resolve("staging-" + ++copies);
        try (Stream<Path> files = Files.walk(world)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                Path to = copy.resolve(world.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(to);
                else Files.copy(p, to);
            }
        }
        return copy;
    }

    private static void delete(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (Stream<Path> files = Files.walk(root)) {
            for (Path p : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }
}
