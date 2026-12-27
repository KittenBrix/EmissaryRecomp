package net.brawlonline.emissary;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.util.Random;

/** The SD card's own files: read, written and replaced without touching the others. */
public class Fat32ImageTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void filesAreReadBackFromEitherKindOfCard() throws Exception {
        for (boolean mbr : new boolean[] {false, true}) {
            final File card = Card.make(new File(folder.getRoot(), "sd" + mbr), mbr, "Project+", "pf", "plugins");
            final byte[] big = new byte[5000];
            new Random(3).nextBytes(big);
            try (Fat32Image image = new Fat32Image(card, true)) {
                image.writeFile("/Project+/pf/plugins/PPOnline.rel", big);
                image.writeFile("/Project+/gc.txt", "one".getBytes());
            }
            try (Fat32Image image = new Fat32Image(card)) {
                assertArrayEquals(big, image.readFile("/project+/PF/plugins/pponline.REL"));
                assertNull(image.readFile("/Project+/nothing.txt"));
                assertNull(image.readFile("/other/gc.txt"));
            }
            assertEquals("one", Card.get(card, "/Project+/gc.txt"));
        }
    }

    @Test
    public void aFileIsReplacedAndItsRoomUsedAgain() throws Exception {
        final File card = Card.make(new File(folder.getRoot(), "sd"), false, "Project+");
        Card.put(card, "/Project+/gc.txt", "beside it");
        // The card holds about 970 clusters: without the old one's room this could not be written so often.
        for (int i = 0; i < 40; i++) Card.put(card, "/Project+/PPOnline.rel", (i + ";").repeat(20_000));
        assertEquals("39;".repeat(20_000), Card.get(card, "/Project+/PPOnline.rel"));
        assertEquals("beside it", Card.get(card, "/Project+/gc.txt"));
    }

    @Test
    public void whatIsNoCardSaysSo() throws Exception {
        final File no = folder.newFile("no");
        java.nio.file.Files.write(no.toPath(), new byte[4096]);
        assertThrows(IOException.class, () -> new Fat32Image(no));
        final File card = Card.make(new File(folder.getRoot(), "sd"), false, "Project+");
        assertThrows(IOException.class, () -> Card.put(card, "/pf/a.txt", "a"));
    }
}
