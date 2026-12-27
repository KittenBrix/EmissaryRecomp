package net.brawlonline.emissary;

import android.content.Context;
import android.os.StatFs;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * The built-in games' SD cards (brawlonline.net launcher/src/dolphin/games), made here rather than in the launcher
 * page: a card is up to 8 GB, and the page reaches files only through the bridge, in base64. The page runs the
 * desktop's store itself (catalog, records, saves, launcher files) and hands this the byte work:
 * <ul>
 * <li>{@code android:cardAssemble}: pack.ts assembleCard. The card from our store's pack, by its index (card.index),
 * or from the makers' plain card file ({@code plain}); what the file already holds right is kept.</li>
 * <li>{@code android:cardAssembleFiles}: card_files.ts assembleFromFiles. The card from its list of files
 * (card.files): pieces kept, copied from the cards here (an older release), or fetched.</li>
 * <li>{@code android:cardFromZip}: games.ts fromSource. The launcher file and the card out of the makers' zip, by
 * Range requests (only those two entries are downloaded); the card's packed bytes go to {@code <card>.packed} first,
 * which a later try goes on from, then are unpacked, and the card is checked chunk by chunk against the index.</li>
 * <li>{@code android:copyFile}, {@code android:freeBytes}, and {@code android:onlinePlugin} (the APK's plugin, as
 * files the page's sd_card.ts loadPlugin reads).</li>
 * </ul>
 * The formats are tools/games/games.py's; every chunk and piece is checked against its hash before it is written.
 * Progress goes to the page as {@code android:cardProgress} {job, phase, done, total}; {@code android:cardCancel}
 * {job} stops a job (its file stays, for the next try to go on from).
 */
final class GameCards {
    private GameCards() {}

    private static final String TAG = "GameCards";
    static final int CHUNK = 64 * 1024;
    private static final int HASH = 16;
    private static final int PARALLEL = 4;
    private static final int MAX_RUN = 4 * 1024 * 1024;
    private static final int MAX_GAP = 16 * 1024;
    private static final int STALL_MS = 20_000;
    private static final long STORED = 0x8000_0000L;
    private static final Map<String, AtomicBoolean> cancels = new ConcurrentHashMap<>();

    static void register(LauncherBridge bridge) {
        final Context c = bridge.context();
        bridge.handle("android:cardAssemble", p -> {
            final Job job = new Job(bridge, p.getString("job"));
            try {
                return assembleCard(c, p, job);
            } finally {
                cancels.remove(job.id);
            }
        });
        bridge.handle("android:cardAssembleFiles", p -> {
            final Job job = new Job(bridge, p.getString("job"));
            try {
                return assembleFromFiles(c, p, job);
            } finally {
                cancels.remove(job.id);
            }
        });
        bridge.handle("android:cardFromZip", p -> {
            final Job job = new Job(bridge, p.getString("job"));
            try {
                return cardFromZip(c, p, job);
            } finally {
                cancels.remove(job.id);
            }
        });
        bridge.handle("android:cardCancel", p -> {
            final AtomicBoolean flag = cancels.get(p.optString("job"));
            if (flag != null) flag.set(true);
            return true;
        });
        bridge.handle("android:copyFile", p -> {
            final Job job = new Job(bridge, p.optString("job", "copy"));
            try {
                return copyFile(LauncherFiles.inside(c, p.getString("from")), LauncherFiles.inside(c, p.getString("to")), job);
            } finally {
                cancels.remove(job.id);
            }
        });
        bridge.handle("android:freeBytes", p -> {
            File dir = LauncherFiles.inside(c, p.getString("path"));
            while (dir != null && !dir.exists()) dir = dir.getParentFile();
            return dir == null ? JSONObject.NULL : new StatFs(dir.getPath()).getAvailableBytes();
        });
        bridge.handle("android:onlinePlugin", p -> onlinePlugin(c));
    }

    // --- jobs ------------------------------------------------------------------------------------------------------

    /** A running job: its progress to the page (a few times a second, and each phase's end), and its cancel. */
    private static final class Job {
        final LauncherBridge bridge;
        final String id;
        /** The player's cancel. */
        final AtomicBoolean cancelled = new AtomicBoolean();
        /** A parallel worker failed: the others stop. */
        final AtomicBoolean stop = new AtomicBoolean();
        private long lastEmit;

        Job(LauncherBridge bridge, String id) {
            this.bridge = bridge;
            this.id = id;
            cancels.put(id, cancelled);
        }

        void check() throws InterruptedIOException {
            if (cancelled.get() || stop.get()) throw new InterruptedIOException("cancelled");
        }

        boolean stopped() {
            return cancelled.get() || stop.get();
        }

        synchronized void progress(String phase, long done, long total) {
            final long now = System.currentTimeMillis();
            if (done < total && now - lastEmit < 250) return;
            lastEmit = now;
            try {
                bridge.emit("android:cardProgress", new JSONObject().put("job", id).put("phase", phase)
                        .put("done", Math.min(done, total)).put("total", total));
            } catch (JSONException ignored) {
                // (only put)
            }
        }
    }

    // --- pack.ts: the card by its chunks ----------------------------------------------------------------------------

    private static final class Index {
        long cardBytes;
        int chunks;
        byte[] hashes;
        long[] lengths;
        long[] offsets;

        int size(int i) {
            return (int) Math.min(CHUNK, cardBytes - (long) i * CHUNK);
        }
    }

    private static Index parseIndex(byte[] file) throws IOException {
        final ByteBuffer d = ByteBuffer.wrap(inflate(file, false, 512L * 1024 * 1024)).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        if (d.remaining() < 24 || !"BOGI".equals(new String(d.array(), 0, 4, StandardCharsets.ISO_8859_1))) {
            throw new IOException("The game's file list is not one this app reads.");
        }
        if (d.getInt(4) != 1 || d.getInt(8) != CHUNK) {
            throw new IOException("The game's file list is newer than this app. Update the app.");
        }
        final Index x = new Index();
        x.cardBytes = d.getLong(12);
        x.chunks = d.getInt(20);
        if (x.cardBytes <= 0 || x.chunks != (int) ((x.cardBytes + CHUNK - 1) / CHUNK)
                || d.capacity() != 24 + (long) x.chunks * 28) {
            throw new IOException("The game's file list is damaged.");
        }
        x.hashes = new byte[x.chunks * HASH];
        x.lengths = new long[x.chunks];
        x.offsets = new long[x.chunks];
        for (int i = 0; i < x.chunks; i++) {
            final int at = 24 + i * 28;
            System.arraycopy(d.array(), at, x.hashes, i * HASH, HASH);
            x.lengths[i] = d.getInt(at + 16) & 0xffff_ffffL;
            x.offsets[i] = d.getLong(at + 20);
        }
        return x;
    }

    /** pack.ts plainCardIndex: each chunk where it is on the card, as it is. */
    private static void plain(Index x) {
        for (int i = 0; i < x.chunks; i++) {
            x.lengths[i] = x.lengths[i] == 0 ? 0 : (x.size(i) | STORED);
            x.offsets[i] = (long) i * CHUNK;
        }
    }

    private static final class Piece {
        long offset;
        int length;
        boolean stored;
        final List<Integer> targets = new ArrayList<>();
    }

    private static final class Run {
        long first, last;
        final List<Piece> pieces = new ArrayList<>();
    }

    private static JSONObject assembleCard(Context c, JSONObject p, Job job) throws Exception {
        final File file = LauncherFiles.inside(c, p.getString("file"));
        final JSONObject indexRef = p.getJSONObject("index");
        final byte[] indexFile = fetch(job, url(indexRef.getString("url")), 0, indexRef.getLong("bytes") - 1);
        if (!sha256Hex(indexFile).equals(indexRef.getString("sha256"))) {
            throw new IOException("The game's file list is not what the list of games says.");
        }
        final Index x = parseIndex(indexFile);
        if (x.cardBytes != p.getLong("cardBytes")) throw new IOException("The game's file list is not what the list of games says.");
        if (p.optBoolean("plain")) plain(x);
        final JSONArray partsJson = p.getJSONArray("parts");
        final String[] partUrls = new String[partsJson.length()];
        final long[] partBytes = new long[partsJson.length()];
        long packBytes = 0;
        for (int i = 0; i < partUrls.length; i++) {
            partUrls[i] = url(partsJson.getJSONObject(i).getString("url"));
            partBytes[i] = partsJson.getJSONObject(i).getLong("bytes");
            packBytes += partBytes[i];
        }
        //noinspection ResultOfMethodCallIgnored
        file.getParentFile().mkdirs();
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw"); FileChannel ch = raf.getChannel()) {
            if (raf.length() != x.cardBytes) raf.setLength(x.cardBytes);
            final List<Integer> wanted = new ArrayList<>();
            final List<Integer> zeros = new ArrayList<>();
            int kept = 0;
            final byte[] buffer = new byte[64 * CHUNK];
            final MessageDigest md = sha256();
            for (int i = 0; i < x.chunks; i += 64) {
                job.check();
                final int count = Math.min(64, x.chunks - i);
                final int want = (int) Math.min(buffer.length, x.cardBytes - (long) i * CHUNK);
                readFully(ch, buffer, want, (long) i * CHUNK);
                for (int k = 0; k < count; k++) {
                    final int n = i + k;
                    if (Arrays.equals(chunkHash(md, buffer, k * CHUNK, x.size(n)), Arrays.copyOfRange(x.hashes, n * HASH, n * HASH + HASH))) {
                        kept++;
                    } else if (x.lengths[n] == 0) {
                        zeros.add(n);
                    } else {
                        wanted.add(n);
                    }
                }
                job.progress("check", Math.min(x.cardBytes, (long) (i + count) * CHUNK), x.cardBytes);
            }
            for (int n : zeros) ch.write(ByteBuffer.wrap(new byte[x.size(n)]), (long) n * CHUNK);
            // planRuns: one request per stretch of the pack.
            final Map<Long, Piece> byOffset = new HashMap<>();
            for (int n : wanted) {
                Piece piece = byOffset.get(x.offsets[n]);
                if (piece == null) {
                    piece = new Piece();
                    piece.offset = x.offsets[n];
                    piece.length = (int) (x.lengths[n] & ~STORED);
                    piece.stored = (x.lengths[n] & STORED) != 0;
                    byOffset.put(piece.offset, piece);
                }
                piece.targets.add(n);
            }
            final List<Piece> pieces = new ArrayList<>(byOffset.values());
            pieces.sort((a, b) -> Long.compare(a.offset, b.offset));
            final List<Run> runs = new ArrayList<>();
            for (Piece piece : pieces) {
                final Run run = runs.isEmpty() ? null : runs.get(runs.size() - 1);
                final long end = piece.offset + piece.length - 1;
                if (run != null && piece.offset - run.last - 1 <= MAX_GAP && end - run.first + 1 <= MAX_RUN) {
                    run.last = end;
                    run.pieces.add(piece);
                } else {
                    final Run r = new Run();
                    r.first = piece.offset;
                    r.last = end;
                    r.pieces.add(piece);
                    runs.add(r);
                }
            }
            long total = 0;
            for (Run r : runs) total += r.last - r.first + 1;
            final long totalBytes = total;
            final AtomicLong done = new AtomicLong();
            final AtomicInteger next = new AtomicInteger();
            final long packTotal = packBytes;
            job.progress("download", 0, totalBytes);
            parallel(job, runs.size(), () -> {
                final MessageDigest wmd = sha256();
                for (int k; (k = next.getAndIncrement()) < runs.size(); ) {
                    job.check();
                    final Run run = runs.get(k);
                    if (run.last >= packTotal) throw new IOException("The game's file list does not match its files on the download server.");
                    final byte[] data = fetchPack(job, partUrls, partBytes, run.first, run.last);
                    for (Piece piece : run.pieces) {
                        final int at = (int) (piece.offset - run.first);
                        final byte[] chunk = piece.stored ? Arrays.copyOfRange(data, at, at + piece.length)
                                : inflateRaw(data, at, piece.length, CHUNK);
                        for (int target : piece.targets) {
                            if (chunk.length != x.size(target) || !Arrays.equals(chunkHash(wmd, chunk, 0, chunk.length),
                                    Arrays.copyOfRange(x.hashes, target * HASH, target * HASH + HASH))) {
                                throw new IOException("A part of the download is not what it should be.");
                            }
                            writeFully(ch, chunk, chunk.length, (long) target * CHUNK);
                        }
                    }
                    job.progress("download", done.addAndGet(run.last - run.first + 1), totalBytes);
                }
                return null;
            });
            ch.force(true);
            return new JSONObject().put("fetchedBytes", totalBytes).put("keptChunks", kept)
                    .put("writtenChunks", wanted.size() + zeros.size());
        }
    }

    // --- games.ts fromSource: the makers' zip --------------------------------------------------------------------

    private static final class ZipItem {
        String name;
        int method;
        long compressed, size, offset;
    }

    private static int u16(byte[] b, int at) {
        return (b[at] & 0xff) | (b[at + 1] & 0xff) << 8;
    }

    private static long u32(byte[] b, int at) {
        return u16(b, at) | (long) u16(b, at + 2) << 16;
    }

    private static long u64(byte[] b, int at) {
        return u32(b, at) | u32(b, at + 4) << 32;
    }

    /** remote_zip.ts openRemoteZip: the zip's entries, from its end record and file list (zip64 too). */
    private static Map<String, ZipItem> zipEntries(Job job, String url, long total, String where) throws IOException {
        final String damaged = "The download at " + where + " is not a zip this app reads.";
        final int tailBytes = (int) Math.min(total, 22 + 65535 + 20);
        final byte[] tail = fetch(job, url, total - tailBytes, total - 1);
        int end = -1;
        for (int i = tail.length - 22; i >= 0; i--) {
            if (u32(tail, i) == 0x06054b50L) {
                end = i;
                break;
            }
        }
        if (end < 0) throw new IOException(damaged);
        long count = u16(tail, end + 10);
        long dirBytes = u32(tail, end + 12);
        long dirOffset = u32(tail, end + 16);
        if (count == 0xffff || dirBytes == 0xffff_ffffL || dirOffset == 0xffff_ffffL) {
            if (end < 20 || u32(tail, end - 20) != 0x07064b50L) throw new IOException(damaged);
            final long at = u64(tail, end - 20 + 8);
            final byte[] end64 = fetch(job, url, at, at + 55);
            if (u32(end64, 0) != 0x06064b50L) throw new IOException(damaged);
            count = u64(end64, 32);
            dirBytes = u64(end64, 40);
            dirOffset = u64(end64, 48);
        }
        if (dirBytes > 64L * 1024 * 1024 || dirOffset + dirBytes > total) throw new IOException(damaged);
        final byte[] dir = fetch(job, url, dirOffset, dirOffset + dirBytes - 1);
        final Map<String, ZipItem> items = new HashMap<>();
        int at = 0;
        for (long i = 0; i < count; i++) {
            if (at + 46 > dir.length || u32(dir, at) != 0x02014b50L) throw new IOException(damaged);
            final ZipItem e = new ZipItem();
            e.method = u16(dir, at + 10);
            e.compressed = u32(dir, at + 20);
            e.size = u32(dir, at + 24);
            final int nameLength = u16(dir, at + 28), extraLength = u16(dir, at + 30), commentLength = u16(dir, at + 32);
            e.offset = u32(dir, at + 42);
            if (at + 46 + nameLength + extraLength + commentLength > dir.length) throw new IOException(damaged);
            e.name = new String(dir, at + 46, nameLength, StandardCharsets.UTF_8);
            // zip64: the sizes and offset that did not fit, in this order.
            for (int x = at + 46 + nameLength; x + 4 <= at + 46 + nameLength + extraLength; ) {
                final int id = u16(dir, x), length = u16(dir, x + 2);
                if (id == 1) {
                    int field = x + 4;
                    final int fieldsEnd = x + 4 + length;
                    if (e.size == 0xffff_ffffL && field + 8 <= fieldsEnd) { e.size = u64(dir, field); field += 8; }
                    if (e.compressed == 0xffff_ffffL && field + 8 <= fieldsEnd) { e.compressed = u64(dir, field); field += 8; }
                    if (e.offset == 0xffff_ffffL && field + 8 <= fieldsEnd) e.offset = u64(dir, field);
                    break;
                }
                x += 4 + length;
            }
            items.put(e.name, e);
            at += 46 + nameLength + extraLength + commentLength;
        }
        return items;
    }

    /** Where an entry's packed bytes start: past its local header. */
    private static long zipDataStart(Job job, String url, ZipItem e, String where) throws IOException {
        final byte[] header = fetch(job, url, e.offset, e.offset + 29);
        if (u32(header, 0) != 0x04034b50L) throw new IOException("The download at " + where + " is damaged at " + e.name + ".");
        return e.offset + 30 + u16(header, 26) + u16(header, 28);
    }

    /** The whole length of the file at url, from a one-byte request's Content-Range. */
    private static long remoteLength(Job job, String url) throws IOException {
        for (int attempt = 0; ; attempt++) {
            job.check();
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(STALL_MS);
                conn.setReadTimeout(STALL_MS);
                conn.setRequestProperty("Range", "bytes=0-0");
                conn.setRequestProperty("User-Agent", "BrawlOnline-Android");
                conn.setRequestProperty("Accept-Encoding", "identity");
                final int status = conn.getResponseCode();
                if (status != 206) throw new IOException("The download server answered " + status + ".");
                final String range = conn.getHeaderField("Content-Range");
                final int slash = range == null ? -1 : range.lastIndexOf('/');
                if (slash < 0) throw new IOException("The download server did not say how long the file is.");
                return Long.parseLong(range.substring(slash + 1).trim());
            } catch (IOException | NumberFormatException e) {
                if (job.stopped()) throw new InterruptedIOException("cancelled");
                if (attempt >= 5) throw e instanceof IOException ? (IOException) e : new IOException(e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
            try {
                Thread.sleep(Math.min(15_000L, 500L << attempt));
            } catch (InterruptedException e) {
                throw new InterruptedIOException("cancelled");
            }
        }
    }

    /**
     * Bytes first..last of url appended to `out`, from where `out` ends (remote_zip.ts extractLargeEntry's first
     * step). A request that stops is asked again from there, as long as each try gets further.
     */
    private static void downloadTo(Job job, String url, long first, long last, File out) throws IOException {
        final long want = last - first + 1;
        IOException lastError = null;
        for (int failures = 0; failures < 8; ) {
            job.check();
            final long have = out.length();
            if (have >= want) return;
            job.progress("download", have, want);
            HttpURLConnection conn = null;
            long got = 0;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(STALL_MS);
                conn.setReadTimeout(STALL_MS);
                conn.setRequestProperty("Range", "bytes=" + (first + have) + "-" + last);
                conn.setRequestProperty("User-Agent", "BrawlOnline-Android");
                conn.setRequestProperty("Accept-Encoding", "identity");
                final int status = conn.getResponseCode();
                if (status != 206) throw new IOException("The download server answered " + status + ".");
                final String range = conn.getHeaderField("Content-Range");
                if (range == null || !range.startsWith("bytes " + (first + have) + "-")) {
                    throw new IOException("The download server sent another part of the file.");
                }
                final byte[] buf = new byte[1 << 18];
                try (InputStream in = conn.getInputStream();
                     java.io.FileOutputStream o = new java.io.FileOutputStream(out, true)) {
                    for (int n; have + got < want && (n = in.read(buf, 0, (int) Math.min(buf.length, want - have - got))) > 0; ) {
                        o.write(buf, 0, n);
                        got += n;
                        job.progress("download", have + got, want);
                        if (job.stopped()) throw new InterruptedIOException("cancelled");
                    }
                }
                if (have + got < want) throw new IOException("The download stopped on the way.");
                return;
            } catch (InterruptedIOException e) {
                if (job.stopped()) throw e;
                lastError = new IOException("The download server sent nothing for " + STALL_MS / 1000 + " s.");
            } catch (IOException e) {
                if (job.stopped()) throw new InterruptedIOException("cancelled");
                lastError = e;
            } finally {
                if (conn != null) conn.disconnect();
            }
            // A try that got further starts the count again.
            failures = got > 0 ? 0 : failures + 1;
            Log.w(TAG, "download of " + url + " stopped at " + out.length() + " of " + want + ": " + lastError);
            try {
                Thread.sleep(Math.min(15_000L, 500L << failures));
            } catch (InterruptedException e) {
                throw new InterruptedIOException("cancelled");
            }
        }
        throw lastError;
    }

    /** The chunks of `file` that are not the index's (cardMatches: nothing is fetched). */
    private static int cardMismatches(Index x, File file, Job job) throws IOException {
        if (!file.isFile() || file.length() != x.cardBytes) return x.chunks;
        int bad = 0;
        try (RandomAccessFile raf = new RandomAccessFile(file, "r"); FileChannel ch = raf.getChannel()) {
            final byte[] buffer = new byte[64 * CHUNK];
            final MessageDigest md = sha256();
            for (int i = 0; i < x.chunks; i += 64) {
                job.check();
                final int count = Math.min(64, x.chunks - i);
                readFully(ch, buffer, (int) Math.min(buffer.length, x.cardBytes - (long) i * CHUNK), (long) i * CHUNK);
                for (int k = 0; k < count; k++) {
                    final int n = i + k;
                    if (!Arrays.equals(chunkHash(md, buffer, k * CHUNK, x.size(n)), Arrays.copyOfRange(x.hashes, n * HASH, n * HASH + HASH))) bad++;
                }
                job.progress("check", Math.min(x.cardBytes, (long) (i + count) * CHUNK), x.cardBytes);
            }
        }
        return bad;
    }

    private static String sha256File(File f) throws IOException {
        if (!f.isFile()) return null;
        final MessageDigest md = sha256();
        try (InputStream in = new java.io.FileInputStream(f)) {
            final byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
        }
        return hex(md.digest());
    }

    private static JSONObject cardFromZip(Context c, JSONObject p, Job job) throws Exception {
        final String zipUrl = url(p.getString("url"));
        final String where = new URL(zipUrl).getHost();
        final String notIt = "The download at " + where + " is not the one the list of games names.";
        final File card = LauncherFiles.inside(c, p.getString("file"));
        final File packed = new File(card.getPath() + ".packed");
        final File launcher = LauncherFiles.inside(c, p.getString("launcherFile"));
        final long cardBytes = p.getLong("cardBytes");
        final JSONObject indexRef = p.getJSONObject("index");
        final byte[] indexFile = fetch(job, url(indexRef.getString("url")), 0, indexRef.getLong("bytes") - 1);
        if (!sha256Hex(indexFile).equals(indexRef.getString("sha256"))) {
            throw new IOException("The game's file list is not what the list of games says.");
        }
        final Index x = parseIndex(indexFile);
        if (x.cardBytes != cardBytes) throw new IOException("The game's file list is not what the list of games says.");

        if (remoteLength(job, zipUrl) != p.getLong("zipBytes")) {
            throw new IOException("The download at " + where + " has changed since the list of games was written.");
        }
        final Map<String, ZipItem> items = zipEntries(job, zipUrl, p.getLong("zipBytes"), where);
        final ZipItem le = items.get(p.getString("launcherEntry"));
        final ZipItem ce = items.get(p.getString("cardEntry"));
        if (le == null || ce == null || le.size != p.getLong("launcherBytes") || ce.size != cardBytes) {
            throw new IOException(notIt);
        }
        for (ZipItem e : new ZipItem[] {le, ce}) {
            if (e.method != 0 && e.method != 8) {
                throw new IOException(e.name + " is packed in a way this app can't read (method " + e.method + ").");
            }
        }
        long fetched = 0;
        final String launcherSha = p.getString("launcherSha256");
        if (!launcherSha.equals(sha256File(launcher))) {
            final long start = zipDataStart(job, zipUrl, le, where);
            final byte[] data = le.compressed == 0 ? new byte[0] : fetch(job, zipUrl, start, start + le.compressed - 1);
            final byte[] file = le.method == 0 ? data : inflate(Arrays.copyOf(data, data.length + 1), true, le.size);
            if (file.length != le.size || !sha256Hex(file).equals(launcherSha)) {
                throw new IOException("The game's launcher file is not what the list of games says.");
            }
            //noinspection ResultOfMethodCallIgnored
            launcher.getParentFile().mkdirs();
            java.nio.file.Files.write(launcher.toPath(), file);
            fetched += le.compressed;
        }
        // The card of an install of this release that stopped after the card was whole.
        if (p.optBoolean("sameRelease") && card.length() == cardBytes && cardMismatches(x, card, job) == 0) {
            //noinspection ResultOfMethodCallIgnored
            packed.delete();
            return new JSONObject().put("fetchedBytes", fetched);
        }
        if (packed.length() > ce.compressed) {
            //noinspection ResultOfMethodCallIgnored
            packed.delete();
        }
        // The packed card and the card it unpacks to are both on the disk for a while.
        final long need = ce.compressed - packed.length() + cardBytes + 64L * 1024 * 1024;
        File dir = card.getParentFile();
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        final long free = new StatFs(dir.getPath()).getAvailableBytes();
        if (free < need) {
            throw new IOException(String.format(java.util.Locale.ROOT, "Not enough disk space for %s: it needs %.1f GB, %.1f GB are free.",
                    p.optString("name", "the game"), need / 1073741824.0, free / 1073741824.0));
        }
        final long before = packed.length();
        final long start = zipDataStart(job, zipUrl, ce, where);
        downloadTo(job, zipUrl, start, start + ce.compressed - 1, packed);
        fetched += ce.compressed - before;

        // Unpacked beside the card, then put in its place.
        final File part = new File(card.getPath() + ".part");
        long written = 0;
        final Inflater inflater = new Inflater(true);
        try (InputStream raw = new java.io.BufferedInputStream(new java.io.FileInputStream(packed), 1 << 18);
             // nowrap wants one byte past the stream.
             InputStream padded = new java.io.SequenceInputStream(raw, new java.io.ByteArrayInputStream(new byte[1]));
             InputStream in = ce.method == 0 ? raw : new java.util.zip.InflaterInputStream(padded, inflater, 1 << 18);
             java.io.OutputStream out = new java.io.BufferedOutputStream(new java.io.FileOutputStream(part), 1 << 20)) {
            final byte[] buf = new byte[1 << 18];
            for (int n; (n = in.read(buf)) > 0; ) {
                written += n;
                if (written > cardBytes) break;
                out.write(buf, 0, n);
                job.progress("unpack", written, cardBytes);
                job.check();
            }
        } catch (java.util.zip.ZipException e) {
            //noinspection ResultOfMethodCallIgnored
            packed.delete();
            throw new IOException("The download at " + where + " is damaged: " + e.getMessage());
        } finally {
            inflater.end();
        }
        if (written != cardBytes) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            //noinspection ResultOfMethodCallIgnored
            packed.delete();
            throw new IOException(notIt);
        }
        if (cardMismatches(x, part, job) != 0) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            //noinspection ResultOfMethodCallIgnored
            packed.delete();
            throw new IOException(notIt);
        }
        //noinspection ResultOfMethodCallIgnored
        card.delete();
        if (!part.renameTo(card)) throw new IOException("The game's SD card could not be put in place.");
        //noinspection ResultOfMethodCallIgnored
        packed.delete();
        return new JSONObject().put("fetchedBytes", fetched);
    }

    /** Bytes first..last of the pack, which is its parts one after another. */
    private static byte[] fetchPack(Job job, String[] urls, long[] bytes, long first, long last) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream((int) (last - first + 1));
        long start = 0;
        for (int i = 0; i < urls.length; i++) {
            final long end = start + bytes[i] - 1;
            if (first <= end && last >= start) {
                out.write(fetch(job, urls[i], Math.max(first, start) - start, Math.min(last, end) - start));
            }
            start += bytes[i];
        }
        if (out.size() != last - first + 1) throw new IOException("The download server sent less than was asked for.");
        return out.toByteArray();
    }

    // --- card_files.ts: the card by its files -----------------------------------------------------------------------

    private static final class FilePiece {
        byte[] hash;
        int bytes;
        int pack;
        boolean stored;
        long packedLength;
        long packOffset;
        /** Each place: offset, length, offset, length, ... */
        long[][] places;
    }

    private static final class CardFiles {
        long cardBytes;
        int packs;
        FilePiece[] pieces;
    }

    private static CardFiles parseCardFiles(byte[] file) throws IOException {
        final byte[] raw = inflate(file, false, 1024L * 1024 * 1024);
        final ByteBuffer d = ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        if (raw.length < 32 || !"BOGF".equals(new String(raw, 0, 4, StandardCharsets.ISO_8859_1))) {
            throw new IOException("The game's file list is not one this app reads.");
        }
        if (d.getInt(4) != 1) throw new IOException("The game's file list is newer than this app. Update the app.");
        final IOException damaged = new IOException("The game's file list is damaged.");
        final CardFiles list = new CardFiles();
        list.cardBytes = d.getLong(8);
        list.packs = d.getInt(16);
        final int count = d.getInt(20);
        final long maxPiece = Math.max(d.getInt(24) & 0xffff_ffffL, d.getInt(28) & 0xffff_ffffL);
        if (list.cardBytes <= 0 || list.cardBytes > (64L << 30) || list.packs < 0 || list.packs > 0xffff
                || maxPiece > 64 * 1024 * 1024 || count < 0) {
            throw damaged;
        }
        list.pieces = new FilePiece[count];
        long[] keys = new long[1024];
        int runCount = 0;
        int at = 32;
        for (int i = 0; i < count; i++) {
            if (at + 40 > raw.length) throw damaged;
            final FilePiece piece = new FilePiece();
            piece.hash = Arrays.copyOfRange(raw, at, at + HASH);
            piece.bytes = d.getInt(at + 16);
            final int pack = d.getShort(at + 20) & 0xffff;
            final int flags = d.getShort(at + 22) & 0xffff;
            piece.packedLength = d.getInt(at + 24) & 0xffff_ffffL;
            piece.packOffset = d.getLong(at + 28);
            final int placeCount = d.getInt(at + 36);
            at += 40;
            if (piece.bytes <= 0 || piece.bytes > maxPiece || (pack != 0xffff && (pack >= list.packs || piece.packedLength == 0))) {
                throw damaged;
            }
            if (pack == 0xffff && piece.packedLength != 0) throw damaged;
            if (placeCount <= 0) throw damaged;
            piece.pack = pack == 0xffff ? -1 : pack;
            piece.stored = (flags & 1) != 0;
            piece.places = new long[placeCount][];
            for (int pl = 0; pl < placeCount; pl++) {
                if (at + 4 > raw.length) throw damaged;
                final int n = d.getInt(at);
                at += 4;
                if (n <= 0 || at + (long) n * 12 > raw.length || runCount + n > 40_000_000) throw damaged;
                final long[] runs = new long[n * 2];
                long sum = 0;
                for (int r = 0; r < n; r++) {
                    final long offset = d.getLong(at);
                    final long length = d.getInt(at + 8) & 0xffff_ffffL;
                    at += 12;
                    if (length == 0 || offset < 0 || offset + length > list.cardBytes) throw damaged;
                    runs[r * 2] = offset;
                    runs[r * 2 + 1] = length;
                    sum += length;
                    if (runCount == keys.length) keys = Arrays.copyOf(keys, keys.length * 2);
                    // offset < 2^36 (64 GiB), length <= 64 MiB < 2^27: one sortable key.
                    keys[runCount++] = (offset << 27) | length;
                }
                if (sum != piece.bytes) throw damaged;
                piece.places[pl] = runs;
            }
            list.pieces[i] = piece;
        }
        if (at != raw.length) throw damaged;
        // The places cover the card, each byte once.
        final long[] sorted = Arrays.copyOf(keys, runCount);
        Arrays.sort(sorted);
        long end = 0;
        for (long key : sorted) {
            if ((key >>> 27) != end) throw damaged;
            end += key & ((1L << 27) - 1);
        }
        if (end != list.cardBytes) throw damaged;
        return list;
    }

    private static byte[] readRuns(FileChannel ch, long[] runs, int total) throws IOException {
        final byte[] out = new byte[total];
        int at = 0;
        for (int r = 0; r < runs.length; r += 2) {
            readFully(ch, out, at, (int) runs[r + 1], runs[r]);
            at += (int) runs[r + 1];
        }
        return out;
    }

    private static void writeRuns(FileChannel ch, long[] runs, byte[] data) throws IOException {
        int at = 0;
        for (int r = 0; r < runs.length; r += 2) {
            final int length = (int) runs[r + 1];
            final ByteBuffer b = ByteBuffer.wrap(data, at, length);
            long pos = runs[r];
            while (b.hasRemaining()) pos += ch.write(b, pos);
            at += length;
        }
    }

    /** A wanted piece's bytes on a web host: stretches of one file, packed (raw deflate) or as they are. */
    private static final class Want {
        int piece;
        String url;
        long[] segments; // offset, length, ...
        boolean packed;
        byte[][] got;
        int have;
    }

    private static final class Cut {
        Want want;
        int segment;
        long offset;
        int length;
    }

    private static final class Request {
        String url;
        long first, last;
        final List<Cut> cuts = new ArrayList<>();
    }

    private static JSONObject assembleFromFiles(Context c, JSONObject p, Job job) throws Exception {
        final long started = System.currentTimeMillis();
        final File file = LauncherFiles.inside(c, p.getString("file"));
        final JSONObject listRef = p.getJSONObject("list");
        final byte[] listFile = fetch(job, url(listRef.getString("url")), 0, listRef.getLong("bytes") - 1);
        if (!sha256Hex(listFile).equals(listRef.getString("sha256"))) {
            throw new IOException("The game's list of files is not what the list of games says.");
        }
        final CardFiles list = parseCardFiles(listFile);
        if (list.cardBytes != p.getLong("cardBytes")) throw new IOException("The game's list of files is not what the list of games says.");
        final JSONArray local = p.optJSONArray("local") == null ? new JSONArray() : p.getJSONArray("local");
        final JSONObject from = p.optJSONObject("from");
        //noinspection ResultOfMethodCallIgnored
        file.getParentFile().mkdirs();
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw"); FileChannel ch = raf.getChannel()) {
            final long before = raf.length();
            if (before != list.cardBytes) raf.setLength(list.cardBytes);
            final List<Integer> need = new ArrayList<>();
            long keptBytes = 0;
            final long checkTotal = (before > 0 ? list.cardBytes : 0) + 2L * local.length() * list.cardBytes;
            long checked = 0;
            final MessageDigest md = sha256();
            for (int i = 0; i < list.pieces.length; i++) {
                final FilePiece piece = list.pieces[i];
                if (before == 0) {
                    if (piece.pack < 0) keptBytes += (long) piece.bytes * piece.places.length;
                    else need.add(i);
                    continue;
                }
                job.check();
                boolean right = true;
                for (long[] runs : piece.places) {
                    final byte[] data = readRuns(ch, runs, piece.bytes);
                    checked += piece.bytes;
                    if (!Arrays.equals(chunkHash(md, data, 0, data.length), piece.hash)) {
                        right = false;
                        break;
                    }
                }
                if (right) keptBytes += (long) piece.bytes * piece.places.length;
                else need.add(i);
                job.progress("check", checked, checkTotal);
            }
            List<Integer> left = new ArrayList<>();
            for (int i : need) {
                final FilePiece piece = list.pieces[i];
                if (piece.pack < 0) {
                    final byte[] zeros = new byte[piece.bytes];
                    for (long[] runs : piece.places) writeRuns(ch, runs, zeros);
                } else {
                    left.add(i);
                }
            }
            // The pieces the cards here have: the page lists each card's file pieces (FatImage, card_files.ts
            // filePieceRuns), this reads and hashes them.
            long copiedBytes = 0;
            for (int l = 0; l < local.length() && !left.isEmpty(); l++) {
                final long start = checked;
                final JSONObject card = local.getJSONObject(l);
                final File cardFile = LauncherFiles.inside(c, card.getString("path"));
                final JSONArray pieces = card.getJSONArray("pieces");
                if (!cardFile.isFile() || cardFile.getCanonicalPath().equals(file.getCanonicalPath()) || pieces.length() == 0) {
                    checked = start + 2 * list.cardBytes;
                    continue;
                }
                try (RandomAccessFile src = new RandomAccessFile(cardFile, "r"); FileChannel sc = src.getChannel()) {
                    final Map<String, long[]> have = new HashMap<>();
                    for (int k = 0; k < pieces.length(); k++) {
                        job.check();
                        final JSONArray runsJson = pieces.getJSONArray(k);
                        final long[] runs = new long[runsJson.length() * 2];
                        long bytes = 0;
                        for (int r = 0; r < runsJson.length(); r++) {
                            runs[r * 2] = runsJson.getJSONArray(r).getLong(0);
                            runs[r * 2 + 1] = runsJson.getJSONArray(r).getLong(1);
                            bytes += runs[r * 2 + 1];
                        }
                        if (bytes <= 0 || bytes > 64 * 1024 * 1024) continue;
                        final byte[] data = readRuns(sc, runs, (int) bytes);
                        have.putIfAbsent(hex(chunkHash(md, data, 0, data.length)), runs);
                        checked += bytes;
                        job.progress("check", checked, checkTotal);
                    }
                    checked = start + list.cardBytes;
                    long toCopy = 0;
                    for (int i : left) {
                        if (have.containsKey(hex(list.pieces[i].hash))) toCopy += (long) list.pieces[i].bytes * list.pieces[i].places.length;
                    }
                    long written = 0;
                    final List<Integer> still = new ArrayList<>();
                    for (int i : left) {
                        final FilePiece piece = list.pieces[i];
                        final long[] runs = have.get(hex(piece.hash));
                        if (runs == null) {
                            still.add(i);
                            continue;
                        }
                        job.check();
                        final byte[] data = readRuns(sc, runs, piece.bytes);
                        written += (long) piece.bytes * piece.places.length;
                        if (!Arrays.equals(chunkHash(md, data, 0, data.length), piece.hash)) {
                            still.add(i);
                            continue;
                        }
                        for (long[] place : piece.places) writeRuns(ch, place, data);
                        copiedBytes += piece.bytes;
                        job.progress("check", start + list.cardBytes + (toCopy == 0 ? 0 : list.cardBytes * written / toCopy), checkTotal);
                    }
                    left = still;
                }
                checked = start + 2 * list.cardBytes;
            }
            job.progress("check", checkTotal, checkTotal);
            final long checkMs = System.currentTimeMillis() - started;
            if (!left.isEmpty() && from == null) {
                return new JSONObject().put("fetchedBytes", 0).put("copiedBytes", copiedBytes).put("keptBytes", keptBytes)
                        .put("missing", left.size()).put("checkMs", checkMs).put("downloadMs", 0);
            }
            // The rest, fetched.
            final List<Want> wants = new ArrayList<>();
            final boolean packs = from != null && "packs".equals(from.optString("kind"));
            final JSONArray packList = packs ? from.getJSONArray("packs") : null;
            for (int i : left) {
                final FilePiece piece = list.pieces[i];
                final Want w = new Want();
                w.piece = i;
                if (packs) {
                    final JSONObject pack = piece.pack < packList.length() ? packList.getJSONObject(piece.pack) : null;
                    if (pack == null || piece.packOffset + piece.packedLength > pack.getLong("bytes")) {
                        throw new IOException("The game's file list does not match its files on the download server.");
                    }
                    w.url = url(pack.getString("url"));
                    w.segments = new long[] {piece.packOffset, piece.packedLength};
                    w.packed = !piece.stored;
                } else {
                    w.url = url(from.getString("url"));
                    w.segments = piece.places[0];
                    w.packed = false;
                }
                w.got = new byte[w.segments.length / 2][];
                wants.add(w);
            }
            final List<Request> requests = planRequests(wants);
            long total = 0;
            for (Request r : requests) total += r.last - r.first + 1;
            final long totalBytes = total;
            final AtomicLong done = new AtomicLong();
            final AtomicInteger next = new AtomicInteger();
            job.progress("download", 0, totalBytes);
            parallel(job, requests.size(), () -> {
                final MessageDigest wmd = sha256();
                for (int k; (k = next.getAndIncrement()) < requests.size(); ) {
                    job.check();
                    final Request request = requests.get(k);
                    final byte[] data = fetch(job, request.url, request.first, request.last);
                    for (Cut cut : request.cuts) {
                        final Want want = cut.want;
                        final byte[][] got;
                        synchronized (want) {
                            want.got[cut.segment] = Arrays.copyOfRange(data, (int) (cut.offset - request.first),
                                    (int) (cut.offset - request.first) + cut.length);
                            if (++want.have < want.got.length) continue;
                            got = want.got;
                            want.got = null;
                        }
                        final FilePiece piece = list.pieces[want.piece];
                        byte[] joined;
                        if (got.length == 1) {
                            joined = got[0];
                        } else {
                            final ByteArrayOutputStream all = new ByteArrayOutputStream();
                            for (byte[] g : got) all.write(g);
                            joined = all.toByteArray();
                        }
                        final byte[] bytes = want.packed ? inflateRaw(joined, 0, joined.length, piece.bytes) : joined;
                        if (bytes.length != piece.bytes || !Arrays.equals(chunkHash(wmd, bytes, 0, bytes.length), piece.hash)) {
                            throw new IOException("A part of the download is not what it should be.");
                        }
                        for (long[] place : piece.places) writeRuns(ch, place, bytes);
                    }
                    job.progress("download", done.addAndGet(request.last - request.first + 1), totalBytes);
                }
                return null;
            });
            ch.force(true);
            return new JSONObject().put("fetchedBytes", totalBytes).put("copiedBytes", copiedBytes).put("keptBytes", keptBytes)
                    .put("missing", 0).put("checkMs", checkMs).put("downloadMs", System.currentTimeMillis() - started - checkMs);
        }
    }

    private static List<Request> planRequests(List<Want> wants) {
        final List<Cut> cuts = new ArrayList<>();
        for (Want w : wants) {
            for (int s = 0; s < w.segments.length / 2; s++) {
                final Cut cut = new Cut();
                cut.want = w;
                cut.segment = s;
                cut.offset = w.segments[s * 2];
                cut.length = (int) w.segments[s * 2 + 1];
                cuts.add(cut);
            }
        }
        cuts.sort((a, b) -> a.want.url.equals(b.want.url) ? Long.compare(a.offset, b.offset) : a.want.url.compareTo(b.want.url));
        final List<Request> requests = new ArrayList<>();
        for (Cut s : cuts) {
            final Request r = requests.isEmpty() ? null : requests.get(requests.size() - 1);
            final long end = s.offset + s.length - 1;
            if (r != null && r.url.equals(s.want.url) && s.offset - r.last - 1 <= MAX_GAP && s.offset >= r.first
                    && Math.max(end, r.last) - r.first + 1 <= MAX_RUN) {
                r.last = Math.max(r.last, end);
                r.cuts.add(s);
            } else {
                final Request n = new Request();
                n.url = s.want.url;
                n.first = s.offset;
                n.last = end;
                n.cuts.add(s);
                requests.add(n);
            }
        }
        return requests;
    }

    // --- copies, the plugin ------------------------------------------------------------------------------------------

    private static JSONObject copyFile(File from, File to, Job job) throws IOException, JSONException {
        if (!from.isFile()) throw new IOException("no such file: " + from);
        if (from.equals(to)) throw new IOException("the copy of " + from + " is the file itself");
        //noinspection ResultOfMethodCallIgnored
        to.getParentFile().mkdirs();
        final long size = from.length();
        try (RandomAccessFile in = new RandomAccessFile(from, "r"); RandomAccessFile out = new RandomAccessFile(to, "rw");
             FileChannel src = in.getChannel(); FileChannel dst = out.getChannel()) {
            dst.truncate(0);
            long done = 0;
            while (done < size) {
                job.check();
                final long n = src.transferTo(done, Math.min(64L << 20, size - done), dst);
                if (n <= 0) throw new IOException("the copy of " + from + " stopped at " + done + " bytes");
                done += n;
                job.progress("copy", done, size);
            }
            dst.force(true);
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            to.delete();
            throw e;
        }
        return new JSONObject().put("bytes", size);
    }

    /** The APK's plugin and its manifest as files (files/launcher/plugin), for sd_card.ts loadPlugin. */
    private static JSONObject onlinePlugin(Context c) throws IOException, JSONException {
        final File dir = new File(c.getFilesDir(), "launcher/plugin");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        final File binary = new File(dir, "PPOnline.rel");
        final File manifest = new File(dir, "PPOnline.json");
        for (String[] pair : new String[][] {{ProjectPlusDownload.PLUGIN_ASSET, binary.getPath()},
                {ProjectPlusDownload.PLUGIN_MANIFEST_ASSET, manifest.getPath()}}) {
            final byte[] data;
            try (InputStream in = c.getAssets().open(pair[0])) {
                data = readAll(in);
            } catch (IOException e) {
                throw new IOException("this app was built without Brawl Online's game plugin (" + pair[0] + ")");
            }
            final File out = new File(pair[1]);
            if (!out.isFile() || !Arrays.equals(java.nio.file.Files.readAllBytes(out.toPath()), data)) {
                java.nio.file.Files.write(out.toPath(), data);
            }
        }
        return new JSONObject().put("binary", binary.getAbsolutePath()).put("manifest", manifest.getAbsolutePath());
    }

    // --- HTTP ---------------------------------------------------------------------------------------------------------

    private static String url(String raw) throws IOException {
        if (!raw.startsWith("https://") && !raw.startsWith("http://")) throw new IOException("not a web address: " + raw);
        return raw;
    }

    /**
     * Bytes first..last of the file at url: a 206 with exactly those bytes (a 200 only when that is the whole file).
     * A request that fails, or sends nothing for 20 s, is asked again, more slowly each time (pack.ts httpRangeFetch).
     */
    static byte[] fetch(Job job, String url, long first, long last) throws IOException {
        IOException lastError = null;
        for (int attempt = 0; attempt < 8; attempt++) {
            job.check();
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(STALL_MS);
                conn.setReadTimeout(STALL_MS);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("Range", "bytes=" + first + "-" + last);
                conn.setRequestProperty("User-Agent", "BrawlOnline-Android");
                conn.setRequestProperty("Accept-Encoding", "identity");
                final int status = conn.getResponseCode();
                if (status != 206 && status != 200) throw new IOException("The download server answered " + status + ".");
                final int want = (int) (last - first + 1);
                final byte[] out = new byte[want];
                int got = 0;
                try (InputStream in = conn.getInputStream()) {
                    if (status == 200 && first != 0) throw new IOException("The download server does not answer partial requests.");
                    for (int n; got < want && (n = in.read(out, got, want - got)) > 0; ) {
                        got += n;
                        if (job.stopped()) throw new InterruptedIOException("cancelled");
                    }
                    if (status == 200 && in.read() != -1) throw new IOException("The download server does not answer partial requests.");
                }
                if (got != want) throw new IOException("The download server sent less than was asked for.");
                return out;
            } catch (InterruptedIOException e) {
                if (job.stopped()) throw e;
                lastError = new IOException("The download server sent nothing for " + STALL_MS / 1000 + " s.");
            } catch (IOException e) {
                if (job.stopped()) throw new InterruptedIOException("cancelled");
                if (e.getMessage() != null && e.getMessage().contains("partial requests")) throw e;
                lastError = e;
            } finally {
                if (conn != null) conn.disconnect();
            }
            try {
                Thread.sleep(Math.min(15_000L, 500L << attempt));
            } catch (InterruptedException e) {
                throw new InterruptedIOException("cancelled");
            }
        }
        Log.w(TAG, "giving up on " + url + " " + first + "-" + last, lastError);
        throw lastError;
    }

    // --- small things ----------------------------------------------------------------------------------------------

    private interface Work {
        Void call() throws Exception;
    }

    /** Runs work on up to PARALLEL threads; the first failure stops the others and is thrown. */
    private static void parallel(Job job, int items, Work work) throws Exception {
        final int threads = Math.min(PARALLEL, items);
        if (threads == 0) return;
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        final java.util.concurrent.atomic.AtomicReference<Exception> first = new java.util.concurrent.atomic.AtomicReference<>();
        try {
            final List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    try {
                        work.call();
                    } catch (Exception e) {
                        // A worker stopped by another's failure adds nothing; the player's cancel is the error.
                        if (!(e instanceof InterruptedIOException && job.stop.get() && !job.cancelled.get())) {
                            first.compareAndSet(null, e);
                        }
                        job.stop.set(true);
                    }
                }));
            }
            for (Future<?> f : futures) f.get();
            if (first.get() != null) throw first.get();
        } finally {
            pool.shutdownNow();
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** pack.ts chunkHash: the first 16 bytes of the SHA-256. */
    private static byte[] chunkHash(MessageDigest md, byte[] data, int at, int length) {
        md.reset();
        md.update(data, at, length);
        return Arrays.copyOf(md.digest(), HASH);
    }

    private static String sha256Hex(byte[] data) {
        return hex(sha256().digest(data));
    }

    private static String hex(byte[] b) {
        final StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) s.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
        return s.toString();
    }

    private static byte[] inflate(byte[] data, boolean raw, long max) throws IOException {
        final Inflater inflater = new Inflater(raw);
        try {
            inflater.setInput(data);
            final ByteArrayOutputStream out = new ByteArrayOutputStream(data.length * 4);
            final byte[] buf = new byte[1 << 16];
            while (!inflater.finished()) {
                final int n = inflater.inflate(buf);
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) throw new IOException("The game's file list is damaged.");
                out.write(buf, 0, n);
                if (out.size() > max) throw new IOException("The game's file list is damaged.");
            }
            return out.toByteArray();
        } catch (DataFormatException e) {
            throw new IOException("The game's file list is damaged.");
        } finally {
            inflater.end();
        }
    }

    /** A raw-deflated piece of known size at most `max`. */
    private static byte[] inflateRaw(byte[] data, int at, int length, int max) throws IOException {
        final Inflater inflater = new Inflater(true);
        try {
            // nowrap wants one byte past the stream.
            final byte[] input = Arrays.copyOfRange(data, at, at + length + 1);
            inflater.setInput(input);
            final byte[] out = new byte[max];
            int got = 0;
            while (!inflater.finished() && got < max) {
                final int n = inflater.inflate(out, got, max - got);
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break;
                got += n;
            }
            if (!inflater.finished()) throw new IOException("A part of the download is damaged.");
            return got == max ? out : Arrays.copyOf(out, got);
        } catch (DataFormatException e) {
            throw new IOException("A part of the download is damaged.");
        } finally {
            inflater.end();
        }
    }

    private static void readFully(FileChannel ch, byte[] out, int length, long position) throws IOException {
        readFully(ch, out, 0, length, position);
    }

    /** Past the file's end: zeros. */
    private static void readFully(FileChannel ch, byte[] out, int at, int length, long position) throws IOException {
        final ByteBuffer b = ByteBuffer.wrap(out, at, length);
        long pos = position;
        while (b.hasRemaining()) {
            final int n = ch.read(b, pos);
            if (n <= 0) {
                Arrays.fill(out, b.position(), at + length, (byte) 0);
                break;
            }
            pos += n;
        }
    }

    private static void writeFully(FileChannel ch, byte[] data, int length, long position) throws IOException {
        final ByteBuffer b = ByteBuffer.wrap(data, 0, length);
        long pos = position;
        while (b.hasRemaining()) pos += ch.write(b, pos);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] buf = new byte[1 << 16];
        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        return out.toByteArray();
    }
}
