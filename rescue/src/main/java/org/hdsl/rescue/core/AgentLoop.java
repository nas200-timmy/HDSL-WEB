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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/// The agent loop: run one turn of model → tools → model until the model stops
/// asking for tools or the turn is cancelled. There is no hard round cap:
/// identical calls repeated more than twice are refused instead, so a model
/// stuck on one failing command cannot loop forever while a long useful task
/// is not cut off at an arbitrary step count.
///
/// The loop is deliberately small. It owns the message list, the streaming
/// call, the permission decision, the approval wait, and the tool execution —
/// nothing else. Session persistence, SSE fan-out, and the panel's own tools
/// all live in the layers around it.
@NotNullByDefault
public final class AgentLoop {

    private static final int MAX_DUPLICATE_CALLS = 2;
    /// Polling tools whose identical arguments are how the model checks progress
    /// on a long background task. Refusing the 3rd poll pushes the model to abandon
    /// its task or mutate commands pointlessly; give them a generous budget.
    private static final int MAX_POLL_CALLS = 20;
    private static final Set<String> POLLING_TOOLS = Set.of(
            "TaskOutput", "TaskList", "WaitFor", "panel_logs", "panel_status", "panel_self_check",
            "panel_instances_list", "transcode_inspect");
    /// How many times the same file range may be re-read before the call is
    /// refused as a duplicate. More forgiving than [MAX_DUPLICATE_CALLS]:
    /// re-checking a file once or twice while working is normal; paging back
    /// over ranges already read is the loop signature this catches.
    private static final int MAX_READ_RANGE_REPEATS = 3;
    /// After this many consecutive read-only tool calls with no successful
    /// mutation, a system-reminder is injected telling the model to implement
    /// or explain the blocker. Repeats every N calls, so a genuinely long
    /// investigation is nudged, not cut off.
    private static final int READ_ONLY_STREAK_LIMIT = 15;
    /// Consecutive tool-calling model steps with neither thinking nor text
    /// before a system-reminder tells the model to narrate its reasoning.
    private static final int SILENT_STEP_LIMIT = 10;
    private static final int MAX_DISPLAY_RESULT = 4000;
    /// How many times a transient stream failure (connect/read error, 429, 5xx)
    /// is retried before the turn ends with an error. Only failures before any
    /// output was streamed are retried, so nothing is duplicated on screen.
    private static final int MAX_STREAM_RETRIES = 3;
    /// Exponential backoff, in seconds: 1, 2, 4 … A rate limiter that asks the
    /// caller to wait is answered with 800 ms far too fast — the retry only
    /// spends the quota the pause was protecting. When the endpoint names
    /// `Retry-After`, that pause wins (clamped by
    /// [ModelHttpException#MAX_RETRY_AFTER_MILLIS]).
    private static final long STREAM_RETRY_BASE_MILLIS = 1_000;
    private static final long STREAM_RETRY_MAX_MILLIS = 30_000;
    private static final java.util.regex.Pattern HTTP_STATUS =
            java.util.regex.Pattern.compile("(?i)http\\s+(\\d{3})");
    /// Tools whose calls mutate shared session state or must stay strictly
    /// ordered, so a batch containing one of them runs sequentially even when
    /// every call looks read-only. (Read-only Bash, Read/Grep/Glob, FetchURL,
    /// WebSearch, panel queries and Agent all qualify for parallel execution.)
    private static final Set<String> SERIAL_ONLY_TOOLS = Set.of(
            "TodoList", "AskUserQuestion", "ExitPlanMode", "CompactContext", "TaskStop", "AgentControl");
    /// Cap on one parallel batch: a model that asks for 20 reads at once still
    /// gets them, just in waves, so a single step cannot spawn unbounded
    /// processes or connections.
    private static final int MAX_PARALLEL_TOOLS = 8;
    /// Daemon executor for concurrent read-only tool calls in one model step.
    /// Uses virtual threads on Java 21+ and a cached daemon platform pool on 17.
    /// Verified on JDK 21 via javap: Process.waitFor() parks on a ReentrantLock
    /// Condition (native waitpid runs on the JVM's internal reaper platform
    /// threads), so process execution here does not pin virtual-thread carriers.
    private static final ExecutorService PARALLEL_POOL = VirtualThreadSupport.newPerTaskExecutor("rescue-tool");
    private static final ScheduledExecutorService CANCEL_WATCHER = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "rescue-cancel-watch");
        thread.setDaemon(true);
        return thread;
    });

    private static final class StreamDraft {
        final StringBuilder text = new StringBuilder();
        final StringBuilder thinking = new StringBuilder();
        final Long[] usage = new Long[2];
        boolean open;

        void reset() {
            text.setLength(0);
            thinking.setLength(0);
            usage[0] = null;
            usage[1] = null;
            open = true;
        }
    }

    static int duplicateBudget(String toolName) {
        // SshSession talks to live remote machines: identical commands on a remote host can
        // legitimately run many times (checking status, polling build progress, reading logs),
        // and remote state changes between calls. Exempt it from the duplicate budget.
        if ("SshSession".equals(toolName)) return 1_000_000;
        return POLLING_TOOLS.contains(toolName) ? MAX_POLL_CALLS : MAX_DUPLICATE_CALLS;
    }

    private static void commitDraft(StreamDraft draft, List<Message> history, String model) {
        if (!draft.open) return;
        draft.open = false;
        if (!draft.text.toString().isBlank() || !draft.thinking.toString().isBlank()) {
            history.add(Message.assistant(draft.text.toString(), null,
                    draft.thinking.length() == 0 ? null : draft.thinking.toString(), model));
        }
    }

    private final Set<Future<?>> activeTools = ConcurrentHashMap.newKeySet();
    /// Approval ids requested by THIS loop instance (not sibling sub-agents
    /// sharing the same ApprovalBroker). Cleared when answered.
    private final Set<String> ownApprovalIds = ConcurrentHashMap.newKeySet();
    private volatile @Nullable ModelClient activeClient;

    private void cancelOngoing() {
        ModelClient client = activeClient;
        if (client != null) {
            try { client.cancelCurrent(); } catch (RuntimeException ignored) { }
        }
        for (Future<?> future : activeTools) {
            future.cancel(true);
        }
        if (rearmApprovals) {
            approvals.cancelAll();
            if (context.runtime() != null) context.runtime().questions().cancelAll();
        } else {
            releaseInteractions();
        }
    }

    private final ToolRegistry tools;
    private final ToolContext context;
    private final PermissionGate gate;
    private final ApprovalBroker approvals;
    private final BooleanSupplier cancelled;
    /// Free-approval keys for the rest of the session (see ShellPolicy.scopeKey).
    /// Owned by the caller so it survives across turns.
    private final Set<String> sessionAllowed;
    private final @Nullable String systemPrompt;
    private final @Nullable java.util.Queue<Message> injections;
    /// Whether runTurn resets the shared approval broker on entry. True for a
    /// top-level turn; false for a sub-agent loop, which shares its parent's
    /// broker and must not clear the parent's pending approval or cancellation
    /// latch when it starts.
    private final boolean rearmApprovals;

    public AgentLoop(ToolRegistry tools, ToolContext context, PermissionGate gate,
                     ApprovalBroker approvals, BooleanSupplier cancelled) {
        this(tools, context, gate, approvals, cancelled, new HashSet<>(), null, null, true);
    }

    public AgentLoop(ToolRegistry tools, ToolContext context, PermissionGate gate,
                     ApprovalBroker approvals, BooleanSupplier cancelled,
                     Set<String> sessionAllowed, @Nullable String systemPrompt) {
        this(tools, context, gate, approvals, cancelled, sessionAllowed, systemPrompt, null, true);
    }

    public AgentLoop(ToolRegistry tools, ToolContext context, PermissionGate gate,
                     ApprovalBroker approvals, BooleanSupplier cancelled,
                     Set<String> sessionAllowed, @Nullable String systemPrompt,
                     @Nullable java.util.Queue<Message> injections) {
        this(tools, context, gate, approvals, cancelled, sessionAllowed, systemPrompt, injections, true);
    }

    public AgentLoop(ToolRegistry tools, ToolContext context, PermissionGate gate,
                     ApprovalBroker approvals, BooleanSupplier cancelled,
                     Set<String> sessionAllowed, @Nullable String systemPrompt,
                     @Nullable java.util.Queue<Message> injections,
                     boolean rearmApprovals) {
        this.tools = tools;
        this.context = context;
        this.gate = gate;
        this.approvals = approvals;
        this.cancelled = cancelled;
        this.sessionAllowed = sessionAllowed;
        this.systemPrompt = systemPrompt;
        this.injections = injections;
        this.rearmApprovals = rearmApprovals;
    }

    /// Runs one turn.
    ///
    /// @param history    the conversation so far (mutated: the turn appends to it)
    /// @param connection the model connection
    /// @param events     the event sink
    /// @return the stop reason (`stop`, `cancelled`, or `error`)
    public String runTurn(List<Message> history, ModelConnection connection, LoopEvents events) {
        return runTurn(history, connection, events, ModelClients.forConnection(connection));
    }

    /// Repairs historical tool-call pairing before a request is sent: every
    /// assistant message with tool_calls must be followed by tool messages for
    /// each call id, and orphan tool messages are dropped. Tools whose call id
    /// streamed empty or mismatched are matched by order; only when there is no
    /// result at all is an `interrupted` placeholder inserted.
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
                List<ToolCall> calls = new ArrayList<>(m.calls().size());
                boolean callsChanged = false;
                for (ToolCall call : m.calls()) {
                    String id = call.id();
                    if (id == null || id.isBlank()) {
                        id = "call_recovered_" + UUID.randomUUID().toString().replace("-", "");
                        callsChanged = true;
                    }
                    calls.add(new ToolCall(id, call.name(), call.argumentsJson()));
                }
                if (callsChanged) {
                    changed = true;
                    out.add(Message.assistant(m.content(), calls, m.thinking(), m.model()));
                } else {
                    out.add(m);
                }
                int j = i + 1;
                List<Message> following = new ArrayList<>();
                while (j < history.size() && history.get(j).role() == Message.Role.TOOL) {
                    following.add(history.get(j));
                    j++;
                }
                Map<String, Message> byId = new LinkedHashMap<>();
                for (Message tool : following) {
                    String id = tool.toolCallId();
                    if (id != null && !id.isBlank()) {
                        byId.putIfAbsent(id, tool);
                    }
                }
                IdentityHashMap<Message, Boolean> used = new IdentityHashMap<>();
                for (ToolCall call : calls) {
                    Message result = byId.get(call.id());
                    if (result != null && used.containsKey(result)) {
                        result = null;
                    }
                    if (result == null) {
                        for (Message tool : following) {
                            if (!used.containsKey(tool)) {
                                result = tool;
                                break;
                            }
                        }
                    }
                    if (result == null) {
                        changed = true;
                        out.add(Message.toolResult(call.id(), call.name(),
                                "{\"error\":\"interrupted\",\"message\":\"tool result missing in history (recovered)\"}",
                                true));
                        continue;
                    }
                    used.put(result, true);
                    String resultId = result.toolCallId();
                    if (resultId == null || !resultId.equals(call.id())) {
                        changed = true;
                        result = new Message(Message.Role.TOOL, result.content(), null,
                                call.id(), result.name(), result.isError(), result.images());
                    }
                    out.add(result);
                }
                for (Message tool : following) {
                    if (!used.containsKey(tool)) {
                        changed = true;
                    }
                }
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
        activeClient = client;
        Thread turnThread = Thread.currentThread();
        ScheduledFuture<?> cancelWatch = CANCEL_WATCHER.scheduleAtFixedRate(() -> {
            if (cancelled.getAsBoolean() || turnThread.isInterrupted()) {
                cancelOngoing();
            }
        }, 50, 75, TimeUnit.MILLISECONDS);
        StreamDraft[] draftHolder = {new StreamDraft()};
        try {
            // A previous turn may have been cancelled or the instance stopped;
            // clear that latch so this turn can ask for approvals normally.
            // A sub-agent shares its parent's broker and must not reset it:
            // the parent may be waiting on an approval card right now.
            if (rearmApprovals) {
                approvals.rearm();
            }
            sanitizeHistory(history);
            Map<String, Integer> callCounts = new ConcurrentHashMap<>();
            LoopGuards guards = new LoopGuards();
            // 档位被端点拒绝（400）时不静默丢思考：退回 medium 再试一次。
            ModelConnection activeConnection = connection;
            boolean thinkingDowngraded = false;
            while (true) {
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
                // Idle-loop nudge from the previous tool round (see LoopGuards).
                synchronized (guards) {
                    if (guards.reminderPending) {
                        guards.reminderPending = false;
                        int n = guards.reminderCountSnapshot > 0
                                ? guards.reminderCountSnapshot : guards.idleStreak;
                        String reminderText = "<system-reminder>\n已连续 " + n
                                + " 次调用没有获得新信息或完成新改动。请不要重复已读过的内容和同一查询；"
                                + "如果用户要求的是排查/审查报告，信息足够后直接整理结论交付；"
                                + "如果任务需要落地修改，信息足够就用 Edit/Write 实施。"
                                + "确实卡住就说明具体卡点。\n</system-reminder>";
                        Message reminder = Message.user(reminderText);
                        history.add(reminder);
                        events.userMessageInjected(reminder.content(), null);
                    }
                    if (guards.silentReminderPending) {
                        guards.silentReminderPending = false;
                        String reminderText = "<system-reminder>\n你已经连续 "
                                + guards.silentReminderCountSnapshot
                                + " 步只调用工具、没有输出任何思考或文字说明。"
                                + "请先用一两句话说明当前判断或下一步计划，再继续调用工具，"
                                + "让用户知道你在做什么、为什么这样做。\n</system-reminder>";
                        Message reminder = Message.user(reminderText);
                        history.add(reminder);
                        events.userMessageInjected(reminder.content(), null);
                    }
                }
                if (cancelled.getAsBoolean()) {
                    approvals.cancelAll();
                    events.turnFinished(null, null, "cancelled");
                    return "cancelled";
                }
                // A CompactContext call only records the request; the rewrite
                // happens here, between tool rounds, so the assistant's tool
                // calls stay adjacent to their results.
                SessionRuntime runtime = context.runtime();
                if (runtime != null) {
                    SessionRuntime.CompactionRequest request = runtime.takeContextCompaction();
                    if (request != null) {
                        java.util.function.Consumer<SessionRuntime.CompactionRequest> compactor =
                                runtime.contextCompactor();
                        if (compactor != null) {
                            try {
                                compactor.accept(request);
                            } catch (RuntimeException e) {
                                // The host reports its own failure; the turn goes on
                                // with whatever history it still has.
                                events.error("context compaction failed: "
                                        + (e.getMessage() == null ? String.valueOf(e) : e.getMessage()));
                            }
                        }
                    }
                }

                StreamDraft draft = draftHolder[0];
                draft.reset();
                StringBuilder assistantText = draft.text;
                StringBuilder assistantThinking = draft.thinking;
                List<ToolCall> calls = new ArrayList<>();
                Long[] usage = draft.usage;
                /// usage 里单独报的思考 token 数（null = 服务商没报）。
                Long[] thinkingUsage = new Long[1];
                List<Message> request;
                String currentModel = activeConnection.model();
                if (systemPrompt != null && !systemPrompt.isBlank()) {
                    request = new ArrayList<>(history.size() + 2);
                    request.add(Message.system(systemPrompt));
                    request.addAll(history);
                } else {
                    request = new ArrayList<>(history);
                }

                // One request/stream round, retried on a transient failure
                // while nothing has been emitted yet.
                events.modelStepStarted(currentModel);
                int attempt = 0;
                while (true) {
                    assistantText.setLength(0);
                    assistantThinking.setLength(0);
                    calls.clear();
                    usage[0] = null;
                    usage[1] = null;
                    thinkingUsage[0] = null;
                    AtomicBoolean failed = new AtomicBoolean(false);
                    AtomicBoolean emitted = new AtomicBoolean(false);

                    StreamHandler stream = new StreamHandler() {
                        @Override
                        public void onTextDelta(String text) {
                            emitted.set(true);
                            assistantText.append(text);
                            events.assistantText(text);
                        }

                        @Override
                        public void onThinkingDelta(String text) {
                            emitted.set(true);
                            assistantThinking.append(text);
                            events.thinkingText(text);
                        }

                        @Override
                        public void onThinkingUsage(long tokens) {
                            thinkingUsage[0] = tokens;
                            events.thinkingUsage(tokens);
                        }

                        @Override
                        public void onToolPrepare(String name) {
                            emitted.set(true);
                            events.toolPrepared(name);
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

                    java.io.IOException ioFailure = null;
                    if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                        throw new InterruptedException("cancelled");
                    }
                    try {
                        client.streamChat(activeConnection, request, visibleToolsForHost(tools.all(), context.runtime()), stream);
                    } catch (java.io.IOException e) {
                        ioFailure = e;
                    }
                    if (cancelled.getAsBoolean()) {
                        commitDraft(draft, history, connection.model());
                        releaseInteractions();
                        events.turnFinished(usage[0], usage[1], "cancelled");
                        return "cancelled";
                    }
                    if (Thread.currentThread().isInterrupted()) {
                        throw new InterruptedException("cancelled");
                    }

                    String failure = ioFailure != null ? failureMessage(ioFailure)
                            : failed.get() ? "the model stream failed" : null;
                    if (failure == null) {
                        break;
                    }
                    if (!thinkingDowngraded && !emitted.get()
                            && ioFailure instanceof org.hdsl.rescue.model.ModelHttpException http
                            && http.statusCode() == 400
                            && !activeConnection.level().isBlank()
                            && !"off".equalsIgnoreCase(activeConnection.level())
                            && !"none".equalsIgnoreCase(activeConnection.level())
                            && !"medium".equalsIgnoreCase(activeConnection.level())) {
                        // 思考档位被端点拒绝：降级到 medium 重试一次，仍然要求思考。
                        thinkingDowngraded = true;
                        activeConnection = activeConnection.withReasoningLevel("medium");
                        continue;
                    }
                    boolean canRetry = attempt < MAX_STREAM_RETRIES
                            && !emitted.get()
                            && !cancelled.getAsBoolean()
                            && retryableFailure(failure);
                    if (!canRetry) {
                        // Keep whatever text/thinking was already streamed before
                        // the failure: the user saw it on screen, and the next
                        // turn must know what was already said instead of
                        // dropping the whole step (half a sentence lost to one
                        // transient 5xx is a real loss of work).
                        commitDraft(draft, history, activeConnection.model());
                        if (ioFailure != null) {
                            throw ioFailure;
                        }
                        events.error(failure);
                        events.turnFinished(usage[0], usage[1], "error");
                        return "error";
                    }
                    attempt++;
                    // A rate limit that named its pause is obeyed; everything
                    // else gets exponential backoff (1s, 2s, 4s …).
                    long wait = retryDelayMillis(attempt, ioFailure);
                    events.streamRetrying(attempt, failure, wait);
                    Thread.sleep(wait);
                }

                // Billed usage of this model step: report it before the next
                // tool round so the context meter and the running session
                // totals update live instead of only at the end of the turn.
                if (usage[0] != null || usage[1] != null) {
                    events.stepUsage(usage[0], usage[1]);
                }

                // Record the assistant's message (thinking + text + any tool calls).
                // The thinking text stays on the message so a reopened session
                // can show it for review; model clients never send it back.
                List<ToolCall> historyCalls = new ArrayList<>(calls.size());
                for (ToolCall c : calls) {
                    if ("SshSession".equals(c.name())) {
                        JsonObject rawObj;
                        try { rawObj = c.argumentsJson() == null ? new JsonObject() : JsonParser.parseString(c.argumentsJson()).getAsJsonObject(); }
                        catch (RuntimeException e) { rawObj = new JsonObject(); }
                        historyCalls.add(new ToolCall(c.id(), c.name(), SshSessionBridge.sanitizeArgs(rawObj).toString()));
                    } else {
                        historyCalls.add(c);
                    }
                }
                Message assistant = Message.assistant(assistantText.toString(),
                        calls.isEmpty() ? null : historyCalls,
                        assistantThinking.length() == 0 ? null : assistantThinking.toString(),
                        activeConnection.model());
                history.add(assistant);
                draft.open = false;

                boolean hadThinking = assistantThinking.length() > 0
                        || (thinkingUsage[0] != null && thinkingUsage[0] > 0);
                events.modelStepFinished(activeConnection.model(), activeConnection.level(), hadThinking);

                if (calls.isEmpty()) {
                    events.turnFinished(usage[0], usage[1], "stop");
                    return "stop";
                }

                // Track whether this step narrated anything (thinking/text). A
                // model that fires tool calls without either is the "silent
                // tool loop" pattern; LoopGuards nags after a few in a row.
                boolean narrated = hadThinking || !assistantText.toString().isBlank();
                guards.observeStepNarration(narrated);

                // Execute each requested call through the gate: consecutive
                // read-only calls (no approval needed) run in parallel so a
                // step like "run these 6 inspections" is as fast as its
                // slowest command, while any mutating / approval-gated /
                // stateful call runs alone, in order. Results are appended to
                // history in call order regardless of completion order. The
                // finally guard guarantees every assistant tool_call gets a
                // matching tool result even on cancel/interrupt/exception.
                Set<String> answered = new HashSet<>();
                boolean cancelledMidCalls = false;
                try {
                    int i = 0;
                    while (i < calls.size()) {
                        if (cancelled.getAsBoolean()) {
                            cancelledMidCalls = true;
                            approvals.cancelAll();
                            break;
                        }
                        int end = i;
                        java.util.Set<String> sshCardsInBatch = new java.util.HashSet<>();
                        while (end < calls.size() && end - i < MAX_PARALLEL_TOOLS
                                && parallelizable(calls.get(end))) {
                            String sshCard = sshBatchCard(calls.get(end));
                            if (sshCard != null && !sshCardsInBatch.add(sshCard)) break;
                            end++;
                        }
                        if (end - i >= 2) {
                            List<ToolCall> batch = calls.subList(i, end);
                            for (ToolCall call : batch) {
                                events.toolCallRequested(redactToolCall(call));
                            }
                            List<Future<Message>> futures = new ArrayList<>();
                            try {
                                for (ToolCall call : batch) {
                                    Future<Message> future = PARALLEL_POOL.submit(
                                            () -> executeCallQuiet(call, events, callCounts, guards));
                                    futures.add(future);
                                    activeTools.add(future);
                                }
                                for (int k = 0; k < batch.size(); k++) {
                                    ToolCall call = batch.get(k);
                                    Message result = awaitTool(call, futures.get(k));
                                    history.add(result);
                                    answered.add(call.id());
                                }
                            } finally {
                                for (Future<Message> future : futures) {
                                    activeTools.remove(future);
                                    if (cancelled.getAsBoolean()) future.cancel(true);
                                }
                            }
                            i = end;
                            continue;
                        }
                        ToolCall call = calls.get(i);
                        events.toolCallRequested(redactToolCall(call));
                        Future<Message> future = PARALLEL_POOL.submit(
                                () -> executeCallQuiet(call, events, callCounts, guards));
                        activeTools.add(future);
                        Message result;
                        try {
                            result = awaitTool(call, future);
                        } finally {
                            activeTools.remove(future);
                            if (cancelled.getAsBoolean()) future.cancel(true);
                        }
                        history.add(result);
                        answered.add(call.id());
                        i++;
                    }
                } finally {
                    boolean cancelledNow = cancelledMidCalls || cancelled.getAsBoolean();
                    for (ToolCall pendingCall : calls) {
                        if (!answered.contains(pendingCall.id())) {
                            events.toolRejected(pendingCall.id(), pendingCall.name(),
                                    cancelledNow ? "cancelled" : "interrupted");
                            history.add(Message.toolResult(pendingCall.id(), pendingCall.name(),
                                    cancelledNow ? "error: cancelled before execution"
                                            : "error: interrupted before execution", true));
                        }
                    }
                }
                if (cancelledMidCalls) {
                    events.turnFinished(usage[0], usage[1], "cancelled");
                    return "cancelled";
                }
            }
        } catch (InterruptedException e) {
            StreamDraft draft = draftHolder[0];
            Long input = draft.open ? draft.usage[0] : null;
            Long output = draft.open ? draft.usage[1] : null;
            commitDraft(draft, history, connection.model());
            Thread.currentThread().interrupt();
            releaseInteractions();
            events.turnFinished(input, output, "cancelled");
            return "cancelled";
        } catch (Exception e) {
            if (cancelled.getAsBoolean()) {
                StreamDraft draft = draftHolder[0];
                commitDraft(draft, history, connection.model());
                releaseInteractions();
                events.turnFinished(null, null, "cancelled");
                return "cancelled";
            }
            // A tool thread (or a parallel worker) may still be blocked on a
            // pending approval/question when the turn dies here: release them
            // so no thread and no broker entry is left behind.
            releaseInteractions();
            events.error(e.getMessage() == null ? String.valueOf(e) : e.getMessage());
            events.turnFinished(null, null, "error");
            return "error";
        } finally {
            cancelWatch.cancel(false);
            activeClient = null;
            if (cancelled.getAsBoolean()) {
                cancelOngoing();
            }
        }
    }

    /// Completes every pending approval and question of this session so a turn
    /// that dies mid-call cannot leave a blocked tool thread behind.
    private void releaseInteractions() {
        if (rearmApprovals) {
            approvals.cancelAll();
            SessionRuntime rt = context.runtime();
            if (rt != null) rt.questions().cancelAll();
            ownApprovalIds.clear();
            return;
        }
        approvals.cancelIds(ownApprovalIds);
        ownApprovalIds.clear();
        SessionRuntime rt = context.runtime();
        if (rt != null && rt.subagentOwnerId() != null) {
            rt.questions().dropByOwner(rt.subagentOwnerId());
        }
    }

    /// Returns the card whose ordering must be preserved inside one parallel batch,
    /// or null for non-SSH calls and connection creation (which is always serial).
    static @Nullable String sshBatchCard(ToolCall call) {
        if (!"SshSession".equals(call.name())) return null;
        try {
            JsonObject args = JsonParser.parseString(call.argumentsJson()).getAsJsonObject();
            String action = stringArgOf(args, "action");
            if ("list".equals(action) || "connect".equals(action)) return null;
            String card = stringArgOf(args, "sessionId");
            return card == null || card.isBlank() ? "<missing-card>" : card;
        } catch (RuntimeException e) {
            return "<invalid-ssh-call>";
        }
    }

    /// Whether this call may run concurrently with the next one in the same
    /// model step: a known tool that is read-only under the current arguments
    /// and would be allowed by the gate without asking. Anything that mutates,
    /// needs approval, is unknown, or touches shared session state stays on the
    /// serial path.
    private boolean parallelizable(ToolCall call) {
        if (SERIAL_ONLY_TOOLS.contains(call.name())) {
            return false;
        }
        Tool tool = tools.find(call.name());
        if (tool == null) {
            return false;
        }
        JsonObject args;
        try {
            String raw = call.argumentsJson();
            args = raw == null || raw.isBlank() ? new JsonObject()
                    : JsonParser.parseString(raw).getAsJsonObject();
        } catch (RuntimeException e) {
            return false;
        }
        if ("SshSession".equals(call.name())) {
            // Different cards are independent. The batch builder stops before a second call
            // targeting the same card, so same-card ordering never depends on lock timing.
            String act = args.has("action") && args.get("action").isJsonPrimitive() ? args.get("action").getAsString() : "";
            if (act.equals("disconnect") || act.equals("connect")) return false;
            return gate.decide(tool, args) == Decision.ALLOW;
        }
        if (PermissionGate.isMutatingCall(tool, args)) {
            return false;
        }
        return gate.decide(tool, args) == Decision.ALLOW;
    }

    private Message awaitTool(ToolCall call, Future<Message> future) throws InterruptedException {
        while (true) {
            try {
                return future.get(100, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                    future.cancel(true);
                    throw new InterruptedException("cancelled");
                }
            } catch (CancellationException e) {
                throw new InterruptedException("cancelled");
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                String body = failureBody(cause);
                return Message.toolResult(call.id(), call.name(), body, true);
            }
        }
    }

    /// Runs one call on a pool thread; an unexpected runtime failure becomes
    /// the call's tool result instead of killing the future silently.
    private Message executeCallQuiet(ToolCall call, LoopEvents events, Map<String, Integer> callCounts,
                                     LoopGuards guards) {
        try {
            return executeCall(call, events, callCounts, guards);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Message.toolResult(call.id(), call.name(),
                    "{\"error\":\"cancelled\",\"message\":\"interrupted\"}", true);
        } catch (RuntimeException e) {
            String body = failureBody(e);
            events.toolExecuted(call.id(), call.name(), body, true);
            return Message.toolResult(call.id(), call.name(), body, true);
        }
    }

    /// A per-call view of the shared [ToolContext] whose [activeCallId] and
    /// [setActiveCallId] are local to this call, so concurrent workers never
    /// clobber each other's call id (sub-agents link back to the Agent call
    /// that spawned them). Everything else is delegated to the shared context.
    private final class CallScopedContext implements ToolContext {
        private final ToolContext base;
        private volatile @Nullable String activeCallId;
        private volatile @Nullable String ownReadPath;
        private volatile @Nullable int[] ownReadRange;

        CallScopedContext(ToolContext base) {
            this.base = base;
        }

        @Override public Path workspace() { return base.workspace(); }
        @Override public boolean isCancelled() { return base.isCancelled(); }
        @Override public Runnable onCancel(Runnable hook) { return base.onCancel(hook); }
        @Override public Path resolve(String path) throws ToolException { return base.resolve(path); }
        @Override public @Nullable SessionRuntime runtime() { return base.runtime(); }
        @Override public java.util.List<String> wrapCommand(java.util.List<String> argv) { return base.wrapCommand(argv); }
        @Override public void prepareChildEnvironment(java.util.Map<String, String> environment) { base.prepareChildEnvironment(environment); }
        @Override public void afterFileWritten(Path path) { base.afterFileWritten(path); }
        @Override public void recordFileState(Path path, FileStamp stamp) { base.recordFileState(path, stamp); }
        @Override public void recordReadRange(Path path, @org.jetbrains.annotations.Nullable Integer fromLine,
                                             @org.jetbrains.annotations.Nullable Integer toLineInclusive) {
            if (path == null) return;
            ownReadPath = path.toAbsolutePath().normalize().toString();
            ownReadRange = fromLine != null && toLineInclusive != null && fromLine <= toLineInclusive
                    ? new int[]{fromLine, toLineInclusive} : null;
        }
        @Override public @org.jetbrains.annotations.Nullable int[] lastReadRange(Path path) {
            if (path == null || ownReadRange == null || ownReadPath == null
                    || !ownReadPath.equals(path.toAbsolutePath().normalize().toString())) {
                return null;
            }
            return new int[]{ownReadRange[0], ownReadRange[1]};
        }
        @Override public @Nullable FileStamp fileState(Path path) { return base.fileState(path); }
        @Override public java.util.Map<String, FileStamp> fileStates() { return base.fileStates(); }
        @Override public @Nullable String panelApiBase() { return base.panelApiBase(); }
        @Override public @Nullable String panelToken() { return base.panelToken(); }
        @Override public @Nullable PermissionGate previewGate() { return base.previewGate(); }
        @Override public @Nullable String activeCallId() { return activeCallId; }
        @Override public void setActiveCallId(@Nullable String callId) { this.activeCallId = callId; }
    }

    private Message executeCall(ToolCall call, LoopEvents events, Map<String, Integer> callCounts,
                                LoopGuards guards)
            throws InterruptedException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("cancelled");
        }
        Tool tool = tools.find(call.name());
        if (tool == null) {
            String reason = "unknown tool: " + call.name();
            events.toolRejected(call.id(), call.name(), reason);
            return Message.toolResult(call.id(), call.name(),
                    "{\"error\":\"unknown_tool\",\"message\":\"" + jsonEscape(reason) + "\"}", true);
        }
        ToolActivation activation = context.runtime() == null ? null : context.runtime().toolActivation();
        if (activation != null && activation.isDeferredUnloaded(call.name())) {
            String msg = "Tool '" + call.name() + "' is deferred to save context and is not loaded yet. "
                    + "Call " + ToolActivation.TOOL_NAME + " with names=[\"" + call.name() + "\"] first, "
                    + "then call " + call.name() + " on the next step with the exact parameters.";
            events.toolExecuted(call.id(), call.name(), msg, true);
            return Message.toolResult(call.id(), call.name(),
                    "{\"error\":\"tool_not_loaded\",\"message\":\"" + jsonEscape(msg) + "\"}", true);
        }

        JsonObject args;
        String rawArgs = call.argumentsJson() == null ? "" : call.argumentsJson();
        try {
            args = rawArgs.isBlank() ? new JsonObject()
                    : JsonParser.parseString(rawArgs).getAsJsonObject();
        } catch (RuntimeException e) {
            String body = "{\"error\":\"invalid_arguments\",\"message\":"
                    + "\"tool arguments are not valid JSON; resend a valid object\"}";
            events.toolExecuted(call.id(), call.name(), body, true);
            return Message.toolResult(call.id(), call.name(), body, true);
        }

        // Semantic duplicate first: re-reading a range of a file already read
        // (even with a different offset) is the paging-loop signature the
        // exact call-key check cannot see. Its verdict is authoritative for
        // Read — an unchanged re-read within the repeat budget must not be
        // refused by the raw key check just because the arguments match.
        boolean readRangeChecked = false;
        if ("Read".equals(call.name())) {
            String duplicate = guards.readRangeDuplicate(args);
            readRangeChecked = duplicate == null;
            if (duplicate != null) {
                guards.observe(call.name(), args, false);
                String body = "{\"error\":\"duplicate_read\",\"message\":\"" + jsonEscape(duplicate) + "\"}";
                events.toolExecuted(call.id(), call.name(), body, true);
                return Message.toolResult(call.id(), call.name(), body, true);
            }
        }
        String callKey = semanticCallKey(call.name(), args, rawArgs);
        int maxDup = duplicateBudget(call.name());
        int seen = callCounts.merge(callKey, 1, Integer::sum);
        if (seen > maxDup && !readRangeChecked) {
            guards.observe(call.name(), args, false);
            String body = "{\"error\":\"duplicate_call\",\"message\":"
                    + "\"同样的调用已重复多次，换个思路或直接问用户。\"}";
            events.toolExecuted(call.id(), call.name(), body, true);
            return Message.toolResult(call.id(), call.name(), body, true);
        }

        SessionRuntime runtime = context.runtime();
        if (runtime != null && runtime.planMode()) {
            if ("TaskStop".equals(tool.name()) || "AgentControl".equals(tool.name())) {
                events.toolRejected(call.id(), call.name(), "Plan 模式下不能停止后台任务或子代理");
                return Message.toolResult(call.id(), call.name(),
                        "{\"error\":\"plan_mode\",\"message\":\"blocked in plan mode\"}", true);
            }
            if ("Write".equals(tool.name()) || "Edit".equals(tool.name())) {
                String path = args.has("path") && args.get("path").isJsonPrimitive()
                        ? args.get("path").getAsString() : "";
                if (!isPlanFile(path)) {
                    events.toolRejected(call.id(), call.name(), "Plan 模式下只允许写计划文件");
                    return Message.toolResult(call.id(), call.name(),
                            "{\"error\":\"plan_mode\",\"message\":\"plan mode only allows editing .rescue/plan.md\"}",
                            true);
                }
            } else if ("Bash".equals(tool.name())) {
                String command = ShellPolicy.bashCommand(args);
                if (!ShellPolicy.isReadOnlyCommand(command)) {
                    events.toolRejected(call.id(), call.name(), "Plan 模式下只允许只读命令");
                    return Message.toolResult(call.id(), call.name(),
                            "{\"error\":\"plan_mode\",\"message\":\"plan mode only allows read-only commands; write the plan to .rescue/plan.md and call ExitPlanMode\"}",
                            true);
                }
            } else if ("Git".equals(tool.name())) {
                if (GitPolicy.isMutating(args)) {
                    events.toolRejected(call.id(), call.name(), "Plan 模式下只允许只读 Git 操作");
                    return Message.toolResult(call.id(), call.name(),
                            "{\"error\":\"plan_mode\",\"message\":\"plan mode only allows read-only Git actions "
                                    + "(status/diff/log/show/ls-files/rev-parse/tag/remote/branch list/stash list/which); "
                                    + "committing, checking out, resetting, merging, rebasing and stashing are "
                                    + "changes—write the plan to .rescue/plan.md and call ExitPlanMode\"}",
                            true);
                }
            } else if ("pkg".equals(tool.name()) || "root_file".equals(tool.name())) {
                if (RootPolicy.isMutating(tool.name(), args)) {
                    events.toolRejected(call.id(), call.name(), "Plan 模式下只允许只读的包管理/系统文件查询");
                    return Message.toolResult(call.id(), call.name(),
                            "{\"error\":\"plan_mode\",\"message\":\"plan mode only allows read-only pkg/root_file "
                                    + "actions (detect/search/info/status/verify/sources_list, read/stat/list_backups); "
                                    + "write the plan to .rescue/plan.md and call ExitPlanMode\"}",
                            true);
                }
            } else if ("transcode_manage".equals(tool.name())) {
                String a = args.has("action") && args.get("action").isJsonPrimitive()
                        ? args.get("action").getAsString().trim().toLowerCase(java.util.Locale.ROOT) : "";
                if (!"ffmpeg_wait".equals(a)) {
                    events.toolRejected(call.id(), call.name(), "Plan 模式下只允许只读转码查询（可用 transcode_inspect 或 ffmpeg_wait），不能提交或管理转码队列");
                    return Message.toolResult(call.id(), call.name(),
                            "{\"error\":\"plan_mode\",\"message\":\"plan mode only allows read-only transcode inspection via transcode_inspect or ffmpeg_wait; write the plan and call ExitPlanMode\"}",
                            true);
                }
            } else if (RuntimePolicy.TOOL_NAME.equals(tool.name())) {
                if (RuntimePolicy.isMutating(args)) {
                    events.toolRejected(call.id(), call.name(), "Plan 模式下只允许只读运行时查询（action=list / resolve），不能安装或卸载运行时");
                    return Message.toolResult(call.id(), call.name(),
                            "{\"error\":\"plan_mode\",\"message\":\"plan mode only allows read-only panel_runtime_manage (list/resolve); write the plan and call ExitPlanMode\"}",
                            true);
                }
            } else if ("Archive".equals(tool.name())) {
                String a = args.has("action") && args.get("action").isJsonPrimitive()
                        ? args.get("action").getAsString().trim() : "";
                if (!"list".equalsIgnoreCase(a)) {
                    events.toolRejected(call.id(), call.name(), "Plan 模式下只允许 Archive action=list 查看归档目录，不能解压或打包修改文件");
                    return Message.toolResult(call.id(), call.name(),
                            "{\"error\":\"plan_mode\",\"message\":\"plan mode only allows Archive action=list; write the plan and call ExitPlanMode\"}",
                            true);
                }
            } else if ("Checkpoint".equals(tool.name())) {
                String a = args.has("action") && args.get("action").isJsonPrimitive()
                        ? args.get("action").getAsString().trim() : "list";
                if (!"list".equalsIgnoreCase(a)) {
                    events.toolRejected(call.id(), call.name(), "Plan 模式下只允许查看检查点备份");
                    return Message.toolResult(call.id(), call.name(),
                            "{\"error\":\"plan_mode\",\"message\":\"plan mode only allows Checkpoint action=list\"}",
                            true);
                }
            } else if ("http_request".equals(tool.name())) {
                String method = args.has("method") && args.get("method").isJsonPrimitive()
                        ? args.get("method").getAsString().trim().toUpperCase(java.util.Locale.ROOT) : "";
                if (!(method.equals("GET") || method.equals("HEAD") || method.equals("OPTIONS"))) {
                    events.toolRejected(call.id(), call.name(), "Plan 模式下只允许只读 HTTP 请求");
                    return Message.toolResult(call.id(), call.name(),
                            "{\"error\":\"plan_mode\",\"message\":\"plan mode only allows GET/HEAD/OPTIONS http_request calls\"}",
                            true);
                }
            } else if ("panel_instance_action".equals(tool.name())) {
                String action = args.has("action") && args.get("action").isJsonPrimitive()
                        ? args.get("action").getAsString().trim() : "";
                if (!"status".equalsIgnoreCase(action)) {
                    events.toolRejected(call.id(), call.name(), "Plan 模式下只允许查看实例状态");
                    return Message.toolResult(call.id(), call.name(),
                            "{\"error\":\"plan_mode\",\"message\":\"plan mode only allows panel_instance_action action=status\"}",
                            true);
                }
            } else if (tool.mutates()) {
                events.toolRejected(call.id(), call.name(), "Plan 模式下不允许修改操作");
                return Message.toolResult(call.id(), call.name(),
                        "{\"error\":\"plan_mode\",\"message\":\"blocked in plan mode (read-only)\"}", true);
            }
        }

        if (gate.mode() == PermissionMode.YOLO && "AskUserQuestion".equals(tool.name())) {
            events.toolRejected(call.id(), call.name(), "完全自动模式下不向用户提问");
            return Message.toolResult(call.id(), call.name(),
                    "{\"error\":\"auto_mode\",\"message\":\"auto permission mode is active: do not ask the user questions; decide from context and record the assumption in your final reply\"}",
                    true);
        }

        Decision decision = gate.decide(tool, args);
        if (decision == Decision.DENY) {
            String reason = gate.refusalReason(tool, args);
            String why = reason == null ? "blocked by the permission policy" : reason;
            events.toolRejected(call.id(), call.name(), why);
            JsonObject body = new JsonObject();
            if (gate.isHardBlocked(tool, args)) {
                body.addProperty("error", "hard_block");
                body.addProperty("hardBlock", true);
                body.addProperty("message", why);
                body.addProperty("guidance",
                        "Hard block: cannot be unlocked by any permission mode or approval. "
                                + "Do not retry the same command or try to bypass the restriction. "
                                + "Only search non-sensitive source directories when investigating code.");
            } else if (why.contains("requires the") || why.contains("developer scope")) {
                body.addProperty("error", "missing_scope");
                body.addProperty("hardBlock", false);
                body.addProperty("message", why);
                body.addProperty("guidance",
                        "Missing developer scope: repeating the call will fail until the user elevates "
                                + "this session for the required scope. Ask the user to authorize, or continue with ungated work.");
            } else if (why.startsWith("denied by permission rule")) {
                body.addProperty("error", "permission_rule_denied");
                body.addProperty("hardBlock", false);
                body.addProperty("message", why);
                body.addProperty("guidance",
                        "Denied by a user-configured permission rule. Use an alternative tool or command that is not denied.");
            } else {
                body.addProperty("error", "sandbox_unavailable");
                body.addProperty("hardBlock", true);
                body.addProperty("message", why);
                body.addProperty("guidance",
                        "Fail-closed: mutating tools stay disabled until uid isolation (util-linux setpriv) "
                                + "is available. Read-only tools still work.");
            }
            return Message.toolResult(call.id(), call.name(), body.toString(), true);
        }

        String scopeKey = ShellPolicy.scopeKey(tool.name(), args);
        // "Approve for this session" is not offered for interpreters and other
        // high-risk programs (python3 -c, bash, ssh …): one approval would hand
        // the session arbitrary code execution. An older surface may still send
        // SESSION; it is downgraded to a single-call answer below.
        boolean sessionApprovable = !("SshSession".equals(tool.name()) && "disconnect".equals(stringArgOf(args, "action")))
                && ShellPolicy.sessionApprovalAllowed(tool.name(), args)
                && (!RuntimePolicy.TOOL_NAME.equals(tool.name())
                        || RuntimePolicy.sessionApprovalAllowed(args));
        // The allowed-key set can be shared with parallel sub-agents (and a
        // caller-provided plain HashSet in tests), so guard the read and the
        // add. Decide once and reuse: another worker may add the key while
        // this call waits for its answer.
        boolean preApproved = decision == Decision.ASK && sessionApprovable && sessionKeyAllowed(scopeKey);
        if (preApproved) {
            events.approvalBypassed(call, "session_allowed");
        }
        if (decision == Decision.ASK && !preApproved) {
            Approval approval = new Approval(
                    "ap-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10),
                    redactToolCall(call), previewOf(tool, redactToolCall(call)), riskOf(tool, args), scopeOf(tool, args), sessionApprovable);
            java.util.concurrent.CompletableFuture<ApprovalBroker.Answer> future =
                    approvals.await(approval.approvalId(), approval);
            ownApprovalIds.add(approval.approvalId());
            events.approvalRequested(approval);
            ApprovalBroker.Answer answer;
            try {
                answer = future.get();
            } catch (InterruptedException e) {
                approvals.cancelIds(java.util.List.of(approval.approvalId()));
                Thread.currentThread().interrupt();
                throw e;
            } catch (java.util.concurrent.ExecutionException e) {
                answer = ApprovalBroker.Answer.reject("approval failed");
            } finally {
                ownApprovalIds.remove(approval.approvalId());
            }
            if (answer == null || answer.choice() == Approval.Choice.REJECT
                    || answer.choice() == Approval.Choice.REJECT_WITH_REASON) {
                String reason = answer != null && answer.reason() != null && !answer.reason().isBlank()
                        ? answer.reason()
                        : "the user rejected this call";
                events.toolRejected(call.id(), call.name(), reason);
                return Message.toolResult(call.id(), call.name(),
                        "{\"error\":\"denied_by_user\",\"message\":\"" + jsonEscape(reason) + "\"}",
                        true);
            }
            if (answer.choice() == Approval.Choice.SESSION && sessionApprovable) {
                synchronized (sessionAllowed) {
                    sessionAllowed.add(scopeKey);
                }
            } else if (answer.choice() == Approval.Choice.ALWAYS) {
                String rulePattern = PermissionRules.ruleForAlwaysAllow(tool, args);
                PermissionRules pr = gate.permissionRules();
                boolean persisted = false;
                if (rulePattern != null && pr != null) {
                    try {
                        pr.add("allow", rulePattern, "approved always from session " + (call.id() == null ? "" : call.id()));
                        persisted = true;
                    } catch (Exception ignored) {
                        // Disk write or safety refusal: fall back to session-scoped allowance below.
                    }
                }
                // Always grant for this session regardless of persistence outcome.
                if (sessionApprovable || persisted) {
                    synchronized (sessionAllowed) {
                        sessionAllowed.add(scopeKey);
                    }
                }
            }
        }

        ToolContext callContext = new CallScopedContext(context);
        try {
            callContext.setActiveCallId(call.id());
            String output = tool.execute(args, callContext);
            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("cancelled");
            }
            // A successful Read pins the fingerprint it actually saw: the
            // range guard compares against this, not against whatever the
            // host happens to have recorded (or not recorded). Read-range
            // tracking itself is updated after execution in observeReadResult.
            if ("Read".equals(call.name())) {
                guards.observeReadResult(args, callContext, output);
                guards.pinReadStamp(args, callContext);
            } else {
                guards.observe(call.name(), args, true);
            }
            events.toolExecuted(call.id(), call.name(), abbreviate(output), false);
            return Message.toolResult(call.id(), call.name(), output, false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (Exception e) {
            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                Thread.currentThread().interrupt();
                throw new InterruptedException("cancelled");
            }
            guards.observe(call.name(), args, false);
            String body = failureBody(e);
            events.toolExecuted(call.id(), call.name(), body, true);
            return Message.toolResult(call.id(), call.name(), body, true);
        } finally {
            callContext.setActiveCallId(null);
        }
    }

    /// The duplicate-detection key of a call. Most tools key on the exact
    /// arguments; three get a semantic key so a model cannot dodge the check
    /// by changing cosmetic details:
    ///
    /// - Read: path + offset + limit only (an extra `purpose` string is noise);
    ///   overlapping re-reads are caught separately by [LoopGuards].
    /// - Bash: the command with echo/print banner segments stripped, so the
    ///   same query wrapped in a differently-worded `echo "…"` still collides.
    ///   If stripping removes the whole command (a pure `echo`/`printf`
    ///   probe), key on the command text itself — never on rawArgs, whose
    ///   `purpose` field the model changes every call, which would let a
    ///   looping echo spam evade the duplicate budget forever.
    /// - Bash script mode (`script` instead of `command`): the script text
    ///   only, so a varying `purpose` cannot dodge the budget there either.
    private static String semanticCallKey(String name, JsonObject args, String rawArgs) {
        if ("Read".equals(name)) {
            String path = stringArgOf(args, "path");
            if (path != null && !path.isBlank()) {
                return "Read|" + path.trim() + "|" + intArgOf(args, "offset", 1)
                        + "|" + intArgOf(args, "limit", 400);
            }
        }
        if ("Bash".equals(name)) {
            String command = stringArgOf(args, "command");
            if (command != null && !command.isBlank()) {
                String core = stripEchoSegments(command);
                return "Bash|" + (core.isBlank() ? collapseWhitespace(command) : core);
            }
            String script = stringArgOf(args, "script");
            if (script != null && !script.isBlank()) {
                return "Bash-script|" + collapseWhitespace(script);
            }
        }
        return name + "|" + rawArgs.trim();
    }

    /// Collapses runs of whitespace to one space and trims the ends, so a
    /// re-formatted copy of the same command/script still compares equal.
    private static String collapseWhitespace(String text) {
        return text.replaceAll("\\s+", " ").trim();
    }

    private static @Nullable String stringArgOf(JsonObject args, String key) {
        if (!args.has(key) || !args.get(key).isJsonPrimitive()
                || !args.get(key).getAsJsonPrimitive().isString()) {
            return null;
        }
        return args.get(key).getAsString();
    }

    private static int intArgOf(JsonObject args, String key, int fallback) {
        try {
            if (!args.has(key) || !args.get(key).isJsonPrimitive()
                    || !args.get(key).getAsJsonPrimitive().isNumber()) {
                return fallback;
            }
            return args.get(key).getAsInt();
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    /// Drops `echo …` / `printf …` segments (up to the next `;`, `&&`, `||` or
    /// newline) and collapses whitespace, so commands that differ only in
    /// their printed banner compare equal. Leading separators left behind by
    /// the stripped segments are removed too, so `echo x; grep y` and a bare
    /// `grep y` produce the same key. Quoted separators inside the echo text
    /// may cut the segment early — the remainder still contains the banner
    /// text, which at worst makes the key more specific, never less.
    static String stripEchoSegments(String command) {
        String stripped = command.replaceAll(
                "(?m)(^|[;&|]\\s*|&&\\s*|\\|\\|\\s*)(echo|printf)\\b[^;\\n]*", "$1");
        return stripped.replaceAll("\\s+", " ")
                .replaceAll("(?m)^[;&|]+\\s*|\\s*[;&|]+$", "")
                .trim();
    }

    /// Per-turn loop guards: semantic read-range tracking and the read-only
    /// streak. One instance per runTurn, shared by the serial path and the
    /// parallel pool workers, so every mutable member is synchronized or
    /// atomic.
    private final class LoopGuards {
        private final Map<String, ReadTrack> reads = new HashMap<>();
        private int idleStreak;
        private int reminderCountSnapshot;
        volatile boolean reminderPending;
        private int silentStreak;
        private int silentReminderCountSnapshot;
        volatile boolean silentReminderPending;

        private record ReadTrack(@Nullable FileStamp stamp, List<int[]> ranges) {
        }

        /// Counts model steps that produced tool calls without any thinking
        /// text or answer text. The idle-streak guard only measures whether
        /// progress was made, not whether the model narrated anything; this
        /// one catches a model that works silently for step after step.
        synchronized void observeStepNarration(boolean narrated) {
            if (narrated) {
                silentStreak = 0;
                return;
            }
            silentStreak++;
            if (silentStreak % SILENT_STEP_LIMIT == 0) {
                silentReminderPending = true;
                silentReminderCountSnapshot = silentStreak;
            }
        }

        /// Pre-execution guard for exact re-reads of the same requested window.
        /// Only records a tentative request; the post-execution Read hook replaces
        /// tentative bookkeeping with the ACTUAL returned interval. Disjoint
        /// paging is therefore never blocked by an oversized `limit`.
        synchronized @Nullable String readRangeDuplicate(JsonObject args) {
            String raw = stringArgOf(args, "path");
            if (raw == null || raw.isBlank()) return null;
            Path file;
            try {
                file = context.resolve(raw);
            } catch (Exception e) {
                return null;
            }
            FileStamp current;
            try {
                current = FileGuard.stamp(file);
            } catch (Exception e) {
                return null;
            }
            String key = file.toString();
            ReadTrack track = reads.get(key);
            if (track == null || !current.equals(track.stamp())) {
                return null; // fresh file or changed file: observeReadResult records actual lines
            }
            int offset = Math.max(1, intArgOf(args, "offset", 1));
            int limit = Math.max(1, Math.min(2000, intArgOf(args, "limit", 400)));
            // Semantic overlap guard is computed from ACTUAL recorded intervals,
            // using an estimated bounded window for this new request.
            int estTo = estimatedEnd(file, offset, limit);
            int heavilyOverlapped = 0;
            for (int[] old : track.ranges()) {
                if (overlapRatio(old, new int[]{offset, estTo}) >= 0.8) {
                    heavilyOverlapped++;
                }
            }
            if (heavilyOverlapped >= MAX_READ_RANGE_REPEATS) {
                return "该文件的重叠区间本轮已重复读取多次（offset=" + offset + " limit=" + limit
                        + "）。已读内容就在上文；如在做只读审查请直接汇总结论，如要修改请先定位未读区域。";
            }
            return null;
        }

        /// Counts a completed Read after execution, recording ONLY the lines
        /// actually returned (EOF and character budget accounted for).
        synchronized void observeReadResult(JsonObject args, ToolContext callContext, String output) {
            String raw = stringArgOf(args, "path");
            if (raw == null || raw.isBlank()) return;
            Path file;
            try {
                file = context.resolve(raw);
            } catch (Exception e) {
                return;
            }
            String key = file.toString();
            FileStamp stamp = currentStampQuietly(key);
            int[] range = callContext.lastReadRange(file);
            ReadTrack track = reads.get(key);
            boolean changed = track == null || !track.stamp().equals(stamp);
            boolean substantiallyNew = range != null && (changed || isMostlyDisjoint(track.ranges(), range));
            List<int[]> ranges = !changed ? new ArrayList<>(track.ranges()) : new ArrayList<>();
            if (range != null) {
                ranges.add(range);
            }
            reads.put(key, new ReadTrack(stamp, ranges));
            if (substantiallyNew) {
                idleStreak = 0;
            } else {
                idleStreak++;
                if (idleStreak % READ_ONLY_STREAK_LIMIT == 0) {
                    reminderPending = true;
                    reminderCountSnapshot = idleStreak;
                }
            }
        }

        /// Pins the fingerprint captured by the last Read without overwriting
        /// the recorded actual ranges.
        synchronized void pinReadStamp(JsonObject args, ToolContext callContext) {
            String raw = stringArgOf(args, "path");
            if (raw == null || raw.isBlank()) return;
            try {
                Path file = context.resolve(raw);
                FileStamp stamp = callContext.fileState(file);
                ReadTrack track = reads.get(file.toString());
                if (track != null && stamp != null) {
                    reads.put(file.toString(), new ReadTrack(stamp, track.ranges()));
                }
            } catch (Exception ignored) {
                // Best effort.
            }
        }

        private static boolean isMostlyDisjoint(List<int[]> existing, int[] candidate) {
            for (int[] old : existing) {
                if (overlapRatio(old, candidate) >= 0.5) return false;
            }
            return true;
        }

        private static double overlapRatio(int[] a, int[] b) {
            int overlap = Math.max(0, Math.min(a[1], b[1]) - Math.max(a[0], b[0]) + 1);
            int len = Math.max(1, b[1] - b[0] + 1);
            return (double) overlap / len;
        }

        private int estimatedEnd(Path file, int offset, int limit) {
            // Cheap upper estimate from file size; exact ranges come from ReadFileTool.
            try {
                long size = Files.size(file);
                int estLines = (int) Math.min(Integer.MAX_VALUE, Math.max(1, size / 40));
                return Math.min(estLines, offset + limit - 1);
            } catch (Exception e) {
                return offset + limit - 1;
            }
        }

        private @Nullable FileStamp currentStampQuietly(String path) {
            try {
                return FileGuard.stamp(Path.of(path));
            } catch (Exception e) {
                return null;
            }
        }

        void observe(String name, JsonObject args, boolean success) {
            Tool tool = tools.find(name);
            boolean mutating = tool != null && PermissionGate.isMutatingCall(tool, args);
            if (mutating && success) {
                idleStreak = 0;
                return;
            }
            idleStreak++;
            if (idleStreak % READ_ONLY_STREAK_LIMIT == 0) {
                reminderPending = true;
                reminderCountSnapshot = idleStreak;
            }
        }
    }

    private static ToolCall redactToolCall(ToolCall call) {
        if (!"SshSession".equals(call.name())) return call;
        try {
            JsonObject o = call.argumentsJson() == null ? new JsonObject() : JsonParser.parseString(call.argumentsJson()).getAsJsonObject();
            return new ToolCall(call.id(), call.name(), SshSessionBridge.sanitizeArgs(o).toString());
        } catch (RuntimeException e) {
            return new ToolCall(call.id(), call.name(), "{}");
        }
    }

    private boolean sessionKeyAllowed(String scopeKey) {
        synchronized (sessionAllowed) {
            return sessionAllowed.contains(scopeKey);
        }
    }

    private static String failureMessage(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            message = e.getClass().getSimpleName();
        }
        return message.length() > 300 ? message.substring(0, 300) + "…" : message;
    }

    /// How long to wait before retry number `attempt` (1-based).
    ///
    /// A 429/503 that carried `Retry-After` decides: waiting less than the
    /// endpoint asked is exactly what turns one rate limit into five. Otherwise
    /// the delay doubles from [STREAM_RETRY_BASE_MILLIS], capped at
    /// [STREAM_RETRY_MAX_MILLIS].
    ///
    /// @param attempt the retry about to happen, 1-based
    /// @param failure the failure that triggered it, or null for a bare
    ///                stream-reported error
    /// @return the pause in milliseconds
    static long retryDelayMillis(int attempt, @Nullable Exception failure) {
        if (failure instanceof org.hdsl.rescue.model.ModelHttpException http && http.hasRetryAfter()
                && http.retryAfterMillis() > 0) {
            return Math.min(http.retryAfterMillis(),
                    org.hdsl.rescue.model.ModelHttpException.MAX_RETRY_AFTER_MILLIS);
        }
        int steps = Math.max(0, attempt - 1);
        long delay = STREAM_RETRY_BASE_MILLIS << Math.min(steps, 10);
        return Math.min(delay, STREAM_RETRY_MAX_MILLIS);
    }

    /// Request errors (400/401/403/404/413/422…) and context-overflow errors
    /// will not succeed on a plain retry; timeouts (408), conflicts (409),
    /// rate limits (429), 5xx and bare transport errors are retried.
    static boolean retryableFailure(@Nullable String reason) {
        if (reason == null || reason.isBlank()) {
            return true;
        }
        String lower = reason.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("context_length_exceeded") || lower.contains("context length")
                || lower.contains("maximum context") || lower.contains("context window")
                || lower.contains("too many tokens") || lower.contains("prompt is too long")
                || lower.contains("input is too long") || lower.contains("exceeds the context")
                || lower.contains("reduce the length")) {
            return false;
        }
        java.util.regex.Matcher matcher = HTTP_STATUS.matcher(lower);
        if (matcher.find()) {
            int code = Integer.parseInt(matcher.group(1));
            if (code >= 400 && code < 500 && code != 408 && code != 409 && code != 429) {
                return false;
            }
        }
        return true;
    }

    /// Whether a Write/Edit target in plan mode is the one file plan mode may
    /// touch: the workspace's own `.rescue/plan.md`.
    ///
    /// Checked on the resolved path, never as a substring: the old rule
    /// (`path.contains(".rescue/plan")`) let `.rescue/plan/../../src/Main.java`
    /// pass the string test while the writer normalised it to `src/Main.java`,
    /// so a "read-only" plan (and the explore/plan sub-agents that inherit plan
    /// mode) could edit any workspace file.
    private boolean isPlanFile(@Nullable String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return false;
        }
        try {
            Path raw = Path.of(rawPath.trim());
            Path absolute = (raw.isAbsolute() ? raw : context.workspace().resolve(raw)).normalize();
            Path plan = context.workspace().resolve(".rescue").resolve("plan.md").normalize();
            if (!absolute.equals(plan)) {
                return false;
            }
            // A symlink named .rescue/plan.md (or a symlinked .rescue) pointing at
            // another file would still be a write outside the plan file.
            if (Files.exists(absolute)) {
                return Files.exists(plan) && absolute.toRealPath().equals(plan.toRealPath());
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /// Builds the `tool_failed` body. ToolException messages are authored for
    /// the model and stay byte-for-byte unchanged. Unexpected exceptions get
    /// their class name prepended (e.g. `MalformedInputException: ...`) so a bare
    /// JDK message like "Input length = 3" cannot mislead the model into thinking
    /// its command failed rather than a harness decoding step.
    private static String failureBody(Throwable e) {
        String message;
        if (e instanceof ToolException) {
            message = e.getMessage() == null ? e.toString() : e.getMessage();
        } else {
            String raw = e.getMessage();
            String prefix = e.getClass().getSimpleName();
            if (prefix.isEmpty()) prefix = e.getClass().getName();
            message = (raw == null || raw.isBlank() || raw.equals(prefix))
                    ? e.toString() : prefix + ": " + raw;
        }
        return "{\"error\":\"tool_failed\",\"message\":\"" + jsonEscape(message) + "\"}";
    }

    private static String jsonEscape(String value) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        return out.toString();
    }

    private String previewOf(Tool tool, ToolCall call) {
        if ("SshSession".equals(tool.name())) {
            try {
                JsonObject o = JsonParser.parseString(call.argumentsJson() == null ? "{}" : call.argumentsJson()).getAsJsonObject();
                String a = o.has("action") && o.get("action").isJsonPrimitive() ? o.get("action").getAsString() : "";
                if ("disconnect".equals(a)) {
                    String sid = o.has("sessionId") && o.get("sessionId").isJsonPrimitive() ? o.get("sessionId").getAsString() : "?";
                    Tool bridgeTool = tools.find("SshSession");
                    String target = bridgeTool instanceof org.hdsl.rescue.tool.SshSessionTool st ? st.describeSession(sid) : sid;
                    return "断开 SSH 连接 " + target + "（将关闭连接并中断远端正在运行的命令，Agent 不会自动重连）";
                }
                if ("connect".equals(a)) {
                    String h = o.has("host") && o.get("host").isJsonPrimitive() ? o.get("host").getAsString() : "?";
                    String u = o.has("username") && o.get("username").isJsonPrimitive() ? o.get("username").getAsString() : "";
                    return "连接 SSH 服务器 " + (u.isEmpty() ? "" : u + "@") + h + "（凭据仅本次内存使用，不保存口令）";
                }
            } catch (RuntimeException ignored) {}
        }
        String args = call.argumentsJson() == null ? "{}" : call.argumentsJson();
        if (RuntimePolicy.TOOL_NAME.equals(call.name())) {
            try {
                JsonObject parsed = JsonParser.parseString(args).getAsJsonObject();
                String friendly = tool.approvalPreview(parsed);
                if (friendly != null && !friendly.isBlank()) {
                    return friendly;
                }
            } catch (RuntimeException ignored) {
                // Fall back to the default preview below.
            }
        }
        if ("pkg".equals(call.name()) || "root_file".equals(call.name())) {
            try {
                JsonObject parsed = JsonParser.parseString(args).getAsJsonObject();
                String friendly = RootPolicy.preview(call.name(), parsed);
                if (friendly != null) {
                    return friendly;
                }
            } catch (RuntimeException ignored) {
                // Fall back to the raw one-liner below.
            }
        }
        String oneLine = args.replace('\n', ' ').replaceAll("\\s+", " ").trim();
        if (oneLine.length() > 500) {
            oneLine = oneLine.substring(0, 500) + "…";
        }
        return call.name() + " " + oneLine;
    }

    /// Only advertise host-backed tools to the model. A bare TUI without a
    /// compactor or context archive must never show CompactContext/RecallContext
    /// in tool schemas and then fail with "not available in this host" on call.
    static java.util.List<Tool> visibleToolsForHost(java.util.List<Tool> all, @Nullable SessionRuntime runtime) {
        boolean hasCompactor = runtime != null && runtime.contextCompactor() != null;
        boolean hasArchive = runtime != null && runtime.contextArchive() != null;
        java.util.List<Tool> filtered = new ArrayList<>();
        for (Tool t : all) {
            if (!hasCompactor && "CompactContext".equals(t.name())) continue;
            if (!hasArchive && "RecallContext".equals(t.name())) continue;
            filtered.add(t);
        }
        ToolActivation activation = runtime == null ? null : runtime.toolActivation();
        return activation != null ? activation.visibleTools(filtered) : filtered;
    }

    private static String riskOf(Tool tool, JsonObject args) {
        if ("SshSession".equals(tool.name()) && "disconnect".equals(stringArgOf(args, "action"))) {
            return "danger";
        }
        if (!tool.mutates()) {
            return "read";
        }
        return switch (tool.name()) {
            case "Write", "Edit" -> "edit";
            case "panel_instance_action", "panel_mc_action", "panel_transcode_action", "build_panel",
                 "pkg", "root_file", "panel_runtime_manage" -> "danger";
            case "Bash", "TaskStop" -> "exec";
            default -> "exec";
        };
    }

    private static @Nullable String scopeOf(Tool tool, JsonObject args) {
        return switch (tool.name()) {
            case "panel_instance_action", "build_panel" -> "instances:manage";
            case "panel_mc_action" -> "mc:admin";
            case "panel_transcode_action", "transcode_manage" -> {
                if ("transcode_manage".equals(tool.name()) && args != null) {
                    String a = args.has("action") && args.get("action").isJsonPrimitive()
                            ? args.get("action").getAsString().trim().toLowerCase(java.util.Locale.ROOT) : "";
                    if (java.util.Set.of("ffmpeg_install", "ffmpeg_select", "ffmpeg_rollback", "ffmpeg_cancel_install").contains(a)) {
                        yield RootPolicy.ROOT_SCOPE;
                    }
                }
                yield "transcode";
            }
            case "pkg", "root_file" -> RootPolicy.ROOT_SCOPE;
            default -> RuntimePolicy.TOOL_NAME.equals(tool.name())
                    ? RuntimePolicy.requiredScope(args) : null;
        };
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() > MAX_DISPLAY_RESULT
                ? text.substring(0, MAX_DISPLAY_RESULT) + "\n…(truncated)"
                : text;
    }
}
