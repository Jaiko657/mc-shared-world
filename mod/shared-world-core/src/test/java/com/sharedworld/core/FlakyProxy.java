package com.sharedworld.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.IntSupplier;
import java.util.regex.Pattern;

/**
 * Sits between the client and a sync server and breaks chosen requests. One
 * request per connection; understands just enough HTTP/1.1 for that.
 */
public final class FlakyProxy implements AutoCloseable {

    public enum Fault {
        NONE,
        /** Hang up without passing the request on. */
        DROP_REQUEST,
        /** Pass the request on and wait for the answer, then hang up. */
        DROP_REPLY
    }

    /** Decides what happens to a request, given its first line. */
    public interface Rule {
        Fault faultFor(String requestLine);
    }

    private final ServerSocket listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    private final List<Socket> open = new CopyOnWriteArrayList<>();
    private final IntSupplier serverPort;
    private final Rule rule;

    public FlakyProxy(int serverPort, Rule rule) throws IOException {
        this(() -> serverPort, rule);
    }

    /** For a server that restarts on another port. */
    public FlakyProxy(IntSupplier serverPort, Rule rule) throws IOException {
        this.serverPort = serverPort;
        this.rule = rule;
        daemon(() -> {
            while (true) {
                Socket client = listener.accept();
                open.add(client);
                daemon(() -> handle(client));
            }
        });
    }

    public String url() {
        return "http://127.0.0.1:" + listener.getLocalPort();
    }

    private void handle(Socket client) throws IOException {
        InputStream in = client.getInputStream();
        String head = readHead(in);
        Fault fault = rule.faultFor(head.substring(0, head.indexOf('\r')));
        if (fault == Fault.DROP_REQUEST) {
            client.close();
            return;
        }
        try (Socket server = new Socket(InetAddress.getLoopbackAddress(), serverPort.getAsInt())) {
            open.add(server);
            OutputStream out = server.getOutputStream();
            // One request per connection, and no HTTP/2 upgrade.
            String forwarded = head
                    .replaceAll("(?im)^(connection|upgrade|http2-settings):.*\r\n", "")
                    .replaceFirst("\r\n\r\n$", "\r\nConnection: close\r\n\r\n");
            out.write(forwarded.getBytes(StandardCharsets.ISO_8859_1));
            if (head.toLowerCase().contains("transfer-encoding: chunked")) {
                copyChunked(in, out);
            } else {
                var length = Pattern.compile("(?i)content-length: (\\d+)").matcher(head);
                if (length.find()) out.write(in.readNBytes(Integer.parseInt(length.group(1))));
            }
            out.flush();
            byte[] reply = server.getInputStream().readAllBytes();
            if (fault == Fault.NONE) client.getOutputStream().write(reply);
            client.close();
        }
    }

    static String readHead(InputStream in) throws IOException {
        var head = new ByteArrayOutputStream();
        int last4 = 0;
        while (last4 != 0x0d0a0d0a) {
            int b = in.read();
            if (b < 0) throw new IOException("closed");
            head.write(b);
            last4 = last4 << 8 | b;
        }
        return head.toString(StandardCharsets.ISO_8859_1);
    }

    static void copyChunked(InputStream in, OutputStream out) throws IOException {
        while (true) {
            var line = new StringBuilder();
            while (line.indexOf("\r\n") < 0) {
                int b = in.read();
                if (b < 0) throw new IOException("closed");
                line.append((char) b);
            }
            int size = Integer.parseInt(line.toString().trim(), 16);
            out.write(line.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.write(in.readNBytes(size + 2));
            if (size == 0) return;
        }
    }

    private interface Task {
        void run() throws IOException;
    }

    private static void daemon(Task task) {
        Thread t = new Thread(() -> {
            try {
                task.run();
            } catch (IOException closed) {
                // Expected when either side hangs up.
            }
        }, "flaky-proxy");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void close() throws IOException {
        listener.close();
        for (Socket s : open) s.close();
    }
}
