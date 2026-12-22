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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/// An instance's version lock, kept beside `instance.json` rather than inside it.
///
/// The instance already *pins* a version; the lock says the pin may not be moved. It is
/// a promise this panel makes about its own actions — the install route and the instance
/// edit route refuse while it is on — and not a sandbox: somebody editing `instance.json`
/// by hand still moves the version, and pretending otherwise would be the kind of fake
/// defence [org.jackhuang.hmcl.util.platform.Privileges] exists to avoid.
///
/// A separate file, because `instance.json` is rebuilt from a record in a dozen places and
/// a lock is not part of what an instance *is*.
@NotNullByDefault
public final class DshInstanceLock {

    /// The file, next to `instance.json`.
    public static final String FILE_NAME = "lock.json";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /// What the file says.
    ///
    /// @param locked   whether the version is locked
    /// @param lockedAt when it was locked, in millis, or `0` when it was never locked
    public record State(boolean locked, long lockedAt) {
    }

    private DshInstanceLock() {
    }

    /// The file's path for an instance.
    ///
    /// @param instanceDirectory the instance's directory
    /// @return the lock file
    public static Path fileOf(Path instanceDirectory) {
        return instanceDirectory.resolve(FILE_NAME);
    }

    /// Reads the lock, answering "unlocked" for anything unreadable.
    ///
    /// A lock file that cannot be parsed is treated as unlocked on purpose: refusing to
    /// install because a sidecar is corrupt would be a worse failure than the one it
    /// prevents, and the file is written by this class alone.
    ///
    /// @param instanceDirectory the instance's directory
    /// @return the state
    public static State read(Path instanceDirectory) {
        Path file = fileOf(instanceDirectory);
        if (!Files.isRegularFile(file)) {
            return new State(false, 0);
        }
        try {
            State state = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), State.class);
            return state == null ? new State(false, 0) : state;
        } catch (IOException | RuntimeException e) {
            return new State(false, 0);
        }
    }

    /// Writes the lock.
    ///
    /// @param instanceDirectory the instance's directory
    /// @param locked            whether the version should be locked
    /// @throws DshException when the file cannot be written
    public static void write(Path instanceDirectory, boolean locked) throws DshException {
        State current = read(instanceDirectory);
        State next = new State(locked, locked ? (current.locked() ? current.lockedAt() : System.currentTimeMillis()) : 0);
        try {
            Files.createDirectories(instanceDirectory);
            Files.writeString(fileOf(instanceDirectory), GSON.toJson(next), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new DshException("Could not write " + fileOf(instanceDirectory), e);
        }
    }
}
