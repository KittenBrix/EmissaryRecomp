package net.brawlonline.emissary;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.RouteInfo;

import org.json.JSONException;
import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Settings' network check on Android (launcher/src/main/network_diagnostics.ts `runNetworkDiagnostics`): the public
 * address and NAT type from one UDP socket's mapping as two STUN servers on different machines see it (the same
 * toward both is a normal NAT, else symmetric), and whether the router answers UPnP (an SSDP search for an Internet
 * gateway) and NAT-PMP (its external address). CGNAT needs a traceroute, which an app cannot send: UNKNOWN.
 */
final class NetworkDiagnostics {
    private NetworkDiagnostics() {}

    private static final String[][] STUN = {{"stun.l.google.com", "19302"}, {"stun.cloudflare.com", "3478"}};
    private static final int TIMEOUT_MS = 1800;

    static JSONObject run(Context context) throws Exception {
        final ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            final Future<JSONObject> nat = pool.submit(NetworkDiagnostics::natType);
            final Future<String> upnp = pool.submit(() -> upnp() ? "PRESENT" : "ABSENT");
            final Future<String> pmp = pool.submit(() -> natPmp(gateway(context)) ? "PRESENT" : "ABSENT");
            final JSONObject result = nat.get(10, TimeUnit.SECONDS);
            final JSONObject portMapping = new JSONObject();
            portMapping.put("upnp", orFailed(upnp));
            portMapping.put("natpmp", orFailed(pmp));
            result.put("portMapping", portMapping);
            result.put("cgnat", "UNKNOWN");
            return result;
        } finally {
            pool.shutdownNow();
        }
    }

    private static String orFailed(Future<String> f) {
        try {
            return f.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            return "FAILED";
        }
    }

    private static JSONObject natType() throws JSONException {
        final JSONObject out = new JSONObject();
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(TIMEOUT_MS);
            final InetAddress ip1 = ipv4(STUN[0][0]);
            final InetAddress ip2 = ipv4(STUN[1][0]);
            final InetSocketAddress m1 = stun(socket, new InetSocketAddress(ip1, Integer.parseInt(STUN[0][1])));
            final InetSocketAddress m2 = stun(socket, new InetSocketAddress(ip2, Integer.parseInt(STUN[1][1])));
            out.put("address", m1.getAddress().getHostAddress());
            if (ip1.equals(ip2)) out.put("natType", "UNKNOWN");
            else out.put("natType", m1.equals(m2) ? "NORMAL" : "SYMMETRIC");
        } catch (Exception e) {
            out.put("address", "");
            out.put("natType", "FAILED");
        }
        return out;
    }

    private static InetAddress ipv4(String host) throws Exception {
        for (InetAddress a : InetAddress.getAllByName(host)) if (a instanceof Inet4Address) return a;
        throw new Exception("no IPv4 address for " + host);
    }

    /** A STUN binding request (RFC 5389); the XOR-MAPPED-ADDRESS (or MAPPED-ADDRESS) of the answer. */
    private static InetSocketAddress stun(DatagramSocket socket, InetSocketAddress server) throws Exception {
        final byte[] txn = new byte[12];
        new SecureRandom().nextBytes(txn);
        final ByteBuffer req = ByteBuffer.allocate(20);
        req.putShort((short) 0x0001).putShort((short) 0).putInt(0x2112A442).put(txn);
        for (int attempt = 0; attempt < 2; attempt++) {
            socket.send(new DatagramPacket(req.array(), 20, server));
            final byte[] buf = new byte[512];
            final DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
                socket.receive(p);
            } catch (SocketTimeoutException e) {
                continue;
            }
            final ByteBuffer r = ByteBuffer.wrap(buf, 0, p.getLength());
            if (r.getShort() != 0x0101) continue;
            final int length = r.getShort() & 0xffff;
            r.getInt();
            final byte[] id = new byte[12];
            r.get(id);
            if (!Arrays.equals(id, txn)) continue;
            final int end = 20 + Math.min(length, p.getLength() - 20);
            while (r.position() + 4 <= end) {
                final int type = r.getShort() & 0xffff;
                final int len = r.getShort() & 0xffff;
                final int next = r.position() + ((len + 3) & ~3);
                if ((type == 0x0020 || type == 0x0001) && len >= 8 && r.get(r.position() + 1) == 0x01) {
                    r.get();
                    r.get();
                    int port = r.getShort() & 0xffff;
                    final byte[] addr = new byte[4];
                    r.get(addr);
                    if (type == 0x0020) {
                        port ^= 0x2112;
                        final byte[] cookie = {0x21, 0x12, (byte) 0xA4, 0x42};
                        for (int i = 0; i < 4; i++) addr[i] ^= cookie[i];
                    }
                    return new InetSocketAddress(InetAddress.getByAddress(addr), port);
                }
                r.position(Math.min(next, end));
            }
        }
        throw new Exception("no STUN answer from " + server);
    }

    /** An SSDP search for an Internet gateway device: a router with UPnP answers it. */
    private static boolean upnp() throws Exception {
        final String search = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\n"
                + "ST: urn:schemas-upnp-org:device:InternetGatewayDevice:1\r\n\r\n";
        final byte[] data = search.getBytes(StandardCharsets.US_ASCII);
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(TIMEOUT_MS);
            socket.send(new DatagramPacket(data, data.length, InetAddress.getByName("239.255.255.250"), 1900));
            final byte[] buf = new byte[2048];
            final DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
                socket.receive(p);
                return new String(buf, 0, p.getLength(), StandardCharsets.US_ASCII).startsWith("HTTP/1.1 200");
            } catch (SocketTimeoutException e) {
                return false;
            }
        }
    }

    /** A NAT-PMP external address request (RFC 6886) to the gateway. */
    private static boolean natPmp(InetAddress gateway) throws Exception {
        if (gateway == null) return false;
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(TIMEOUT_MS);
            socket.send(new DatagramPacket(new byte[] {0, 0}, 2, gateway, 5351));
            final byte[] buf = new byte[16];
            final DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
                socket.receive(p);
                return p.getLength() >= 12 && buf[1] == (byte) 128 && buf[2] == 0 && buf[3] == 0;
            } catch (SocketTimeoutException e) {
                return false;
            }
        }
    }

    /** The default IPv4 gateway of the active network, or null (mobile data has none to ask). */
    private static InetAddress gateway(Context context) {
        final ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return null;
        final Network network = cm.getActiveNetwork();
        final LinkProperties lp = network == null ? null : cm.getLinkProperties(network);
        if (lp == null) return null;
        for (RouteInfo route : lp.getRoutes()) {
            final InetAddress gw = route.getGateway();
            if (route.isDefaultRoute() && gw instanceof Inet4Address && !gw.isAnyLocalAddress()) return gw;
        }
        return null;
    }
}
