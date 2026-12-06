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
package org.jackhuang.hmcl.web.config;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

/// 网页终端怎么处理鼠标（`web_shell.mouse_mode`）。
///
/// - [AUTO] —— 默认。程序开了鼠标上报就把鼠标给它（TUI 的点击/滚动可用），
///   用户可以用终端窗口上的「切到选择」临时把鼠标抢回来框选；
/// - [KEYBOARD] —— 纯键盘：**不把鼠标事件发给程序**，终端里的拖动一律是本地框选。
///   给那些"程序一接管鼠标就再也复制不到东西"的场景一个兜底：不用每次开终端
///   再切一次，也不会被 TUI 的审批菜单咬到。
///
/// 这个值只决定浏览器那端怎么解释鼠标，不改变程序发出来的控制序列：程序照样会
/// 打开鼠标上报，只是永远收不到回报——它的鼠标功能因此失效，这正是 KEYBOARD 的目的。
@NotNullByDefault
public enum TerminalMouseMode {
    AUTO("auto"),
    KEYBOARD("keyboard");

    private final String wireName;

    TerminalMouseMode(String wireName) {
        this.wireName = wireName;
    }

    /// The value as it appears in `server.yaml` and in the API.
    public String wireName() {
        return wireName;
    }

    /// Parses a configuration value, answering `null` when it is not one of
    /// [#wireName] (the caller turns that into a configuration error).
    public static @Nullable TerminalMouseMode parse(@Nullable String value) {
        if (value == null) {
            return null;
        }
        for (TerminalMouseMode mode : values()) {
            if (mode.wireName.equalsIgnoreCase(value.trim())) {
                return mode;
            }
        }
        return null;
    }
}
