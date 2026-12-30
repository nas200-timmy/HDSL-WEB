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

import org.jetbrains.annotations.Nullable;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/// Runtime capability layer for virtual threads, compatible with Java 17.
///
/// `rescue/` compiles with `--release 17` so the same jar boots on a Java 17 JVM.
/// On Java 21+ the virtual-thread entry points are resolved reflectively and
/// verified with a live smoke task; on Java 17 (or any runtime where virtual
/// thread creation fails) every method transparently falls back to daemon
/// platform threads.
///
/// Where to use — and where NOT to use:
/// - Use `newPerTaskExecutor` for tasks that block on Java IO (HTTP/SSE streams,
///   file reads, sockets, approvals) where one thread per concurrent task is
///   wanted without a platform-thread ceiling.
/// - Do NOT use for uninterruptible native waits such as `Process.waitFor()`
///   or PTY `poll/read` via native libraries, or long-lived
///   `ScheduledExecutorService` workers: native downcalls pin a virtual thread's
///   carrier, and carriers are shared with the whole panel JVM.
public final class VirtualThreadSupport {
    private static final @Nullable Method NEW_VIRTUAL_EXECUTOR;
    private static final @Nullable Method START_VIRTUAL_THREAD;
    private static final @Nullable Method IS_VIRTUAL_METHOD;

    /// Test seam and emergency kill switch: when true, behave as if running on Java 17.
    private static volatile boolean forcePlatformForTests = false;

    static {
        Method newExec = null;
        Method startVt = null;
        Method isVirt = null;
        try {
            // Cheap guard first: skip method lookup on Java 17+ only when class files lack them,
            // but still verify at runtime since backported JVMs exist.
            if (Runtime.version().feature() >= 21) {
                newExec = Executors.class.getMethod("newVirtualThreadPerTaskExecutor");
                startVt = Thread.class.getMethod("startVirtualThread", Runnable.class);
                isVirt = Thread.class.getMethod("isVirtual");
            }
        } catch (NoSuchMethodException | RuntimeException e) {
            newExec = null;
            startVt = null;
            isVirt = null;
        }
        NEW_VIRTUAL_EXECUTOR = newExec;
        START_VIRTUAL_THREAD = startVt;
        IS_VIRTUAL_METHOD = isVirt;
    }

    private VirtualThreadSupport() {
    }

    private static volatile boolean probeDone = false;
    private static volatile boolean probeOk = false;

    /// Whether virtual threads are usable on the current runtime (and not forced off).
    ///
    /// Probed lazily on first call — never inside a class `<clinit>`, because a
    /// virtual thread invoking a synthetic method of a class currently being
    /// initialized blocks on that class's init lock, deadlocking a `Future.get()`
    /// inside `<clinit>`.
    public static boolean supported() {
        if (forcePlatformForTests || Boolean.getBoolean("hdsl.rescue.forcePlatformThreads")
                || NEW_VIRTUAL_EXECUTOR == null || START_VIRTUAL_THREAD == null) {
            return false;
        }
        if (!probeDone) {
            synchronized (VirtualThreadSupport.class) {
                if (!probeDone) {
                    probeOk = runCapabilityProbe(NEW_VIRTUAL_EXECUTOR, IS_VIRTUAL_METHOD);
                    probeDone = true;
                }
            }
        }
        return probeOk;
    }

    private static boolean runCapabilityProbe(Method newExecMethod, Method isVirtualMethod) {
        if (isVirtualMethod == null) return false;
        try {
            Object execObj = newExecMethod.invoke(null);
            if (!(execObj instanceof ExecutorService exec)) return false;
            try {
                Boolean ok = exec.submit(() -> Boolean.TRUE.equals(isVirtualMethod.invoke(Thread.currentThread())))
                        .get(5, TimeUnit.SECONDS);
                return Boolean.TRUE.equals(ok);
            } finally {
                exec.shutdownNow();
            }
        } catch (Throwable t) {
            return false;
        }
    }

    /// An unbounded executor giving each task its own thread: virtual threads on
    /// Java 21+, a daemon cached thread pool on Java 17 (or when forced/failed).
    ///
    /// `namePrefix` is used for platform fallback threads (virtual thread names
    /// are set best-effort and carry no scheduling meaning).
    public static ExecutorService newPerTaskExecutor(String namePrefix) {
        if (supported()) {
            try {
                Object obj = NEW_VIRTUAL_EXECUTOR.invoke(null);
                if (obj instanceof ExecutorService exec) return exec;
            } catch (IllegalAccessException | InvocationTargetException | RuntimeException e) {
                // Fall through to platform pool.
            }
        }
        String prefix = (namePrefix == null || namePrefix.isEmpty()) ? "rescue-task" : namePrefix;
        java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger();
        return Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, prefix + "-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    /// Starts `task` on its own thread and returns the started handle: virtual on
    /// Java 21+ (named `name`), daemon platform thread on Java 17 / fallback.
    public static Thread start(String name, Runnable task) {
        if (supported()) {
            try {
                Thread t = (Thread) START_VIRTUAL_THREAD.invoke(null, task);
                if (name != null && !name.isEmpty()) {
                    try { t.setName(name); } catch (RuntimeException ignored) { }
                }
                return t;
            } catch (IllegalAccessException | InvocationTargetException | RuntimeException e) {
                // Fall through to platform thread.
            }
        }
        return startPlatform(name, task);
    }

    /// Starts `task` on a daemon **platform** thread regardless of Java version.
    /// Use for native blocking calls (`Process.waitFor`, native PTY reads) that
    /// cannot unmount a virtual thread from its carrier.
    public static Thread startPlatform(@Nullable String name, Runnable task) {
        Thread t = name == null || name.isEmpty() ? new Thread(task) : new Thread(task, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    /// Whether the given thread is a virtual thread (false on Java 17).
    public static boolean isVirtual(Thread thread) {
        if (IS_VIRTUAL_METHOD == null || thread == null) return false;
        try {
            return Boolean.TRUE.equals(IS_VIRTUAL_METHOD.invoke(thread));
        } catch (IllegalAccessException | InvocationTargetException | RuntimeException e) {
            return false;
        }
    }

    /// Forces platform-thread fallback for the JVM lifetime of this test process.
    /// Package-private so production callers never toggle it accidentally.
    static void setForcePlatformForTests(boolean value) {
        forcePlatformForTests = value;
    }
}
