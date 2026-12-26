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
package org.jackhuang.hmcl.web.chat;

import org.jetbrains.annotations.NotNullByDefault;

/// 聊天 API 的可读失败：HTTP 层把 `status` 和 `code` 原样交给前端。
@NotNullByDefault
public final class ChatException extends Exception {

    private final int status;
    private final String code;
    private final long remainingSeconds;

    public ChatException(int status, String code, String message) {
        this(status, code, message, 0L);
    }

    public ChatException(int status, String code, String message, long remainingSeconds) {
        super(message);
        this.status = status;
        this.code = code;
        this.remainingSeconds = remainingSeconds;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public long remainingSeconds() {
        return remainingSeconds;
    }
}