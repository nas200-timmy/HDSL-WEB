package org.hdsl.studio.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 面板交接的能力表：能力由面板给；只有 source=unknown 才允许探针实测一次。 */
class PanelCatalogTest {

    private PanelCatalog catalog() {
        return PanelCatalog.fromHandoff("""
                {"accounts":[{
                  "id":"alibaba|主账户","vendor":"alibaba","label":"主账户",
                  "baseUrl":"https://example.invalid/v1","model":"qwen3.8-max",
                  "apiKey":"sk-test",
                  "models":[
                    {"id":"qwen3.8-max","capabilities":{"vision":true,"reasoning":true,
                      "tools":true,"files":false,"maxContext":1000000,"maxOutput":65536,
                      "source":"catalog"}},
                    {"id":"qwen3.8-text","capabilities":{"vision":false,"reasoning":true,
                      "tools":true,"files":false,"maxContext":131072,"maxOutput":8192,
                      "source":"catalog"}}
                  ]
                }]}
                """);
    }

    @Test
    void capabilitiesComeFromThePanelHandoff() {
        JsonObject caps = catalog().capabilities("panel:alibaba|主账户", "qwen3.8-max");
        assertTrue(caps.get("vision").getAsBoolean());
        assertTrue(caps.get("reasoning").getAsBoolean());
        assertTrue(caps.get("tools").getAsBoolean());
        assertFalse(caps.get("files").getAsBoolean());
        assertEquals(1_000_000, caps.get("maxContext").getAsLong());
        assertEquals(65_536, caps.get("maxOutput").getAsLong());
        assertEquals("catalog", caps.get("source").getAsString());
    }

    @Test
    void unknownServiceStillMatchesByModelId() {
        // 会话里保存的 service id 可能和当前账户 id 不一致：按模型 id 兜底命中
        // 同一份面板数据。
        JsonObject caps = catalog().capabilities("panel:旧账户", "qwen3.8-text");
        assertFalse(caps.get("vision").getAsBoolean());
        assertEquals(131_072, caps.get("maxContext").getAsLong());
        assertEquals("catalog", caps.get("source").getAsString());
    }

    @Test
    void unknownModelStaysConservative() {
        JsonObject caps = catalog().capabilities("panel:alibaba|主账户", "no-such-model");
        assertFalse(caps.get("vision").getAsBoolean());
        assertFalse(caps.get("reasoning").getAsBoolean());
        assertFalse(caps.get("tools").getAsBoolean());
        assertEquals(32_768, caps.get("maxContext").getAsLong());
        assertEquals(4_096, caps.get("maxOutput").getAsLong());
        assertEquals("unknown", caps.get("source").getAsString());
    }

    @Test
    void supportsImageInputUsesPanelVisionFlag() {
        assertTrue(catalog().supportsImageInput("panel:alibaba|主账户", "qwen3.8-max"));
        assertFalse(catalog().supportsImageInput("panel:alibaba|主账户", "qwen3.8-text"));
        assertFalse(catalog().supportsImageInput("panel:alibaba|主账户", "missing"));
    }

    @Test
    void unknownVisionIsProbedOnceAndCached() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        PanelCatalog catalog = new PanelCatalog(PanelAccounts.parseAccounts("""
                {"accounts":[{
                  "id":"alibaba|主账户","vendor":"alibaba","label":"主账户",
                  "baseUrl":"https://example.invalid/v1","model":"qwen3.8-max",
                  "apiKey":"sk-test","models":[
                    {"id":"qwen3.8-max","capabilities":{"vision":true,"source":"catalog"}}
                  ]
                }]}
                """), (account, model) -> {
            calls.incrementAndGet();
            return true;
        });

        assertTrue(catalog.supportsImageInput("panel:alibaba|主账户", "missing"));
        assertTrue(catalog.supportsImageInput("panel:alibaba|主账户", "missing"));
        assertEquals(1, calls.get(), "同一个模型只探一次");
    }

    @Test
    void knownCapabilitiesNeverProbe() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        PanelCatalog catalog = new PanelCatalog(PanelAccounts.parseAccounts("""
                {"accounts":[{
                  "id":"alibaba|主账户","vendor":"alibaba","label":"主账户",
                  "baseUrl":"https://example.invalid/v1","model":"qwen3.8-max",
                  "apiKey":"sk-test","models":[
                    {"id":"qwen3.8-max","capabilities":{"vision":true,"source":"catalog"}},
                    {"id":"qwen3.8-text","capabilities":{"vision":false,"source":"catalog"}}
                  ]
                }]}
                """), (account, model) -> {
            calls.incrementAndGet();
            return true;
        });

        assertTrue(catalog.supportsImageInput("panel:alibaba|主账户", "qwen3.8-max"));
        assertFalse(catalog.supportsImageInput("panel:alibaba|主账户", "qwen3.8-text"));
        assertEquals(0, calls.get(), "面板已经给出确定能力时不要再花钱探");
    }

    @Test
    void modelFlagsSkipUnknownModels() {
        JsonObject flags = catalog().modelFlags("panel:alibaba|主账户",
                List.of("qwen3.8-max", "missing-model"));
        assertTrue(flags.has("qwen3.8-max"));
        assertFalse(flags.has("missing-model"));
        assertEquals(1_000_000,
                flags.getAsJsonObject("qwen3.8-max").get("maxContext").getAsLong());
    }

    @Test
    void legacyHandoffFallsBackToTheDefaultModel() {
        PanelCatalog legacy = PanelCatalog.fromHandoff("""
                {"accounts":[{"id":"old","vendor":"deepseek","label":"旧面板",
                  "baseUrl":"https://example.invalid","model":"deepseek-chat",
                  "apiKey":"sk-test"}]}
                """);
        List<PanelAccounts.ModelInfo> models = legacy.models("panel:old");
        assertEquals(1, models.size());
        assertEquals("deepseek-chat", models.get(0).id());
        assertFalse(models.get(0).capabilities().get("vision").getAsBoolean());
        assertEquals("unknown", models.get(0).capabilities().get("source").getAsString());
    }
}
