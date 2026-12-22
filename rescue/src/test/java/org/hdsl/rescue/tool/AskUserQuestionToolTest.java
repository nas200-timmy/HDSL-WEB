/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.hdsl.rescue.core.DefaultToolContext;
import org.hdsl.rescue.core.SessionRuntime;
import org.hdsl.rescue.core.ToolException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// AskUserQuestion 按 kimi-code 语义：结构校验（1-4 题、2-4 选项、
/// 题干与选项唯一）、结果 JSON {"answers": {题干: 答案}}、放弃时带 note。
class AskUserQuestionToolTest {

    @TempDir
    Path workspace;

    private static JsonObject question(String text, String... labels) {
        JsonObject q = new JsonObject();
        q.addProperty("question", text);
        JsonArray options = new JsonArray();
        for (String label : labels) {
            JsonObject o = new JsonObject();
            o.addProperty("label", label);
            options.add(o);
        }
        q.add("options", options);
        return q;
    }

    private static JsonObject args(JsonObject... questions) {
        JsonArray arr = new JsonArray();
        for (JsonObject q : questions) {
            arr.add(q);
        }
        JsonObject args = new JsonObject();
        args.add("questions", arr);
        return args;
    }

    @Test
    void validationRejectsBadStructures() {
        // 题干重复
        assertNotNull(RuntimeTools.AskUserQuestionTool.validateQuestions(
                args(question("选哪个?", "a", "b"), question("选哪个?", "c", "d"))
                        .getAsJsonArray("questions")));
        // 选项标签重复
        assertNotNull(RuntimeTools.AskUserQuestionTool.validateQuestions(
                args(question("选哪个?", "a", "a")).getAsJsonArray("questions")));
        // 选项太少 / 太多
        assertNotNull(RuntimeTools.AskUserQuestionTool.validateQuestions(
                args(question("选哪个?", "a")).getAsJsonArray("questions")));
        assertNotNull(RuntimeTools.AskUserQuestionTool.validateQuestions(
                args(question("选哪个?", "a", "b", "c", "d", "e")).getAsJsonArray("questions")));
        // 超过 4 题
        assertNotNull(RuntimeTools.AskUserQuestionTool.validateQuestions(
                args(question("q1?", "a", "b"), question("q2?", "a", "b"),
                        question("q3?", "a", "b"), question("q4?", "a", "b"),
                        question("q5?", "a", "b")).getAsJsonArray("questions")));
        // 空题干
        assertNotNull(RuntimeTools.AskUserQuestionTool.validateQuestions(
                args(question("", "a", "b")).getAsJsonArray("questions")));
        // 合法结构
        assertNull(RuntimeTools.AskUserQuestionTool.validateQuestions(
                args(question("选哪个?", "a", "b"), question("再选?", "c", "d"))
                        .getAsJsonArray("questions")));
    }

    @Test
    void invalidQuestionsFailTheToolWithActionableError() {
        SessionRuntime runtime = new SessionRuntime();
        DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false, runtime);
        ToolException e = assertThrows(ToolException.class, () ->
                new RuntimeTools.AskUserQuestionTool().execute(
                        args(question("选哪个?", "只有一个")), ctx));
        assertTrue(e.getMessage().contains("2-4 options"), e.getMessage());
        // 校验失败不能留下待回答的问题
        assertNull(runtime.questions().pendingId());
    }

    @Test
    void answersComeBackAsKimiStyleJsonObject() throws Exception {
        SessionRuntime runtime = new SessionRuntime();
        DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false, runtime);
        RuntimeTools.AskUserQuestionTool tool = new RuntimeTools.AskUserQuestionTool();

        CompletableFuture<String> result = CompletableFuture.supplyAsync(() -> {
            try {
                return tool.execute(args(question("用哪种方案?", "方案A", "方案B")), ctx);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        // 等 question_request 注册进 broker
        String id = null;
        for (int i = 0; i < 100 && id == null; i++) {
            id = runtime.questions().pendingId();
            if (id == null) Thread.sleep(10);
        }
        assertNotNull(id, "question should be pending");
        JsonArray answers = new JsonArray();
        JsonObject a = new JsonObject();
        a.addProperty("question", "用哪种方案?");
        a.addProperty("answer", "方案A");
        answers.add(a);
        assertTrue(runtime.questions().resolve(id, answers));

        JsonObject parsed = JsonParser.parseString(result.get(5, TimeUnit.SECONDS)).getAsJsonObject();
        assertEquals("方案A", parsed.getAsJsonObject("answers").get("用哪种方案?").getAsString());
        assertFalse(parsed.has("note"));
    }

    @Test
    void dismissalReturnsEmptyAnswersWithNote() throws Exception {
        SessionRuntime runtime = new SessionRuntime();
        DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false, runtime);
        RuntimeTools.AskUserQuestionTool tool = new RuntimeTools.AskUserQuestionTool();

        CompletableFuture<String> result = CompletableFuture.supplyAsync(() -> {
            try {
                return tool.execute(args(question("继续吗?", "继续", "停止")), ctx);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        String id = null;
        for (int i = 0; i < 100 && id == null; i++) {
            id = runtime.questions().pendingId();
            if (id == null) Thread.sleep(10);
        }
        assertNotNull(id);
        // 放弃 = 空数组（cancelAll 同语义）
        assertTrue(runtime.questions().resolve(id, new JsonArray()));

        JsonObject parsed = JsonParser.parseString(result.get(5, TimeUnit.SECONDS)).getAsJsonObject();
        assertEquals(0, parsed.getAsJsonObject("answers").size());
        assertTrue(parsed.get("note").getAsString().contains("dismissed"), parsed.toString());
    }

    @Test
    void schemaDeclaresItemsAndBounds() {
        JsonObject schema = new RuntimeTools.AskUserQuestionTool().parametersSchema();
        JsonObject questions = schema.getAsJsonObject("properties").getAsJsonObject("questions");
        assertEquals(1, questions.get("minItems").getAsInt());
        assertEquals(4, questions.get("maxItems").getAsInt());
        JsonObject item = questions.getAsJsonObject("items");
        JsonObject options = item.getAsJsonObject("properties").getAsJsonObject("options");
        assertEquals(2, options.get("minItems").getAsInt());
        assertEquals(4, options.get("maxItems").getAsInt());
        assertTrue(options.getAsJsonObject("items").getAsJsonObject("properties").has("label"));
        assertTrue(item.getAsJsonObject("properties").has("multi_select"));
    }
}