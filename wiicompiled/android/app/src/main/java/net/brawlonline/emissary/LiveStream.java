package net.brawlonline.emissary;

import android.util.Log;
import android.webkit.WebResourceResponse;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The live preview's picture ({@link PreviewEngine}; Dolphin's LiveView: motion JPEG on 127.0.0.1), for the page at its
 * own origin: "/live/&lt;port&gt;/&lt;id&gt;". Asked for directly, the page's WebView refuses it: the app allows no
 * unencrypted address.
 */
final class LiveStream {
    private LiveStream() {}

    static final String PATH = "/live/";
    private static final String TYPE = "multipart/x-mixed-replace";

    static WebResourceResponse open(String path) {
        try {
            if (PreviewEngine.state() != PreviewEngine.OPEN) throw new IOException("no preview runs");
            final String[] parts = path.substring(PATH.length()).split("/");
            return open(Integer.parseInt(parts[0]));
        } catch (IOException | RuntimeException e) {
            Log.w(LauncherActivity.TAG, "live view", e);
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null, null);
        }
    }

    private static WebResourceResponse open(int port) throws IOException {
        final Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), port), 2000);
            socket.setSoTimeout(5000);
            socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            final InputStream in = new BufferedInputStream(socket.getInputStream(), 1 << 16);
            final String type = contentType(in);
            if (!type.toLowerCase(Locale.ROOT).startsWith(TYPE)) throw new IOException("not a live view: " + type);
            // (A fighter being swapped in holds the picture: no time limit from here.)
            socket.setSoTimeout(0);
            final Map<String, String> headers = new HashMap<>();
            headers.put("Content-Type", type);  // with its boundary
            headers.put("Cache-Control", "no-store");
            return new WebResourceResponse(TYPE, null, 200, "OK", headers, new FilterInputStream(in) {
                @Override
                public void close() throws IOException {
                    socket.close();
                }
            });
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    /** The answer's header read to its end. */
    private static String contentType(InputStream in) throws IOException {
        final StringBuilder head = new StringBuilder();
        while (head.indexOf("\r\n\r\n") < 0) {
            final int b = in.read();
            if (b < 0 || head.length() > 8192) throw new IOException("no live view");
            head.append((char) b);
        }
        for (String line : head.toString().split("\r\n")) {
            if (line.toLowerCase(Locale.ROOT).startsWith("content-type:")) return line.substring(13).trim();
        }
        return "";
    }
}
