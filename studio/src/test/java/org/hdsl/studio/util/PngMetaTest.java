package org.hdsl.studio.util;

import static org.junit.jupiter.api.Assertions.*;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

/** "图片即配方"（§2.7）：内嵌参数解析。 */
class PngMetaTest {

    /** Hand-assemble a PNG with an A1111 `parameters` tEXt chunk. */
    private static byte[] pngWithTextChunk(String key, String value) throws Exception {
        BufferedImage img = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream rawPng = new ByteArrayOutputStream();
        ImageIO.write(img, "PNG", rawPng);
        byte[] png = rawPng.toByteArray();

        byte[] chunkData = (key + "\0" + value).getBytes(StandardCharsets.ISO_8859_1);
        CRC32 crc = new CRC32();
        crc.update("tEXt".getBytes(StandardCharsets.ISO_8859_1));
        crc.update(chunkData);

        ByteArrayOutputStream chunk = new ByteArrayOutputStream();
        writeInt(chunk, chunkData.length);
        chunk.write("tEXt".getBytes(StandardCharsets.ISO_8859_1));
        chunk.write(chunkData);
        writeInt(chunk, (int) crc.getValue());

        // insert before IEND (last 12 bytes)
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(png, 0, png.length - 12);
        out.write(chunk.toByteArray());
        out.write(png, png.length - 12, 12);
        return out.toByteArray();
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        out.write((v >> 24) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    @Test
    void parsesA1111Parameters() throws Exception {
        String params = "a dog in the snow, film grain\n"
                + "Negative prompt: blurry, watermark\n"
                + "Steps: 20, Sampler: Euler a, Seed: 12345678, Model: sd_xl_base_1.0, CFG scale: 7";
        PngMeta.Recipe recipe = PngMeta.extract(pngWithTextChunk("parameters", params));
        assertNotNull(recipe);
        assertEquals("a dog in the snow, film grain", recipe.prompt());
        assertEquals("blurry, watermark", recipe.negativePrompt());
        assertEquals(12345678L, recipe.seed());
        assertEquals("sd_xl_base_1.0", recipe.model());
    }

    @Test
    void parsesComfyPromptJson() throws Exception {
        String workflow = """
                {"6": {"class_type": "CLIPTextEncode", "inputs": {"text": "一只柴犬"}},
                 "7": {"class_type": "CLIPTextEncode", "inputs": {"text": "低画质"}},
                 "3": {"class_type": "KSampler", "inputs": {"seed": 42}},
                 "4": {"class_type": "CheckpointLoaderSimple", "inputs": {"ckpt_name": "sdxl.safetensors"}}}
                """;
        // 中文元数据实际走 iTXt（UTF-8）：keyword\0 flag\0 method\0 lang\0 translated\0 text
        PngMeta.Recipe recipe = PngMeta.extract(pngWithItxtChunk("prompt", workflow));
        assertNotNull(recipe);
        assertEquals("一只柴犬", recipe.prompt());
        assertEquals("低画质", recipe.negativePrompt());
        assertEquals(42L, recipe.seed());
        assertEquals("sdxl.safetensors", recipe.model());
    }

    private static byte[] pngWithItxtChunk(String key, String value) throws Exception {
        BufferedImage img = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream rawPng = new ByteArrayOutputStream();
        ImageIO.write(img, "PNG", rawPng);
        byte[] png = rawPng.toByteArray();

        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        payload.write(key.getBytes(StandardCharsets.ISO_8859_1));
        payload.write(0); // keyword 结束
        payload.write(0); // 不压缩
        payload.write(0); // method
        payload.write(0); // language 空
        payload.write(0); // translated 空
        payload.write(value.getBytes(StandardCharsets.UTF_8));
        byte[] chunkData = payload.toByteArray();

        CRC32 crc = new CRC32();
        crc.update("iTXt".getBytes(StandardCharsets.ISO_8859_1));
        crc.update(chunkData);
        ByteArrayOutputStream chunk = new ByteArrayOutputStream();
        writeInt(chunk, chunkData.length);
        chunk.write("iTXt".getBytes(StandardCharsets.ISO_8859_1));
        chunk.write(chunkData);
        writeInt(chunk, (int) crc.getValue());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(png, 0, png.length - 12);
        out.write(chunk.toByteArray());
        out.write(png, png.length - 12, 12);
        return out.toByteArray();
    }

    @Test
    void plainPngYieldsNull() throws Exception {
        BufferedImage img = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "PNG", out);
        assertNull(PngMeta.extract(out.toByteArray()));
    }
}
