package com.sharedworld.core;

import com.sharedworld.core.integration.IntegrationHarness;
import com.sharedworld.core.protocol.Protocol;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Two players share one world over a bad connection, with everything that can
 * happen picked at random from a seed: which message arrives next, which are
 * lost or arrive after the sender gave up, when a game or the server crashes,
 * and what the players do.
 *
 * <p>Then the connection recovers and both play once more. Along the way it
 * checks the things a player could not forgive:
 * <ul>
 *   <li>a save that was confirmed is in every later version, and every version
 *       can be downloaded complete;</li>
 *   <li>changes that were never saved stay on the player's computer until they
 *       are saved or the player throws them away;</li>
 *   <li>nobody is refused a save or thrown out while their lease is good;</li>
 *   <li>only one player at a time has the world;</li>
 *   <li>discarded changes don't come back;</li>
 *   <li>nobody is locked out on behalf of someone who has nothing to save.</li>
 * </ul>
 */
final class TwoPlayerGame implements AutoCloseable {

    /** The server's clock when a run starts. */
    private static final long START = 1_900_000_000L;
    private static final int LEASE_MILLIS = 181_000;

    private final Random random;
    private final IntegrationHarness server;
    private final HttpClient http = HttpClient.newHttpClient();
    final SteeredNetwork net = new SteeredNetwork();
    private final SimulatedPlayer ann;
    private final SimulatedPlayer ben;
    private final List<SimulatedPlayer> players;
    private final Path folder;

    private final List<String> log = new ArrayList<>();
    /** Requests whose sender has stopped waiting. */
    private final List<SteeredNetwork.Message> late = new ArrayList<>();
    private final Map<SimulatedPlayer, Long> offlineUntil = new HashMap<>();
    private final Map<String, Build> uploads = new HashMap<>();
    /** Every change in a save that a player was told had worked. */
    private final Set<String> savedChanges = new HashSet<>();
    private final Set<String> discardedChanges = new HashSet<>();
    /** Including those the player then decided to save after all. */
    private final Set<String> everDiscarded = new HashSet<>();
    /** Players whose world list got through since they last got a lease. */
    private final Set<SimulatedPlayer> hadChanceToFreeWorld = new HashSet<>();
    private String worldId;
    private boolean shared;
    private long serverClock = -1;
    private boolean calm;
    private final double faults;
    private Path backup;
    volatile int restores;
    int saves;

    TwoPlayerGame(long seed, Path folder) throws IOException, InterruptedException {
        this.folder = folder;
        random = new Random(seed);
        faults = new double[] {0, 0.03, 0.1, 0.3}[random.nextInt(4)];
        Path data = Files.createDirectories(folder.resolve("server"));
        server = new IntegrationHarness(data, Map.of(
                "TEST_CLOCK", String.valueOf(START),
                "SHARED_WORLD_AUTO_GC", "0",
                "SHARED_WORLD_PROFILER", "off"), "server_with_set_clock.py");
        server.start();
        ann = new SimulatedPlayer(this, "Ann", Files.createDirectories(folder.resolve("ann")), random.nextLong());
        ben = new SimulatedPlayer(this, "Ben", Files.createDirectories(folder.resolve("ben")), random.nextLong());
        players = List.of(ann, ben);
    }

    List<String> log() {
        return log;
    }

    void run(int steps) throws Exception {
        for (int i = 0; i < steps; i++) {
            net.settle();
            check();
            step();
        }
        calmDown();
        finalChecks();
    }

    // ----- what can happen next -----

    private record Choice(double weight, Action action) {}

    private interface Action {
        void run() throws Exception;
    }

    private void step() throws Exception {
        List<Choice> choices = new ArrayList<>();
        for (var m : net.messages()) {
            choices.add(new Choice(10, m.answered() ? () -> answer(m) : () -> send(m)));
        }
        for (var m : List.copyOf(late)) {
            choices.add(new Choice(1, () -> {
                late.remove(m);
                log("late: " + m + " -> " + deliver(m));
            }));
        }
        boolean quiet = net.messages().isEmpty();
        if (quiet || !calm) choices.add(new Choice(quiet ? 10 : 2, this::letTimePass));
        if (!calm) {
            for (var p : players) {
                if (!p.main.busy()) choices.add(new Choice(1.5, () -> start(p)));
                else choices.add(new Choice(0.15, () -> crash(p)));
                choices.add(new Choice(faults, () -> {
                    offlineUntil.put(p, net.now() + 1000L * (10 + random.nextInt(600)));
                    log(p.name + " loses the connection for a while");
                }));
            }
            choices.add(new Choice(0.2, () -> steer("gc", "")));
            choices.add(new Choice(0.05, this::restartServer));
            if (shared && backup == null) choices.add(new Choice(0.1, this::backUp));
            if (backup != null) choices.add(new Choice(0.03, this::restore));
        }
        double pick = random.nextDouble() * choices.stream().mapToDouble(Choice::weight).sum();
        for (Choice c : choices) {
            pick -= c.weight();
            if (pick < 0) {
                c.action().run();
                return;
            }
        }
        choices.get(choices.size() - 1).action().run();
    }

    private void start(SimulatedPlayer p) {
        if (!p.hasWorld() || !shared) {
            if (shared) p.main.run(p::join);
            else if (p == ann) p.main.run(p::share);
            return;
        }
        int dice = random.nextInt(10);
        switch (p.badge) {
            case UNKNOWN, UPDATE_NEEDED -> p.main.run(p::lookAtWorldList);
            case RECOVERY_OURS -> p.main.run(
                    dice < 5 ? p::resume : dice < 7 ? p::discard : p::lookAtWorldList);
            case RECOVERY_LOCKED -> p.main.run(p::lookAtWorldList);
            default -> p.main.run(dice < 8 ? p::play : p::lookAtWorldList);
        }
    }

    private boolean goesWrong(SteeredNetwork.Message m) {
        if (calm) return false;
        boolean offline = players.stream().anyMatch(p -> m.from.name.startsWith(p.name)
                && offlineUntil.getOrDefault(p, 0L) > net.now());
        return offline || random.nextDouble() < faults;
    }

    private void send(SteeredNetwork.Message m) throws Exception {
        if (!goesWrong(m)) {
            log(m + " -> " + deliver(m));
        } else if (random.nextBoolean()) {
            log("lost: " + m);
            net.hangUp(m);
        } else {
            log("delayed until after the sender gave up: " + m);
            late.add(m);
            net.hangUp(m);
        }
    }

    private void answer(SteeredNetwork.Message m) throws IOException {
        if (goesWrong(m)) {
            log("answer lost: " + m);
            net.hangUp(m);
        } else {
            net.answer(m);
        }
    }

    private int deliver(SteeredNetwork.Message m) throws Exception {
        long clock = START + net.now() / 1000;
        if (clock != serverClock) {
            steer("clock", String.valueOf(clock));
            serverClock = clock;
        }
        if (!EdgeRules.allow(m.path)) {
            throw new AssertionError("deploy/Caddyfile doesn't let players use " + m.path);
        }
        int status = net.deliver(m, server.port());
        if (status == 200 && m.what.contains("/acquire")) {
            players.stream().filter(p -> p.main == m.from).forEach(hadChanceToFreeWorld::remove);
        }
        if (status >= 500) throw new AssertionError("the server failed: " + net.answerText(m));
        return status;
    }

    private void letTimePass() {
        long until = net.now() + 1000L * (1 + random.nextInt(20));
        if (net.messages().isEmpty() && net.nextEvent() >= 0) until = net.nextEvent();
        // Sometimes a computer sleeps, or an answer takes very long.
        if (!calm && random.nextInt(25) == 0) until += 1000L * random.nextInt(400);
        net.advanceTo(until);
        for (var m : net.messages()) {
            if (m.timesOutAt > net.now()) continue;
            log("timed out: " + m);
            if (!m.answered()) late.add(m);
            net.hangUp(m);
        }
    }

    private void crash(SimulatedPlayer p) {
        log(p.name + "'s game crashes");
        p.crash().forEach(this::abandoned);
    }

    private void restartServer() throws Exception {
        log("the server loses power");
        server.kill();
        server.start();
        serverClock = -1;
    }

    private void backUp() throws Exception {
        backup = folder.resolve("backup");
        log("the server's owner makes a backup");
        server.runCommand("backup", backup.toString());
    }

    /** Going back to the backup undoes saves, but what the players still have
     *  on their computers must not disappear as well. */
    private void restore() throws Exception {
        for (var m : net.messages()) net.hangUp(m);
        net.settle();
        for (var m : net.messages()) net.hangUp(m);
        server.kill();
        server.runCommand("restore", backup.toString(), "--force");
        server.start();
        serverClock = -1;
        restores++;
        // The backup may hold a world that was waiting for one of them.
        hadChanceToFreeWorld.clear();
        savedChanges.clear();
        savedChanges.addAll(uploads.get(versions().get(0)).changes());
        log("the server's owner restores the backup: " + savedChanges);
    }

    private void steer(String what, String body) throws Exception {
        var r = ask(HttpRequest.newBuilder(URI.create(server.baseUrl() + "/_test/" + what))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build());
        if (r.statusCode() != 200) throw new AssertionError(what + ": " + r.body());
    }

    /** Ask the server something behind the players' backs. */
    private HttpResponse<String> ask(HttpRequest request) throws IOException, InterruptedException {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException closed) {
            // It picked a connection that the server had just closed.
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    // ----- what the players report -----

    void log(String line) {
        synchronized (log) {
            log.add(String.format("%6.1fs  %s", net.now() / 1000.0, line));
        }
    }

    void sharing(String id) {
        worldId = id;
    }

    String worldId() {
        return worldId;
    }

    /** A request whose sender is gone may still reach the server. */
    void abandoned(SteeredNetwork.Message m) {
        late.add(m);
    }

    void uploaded(String manifestHash, Build build) {
        uploads.put(manifestHash, build);
    }

    void saved(SimulatedPlayer p, Protocol.CommitResponse saved) {
        shared = true;
        saves++;
        Build build = uploads.get(saved.manifest_hash());
        log(p.name + " is told v" + saved.new_version() + " is saved: " + build.changes());
        requireSaved(build, "v" + saved.new_version());
        Set<String> back = new HashSet<>(discardedChanges);
        back.retainAll(build.changes());
        if (!back.isEmpty()) throw new AssertionError("discarded changes " + back + " are back");
        savedChanges.addAll(build.changes());
    }

    void downloaded(SimulatedPlayer p, String manifestHash, Path world) throws IOException {
        Build got = Build.read(world);
        log(p.name + " downloaded " + got.changes());
        if (!got.equals(uploads.get(manifestHash))) {
            throw new AssertionError("downloaded " + got + ", but " + uploads.get(manifestHash) + " was saved");
        }
    }

    private void requireSaved(Build build, String where) {
        Set<String> missing = new HashSet<>(savedChanges);
        build.changes().forEach(missing::remove);
        if (!missing.isEmpty()) throw new AssertionError("LOST BUILD: saved changes " + missing + " are not in " + where);
    }

    void discarded(SimulatedPlayer p) throws IOException {
        discardedChanges.addAll(unsaved(p));
        everDiscarded.addAll(discardedChanges);
        log(p.name + " discards " + unsaved(p));
    }

    /** The player decides to save after all. */
    void keeps(SimulatedPlayer p) throws IOException {
        Build.read(p.world).changes().forEach(discardedChanges::remove);
    }

    /** Changes in the player's folder that no version on the server has. */
    private Set<String> unsaved(SimulatedPlayer p) throws IOException {
        Set<String> changes = new HashSet<>();
        if (!p.hasWorld()) return changes;
        changes.addAll(Build.read(p.world).changes());
        for (var v : versions()) uploads.get(v).changes().forEach(changes::remove);
        return changes;
    }

    /** The player's folder is about to be replaced, and they weren't asked.
     *  A private copy is good enough only if the server's owner restored a
     *  backup, or if they gave up the world themselves, by discarding and then
     *  changing their mind. */
    void replacing(SimulatedPlayer p, boolean keepsCopy) throws IOException {
        Set<String> gone = unsaved(p);
        gone.removeAll(keepsCopy ? everDiscarded : discardedChanges);
        if (keepsCopy) log(p.name + " keeps a private copy of " + unsaved(p));
        if (keepsCopy && restores > 0) return;
        if (!gone.isEmpty()) {
            throw new AssertionError("LOST BUILD: an update overwrites " + p.name + "'s unsaved changes " + gone);
        }
    }

    void refused(SimulatedPlayer p, String what, SyncException e) {
        throw new AssertionError("KICKED: " + p.name + "'s " + what
                + " was refused while their lease was good: " + e.getMessage());
    }

    void sawWorldList(SimulatedPlayer p) {
        hadChanceToFreeWorld.add(p);
    }

    void lockedOut(SimulatedPlayer p, String byName) {
        SimulatedPlayer by = players.stream().filter(o -> o.name.equals(byName)).findFirst().orElseThrow();
        boolean owesNothing;
        try {
            owesNothing = !by.isPlaying() && unsaved(by).isEmpty();
            if (owesNothing && !by.knowsNothingToSave()) hadChanceToFreeWorld.add(by);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        // Only the other game knows that there is nothing to wait for. It tells
        // the server the next time its world list gets through.
        if (owesNothing && hadChanceToFreeWorld.contains(by)) {
            throw new AssertionError("LOCKED OUT: " + p.name + " has to wait for " + by.name
                    + ", who has nothing to save");
        }
    }

    // ----- checks -----

    private List<String> versions() throws IOException {
        if (worldId == null) return List.of();
        try {
            var r = ask(HttpRequest.newBuilder(URI.create(
                    server.baseUrl() + "/api/worlds/" + worldId + "/versions")).build());
            if (r.statusCode() == 404) return List.of();
            List<String> hashes = new ArrayList<>();
            var found = java.util.regex.Pattern.compile("\"manifest_hash\":\\s*\"(\\w+)\"").matcher(r.body());
            while (found.find()) hashes.add(found.group(1));
            return hashes;
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
    }

    private void check() {
        if (ann.thinksWorldIsTheirs() && ben.thinksWorldIsTheirs()) {
            throw new AssertionError("both players have the world at once");
        }
    }

    /** The connection is good again. Let everything finish. */
    private void calmDown() throws Exception {
        log("--- the connection recovers ---");
        calm = true;
        finish();
        if (!shared) doNow(ann, ann::share);
        // Any lease left behind runs out.
        net.advanceTo(net.now() + LEASE_MILLIS);
    }

    private void finish() throws Exception {
        for (int i = 0; i < 20_000; i++) {
            net.settle();
            check();
            if (late.isEmpty() && players.stream().noneMatch(p -> p.main.busy())) return;
            step();
        }
        throw new AssertionError("the players never finish");
    }

    private void doNow(SimulatedPlayer p, Runnable action) throws Exception {
        p.main.run(action);
        finish();
    }

    private void finalChecks() throws Exception {
        if (!ben.hasWorld()) doNow(ben, ben::join);
        // The one with unsaved changes goes first, as the other can't play.
        for (int round = 0; round < 2; round++) {
            for (var p : players) {
                doNow(p, p::lookAtWorldList);
                if (p.badge == SimulatedPlayer.Badge.RECOVERY_OURS) {
                    if (unsaved(p).isEmpty()) {
                        throw new AssertionError(p.name + " is asked about unsaved changes that don't exist");
                    }
                    int before = saves;
                    doNow(p, p::resume);
                    // After a restore they can only keep a private copy.
                    if (saves == before && restores > 0) doNow(p, p::discard);
                    else if (saves == before) {
                        throw new AssertionError("STUCK: " + p.name + " can't save their unsaved changes "
                                + unsaved(p));
                    }
                }
            }
        }
        for (var p : players) {
            int before = saves;
            doNow(p, () -> p.play(1, false));
            if (saves == before) throw new AssertionError("LOCKED OUT: " + p.name + " can't play and save");
        }
        doNow(ann, ann::lookAtWorldList);
        if (!Build.read(ann.world).equals(Build.read(ben.world))) {
            throw new AssertionError("the players ended with different worlds");
        }
        SyncClient client = new SyncClient(server.baseUrl(), "");
        int n = 0;
        for (String hash : versions()) {
            Path dir = Files.createDirectories(folder.resolve("version-" + n++));
            WorldSync.downloadToDir(client, hash, dir, Set.of(), null);
            if (!Build.read(dir).equals(uploads.get(hash))) {
                throw new AssertionError("a version on the server isn't what was saved: " + Build.read(dir));
            }
        }
    }

    @Override
    public void close() throws IOException {
        net.close();
        server.close();
    }
}
