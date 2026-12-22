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
 */
package org.jackhuang.hmcl.web.rescue;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.Part;
import org.jackhuang.hmcl.web.chat.ChatAttachments;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/// Attachment storage for the rescue agent's user messages: the same file
/// types, size limits, MIME sniffing, image handling and text extraction as
/// the panel chat (delegated to [ChatAttachments]), stored under
/// `<data>/rescue/attachments` with a JSON index — rescue sessions live in
/// JSONL files and never touch the chat SQLite store.
///
/// Files are content-addressed (`<sha256>.<ext>`), the extracted text lives
/// beside them as `<sha256>.txt`, and the index maps a UUID (the id the API
/// and the session messages use) to its metadata. The same file bytes shared
/// by two uploads occupy one file; ids stay distinct per upload.
@NotNullByDefault
final class RescueAttachments {

    /// One stored attachment. `extractStatus` is `done`, `failed` or `skipped`
    /// (images, audio and video have no text).
    record Stored(String id, String name, String mime, String kind, long size,
                  String sha256, String extension, String extractStatus,
                  @Nullable String extractError, long createdAt) {

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("name", name);
            o.addProperty("mime", mime);
            o.addProperty("kind", kind);
            o.addProperty("size", size);
            o.addProperty("sha256", sha256);
            // The stored file is `<sha256>.<extension>`; the extension has to
            // round-trip through the index or a reloaded store points at a
            // file that does not exist (`<sha256>` with no suffix).
            o.addProperty("extension", extension);
            o.addProperty("extractStatus", extractStatus);
            if (extractError != null && !extractError.isBlank()) {
                o.addProperty("extractError", extractError);
            }
            o.addProperty("createdAt", createdAt);
            return o;
        }

        static Stored fromJson(JsonObject o) {
            String name = string(o, "name", "attachment");
            String extension = string(o, "extension", "");
            if (extension.isBlank()) {
                // An index written before the extension was serialized: derive
                // it from the original name so existing uploads stay readable.
                extension = ChatAttachments.fileExtension(name);
            }
            return new Stored(
                    string(o, "id", ""),
                    name,
                    string(o, "mime", "application/octet-stream"),
                    string(o, "kind", "text"),
                    o.has("size") && o.get("size").isJsonPrimitive() ? o.get("size").getAsLong() : 0L,
                    string(o, "sha256", ""),
                    extension,
                    string(o, "extractStatus", "skipped"),
                    o.has("extractError") && o.get("extractError").isJsonPrimitive()
                            ? o.get("extractError").getAsString() : null,
                    o.has("createdAt") && o.get("createdAt").isJsonPrimitive()
                            ? o.get("createdAt").getAsLong() : 0L);
        }

        private static String string(JsonObject o, String key, String fallback) {
            if (!o.has(key) || !o.get(key).isJsonPrimitive()) {
                return fallback;
            }
            String value = o.get(key).getAsString();
            return value == null ? fallback : value;
        }
    }

    /// One page of an attachment's text (same response shape as the chat page).
    record TextPage(String text, int offset, int nextOffset, boolean hasMore,
                    String charset, boolean extracted) {
    }

    private final Path root;
    private final Path indexFile;
    private final Map<String, Stored> index = new LinkedHashMap<>();

    RescueAttachments(Path dataDir) {
        this.root = dataDir.resolve("rescue").resolve("attachments");
        this.indexFile = root.resolve("index.json");
        loadIndex();
    }

    Path root() {
        return root;
    }

    // ------------------------------------------------------------------ store

    /// Stores one uploaded part: validates type and size like panel chat,
    /// writes the file under its sha256, extracts text for documents and text
    /// files, and records the entry in the index.
    synchronized Stored ingest(Part part) throws IOException {
        return ingest(part.getSubmittedFileName(), part.getInputStream());
    }

    /// The Part-free form of [ingest] (used by tests and any non-HTTP caller).
    synchronized Stored ingest(@Nullable String submittedName, InputStream content) throws IOException {
        String original = submittedName;
        String name = original == null || original.isBlank()
                ? "attachment" : ChatAttachments.safeFileName(original);
        String extension = ChatAttachments.fileExtension(name);
        if (ChatAttachments.isMacroExtension(extension)) {
            throw new ChatAttachments.Refused("refused_macro: macro documents are not accepted");
        }
        long max = ChatAttachments.maxBytesFor(extension);
        Files.createDirectories(root);
        Path temp = Files.createTempFile(root, "upload-", ".tmp");
        Path stored;
        String sha;
        String mime;
        String kind;
        long size;
        try {
            ChatAttachments.copyWithLimit(content, temp, max);
            byte[] head = readHead(temp, 1024);
            String sniffed = ChatAttachments.sniffMimeType(head);
            kind = ChatAttachments.detectKind(extension, sniffed);
            if (kind == null) {
                throw new ChatAttachments.Refused("refused_type: " + name
                        + " is not a supported attachment");
            }
            if (ChatAttachments.isDangerousContent(head)) {
                throw new ChatAttachments.Refused(
                        "refused_type: executable, SVG and HTML attachments are not accepted");
            }
            if (("image".equals(kind) || "document".equals(kind)) && extension.isEmpty()) {
                throw new ChatAttachments.Refused(
                        "refused_type: the file has no extension, cannot verify it");
            }
            if ("image".equals(kind)) {
                ChatAttachments.checkAndSanitizeImage(temp, extension);
            }
            sha = sha256(temp);
            stored = root.resolve(sha + (extension.isEmpty() ? "" : "." + extension));
            if (!Files.exists(stored)) {
                Files.move(temp, stored, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.deleteIfExists(temp);
            }
            setPrivate(stored);
            size = Files.size(stored);
            byte[] finalHead = readHead(stored, 1024);
            mime = ChatAttachments.sniffMimeType(finalHead);
            if (mime == null) {
                mime = ChatAttachments.mimeFor(extension);
            }
            String finalKind = ChatAttachments.detectKind(extension, mime);
            if (finalKind == null) {
                throw new ChatAttachments.Refused(
                        "refused_type: the stored file is not a supported attachment");
            }
            kind = finalKind;
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(temp);
            throw e;
        }

        String extractStatus = "skipped";
        String extractError = null;
        if ("document".equals(kind) || "text".equals(kind)) {
            try {
                String text = ChatAttachments.extractPlain(stored, extension, kind);
                if (text != null) {
                    Path textFile = root.resolve(sha + ".txt");
                    Files.writeString(textFile, text, StandardCharsets.UTF_8);
                    setPrivate(textFile);
                    extractStatus = "done";
                }
            } catch (Exception e) {
                extractStatus = "failed";
                extractError = e.getMessage() == null || e.getMessage().isBlank()
                        ? e.getClass().getSimpleName() : e.getMessage();
            }
        }
        Stored entry = new Stored(UUID.randomUUID().toString(), name, mime, kind, size,
                sha, extension, extractStatus, extractError, System.currentTimeMillis());
        index.put(entry.id(), entry);
        saveIndex();
        return entry;
    }

    synchronized @Nullable Stored get(String id) {
        return index.get(id);
    }

    synchronized List<Stored> all() {
        return new ArrayList<>(index.values());
    }

    /// The file holding the original bytes of one attachment.
    Path fileOf(Stored stored) {
        return root.resolve(stored.sha256()
                + (stored.extension().isEmpty() ? "" : "." + stored.extension()));
    }

    /// The file holding the extracted text of a document or text attachment,
    /// or null when there is none.
    @Nullable Path textFileOf(Stored stored) {
        if (!"done".equals(stored.extractStatus())) {
            return null;
        }
        Path text = root.resolve(stored.sha256() + ".txt");
        return Files.isRegularFile(text) ? text : null;
    }

    /// The extracted text of a document or text attachment, or null.
    @Nullable String readText(Stored stored) {
        Path text = textFileOf(stored);
        if (text == null) {
            return null;
        }
        try {
            return Files.readString(text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /// A character-range page of a text or document attachment's text (the
    /// preview endpoint). Mirrors the chat attachment text page.
    TextPage textPage(Stored stored, int offset, int limit) throws IOException {
        Path source;
        Charset charset;
        boolean extracted;
        if ("document".equals(stored.kind())) {
            Path text = textFileOf(stored);
            if (text == null) {
                throw new IOException("attachment_text_unavailable: this document has no extracted text");
            }
            source = text;
            charset = StandardCharsets.UTF_8;
            extracted = true;
        } else if ("text".equals(stored.kind())) {
            source = fileOf(stored);
            if (!Files.isRegularFile(source)) {
                throw new IOException("attachment file is missing");
            }
            charset = ChatAttachments.sniffTextCharset(source);
            extracted = false;
        } else {
            throw new IOException("attachment_text_unavailable: only text and document attachments have a text view");
        }
        StringBuilder text = new StringBuilder();
        boolean hasMore;
        try (Reader reader = Files.newBufferedReader(source, charset)) {
            long skipped = 0;
            while (skipped < offset) {
                long step = reader.skip(offset - skipped);
                if (step <= 0) {
                    break;
                }
                skipped += step;
            }
            char[] buffer = new char[8192];
            int want = limit;
            while (want > 0) {
                int read = reader.read(buffer, 0, Math.min(buffer.length, want));
                if (read < 0) {
                    break;
                }
                text.append(buffer, 0, read);
                want -= read;
            }
            hasMore = want == 0 && reader.read() >= 0;
        }
        return new TextPage(text.toString(), offset, offset + text.length(), hasMore,
                charset.name(), extracted);
    }

    // ---------------------------------------------------------------- helpers

    private void loadIndex() {
        if (!Files.isRegularFile(indexFile)) {
            return;
        }
        try {
            JsonElement parsed = JsonParser.parseString(Files.readString(indexFile, StandardCharsets.UTF_8));
            if (!parsed.isJsonObject()) {
                return;
            }
            for (var entry : parsed.getAsJsonObject().entrySet()) {
                if (entry.getValue().isJsonObject()) {
                    Stored stored = Stored.fromJson(entry.getValue().getAsJsonObject());
                    if (!stored.id().isBlank()) {
                        index.put(entry.getKey(), stored);
                    }
                }
            }
        } catch (RuntimeException | IOException ignored) {
            // A corrupt index must not take the rescue page down; new uploads
            // rebuild entries (old files stay on disk).
        }
    }

    private void saveIndex() throws IOException {
        Files.createDirectories(root);
        JsonObject out = new JsonObject();
        for (Stored stored : index.values()) {
            out.add(stored.id(), stored.toJson());
        }
        Path temp = Files.createTempFile(root, "index-", ".tmp");
        try {
            Files.writeString(temp, out.toString(), StandardCharsets.UTF_8);
            Files.move(temp, indexFile, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
        setPrivate(indexFile);
    }

    private static byte[] readHead(Path path, int max) throws IOException {
        try (InputStream input = Files.newInputStream(path)) {
            return input.readNBytes(max);
        }
    }

    private static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    digest.update(buffer, 0, read);
                }
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }

    private static void setPrivate(Path path) {
        try {
            if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(path,
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            }
        } catch (IOException | UnsupportedOperationException ignored) {
            // Windows / exotic filesystem.
        }
    }

    /// Deletes the oldest unreferenced files when the store grows past a cap
    /// (kept simple: only called by tests/tools; rescue sessions keep their
    /// attachments for the session lifetime).
    synchronized int pruneUnreferenced(java.util.Set<String> referencedSha) {
        int removed = 0;
        try (var stream = Files.list(root)) {
            for (Path path : stream.sorted(Comparator.comparingLong(RescueAttachments::mtime)).toList()) {
                String fileName = path.getFileName().toString();
                if ("index.json".equals(fileName) || fileName.endsWith(".tmp")) {
                    continue;
                }
                String stem = fileName.endsWith(".txt")
                        ? fileName.substring(0, fileName.length() - 4)
                        : fileName.contains(".") ? fileName.substring(0, fileName.lastIndexOf('.')) : fileName;
                if (!referencedSha.contains(stem) && Files.deleteIfExists(path)) {
                    removed++;
                }
            }
        } catch (IOException ignored) {
        }
        return removed;
    }

    private static long mtime(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return Long.MAX_VALUE;
        }
    }
}
