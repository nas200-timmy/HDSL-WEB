/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.jackhuang.hmcl.web.brand;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The last-resort switches: defaults, survivor semantics, validation and the
/// brand-wide Node selector.
class BrandPolicyTest {

    @Test
    void piFrontendDefaultsToDesktopAndPersistsLegacy(@TempDir Path dataDir) throws Exception {
        BrandPolicy policy = new BrandPolicy(dataDir);
        assertEquals("agegr", policy.get(Brand.PI_WEB).piFrontend());

        policy.set(Brand.PI_WEB, new BrandPolicy.Entry(false, null, false, false, null, "legacy"));
        assertEquals("legacy", policy.get(Brand.PI_WEB).piFrontend());
        assertEquals("legacy", new BrandPolicy(dataDir).get(Brand.PI_WEB).piFrontend());

        // Other brands never carry the Pi frontend switch, and invalid values heal to desktop.
        policy.set(Brand.KIMI, new BrandPolicy.Entry(false, null, false, false, null, "legacy"));
        assertEquals("agegr", policy.get(Brand.KIMI).piFrontend());
        assertEquals("agegr", new BrandPolicy.Entry(false, null, false, false, null, "bogus").piFrontend());
        assertEquals("agegr", new BrandPolicy.Entry(false, null, false, false, null, "desktop").piFrontend());
    }

    @Test
    void defaultsAreOffAndEveryInstanceIsEnabled(@TempDir Path dataDir) {
        BrandPolicy policy = new BrandPolicy(dataDir);
        BrandPolicy.Entry entry = policy.get(Brand.OCTOP);
        assertFalse(entry.singleInstance());
        assertNull(entry.survivor());
        assertFalse(entry.lockedRoute());
        assertFalse(entry.sourceBuild());
        assertNull(entry.nodeRuntime());
        assertFalse(policy.disabled(Brand.OCTOP, "any-token"));
        assertNull(policy.lockedSurvivor(Brand.OCTOP));
        assertNull(policy.lockedSurvivor(Brand.OPENCODE));
    }

    @Test
    void singleInstanceDisablesEverythingButTheSurvivor(@TempDir Path dataDir) throws Exception {
        BrandPolicy policy = new BrandPolicy(dataDir);
        // No survivor is a valid *stored* state (the page may not know the
        // instances yet); the API still asks for one when it can list them.
        policy.set(Brand.OCTOP, new BrandPolicy.Entry(true, null, false, false, null));
        assertFalse(policy.disabled(Brand.OCTOP, "any"), "nothing is disabled before a survivor is chosen");

        policy.set(Brand.OCTOP, new BrandPolicy.Entry(true, "keep-me", false, false, null));
        assertFalse(policy.disabled(Brand.OCTOP, "keep-me"));
        assertTrue(policy.disabled(Brand.OCTOP, "other"));
        // Other brands are independent.
        assertFalse(policy.disabled(Brand.KIMI, "other"));
    }

    /// survivor 被删掉之后，旧 id 不再匹配任何实例；不能因此把整个品牌锁死。
    @Test
    void aMissingSurvivorIsAdoptedInsteadOfDisablingEverything(@TempDir Path dataDir) throws Exception {
        BrandPolicy policy = new BrandPolicy(dataDir);
        policy.set(Brand.OCTOP, new BrandPolicy.Entry(true, "gone", false, false, null));
        assertTrue(policy.disabled(Brand.OCTOP, "a"), "修复前一切都被禁用");

        BrandPolicy.Entry healed = policy.reconcile(Brand.OCTOP, java.util.List.of("a", "b"));
        assertEquals("a", healed.survivor());
        assertEquals("a", policy.get(Brand.OCTOP).survivor(), "修复要落盘，动作闸门才放行");
        assertFalse(policy.disabled(Brand.OCTOP, "a"));
        assertTrue(policy.disabled(Brand.OCTOP, "b"), "单实例语义保留：其余仍禁用");

        // 已经在列表里的 survivor 不动。
        assertEquals("a", policy.reconcile(Brand.OCTOP, java.util.List.of("b", "a")).survivor());
        // 没有任何实例时也不凭空造一个。
        assertEquals("a", policy.reconcile(Brand.OCTOP, java.util.List.of()).survivor());
    }

    @Test
    void lockedRouteRequiresSingleInstanceAndASurvivor(@TempDir Path dataDir) {
        BrandPolicy policy = new BrandPolicy(dataDir);
        assertThrows(IllegalArgumentException.class,
                () -> policy.set(Brand.OCTOP,
                        new BrandPolicy.Entry(false, null, true, false, null)));
        assertThrows(IllegalArgumentException.class,
                () -> policy.set(Brand.OCTOP,
                        new BrandPolicy.Entry(true, null, true, false, null)));
    }

    @Test
    void lockedRouteSurvivesAReadBack(@TempDir Path dataDir) throws Exception {
        BrandPolicy policy = new BrandPolicy(dataDir);
        policy.set(Brand.OCTOP, new BrandPolicy.Entry(true, "keep-me", true, false, null));
        assertEquals("keep-me", policy.lockedSurvivor(Brand.OCTOP));
        assertEquals("keep-me", new BrandPolicy(dataDir).lockedSurvivor(Brand.OCTOP));
    }

    @Test
    void writerKeepsOtherBrands(@TempDir Path dataDir) throws Exception {
        BrandPolicy policy = new BrandPolicy(dataDir);
        policy.set(Brand.OPENCODE, new BrandPolicy.Entry(true, "oc-one", true, false, null));
        policy.set(Brand.OCTOP, new BrandPolicy.Entry(true, "octop-one", false, false, null));
        assertEquals("oc-one", policy.get(Brand.OPENCODE).survivor());
        assertEquals("octop-one", policy.get(Brand.OCTOP).survivor());
    }

    /// The last-resort switches exist only for the two brands whose own agent
    /// can wedge them; a policy file written before that narrowing is read back
    /// with the switches dropped, so no instance stays disabled without a
    /// control to undo it.
    @Test
    void theLastResortSwitchesBelongToOctopAndOpencode(@TempDir Path dataDir) throws Exception {
        BrandPolicy policy = new BrandPolicy(dataDir);
        assertThrows(IllegalArgumentException.class,
                () -> policy.set(Brand.KIMI, new BrandPolicy.Entry(true, "kimi-one", false, false, null)));
        assertThrows(IllegalArgumentException.class,
                () -> policy.set(Brand.HERMES, new BrandPolicy.Entry(false, null, true, false, null)));

        Files.createDirectories(dataDir.resolve("brands"));
        Files.writeString(dataDir.resolve("brands").resolve("policy.json"), """
                {"kimi":{"singleInstance":true,"survivor":"kimi-one","lockedRoute":true}}
                """);
        BrandPolicy.Entry kimi = new BrandPolicy(dataDir).get(Brand.KIMI);
        assertFalse(kimi.singleInstance());
        assertNull(kimi.survivor());
        assertFalse(kimi.lockedRoute());
        assertFalse(new BrandPolicy(dataDir).disabled(Brand.KIMI, "other"));
        assertNull(new BrandPolicy(dataDir).lockedSurvivor(Brand.KIMI));
    }

    @Test
    void studioDefaultsToSingleInstanceAndTheSwitchCanBeTurnedOff(@TempDir Path dataDir) throws Exception {
        BrandPolicy policy = new BrandPolicy(dataDir);
        BrandPolicy.Entry studio = policy.get(Brand.STUDIO);
        assertTrue(studio.singleInstance(), "Studio ships as one workspace by default");
        assertNull(studio.survivor());
        assertFalse(policy.disabled(Brand.STUDIO, "first"), "no survivor yet: the first instance stays usable");

        // One instance is adopted automatically, so the state is explicit.
        BrandPolicy.Entry adopted = policy.reconcile(Brand.STUDIO, java.util.List.of("first"));
        assertEquals("first", adopted.survivor());
        assertFalse(policy.disabled(Brand.STUDIO, "first"));
        assertTrue(policy.disabled(Brand.STUDIO, "second"));

        // Turning it off is a real multi-instance mode: both stay enabled.
        policy.set(Brand.STUDIO, studio.withSingleInstance(false));
        assertFalse(new BrandPolicy(dataDir).get(Brand.STUDIO).singleInstance());
        assertFalse(new BrandPolicy(dataDir).disabled(Brand.STUDIO, "second"));
        assertNull(new BrandPolicy(dataDir).get(Brand.STUDIO).survivor());

        // The fixed route is not a Studio capability.
        assertThrows(IllegalArgumentException.class,
                () -> policy.set(Brand.STUDIO, new BrandPolicy.Entry(true, "first", true, false, null)));
    }

    @Test
    void aPreReleaseStudioPolicyIsReadAsTheFormalDefault(@TempDir Path dataDir) throws Exception {
        Files.createDirectories(dataDir.resolve("brands"));
        // What the pre-release page wrote when its Studio card was saved: the
        // removed test switch plus singleInstance=false (a switch that did not
        // exist for Studio yet), not a multi-workspace choice.
        Files.writeString(dataDir.resolve("brands").resolve("policy.json"), """
                {"studio":{"singleInstance":false,"survivor":null,"lockedRoute":false,
                "sourceBuild":false,"testMode":true}}
                """);
        BrandPolicy policy = new BrandPolicy(dataDir);
        assertTrue(policy.get(Brand.STUDIO).singleInstance());
        policy.set(Brand.STUDIO, policy.get(Brand.STUDIO));
        String rewritten = Files.readString(dataDir.resolve("brands").resolve("policy.json"));
        assertFalse(rewritten.contains("testMode"), rewritten);
        assertTrue(rewritten.contains("\"singleInstance\":true"), rewritten);
    }

    @Test
    void aLegacyMultiInstanceStudioAsksBeforeDisablingAnything(@TempDir Path dataDir) throws Exception {
        BrandPolicy policy = new BrandPolicy(dataDir);
        BrandPolicy.Entry entry = policy.reconcile(Brand.STUDIO,
                java.util.List.of("one", "two"));
        assertNull(entry.survivor(), "do not pick a survivor for the user");
        assertFalse(policy.disabled(Brand.STUDIO, "one"));
        assertFalse(policy.disabled(Brand.STUDIO, "two"));
        assertTrue(policy.needsSurvivorChoice(Brand.STUDIO, java.util.List.of("one", "two")));

        // Once the page saves a choice, the others are disabled but not deleted.
        policy.set(Brand.STUDIO, entry.withSurvivor("two"));
        assertTrue(policy.disabled(Brand.STUDIO, "one"));
        assertFalse(policy.disabled(Brand.STUDIO, "two"));
    }

    @Test
    void nodeRuntimeSurvivesAReadBackAndIsValidated(@TempDir Path dataDir) throws Exception {
        BrandPolicy policy = new BrandPolicy(dataDir);
        policy.set(Brand.KIMI, BrandPolicy.Entry.DEFAULTS.withNodeRuntime("22"));
        assertEquals("22", new BrandPolicy(dataDir).get(Brand.KIMI).nodeRuntime());

        assertThrows(IllegalArgumentException.class,
                () -> policy.set(Brand.KIMI, BrandPolicy.Entry.DEFAULTS.withNodeRuntime("not a selector")));
    }
}
