/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.chat;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNullByDefault;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// 广义伪工具调用（模型没走原生 tool_calls / server_tool_use，而是把调用写进正文文本）
/// 的统一解析、代码示例保护与流式扣留规则。
///
/// 覆盖格式：
/// - DSML：`<|DSML|calls>` / `<｜｜DSML｜｜tool_calls>`（1~2 根竖线、半角/全角 `｜`、带不带空格）
/// - XML `<tool_call><function=...><parameter=...>` 与 `<function=...>`
/// - `<search><query>...</query></search>`
///
/// 保护规则：位于 Markdown 代码围栏 ```` ``` ```` 或行内反引号 `` `...` `` 内的标记视为
/// 正文代码示例，绝不解析或剥离。
@NotNullByDefault
final class PseudoToolCalls {

    private PseudoToolCalls() {
    }

    static final Set<String> SEARCH_ALIASES = Set.of(
            "search_web", "web_search", "search", "deepseek_web_search", "google_search",
            "bing_search", "tavily_search", "bocha_search");
    static final Set<String> SCRAPE_ALIASES = Set.of(
            "scrape_web", "read_url", "fetch_url", "web_fetch", "deepseek_read_url");

    record Parsed(String toolKind, String rawName, String queryOrUrl, int start, int end, boolean complete) {
        // toolKind: "search" | "scrape" | "unknown"
        boolean isSearch() { return "search".equals(toolKind); }
        boolean hasArg() { return queryOrUrl != null && !queryOrUrl.isBlank(); }
    }

    private record CodeSpan(int start, int end) {
        boolean contains(int pos) { return pos >= start && pos < end; }
    }

    /// DSML 块与 invoke/param 匹配（兼容半角/全角竖线；调用前先做 normalize）
    private static final Pattern DSML_BLOCK = Pattern.compile(
            "(?s)<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*(?:tool_)?calls>.*?<\\/\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*(?:tool_)?calls>");
    private static final Pattern DSML_INVOKE = Pattern.compile(
            "(?s)<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*invoke\\s+name\\s*=\\s*[\"']([^\"']+)[\"'][^>]*>(.*?)<\\/\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*invoke>");
    private static final Pattern DSML_PARAM = Pattern.compile(
            "(?s)<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*parameter\\s+name\\s*=\\s*[\"']([^\"']+)[\"']([^>]*)>(.*?)<\\/\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*parameter>");
    private static final Pattern DSML_START = Pattern.compile(
            "<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*(?:tool_)?calls>");
    private static final Pattern DSML_INVOKE_HEAD = Pattern.compile(
            "<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*invoke\\s+name\\s*=\\s*[\"']([^\"']+)[\"']");
    private static final Pattern DSML_PARAM_HEAD = Pattern.compile(
            "(?s)<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*parameter\\s+name\\s*=\\s*[\"']([^\"']+)[\"'][^>]*>([^<]*)");

    private static final Pattern GENERIC_TOOLCALL_BLOCK = Pattern.compile(
            "(?is)<tool_call(?:\\s[^>]*)?>.*?</tool_call>");
    private static final Pattern GENERIC_FUNCTION_BLOCK = Pattern.compile(
            "(?is)<function\\s*=\\s*[^>]*?>.*?</function>");
    private static final Pattern FN_NAME_ATTR = Pattern.compile(
            "function\\s*=\\s*[\"']?([A-Za-z0-9_./:-]+)");
    private static final Pattern PARAM_TAG = Pattern.compile(
            "(?is)<parameter\\s*=\\s*[\"']?([^\\s>\"']+)[\"']?\\s*>(.*?)</parameter>");

    private static final Pattern XML_SEARCH_BLOCK = Pattern.compile(
            "(?is)<search(?:\\s[^>]*)?>.*?</search>");
    private static final Pattern XML_QUERY = Pattern.compile(
            "(?is)<query(?:\\s[^>]*)?>(.*?)</query>");

    // MiniMax / Claude 系模型在 coding-plan 或纯文本模式下偶尔把 Anthropic 风格 <invoke name="...">
    // 直接吐进正文（含漏掉 < 的 invoke name=、把开标签写成 </invoke name=...> 的畸形形态）。
    private static final Pattern INVOKE_BLOCK = Pattern.compile(
            "(?is)(?:</?invoke|(?<![A-Za-z0-9_</])invoke)\\s+name\\s*=\\s*[\"']([^\"']+)[\"'][^>]*>.*?</invoke>");
    private static final Pattern INVOKE_OPEN_UNCLOSED = Pattern.compile(
            "(?is)<invoke\\s+name\\s*=\\s*[\"']([^\"']+)[\"'][^>]*>");
    private static final Pattern INVOKE_TAG_JUNK = Pattern.compile(
            "(?is)</invoke\\b[^>]*>|<content>|</content>|<error>\\s*Model tried to call unavailable tool[^<]*</error>");
    private static final Pattern MM_THINK_BLOCK = Pattern.compile("(?is)<mm:think>.*?</mm:think>");
    private static final Pattern MM_THINK_SINGLE_TAG = Pattern.compile("(?i)<mm:think>|</mm:think>");

    static String normalize(String text) {
        return text == null ? "" : text.replace('｜', '|').replace('∣', '|');
    }

    /// 标记块索引，附带是否处于代码围栏或行内反引号内的信息。
    static List<Parsed> parse(String rawText) {
        if (rawText == null || rawText.isEmpty()) {
            return List.of();
        }
        String text = normalize(rawText);
        List<CodeSpan> codeSpans = codeSpans(text);
        List<Parsed> found = new ArrayList<>();

        // 1. DSML 完整块：块内每个 invoke 分别提取；非搜索工具也记为 unknown
        Matcher block = DSML_BLOCK.matcher(text);
        while (block.find()) {
            if (inCode(codeSpans, block.start())) continue;
            String b = block.group();
            Matcher inv = DSML_INVOKE.matcher(b);
            boolean any = false;
            while (inv.find()) {
                String name = inv.group(1).trim();
                String kind = kindOf(name);
                String arg = firstParam(inv.group(2), kind);
                int absStart = block.start() + inv.start();
                int absEnd = block.start() + inv.end();
                found.add(new Parsed(kind, name, arg, absStart, absEnd, true));
                any = true;
            }
            if (!any) {
                found.add(new Parsed("unknown", "", null, block.start(), block.end(), true));
            }
        }
        // 没有闭合外层 tags 的 DSML（流被截断）
        if (found.stream().noneMatch(p -> p.end() > 0) && text.contains("<|") && DSML_START.matcher(text).find()) {
            Matcher s = DSML_START.matcher(text);
            while (s.find()) {
                if (inCode(codeSpans, s.start())) continue;
                Matcher inv = DSML_INVOKE.matcher(text.substring(s.start()));
                boolean any = false;
                while (inv.find()) {
                    if (s.start() + inv.start() < text.length() && inCode(codeSpans, s.start() + inv.start())) continue;
                    String name = inv.group(1).trim();
                    String kind = kindOf(name);
                    String arg = firstParam(inv.group(2), kind);
                    found.add(new Parsed(kind, name, arg, s.start() + inv.start(), s.start() + inv.end(), true));
                    any = true;
                }
                if (!any) {
                    // 截断在 invoke/param 半途中：提取已出现的 query 片段，并截到文末
                    String tail = text.substring(s.end());
                    String name = "search_web";
                    String arg = null;
                    Matcher head = DSML_INVOKE_HEAD.matcher(tail);
                    if (head.find()) name = head.group(1).trim();
                    Matcher ph = DSML_PARAM_HEAD.matcher(tail);
                    if (ph.find()) arg = ph.group(2).trim();
                    found.add(new Parsed(kindOf(name), name, arg, s.start(), text.length(), false));
                }
                break;
            }
        }

        // 2. `<tool_call>...` 或独立 `<function=...>...</function>`（避开已被 DSML 覆盖的位置）
        collectGeneric(text, codeSpans, GENERIC_TOOLCALL_BLOCK, found);
        collectGeneric(text, codeSpans, GENERIC_FUNCTION_BLOCK, found);

        // 3. `<search><query>...</query></search>`（或截断的 <search>...<query>）
        Matcher search = XML_SEARCH_BLOCK.matcher(text);
        while (search.find()) {
            if (inCode(codeSpans, search.start())) continue;
            String q = firstQuery(search.group());
            found.add(new Parsed("search", "search_web", q, search.start(), search.end(), true));
        }


        // 4. MiniMax/Claude 正文里泄漏的 invoke 伪工具块、畸形闭合与包装标签（跳过代码区与已覆盖区间）
        collectInvokeBlocks(text, codeSpans, found);
        collectTagPattern(text, codeSpans, MM_THINK_BLOCK, "tag", found);
        collectTagPattern(text, codeSpans, INVOKE_TAG_JUNK, "tag", found);
        collectTagPattern(text, codeSpans, MM_THINK_SINGLE_TAG, "tag", found);
        found.sort((a, b) -> Integer.compare(a.start(), b.start()));
        // 合并重叠区间（外层块优先），避免同一段文本被剥离两次
        List<Parsed> merged = new ArrayList<>();
        for (Parsed p : found) {
            if (!merged.isEmpty() && p.start() < merged.get(merged.size() - 1).end()) {
                continue;
            }
            merged.add(p);
        }
        return merged;
    }

    private static void collectInvokeBlocks(String text, List<CodeSpan> codeSpans, List<Parsed> out) {
        Matcher m = INVOKE_BLOCK.matcher(text);
        while (m.find()) {
            if (inCode(codeSpans, m.start())) continue;
            String name = m.group(1).trim();
            out.add(new Parsed(kindOf(name), name, firstGenericArg(m.group()), m.start(), m.end(), true));
        }
        // 未闭合的 <invoke ...> 截断块：从标签起截到文末（但只在没有完整 invoke 覆盖该起点时）
        Matcher open = INVOKE_OPEN_UNCLOSED.matcher(text);
        while (open.find()) {
            if (inCode(codeSpans, open.start())) continue;
            boolean covered = false;
            for (Parsed p : out) {
                if (open.start() >= p.start() && open.start() < p.end()) {
                    covered = true;
                    break;
                }
            }
            if (covered) continue;
            String name = open.group(1).trim();
            out.add(new Parsed(kindOf(name), name, firstGenericArg(text.substring(open.start())), open.start(), text.length(), false));
            break; // 第一个未覆盖起点之后都视为同一段截断调用尾
        }
    }

    private static String firstGenericArg(String body) {
        String jsonish = extractGenericArg(body, "unknown");
        if (jsonish != null && !jsonish.isBlank()) return jsonish;
        Matcher cmd = Pattern.compile("(?is)<command(?:\s[^>]*)?>(.*?)</command>").matcher(body);
        if (cmd.find() && !cmd.group(1).isBlank()) return cmd.group(1).trim();
        Matcher file = Pattern.compile("(?is)<(?:path|file_path)>(.*?)</(?:path|file_path)>").matcher(body);
        if (file.find() && !file.group(1).isBlank()) return file.group(1).trim();
        return null;
    }

    private static void collectTagPattern(String text, List<CodeSpan> codeSpans, Pattern pattern, String kind, List<Parsed> out) {
        Matcher m = pattern.matcher(text);
        while (m.find()) {
            if (inCode(codeSpans, m.start())) continue;
            out.add(new Parsed(kind, "", null, m.start(), m.end(), true));
        }
    }

    private static void collectGeneric(String text, List<CodeSpan> codeSpans, Pattern pattern, List<Parsed> out) {
        Matcher m = pattern.matcher(text);
        while (m.find()) {
            if (inCode(codeSpans, m.start())) continue;
            String body = m.group();
            String name = "search_web";
            Matcher fn = FN_NAME_ATTR.matcher(body);
            if (fn.find()) name = fn.group(1).trim();
            String kind = kindOf(name);
            String arg = extractGenericArg(body, kind);
            out.add(new Parsed(kind, name, arg, m.start(), m.end(), true));
        }
    }

    private static String extractGenericArg(String body, String kind) {
        // Qwen / MiMo 格式：<parameter=query>...</parameter>
        Matcher p = PARAM_TAG.matcher(body);
        while (p.find()) {
            String key = p.group(1).trim().toLowerCase(Locale.ROOT);
            if ("query".equals(key) || "url".equals(key) || "q".equals(key) || "search_query".equals(key)) {
                String v = p.group(2).trim();
                if (!v.isEmpty()) return v;
            }
        }
        // 兼容 XML 子标签 <query>..</query> 或 JSON 参数体
        Matcher q = XML_QUERY.matcher(body);
        if (q.find()) return q.group(1).trim();
        int open = body.indexOf('{');
        int close = body.lastIndexOf('}');
        if (open >= 0 && close > open) {
            try {
                JsonObject json = JsonParser.parseString(body.substring(open, close + 1)).getAsJsonObject();
                for (String key : List.of("query", "q", "url", "search_query")) {
                    if (json.has(key) && json.get(key).isJsonPrimitive()) return json.get(key).getAsString().trim();
                }
            } catch (RuntimeException ignored) {
            }
        }
        return null;
    }

    private static String firstQuery(String block) {
        Matcher q = XML_QUERY.matcher(block);
        if (!q.find()) return null;
        String text = q.group(1).trim();
        return text.isEmpty() ? null : text.length() > 200 ? text.substring(0, 200) : text;
    }

    private static String firstParam(String invokeBody, String kind) {
        Matcher param = DSML_PARAM.matcher(invokeBody);
        String preferredKey = "scrape".equals(kind) ? "url" : "query";
        String fallback = null;
        while (param.find()) {
            String key = param.group(1).trim().toLowerCase(Locale.ROOT);
            String value = param.group(3).trim();
            if (value.isEmpty()) continue;
            if (preferredKey.equals(key) || ("search".equals(kind) && ("q".equals(key) || "search_query".equals(key)))
                    || ("scrape".equals(kind) && "url".equals(key))) {
                return value;
            }
            if (fallback == null && ("query".equals(key) || "url".equals(key))) {
                fallback = value;
            }
        }
        return fallback;
    }

    private static String kindOf(String rawName) {
        if (rawName == null) return "unknown";
        String n = rawName.trim().toLowerCase(Locale.ROOT);
        // 兼容带命名空间/前缀的写法（如 functions.search_web / browser.search）
        int dot = n.lastIndexOf('.');
        String shortName = dot >= 0 ? n.substring(dot + 1) : n;
        if (SEARCH_ALIASES.contains(n) || SEARCH_ALIASES.contains(shortName)) return "search";
        if (SCRAPE_ALIASES.contains(n) || SCRAPE_ALIASES.contains(shortName)) return "scrape";
        return "unknown";
    }

    static List<CodeSpan> codeSpans(String text) {
        List<CodeSpan> spans = new ArrayList<>();
        // 围栏代码块 ```...``` 或 ~~~...~~~
        Matcher fence = Pattern.compile("(?s)(`{3,}|~{3,})[^\\n]*\\n.*?\\n\\1\\s*").matcher(text);
        while (fence.find()) {
            spans.add(new CodeSpan(fence.start(), fence.end()));
        }
        // 行内代码 `...`（单/双反引号，跳过围栏内部）
        Matcher inline = Pattern.compile("(`+)([^`\\n]|\\n(?!\\1))+?\\1").matcher(text);
        while (inline.find()) {
            if (!inCode(spans, inline.start())) {
                spans.add(new CodeSpan(inline.start(), inline.end()));
            }
        }
        return spans;
    }

    private static boolean inCode(List<CodeSpan> spans, int pos) {
        for (CodeSpan s : spans) {
            if (s.contains(pos)) return true;
        }
        return false;
    }

    /// 把解析到的标记块从正文剥离；外层 DSML 包壳若已无内容则一并清掉多余空行。
    static String stripText(String text, List<Parsed> items) {
        if (items.isEmpty()) return text == null ? "" : text;
        StringBuilder sb = new StringBuilder();
        int last = 0;
        for (Parsed p : items) {
            if (p.start() < last) continue;
            sb.append(text, last, p.start());
            last = Math.min(text.length(), p.end());
        }
        sb.append(text.substring(last));
        String joined = sb.toString();
        // 清理剩余的空 DSML 外壳（部分 invoke 被剥离后剩下的包壳），但严格跳过代码围栏与行内代码区域
        List<CodeSpan> codes = codeSpans(joined);
        Matcher shell = Pattern.compile("<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*(?:tool_)?calls>\\s*<\\/\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*(?:tool_)?calls>").matcher(joined);
        StringBuffer out = new StringBuffer();
        int cursor = 0;
        while (shell.find()) {
            if (inCode(codes, shell.start())) continue;
            out.append(joined, cursor, shell.start());
            cursor = shell.end();
        }
        out.append(joined.substring(cursor));
        return out.toString().replaceAll("\\n{3,}", "\n\n").trim();
    }

    /// 历史回放与兜底清洗：剥掉正文外的伪工具块、mm:think 块与包装/畸形闭合标签。
    /// 代码围栏和行内反引号里的示例保持不动。
    static String cleanForContext(String text) {
        if (text == null || text.isEmpty()) return text == null ? "" : text;
        return stripText(text, parse(text));
    }

    static JsonObject argumentsFor(Parsed p) {
        JsonObject json = new JsonObject();
        if ("search".equals(p.toolKind())) {
            String q = p.queryOrUrl() == null ? "" : p.queryOrUrl();
            json.addProperty("query", q.length() > 128 ? q.substring(0, 128) : q);
        } else if ("scrape".equals(p.toolKind())) {
            json.addProperty("url", p.queryOrUrl() == null ? "" : p.queryOrUrl());
        }
        return json;
    }

    /// 流式缓冲中从第一个「可能是伪工具调用起始标签的位置」起扣住。
    /// 覆盖 DSML（含前缀半打字）、`<tool_call`、`<function=`、`<search>` 的起始片段。
    static int safeEmitLength(CharSequence buffer) {
        String s = normalize(buffer.toString());
        int hold = s.length();
        Matcher dsml = DSML_START.matcher(s);
        if (dsml.find()) {
            // 若该 DSML 出现在明显的行内代码反引号内且已闭合反引号，则不属于调用起始
            hold = Math.min(hold, dsml.start());
        }
        String[] tagPrefixes = {"<tool_call", "<function=", "<search>"};
        for (String tag : tagPrefixes) {
            for (int cut = Math.min(tag.length(), s.length()); cut >= 2; cut--) {
                String prefix = tag.substring(0, cut);
                int idx = s.lastIndexOf(prefix);
                while (idx >= 0) {
                    // `<` 必须匹配（cut>=2 时 prefix 第一个字符就是 `<`）
                    if (!s.startsWith(prefix, idx)) {
                        idx = s.lastIndexOf(prefix, idx - 1);
                        continue;
                    }
                    // 检查这个 `<` 是否在已闭合的行内代码反引号之后（如 `` ` `` 包裹讨论）
                    if (!isInsideClosedInlineCode(s, idx)) {
                        hold = Math.min(hold, idx);
                        break;
                    }
                    idx = s.lastIndexOf(prefix, idx - 1);
                }
            }
        }
        // DSML 半截前缀（如 `<｜｜DS`、`<<|DSML`）
        for (int i = s.lastIndexOf('<'); i >= 0; i = s.lastIndexOf('<', i - 1)) {
            String tail = s.substring(i);
            if (looksLikePartialDsmlPrefix(tail) && !isInsideClosedInlineCode(s, i)) {
                hold = Math.min(hold, i);
                break;
            }
        }
        // MiniMax/invoke/mm:think/content 标签：完整起始标记一旦出现先扣住到轮末清洗；
        // 半截前缀只按「末尾 < 起的后缀」匹配，避免误伤正文里的 <img>/<input> 标签后卡住不吐。
        String[] fullOpeners = {"<invoke", "</invoke", "<mm:think", "</mm:think"};
        for (String op : fullOpeners) {
            int idx = s.lastIndexOf(op);
            while (idx >= 0) {
                if (!isInsideClosedInlineCode(s, idx)) {
                    hold = Math.min(hold, idx);
                    break;
                }
                idx = s.lastIndexOf(op, idx - 1);
            }
        }
        int lastLt = s.lastIndexOf('<');
        if (lastLt >= 0 && lastLt < hold) {
            String suffix = s.substring(lastLt).toLowerCase(java.util.Locale.ROOT);
            String[] partialTargets = {"<invoke", "</invoke", "<mm:think", "</mm:think", "<content", "</content"};
            for (String target : partialTargets) {
                if (suffix.length() <= target.length() && target.startsWith(suffix) && !isInsideClosedInlineCode(s, lastLt)) {
                    hold = Math.min(hold, lastLt);
                    break;
                }
            }
        }
        return hold;
    }

    private static final Pattern DSML_PARTIAL_PREFIX = Pattern.compile(
            "^<\\|{0,2}\\s*(?:D(?:S(?:M(?:L)?)?)?)?\\s*\\|{0,2}\\s*(?:t(?:o(?:o(?:l_?)?)?)?)?"
                    + "\\s*(?:c(?:a(?:l(?:l(?:s)?)?)?)?)?>?$");

    private static boolean looksLikePartialDsmlPrefix(String tail) {
        return tail.length() <= 20 && DSML_PARTIAL_PREFIX.matcher(tail).matches();
    }

    private static boolean isInsideClosedInlineCode(String s, int pos) {
        // 如果 pos 前面最近的非代码反引号与 pos 后面的反引号配成一对，且中间是代码内容
        int backtickBefore = s.lastIndexOf('`', pos - 1);
        if (backtickBefore < 0) return false;
        int backtickAfter = s.indexOf('`', pos);
        if (backtickAfter < 0) return false;
        // 统计 backtickBefore 之前的反引号数：奇数说明当前正处于行内代码内
        int count = 0;
        for (int i = 0; i < backtickBefore; i++) {
            if (s.charAt(i) == '`') count++;
        }
        return count % 2 == 1;
    }
}
