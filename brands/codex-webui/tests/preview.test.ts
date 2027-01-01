import test from "node:test";
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { zipSync, strToU8 } from "fflate";
import { summarizeActivity, type ActivityItem } from "../src/activity";
import { previewPolicy, OFFICE_BYTES, TEXT_BYTES, officeFormat } from "../server/preview-limits";
import { parseOffice } from "../src/office/parse";
import { columnName } from "../src/office/model";
import { readBytes } from "../src/preview";

test("live work prefers a still running tool, counts unique paths and keeps failures visible", () => {
  const items: ActivityItem[] = [
    { type: "command", id: "test", command: "npm test", output: "", status: "running" },
    { type: "file_change", id: "edit1", path: "index.ts", status: "done" },
    { type: "file_change", id: "edit2", path: "index.ts", status: "done" },
    { type: "command", id: "fail", command: "npm run lint", output: "", status: "error" },
  ];
  assert.deepEqual(summarizeActivity(items), {
    live: "test",
    detail: "Running npm test",
    summary: "1 file changed · 2 commands",
    failed: 1,
  });
  const info = summarizeActivity([
    { type: "thinking", id: "plan", text: "hidden", status: "running" },
  ]);
  assert.equal(info.detail, "Thinking…");
  assert.ok(!info.summary.includes("hidden"));
});
test("Office previews stop at 5 MiB including uppercase extensions", () => {
  for (const name of ["file.Docx", "file.xlsx", "path/demo.PPTX"]) {
    assert.equal(previewPolicy(name, OFFICE_BYTES, false, false).previewable, true);
    assert.match(previewPolicy(name, OFFICE_BYTES + 1, false, false).reason || "", /5 MiB/);
  }
  assert.equal(officeFormat("deck.pptx.exe"), undefined);
  assert.equal(previewPolicy("notes.doc", 23, false, false).previewable, false);
  assert.equal(previewPolicy("hello.ts", TEXT_BYTES + 1, true, false).previewable, false);
});

test("real Office samples preserve Word tables, sheets, formatted values and slide order", async () => {
  const sample = async (name: string) =>
    parseOffice(
      await readFile(new URL("../src/samples/" + name, import.meta.url)),
      officeFormat(name)!,
    );
  const word = await sample("Brief.docx");
  assert.ok(word.type === "docx");
  assert.ok(
    word.blocks.some((block) => block.kind === "table" && block.rows[1][0] === "Request schema"),
  );
  const book = await sample("Plan.xlsx");
  assert.ok(book.type === "xlsx");
  assert.deepEqual(
    book.sheets.map((s) => s.name),
    ["Milestones", "Coverage"],
  );
  assert.equal(book.sheets[0].rows[1].cells[2], "100%");
  assert.equal(columnName(26), "AA");
  const deck = await sample("Review.pptx");
  assert.ok(deck.type === "pptx");
  assert.equal(deck.slides.length, 3);
  assert.ok(
    deck.slides[1].shapes.flatMap((s) => s.paragraphs).some((p) => p.text === "Input checks"),
  );
});

test("Office XML skips external images, preserves text literally and rejects DTDs", () => {
  const doc = (xml: string) =>
    zipSync({
      "word/document.xml": strToU8(xml),
      "word/_rels/document.xml.rels": strToU8(
        '<Relationships><Relationship Id="p1" TargetMode="External" Target="https://example.invalid/pic.jpg"/></Relationships>',
      ),
    });
  const model = parseOffice(
    doc(
      '<document><body><p><r><t>&lt;b&gt;中文&lt;/b&gt;</t><blip r:embed="p1"/></r></p></body></document>',
    ),
    "docx",
  );
  assert.ok(model.type === "docx" && model.blocks[0].kind === "paragraph");
  assert.equal(model.blocks[0].runs[0].text, "<b>中文</b>");
  assert.equal(model.blocks.length, 1);
  assert.equal(model.limited, true);
  assert.throws(
    () => parseOffice(doc("<!DOCTYPE document><document/>"), "docx"),
    /unsupported XML/,
  );
  assert.throws(() => parseOffice(new Uint8Array(30), "docx"));
});
test("workbook limits sparse columns and shows cached formula values without execution", () => {
  const archive = zipSync({
    "xl/workbook.xml": strToU8(
      '<workbook><sheets><sheet name="Test" r:id="x"/></sheets></workbook>',
    ),
    "xl/_rels/workbook.xml.rels": strToU8(
      '<Relationships><Relationship Id="x" Target="worksheets/sheet1.xml"/></Relationships>',
    ),
    "xl/worksheets/sheet1.xml": strToU8(
      '<worksheet><sheetData><row r="7"><c r="B7"><f>1+2</f><v>3</v></c><c r="XFD7"><v>9</v></c></row></sheetData></worksheet>',
    ),
  });
  const model = parseOffice(archive, "xlsx");
  assert.ok(model.type === "xlsx" && model.limited);
  assert.equal(model.sheets[0].cols, 2);
  assert.equal(model.sheets[0].rows[0].cells[1], "3");
});
test("compressed documents have a separate expansion budget", () => {
  const archive = zipSync(
    { "word/document.xml": new Uint8Array(12 * 1024 * 1024 + 1) },
    { level: 1 },
  );
  assert.ok(archive.length < OFFICE_BYTES);
  assert.throws(() => parseOffice(archive, "docx"), /too complex/);
});
test("stream progress counts bytes and refuses truncated or overlong responses", async () => {
  const signal = new AbortController().signal;
  const values: number[] = [];
  const bytes = await readBytes(new Response("你好"), 6, signal, (p) => values.push(p.loaded));
  assert.equal(bytes.length, 6);
  assert.deepEqual(values, [0, 6]);
  await assert.rejects(
    readBytes(new Response("abc"), 4, signal, () => {}),
    /Incomplete/,
  );
  await assert.rejects(
    readBytes(new Response("abc"), 2, signal, () => {}),
    /changed/,
  );
  const cancel = new AbortController();
  cancel.abort();
  await assert.rejects(
    readBytes(new Response("abc"), 3, cancel.signal, () => {}),
    { name: "AbortError" },
  );
});
