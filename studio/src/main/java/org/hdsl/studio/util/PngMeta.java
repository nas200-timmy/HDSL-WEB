package org.hdsl.studio.util;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.InflaterInputStream;
import org.jetbrains.annotations.Nullable;

/**
 * "图片即配方"（docs/studio.md §2.7）：解析 PNG 文本块里内嵌的生成参数，
 * 导入时回填 prompt/seed/model。支持 A1111 的 `parameters` 文本块与
 * ComfyUI 的 `prompt`（工作流 JSON）块；解析不出就留空——配方宁缺毋假。
 */
public final class PngMeta {

    public record Recipe(@Nullable String prompt, @Nullable String negativePrompt,
                         @Nullable Long seed, @Nullable String model,
                         @Nullable String rawJson) {}

    /** @return null when there is no embedded recipe. */
    public static @Nullable Recipe extract(byte[] png) {
        try {
            String parameters = null;
            String comfy = null;
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(png));
            byte[] magic = new byte[8];
            in.readFully(magic);
            if ((magic[1] & 0xFF) != 'P' || (magic[2] & 0xFF) != 'N' || (magic[3] & 0xFF) != 'G') {
                return null;
            }
            while (true) {
                int len;
                String type;
                try {
                    len = in.readInt();
                    byte[] t = new byte[4];
                    in.readFully(t);
                    type = new String(t, StandardCharsets.ISO_8859_1);
                } catch (Exception e) {
                    break; // EOF — done
                }
                if (len < 0 || len > 16 * 1024 * 1024) break;
                byte[] data = new byte[len];
                in.readFully(data);
                in.skipBytes(4); // CRC
                if (type.equals("tEXt")) {
                    int nul = indexOf(data, (byte) 0);
                    if (nul > 0) {
                        String key = new String(data, 0, nul, StandardCharsets.ISO_8859_1);
                        String value = new String(data, nul + 1, len - nul - 1,
                                StandardCharsets.ISO_8859_1);
                        if (key.equals("parameters")) parameters = value;
                        if (key.equals("prompt")) comfy = value;
                    }
                } else if (type.equals("iTXt")) {
                    // keyword\0 flag\0 method\0 lang\0 translated\0 text(UTF-8)
                    int nul = indexOf(data, (byte) 0);
                    if (nul > 0 && nul + 2 < len) {
                        String key = new String(data, 0, nul, StandardCharsets.ISO_8859_1);
                        boolean compressed = data[nul + 1] == 1;
                        int p = nul + 3; // skip flag + method
                        int langEnd = indexOf(data, p, (byte) 0);
                        if (langEnd > 0) {
                            int transEnd = indexOf(data, langEnd + 1, (byte) 0);
                            if (transEnd > 0) {
                                byte[] text = new byte[len - transEnd - 1];
                                System.arraycopy(data, transEnd + 1, text, 0, text.length);
                                String value;
                                if (compressed) {
                                    try (InflaterInputStream inf = new InflaterInputStream(
                                            new ByteArrayInputStream(text))) {
                                        value = new String(inf.readAllBytes(),
                                                StandardCharsets.UTF_8);
                                    }
                                } else {
                                    value = new String(text, StandardCharsets.UTF_8);
                                }
                                if (key.equals("parameters")) parameters = value;
                                if (key.equals("prompt")) comfy = value;
                            }
                        }
                    }
                } else if (type.equals("zTXt")) {
                    int nul = indexOf(data, (byte) 0);
                    if (nul > 0 && data[nul + 1] == 0) {
                        String key = new String(data, 0, nul, StandardCharsets.ISO_8859_1);
                        byte[] compressed = new byte[len - nul - 2];
                        System.arraycopy(data, nul + 2, compressed, 0, compressed.length);
                        try (InflaterInputStream inf = new InflaterInputStream(
                                new ByteArrayInputStream(compressed))) {
                            String value = new String(inf.readAllBytes(),
                                    StandardCharsets.ISO_8859_1);
                            if (key.equals("parameters")) parameters = value;
                            if (key.equals("prompt")) comfy = value;
                        }
                    }
                }
                if (type.equals("IEND")) break;
            }
            if (parameters != null) return parseA1111(parameters);
            if (comfy != null) return parseComfy(comfy);
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /** A1111: prompt \n Negative prompt: ... \n Steps: 20, Seed: 42, Model: x, ... */
    private static Recipe parseA1111(String text) {
        String prompt = null;
        String negative = null;
        Long seed = null;
        String model = null;
        int negIdx = text.indexOf("\nNegative prompt:");
        int stepsIdx = text.indexOf("\nSteps:");
        String head = negIdx >= 0 ? text.substring(0, negIdx)
                : stepsIdx >= 0 ? text.substring(0, stepsIdx) : text;
        prompt = head.strip();
        if (negIdx >= 0) {
            int end = stepsIdx >= 0 ? stepsIdx : text.length();
            negative = text.substring(negIdx + "\nNegative prompt:".length(), end).strip();
        }
        if (stepsIdx >= 0) {
            for (String kv : text.substring(stepsIdx + 1).split(",")) {
                String[] pair = kv.split(":", 2);
                if (pair.length != 2) continue;
                String k = pair[0].strip();
                String v = pair[1].strip();
                if (k.equals("Seed")) {
                    try {
                        seed = Long.parseLong(v);
                    } catch (NumberFormatException ignored) {
                    }
                }
                if (k.equals("Model")) model = v;
            }
        }
        return new Recipe(prompt, negative, seed, model, null);
    }

    /** ComfyUI: workflow JSON; take the positive CLIPTextEncode as prompt. */
    private static Recipe parseComfy(String json) {
        try {
            JsonObject workflow = JsonParser.parseString(json).getAsJsonObject();
            String positive = null;
            String negative = null;
            Long seed = null;
            String model = null;
            for (var entry : workflow.entrySet()) {
                if (!entry.getValue().isJsonObject()) continue;
                JsonObject node = entry.getValue().getAsJsonObject();
                String type = node.has("class_type") ? node.get("class_type").getAsString() : "";
                JsonObject inputs = node.has("inputs") && node.get("inputs").isJsonObject()
                        ? node.getAsJsonObject("inputs") : null;
                if (inputs == null) continue;
                if (type.equals("CLIPTextEncode") && inputs.has("text")) {
                    String text = inputs.get("text").getAsString();
                    if (positive == null) positive = text;
                    else if (negative == null) negative = text;
                }
                if (type.equals("KSampler") && inputs.has("seed")) {
                    seed = inputs.get("seed").getAsLong();
                }
                if (type.equals("CheckpointLoaderSimple") && inputs.has("ckpt_name")) {
                    model = inputs.get("ckpt_name").getAsString();
                }
            }
            return new Recipe(positive, negative, seed, model, json);
        } catch (Exception e) {
            return null;
        }
    }

    private static int indexOf(byte[] data, byte b) {
        return indexOf(data, 0, b);
    }

    private static int indexOf(byte[] data, int from, byte b) {
        for (int i = from; i < data.length; i++) if (data[i] == b) return i;
        return -1;
    }
}
