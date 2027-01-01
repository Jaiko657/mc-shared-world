package com.sharedworld.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** A connection that goes quiet must fail, and a slow one must not. */
@Timeout(20)
class StallTest {

    private static final String HASH = "ab".repeat(32);
    private static final Duration STALL = Duration.ofMillis(800);

    private interface Server {
        void serve(Socket client) throws Exception;
    }

    private static void withServer(Server server, Consumer<SyncClient> test) throws IOException {
        try (ServerSocket listener = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread t = new Thread(() -> {
                try (Socket client = listener.accept()) {
                    server.serve(client);
                } catch (Exception closed) {
                    // The client gave up, as it should.
                }
            });
            t.setDaemon(true);
            t.start();
            test.accept(new SyncClient("http://127.0.0.1:" + listener.getLocalPort(), "", STALL));
        }
    }

    private static void writeHeader(Socket client, int length) throws IOException {
        client.getInputStream().read(new byte[8192]);
        client.getOutputStream().write(
                ("HTTP/1.1 200 OK\r\nContent-Length: " + length + "\r\n\r\n").getBytes());
        client.getOutputStream().flush();
    }

    private static void assertStalls(Executable call) {
        SyncException e = assertThrows(SyncException.class, call);
        assertInstanceOf(HttpTimeoutException.class, e.getCause());
        assertTrue(Retry.isTemporary(e), "a stall is worth retrying");
    }

    @Test
    void download_that_goes_quiet_fails() throws Exception {
        withServer(client -> {
            writeHeader(client, 1000);
            client.getOutputStream().write(new byte[100]);
            client.getOutputStream().flush();
            Thread.sleep(15_000);
        }, client -> assertStalls(() -> client.fetchObjects(List.of(HASH))));
    }

    @Test
    void slow_download_that_keeps_moving_finishes() throws Exception {
        withServer(client -> {
            writeHeader(client, 50);
            byte[] frame = new byte[50];
            Arrays.fill(frame, 0, 32, (byte) 0xab);
            frame[39] = 10;
            for (int i = 0; i < 50; i += 5) {
                Thread.sleep(200); // 2 s in all, well over the stall limit
                client.getOutputStream().write(frame, i, 5);
                client.getOutputStream().flush();
            }
        }, client -> assertEquals(10, client.fetchObjects(List.of(HASH)).get(HASH).length));
    }

    @Test
    void upload_nobody_reads_fails(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("big");
        Files.write(file, new byte[32 * 1024 * 1024]);
        withServer(client -> Thread.sleep(15_000),
                client -> assertStalls(() -> client.putObject(HASH, file)));
    }
}
