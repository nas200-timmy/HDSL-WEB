package org.hdsl.studio.asset;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import javax.imageio.ImageIO;
import org.hdsl.studio.util.Hashes;
import org.jetbrains.annotations.Nullable;

/**
 * Content-addressed artifact store (docs/studio.md §5): one sha256 is stored
 * exactly once, thumbnails are mandatory, and the dominant color is captured at
 * ingest for Eagle-style color filtering.
 */
public final class ArtifactStore {

    public record Stored(String sha256, String relPath, @Nullable String relThumbPath,
                         @Nullable Integer width, @Nullable Integer height,
                         @Nullable String dominantColor, @Nullable Long phash) {}

    private final Path root;

    public ArtifactStore(Path dataRoot) throws java.io.IOException {
        this.root = dataRoot.resolve("assets");
        Files.createDirectories(root.resolve(".thumbs"));
    }

    public Path root() {
        return root;
    }

    public Stored put(byte[] bytes, String mime) throws java.io.IOException {
        String sha = Hashes.sha256Hex(bytes);
        String ext = extension(mime);
        String rel = sha.substring(0, 2) + "/" + sha.substring(2, 4) + "/" + sha + ext;
        Path file = root.resolve(rel);
        if (!Files.exists(file)) {
            Files.createDirectories(file.getParent());
            Files.write(file, bytes);
        }

        Integer width = null;
        Integer height = null;
        String color = null;
        Long phash = null;
        String relThumb = null;
        if (mime.startsWith("image/")) {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(bytes));
            if (img != null) {
                width = img.getWidth();
                height = img.getHeight();
                color = dominantColor(img);
                phash = aHash(img);
                relThumb = ".thumbs/" + sha.substring(0, 2) + "/" + sha.substring(2, 4)
                        + "/" + sha + ".png";
                Path thumb = root.resolve(relThumb);
                if (!Files.exists(thumb)) {
                    Files.createDirectories(thumb.getParent());
                    writeThumb(img, thumb);
                }
            }
        }
        return new Stored(sha, rel, relThumb, width, height, color, phash);
    }

    public Path resolve(String relPath) {
        // relPath always comes from the database (built from a sha256), never
        // from a request path segment.
        return root.resolve(relPath).normalize();
    }

    private static String extension(String mime) {
        return switch (mime) {
            case "image/png" -> ".png";
            case "image/jpeg" -> ".jpg";
            case "image/webp" -> ".webp";
            case "image/gif" -> ".gif";
            case "video/mp4" -> ".mp4";
            case "video/webm" -> ".webm";
            case "video/quicktime" -> ".mov";
            case "video/x-matroska" -> ".mkv";
            case "audio/mpeg" -> ".mp3";
            case "audio/wav" -> ".wav";
            case "audio/mp4", "audio/x-m4a" -> ".m4a";
            case "audio/ogg" -> ".ogg";
            case "text/plain" -> ".txt";
            case "text/markdown" -> ".md";
            case "text/csv" -> ".csv";
            case "application/json" -> ".json";
            case "application/pdf" -> ".pdf";
            default -> ".bin";
        };
    }

    private static void writeThumb(BufferedImage img, Path thumb) throws java.io.IOException {
        double scale = Math.min(1.0, 512.0 / Math.max(img.getWidth(), img.getHeight()));
        int w = Math.max(1, (int) (img.getWidth() * scale));
        int h = Math.max(1, (int) (img.getHeight() * scale));
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.drawImage(img.getScaledInstance(w, h, java.awt.Image.SCALE_SMOOTH), 0, 0, null);
        g.dispose();
        ImageIO.write(out, "PNG", thumb.toFile());
    }

    /** 8×8 灰度均值哈希：64 位，汉明距离即相似度（§2.12 P2 提前落地）。 */
    public static long aHash(BufferedImage img) {
        BufferedImage small = new BufferedImage(8, 8, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D g = small.createGraphics();
        g.drawImage(img.getScaledInstance(8, 8, java.awt.Image.SCALE_AREA_AVERAGING), 0, 0, null);
        g.dispose();
        long sum = 0;
        int[] gray = new int[64];
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                gray[y * 8 + x] = small.getRGB(x, y) & 0xFF;
                sum += gray[y * 8 + x];
            }
        }
        long mean = sum / 64;
        long hash = 0;
        for (int i = 0; i < 64; i++) {
            if (gray[i] >= mean) hash |= 1L << i;
        }
        return hash;
    }

    private static String dominantColor(BufferedImage img) {
        BufferedImage small = new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = small.createGraphics();
        g.drawImage(img.getScaledInstance(16, 16, java.awt.Image.SCALE_AREA_AVERAGING), 0, 0, null);
        g.dispose();
        long r = 0, gg = 0, b = 0;
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                int rgb = small.getRGB(x, y);
                r += (rgb >> 16) & 0xFF;
                gg += (rgb >> 8) & 0xFF;
                b += rgb & 0xFF;
            }
        }
        int n = 256;
        return String.format(Locale.ROOT, "#%02x%02x%02x", (int) (r / n), (int) (gg / n), (int) (b / n));
    }
}
