package org.hdsl.studio.provider.placeholder;

import com.google.gson.JsonObject;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.hdsl.studio.job.JobState;
import org.hdsl.studio.provider.Capability;
import org.hdsl.studio.provider.GenerateRequest;
import org.hdsl.studio.provider.JobHandle;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.provider.ModelSpec;
import org.hdsl.studio.provider.ProviderException;

/**
 * A deterministic local provider that renders gradient/noise PNGs. It exists so
 * the whole pipeline — queue, idempotency, approval gate, artifact store,
 * lineage, usage — is testable end to end without any API key. Real providers
 * (siliconflow / fal / kling, docs/studio.md §4.1) plug into the same SPI.
 */
public final class PlaceholderProvider implements MediaProvider {

    private static final long PER_IMAGE_CENTS = 2; // ¥0.02 正式
    private static final long PER_IMAGE_CENTS_DRAFT = 1; // ¥0.01 草稿
    private static final long DURATION_MS = 3000;
    private static final long DURATION_MS_DRAFT = 800;

    private final org.hdsl.studio.provider.AssetResolver assetResolver;

    public PlaceholderProvider() {
        this(null);
    }

    public PlaceholderProvider(org.hdsl.studio.provider.AssetResolver assetResolver) {
        this.assetResolver = assetResolver;
    }

    @Override
    public String id() {
        return "placeholder";
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of(Capability.T2I, Capability.INPAINT, Capability.T2V,
                Capability.FLF2V, Capability.TTS);
    }

    @Override
    public List<ModelSpec> models() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", new JsonObject());
        schema.getAsJsonObject("properties").add("prompt",
                prop("string", "提示词"));
        schema.getAsJsonObject("properties").add("size",
                enumProp(new String[]{"1024x1024", "1280x720", "720x1280", "864x1152"}, "尺寸"));
        schema.getAsJsonObject("properties").add("n",
                intProp(1, 4, 1, "张数"));
        schema.getAsJsonObject("properties").add("seed",
                intProp(0, Integer.MAX_VALUE, -1, "种子（-1 随机）"));
        schema.getAsJsonObject("properties").add("quality",
                enumProp(new String[]{"final", "draft"}, "档位：draft 草稿（快而廉）/ final 正式"));

        // 最小 mask 重绘（§2.1 P0）：底图 + mask（白色=重绘区）+ 提示词
        JsonObject inpaintSchema = new JsonObject();
        inpaintSchema.addProperty("type", "object");
        inpaintSchema.add("properties", new JsonObject());
        var ip = inpaintSchema.getAsJsonObject("properties");
        ip.add("imageAssetId", prop("string", "底图素材 id"));
        ip.add("maskPngBase64", prop("string", "mask PNG（base64，白色=重绘区，原图坐标系）"));
        ip.add("prompt", prop("string", "重绘提示词"));
        ip.add("seed", intProp(0, Integer.MAX_VALUE, -1, "种子（-1 随机）"));

        // 视频与音频占位模型：让队列/血缘/播放器全链路可验（§2.2 音频链路留位）
        JsonObject videoSchema = new JsonObject();
        videoSchema.addProperty("type", "object");
        videoSchema.add("properties", new JsonObject());
        var vp = videoSchema.getAsJsonObject("properties");
        vp.add("prompt", prop("string", "视频提示词"));
        vp.add("seconds", intProp(1, 5, 3, "时长（秒）"));
        vp.add("seed", intProp(0, Integer.MAX_VALUE, -1, "种子（-1 随机）"));

        JsonObject flfSchema = videoSchema.deepCopy();
        flfSchema.getAsJsonObject("properties").add("firstAssetId",
                prop("string", "首帧素材 id"));
        flfSchema.getAsJsonObject("properties").add("lastAssetId",
                prop("string", "尾帧素材 id"));

        JsonObject ttsSchema = new JsonObject();
        ttsSchema.addProperty("type", "object");
        ttsSchema.add("properties", new JsonObject());
        var tp = ttsSchema.getAsJsonObject("properties");
        tp.add("text", prop("string", "要说的文本"));
        tp.add("seconds", intProp(1, 10, 3, "时长（秒）"));

        return List.of(
                new ModelSpec("placeholder-video", "1",
                        videoSchema, new JsonObject(),
                        new ModelSpec.Pricing(10, "second"), true, false, null),
                new ModelSpec("placeholder-flf", "1",
                        flfSchema, new JsonObject(),
                        new ModelSpec.Pricing(10, "second"), true, false, null),
                new ModelSpec("placeholder-tts", "1",
                        ttsSchema, new JsonObject(),
                        new ModelSpec.Pricing(1, "second"), true, false, null),
                new ModelSpec("placeholder-1", "1",
                        schema, new JsonObject(),
                        new ModelSpec.Pricing(PER_IMAGE_CENTS, "image"),
                        true, false, null),
                new ModelSpec("placeholder-inpaint", "1",
                        inpaintSchema, new JsonObject(),
                        new ModelSpec.Pricing(PER_IMAGE_CENTS, "image"),
                        true, false, null));
    }

    @Override
    public long estimateCents(GenerateRequest r) {
        return switch (r.capability()) {
            case T2V, FLF2V, TTS -> {
                int seconds = r.params().has("seconds") ? r.params().get("seconds").getAsInt() : 3;
                ModelSpec m = model(r.model());
                yield (m != null ? m.pricing().unitCents() : 10) * seconds;
            }
            default -> {
                boolean draft = r.params().has("quality")
                        && "draft".equals(r.params().get("quality").getAsString());
                yield (draft ? PER_IMAGE_CENTS_DRAFT : PER_IMAGE_CENTS) * n(r);
            }
        };
    }

    private static boolean isDraft(GenerateRequest r) {
        return r.params().has("quality")
                && "draft".equals(r.params().get("quality").getAsString());
    }

    @Override
    public JobHandle submit(GenerateRequest r) {
        return new Handle(r, assetResolver);
    }

    private static int n(GenerateRequest r) {
        return r.params().has("n") ? r.params().get("n").getAsInt() : 1;
    }

    private static JsonObject prop(String type, String title) {
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        o.addProperty("title", title);
        return o;
    }

    private static JsonObject enumProp(String[] values, String title) {
        JsonObject o = prop("string", title);
        com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
        for (String v : values) arr.add(v);
        o.add("enum", arr);
        return o;
    }

    private static JsonObject intProp(int min, int max, int def, String title) {
        JsonObject o = prop("integer", title);
        o.addProperty("minimum", min);
        o.addProperty("maximum", max);
        o.addProperty("default", def);
        return o;
    }

    private static final class Handle implements JobHandle {
        private final String externalId = UUID.randomUUID().toString();
        private final GenerateRequest request;
        private final org.hdsl.studio.provider.AssetResolver assetResolver;
        private final long submittedAt = System.currentTimeMillis();
        private volatile boolean cancelled;

        Handle(GenerateRequest request, org.hdsl.studio.provider.AssetResolver assetResolver) {
            this.request = request;
            this.assetResolver = assetResolver;
        }

        @Override
        public String externalId() {
            return externalId;
        }

        @Override
        public PollResult poll() {
            if (cancelled) return new PollResult(JobState.CANCELLED, 0, null, null, null);
            long elapsed = System.currentTimeMillis() - submittedAt;
            long duration = isDraft(request) ? DURATION_MS_DRAFT : DURATION_MS;
            if (elapsed < 400) {
                return new PollResult(JobState.QUEUED, 0, 1, null, null);
            }
            double progress = Math.min(1.0, (elapsed - 400) / (double) duration);
            return progress >= 1.0
                    ? new PollResult(JobState.DONE, 1, null, null, null)
                    : new PollResult(JobState.RUNNING, progress, null, null, null);
        }

        @Override
        public void cancel() {
            cancelled = true;
        }

        @Override
        public List<ArtifactDraft> collect() throws ProviderException {
            try {
                if (request.capability() == Capability.INPAINT) {
                    return List.of(inpaint());
                }
                if (request.capability() == Capability.T2V) {
                    return List.of(t2v());
                }
                if (request.capability() == Capability.FLF2V) {
                    return List.of(flf2v());
                }
                if (request.capability() == Capability.TTS) {
                    return List.of(tts());
                }
                int count = n(request);
                String prompt = request.params().has("prompt")
                        ? request.params().get("prompt").getAsString() : "";
                String size = request.params().has("size")
                        ? request.params().get("size").getAsString() : "1024x1024";
                String[] wh = size.split("x");
                int w = Integer.parseInt(wh[0]);
                int h = Integer.parseInt(wh[1]);
                long baseSeed = request.params().has("seed")
                        && request.params().get("seed").getAsLong() >= 0
                        ? request.params().get("seed").getAsLong()
                        : new java.util.Random(prompt.hashCode()).nextLong();
                List<ArtifactDraft> out = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    long seed = baseSeed + i;
                    JsonObject params = request.params().deepCopy();
                    params.addProperty("seed", seed);
                    out.add(new ArtifactDraft(render(w, h, seed, prompt), "image/png",
                            prompt, seed, params));
                }
                return out;
            } catch (Exception e) {
                throw new ProviderException("internal", "placeholder render failed", e);
            }
        }

        /**
         * mask 按**原图坐标系**存，按输入尺寸重采样（§11）；白色 = 重绘区。
         * mock 行为：重绘区用种子渐变+颗粒覆盖，其余像素原样保留。
         */
        private ArtifactDraft inpaint() throws Exception {
            JsonObject p = request.params();
            if (assetResolver == null) throw new ProviderException("internal", "无资产解析器");
            byte[] baseBytes = assetResolver.resolve(p.get("imageAssetId").getAsString());
            if (baseBytes == null) {
                throw new ProviderException("invalid_params", "底图素材不存在");
            }
            BufferedImage base = ImageIO.read(new java.io.ByteArrayInputStream(baseBytes));
            byte[] maskBytes = java.util.Base64.getDecoder().decode(
                    p.get("maskPngBase64").getAsString());
            BufferedImage mask = ImageIO.read(new java.io.ByteArrayInputStream(maskBytes));

            String prompt = p.has("prompt") ? p.get("prompt").getAsString() : "";
            long seed = p.has("seed") && p.get("seed").getAsLong() >= 0
                    ? p.get("seed").getAsLong()
                    : new java.util.Random(prompt.hashCode()).nextLong();

            int w = base.getWidth();
            int h = base.getHeight();
            if (mask.getWidth() != w || mask.getHeight() != h) {
                BufferedImage scaled = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY);
                var g2 = scaled.createGraphics();
                g2.drawImage(mask.getScaledInstance(w, h, java.awt.Image.SCALE_SMOOTH), 0, 0, null);
                g2.dispose();
                mask = scaled;
            }

            BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = out.createGraphics();
            g.drawImage(base, 0, 0, null);
            g.dispose();

            java.util.Random rnd = new java.util.Random(seed);
            float hue = rnd.nextFloat();
            Color c1 = Color.getHSBColor(hue, 0.55f, 0.45f);
            Color c2 = Color.getHSBColor((hue + 0.15f) % 1f, 0.5f, 0.8f);
            BufferedImage fill = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D fg = fill.createGraphics();
            fg.setPaint(new java.awt.GradientPaint(0, 0, c1, w, h, c2));
            fg.fillRect(0, 0, w, h);
            for (int i = 0; i < 200; i++) {
                fg.setColor(new Color(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256), 50));
                int r = 4 + rnd.nextInt(30);
                fg.fillOval(rnd.nextInt(w), rnd.nextInt(h), r, r);
            }
            fg.dispose();

            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int maskVal = mask.getRGB(x, y) & 0xFF;
                    if (maskVal > 127) out.setRGB(x, y, fill.getRGB(x, y));
                }
            }

            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            ImageIO.write(out, "PNG", bytes);
            JsonObject params = p.deepCopy();
            params.remove("maskPngBase64"); // mask 是大块数据，不进配方文本
            params.addProperty("seed", seed);
            return new ArtifactDraft(bytes.toByteArray(), "image/png", prompt, seed, params);
        }

        private ArtifactDraft t2v() throws Exception {
            JsonObject p = request.params();
            String prompt = p.has("prompt") ? p.get("prompt").getAsString() : "";
            int seconds = p.has("seconds") ? p.get("seconds").getAsInt() : 3;
            long seed = p.has("seed") && p.get("seed").getAsLong() >= 0
                    ? p.get("seed").getAsLong()
                    : new java.util.Random(prompt.hashCode()).nextLong();
            var frames = PlaceholderAv.hueFrames(seed, 320, 180, seconds * 4);
            JsonObject params = p.deepCopy();
            params.addProperty("seed", seed);
            return new ArtifactDraft(PlaceholderAv.renderGif(frames, 250), "image/gif",
                    prompt, seed, params);
        }

        private ArtifactDraft flf2v() throws Exception {
            JsonObject p = request.params();
            if (assetResolver == null) throw new ProviderException("internal", "无资产解析器");
            byte[] firstBytes = assetResolver.resolve(p.get("firstAssetId").getAsString());
            byte[] lastBytes = assetResolver.resolve(p.get("lastAssetId").getAsString());
            if (firstBytes == null || lastBytes == null) {
                throw new ProviderException("invalid_params", "首尾帧素材不存在");
            }
            BufferedImage first = ImageIO.read(new java.io.ByteArrayInputStream(firstBytes));
            BufferedImage last = ImageIO.read(new java.io.ByteArrayInputStream(lastBytes));
            int seconds = p.has("seconds") ? p.get("seconds").getAsInt() : 3;
            String prompt = p.has("prompt") ? p.get("prompt").getAsString() : "";
            var frames = PlaceholderAv.morphFrames(first, last, seconds * 4);
            return new ArtifactDraft(PlaceholderAv.renderGif(frames, 250), "image/gif",
                    prompt, null, p.deepCopy());
        }

        private ArtifactDraft tts() throws Exception {
            JsonObject p = request.params();
            String text = p.has("text") ? p.get("text").getAsString() : "";
            int seconds = p.has("seconds") ? p.get("seconds").getAsInt() : 3;
            // 音高随文本微调，听起来不是同一条
            float freq = 380 + Math.abs(text.hashCode() % 200);
            return new ArtifactDraft(PlaceholderAv.renderWav(seconds, freq), "audio/wav",
                    text, null, p.deepCopy());
        }

        private static byte[] render(int w, int h, long seed, String prompt) throws Exception {
            // Cap pixels so the mock stays cheap; aspect ratio is preserved.
            double scale = Math.min(1.0, 768.0 / Math.max(w, h));
            int width = Math.max(64, (int) (w * scale));
            int height = Math.max(64, (int) (h * scale));
            BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            java.util.Random rnd = new java.util.Random(seed);
            float hue = rnd.nextFloat();
            Color c1 = Color.getHSBColor(hue, 0.55f, 0.35f);
            Color c2 = Color.getHSBColor((hue + 0.12f) % 1f, 0.45f, 0.75f);
            g.setPaint(new java.awt.GradientPaint(0, 0, c1, width, height, c2));
            g.fillRect(0, 0, width, height);
            // Deterministic grain so two seeds never look alike.
            for (int i = 0; i < 400; i++) {
                g.setColor(new Color(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256), 40));
                int r = 4 + rnd.nextInt(40);
                g.fillOval(rnd.nextInt(width), rnd.nextInt(height), r, r);
            }
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                    RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(new Color(255, 255, 255, 200));
            g.setFont(g.getFont().deriveFont(Math.max(14f, width / 24f)));
            g.drawString("placeholder · seed " + seed, width / 20, height - height / 12);
            g.dispose();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(img, "PNG", out);
            return out.toByteArray();
        }
    }
}
