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

/// The permission gate's answer for one tool call.
public enum Decision {
    /// Run it now, without asking.
    ALLOW,
    /// Refuse it outright, with a reason handed back to the model.
    DENY,
    /// Stop and ask the user (an approval request is raised).
    ASK
}
