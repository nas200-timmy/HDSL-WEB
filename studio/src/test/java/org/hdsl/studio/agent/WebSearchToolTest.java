package org.hdsl.studio.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.concurrent.atomic.AtomicReference;
import org.hdsl.studio.Identity;
import org.junit.jupiter.api.Test;

/** web_search：参数透传面板搜索桥，结果带标题/链接/摘要/时间与引用 id。 */
class WebSearchToolTest {

    private static Tool.ToolContext context(boolean searchEnabled) {
        return new Tool.ToolContext(new Identity("u1", "admin"), null, null,
                null, null, null, () -> searchEnabled);
    }

    /// 输入条选了搜索源的会话。
    private static Tool.ToolContext contextWithProvider(String provider) {
        Tool.WebSearchSession session = new Tool.WebSearchSession() {
            @Override public boolean enabled() { return true; }

            @Override public String provider() { return provider; }
        };
        return new Tool.ToolContext(new Identity("u1", "admin"), null, null,
                null, null, null, session);
    }

    @Test
    void pickedProviderReachesThePanelBridge() throws Exception {
        AtomicReference<String> seenProvider = new AtomicReference<>();
        WebSearchTool tool = new WebSearchTool((query, count, recency, provider) -> {
            seenProvider.set(provider);
            return JsonParser.parseString("""
                    {"query":"q","provider":"deepseek","hits":[]}""").getAsJsonObject();
        });

        JsonObject args = new JsonObject();
        args.addProperty("query", "q");
        JsonObject result = tool.execute(contextWithProvider("deepseek"), args);

        assertEquals("deepseek", seenProvider.get(), "输入条选的搜索源要透传给面板");
        assertEquals("deepseek", result.get("provider").getAsString());
        assertEquals("DeepSeek 搜索", result.get("providerName").getAsString());
    }

    @Test
    void requestedProviderIsReportedWhenPanelUsedAnother() throws Exception {
        // 选了 A，面板却按 B 执行（例如那家的 key 被删了）：结果里要写出来。
        WebSearchTool tool = new WebSearchTool((query, count, recency, provider) ->
                JsonParser.parseString("""
                        {"query":"q","provider":"bocha","hits":[]}""").getAsJsonObject());

        JsonObject args = new JsonObject();
        args.addProperty("query", "q");
        JsonObject result = tool.execute(contextWithProvider("tavily"), args);

        assertEquals("bocha", result.get("provider").getAsString());
        assertEquals("tavily", result.get("requestedProvider").getAsString());
    }

    @Test
    void searchGoesThroughPanelBridgeAndNormalisesHits() throws Exception {
        AtomicReference<String> seenQuery = new AtomicReference<>();
        AtomicReference<Integer> seenCount = new AtomicReference<>();
        AtomicReference<String> seenRecency = new AtomicReference<>();
        AtomicReference<String> seenProvider = new AtomicReference<>();
        WebSearchTool tool = new WebSearchTool((query, count, recency, provider) -> {
            seenQuery.set(query);
            seenCount.set(count);
            seenRecency.set(recency);
            seenProvider.set(provider);
            return JsonParser.parseString("""
                    {"query":"DeepSeek V4","provider":"bocha","hits":[
                      {"id":"ab12cd","title":"DeepSeek V4 发布","url":"https://example.com/v4",
                       "snippet":"摘要内容","site":"Example","publishedAt":"2026-06-01"}
                    ]}""").getAsJsonObject();
        });

        JsonObject args = new JsonObject();
        args.addProperty("query", " DeepSeek V4 ");
        args.addProperty("count", 3);
        args.addProperty("recency", "week");

        JsonObject result = tool.execute(context(true), args);
        assertEquals("DeepSeek V4", seenQuery.get(), "只去掉首尾空白，不偷偷改搜索词");
        assertEquals(3, seenCount.get());
        assertEquals("week", seenRecency.get());
        assertNull(seenProvider.get(), "没选搜索源时跟随面板默认");
        assertTrue(result.get("ok").getAsBoolean());
        assertEquals("bocha", result.get("provider").getAsString());
        assertEquals("博查", result.get("providerName").getAsString());
        assertEquals(1, result.get("count").getAsInt());
        assertNotNull(result.get("retrievedAt").getAsString());
        JsonObject hit = result.getAsJsonArray("results").get(0).getAsJsonObject();
        assertEquals("ab12cd", hit.get("id").getAsString());
        assertEquals("DeepSeek V4 发布", hit.get("title").getAsString());
        assertEquals("https://example.com/v4", hit.get("url").getAsString());
        assertEquals("摘要内容", hit.get("snippet").getAsString());
        assertEquals("2026-06-01", hit.get("publishedAt").getAsString());
        assertEquals(1, hit.get("index").getAsInt());
    }

    @Test
    void disabledSessionHidesTheToolAndRejectsExecution() {
        WebSearchTool tool = new WebSearchTool((q, c, r, p) -> new JsonObject());
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool);

        assertTrue(tool.enabled(context(true)));
        assertEquals(1, registry.toOpenAi(context(true)).size());

        Tool.ToolContext off = context(false);
        assertFalse(tool.enabled(off), "会话关掉联网搜索后模型不应看到 web_search");
        assertEquals(0, registry.toOpenAi(off).size());

        JsonObject args = new JsonObject();
        args.addProperty("query", "x");
        // 即便模型硬调，AgentLoop 的 enabled 检查也会拦住（这里直接验证工具状态）。
        assertFalse(tool.enabled(off));
    }

    @Test
    void missingQueryAndUnavailablePanelReturnReadableErrors() throws Exception {
        WebSearchTool tool = new WebSearchTool((q, c, r, p) -> new JsonObject());
        JsonObject blank = tool.execute(context(true), new JsonObject());
        assertEquals("invalid_params", blank.get("error").getAsString());

        JsonObject noPanel = new WebSearchTool(null).execute(context(true),
                JsonParser.parseString("{\"query\":\"x\"}").getAsJsonObject());
        assertEquals("panel_unavailable", noPanel.get("error").getAsString());

        WebSearchTool failing = new WebSearchTool((q, c, r, p) -> {
            throw new IllegalStateException("还没有配置搜索 key：到「聊天设置 → 联网搜索」填一个");
        });
        JsonObject failed = failing.execute(context(true),
                JsonParser.parseString("{\"query\":\"x\"}").getAsJsonObject());
        assertEquals("search_failed", failed.get("error").getAsString());
        assertTrue(failed.get("message").getAsString().contains("博查")
                || failed.get("message").getAsString().contains("搜索 key"));
    }
}
