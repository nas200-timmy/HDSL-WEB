package org.hdsl.studio.provider.placeholder;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import org.hdsl.studio.provider.ProviderException;

/**
 * 占位视频/音频渲染：T2V 产出旋转色相的动画 GIF（攒出一帧一变的"视频"），
 * FLF2V 在首尾帧之间做线性混合，TTS 产出一段正弦音 WAV。真模型接入前，
 * 让队列/血缘/播放器全链路可验。
 */
final class PlaceholderAv {

    private PlaceholderAv() {}

    static byte[] renderGif(List<BufferedImage> frames, int frameDelayMs) throws Exception {
        if (frames.isEmpty()) throw new IllegalArgumentException("no frames");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageWriter writer = ImageIO.getImageWritersBySuffix("gif").next();
        MemoryCacheImageOutputStream stream = new MemoryCacheImageOutputStream(out);
        writer.setOutput(stream);
        writer.prepareWriteSequence(null);
        for (int i = 0; i < frames.size(); i++) {
            var image = frames.get(i);
            var param = writer.getDefaultWriteParam();
            // GIF 元数据：循环 + 帧延迟（Netscape 扩展写一次）
            IIOMetadata meta = writer.getDefaultImageMetadata(
                    javax.imageio.ImageTypeSpecifier.createFromRenderedImage(image), param);
            String format = meta.getNativeMetadataFormatName();
            IIOMetadataNode root = (IIOMetadataNode) meta.getAsTree(format);
            if (i == 0) {
                IIOMetadataNode appExt = new IIOMetadataNode("ApplicationExtensions");
                IIOMetadataNode app = new IIOMetadataNode("ApplicationExtension");
                app.setAttribute("applicationID", "NETSCAPE");
                app.setAttribute("authenticationCode", "2.0");
                app.setUserObject(new byte[]{1, 0, 0});
                appExt.appendChild(app);
                root.appendChild(appExt);
            }
            IIOMetadataNode gce = new IIOMetadataNode("GraphicControlExtension");
            gce.setAttribute("disposalMethod", "none");
            gce.setAttribute("userInputFlag", "FALSE");
            gce.setAttribute("transparentColorFlag", "FALSE");
            gce.setAttribute("delayTime", String.valueOf(Math.max(1, frameDelayMs / 10)));
            gce.setAttribute("transparentColorIndex", "0");
            root.appendChild(gce);
            meta.setFromTree(format, root);
            writer.writeToSequence(new javax.imageio.IIOImage(image, null, meta), param);
        }
        writer.endWriteSequence();
        stream.close();
        writer.dispose();
        return out.toByteArray();
    }

    /** 种子驱动的色相旋转帧序列（T2V 占位）。 */
    static List<BufferedImage> hueFrames(long seed, int w, int h, int count) {
        List<BufferedImage> frames = new ArrayList<>();
        java.util.Random rnd = new java.util.Random(seed);
        float baseHue = rnd.nextFloat();
        for (int i = 0; i < count; i++) {
            float hue = (baseHue + i * 0.08f) % 1f;
            BufferedImage f = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = f.createGraphics();
            g.setPaint(new java.awt.GradientPaint(0, 0,
                    Color.getHSBColor(hue, 0.55f, 0.4f), w, h,
                    Color.getHSBColor((hue + 0.15f) % 1f, 0.5f, 0.8f)));
            g.fillRect(0, 0, w, h);
            g.setColor(new Color(255, 255, 255, 180));
            g.drawString("t=" + i, 8, h - 8);
            g.dispose();
            frames.add(f);
        }
        return frames;
    }

    /** 首尾帧之间的线性混合序列（FLF2V 占位）。 */
    static List<BufferedImage> morphFrames(BufferedImage first, BufferedImage last, int count) {
        int w = first.getWidth();
        int h = first.getHeight();
        BufferedImage scaledLast = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        var sg = scaledLast.createGraphics();
        sg.drawImage(last.getScaledInstance(w, h, java.awt.Image.SCALE_SMOOTH), 0, 0, null);
        sg.dispose();
        List<BufferedImage> frames = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            float t = i / (float) (count - 1);
            BufferedImage f = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int a = first.getRGB(x, y);
                    int b = scaledLast.getRGB(x, y);
                    int r = (int) (((a >> 16) & 0xFF) * (1 - t) + ((b >> 16) & 0xFF) * t);
                    int gg = (int) (((a >> 8) & 0xFF) * (1 - t) + ((b >> 8) & 0xFF) * t);
                    int bb = (int) ((a & 0xFF) * (1 - t) + (b & 0xFF) * t);
                    f.setRGB(x, y, (r << 16) | (gg << 8) | bb);
                }
            }
            frames.add(f);
        }
        return frames;
    }

    /** 正弦音 WAV（TTS 占位）：440Hz 左右的提示音，时长可配。 */
    static byte[] renderWav(int seconds, float freq) throws Exception {
        int sampleRate = 16000;
        int n = seconds * sampleRate;
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        for (int i = 0; i < n; i++) {
            double t = i / (double) sampleRate;
            double env = Math.min(1, Math.min(t * 20, (seconds - t) * 5)); // 起音/释音
            short sample = (short) (Math.sin(2 * Math.PI * freq * t) * 12000 * env);
            data.write(sample & 0xFF);
            data.write((sample >> 8) & 0xFF);
        }
        byte[] pcm = data.toByteArray();
        ByteArrayOutputStream wav = new ByteArrayOutputStream();
        wav.write("RIFF".getBytes());
        writeIntLE(wav, 36 + pcm.length);
        wav.write("WAVE".getBytes());
        wav.write("fmt ".getBytes());
        writeIntLE(wav, 16);
        writeShortLE(wav, 1); // PCM
        writeShortLE(wav, 1); // mono
        writeIntLE(wav, sampleRate);
        writeIntLE(wav, sampleRate * 2);
        writeShortLE(wav, 2);
        writeShortLE(wav, 16);
        wav.write("data".getBytes());
        writeIntLE(wav, pcm.length);
        wav.write(pcm);
        return wav.toByteArray();
    }

    private static void writeIntLE(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 24) & 0xFF);
    }

    private static void writeShortLE(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
    }
}
