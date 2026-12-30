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
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.RuntimeMXBean;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/// In-process JVM diagnostics for the panel process (works even on JRE-only
/// images or when Bash runs as a different uid so jstack/jcmd cannot attach).
@NotNullByDefault
public final class JvmDiagTool implements Tool {

    @Override public String name() { return "jvm_diag"; }

    @Override public String description() {
        return "Inspect the panel JVM itself in pure Java (no jcmd/jstack needed; works despite root-vs-agent uid "
                + "isolation). Actions: threads (deadlock detection + thread-state summary; pass threadId or name "
                + "substring to include full stacks of matching threads, or all=true for all stacks capped at 40 threads), "
                + "memory (heap/non-heap pools, direct BufferPools, GC counts/times, uptime), fds (Linux /proc/self/fd "
                + "count by type + sample file paths), props (sanitized system properties and JVM flags; secrets masked). "
                + "Use LoadTools to load first. Loaded-classes/heapdump are intentionally omitted (noisy / unsafe).";
    }

    @Override public JsonObject parametersSchema() {
        JsonObject p = new JsonObject();
        p.addProperty("type", "object");
        JsonObject props = new JsonObject();
        props.add("action", ToolSupport.prop("string", "threads | memory | fds | props (default threads)"));
        props.add("filter", ToolSupport.prop("string",
                "threads: optional case-insensitive substring of thread name to show full stacks (up to 20 threads)"));
        props.add("threadId", ToolSupport.prop("number", "threads: exact thread id to show its full stack"));
        props.add("all", ToolSupport.prop("boolean", "threads: include stacks of up to 40 threads sorted with non-RUNNABLE first"));
        p.add("properties", props);
        return p;
    }

    @Override public boolean mutates() { return false; }

    @Override public String execute(JsonObject args, ToolContext ctx) throws ToolException {
        String action = ToolSupport.str(args, "action");
        if (action == null || action.isBlank()) action = "threads";
        action = action.trim().toLowerCase(Locale.ROOT);
        return switch (action) {
            case "threads" -> threadsJson(args);
            case "memory" -> memoryJson();
            case "fds" -> fdsJson();
            case "props" -> propsJson();
            default -> throw new ToolException("Unknown jvm_diag action: " + action
                    + ". Available: threads, memory, fds, props");
        };
    }

    private static String threadsJson(JsonObject args) {
        ThreadMXBean tmb = ManagementFactory.getThreadMXBean();
        JsonObject out = new JsonObject();
        out.addProperty("threadCount", tmb.getThreadCount());
        out.addProperty("peakThreadCount", tmb.getPeakThreadCount());
        out.addProperty("daemonThreadCount", tmb.getDaemonThreadCount());
        long[] ids = tmb.getAllThreadIds();
        Map<String, Integer> byState = new HashMap<>();
        long[] deadlocked = tmb.findDeadlockedThreads();
        out.addProperty("deadlocked", deadlocked != null && deadlocked.length > 0);
        if (deadlocked != null && deadlocked.length > 0) {
            JsonArray arr = new JsonArray();
            for (long id : deadlocked) arr.add(id);
            out.add("deadlockedThreadIds", arr);
        }
        ThreadInfo[] infos = tmb.getThreadInfo(ids, 0);
        for (ThreadInfo ti : infos) {
            if (ti == null) continue;
            String st = ti.getThreadState().name();
            byState.merge(st, 1, Integer::sum);
        }
        JsonObject states = new JsonObject();
        byState.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .forEach(e -> states.addProperty(e.getKey(), e.getValue()));
        out.add("stateCounts", states);

        Long exactId = args.has("threadId") && args.get("threadId").isJsonPrimitive()
                ? args.get("threadId").getAsLong() : null;
        String filter = ToolSupport.str(args, "filter");
        boolean all = ToolSupport.boolOr(args, "all", false) || deadlocked != null && deadlocked.length > 0;

        List<ThreadInfo> toPrint = new ArrayList<>();
        if (exactId != null) {
            for (ThreadInfo ti : tmb.getThreadInfo(new long[]{exactId}, 64)) {
                if (ti != null) toPrint.add(ti);
            }
        } else {
            for (ThreadInfo ti : infos) {
                if (ti == null) continue;
                String nm = ti.getThreadName() == null ? "" : ti.getThreadName();
                boolean match = (filter != null && !filter.isBlank() && nm.toLowerCase(Locale.ROOT)
                        .contains(filter.toLowerCase(Locale.ROOT)))
                        || (deadlocked != null && containsLong(deadlocked, ti.getThreadId()));
                if (match || (all && !"RUNNABLE".equals(ti.getThreadState().name()))) {
                    toPrint.add(ti);
                }
            }
            if (all && toPrint.size() < 40) {
                for (ThreadInfo ti : infos) {
                    if (ti != null && !toPrint.contains(ti)) toPrint.add(ti);
                }
            }
            toPrint.sort(Comparator.comparingInt((ThreadInfo t) ->
                    "BLOCKED".equals(t.getThreadState().name()) ? 0 : 1));
        }
        // filter/all caps aligned with tool description: filter up to 20, all/exactId up to 40/5.
        boolean filterMode = exactId == null && filter != null && !filter.isBlank();
        int cap = exactId != null ? 5 : (filterMode ? 20 : 40);
        List<Long> selectedIds = new ArrayList<>();
        for (int i = 0; i < Math.min(cap, toPrint.size()); i++) {
            selectedIds.add(toPrint.get(i).getThreadId());
        }
        // infos above were fetched with maxDepth=0 for the summary, so re-fetch the selected
        // threads with a stack depth to get non-empty stack traces for filter/all too.
        Map<Long, ThreadInfo> withStacks = new HashMap<>();
        if (!selectedIds.isEmpty()) {
            long[] idArr = selectedIds.stream().mapToLong(Long::longValue).toArray();
            for (ThreadInfo ti : tmb.getThreadInfo(idArr, 64)) {
                if (ti != null) withStacks.put(ti.getThreadId(), ti);
            }
        }
        JsonArray selected = new JsonArray();
        int printed = 0;
        for (long id : selectedIds) {
            ThreadInfo ti = withStacks.get(id);
            if (ti == null) continue;
            printed++;
            JsonObject o = new JsonObject();
            o.addProperty("id", ti.getThreadId());
            o.addProperty("name", ti.getThreadName());
            o.addProperty("state", String.valueOf(ti.getThreadState()));
            o.addProperty("cpuTimeMs", safeThreadCpu(tmb, ti.getThreadId()) / 1_000_000L);
            if (ti.getLockOwnerId() >= 0) {
                o.addProperty("lockOwner", ti.getLockOwnerId() + ":" + ti.getLockOwnerName());
                o.addProperty("waitingOn", String.valueOf(ti.getLockInfo()));
            }
            JsonArray frames = new JsonArray();
            StackTraceElement[] stack = ti.getStackTrace();
            int maxFrames = exactId != null || filterMode || containsLong(deadlocked, id) ? stack.length : 12;
            for (int i = 0; i < Math.min(stack.length, maxFrames); i++) frames.add(stack[i].toString());
            o.add("stack", frames);
            selected.add(o);
        }
        out.add("stacksShown", selected);
        if (toPrint.size() > printed) {
            out.addProperty("note", "Only first " + printed + " of " + toPrint.size()
                    + " matched stacks shown; narrow with filter or threadId.");
        }
        return out.toString();
    }

    private static long safeThreadCpu(ThreadMXBean tmb, long id) {
        try { return tmb.isThreadCpuTimeSupported() ? tmb.getThreadCpuTime(id) : -1; }
        catch (RuntimeException e) { return -1; }
    }

    private static boolean containsLong(long[] arr, long v) {
        if (arr == null) return false;
        for (long x : arr) if (x == v) return true;
        return false;
    }

    private static String memoryJson() {
        JsonObject out = new JsonObject();
        RuntimeMXBean rmx = ManagementFactory.getRuntimeMXBean();
        out.addProperty("uptimeMs", rmx.getUptime());
        out.addProperty("vmName", rmx.getVmName() + " " + rmx.getVmVersion());
        out.addProperty("processors", Runtime.getRuntime().availableProcessors());
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        MemoryUsage nonHeap = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage();
        out.add("heap", memUsageJson(heap));
        out.add("nonHeap", memUsageJson(nonHeap));
        JsonArray pools = new JsonArray();
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            JsonObject p = new JsonObject();
            p.addProperty("name", pool.getName());
            p.addProperty("type", String.valueOf(pool.getType()));
            p.add("usage", memUsageJson(pool.getUsage()));
            pools.add(p);
        }
        out.add("memoryPools", pools);
        JsonArray poolsDirect = new JsonArray();
        for (BufferPoolMXBean bp : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            JsonObject o = new JsonObject();
            o.addProperty("name", bp.getName());
            o.addProperty("count", bp.getCount());
            o.addProperty("usedBytes", bp.getMemoryUsed());
            o.addProperty("capacityBytes", bp.getTotalCapacity());
            poolsDirect.add(o);
        }
        out.add("bufferPools", poolsDirect);
        JsonArray gcs = new JsonArray();
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            JsonObject o = new JsonObject();
            o.addProperty("name", gc.getName());
            o.addProperty("collectionCount", gc.getCollectionCount());
            o.addProperty("collectionTimeMs", gc.getCollectionTime());
            gcs.add(o);
        }
        out.add("gc", gcs);
        return out.toString();
    }

    private static JsonObject memUsageJson(MemoryUsage u) {
        JsonObject o = new JsonObject();
        o.addProperty("usedBytes", u.getUsed());
        o.addProperty("committedBytes", u.getCommitted());
        o.addProperty("maxBytes", u.getMax());
        return o;
    }

    private static String fdsJson() {
        JsonObject out = new JsonObject();
        Path fdDir = Path.of("/proc/self/fd");
        if (!Files.isDirectory(fdDir)) {
            out.addProperty("supported", false);
            out.addProperty("note", "Not a Linux /proc filesystem; open file descriptor listing unavailable.");
            return out.toString();
        }
        long files = 0, sockets = 0, pipes = 0, other = 0, unreadable = 0;
        JsonArray samples = new JsonArray();
        List<String> allPaths = new ArrayList<>();
        try (var stream = Files.list(fdDir)) {
            for (Path p : stream.toList()) {
                try {
                    String target = Files.readSymbolicLink(p).toString();
                    if (target.startsWith("socket:")) sockets++;
                    else if (target.startsWith("pipe:")) pipes++;
                    else if (target.startsWith("/")) { files++; allPaths.add(target); }
                    else other++;
                } catch (Exception e) {
                    unreadable++;
                }
            }
        } catch (IOException e) {
            throw new ToolExceptionUnchecked("Could not list /proc/self/fd: " + e.getMessage(), e);
        }
        out.addProperty("supported", true);
        out.addProperty("totalOpen", files + sockets + pipes + other + unreadable);
        out.addProperty("files", files);
        out.addProperty("sockets", sockets);
        out.addProperty("pipes", pipes);
        out.addProperty("other", other);
        // Highlight logs/jars/deleted files most relevant to troubleshooting.
        for (String s : allPaths) {
            if (samples.size() >= 25) break;
            samples.add(s);
        }
        out.add("fileSamples", samples);
        long deleted = allPaths.stream().filter(s -> s.endsWith(" (deleted)")).count();
        out.addProperty("deletedOpenFiles", deleted);
        return out.toString();
    }

    private static final class ToolExceptionUnchecked extends RuntimeException {
        ToolExceptionUnchecked(String m, Throwable c) { super(m, c); }
    }

    private static final String[] SENSITIVE_HINTS = {"key", "token", "password", "passwd", "secret", "auth", "credential"};

    private static String propsJson() {
        JsonObject out = new JsonObject();
        RuntimeMXBean rmx = ManagementFactory.getRuntimeMXBean();
        JsonArray flags = new JsonArray();
        for (String arg : rmx.getInputArguments()) {
            flags.add(sanitize(arg));
        }
        out.add("jvmArgs", flags);
        JsonObject sys = new JsonObject();
        java.util.Properties sysProps = System.getProperties();
        sysProps.stringPropertyNames().stream()
                .sorted().forEach(k -> sys.addProperty(k, sanitize(sysProp(k))));
        out.add("systemProperties", sys);
        return out.toString();
    }

    private static String sysProp(String key) {
        try { return System.getProperty(key); } catch (SecurityException e) { return "(denied)"; }
    }

    private static String sanitize(String value) {
        String lower = value.toLowerCase(Locale.ROOT);
        for (String h : SENSITIVE_HINTS) {
            if (lower.contains(h + "=") || lower.contains(h + ":")) {
                return value.replaceAll("(?i)(" + h + "\\s*[=:]\\s*)\\S+", "$1***");
            }
        }
        return value.length() > 300 ? value.substring(0, 300) + "…" : value;
    }
}
