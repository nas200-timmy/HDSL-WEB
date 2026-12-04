package org.hdsl.studio.llm;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DeepSeek 系模型偶尔把工具调用写成 DSML 文本，而不是 tool_calls JSON。
 *
 * <p>面板侧早有同款处理（{@code ChatTurnManager}），Studio 这条链路一直没有，于是
 * 一整屏 {@code <|DSML|invoke …>} 会被当成答案显示出来、还会落库。这里做同样的事：
 * 识别、转成工具调用、并从正文里删掉。
 *
 * <p>与面板不同的是这里要**边流边扣**：SSE 是只追加的，等流结束再清理，用户已经看到
 * 那串标记了。所以 {@link #safeEmitLength} 会把「可能是标记开头」的尾巴扣在缓冲区里，
 * 确认不是标记才放行。
 *
 * <p>标签在 DeepSeek 的例子里是 {@code calls}，MiMo/DeepSeek 实际发出来的是
 * {@code tool_calls}，两者是同一个构造；分隔符还有全角 {@code ｜} 的变体。
 */
public final class DsmlToolCalls {

    private DsmlToolCalls() {
    }

    /// 解析出来的一个调用：id 由调用方按序号生成。
    public record Call(String name, String argumentsJson) {
    }

    private static final Pattern BLOCK = Pattern.compile(
            "(?s)<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*(?:tool_)?calls>.*?"
                    + "</\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*(?:tool_)?calls>");
    private static final Pattern INVOKE = Pattern.compile(
            "(?s)<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*invoke\\s+name=\"([^\"]+)\"[^>]*>(.*?)"
                    + "</\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*invoke>");
    private static final Pattern PARAM = Pattern.compile(
            "(?s)<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*parameter\\s+name=\"([^\"]+)\"([^>]*)>(.*?)"
                    + "</\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*parameter>");
    /// 起始标记的两种写法，用于流式扣留。
    private static final String[] STARTS = {"<|DSML|calls>", "<|DSML|tool_calls>"};

    /// 全角竖线归一：模型有时发 ｜（U+FF5C）而不是 |。
    public static String normalize(String text) {
        return text.replace('\uFF5C', '|');
    }

    public static boolean looksLikeDsml(String text) {
        if (text == null || !text.contains("DSML")) return false;
        String normalized = normalize(text);
        return normalized.contains("||DSML||") || normalized.contains("|DSML|");
    }

    /**
     * 缓冲区里可以安全发给前端的长度：从「可能是 DSML 起始标记」的位置起全部扣住。
     *
     * <p>两种情况要扣：已经出现了完整起始标记（等闭合标签或流结束），或者尾巴正好是
     * 某个起始标记的前缀（标记被拆在多个 delta 里）。
     */
    public static int safeEmitLength(CharSequence buffer) {
        String normalized = normalize(buffer.toString());
        for (String start : STARTS) {
            int at = normalized.indexOf(start);
            if (at >= 0) return at;
        }
        for (int i = normalized.length() - 1; i >= 0; i--) {
            if (normalized.charAt(i) != '<') continue;
            String tail = normalized.substring(i);
            for (String start : STARTS) {
                if (start.startsWith(tail)) return i;
            }
        }
        return normalized.length();
    }

    /**
     * 从一段文本里提取 DSML 调用。只认 {@code allowedNames} 里的工具名——模型编出来的
     * 名字不能变成真调用。
     */
    public static List<Call> parse(String text, Set<String> allowedNames) {
        List<Call> calls = new ArrayList<>();
        Matcher block = BLOCK.matcher(normalize(text));
        if (!block.find()) return calls;
        Set<String> allowed = allowedNames == null ? Set.of() : new LinkedHashSet<>(allowedNames);
        Matcher invoke = INVOKE.matcher(block.group());
        while (invoke.find()) {
            String name = invoke.group(1);
            if (!allowed.isEmpty() && !allowed.contains(name)) continue;
            JsonObject arguments = new JsonObject();
            Matcher param = PARAM.matcher(invoke.group(2));
            while (param.find()) {
                String key = param.group(1);
                String attrs = param.group(2);
                String value = param.group(3);
                // string="false" 表示值是 JSON（数字/布尔/对象），其余按字符串。
                if (attrs.contains("string=\"false\"")) {
                    try {
                        arguments.add(key, JsonParser.parseString(value));
                        continue;
                    } catch (RuntimeException ignored) {
                        // 不是合法 JSON 就按字符串，不能因为一个参数毁掉整次调用
                    }
                }
                arguments.addProperty(key, value);
            }
            calls.add(new Call(name, arguments.toString()));
        }
        return calls;
    }

    /// 从正文里删掉 DSML 块；没有闭合标签（流被截断）时从起始标记起全部丢掉。
    public static String strip(String text) {
        if (text == null || !text.contains("DSML")) return text;
        String normalized = normalize(text);
        Matcher block = BLOCK.matcher(normalized);
        if (block.find()) {
            return (text.substring(0, block.start()) + text.substring(block.end())).strip();
        }
        for (String start : STARTS) {
            int at = normalized.indexOf(start);
            if (at >= 0) return text.substring(0, at).strip();
        }
        return text;
    }
}
