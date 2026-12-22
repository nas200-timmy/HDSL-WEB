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

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BrandMuslInstallTest {

    private static final Set<Brand> MUSL_UNSUPPORTED = Set.of(
            Brand.HERMES, Brand.COMFY, Brand.OCTOP, Brand.GROK);

    @Test
    void muslRefusesOnlyBrandsWithoutAMuslPath() {
        for (Brand brand : Brand.values()) {
            String reason = brand.notInstallableReason(OperatingSystem.LINUX, true);
            if (MUSL_UNSUPPORTED.contains(brand)) {
                assertNotNull(reason, brand + " must be refused on musl");
                assertTrue(reason.contains("musl"), reason);
            } else {
                assertNull(reason, brand + " has a musl install path and must stay offered");
            }
        }
    }

    @Test
    void glibcLinuxKeepsEveryBrandOffered() {
        for (Brand brand : Brand.values()) {
            assertNull(brand.notInstallableReason(OperatingSystem.LINUX, false), brand.id());
        }
    }

    @Test
    void muslFlagDoesNotLeakIntoOtherOperatingSystems() {
        for (Brand brand : Brand.values()) {
            if (brand == Brand.OPENCODE || brand == Brand.GROK) {
                continue; // no FreeBSD binary upstream
            }
            String reason = brand.notInstallableReason(OperatingSystem.FREEBSD, true);
            if (reason != null) {
                org.junit.jupiter.api.Assertions.assertFalse(reason.contains("musl") || reason.contains("Alpine"),
                        brand + " on FreeBSD must not get a musl-specific refusal, got: " + reason);
            }
        }
    }
}
