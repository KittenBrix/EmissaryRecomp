package net.brawlonline.emissary;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/**
 * Just enough FAT32 to read a file out of an SD card image (Dolphin's sd.raw): the image may start with a
 * partition table (MBR) or directly with the volume. Used to take Project+'s Gecko codes (RSBE01.GCT, GC.TXT)
 * off the card, since the runtime reads codes beside an sd.raw from UserData/Codes.
 */
final class Fat32Image implements AutoCloseable {
    private final RandomAccessFile file;
    private long base;  // the volume's offset in the image: 0 until the partition table has been read
    private final long fatOffset, dataOffset, rootCluster;
    private final int clusterSize;

    Fat32Image(java.io.File image) throws IOException {
        file = new RandomAccessFile(image, "r");
        long start = 0;
        base = 0;
        byte[] sector = read(0, 512);
        final boolean volume = new String(sector, 0x52, 5, StandardCharsets.US_ASCII).equals("FAT32");
        if (!volume && (sector[0x1FE] & 0xff) == 0x55 && (sector[0x1FF] & 0xff) == 0xAA) {
            start = u32(sector, 0x1C6) * 512L;  // first partition
        }
        base = start;
        sector = read(0, 512);
        if (!new String(sector, 0x52, 5, StandardCharsets.US_ASCII).equals("FAT32")) {
            file.close();
            throw new IOException("not a FAT32 SD card image");
        }
        final int bytesPerSector = u16(sector, 11), sectorsPerCluster = sector[13] & 0xff;
        final int reserved = u16(sector, 14), fats = sector[16] & 0xff;
        final long fatSize = u32(sector, 36);
        rootCluster = u32(sector, 44);
        clusterSize = bytesPerSector * sectorsPerCluster;
        fatOffset = (long) reserved * bytesPerSector;
        dataOffset = (reserved + fats * fatSize) * bytesPerSector;
    }

    /** The file at path ("/Project+/RSBE01.GCT", any case), or null. */
    byte[] readFile(String path) throws IOException {
        long cluster = rootCluster, size = -1;
        for (String part : path.split("/")) {
            if (part.isEmpty()) continue;
            final long[] entry = find(cluster, part);
            if (entry == null) return null;
            cluster = entry[0];
            size = entry[1];
        }
        if (size < 0 || size > 64 << 20) return null;
        final byte[] out = new byte[(int) size];
        int at = 0;
        for (long c = cluster; at < out.length && c >= 2 && c < 0x0FFFFFF8L; c = next(c)) {
            final int n = Math.min(clusterSize, out.length - at);
            System.arraycopy(read(dataOffset + (c - 2) * clusterSize, n), 0, out, at, n);
            at += n;
        }
        return at == out.length ? out : null;
    }

    /** {first cluster, size} of name in the directory at cluster. */
    private long[] find(long dirCluster, String name) throws IOException {
        StringBuilder longName = new StringBuilder();
        for (long c = dirCluster; c >= 2 && c < 0x0FFFFFF8L; c = next(c)) {
            final byte[] dir = read(dataOffset + (c - 2) * clusterSize, clusterSize);
            for (int i = 0; i + 32 <= dir.length; i += 32) {
                final int first = dir[i] & 0xff;
                if (first == 0) return null;
                if (first == 0xE5) {
                    longName.setLength(0);
                    continue;
                }
                if ((dir[i + 11] & 0xff) == 0x0F) {
                    final byte[] chars = new byte[26];
                    System.arraycopy(dir, i + 1, chars, 0, 10);
                    System.arraycopy(dir, i + 14, chars, 10, 12);
                    System.arraycopy(dir, i + 28, chars, 22, 4);
                    String part = new String(chars, StandardCharsets.UTF_16LE);
                    final int nul = part.indexOf('\0');
                    if (nul >= 0) part = part.substring(0, nul);
                    if ((first & 0x40) != 0) longName.setLength(0);
                    longName.insert(0, part);
                    continue;
                }
                String entryName = longName.toString();
                longName.setLength(0);
                if (entryName.isEmpty()) {
                    final String base8 = new String(dir, i, 8, StandardCharsets.ISO_8859_1).trim();
                    final String ext = new String(dir, i + 8, 3, StandardCharsets.ISO_8859_1).trim();
                    entryName = ext.isEmpty() ? base8 : base8 + "." + ext;
                }
                if ((dir[i + 11] & 0x08) != 0 || !entryName.equalsIgnoreCase(name)) continue;
                final long cluster = ((long) u16(dir, i + 20) << 16) | u16(dir, i + 26);
                return new long[] {cluster, u32(dir, i + 28)};
            }
        }
        return null;
    }

    private long next(long cluster) throws IOException {
        return u32(read(fatOffset + cluster * 4, 4), 0) & 0x0FFFFFFFL;
    }

    private byte[] read(long offset, int count) throws IOException {
        final byte[] out = new byte[count];
        file.seek(base + offset);
        file.readFully(out);
        return out;
    }

    private static int u16(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8);
    }

    private static long u32(byte[] b, int o) {
        return (b[o] & 0xffL) | ((b[o + 1] & 0xffL) << 8) | ((b[o + 2] & 0xffL) << 16) | ((b[o + 3] & 0xffL) << 24);
    }

    @Override
    public void close() throws IOException {
        file.close();
    }
}
