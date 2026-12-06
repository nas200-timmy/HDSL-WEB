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

import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Grok Build's place in the brand table: a TUI brand installed from npm, with
/// only the 1.x line offered and no web process.
class BrandGrokTest {

    @Test
    void grokIsAnNpmTuiBrand() {
        assertEquals(Brand.Source.NPM, Brand.GROK.source());
        assertEquals("@xai-official/grok", Brand.GROK.npmPackage());
        assertEquals(Brand.Kind.TUI, Brand.GROK.kind());
        assertEquals(Brand.Category.TUI, Brand.GROK.category());
        assertTrue(Brand.GROK.isTui());
        assertTrue(Brand.GROK.hasTerminal());
        assertFalse(Brand.GROK.hasWeb());
        assertEquals("node_modules/.bin/grok", Brand.GROK.installMarker());
    }

    @Test
    void grokOffersOnlyTheStableMajorItsAdapterStarts() {
        assertTrue(Brand.GROK.isReleaseVersion("1.0.104"));
        assertFalse(Brand.GROK.isReleaseVersion("0.1.202"));
        assertFalse(Brand.GROK.isReleaseVersion("0.1.220-alpha.4"));
        assertFalse(Brand.GROK.isReleaseVersion("2.0.0"));
    }

    @Test
    void grokNeedsANodeAndAPlatformPackage() {
        assertEquals(">=20", Brand.GROK.knownNodeRequirement("1.0.104"));
        assertTrue(Brand.GROK.installableOn(OperatingSystem.LINUX));
        assertFalse(Brand.GROK.installableOn(OperatingSystem.FREEBSD));
        assertNotNull(Brand.GROK.notInstallableReason(OperatingSystem.FREEBSD));
    }
}
