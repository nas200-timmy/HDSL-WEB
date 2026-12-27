/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.studio.db;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java, read-only SQLite `.db` (plus `.db-wal`) file reader used ONLY for
 * one-time migration of legacy Studio `studio.db` files into H2 (Studio no longer
 * uses SQLite at runtime; no native SQLite library is loaded or unpacked).
 *
 * Implements the documented SQLite file format (public-domain specification):
 * database header, B-Tree interior (type 5) and leaf (type 13) pages, overflow
 * page chains, record varint/serial-type decoding, and WAL frame replay applying
 * only checksum-valid frames up to the last commit boundary. Never writes to any
 * `.db` / `.db-wal` file.
 */
public final class SqliteLegacyReader {

    private final int pageSize;
    private final int usableSize;
    private final byte[] dbBytes;
    /** pageNumber -> merged page bytes (after applying committed WAL frames). */
    private final Map<Integer, byte[]> pages = new HashMap<>();
    private final int pageCount;

    public record TableData(String name, String createSql, int rootPage,
                            List<String> columns, List<Object[]> rows) {
    }

    public record ExtractionResult(List<TableData> tables, int walFramesApplied, int userVersion) {
    }

    private SqliteLegacyReader(Path dbFile, Path walFile) throws IOException {
        this.dbBytes = Files.readAllBytes(dbFile);
        if (dbBytes.length < 100
                || !"SQLite format 3".equals(new String(dbBytes, 0, 15, StandardCharsets.US_ASCII))) {
            throw new IOException("不是有效的 SQLite 3 数据库文件: " + dbFile);
        }
        int ps = u16(dbBytes, 16);
        this.pageSize = ps == 1 ? 65536 : ps;
        this.usableSize = pageSize - (dbBytes[20] & 0xFF);
        this.pageCount = (int) Math.min(Integer.MAX_VALUE, Math.max(u32(dbBytes, 28), dbBytes.length / pageSize));
        for (int p = 1; p <= pageCount; p++) {
            int off = (p - 1) * pageSize;
            if (off + pageSize <= dbBytes.length) {
                byte[] page = new byte[pageSize];
                System.arraycopy(dbBytes, off, page, 0, pageSize);
                pages.put(p, page);
            }
        }
        int applied = walFile != null && Files.isRegularFile(walFile)
                ? applyWal(walFile) : 0;
        this.walApplied = applied;
    }

    private final int walApplied;

    public static ExtractionResult extract(Path dbFile, Path walFile) throws IOException {
        SqliteLegacyReader reader = new SqliteLegacyReader(dbFile, walFile);
        byte[] p1 = reader.pages.get(1);
        int userVersion = p1 != null && p1.length >= 64 ? (int) u32(p1, 60) : 0;
        return new ExtractionResult(reader.readSchemaTables(), reader.walApplied, userVersion);
    }

    private List<TableData> readSchemaTables() throws IOException {
        List<Object[]> masterRows = readTableBTree(1);
        List<String[]> schema = new ArrayList<>();
        for (Object[] row : masterRows) {
            // sqlite_master columns: type, name, tbl_name, rootpage, sql
            if (row.length < 5) continue;
            String type = asString(row[0]);
            String name = asString(row[1]);
            if (!"table".equalsIgnoreCase(type) || name == null || name.startsWith("sqlite_")) continue;
            String createSql = asString(row[4]);
            long root = asLong(row[3]);
            if (root < 1) continue;
            schema.add(new String[]{name, String.valueOf((long) root), createSql == null ? "" : createSql});
        }
        List<TableData> out = new ArrayList<>();
        for (String[] s : schema) {
            String name = s[0];
            int rootPage = (int) Long.parseLong(s[1]);
            List<String> cols = parseColumnNames(s[2]);
            List<Object[]> rows = new ArrayList<>();
            for (Object[] rec : readTableBTree(rootPage)) {
                if (rec.length != cols.size() && !cols.isEmpty()) {
                    // A schema mismatch is fatal for an unsafe guess; normalize to known column count.
                    Object[] normalized = new Object[cols.size()];
                    for (int i = 0; i < normalized.length && i < rec.length; i++) normalized[i] = rec[i];
                    rows.add(normalized);
                } else {
                    rows.add(rec);
                }
            }
            out.add(new TableData(name, s[2], rootPage, cols, rows));
        }
        return out;
    }

    /** Extracts simple column names from `CREATE TABLE name (col type ..., ...)`, skipping table constraints. */
    static List<String> parseColumnNames(String createSql) {
        List<String> cols = new ArrayList<>();
        int start = createSql.indexOf('(');
        int end = createSql.lastIndexOf(')');
        if (start < 0 || end <= start) return cols;
        String body = createSql.substring(start + 1, end);
        List<String> parts = splitTopLevelCommas(body);
        for (String part : parts) {
            String t = part.trim();
            if (t.isEmpty()) continue;
            String firstWord = readIdentifier(t);
            if (firstWord.isEmpty()) continue;
            String upper = firstWord.toUpperCase(java.util.Locale.ROOT);
            if (upper.equals("PRIMARY") || upper.equals("UNIQUE") || upper.equals("CHECK")
                    || upper.equals("FOREIGN") || upper.equals("CONSTRAINT")) continue;
            cols.add(firstWord.replace("`", "").replace("\"", ""));
        }
        return cols;
    }

    private static List<String> splitTopLevelCommas(String body) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        char quote = 0;
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (quote != 0) {
                cur.append(c);
                if (c == quote) {
                    if (i + 1 < body.length() && body.charAt(i + 1) == quote) {
                        cur.append(body.charAt(++i));
                    } else {
                        quote = 0;
                    }
                }
                continue;
            }
            if (c == '\'' || c == '"' || c == '`') { quote = c; cur.append(c); continue; }
            if (c == '(') depth++;
            else if (c == ')') depth--;
            if (c == ',' && depth == 0) { out.add(cur.toString()); cur.setLength(0); }
            else cur.append(c);
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    private static String readIdentifier(String t) {
        t = t.stripLeading();
        if (t.startsWith("\"") || t.startsWith("`") || t.startsWith("[")) {
            char close = t.charAt(0) == '[' ? ']' : t.charAt(0);
            int idx = t.indexOf(close, 1);
            return idx > 0 ? t.substring(0, idx + 1) : t;
        }
        int i = 0;
        while (i < t.length() && !Character.isWhitespace(t.charAt(i))) i++;
        return t.substring(0, i);
    }

    private List<Object[]> readTableBTree(int rootPage) throws IOException {
        List<Object[]> rows = new ArrayList<>();
        traversePage(rootPage, 0, rows);
        return rows;
    }

    private void traversePage(int pageNumber, int depth, List<Object[]> rows) throws IOException {
        if (pageNumber < 1 || pageNumber > pages.size() || depth > 64) return;
        byte[] page = pages.get(pageNumber);
        if (page == null) return;
        int headerOffset = pageNumber == 1 ? 100 : 0;
        int type = page[headerOffset] & 0xFF;
        int cellCount = u16(page, headerOffset + 3);
        if (type == 5) {
            int rightMost = (int) u32(page, headerOffset + 8);
            for (int i = 0; i < cellCount; i++) {
                int cellPtr = u16(page, headerOffset + 12 + i * 2);
                int child = (int) u32(page, cellPtr);
                traversePage(child, depth + 1, rows);
            }
            traversePage(rightMost, depth + 1, rows);
        } else if (type == 13) {
            for (int i = 0; i < cellCount; i++) {
                int cellPtr = u16(page, headerOffset + 8 + i * 2);
                Object[] decoded = decodeCellPayload(page, cellPtr);
                if (decoded != null) rows.add(decoded);
            }
        } else {
            throw new IOException("表 B-Tree 遇到非表节点页类型 " + type + "（root 或内部页损坏）");
        }
    }

    /** Decodes a leaf-table cell: payloadLength varint, rowid varint, local payload + overflow chain, record. */
    private Object[] decodeCellPayload(byte[] page, int offset) throws IOException {
        Varint lenV = readVarint(page, offset);
        int payloadLen = (int) lenV.value();
        Varint rowIdV = readVarint(page, offset + lenV.size);
        int pos = offset + lenV.size + rowIdV.size;

        byte[] payload;
        if (payloadLen <= maxLocal()) {
            if (pos + payloadLen > page.length) throw new IOException("cell 数据越界");
            payload = new byte[payloadLen];
            System.arraycopy(page, pos, payload, 0, payloadLen);
        } else {
            int local = localPayloadSize(payloadLen);
            ByteArrayOutputStream out = new ByteArrayOutputStream(payloadLen);
            out.write(page, pos, local);
            int overflowPage = (int) u32(page, pos + local);
            int remaining = payloadLen - local;
            int guard = 0;
            while (remaining > 0 && overflowPage != 0) {
                if (++guard > 100_000) throw new IOException("溢出页链循环");
                byte[] ov = pages.get(overflowPage);
                if (ov == null) throw new IOException("溢出页缺失: " + overflowPage);
                overflowPage = (int) u32(ov, 0);
                int take = Math.min(remaining, usableSize - 4);
                out.write(ov, 4, take);
                remaining -= take;
            }
            if (remaining != 0) throw new IOException("溢出页链提前结束，缺少 " + remaining + " 字节");
            payload = out.toByteArray();
        }
        return decodeRecord(payload);
    }

    private int maxLocal() { return usableSize - 35; }

    private int localPayloadSize(int payloadLen) {
        int minLocal = ((usableSize - 12) * 32 / 255) - 23;
        int k = minLocal + ((payloadLen - minLocal) % (usableSize - 4));
        return k <= maxLocal() ? k : minLocal;
    }

    /** Decodes a SQLite record header (serial types) and body values. */
    static Object[] decodeRecord(byte[] payload) throws IOException {
        Varint headerLenV = readVarint(payload, 0);
        int headerLen = (int) headerLenV.value();
        if (headerLen < headerLenV.size || headerLen > payload.length) {
            throw new IOException("record header 长度非法: " + headerLen);
        }
        List<Long> serialTypes = new ArrayList<>();
        int hp = headerLenV.size;
        while (hp < headerLen) {
            Varint st = readVarint(payload, hp);
            serialTypes.add(st.value());
            hp += st.size;
        }
        Object[] values = new Object[serialTypes.size()];
        int bodyPos = headerLen;
        for (int i = 0; i < serialTypes.size(); i++) {
            long st = serialTypes.get(i);
            int size;
            if (st == 0) { values[i] = null; size = 0; }
            else if (st >= 1 && st <= 4) {
                size = (int) st;
                values[i] = signedInt(payload, bodyPos, size);
            } else if (st == 5) {
                size = 6; values[i] = signedInt(payload, bodyPos, size);
            } else if (st == 6) {
                size = 8; values[i] = signedInt(payload, bodyPos, size);
            } else if (st == 7) {
                size = 8;
                long bits = signedInt(payload, bodyPos, 8);
                values[i] = Double.longBitsToDouble(bits);
            } else if (st == 8) { values[i] = 0L; size = 0; }
            else if (st == 9) { values[i] = 1L; size = 0; }
            else if (st >= 12) {
                size = (int) ((st - 12) / 2);
                if (bodyPos + size > payload.length) throw new IOException("record body 越界");
                if (st % 2 == 0) {
                    byte[] blob = new byte[size];
                    System.arraycopy(payload, bodyPos, blob, 0, size);
                    values[i] = blob;
                } else {
                    values[i] = new String(payload, bodyPos, size, StandardCharsets.UTF_8);
                }
            } else {
                throw new IOException("未知 serial type: " + st);
            }
            bodyPos += size;
        }
        return values;
    }

    private static long signedInt(byte[] b, int off, int nbytes) throws IOException {
        if (off + nbytes > b.length) throw new IOException("整数读取越界");
        long v = 0;
        for (int i = 0; i < nbytes; i++) v = (v << 8) | (b[off + i] & 0xFFL);
        if (nbytes < 8 && (b[off] & 0x80) != 0) v -= (1L << (nbytes * 8));
        return v;
    }

    private record Varint(long value, int size) {
    }

    private static Varint readVarint(byte[] b, int offset) throws IOException {
        long result = 0;
        for (int i = 0; i < 9; i++) {
            if (offset + i >= b.length) throw new IOException("varint 越界");
            int byteVal = b[offset + i] & 0xFF;
            if (i == 8) {
                result = (result << 8) | byteVal;
                return new Varint(result, 9);
            }
            result = (result << 7) | (byteVal & 0x7F);
            if ((byteVal & 0x80) == 0) return new Varint(result, i + 1);
        }
        throw new IOException("varint 无法解码");
    }

    // ------------------------------------------------------------ WAL replay

    /** Applies checksum-valid committed WAL frames into the in-memory page map. */
    private int applyWal(Path walFile) throws IOException {
        byte[] wal = Files.readAllBytes(walFile);
        if (wal.length < 32) return 0;
        int magic = (int) u32(wal, 0);
        // SQLite spec: 0x377f0682 = little-endian checksums, 0x377f0683 = big-endian checksums.
        boolean bigEndianChecksum;
        if (magic == 0x377f0682) bigEndianChecksum = false;
        else if (magic == 0x377f0683) bigEndianChecksum = true;
        else return 0;

        int walPageSize = (int) u32(wal, 8);
        if (walPageSize != pageSize) return 0;
        long salt1 = u32(wal, 16);
        long salt2 = u32(wal, 20);

        long[] sums = checksumRange(wal, 0, 24, bigEndianChecksum, new long[]{0, 0});
        int frameStride = 24 + pageSize;
        int pos = 32;
        List<int[]> validFrames = new ArrayList<>(); // [pageNumber, fileOffset, isCommit]

        while (pos + frameStride <= wal.length) {
            long fSalt1 = u32(wal, pos + 8);
            long fSalt2 = u32(wal, pos + 12);
            if (fSalt1 != salt1 || fSalt2 != salt2) break;
            sums = checksumRange(wal, pos, 8, bigEndianChecksum, sums);
            sums = checksumRange(wal, pos + 24, pageSize, bigEndianChecksum, sums);
            long expected1 = u32(wal, pos + 16);
            long expected2 = u32(wal, pos + 20);
            if ((sums[0] & 0xFFFFFFFFL) != expected1 || (sums[1] & 0xFFFFFFFFL) != expected2) break;

            long pageNo = u32(wal, pos);
            long commitMarker = u32(wal, pos + 4);
            if (pageNo >= 1) {
                validFrames.add(new int[]{(int) pageNo, pos + 24, commitMarker != 0 ? 1 : 0});
            }
            pos += frameStride;
        }

        // Keep frames only up to the last committed transaction (ignore uncommitted tail).
        int lastCommit = -1;
        for (int i = 0; i < validFrames.size(); i++) {
            if (validFrames.get(i)[2] == 1) lastCommit = i;
        }
        if (lastCommit < 0) return 0;

        Map<Integer, byte[]> updated = new HashMap<>();
        for (int i = 0; i <= lastCommit; i++) {
            int[] f = validFrames.get(i);
            byte[] pageCopy = new byte[pageSize];
            System.arraycopy(wal, f[1], pageCopy, 0, pageSize);
            updated.put(f[0], pageCopy);
        }
        // Page count from committed WAL: SQLite db header size field may lag until checkpoint.
        pages.putAll(updated);
        return lastCommit + 1;
    }

    private static long[] checksumRange(byte[] data, int off, int len, boolean bigEndian, long[] state) {
        long s1 = state[0] & 0xFFFFFFFFL;
        long s2 = state[1] & 0xFFFFFFFFL;
        // Exact port of SQLite's walChecksumBytes(): steps 8 bytes (two 32-bit words) per iteration.
        for (int i = 0; i + 8 <= len; i += 8) {
            int o1 = off + i;
            int o2 = off + i + 4;
            long a0 = bigEndian
                    ? (((data[o1] & 0xFFL) << 24) | ((data[o1 + 1] & 0xFFL) << 16) | ((data[o1 + 2] & 0xFFL) << 8) | (data[o1 + 3] & 0xFFL))
                    : (((data[o1 + 3] & 0xFFL) << 24) | ((data[o1 + 2] & 0xFFL) << 16) | ((data[o1 + 1] & 0xFFL) << 8) | (data[o1] & 0xFFL));
            long a1 = bigEndian
                    ? (((data[o2] & 0xFFL) << 24) | ((data[o2 + 1] & 0xFFL) << 16) | ((data[o2 + 2] & 0xFFL) << 8) | (data[o2 + 3] & 0xFFL))
                    : (((data[o2 + 3] & 0xFFL) << 24) | ((data[o2 + 2] & 0xFFL) << 16) | ((data[o2 + 1] & 0xFFL) << 8) | (data[o2] & 0xFFL));
            s1 = (s1 + a0 + s2) & 0xFFFFFFFFL;
            s2 = (s2 + a1 + s1) & 0xFFFFFFFFL;
        }
        return new long[]{s1, s2};
    }

    private static int u16(byte[] b, int o) { return ((b[o] & 0xFF) << 8) | (b[o + 1] & 0xFF); }
    private static long u32(byte[] b, int o) {
        return ((long) (b[o] & 0xFF) << 24) | ((long) (b[o + 1] & 0xFF) << 16)
                | ((long) (b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFFL);
    }
    private static String asString(Object o) { return o instanceof String s ? s : (o == null ? null : o.toString()); }
    private static long asLong(Object o) { return o instanceof Number n ? n.longValue() : Long.parseLong(o.toString()); }
}
