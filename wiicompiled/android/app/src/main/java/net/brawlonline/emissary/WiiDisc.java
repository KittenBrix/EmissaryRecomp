package net.brawlonline.emissary;

import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * A Wii disc image (.iso, .ciso or a single-file .wbfs): decodes the container, decrypts the data partition and
 * extracts it to the layout the game reads (sys/ and files/). Port of the desktop launcher's WiiDisc.cs, reading
 * through a FileChannel so it works on a file chosen with Android's document picker.
 */
final class WiiDisc implements Closeable {
    interface Progress {
        /** Called before each file; done of total files, and the file's path ("" at the end). */
        void update(int done, int total, String path) throws IOException;
    }

    static final String GAME = "RSBE01";

    private static final byte[] COMMON_KEY = hex("EBE42A225E8593E448D9C5457381AAF7");
    private static final int CLUSTER = 0x8000, CLUSTER_DATA = 0x7C00;

    private final Container disc;
    private final byte[] titleKey;
    private final long dataBase;
    private final long dataPartition;
    private long cachedCluster = -1;
    private byte[] cachedPlain = new byte[0];
    /** The data partition's H3 table (one SHA-1 per 2 MiB group of clusters), checked against its TMD. */
    private final byte[] h3;

    /**
     * NTSC-U Brawl's game data, Rev 1 and Rev 2 (launcher/src/dolphin/brawl_disc.ts BRAWL_NTSC_U_GAME_DATA): the SHA-1
     * of "game-data-v1\n", the game ID, the data partition's offset (8 bytes, big endian) and its TMD, as the desktop
     * launcher's DolphinTool gamedata has it (docs/design/disc-images.md). The H3 table matches the TMD, and every
     * cluster this reads is checked against the H3 table (readData), so a disc whose game data is one of these and whose
     * extraction finished is the retail disc, byte for byte, wherever it was read.
     */
    private static final String[] RETAIL_GAME_DATA = {
            "0d79fc54ef81e223b65eb8d4b1854643fc677554", // NTSC-U Rev 1
            "e6ae2404f96cff10be1c4dda8559001c3a7dfd34", // NTSC-U Rev 2
    };
    final String gameData;

    final String gameId;
    final int revision;
    final String title;

    WiiDisc(FileChannel channel) throws IOException {
        disc = Container.open(channel);
        final byte[] header = disc.read(0, 0x60);
        gameId = new String(header, 0, 6, StandardCharsets.US_ASCII);
        revision = header[7] & 0xff;
        title = new String(header, 0x20, 0x40, StandardCharsets.US_ASCII).replaceAll("[\\x00 ]+$", "");
        if (!gameId.matches("[0-9A-Z]{6}")) throw new IOException("This file is not a Wii disc image.");

        // Partition table: four groups of (count, table offset >> 2); type 0 is the game data.
        long partition = -1;
        for (int g = 0; g < 4 && partition < 0; g++) {
            final byte[] group = disc.read(0x40000 + g * 8L, 8);
            final long count = u32(group, 0), table = u32(group, 4);
            for (long i = 0; i < count && i < 64; i++) {
                final byte[] entry = disc.read((table << 2) + i * 8, 8);
                if (u32(entry, 4) == 0) {
                    partition = u32(entry, 0) << 2;
                    break;
                }
            }
        }
        if (partition < 0) throw new IOException("The image has no game data partition.");
        dataPartition = partition;

        final byte[] ticket = disc.read(dataPartition, 0x2C0);
        if (ticket[0x1F1] != 0) throw new IOException("Only discs using common key 0 are supported.");
        final byte[] iv = new byte[16];
        System.arraycopy(ticket, 0x1DC, iv, 0, 8);
        titleKey = decryptCbc(COMMON_KEY, iv, ticket, 0x1BF, 16);
        dataBase = dataPartition + (u32(ticket, 0x2B8) << 2);

        // The TMD's first content is the data, its hash the H3 table's SHA-1 (Dolphin's CheckH3TableIntegrity).
        final long tmdSize = u32(ticket, 0x2A4), tmdOff = u32(ticket, 0x2A8) << 2;
        if (tmdSize < 0x1F4 + 20 || tmdSize > 0x10000) throw new IOException("The disc's TMD is damaged.");
        final byte[] tmd = disc.read(dataPartition + tmdOff, (int) tmdSize);
        h3 = disc.read(dataPartition + (u32(ticket, 0x2B4) << 2), 0x18000);
        if (!java.util.Arrays.equals(sha1(h3, 0, h3.length), java.util.Arrays.copyOfRange(tmd, 0x1F4, 0x1F4 + 20))) {
            throw new IOException("The disc's hash table does not match its TMD: the image is damaged or modified.");
        }
        final MessageDigest gd = sha1();
        gd.update("game-data-v1\n".getBytes(StandardCharsets.US_ASCII));
        gd.update(gameId.getBytes(StandardCharsets.US_ASCII));
        gd.update(java.nio.ByteBuffer.allocate(8).putLong(dataPartition).array());
        gd.update(tmd);
        gameData = toHex(gd.digest());

        final byte[] boot = readData(0, 0x20);
        if (!new String(boot, 0, 6, StandardCharsets.US_ASCII).equals(gameId) || u32(boot, 0x18) != 0x5D1C9EA3L) {
            throw new IOException("The partition did not decrypt correctly; the image is damaged or not a plain Wii disc.");
        }
    }

    /** "" when this is a disc the game runs (Brawl USA; revisions 1 and 2 differ by one byte the build accounts for). */
    String problem() {
        if (!gameId.equals(GAME)) {
            return "That is " + gameId + " (" + title + "), not Super Smash Bros. Brawl for the USA (RSBE01). Only that disc works.";
        }
        if (revision != 1 && revision != 2) {
            return "That is Super Smash Bros. Brawl USA revision " + revision + "; revisions 1 and 2 work.";
        }
        if (!java.util.Arrays.asList(RETAIL_GAME_DATA).contains(gameData)) {
            return "That Brawl disc image is not an unmodified retail disc (game data " + gameData.substring(0, 8)
                    + "): every player needs the same data for online play. Use a clean dump of your disc.";
        }
        return "";
    }

    /**
     * The data partition's ticket.bin, tmd.bin and cert.bin (its header, not encrypted), written beside sys/ and
     * files/: with them the folder is Dolphin's extracted Wii disc (DiscIO/DirectoryBlob.cpp), so the app's Dolphin
     * boots the disc this import made (sys/main.dol) instead of needing the image again.
     */
    void writePartitionFiles(File outDir) throws IOException {
        final byte[] header = disc.read(dataPartition, 0x2C0);
        final long tmdSize = u32(header, 0x2A4), tmdOff = u32(header, 0x2A8) << 2;
        final long certSize = u32(header, 0x2AC), certOff = u32(header, 0x2B0) << 2;
        if (tmdSize == 0 || tmdSize > 0x10000 || certSize == 0 || certSize > 0x10000) {
            throw new IOException("The data partition's TMD or certificates are not where its header says.");
        }
        //noinspection ResultOfMethodCallIgnored
        outDir.mkdirs();
        writeAll(new File(outDir, "ticket.bin"), java.util.Arrays.copyOf(header, 0x2A4));
        writeAll(new File(outDir, "tmd.bin"), disc.read(dataPartition + tmdOff, (int) tmdSize));
        writeAll(new File(outDir, "cert.bin"), disc.read(dataPartition + certOff, (int) certSize));
    }

    private static void writeAll(File file, byte[] bytes) throws IOException {
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
            out.write(bytes);
        }
    }

    /** Writes sys/ and files/ under outDir. Returns the number of files written. */
    int extract(File outDir, Progress progress) throws IOException {
        final byte[] boot = readData(0, 0x440);
        final long dolOff = u32(boot, 0x420) << 2, fstOff = u32(boot, 0x424) << 2, fstSize = u32(boot, 0x428) << 2;
        final byte[] dolHeader = readData(dolOff, 0x100);
        long dolSize = 0;
        for (int i = 0; i < 18; i++) {
            if (u32(dolHeader, 0x90 + 4 * i) != 0) {
                dolSize = Math.max(dolSize, u32(dolHeader, 4 * i) + u32(dolHeader, 0x90 + 4 * i));
            }
        }
        final byte[] apl = readData(0x2440, 0x20);
        final long aplSize = 0x20 + u32(apl, 0x14) + u32(apl, 0x18);
        // The file table comes from the image: bounded, and every name a plain file name, so a damaged or crafted
        // image can't write outside outDir or run away with memory.
        if (fstSize < 12 || fstSize > 16 << 20) throw new IOException("the disc's file table is damaged");
        final byte[] fst = readData(fstOff, (int) fstSize);
        final long entries = u32(fst, 8);
        if (entries < 1 || entries * 12 > fst.length) throw new IOException("the disc's file table is damaged");

        final List<Entry> files = new ArrayList<>();
        walk(fst, (int) entries, 1, (int) entries, "files", 0, files);

        final String root = outDir.getCanonicalPath() + File.separator;
        final int total = files.size() + 5;
        int done = 0;
        final List<Entry> all = new ArrayList<>();
        all.add(new Entry("sys/boot.bin", 0, 0x440));
        all.add(new Entry("sys/bi2.bin", 0x440, 0x2000));
        all.add(new Entry("sys/apploader.img", 0x2440, aplSize));
        all.add(new Entry("sys/main.dol", dolOff, dolSize));
        all.add(new Entry("sys/fst.bin", fstOff, fstSize));
        all.addAll(files);
        for (Entry e : all) {
            progress.update(done, total, e.path);
            final File file = new File(outDir, e.path);
            if (!file.getCanonicalPath().startsWith(root)) throw new IOException("the disc's file table has an unsafe file name");
            final File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("cannot create " + parent);
            try (OutputStream out = new FileOutputStream(file)) {
                for (long o = 0; o < e.size; o += 1 << 20) {
                    final int n = (int) Math.min(1 << 20, e.size - o);
                    out.write(readData(e.offset + o, n), 0, n);
                }
            }
            done++;
        }
        progress.update(done, total, "");
        return done;
    }

    private static final class Entry {
        final String path;
        final long offset, size;

        Entry(String path, long offset, long size) {
            this.path = path;
            this.offset = offset;
            this.size = size;
        }
    }

    private static void walk(byte[] fst, int entries, int i, int end, String dir, int depth, List<Entry> out) throws IOException {
        if (depth > 32) throw new IOException("the disc's file table is damaged");
        final int nameBase = entries * 12;
        while (i < end) {
            final int nameOff = ((fst[i * 12 + 1] & 0xff) << 16) | ((fst[i * 12 + 2] & 0xff) << 8) | (fst[i * 12 + 3] & 0xff);
            final int start = nameBase + nameOff;
            int nameEnd = -1;
            for (int k = start; k < fst.length; k++) {
                if (fst[k] == 0) {
                    nameEnd = k;
                    break;
                }
            }
            if (start >= fst.length || nameEnd < 0) throw new IOException("the disc's file table is damaged");
            final String name = new String(fst, start, nameEnd - start, StandardCharsets.UTF_8);
            if (name.isEmpty() || name.equals(".") || name.equals("..") || name.matches(".*[/\\\\:\\x00-\\x1f].*")) {
                throw new IOException("the disc's file table has an unsafe file name");
            }
            final long a = u32(fst, i * 12 + 4), b = u32(fst, i * 12 + 8);
            if (fst[i * 12] != 0) {
                if (b <= i || b > end) throw new IOException("the disc's file table is damaged");
                walk(fst, entries, i + 1, (int) b, dir + "/" + name, depth + 1, out);
                i = (int) b;
            } else {
                out.add(new Entry(dir + "/" + name, a << 2, b));
                i++;
            }
        }
    }

    /** Bytes of the decrypted data partition. */
    private byte[] readData(long off, int count) throws IOException {
        final byte[] dst = new byte[count];
        int written = 0;
        while (written < count) {
            final long ci = (off + written) / CLUSTER_DATA;
            final int o = (int) ((off + written) % CLUSTER_DATA);
            if (ci != cachedCluster) {
                final byte[] raw = disc.read(dataBase + ci * CLUSTER, CLUSTER);
                final byte[] iv = new byte[16];
                System.arraycopy(raw, 0x3D0, iv, 0, 16);
                cachedPlain = decryptCbc(titleKey, iv, raw, 0x400, CLUSTER_DATA);
                checkCluster(ci, decryptCbc(titleKey, new byte[16], raw, 0, 0x400), cachedPlain);
                cachedCluster = ci;
            }
            final int n = Math.min(count - written, CLUSTER_DATA - o);
            System.arraycopy(cachedPlain, o, dst, written, n);
            written += n;
        }
        return dst;
    }

    /**
     * A cluster's data against its hashes, up to the H3 table: its 31 1 KiB blocks against its H0 table, the H0 table
     * against its subgroup's H1 table, that against the group's H2 table, and that against the H3 table. The block
     * checks of Dolphin's VolumeVerifier: a changed or unreadable byte anywhere in the game's data fails here.
     */
    private void checkCluster(long ci, byte[] hashes, byte[] plain) throws IOException {
        boolean ok = true;
        for (int b = 0; b < 31 && ok; b++) ok = same(sha1(plain, b * 0x400, 0x400), hashes, b * 20);
        ok = ok && same(sha1(hashes, 0, 0x26C), hashes, 0x280 + (int) (ci % 8) * 20)
                && same(sha1(hashes, 0x280, 0xA0), hashes, 0x340 + (int) (ci / 8 % 8) * 20);
        final int group = (int) (ci / 64);
        ok = ok && group * 20 + 20 <= h3.length && same(sha1(hashes, 0x340, 0xA0), h3, group * 20);
        if (!ok) {
            throw new IOException(String.format(java.util.Locale.US,
                    "The disc image is damaged or modified at 0x%X: its data fails the disc's own hashes. Use a clean dump of your disc.",
                    dataBase + ci * CLUSTER));
        }
    }

    private static boolean same(byte[] digest, byte[] table, int at) {
        for (int i = 0; i < 20; i++) if (digest[i] != table[at + i]) return false;
        return true;
    }

    private static MessageDigest sha1() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (GeneralSecurityException e) {
            throw new IOException("SHA-1: " + e.getMessage(), e);
        }
    }

    private static byte[] sha1(byte[] data, int at, int length) throws IOException {
        final MessageDigest d = sha1();
        d.update(data, at, length);
        return d.digest();
    }

    private static String toHex(byte[] bytes) {
        final StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format("%02x", b & 0xff));
        return out.toString();
    }

    private static byte[] decryptCbc(byte[] key, byte[] iv, byte[] data, int offset, int length) throws IOException {
        try {
            final Cipher aes = Cipher.getInstance("AES/CBC/NoPadding");
            aes.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            return aes.doFinal(data, offset, length);
        } catch (GeneralSecurityException e) {
            throw new IOException("AES: " + e.getMessage(), e);
        }
    }

    private static long u32(byte[] b, int o) {
        return ((b[o] & 0xffL) << 24) | ((b[o + 1] & 0xffL) << 16) | ((b[o + 2] & 0xffL) << 8) | (b[o + 3] & 0xffL);
    }

    private static byte[] hex(String s) {
        final byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    @Override
    public void close() throws IOException {
        disc.close();
    }

    /** The raw (still encrypted) disc bytes behind each container format. */
    private abstract static class Container implements Closeable {
        final FileChannel file;

        Container(FileChannel file) {
            this.file = file;
        }

        static Container open(FileChannel file) throws IOException {
            final byte[] magic = new byte[4];
            readFully(file, 0, magic, 0, 4);
            final String m = new String(magic, StandardCharsets.US_ASCII);
            final long le = ByteBuffer.wrap(magic).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xffffffffL;
            // Dolphin's compressed formats and NKit images are the usual reason a dump is refused: say how to fix it.
            if (m.equals("RVZ\u0001") || m.equals("WIA\u0001") || le == 0xB10BC001L) {
                throw new IOException("This is a Dolphin compressed image (RVZ, WIA or GCZ). In Dolphin, right-click the game, "
                        + "choose Convert File, pick ISO, and choose the .iso it makes.");
            }
            if (file.size() > 0x204) {
                final byte[] nkit = new byte[4];
                readFully(file, 0x200, nkit, 0, 4);
                if (new String(nkit, StandardCharsets.US_ASCII).equals("NKIT")) {
                    throw new IOException("This is an NKit image, which leaves out parts of the disc. Restore it to a full ISO "
                            + "with NKit's Restore tool (or Dolphin's Convert File to ISO), then choose that.");
                }
            }
            if (m.equals("WBFS")) return new Wbfs(file);
            if (m.equals("CISO")) return new Ciso(file);
            return new Iso(file);
        }

        byte[] read(long off, int count) throws IOException {
            final byte[] dst = new byte[count];
            readInto(off, dst, 0, count);
            return dst;
        }

        abstract void readInto(long off, byte[] dst, int at, int count) throws IOException;

        static void readFully(FileChannel file, long off, byte[] dst, int at, int count) throws IOException {
            final ByteBuffer buffer = ByteBuffer.wrap(dst, at, count);
            while (buffer.hasRemaining()) {
                final int n = file.read(buffer, off + (buffer.position() - at));
                if (n <= 0) throw new IOException("Disc image is truncated.");
            }
        }

        @Override
        public void close() throws IOException {
            file.close();
        }
    }

    private static final class Iso extends Container {
        Iso(FileChannel file) {
            super(file);
        }

        @Override
        void readInto(long off, byte[] dst, int at, int count) throws IOException {
            readFully(file, off, dst, at, count);
        }
    }

    /** CISO: 0x8000-byte header ("CISO", block size LE, one byte per block: 1 = stored), then the stored blocks. */
    private static final class Ciso extends Container {
        private final long blockSize;
        private final int[] stored;

        Ciso(FileChannel file) throws IOException {
            super(file);
            final byte[] h = new byte[0x8000];
            readFully(file, 0, h, 0, h.length);
            blockSize = ByteBuffer.wrap(h, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xffffffffL;
            if (blockSize < 0x8000 || blockSize % 0x8000 != 0) throw new IOException("Unsupported CISO block size.");
            stored = new int[0x8000 - 8];
            for (int i = 0, k = 0; i < stored.length; i++) stored[i] = h[8 + i] == 1 ? k++ : -1;
        }

        @Override
        void readInto(long off, byte[] dst, int at, int count) throws IOException {
            while (count > 0) {
                final long i = off / blockSize, o = off % blockSize;
                final int n = (int) Math.min(count, blockSize - o);
                final int idx = i < stored.length ? stored[(int) i] : -1;
                if (idx < 0) java.util.Arrays.fill(dst, at, at + n, (byte) 0);
                else readFully(file, 0x8000 + idx * blockSize + o, dst, at, n);
                off += n;
                at += n;
                count -= n;
            }
        }
    }

    /** WBFS: the first disc slot of a single-file image (split .wbf1 parts can't be opened through the picker). */
    private static final class Wbfs extends Container {
        private final long blockSize;
        private final int[] wlba;

        Wbfs(FileChannel file) throws IOException {
            super(file);
            final byte[] h = new byte[512];
            readFully(file, 0, h, 0, h.length);
            final long hdSec = 1L << h[8];
            blockSize = 1L << h[9];
            final int n = (int) (143432L * 2 * 0x8000 / blockSize);
            final byte[] table = new byte[0x100 + n * 2];
            readFully(file, hdSec, table, 0, table.length);
            wlba = new int[n];
            for (int i = 0; i < n; i++) wlba[i] = ((table[0x100 + 2 * i] & 0xff) << 8) | (table[0x101 + 2 * i] & 0xff);
        }

        @Override
        void readInto(long off, byte[] dst, int at, int count) throws IOException {
            while (count > 0) {
                final long i = off / blockSize, o = off % blockSize;
                final int n = (int) Math.min(count, blockSize - o);
                final int w = i < wlba.length ? wlba[(int) i] : 0;
                if (w == 0) java.util.Arrays.fill(dst, at, at + n, (byte) 0);
                else readFully(file, w * blockSize + o, dst, at, n);
                off += n;
                at += n;
                count -= n;
            }
        }
    }
}
