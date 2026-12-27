package net.brawlonline.emissary;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Every https address in a test, answered from memory: a test never reaches the internet, whatever the app asks for.
 * An address nobody put here is a host that can't be found, as without a connection.
 */
final class FakeWeb {
    private FakeWeb() {}

    static final class Page {
        final byte[] body;
        int status = 200;
        String location;
        /** Answers this many times with a dropped connection first. */
        int drops;
        /** A drop comes after this many bytes. */
        int dropAfter;
        /** Answers a request for a part with the whole file, as some servers do. */
        boolean noRanges;

        Page(byte[] body) {
            this.body = body;
        }
    }

    private static final Map<String, Page> pages = new ConcurrentHashMap<>();
    /** "url" or "url first-last" for each request, in order. */
    static final List<String> asked = Collections.synchronizedList(new ArrayList<>());

    static {
        URL.setURLStreamHandlerFactory(protocol -> protocol.equals("https") ? new URLStreamHandler() {
            @Override
            protected URLConnection openConnection(URL url) {
                return new Connection(url);
            }
        } : null);
    }

    static void reset() {
        pages.clear();
        asked.clear();
    }

    static Page put(String url, byte[] body) {
        final Page page = new Page(body);
        pages.put(url, page);
        return page;
    }

    static Page put(String url, String body) {
        return put(url, body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    static void remove(String url) {
        pages.remove(url);
    }

    private static final class Connection extends HttpURLConnection {
        private Page page;
        private long first, last;
        private int answered;

        Connection(URL url) {
            super(url);
        }

        @Override
        public void connect() throws IOException {
            if (connected) return;
            final String range = getRequestProperty("Range");
            asked.add(url + (range == null ? "" : " " + range.substring("bytes=".length())));
            page = pages.get(url.toString());
            if (page == null) throw new UnknownHostException(url.getHost());
            connected = true;
            first = 0;
            last = page.body.length - 1;
            answered = page.status;
            if (range != null && page.status == 200 && !page.noRanges) {
                final String[] ends = range.substring("bytes=".length()).split("-", 2);
                first = Long.parseLong(ends[0]);
                if (!ends[1].isEmpty()) last = Math.min(last, Long.parseLong(ends[1]));
                answered = first >= page.body.length ? 416 : 206;
            }
        }

        @Override
        public int getResponseCode() throws IOException {
            connect();
            return answered;
        }

        @Override
        public String getHeaderField(String name) {
            if (name.equalsIgnoreCase("Location")) return page.location;
            if (name.equalsIgnoreCase("Content-Range")) return "bytes " + first + "-" + last + "/" + page.body.length;
            if (name.equalsIgnoreCase("Content-Length")) return String.valueOf(last - first + 1);
            return null;
        }

        @Override
        public long getContentLengthLong() {
            return last - first + 1;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            connect();
            if (answered >= 400) throw new IOException("HTTP " + answered);
            final ByteArrayInputStream all = new ByteArrayInputStream(page.body, (int) first, (int) (last - first + 1));
            synchronized (page) {
                if (page.drops <= 0) return all;
                page.drops--;
            }
            final int limit = page.dropAfter;
            return new InputStream() {
                private int sent;

                @Override
                public int read() throws IOException {
                    if (sent++ >= limit) throw new IOException("connection reset");
                    return all.read();
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    if (sent >= limit) throw new IOException("connection reset");
                    final int n = all.read(b, off, Math.min(len, limit - sent));
                    if (n > 0) sent += n;
                    return n;
                }
            };
        }

        @Override
        public void disconnect() {}

        @Override
        public boolean usingProxy() {
            return false;
        }
    }
}
