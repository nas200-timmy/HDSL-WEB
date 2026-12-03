package org.hdsl.studio.asset;

import static org.junit.jupiter.api.Assertions.*;

import java.awt.Color;
import java.awt.image.BufferedImage;
import org.junit.jupiter.api.Test;

class PHashTest {

    private static BufferedImage gradient(Color c1, Color c2, int w, int h) {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float t = x / (float) w;
                img.setRGB(x, y, new Color(
                        (int) (c1.getRed() + (c2.getRed() - c1.getRed()) * t),
                        (int) (c1.getGreen() + (c2.getGreen() - c1.getGreen()) * t),
                        (int) (c1.getBlue() + (c2.getBlue() - c1.getBlue()) * t)).getRGB());
            }
        }
        return img;
    }

    @Test
    void identicalImagesHaveZeroDistance() {
        BufferedImage a = gradient(Color.BLACK, Color.WHITE, 128, 96);
        assertEquals(0, Long.bitCount(ArtifactStore.aHash(a) ^ ArtifactStore.aHash(a)));
    }

    @Test
    void similarImagesHaveSmallDistance() {
        BufferedImage a = gradient(Color.BLACK, Color.WHITE, 128, 96);
        BufferedImage b = gradient(Color.BLACK, new Color(240, 240, 240), 256, 192); // 缩放+微调
        int dist = Long.bitCount(ArtifactStore.aHash(a) ^ ArtifactStore.aHash(b));
        assertTrue(dist <= 10, "同类渐变距离应 ≤10，实际 " + dist);
    }

    @Test
    void differentImagesHaveLargerDistance() {
        BufferedImage a = gradient(Color.BLACK, Color.WHITE, 128, 96);
        BufferedImage b = new BufferedImage(128, 96, BufferedImage.TYPE_INT_RGB);
        var rnd = new java.util.Random(1);
        for (int i = 0; i < b.getWidth() * b.getHeight(); i++) {
            b.setRGB(i % b.getWidth(), i / b.getWidth(), rnd.nextInt(256) << 16);
        }
        int dist = Long.bitCount(ArtifactStore.aHash(a) ^ ArtifactStore.aHash(b));
        assertTrue(dist > 5, "无关图距离应拉开，实际 " + dist);
    }
}
