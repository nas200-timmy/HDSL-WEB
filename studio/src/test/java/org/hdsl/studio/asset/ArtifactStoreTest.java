package org.hdsl.studio.asset;

import static org.junit.jupiter.api.Assertions.*;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ArtifactStoreTest {

    @TempDir
    Path dir;

    private static byte[] png(Color c) throws Exception {
        BufferedImage img = new BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB);
        var g = img.createGraphics();
        g.setColor(c);
        g.fillRect(0, 0, 64, 48);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "PNG", out);
        return out.toByteArray();
    }

    @Test
    void sameBytesAreStoredOnce() throws Exception {
        ArtifactStore store = new ArtifactStore(dir);
        byte[] bytes = png(Color.RED);
        ArtifactStore.Stored a = store.put(bytes, "image/png");
        ArtifactStore.Stored b = store.put(bytes, "image/png");
        assertEquals(a.sha256(), b.sha256());
        assertEquals(a.relPath(), b.relPath());
        assertTrue(Files.exists(store.resolve(a.relPath())));
    }

    @Test
    void thumbnailsAndDominantColorAreCapturedAtIngest() throws Exception {
        ArtifactStore store = new ArtifactStore(dir);
        ArtifactStore.Stored s = store.put(png(new Color(200, 40, 30)), "image/png");
        assertEquals(64, s.width());
        assertEquals(48, s.height());
        assertNotNull(s.relThumbPath(), "thumbnails are mandatory (§8)");
        assertTrue(Files.exists(store.resolve(s.relThumbPath())));
        assertNotNull(s.dominantColor());
        // a red field must read as red-ish
        int r = Integer.parseInt(s.dominantColor().substring(1, 3), 16);
        int b = Integer.parseInt(s.dominantColor().substring(5, 7), 16);
        assertTrue(r > 150 && b < 100, "dominant color " + s.dominantColor() + " should be red-ish");
    }
}
