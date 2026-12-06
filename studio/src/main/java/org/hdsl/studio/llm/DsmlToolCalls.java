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
    /**
     * 完整的起始标记。与 {@link #BLOCK} 同一套容忍度：一到两个竖线、竖线两侧允许空格、
     * {@code calls} / {@code tool_calls} 两种写法。
     *
     * <p>这里以前用的是手写字面量 {@code <|DSML|calls>}（单竖线、无空格），而模型实际
     * 发的是 {@code <||DSML|| calls>}（双竖线、带空格）——流式扣留因此完全没生效，
     * 标记原样漏到前端，要等轮末 {@link #strip} 才清掉。拦截和清洗必须用同一套匹配。
     */
    private static final Pattern START = Pattern.compile(
            "<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*(?:tool_)?calls>");

    /**
     * 起始标记的**前缀**：标记可能被拆在多个 delta 里，尾巴停在任意位置都要能认出来。
     * 各段都写成可选，所以 {@code <}、{@code <||DSML||}、{@code <||DSML|| cal} 都算。
     */
    private static final Pattern START_PREFIX = Pattern.compile(
            "^<\\|{0,2}\\s*"
                    + "(?:D(?:S(?:M(?:L)?)?)?)?\\s*"
                    + "\\|{0,2}\\s*"
                    + "(?:t(?:o(?:o(?:l_?)?)?)?)?"
                    + "(?:c(?:a(?:l(?:l(?:s)?)?)?)?)?"
                    + ">?$");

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
        // 已经出现完整的起始标记：从这里开始全部扣住，等闭合标签或流结束。
        Matcher start = START.matcher(normalized);
        if (start.find()) return start.start();
        // 否则只看尾巴：它是某个起始标记的前缀就先扣住（标记被拆在多个 delta 里）。
        for (int i = normalized.lastIndexOf('<'); i >= 0;
             i = normalized.lastIndexOf('<', i - 1)) {
            if (START_PREFIX.matcher(normalized.substring(i)).matches()) return i;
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

    /// invoke 的开头（不要求闭合标签）：用来判断截断的块里是不是真在调用声明过的工具。
    private static final Pattern INVOKE_HEAD = Pattern.compile(
            "<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*invoke\\s+name=\"([^\"]+)\"");

    /**
     * 从正文里删掉 DSML 块；没有闭合标签（流被截断）时从起始标记起全部丢掉。
     *
     * <p><b>只有真能解析出「本次声明过的工具」时才删。</b>模型在正文里举例写一段 DSML
     * 标记（比如讨论这个 bug 本身）不是调用指令，删掉就是把用户要看的内容吃掉——
     * 表现为回答在示例处凭空截断。
     */
    public static String strip(String text, Set<String> allowedNames) {
        if (text == null || !text.contains("DSML")) return text;
        String normalized = normalize(text);
        Matcher block = BLOCK.matcher(normalized);
        if (block.find()) {
            if (parse(text, allowedNames).isEmpty()) return text;
            return (text.substring(0, block.start()) + text.substring(block.end())).strip();
        }
        Matcher start = START.matcher(normalized);
        if (start.find() && invokesDeclaredTool(normalized.substring(start.start()), allowedNames)) {
            return text.substring(0, start.start()).strip();
        }
        return text;
    }

    /// 这段文本里有没有调用声明过的工具（不要求闭合标签，截断的块也能认）。
    static boolean invokesDeclaredTool(String text, Set<String> allowedNames) {
        if (allowedNames == null || allowedNames.isEmpty()) return false;
        Matcher head = INVOKE_HEAD.matcher(normalize(text));
        while (head.find()) {
            if (allowedNames.contains(head.group(1))) return true;
        }
        return false;
    }
}
