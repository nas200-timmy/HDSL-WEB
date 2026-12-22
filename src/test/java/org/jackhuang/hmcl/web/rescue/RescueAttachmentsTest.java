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

import org.jackhuang.hmcl.web.chat.ChatAttachments;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The rescue attachment store: same type rules and text extraction as panel
/// chat, stored under `<data>/rescue/attachments` with a JSON index so rescue
/// sessions (JSONL) never touch the chat SQLite tables.
class RescueAttachmentsTest {

    @TempDir
    Path dataDir;

    private static ByteArrayInputStream bytes(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void aTextFileIsStoredWithItsExtractedText() throws Exception {
        RescueAttachments store = new RescueAttachments(dataDir);
        RescueAttachments.Stored stored = store.ingest("notes.md", bytes("# 标题\n第一行\n第二行\n"));
        assertEquals("notes.md", stored.name());
        assertEquals("text", stored.kind());
        assertEquals("text/markdown", stored.mime());
        assertEquals("done", stored.extractStatus());
        assertNotNull(store.get(stored.id()));
        assertTrue(Files.isRegularFile(store.fileOf(stored)));
        // extractPlain trims the extracted text (same as the chat store).
        assertEquals("# 标题\n第一行\n第二行", store.readText(stored));

        // Text paging: the page comes from the stored file (which keeps the
        // original trailing newline).
        RescueAttachments.TextPage first = store.textPage(stored, 0, 6);
        assertEquals("# 标题\n第", first.text());
        assertEquals(6, first.nextOffset());
        assertTrue(first.hasMore());
        assertFalse(first.extracted());
        RescueAttachments.TextPage rest = store.textPage(stored, first.nextOffset(), 1000);
        assertEquals("一行\n第二行\n", rest.text());
        assertFalse(rest.hasMore());
    }

    @Test
    void anImageIsValidatedAndSanitizedWithNoText() throws Exception {
        BufferedImage image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);

        RescueAttachments store = new RescueAttachments(dataDir);
        RescueAttachments.Stored stored = store.ingest("shot.png",
                new ByteArrayInputStream(out.toByteArray()));
        assertEquals("image", stored.kind());
        assertEquals("image/png", stored.mime());
        assertEquals("skipped", stored.extractStatus());
        assertNull(store.readText(stored));
        assertTrue(Files.size(store.fileOf(stored)) > 0);
    }

    @Test
    void dangerousAndUnknownTypesAreRefused() {
        RescueAttachments store = new RescueAttachments(dataDir);
        ChatAttachments.Refused html = assertThrows(ChatAttachments.Refused.class,
                () -> store.ingest("page.html", bytes("<html><body>hi</body></html>")));
        assertTrue(html.getMessage().contains("refused_type"), html.getMessage());

        ChatAttachments.Refused macro = assertThrows(ChatAttachments.Refused.class,
                () -> store.ingest("doc.docm", bytes("not really a document")));
        assertTrue(macro.getMessage().contains("refused_macro"), macro.getMessage());

        ChatAttachments.Refused exe = assertThrows(ChatAttachments.Refused.class,
                () -> store.ingest("evil.exe", bytes("MZ????")));
        assertTrue(exe.getMessage().contains("refused_type"), exe.getMessage());

        ChatAttachments.Refused svg = assertThrows(ChatAttachments.Refused.class,
                () -> store.ingest("x.txt", bytes("<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>")));
        assertTrue(svg.getMessage().contains("refused_type"), svg.getMessage());
    }

    @Test
    void theIndexSurvivesAReloadAndIdsStayDistinctPerUpload() throws Exception {
        RescueAttachments store = new RescueAttachments(dataDir);
        RescueAttachments.Stored first = store.ingest("a.txt", bytes("same content"));
        RescueAttachments.Stored second = store.ingest("b.txt", bytes("same content"));
        assertFalse(first.id().equals(second.id()));
        assertEquals(first.sha256(), second.sha256(), "same bytes share one stored file");
        assertEquals("a.txt", first.name());
        assertEquals("b.txt", second.name());

        RescueAttachments reloaded = new RescueAttachments(dataDir);
        RescueAttachments.Stored again = reloaded.get(first.id());
        assertNotNull(again);
        assertEquals("a.txt", again.name());
        assertEquals("text", again.kind());
        assertEquals("done", again.extractStatus());
        assertEquals("same content", reloaded.readText(again));
    }

    /// The stored file is `<sha256>.<extension>`; a reloaded index must keep
    /// the extension or `fileOf` points at a file without its suffix (image
    /// attachments then fail to load after a panel restart).
    @Test
    void theExtensionRoundTripsThroughTheIndexAndOldIndexesAreHealed() throws Exception {
        BufferedImage image = new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        RescueAttachments store = new RescueAttachments(dataDir);
        RescueAttachments.Stored stored = store.ingest("Shot.PNG", new ByteArrayInputStream(out.toByteArray()));
        assertEquals("png", stored.extension());

        RescueAttachments reloaded = new RescueAttachments(dataDir);
        RescueAttachments.Stored again = reloaded.get(stored.id());
        assertNotNull(again);
        assertEquals("png", again.extension());
        assertTrue(Files.isRegularFile(reloaded.fileOf(again)), "reloaded store still finds the image file");

        // Legacy index line written without "extension": derive it from the name.
        Path index = dataDir.resolve("rescue/attachments/index.json");
        String legacy = Files.readString(index, StandardCharsets.UTF_8)
                .replace("\"extension\":\"png\"", "\"extension\":\"\"");
        // Put a legacy entry in that has no extension key at all.
        String noKey = legacy.replace(",\"extension\":\"\"", "");
        Files.writeString(index, noKey, StandardCharsets.UTF_8);
        RescueAttachments healed = new RescueAttachments(dataDir);
        RescueAttachments.Stored old = healed.get(stored.id());
        assertNotNull(old);
        assertEquals("png", old.extension(), "old index entries derive the extension from the name");
        assertTrue(Files.isRegularFile(healed.fileOf(old)));
    }

    @Test
    void unknownIdsAreNullAndNonTextAttachmentsHaveNoTextPage() throws Exception {
        RescueAttachments store = new RescueAttachments(dataDir);
        assertNull(store.get("nope"));

        RescueAttachments.Stored bin = store.ingest("clip.mp4", bytes("fake video bytes"));
        assertEquals("video", bin.kind());
        assertEquals("skipped", bin.extractStatus());
        assertThrows(java.io.IOException.class, () -> store.textPage(bin, 0, 10));
    }
}
