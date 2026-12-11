package net.brawlonline.emissary;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;

/**
 * The player's Brawl disc image into the app's extracted disc (GameActivity.gameDir: sys/, files/ and the data
 * partition's ticket, TMD and certificates), which EmissaryRecomp and the app's Dolphin both boot. Only an unmodified
 * NTSC-U Rev 1 or Rev 2 (WiiDisc.problem, and every cluster against its hashes while extracting). The disc already
 * there is replaced only once the new one is extracted in full. Used by the launcher's Settings > Game > Brawl Disc
 * Image (LauncherEndpoints: showOpenDialog, checkValidIso) and the setup screen.
 */
final class DiscImport {
    private DiscImport() {}

    interface Progress {
        void update(String title, int revision, int done, int total, String path) throws IOException;
    }

    static boolean imported(Context c) {
        return new File(GameActivity.gameDir(c), "sys/main.dol").isFile();
    }

    static void run(Context c, Uri uri, Progress progress) throws IOException {
        final File target = GameActivity.gameDir(c);
        final File partial = new File(GameActivity.dataDir(c), "game.partial");
        Online.deleteRecursively(partial);
        try (ParcelFileDescriptor fd = c.getContentResolver().openFileDescriptor(uri, "r")) {
            if (fd == null) throw new IOException("cannot open the file");
            try (FileInputStream in = new FileInputStream(fd.getFileDescriptor());
                 FileChannel channel = in.getChannel();
                 WiiDisc disc = new WiiDisc(channel)) {
                final String problem = disc.problem();
                if (!problem.isEmpty()) throw new IOException(problem);
                disc.extract(partial, (done, total, path) -> progress.update(disc.title, disc.revision, done, total, path));
                disc.writePartitionFiles(partial);
            }
        } catch (IOException e) {
            Online.deleteRecursively(partial);
            throw e;
        }
        Online.deleteRecursively(target);
        if (!partial.renameTo(target)) throw new IOException("cannot move the extracted disc into place");
    }
}
