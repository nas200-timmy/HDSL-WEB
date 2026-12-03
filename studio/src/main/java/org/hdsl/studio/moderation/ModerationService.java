package org.hdsl.studio.moderation;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import org.hdsl.studio.server.Log;
import org.jetbrains.annotations.Nullable;

/**
 * 审核双端（docs/studio.md §2.13/§8）：审核是流水线里的两个固定阶段，
 * 不是一个接口。输入端在提示词装配前拦，输出端在产物入库前拦（本地关键词
 * 是兜底；供应商自己的审核错误码经 §6 分类映射到 BLOCKED，两个是叠加关系）。
 *
 * 词表：内置一小兜 + <data>/moderation-words.txt（运营可改，启动时加载）。
 * 每次检查落 audit——样本回流的前提是留痕。
 */
public final class ModerationService {

    private final Set<String> words = new LinkedHashSet<>();

    public ModerationService(Path dataRoot) {
        // 兜底小词表；真实部署用文件覆盖。保持小——误伤比漏放更伤体验。
        words.add("NSFW_PLACEHOLDER");
        try {
            Path file = dataRoot.resolve("moderation-words.txt");
            if (Files.exists(file)) {
                for (String line : Files.readAllLines(file)) {
                    String w = line.strip();
                    if (!w.isEmpty() && !w.startsWith("#")) words.add(w);
                }
            }
        } catch (Exception e) {
            Log.warn("[studio] moderation wordlist load failed: " + e.getMessage());
        }
    }

    /** @return 命中的词；null = 通过。 */
    public @Nullable String check(@Nullable String text) {
        if (text == null || text.isBlank()) return null;
        for (String w : words) {
            if (w.length() >= 2 && text.contains(w)) return w;
        }
        return null;
    }

    public int wordCount() {
        return words.size();
    }
}
