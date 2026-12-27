package net.brawlonline.emissary;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** A small empty FAT32 card with folders, for Fat32Image to read and write. */
final class Card {
    private Card() {}

    private static final int SECTOR = 512, RESERVED = 32, FAT_SECTORS = 8, SECTORS = 1024;

    /** The card at `file`; `folders` are nested ("Project+", "pf", "plugins": /Project+/pf/plugins). `mbr`: in a partition. */
    static File make(File file, boolean mbr, String... folders) throws Exception {
        file.getParentFile().mkdirs();
        final int start = mbr ? 64 * SECTOR : 0;
        final byte[] all = new byte[start + SECTORS * SECTOR];
        final ByteBuffer b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
        if (mbr) {
            b.putInt(0x1C6, 64);
            all[0x1FE] = 0x55;
            all[0x1FF] = (byte) 0xAA;
        }
        b.putShort(start + 11, (short) SECTOR);
        all[start + 13] = 1;  // sectors per cluster
        b.putShort(start + 14, (short) RESERVED);
        all[start + 16] = 2;  // FATs
        b.putInt(start + 32, SECTORS);
        b.putInt(start + 36, FAT_SECTORS);
        b.putInt(start + 44, 2);  // the root's cluster
        b.putShort(start + 48, (short) 1);
        System.arraycopy("FAT32   ".getBytes(StandardCharsets.US_ASCII), 0, all, start + 0x52, 8);
        b.putInt(start + SECTOR, 0x41615252);
        b.putInt(start + SECTOR + 484, 0x61417272);
        final int data = start + (RESERVED + 2 * FAT_SECTORS) * SECTOR;
        int cluster = 2;
        for (int fat = 0; fat < 2; fat++) {
            final int at = start + (RESERVED + fat * FAT_SECTORS) * SECTOR;
            b.putInt(at, 0x0FFFFFF8);
            b.putInt(at + 4, 0x0FFFFFFF);
            for (int c = 2; c <= 2 + folders.length; c++) b.putInt(at + c * 4, 0x0FFFFFFF);
        }
        for (String folder : folders) {
            final int at = data + (cluster - 2) * SECTOR;
            final byte[] name = String.format("%-11s", folder.toUpperCase()).getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(name, 0, all, at, 11);
            all[at + 11] = 0x10;
            b.putShort(at + 26, (short) ++cluster);
        }
        try (RandomAccessFile out = new RandomAccessFile(file, "rw")) {
            out.setLength(0);
            out.write(all);
        }
        return file;
    }

    static void put(File card, String path, String text) throws Exception {
        try (Fat32Image image = new Fat32Image(card, true)) {
            image.writeFile(path, text.getBytes(StandardCharsets.UTF_8));
        }
    }

    static String get(File card, String path) throws Exception {
        try (Fat32Image image = new Fat32Image(card)) {
            final byte[] data = image.readFile(path);
            return data == null ? null : new String(data, StandardCharsets.UTF_8);
        }
    }

    /** Project+'s card as the app keeps it: codes for both kinds of play, and the online plugin. */
    static File projectPlus(File file) throws Exception {
        make(file, false, "Project+", "pf", "plugins");
        put(file, "/Project+/RSBE01.GCT", "offline codes");
        put(file, "/Project+/NETPLAY.GCT", "online codes");
        put(file, "/Project+/gc.txt", "code list");
        put(file, "/Project+/pf/plugins/PPOnline.rel", "plugin");
        return file;
    }
}
