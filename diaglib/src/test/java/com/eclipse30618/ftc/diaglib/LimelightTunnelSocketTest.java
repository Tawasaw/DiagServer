package com.eclipse30618.ftc.diaglib;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertTrue;

import com.eclipse30618.ftc.diaglib.live.FakeLimelight;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

/**
 * A tunnel with a port of its own (5801, 5802, 5805, 5807 on the robot) over real sockets on 127.0.0.1, to a
 * {@link FakeLimelight}. Needs local sockets: skip it where they are blocked (SKIP=...SocketTest).
 */
public final class LimelightTunnelSocketTest {
    @Test public void aTunnelOfItsOwnRelaysBothWays() throws Exception {
        try (FakeLimelight camera = new FakeLimelight()) {
            LimelightTunnel tunnel = new LimelightTunnel("127.0.0.1", 0, "127.0.0.1", camera.port());
            try {
                tunnel.start();
                long until = System.currentTimeMillis() + 3000;
                while (tunnel.localPort() <= 0 && System.currentTimeMillis() < until) Thread.sleep(10);
                assertTrue(tunnel.localPort() > 0);
                byte[] request = "GET /stream.mjpg HTTP/1.1\r\nHost: robot\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);
                String reply = FakeLimelight.get(tunnel.localPort(), new byte[][] {request});
                assertTrue(reply, reply.endsWith(FakeLimelight.BODY));
                assertArrayEquals(request, camera.request(2000));
            } finally {
                tunnel.close();
            }
        }
    }
}
