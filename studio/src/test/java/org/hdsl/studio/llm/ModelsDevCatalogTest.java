package org.hdsl.studio.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** models.dev 目录查表：能力继承不能编造，也必须在别名/模型 id 下都能命中。 */
class ModelsDevCatalogTest {

    @TempDir
    Path dir;

    private ModelsDevCatalog catalog() {
        return new ModelsDevCatalog(dir, url -> """
                {"alibaba":{"name":"Alibaba","models":{
                  "qwen3.8-max":{"attachment":true,"reasoning":true,"tool_call":true,
                    "limit":{"context":1000000,"output":65536}},
                  "qwen3.8-text":{"attachment":false,"reasoning":true,"tool_call":true,
                    "limit":{"context":131072,"output":8192}}}}}
                """);
    }

    @Test
    void servicesCapabilitiesComeFromCatalog() {
        JsonObject caps = catalog().capabilities("qwen", "qwen3.8-max");
        assertTrue(caps.get("vision").getAsBoolean());
        assertTrue(caps.get("reasoning").getAsBoolean());
        assertTrue(caps.get("tools").getAsBoolean());
        assertFalse(caps.get("files").getAsBoolean());
        assertEquals(1_000_000, caps.get("maxContext").getAsLong());
        assertEquals(65_536, caps.get("maxOutput").getAsLong());
        assertEquals("catalog", caps.get("source").getAsString());

        // 面板账户 id 是 panel:<account>，靠模型 id 全目录兜底。
        JsonObject panel = catalog().capabilities("panel:自定义账户", "qwen3.8-text");
        assertFalse(panel.get("vision").getAsBoolean());
        assertEquals(131_072, panel.get("maxContext").getAsLong());
        assertEquals("catalog", panel.get("source").getAsString());
    }

    @Test
    void unknownModelStaysConservative() {
        JsonObject caps = catalog().capabilities("qwen", "no-such-model");
        assertFalse(caps.get("vision").getAsBoolean());
        assertFalse(caps.get("reasoning").getAsBoolean());
        assertFalse(caps.get("tools").getAsBoolean());
        assertEquals(0, caps.get("maxContext").getAsLong());
        assertEquals(0, caps.get("maxOutput").getAsLong());
        assertEquals("unknown", caps.get("source").getAsString());
    }

    @Test
    void modelFlagsAlsoCarryContextForThePicker() {
        JsonObject flags = catalog().modelFlags("qwen",
                List.of("qwen3.8-max", "missing-model"));
        assertTrue(flags.has("qwen3.8-max"));
        assertFalse(flags.has("missing-model"));
        JsonObject caps = flags.getAsJsonObject("qwen3.8-max");
        assertEquals(1_000_000, caps.get("maxContext").getAsLong());
        assertEquals("catalog", caps.get("source").getAsString());
    }
}
