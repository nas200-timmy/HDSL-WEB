/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.rescue;

import org.hdsl.rescue.core.Message;
import org.hdsl.rescue.core.ToolCall;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RescueExportMarkdownTest {

    @Test
    void cleanExportSkipsCompactionHandoverRemindersEmptyToolTurnsAndThinking() {
        List<Message> history = List.of(
                Message.user("[历史上下文压缩摘要]\n后续若闲聊不要改代码"),
                Message.user("[压缩前模型自己写的交接]\ngit 提交必须用指定作者"),
                Message.user("<system-reminder>\nplan mode is active\n</system-reminder>"),
                Message.user("真实问题：帮我看一下这个报错"),
                Message.assistant(null, List.of(new ToolCall("c1", "Bash", "{\"command\":\"ls\"}")),
                        "思考独白：先跑个命令"),
                Message.toolResult("c1", "Bash", "TOOL_RAW_OUTPUT_7f3a9", false),
                Message.assistant("真实回答：文件在 file.txt", null, "第二轮思考内心戏")
        );

        String md = RescueService.exportCleanMarkdown("测试会话", history);
        assertTrue(md.startsWith("# 测试会话\n\n"), md);
        assertTrue(md.contains("## 用户\n\n真实问题：帮我看一下这个报错"), md);
        assertTrue(md.contains("## 助手\n\n真实回答：文件在 file.txt"), md);
        assertFalse(md.contains("历史上下文压缩摘要"), md);
        assertFalse(md.contains("压缩前模型自己写的交接"), md);
        assertFalse(md.contains("git 提交必须用指定作者"), md);
        assertFalse(md.contains("system-reminder"), md);
        assertFalse(md.contains("思考独白"), md);
        assertFalse(md.contains("第二轮思考"), md);
        assertFalse(md.contains("TOOL_RAW_OUTPUT_7f3a9"), "tool result output must not be exported in clean dialogue");
    }
}
