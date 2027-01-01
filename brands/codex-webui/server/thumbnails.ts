import { createHash, randomUUID } from "node:crypto";
import fs from "node:fs/promises";
import path from "node:path";
import { codexHome } from "./config.js";

type Source = { path: string; mime: string; size: number; previewTag: string };
type Phase = "queued" | "generating";
const MiB = 1024 * 1024;
let engine: Promise<typeof import("sharp") | null> | undefined;
function loadEngine() {
  return (engine ??= import("sharp")
    .then(({ default: sharp }) => {
      sharp.concurrency(1);
      sharp.cache(false);
      return sharp;
    })
    .catch(() => null));
}

// Only regular raster photos enter the native decoder. Never pass a document
// or an arbitrary path from the request to libvips.
async function render(source: Source) {
  const sharp = await loadEngine();
  if (!sharp) return;
  const handle = await fs.open(source.path, "r");
  let bytes: Buffer;
  try {
    if ((await handle.stat()).size !== source.size) return;
    bytes = Buffer.allocUnsafe(source.size);
    let pos = 0;
    while (pos < source.size) {
      const { bytesRead } = await handle.read(bytes, pos, source.size - pos, pos);
      if (!bytesRead) return;
      pos += bytesRead;
    }
  } finally {
    await handle.close();
  }
  const png = bytes.subarray(0, 8).equals(Buffer.from("89504e470d0a1a0a", "hex"));
  const jpeg = bytes[0] === 255 && bytes[1] === 216 && bytes[2] === 255;
  const webp =
    bytes.toString("ascii", 0, 4) === "RIFF" && bytes.toString("ascii", 8, 12) === "WEBP";
  if (!jpeg && !png && !webp) return;
  if (png && bytes.includes("acTL")) return;
  const image = sharp(bytes, { limitInputPixels: 16_000_000, sequentialRead: true });
  const info = await image.metadata();
  if ((info.pages ?? 1) > 1 || !["jpeg", "png", "webp"].includes(info.format)) return;
  const output = await image
    .autoOrient()
    .resize({ width: 840, height: 640, fit: "inside", withoutEnlargement: true })
    .webp({ quality: 78, effort: 2 })
    .timeout({ seconds: 5 })
    .toBuffer();
  if (output.length < source.size * 0.9) return output;
}

export class ThumbnailCache {
  private entries = new Map<string, number>();
  private total = 0;
  private ready?: Promise<void>;
  private tail = Promise.resolve();
  private count = 0;
  constructor(
    private root: string,
    private budget = 100 * MiB,
  ) {}
  private async init() {
    await fs.mkdir(this.root, { recursive: true, mode: 0o700 });
    const entries = [];
    for (const name of await fs.readdir(this.root)) {
      if (!/^[a-f0-9]{64}\.webp$/.test(name)) continue;
      const stat = await fs.lstat(path.join(this.root, name)).catch(() => null);
      if (stat?.isFile()) entries.push({ name, size: stat.size, time: stat.mtimeMs });
    }
    for (const { name, size } of entries.sort((a, b) => a.time - b.time)) {
      this.entries.set(name, size);
      this.total += size;
    }
    await this.trim(0);
  }
  private async trim(incoming: number) {
    for (const [key, size] of this.entries) {
      if (this.total + incoming <= this.budget) break;
      await fs.rm(path.join(this.root, key), { force: true });
      this.entries.delete(key);
      this.total -= size;
    }
  }
  async get(source: Source, report: (phase: Phase) => void, cancelled: () => boolean) {
    if (
      source.size < 128 * 1024 ||
      source.size > 12 * MiB ||
      !/^image\/(jpeg|png|webp)$/.test(source.mime) ||
      this.count >= 8
    )
      return;
    const key =
      createHash("sha256")
        .update("v1:" + source.previewTag)
        .digest("hex") + ".webp";
    const target = path.join(this.root, key);
    if (this.count) report("queued");
    this.count++;
    const task = this.tail
      .then(async () => {
        if (cancelled()) return;
        await (this.ready ??= this.init());
        const size = this.entries.get(key);
        if (size) {
          const stat = await fs.lstat(target).catch(() => null);
          this.entries.delete(key);
          if (stat?.isFile() && stat.size === size) {
            this.entries.set(key, size);
            return { data: await fs.readFile(target), status: "hit" };
          }
          this.total -= size;
        }
        if (cancelled()) return;
        report("generating");
        const data = await render(source);
        if (!data || data.length > this.budget) return;
        await this.trim(data.length);
        const temp = target + "." + randomUUID() + ".tmp";
        try {
          await fs.writeFile(temp, data, { mode: 0o600, flag: "wx" });
          await fs.rename(temp, target);
        } finally {
          await fs.rm(temp, { force: true });
        }
        this.entries.set(key, data.length);
        this.total += data.length;
        return { data, status: "generated" };
      })
      .catch(() => undefined)
      .finally(() => {
        this.count--;
      });
    this.tail = task.then(() => {});
    return task;
  }
}
export const thumbnails = new ThumbnailCache(path.join(codexHome, ".web-thumbnails"));
