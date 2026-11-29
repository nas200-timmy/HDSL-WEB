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
package org.jackhuang.hmcl.dsh;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AccountModelsTest {

    @BeforeEach
    void bind(@TempDir Path dir) {
        AccountModels.bind(dir.resolve("accounts-models.json"));
    }

    @Test
    void remembersAndForgetsOneAccount() {
        AccountModels.remember("deepseek|work", List.of("a", "b", "a"));
        assertEquals(List.of("a", "b"), AccountModels.list("deepseek|work"));
        AccountModels.forget("deepseek|work");
        assertTrue(AccountModels.list("deepseek|work").isEmpty());
    }

    @Test
    void anEmptyUnknownKeyIsAnEmptyList() {
        assertTrue(AccountModels.list("nothing").isEmpty());
    }
}
