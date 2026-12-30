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

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VirtualThreadSupportTest {

    private static boolean globallyForcedOff() {
        return Boolean.getBoolean("hdsl.rescue.forcePlatformThreads");
    }

    @Test
    void executorUsesVirtualThreadsOnJdk21AndFallsBackToPlatformWhenForced() throws Exception {
        boolean expectVirtual = Runtime.version().feature() >= 21 && !globallyForcedOff();
        ExecutorService vtExec = VirtualThreadSupport.newPerTaskExecutor("rescue-vt-test");
        ExecutorService fbExec = null;
        try {
            AtomicReference<Boolean> onVirtual = new AtomicReference<>();
            vtExec.submit(() -> onVirtual.set(VirtualThreadSupport.isVirtual(Thread.currentThread())))
                    .get(5, TimeUnit.SECONDS);
            assertEquals(expectVirtual, onVirtual.get(),
                    "JDK 21+ must run on a real virtual thread unless globally forced off; JDK 17 falls back");

            // Force the Java 17 path even on a JDK 21 runtime.
            VirtualThreadSupport.setForcePlatformForTests(true);
            assertFalse(VirtualThreadSupport.supported());
            fbExec = VirtualThreadSupport.newPerTaskExecutor("rescue-fb-test");
            AtomicReference<Thread> captured = new AtomicReference<>();
            fbExec.submit(() -> captured.set(Thread.currentThread())).get(5, TimeUnit.SECONDS);
            assertFalse(VirtualThreadSupport.isVirtual(captured.get()), "forced fallback must use platform threads");
            assertTrue(captured.get().isDaemon(), "fallback threads must be daemon");
            assertTrue(captured.get().getName().startsWith("rescue-fb-test-"), captured.get().getName());
        } finally {
            VirtualThreadSupport.setForcePlatformForTests(false);
            vtExec.shutdownNow();
            if (fbExec != null) fbExec.shutdownNow();
        }
    }

    @Test
    void startUsesVirtualThreadsWhenSupportedAndDaemonPlatformOtherwise() throws Exception {
        try {
            CountDownLatch ran = new CountDownLatch(1);
            Thread t = VirtualThreadSupport.start("rescue-vt-start", ran::countDown);
            assertTrue(ran.await(5, TimeUnit.SECONDS));
            assertTrue(t.isDaemon(), "started threads must be daemon");
            if (Runtime.version().feature() >= 21 && !globallyForcedOff()) {
                assertTrue(VirtualThreadSupport.isVirtual(t));
            }

            VirtualThreadSupport.setForcePlatformForTests(true);
            CountDownLatch ranFb = new CountDownLatch(1);
            Thread fb = VirtualThreadSupport.start("rescue-plat-fb", ranFb::countDown);
            assertTrue(ranFb.await(5, TimeUnit.SECONDS));
            assertFalse(VirtualThreadSupport.isVirtual(fb));
            assertTrue(fb.isDaemon());
            assertEquals("rescue-plat-fb", fb.getName());
        } finally {
            VirtualThreadSupport.setForcePlatformForTests(false);
        }
    }

    @Test
    void startPlatformNeverCreatesVirtualThreads() throws Exception {
        CountDownLatch ran = new CountDownLatch(1);
        Thread t = VirtualThreadSupport.startPlatform("native-pump", ran::countDown);
        assertTrue(ran.await(5, TimeUnit.SECONDS));
        assertFalse(VirtualThreadSupport.isVirtual(t), "native blocking pumps must stay on platform threads");
        assertTrue(t.isDaemon());
        assertEquals("native-pump", t.getName());
    }

    @Test
    void fiftyConcurrentBlockingTasksCompleteWithoutLoss() throws Exception {
        for (boolean forcePlatform : new boolean[] {false, true}) {
            VirtualThreadSupport.setForcePlatformForTests(forcePlatform);
            ExecutorService exec = VirtualThreadSupport.newPerTaskExecutor("rescue-stress");
            try {
                int n = 50;
                CountDownLatch allStarted = new CountDownLatch(n);
                CountDownLatch release = new CountDownLatch(1);
                List<Future<Boolean>> futures = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    futures.add(exec.submit(() -> {
                        allStarted.countDown();
                        release.await(10, TimeUnit.SECONDS);
                        return true;
                    }));
                }
                // Virtual threads park 50 at once trivially; on 17's cached pool 50 platform
                // threads also all start concurrently (cached pool is unbounded).
                assertTrue(allStarted.await(10, TimeUnit.SECONDS), "all 50 tasks started (forcePlatform=" + forcePlatform + ")");
                release.countDown();
                for (Future<Boolean> f : futures) {
                    assertTrue(f.get(5, TimeUnit.SECONDS));
                }
            } finally {
                exec.shutdownNow();
                VirtualThreadSupport.setForcePlatformForTests(false);
            }
        }
    }

    @Test
    void supportsSmokeProbeRunsCleanly() {
        boolean expected = Runtime.version().feature() >= 21
                && !Boolean.getBoolean("hdsl.rescue.forcePlatformThreads");
        assertEquals(expected, VirtualThreadSupport.supported());
    }
}
