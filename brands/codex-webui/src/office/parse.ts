import {
  openPackage,
  children,
  one,
  descendants,
  joined,
  val,
  rgb,
  type ElementNode,
  type Package,
} from "./package";
import type { OfficeFormat } from "../../server/preview-limits";
import type { Block, OfficeModel, Sheet, Shape, Slide } from "./model";

const requireContent = (ok: unknown) => {
  if (!ok)
    throw new Error("No previewable content was found. The document may be damaged or encrypted.");
};
const enabled = (node?: ElementNode) => !!node && !["0", "false", "off"].includes(val(node) ?? "");
function documentView(doc: Package): OfficeModel {
  const path = "word/document.xml";
  const body = one(doc.xml(path), "body");
  const rels = doc.relationships(path);
  const blocks: Block[] = [];
  let count = 0;
  for (const part of body?.children || []) {
    if (blocks.length >= 1200 || count > 12000) {
      doc.truncate();
      break;
    }
    if (part.name === "p") {
      const props = one(part, "pPr");
      const style = val(one(props, "pStyle")) || "";
      const level = /^title$/i.test(style) ? 1 : Number(/heading\s*([1-6])/i.exec(style)?.[1] || 0);
      const runs = descendants(part, "r")
        .map((r) => {
          const rp = one(r, "rPr");
          const text = r.children
            .map((c) =>
              c.name === "t" ? c.text : c.name === "tab" ? "\t" : c.name === "br" ? "\n" : "",
            )
            .join("");
          return {
            text: doc.text(text),
            bold: enabled(one(rp, "b")),
            italic: enabled(one(rp, "i")),
            color: rgb(val(one(rp, "color"))),
          };
        })
        .filter((r) => r.text);
      count += runs.length;
      if (runs.length)
        blocks.push({
          kind: "paragraph",
          runs,
          level,
          center: val(one(props, "jc")) === "center",
          bullet: !!one(props, "numPr") || /^ListBullet/i.test(style),
        });
      for (const ref of descendants(part, "blip")) {
        const image = doc.picture(rels.get(ref.attr["r:embed"]));
        if (image) blocks.push({ kind: "picture", image });
      }
    } else if (part.name === "tbl") {
      const rows = children(part, "tr");
      if (rows.length > 120) doc.truncate();
      blocks.push({
        kind: "table",
        rows: rows.slice(0, 120).map((row) => {
          const cells = children(row, "tc");
          count += cells.length;
          if (cells.length > 24) doc.truncate();
          return cells.slice(0, 24).map((c) => doc.text(joined(c)));
        }),
      });
    } else if (part.name !== "sectPr") doc.truncate();
  }
  requireContent(blocks.length);
  return { type: "docx", blocks, limited: doc.limited };
}

function cellValue(cell: ElementNode, shared: string[], formats: number[], date1904: boolean) {
  const value = one(cell, "v")?.text ?? "";
  const type = cell.attr.t;
  if (type === "s") return shared[Number(value)] ?? "";
  if (type === "inlineStr") return joined(one(cell, "is"));
  if (type === "b") return value === "1" ? "TRUE" : "FALSE";
  if (!value && one(cell, "f")) return "=" + one(cell, "f")!.text;
  if (value && (!type || type === "n")) {
    const n = Number(value);
    const fmt = formats[Number(cell.attr.s || 0)];
    if (Number.isFinite(n)) {
      if (fmt === 9 || fmt === 10) return (n * 100).toFixed(fmt === 9 ? 0 : 2) + "%";
      if ([14, 15, 16, 17, 22].includes(fmt) && n > 0 && n < 2958465) {
        const epoch = date1904 ? Date.UTC(1904, 0, 1) : Date.UTC(1899, 11, n < 60 ? 31 : 30);
        return new Date(epoch + Math.round(n * 86400000))
          .toISOString()
          .slice(0, fmt === 22 ? 16 : 10)
          .replace("T", " ");
      }
    }
  }
  return value;
}

function workbookView(doc: Package): OfficeModel {
  const path = "xl/workbook.xml";
  const workbook = doc.xml(path);
  const refs = doc.relationships(path);
  const date1904 = ["true", "1"].includes(one(workbook, "workbookPr")?.attr.date1904 || "");
  const shared = children(doc.xml("xl/sharedStrings.xml"), "si").map(joined);
  const formats = children(one(doc.xml("xl/styles.xml"), "cellXfs"), "xf").map((x) =>
    Number(x.attr.numFmtId),
  );
  const sheets: Sheet[] = [];
  let count = 0;
  for (const entry of children(one(workbook, "sheets"), "sheet")) {
    if (entry.attr.state && entry.attr.state !== "visible") continue;
    if (sheets.length >= 16 || count >= 30000) {
      doc.truncate();
      break;
    }
    const file = refs.get(entry.attr["r:id"]);
    if (!file) {
      doc.truncate();
      continue;
    }
    const data = one(doc.xml(file), "sheetData");
    if (!data) {
      doc.truncate();
      continue;
    }
    const sheet: Sheet = {
      name: doc.text(entry.attr.name || "Sheet " + (sheets.length + 1), 80),
      cols: 0,
      rows: [],
    };
    for (const row of children(data, "row")) {
      if (sheet.rows.length >= 500 || count >= 30000) {
        doc.truncate();
        break;
      }
      if (row.attr.hidden === "1") continue;
      const cells: string[] = [];
      for (const c of children(row, "c")) {
        const label = /^[A-Z]{1,3}/.exec(c.attr.r || "")?.[0];
        const col = label
          ? [...label].reduce((n, ch) => n * 26 + ch.charCodeAt(0) - 64, 0) - 1
          : cells.length;
        if (col >= 50 || count >= 30000) {
          doc.truncate();
          continue;
        }
        cells[col] = doc.text(cellValue(c, shared, formats, date1904), 2048);
        count++;
      }
      if (cells.length) {
        sheet.cols = Math.max(sheet.cols, cells.length);
        sheet.rows.push({ number: Number(row.attr.r) || sheet.rows.length + 1, cells });
      }
    }
    sheets.push(sheet);
  }
  requireContent(sheets.length);
  return { type: "xlsx", sheets, limited: doc.limited };
}
const fill = (node?: ElementNode) => rgb(one(one(node, "solidFill"), "srgbClr")?.attr.val);
function presentationView(doc: Package): OfficeModel {
  const path = "ppt/presentation.xml";
  const presentation = doc.xml(path),
    refs = doc.relationships(path);
  const canvas = one(presentation, "sldSz");
  const width = Number(canvas?.attr.cx) || 12192000,
    height = Number(canvas?.attr.cy) || 6858000;
  const slides: Slide[] = [];
  let count = 0;
  for (const id of children(one(presentation, "sldIdLst"), "sldId")) {
    if (slides.length >= 100 || count >= 2000) {
      doc.truncate();
      break;
    }
    const file = refs.get(id.attr["r:id"]);
    if (!file) {
      doc.truncate();
      continue;
    }
    const rels = doc.relationships(file);
    const slide = one(doc.xml(file), "cSld");
    const background = fill(one(one(slide, "bg"), "bgPr"));
    const shapes: Shape[] = [];
    const tree = one(slide, "spTree");
    for (const node of tree?.children || []) {
      if (!["sp", "pic", "graphicFrame", "grpSp"].includes(node.name)) continue;
      if (shapes.length >= 120 || ++count > 2000) {
        doc.truncate();
        break;
      }
      const sp = one(node, "spPr"),
        xfrm = one(sp, "xfrm") ?? one(node, "xfrm");
      const offset = one(xfrm, "off"),
        extent = one(xfrm, "ext");
      const placeholder = descendants(node, "ph")[0];
      const title = ["title", "ctrTitle"].includes(placeholder?.attr.type);
      const shape: Shape = {
        x: offset ? Number(offset.attr.x) / width : 0.065,
        y: offset ? Number(offset.attr.y) / height : title ? 0.07 : 0.27,
        w: extent ? Number(extent.attr.cx) / width : 0.87,
        h: extent ? Number(extent.attr.cy) / height : title ? 0.19 : 0.67,
        fill: fill(sp),
        paragraphs: [],
      };
      if (
        ![shape.x, shape.y, shape.w, shape.h].every((n) => Number.isFinite(n) && Math.abs(n) < 5)
      ) {
        doc.truncate();
        continue;
      }
      const ref = descendants(node, "blip")[0];
      if (ref) shape.image = doc.picture(rels.get(ref.attr["r:embed"]));
      const paragraphs = descendants(node, "p");
      if (paragraphs.length > 60 || node.name === "grpSp" || node.name === "graphicFrame")
        doc.truncate();
      for (const paragraph of paragraphs.slice(0, 60)) {
        const text = joined(paragraph);
        if (!text) continue;
        const ppr = one(paragraph, "pPr"),
          rp = one(one(paragraph, "r"), "rPr") ?? one(ppr, "defRPr");
        const size = ((Number(rp?.attr.sz) / 100 || (title ? 32 : 18)) * 12700) / width;
        shape.paragraphs.push({
          text: doc.text(text, 1024),
          size: Math.max(0.008, Math.min(size, 0.15)),
          bold: title || rp?.attr.b === "1",
          align: ppr?.attr.algn || "",
          color: fill(rp),
        });
      }
      if (shape.fill || shape.image || shape.paragraphs.length) shapes.push(shape);
    }
    slides.push({ background, shapes });
  }
  requireContent(slides.length);
  return {
    type: "pptx",
    slides,
    ratio: Math.min(3, Math.max(0.6, width / height)),
    limited: doc.limited,
  };
}

export function parseOffice(input: Uint8Array, type: OfficeFormat): OfficeModel {
  const doc = openPackage(input, type);
  if (type === "docx") return documentView(doc);
  if (type === "xlsx") return workbookView(doc);
  return presentationView(doc);
}
