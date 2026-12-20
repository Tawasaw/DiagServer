package com.eclipse30618.ftc.diaglib.live;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * A stand-in for the camera's HTTP server on 127.0.0.1 (any free port), for socket tests of the tunnels: it
 * records each request's bytes up to the blank line, answers {@code 200} with {@link #BODY}, and closes.
 */
public final class FakeLimelight implements AutoCloseable {
    public static final String BODY = "hello from the limelight";
    private final ServerSocket server = new ServerSocket();
    private final LinkedBlockingQueue<byte[]> requests = new LinkedBlockingQueue<>();

    public FakeLimelight() throws IOException {
        server.bind(new InetSocketAddress("127.0.0.1", 0));
        Thread t = new Thread(() -> {
            try {
                while (true) {
                    try (Socket s = server.accept()) {
                        s.setSoTimeout(3000);
                        InputStream in = s.getInputStream();
                        ByteArrayOutputStream got = new ByteArrayOutputStream();
                        while (!new String(got.toByteArray(), StandardCharsets.ISO_8859_1).endsWith("\r\n\r\n")) {
                            int b = in.read();
                            if (b < 0) break;
                            got.write(b);
                        }
                        requests.add(got.toByteArray());
                        s.getOutputStream().write(("HTTP/1.0 200 OK\r\nContent-Length: " + BODY.length() + "\r\n\r\n"
                                + BODY).getBytes(StandardCharsets.ISO_8859_1));
                        s.getOutputStream().flush();
                    } catch (IOException e) {
                        if (server.isClosed()) return;
                    }
                }
            } catch (RuntimeException ignored) {
                // closed
            }
        }, "FakeLimelight");
        t.setDaemon(true);
        t.start();
    }

    public int port() { return server.getLocalPort(); }

    /** The next request's bytes as received, or null after {@code ms}. */
    public byte[] request(long ms) throws InterruptedException {
        return requests.poll(ms, TimeUnit.MILLISECONDS);
    }

    /**
     * Connects to {@code port}, sends {@code pieces} (with a pause between them) and reads until the end, or the
     * reply ends with {@link #BODY} (the tunnel, like before, doesn't close the client when the camera closes).
     */
    public static String get(int port, byte[][] pieces) throws IOException, InterruptedException {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(5000);
            for (byte[] p : pieces) {
                s.getOutputStream().write(p);
                s.getOutputStream().flush();
                if (pieces.length > 1) Thread.sleep(50);
            }
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            InputStream in = s.getInputStream();
            while ((n = in.read(buf)) >= 0) {
                b.write(buf, 0, n);
                if (new String(b.toByteArray(), StandardCharsets.ISO_8859_1).endsWith(BODY)) break;
            }
            return new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
        }
    }

    @Override public void close() throws IOException {
        server.close();
    }
}
