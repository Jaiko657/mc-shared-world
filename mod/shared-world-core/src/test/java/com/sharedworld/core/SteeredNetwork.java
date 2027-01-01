package com.sharedworld.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Carries every message between the players and the server, one at a time and
 * only when told to.
 *
 * <p>Each {@link Line} is one thread of a player's game with its own
 * connection. Nothing happens while any of them is still working, so whoever
 * steers this sees every message waiting and decides which goes next. The same
 * decisions therefore always give the same run.
 */
final class SteeredNetwork implements AutoCloseable {

    /** Ends a thread of a game that was killed. An Error, so that the code
     *  under test doesn't mistake it for a failed request. */
    static final class Killed extends Error {
        Killed() {
            super("game killed", null, false, false);
        }
    }

    /** A request on its way to the server, or its answer on the way back. */
    final class Message {
        final Line from;
        final String what;
        final String path;
        private final byte[] request;
        private final Socket client;
        private byte[] answer;
        /** When the client gives up waiting. */
        final long timesOutAt;

        private Message(Line from, String what, String path, byte[] request, Socket client) {
            this.from = from;
            this.what = what;
            this.path = path;
            this.request = request;
            this.client = client;
            // As in SyncClient.
            this.timesOutAt = now + (what.contains("/renew") ? 10_000 : 300_000);
        }

        boolean answered() {
            return answer != null;
        }

        @Override
        public String toString() {
            return from.name + " " + what;
        }
    }

    /** One thread of a player's game. */
    final class Line {
        final String name;
        final SyncClient client;
        private final ServerSocket listener;
        private Thread thread;
        private Message waitingFor;
        private long wakesAt = -1;
        private boolean working;

        private Line(String name) throws IOException {
            this.name = name;
            listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            client = new SyncClient("http://127.0.0.1:" + listener.getLocalPort(), "");
            // One request at a time, or their order would be up to the computer.
            client.setParallelRequests(1);
            daemon(name + " connection", () -> {
                while (true) receive(listener.accept());
            });
        }

        private SteeredNetwork network() {
            return SteeredNetwork.this;
        }

        boolean busy() {
            synchronized (lock) {
                return thread != null;
            }
        }

        void run(Runnable task) {
            synchronized (lock) {
                if (thread != null) throw new IllegalStateException(name + " is busy");
                working = true;
                thread = daemon(name, () -> {
                    LINE.set(this);
                    try {
                        task.run();
                    } catch (Killed expected) {
                        // Ends the thread.
                    } catch (Throwable t) {
                        crash = t;
                    } finally {
                        synchronized (lock) {
                            if (thread == Thread.currentThread()) {
                                thread = null;
                                working = false;
                            }
                            lock.notifyAll();
                        }
                    }
                });
            }
        }

        private void receive(Socket socket) throws IOException {
            InputStream in = socket.getInputStream();
            String head = FlakyProxy.readHead(in);
            var request = new ByteArrayOutputStream();
            // One request per connection, and no HTTP/2 upgrade.
            request.writeBytes(head
                    .replaceAll("(?im)^(connection|upgrade|http2-settings):.*\r\n", "")
                    .replaceFirst("\r\n\r\n$", "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            if (head.toLowerCase().contains("transfer-encoding: chunked")) {
                FlakyProxy.copyChunked(in, request);
            } else {
                var length = Pattern.compile("(?i)content-length: (\\d+)").matcher(head);
                if (length.find()) request.writeBytes(in.readNBytes(Integer.parseInt(length.group(1))));
            }
            String start = head.substring(0, head.indexOf(" HTTP/"));
            String path = start.substring(start.indexOf(' ') + 1);
            String what = start.replaceAll("[0-9a-f]{12,}[0-9a-f-]*", "…");
            synchronized (lock) {
                if (thread == null) { // killed while sending
                    socket.close();
                    return;
                }
                waitingFor = new Message(this, what, path, request.toByteArray(), socket);
                working = false;
                lock.notifyAll();
            }
        }

        /** End this thread where it is. Returns the request it was waiting
         *  for, if the server hasn't had it yet. */
        Message kill() {
            Thread dying;
            Message unsent;
            synchronized (lock) {
                dying = thread;
                unsent = waitingFor != null && !waitingFor.answered() ? waitingFor : null;
                if (dying == null) return null;
                thread = null;
                working = false;
                wakesAt = -1;
                if (waitingFor != null) hangUp(waitingFor.client);
                waitingFor = null;
                lock.notifyAll();
            }
            try {
                dying.join(20_000);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            if (dying.isAlive()) throw new IllegalStateException(name + " would not stop");
            return unsent;
        }

        private boolean killed() {
            return thread != Thread.currentThread();
        }
    }

    private static final ThreadLocal<Line> LINE = new ThreadLocal<>();

    /** For {@link Retry}: threads of a game go by that game's clock. */
    static final Retry.Clock CLOCK = new Retry.Clock() {
        @Override
        public long nanoTime() {
            Line line = LINE.get();
            return line == null ? System.nanoTime() : line.network().nanoTime();
        }

        @Override
        public void sleep(long millis) throws InterruptedException {
            Line line = LINE.get();
            if (line == null) Thread.sleep(millis);
            else line.network().sleep(millis);
        }
    };

    private final Object lock = new Object();
    private final List<Line> lines = new ArrayList<>();
    /** Milliseconds since the run started, for the players and the server. */
    private long now;
    private Throwable crash;

    Line line(String name) throws IOException {
        Line line = new Line(name);
        lines.add(line);
        return line;
    }

    /** Wait until every line is waiting for the network, the clock or
     *  something to do. Those whose sleep is over are woken one by one, so
     *  that they don't race each other. */
    void settle() throws InterruptedException {
        do waitUntilIdle(); while (wakeNext());
    }

    private boolean wakeNext() {
        synchronized (lock) {
            for (Line l : lines) {
                if (l.wakesAt < 0 || l.wakesAt > now) continue;
                l.wakesAt = -1;
                l.working = true;
                lock.notifyAll();
                return true;
            }
            return false;
        }
    }

    private void waitUntilIdle() throws InterruptedException {
        long deadline = System.nanoTime() + 30_000_000_000L;
        synchronized (lock) {
            while (lines.stream().anyMatch(l -> l.working)) {
                long left = (deadline - System.nanoTime()) / 1_000_000;
                if (left <= 0) {
                    Line stuck = lines.stream().filter(l -> l.working).findFirst().orElseThrow();
                    var e = new AssertionError(stuck.name + " is stuck");
                    if (stuck.thread != null) e.setStackTrace(stuck.thread.getStackTrace());
                    throw e;
                }
                lock.wait(left);
            }
            if (crash != null) throw new AssertionError(crash.toString(), crash);
        }
    }

    /** Every message in flight, in a fixed order. */
    List<Message> messages() {
        synchronized (lock) {
            return lines.stream().map(l -> l.waitingFor).filter(m -> m != null).toList();
        }
    }

    /** Hand a request to the server and wait for its answer, without passing
     *  the answer on. Returns the HTTP status. */
    int deliver(Message m, int serverPort) throws IOException {
        try (Socket server = new Socket(InetAddress.getLoopbackAddress(), serverPort)) {
            server.setSoTimeout(30_000);
            server.getOutputStream().write(m.request);
            m.answer = server.getInputStream().readAllBytes();
        }
        return Integer.parseInt(new String(m.answer, 9, 3, StandardCharsets.ISO_8859_1));
    }

    String answerText(Message m) {
        return new String(m.answer, StandardCharsets.UTF_8);
    }

    /** Let the player have the answer. */
    void answer(Message m) throws IOException {
        resume(m);
        m.client.getOutputStream().write(m.answer);
        m.client.close();
    }

    /** Break the player's connection. */
    void hangUp(Message m) {
        resume(m);
        hangUp(m.client);
    }

    private void resume(Message m) {
        synchronized (lock) {
            m.from.waitingFor = null;
            m.from.working = true;
        }
    }

    private static void hangUp(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // Gone either way.
        }
    }

    // ----- time -----

    long now() {
        synchronized (lock) {
            return now;
        }
    }

    /** When the next sleeping line wakes or request times out, or -1. */
    long nextEvent() {
        synchronized (lock) {
            return lines.stream()
                    .mapToLong(l -> l.waitingFor != null ? l.waitingFor.timesOutAt : l.wakesAt)
                    .filter(t -> t >= 0).min().orElse(-1);
        }
    }

    /** Move the clock. Lines whose sleep is over carry on at the next
     *  {@link #settle}. */
    void advanceTo(long time) {
        synchronized (lock) {
            now = Math.max(now, time);
        }
    }

    long nanoTime() {
        return now() * 1_000_000;
    }

    void sleep(long millis) throws InterruptedException {
        Line me = LINE.get();
        synchronized (lock) {
            checkAlive();
            me.wakesAt = now + millis;
            me.working = false;
            lock.notifyAll();
            while (!me.killed() && !me.working) lock.wait();
            checkAlive();
        }
    }

    /** Call after catching an exception, which may only mean that the game
     *  was killed. */
    void checkAlive() {
        synchronized (lock) {
            if (LINE.get().killed()) throw new Killed();
        }
    }

    private interface Task {
        void run() throws IOException;
    }

    private static Thread daemon(String name, Task task) {
        Thread t = new Thread(() -> {
            try {
                task.run();
            } catch (IOException closed) {
                // Expected when either side hangs up.
            }
        }, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    @Override
    public void close() throws IOException {
        for (Line l : lines) {
            l.kill();
            l.listener.close();
        }
    }
}
