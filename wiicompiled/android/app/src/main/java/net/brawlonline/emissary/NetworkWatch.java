package net.brawlonline.emissary;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * The phone's network while the game runs (GameActivity, the ":game" process).
 *
 * <ul>
 * <li>Held on the network it started on. A match's peers and the matchmaking server know the phone by the address it
 * had then, so a move to another network ends the match whatever happens after. Android moves an app's traffic when it
 * picks another default network while the first is still connected: Samsung's "Switch to mobile data" on weak Wi-Fi,
 * Wi-Fi coming into range while on mobile data. Bound to its network (ConnectivityManager.bindProcessToNetwork), the
 * game's sockets stay where they are; only the game's process is bound (the launcher's HTTP is the main process's).
 * When that network is lost for good, the binding goes and the game follows Android's default again.</li>
 * <li>Logged: each change to the game's network or to Android's default (the transport, the addresses, a loss), one
 * line with the time in User/Logs/network.txt (in Download logs and bug reports), so a disconnect in a bug report can
 * be told from a network change on the phone.</li>
 * </ul>
 *
 * No polling: Android calls back on its own thread only when something changes.
 */
final class NetworkWatch {
    private static final String TAG = "NetworkWatch";
    private static final long MAX_BYTES = 128 << 10;

    private static ConnectivityManager cm;
    private static File file;
    private static volatile Network held;
    private static ConnectivityManager.NetworkCallback heldCallback;
    private static ConnectivityManager.NetworkCallback defaultCallback;

    private NetworkWatch() {}

    static synchronized void start(Context context) {
        if (cm != null) return;
        final Context c = context.getApplicationContext();
        try {
            cm = c.getSystemService(ConnectivityManager.class);
            if (cm == null) return;
            file = new File(new File(Online.userDir(c), "Logs"), "network.txt");
            //noinspection ResultOfMethodCallIgnored
            file.getParentFile().mkdirs();
            if (file.length() > MAX_BYTES) //noinspection ResultOfMethodCallIgnored
                file.delete();
            final Network start = cm.getActiveNetwork();
            log("--- game started on " + describe(start));
            if (start != null) hold(start);
            defaultCallback = new ConnectivityManager.NetworkCallback() {
                private Network last = start;

                @Override
                public void onAvailable(Network network) {
                    if (network.equals(last)) return;
                    last = network;
                    final Network bound = held;
                    log("Android's default network is now " + describe(network)
                            + (bound != null && !bound.equals(network) ? "; the game stays on " + describe(bound) : ""));
                }

                @Override
                public void onLost(Network network) {
                    if (network.equals(last)) {
                        last = null;
                        log("Android has no default network (lost " + network + ")");
                    }
                }
            };
            cm.registerDefaultNetworkCallback(defaultCallback);
        } catch (RuntimeException e) {
            Log.w(TAG, "not watching the network: " + e);
        }
    }

    /** The game's sockets stay on `network` until it is lost. */
    private static void hold(Network network) {
        if (!cm.bindProcessToNetwork(network)) {
            log("could not hold the game on " + network + ": it follows Android's default network");
            return;
        }
        held = network;
        log("the game is held on " + describe(network));
        heldCallback = new ConnectivityManager.NetworkCallback() {
            private String addresses = addresses(cm.getLinkProperties(network));

            @Override
            public void onLinkPropertiesChanged(Network n, LinkProperties lp) {
                if (!n.equals(network)) return;
                final String now = addresses(lp);
                if (!now.equals(addresses)) {
                    log("the game's network changed address: " + addresses + " -> " + now);
                    addresses = now;
                }
            }

            @Override
            public void onLost(Network n) {
                if (!n.equals(network)) return;
                synchronized (NetworkWatch.class) {
                    if (held != null && held.equals(network)) {
                        cm.bindProcessToNetwork(null);
                        held = null;
                    }
                }
                log("the game's network " + n + " was lost: the game follows Android's default ("
                        + describe(cm.getActiveNetwork()) + ")");
            }
        };
        // A request for that one network: its changes and its loss, whatever Android's default is.
        final NetworkRequest any = new NetworkRequest.Builder()
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build();
        cm.registerNetworkCallback(any, heldCallback);
    }

    static synchronized void stop() {
        if (cm == null) return;
        try {
            if (defaultCallback != null) cm.unregisterNetworkCallback(defaultCallback);
            if (heldCallback != null) cm.unregisterNetworkCallback(heldCallback);
            if (held != null) cm.bindProcessToNetwork(null);
            log("--- game ended");
        } catch (RuntimeException e) {
            Log.w(TAG, "stop: " + e);
        }
        held = null;
        heldCallback = null;
        defaultCallback = null;
        cm = null;
    }

    private static String describe(Network network) {
        if (network == null) return "no network";
        final NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        final List<String> kinds = new ArrayList<>();
        if (caps != null) {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) kinds.add("Wi-Fi");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) kinds.add("mobile data");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) kinds.add("Ethernet");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) kinds.add("VPN");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) kinds.add("Bluetooth");
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) kinds.add("not validated");
        }
        return (kinds.isEmpty() ? "network" : String.join(" ", kinds)) + " " + network + " "
                + addresses(cm.getLinkProperties(network));
    }

    /** The network's addresses, as kinds only: whether it has IPv4 and IPv6 (no address goes into the log). */
    private static String addresses(LinkProperties lp) {
        if (lp == null) return "(no addresses)";
        int v4 = 0, v6 = 0;
        for (LinkAddress a : lp.getLinkAddresses()) {
            if (a.getAddress() instanceof java.net.Inet4Address) v4++;
            else if (!a.getAddress().isLinkLocalAddress()) v6++;
        }
        return "(" + (lp.getInterfaceName() != null ? lp.getInterfaceName() + ", " : "") + v4 + " IPv4, " + v6
                + " IPv6, addresses " + Integer.toHexString(lp.getLinkAddresses().hashCode()) + ")";
    }

    private static synchronized void log(String line) {
        Log.i(TAG, line);
        if (file == null) return;
        final String stamped = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date()) + " " + line + "\n";
        try (FileOutputStream out = new FileOutputStream(file, true)) {
            out.write(stamped.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }
}
