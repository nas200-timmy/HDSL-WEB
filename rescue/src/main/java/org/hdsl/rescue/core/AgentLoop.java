/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.core;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.hdsl.rescue.model.ModelClients;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/// The agent loop: run one turn of model → tools → model until the model stops
/// asking for tools, a budget is hit, or the turn is cancelled.
///
/// The loop is deliberately small. It owns the message list, the streaming
/// call, the permission decision, the approval wait, and the tool execution —
/// nothing else. Session persistence, SSE fan-out, and the panel's own tools
/// all live in the layers around it.
@NotNullByDefault
public final class AgentLoop {

    /// How many tool-execution rounds one turn may take before it stops, so a
    /// model stuck re-calling a failing tool cannot loop forever.
    public static final int MAX_STEPS = 40;

    private final ToolRegistry tools;
    private final ToolContext context;
    private final PermissionGate gate;
    private final ApprovalBroker approvals;
    private final BooleanSupplier cancelled;
    /// Tool names auto-approved for the rest of the session (choice SESSION).
    /// Owned by the caller so it survives across turns; a new turn that
    /// constructs a fresh AgentLoop still remembers "Approve for this session".
    private final Set<String> sessionAllowed;
    private final @Nullable String systemPrompt;
    private final @Nullable java.util.Queue<Message> injections;

    public AgentLoop(ToolRegistry tools, ToolContext context, PermissionGate gate,
                     ApprovalBroker approvals, BooleanSupplier cancelled) {
        this(tools, context, gate, approvals, cancelled, new HashSet<>(), null, null);
    }

    public AgentLoop(ToolRegistry tools, ToolContext context, PermissionGate gate,
                     ApprovalBroker approvals, BooleanSupplier cancelled,
                     Set<String> sessionAllowed, @Nullable String systemPrompt) {
        this(tools, context, gate, approvals, cancelled, sessionAllowed, systemPrompt, null);
    }

    public AgentLoop(ToolRegistry tools, ToolContext context, PermissionGate gate,
                     ApprovalBroker approvals, BooleanSupplier cancelled,
                     Set<String> sessionAllowed, @Nullable String systemPrompt,
                     @Nullable java.util.Queue<Message> injections) {
        this.tools = tools;
        this.context = context;
        this.gate = gate;
        this.approvals = approvals;
        this.cancelled = cancelled;
        this.sessionAllowed = sessionAllowed;
        this.systemPrompt = systemPrompt;
        this.injections = injections;
    }

    /// Runs one turn.
    ///
    /// @param history    the conversation so far (mutated: the turn appends to it)
    /// @param connection the model connection
    /// @param events     the event sink
    /// @return the stop reason (`stop`, `max_steps`, `cancelled`, or `error`)
    public String runTurn(List<Message> history, ModelConnection connection, LoopEvents events) {
        return runTurn(history, connection, events, ModelClients.forConnection(connection));
    }

    /// Repairs historical tool-call pairing before a request is sent: every
    /// assistant message with tool_calls must be followed by tool messages for
    /// each call id, and orphan tool messages are dropped.
    public static boolean sanitizeHistory(List<Message> history) {
        List<Message> out = new ArrayList<>(history.size());
        boolean changed = false;
        for (int i = 0; i < history.size(); ) {
            Message m = history.get(i);
            if (m.role() == Message.Role.TOOL) {
                changed = true;
                i++;
                continue;
            }
            if (m.role() == Message.Role.ASSISTANT && !m.calls().isEmpty()) {
                out.add(m);
                int j = i + 1;
                java.util.Map<String, Message> results = new java.util.LinkedHashMap<>();
                while (j < history.size() && history.get(j).role() == Message.Role.TOOL) {
                    Message tool = history.get(j);
                    String id = tool.toolCallId();
                    if (id != null && !results.containsKey(id)) {
                        results.put(id, tool);
                    } else {
                        changed = true;
                    }
                    j++;
                }
                for (ToolCall call : m.calls()) {
                    Message result = results.remove(call.id());
                    if (result != null) {
                        out.add(result);
                    } else {
                        changed = true;
                        out.add(Message.toolResult(call.id(), call.name(),
                                "error: tool result missing in history (recovered)", true));
                    }
                }
                if (!results.isEmpty()) changed = true;
                i = j;
                continue;
            }
            out.add(m);
            i++;
        }
        if (changed) {
            history.clear();
            history.addAll(out);
        }
        return changed;
    }

    /// Runs one turn against an explicit client. Package-visible so a test can
    /// drive the loop without a network.
    String runTurn(List<Message> history, ModelConnection connection, LoopEvents events,
                   ModelClient client) {
        try {
            // A previous turn may have been cancelled or the instance stopped;
            // clear that latch so this turn can ask for approvals normally.
            approvals.rearm();
            sanitizeHistory(history);
            for (int step = 0; step < MAX_STEPS; step++) {
                // Drain user messages injected at step boundaries: never in the
                // middle of a tool round, so assistant tool calls stay adjacent
                // to their results.
                if (injections != null) {
                    Message injected;
                    while ((injected = injections.poll()) != null) {
                        history.add(injected);
                        events.userMessageInjected(injected.content(), injected.images());
                    }
                }
                if (cancelled.getAsBoolean()) {
                    approvals.cancelAll();
                    events.turnFinished(null, null, "cancelled");
                    return "cancelled";
                }

                StringBuilder assistantText = new StringBuilder();
                List<ToolCall> calls = new ArrayList<>();
                Long[] usage = new Long[2];
                AtomicBoolean failed = new AtomicBoolean(false);

                StreamHandler stream = new StreamHandler() {
                    @Override
                    public void onTextDelta(String text) {
                        assistantText.append(text);
                        events.assistantText(text);
                    }

                    @Override
                    public void onThinkingDelta(String text) {
                        events.thinkingText(text);
                    }

                    @Override
                    public void onToolCall(ToolCall call) {
                        calls.add(call);
                    }

                    @Override
                    public void onDone(@Nullable Long inputTokens, @Nullable Long outputTokens) {
                        usage[0] = inputTokens;
                        usage[1] = outputTokens;
                    }

                    @Override
                    public void onError(String message) {
                        failed.set(true);
                    }
                };

                List<Message> request;
                if (systemPrompt != null && !systemPrompt.isBlank()) {
                    request = new ArrayList<>(history.size() + 1);
                    request.add(Message.system(systemPrompt));
                    request.addAll(history);
                } else {
                    request = List.copyOf(history);
                }
                client.streamChat(connection, request, tools.all(), stream);

                if (failed.get()) {
                    events.error("the model stream failed");
                    events.turnFinished(usage[0], usage[1], "error");
                    return "error";
                }

                // Record the assistant's message (text + any tool calls).
                Message assistant = Message.assistant(assistantText.toString(),
                        calls.isEmpty() ? null : calls);
                history.add(assistant);

                if (calls.isEmpty()) {
                    events.turnFinished(usage[0], usage[1], "stop");
                    return "stop";
                }

                // Execute each requested call, in order, through the gate. The
                // finally guard guarantees every assistant tool_call gets a
                // matching tool result even on cancel/interrupt/exception.
                java.util.Set<String> answered = new java.util.HashSet<>();
                boolean cancelledMidCalls = false;
                try {
                    for (ToolCall call : calls) {
                        if (cancelled.getAsBoolean()) {
                            cancelledMidCalls = true;
                            approvals.cancelAll();
                            break;
                        }
                        events.toolCallRequested(call);
                        Message result = executeCall(call, events);
                        history.add(result);
                        answered.add(call.id());
                    }
                } finally {
                    for (ToolCall pendingCall : calls) {
                        if (!answered.contains(pendingCall.id())) {
                            events.toolRejected(pendingCall.id(), pendingCall.name(),
                                    cancelledMidCalls ? "cancelled" : "interrupted");
                            history.add(Message.toolResult(pendingCall.id(), pendingCall.name(),
                                    cancelledMidCalls ? "error: cancelled before execution"
                                            : "error: interrupted before execution", true));
                        }
                    }
                }
                if (cancelledMidCalls) {
                    events.turnFinished(usage[0], usage[1], "cancelled");
                    return "cancelled";
                }
            }
            events.turnFinished(null, null, "max_steps");
            return "max_steps";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            approvals.cancelAll();
            events.turnFinished(null, null, "cancelled");
            return "cancelled";
        } catch (Exception e) {
            events.error(e.getMessage() == null ? String.valueOf(e) : e.getMessage());
            events.turnFinished(null, null, "error");
            return "error";
        }
    }

    private Message executeCall(ToolCall call, LoopEvents events) throws InterruptedException {
        Tool tool = tools.find(call.name());
        if (tool == null) {
            String reason = "unknown tool: " + call.name();
            events.toolRejected(call.id(), call.name(), reason);
            return Message.toolResult(call.id(), call.name(), "error: " + reason, true);
        }

        JsonObject args = parseArgs(call.argumentsJson());
        SessionRuntime runtime = context.runtime();
        if (runtime != null && runtime.planMode()) {
            if ("TaskStop".equals(tool.name())) {
                events.toolRejected(call.id(), call.name(), "Plan 模式下不能停止后台任务");
                return Message.toolResult(call.id(), call.name(), "error: blocked in plan mode", true);
            }
            if ("Write".equals(tool.name()) || "Edit".equals(tool.name())) {
                String path = args.has("path") && args.get("path").isJsonPrimitive()
                        ? args.get("path").getAsString() : "";
                if (!path.contains(".rescue/plan")) {
                    events.toolRejected(call.id(), call.name(), "Plan 模式下只允许写计划文件");
                    return Message.toolResult(call.id(), call.name(),
                            "error: plan mode only allows editing .rescue/plan.md", true);
                }
            }
        }

        Decision decision = gate.decide(tool, args);
        if (decision == Decision.DENY) {
            String reason = gate.refusalReason(tool, args);
            String why = reason == null ? "blocked by the permission policy" : reason;
            events.toolRejected(call.id(), call.name(), why);
            return Message.toolResult(call.id(), call.name(), "error: " + why, true);
        }

        if (decision == Decision.ASK && sessionAllowed.contains(tool.name())) {
            events.approvalBypassed(call, "session_allowed");
        }
        if (decision == Decision.ASK && !sessionAllowed.contains(tool.name())) {
            Approval approval = new Approval(
                    "ap-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 10),
                    call, previewOf(call), riskOf(tool), scopeOf(tool));
            // Register the pending approval BEFORE broadcasting: a surface that
            // resolves immediately (or reloads/bootstrap concurrently) must find
            // the pending entry, and bootstrap snapshots must include it.
            java.util.concurrent.CompletableFuture<ApprovalBroker.Answer> future =
                    approvals.await(approval.approvalId(), approval);
            events.approvalRequested(approval);
            ApprovalBroker.Answer answer;
            try {
                answer = future.get();
            } catch (java.util.concurrent.ExecutionException e) {
                answer = ApprovalBroker.Answer.reject("approval failed");
            }
            if (answer == null || answer.choice() == Approval.Choice.REJECT
                    || answer.choice() == Approval.Choice.REJECT_WITH_REASON) {
                String reason = answer != null && answer.reason() != null && !answer.reason().isBlank()
                        ? "the user rejected this call: " + answer.reason()
                        : "the user rejected this call";
                events.toolRejected(call.id(), call.name(), reason);
                return Message.toolResult(call.id(), call.name(), "error: " + reason, true);
            }
            if (answer.choice() == Approval.Choice.SESSION) {
                sessionAllowed.add(tool.name());
            }
        }

        try {
            String output = tool.execute(args, context);
            events.toolExecuted(call.id(), call.name(), abbreviate(output), false);
            return Message.toolResult(call.id(), call.name(), output, false);
        } catch (Exception e) {
            String message = e.getMessage() == null ? String.valueOf(e) : e.getMessage();
            events.toolExecuted(call.id(), call.name(), "error: " + message, true);
            return Message.toolResult(call.id(), call.name(), "error: " + message, true);
        }
    }

    private static JsonObject parseArgs(String argumentsJson) {
        try {
            return argumentsJson == null || argumentsJson.isBlank()
                    ? new JsonObject()
                    : JsonParser.parseString(argumentsJson).getAsJsonObject();
        } catch (RuntimeException e) {
            return new JsonObject();
        }
    }

    private static String previewOf(ToolCall call) {
        String args = call.argumentsJson() == null ? "{}" : call.argumentsJson();
        String oneLine = args.replace('\n', ' ').replaceAll("\\s+", " ").trim();
        if (oneLine.length() > 140) {
            oneLine = oneLine.substring(0, 140) + "…";
        }
        return call.name() + " " + oneLine;
    }

    private static String riskOf(Tool tool) {
        if (!tool.mutates()) {
            return "read";
        }
        return switch (tool.name()) {
            case "Write", "Edit" -> "edit";
            case "panel_instance_action", "panel_mc_action", "panel_transcode_action", "build_panel" -> "danger";
            case "Bash", "TaskStop" -> "exec";
            default -> "exec";
        };
    }

    private static @Nullable String scopeOf(Tool tool) {
        return switch (tool.name()) {
            case "panel_instance_action", "build_panel" -> "instances:manage";
            case "panel_mc_action" -> "mc:admin";
            case "panel_transcode_action" -> "transcode";
            default -> null;
        };
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() > 4000 ? text.substring(0, 4000) + "\n…(truncated)" : text;
    }
}
