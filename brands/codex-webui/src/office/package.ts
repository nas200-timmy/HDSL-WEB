import { unzipSync } from "fflate";
import { SaxesParser } from "saxes";
import { OFFICE_BYTES, type OfficeFormat } from "../../server/preview-limits";

export type ElementNode = {
  name: string;
  attr: Record<string, string>;
  children: ElementNode[];
  text: string;
};
export const children = (parent: ElementNode | undefined, name: string) =>
  parent?.children.filter((child) => child.name === name) ?? [];
export const one = (parent: ElementNode | undefined, name: string) =>
  parent?.children.find((child) => child.name === name);
export function descendants(parent: ElementNode | undefined, name: string) {
  const result: ElementNode[] = [];
  const visit = (node: ElementNode) => {
    for (const child of node.children) {
      if (child.name === name) result.push(child);
      else visit(child);
    }
  };
  if (parent) visit(parent);
  return result;
}
export const joined = (node?: ElementNode) =>
  descendants(node, "t")
    .map((t) => t.text)
    .join("");
export const val = (node?: ElementNode) => node?.attr["w:val"] ?? node?.attr.val;
export const rgb = (color?: string) =>
  color && /^[a-f\d]{6}$/i.test(color) ? "#" + color : undefined;
const tooLarge = () => {
  throw new Error(
    "This document is too complex for a browser preview. Download the original to continue.",
  );
};
const unsafe = () => {
  throw new Error("This document contains unsupported XML.");
};

function pixels(data: Uint8Array) {
  const v = new DataView(data.buffer, data.byteOffset, data.byteLength);
  if (data.length < 24) return 0;
  if (v.getUint32(0) === 0x89504e47 && v.getUint32(4) === 0x0d0a1a0a)
    return v.getUint32(16) * v.getUint32(20);
  if (v.getUint16(0) === 0xffd8) {
    let i = 2;
    while (i + 9 < data.length && data[i] === 255) {
      const marker = data[i + 1];
      if (marker === 0xc0 || marker === 0xc1 || marker === 0xc2)
        return v.getUint16(i + 5) * v.getUint16(i + 7);
      const size = v.getUint16(i + 2);
      if (size < 2) break;
      i += size + 2;
    }
  }
  return 0;
}

export function openPackage(input: Uint8Array, type: OfficeFormat) {
  if (input.byteLength > OFFICE_BYTES) tooLarge();
  const prefix = type === "docx" ? "word/" : type === "xlsx" ? "xl/" : "ppt/";
  let entries = 0,
    expanded = 0,
    nodes = 0,
    area = 0,
    chars = 0;
  const files = unzipSync(input, {
    filter: ({ name, size, originalSize, compression }) => {
      expanded += Math.max(size, originalSize);
      if (++entries > 2048 || expanded > 32 * 1024 * 1024 || originalSize > 12 * 1024 * 1024)
        tooLarge();
      if (!compression && originalSize !== size) unsafe();
      return name.startsWith(prefix) && /\.(xml|rels|png|jpe?g)$/i.test(name);
    },
  });
  let limited = false;
  const xml = (name: string): ElementNode | undefined => {
    if (!files[name]) return;
    const stack: ElementNode[] = [];
    let root: ElementNode | undefined;
    const parser = new SaxesParser({ xmlns: false });
    parser.on("doctype", unsafe);
    parser.on("opentag", (tag) => {
      if (++nodes > 250000 || stack.length >= 80) tooLarge();
      const element: ElementNode = {
        name: tag.name.split(":").pop()!,
        attr: tag.attributes,
        children: [],
        text: "",
      };
      if (stack.length) stack.at(-1)!.children.push(element);
      else root = element;
      stack.push(element);
    });
    const text = (value: string) => {
      if (stack.length) stack.at(-1)!.text += value;
    };
    parser.on("text", text);
    parser.on("cdata", text);
    parser.on("closetag", () => {
      stack.pop();
    });
    parser.write(new TextDecoder("utf-8", { fatal: true }).decode(files[name])).close();
    return root;
  };
  // Resolve only in-package relationships. Never request external media or open hyperlinks.
  const relationships = (path: string) => {
    const start = path.lastIndexOf("/") + 1;
    const dir = path.slice(0, start);
    const rels = xml(dir + "_rels/" + path.slice(start) + ".rels");
    const map = new Map<string, string>();
    for (const rel of children(rels, "Relationship")) {
      const target = rel.attr.Target;
      if (!target || rel.attr.TargetMode === "External" || /[:\\]/.test(target)) continue;
      const parts = target.startsWith("/") ? [] : dir.split("/").filter(Boolean);
      for (const part of target.split("/")) {
        if (part === "..") parts.pop();
        else if (part && part !== ".") parts.push(part);
      }
      const local = parts.join("/");
      if (local.startsWith(prefix) && Object.hasOwn(files, local)) map.set(rel.attr.Id, local);
    }
    return map;
  };
  const images = new Map<string, Blob>();
  const picture = (path?: string) => {
    if (!path || !files[path]) {
      limited = true;
      return;
    }
    if (images.has(path)) return images.get(path);
    const bytes = files[path],
      count = pixels(bytes);
    if (!count || count > 8000000 || (area += count) > 16000000 || images.size >= 50) {
      limited = true;
      return;
    }
    const image = new Blob([bytes.slice()], {
      type: bytes[0] === 137 ? "image/png" : "image/jpeg",
    });
    images.set(path, image);
    return image;
  };
  return {
    xml,
    relationships,
    picture,
    truncate() {
      limited = true;
    },
    get limited() {
      return limited;
    },
    text(value: string, cap = 8192) {
      if (value.length > cap) {
        value = value.slice(0, cap) + "…";
        limited = true;
      }
      if ((chars += value.length) > 2000000) tooLarge();
      return value;
    },
  };
}
export type Package = ReturnType<typeof openPackage>;
