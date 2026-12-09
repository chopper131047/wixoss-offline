package offline.server;

import offline.common.OfflineConfig;
import offline.common.PacketUtil;
import offline.common.PacketUtil.ParsedPacket;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.nio.charset.StandardCharsets;

/**
 * Lightweight local UDP responder for Gateway (42001) and Rooms (42005)
 * so any stray heartbeat/logout/login calls while offline succeed cleanly without timing out.
 */
public final class GatewayServer {

    private DatagramSocket gatewaySocket;
    private DatagramSocket roomsSocket;
    private volatile boolean running = false;

    public void start() throws Exception {
        gatewaySocket = new DatagramSocket(OfflineConfig.PORT_GATEWAY);
        roomsSocket = new DatagramSocket(OfflineConfig.PORT_ROOMS);
        running = true;

        Thread gw = new Thread(() -> loop(gatewaySocket, "Gateway"), "OfflineServer-Gateway");
        gw.setDaemon(true);
        gw.start();

        Thread rm = new Thread(() -> loop(roomsSocket, "Rooms"), "OfflineServer-Rooms");
        rm.setDaemon(true);
        rm.start();
    }

    public void stop() {
        running = false;
        if (gatewaySocket != null) gatewaySocket.close();
        if (roomsSocket != null) roomsSocket.close();
    }

    private void loop(DatagramSocket sock, String name) {
        byte[] buf = new byte[2048];
        while (running) {
            try {
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                sock.receive(dp);
                String raw = new String(dp.getData(), 0, dp.getLength(), StandardCharsets.UTF_8);
                ParsedPacket pp = PacketUtil.parse(raw);
                if (pp == null) continue;

                String reply = null;
                if ("L".equals(pp.token)) {
                    String user = pp.argCount() >= 2 ? pp.arg(1) : "OfflinePlayer";
                    reply = PacketUtil.buildPacketArgs("LX", "!1", GameSession.HOST_KEY, user);
                } else if ("0".equals(pp.token)) {
                    String ts = pp.argCount() >= 2 ? pp.arg(1) : String.valueOf(System.currentTimeMillis());
                    reply = PacketUtil.buildPacketArgs("0X", ts, "2");
                } else if ("Q".equals(pp.token)) {
                    reply = PacketUtil.buildPacketArgs("QX", "!1");
                } else if ("LO".equals(pp.token)) {
                    reply = PacketUtil.buildPacketArgs("LOX", "!1");
                }

                if (reply != null) {
                    byte[] out = reply.getBytes(StandardCharsets.UTF_8);
                    sock.send(new DatagramPacket(out, out.length, dp.getAddress(), dp.getPort()));
                }
            } catch (Exception e) {
                if (running) System.err.println("[Offline" + name + "] error: " + e);
            }
        }
    }
}
