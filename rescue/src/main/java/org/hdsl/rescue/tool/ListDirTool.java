/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.tool;

import com.google.gson.JsonObject;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

/// Lists a directory's entries with their kind and size.
@NotNullByDefault
public final class ListDirTool implements Tool {

    @Override
    public String name() {
        return "list_dir";
    }

    @Override
    public String description() {
        return "List the entries of a directory inside the workspace, marking "
                + "each as dir/file/link with its size. Defaults to the workspace root.";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("path", ToolSupport.prop("string", "Directory path (default: workspace root)"));
        return ToolSupport.objectSchema(props);
    }

    @Override
    public boolean mutates() {
        return false;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String raw = ToolSupport.str(args, "path");
        Path dir = raw == null || raw.isBlank() ? ctx.workspace() : ctx.resolve(raw);
        if (!Files.isDirectory(dir)) {
            throw new ToolException("not a directory: " + (raw == null ? "." : raw));
        }
        List<Path> entries;
        try (var stream = Files.list(dir)) {
            entries = stream
                    .filter(p -> org.hdsl.rescue.core.PermissionGate.secretMarker(p.toString()) == null)
                    .sorted(Comparator.comparing((Path p) -> !Files.isDirectory(p))
                            .thenComparing(p -> p.getFileName().toString()))
                    .limit(500)
                    .toList();
        }
        StringBuilder out = new StringBuilder();
        out.append(dir).append(":\n");
        for (Path p : entries) {
            String name = p.getFileName().toString();
            if (Files.isSymbolicLink(p)) {
                out.append("link  ").append(name).append(" -> ")
                        .append(Files.readSymbolicLink(p)).append('\n');
            } else if (Files.isDirectory(p)) {
                out.append("dir   ").append(name).append('/').append('\n');
            } else {
                out.append("file  ").append(name)
                        .append(" (").append(Files.size(p)).append(" bytes)").append('\n');
            }
        }
        return ToolSupport.bound(out.toString(), 12000);
    }
}
