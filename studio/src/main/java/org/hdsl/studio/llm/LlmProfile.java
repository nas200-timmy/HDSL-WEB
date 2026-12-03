package org.hdsl.studio.llm;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Built-in OpenAI-compatible LLM profiles (docs/studio.md §4.2): the three
 * Chinese providers differ only in base_url and model id. Users add keys per
 * profile; base_url can be overridden (mirror/relay).
 */
public record LlmProfile(String id, String label, String defaultBaseUrl, String defaultModel) {

    public static final Map<String, LlmProfile> BUILTIN = new LinkedHashMap<>();

    static {
        register(new LlmProfile("deepseek", "DeepSeek",
                "https://api.deepseek.com/v1", "deepseek-chat"));
        register(new LlmProfile("qwen", "通义千问",
                "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-max"));
        register(new LlmProfile("glm", "GLM",
                "https://open.bigmodel.cn/api/paas/v4", "glm-4.6"));
    }

    private static void register(LlmProfile p) {
        BUILTIN.put(p.id(), p);
    }
}
