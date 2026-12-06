#!/usr/bin/env node
// 把一张 PNG 包成 .ico —— jpackage 在 Windows 上要 .ico，仓库里只有 PNG。
//
// PNG 直接内嵌进 ICO 是 Vista 起的合法形式（ICONDIR + 一个 ICONDIRENTRY，
// 图像数据就是 PNG 原字节），所以不需要 ImageMagick / icotool 这类外部工具，
// 构建机装没装都不影响。256×256 的条目宽高字段写 0（该字段只有一个字节）。
//
// 用法：node scripts/make-ico.mjs <输入.png> <输出.ico>
import { readFileSync, writeFileSync, mkdirSync } from "node:fs";
import { dirname } from "node:path";

const [, , input, output] = process.argv;
if (!input || !output) {
  console.error("usage: node scripts/make-ico.mjs <input.png> <output.ico>");
  process.exit(2);
}

const png = readFileSync(input);
// PNG 签名的第 17..24 字节是 IHDR 的宽高（大端 32 位）。
if (png.length < 24 || png.readUInt32BE(0) !== 0x89504e47) {
  console.error(`${input} 不是 PNG`);
  process.exit(1);
}
const width = png.readUInt32BE(16);
const height = png.readUInt32BE(20);
if (width > 256 || height > 256) {
  console.error(`${input} 是 ${width}x${height}；ICO 的单条目上限是 256×256`);
  process.exit(1);
}

const header = Buffer.alloc(6);
header.writeUInt16LE(0, 0); // reserved
header.writeUInt16LE(1, 2); // type: 1 = 图标
header.writeUInt16LE(1, 4); // 1 张图

const entry = Buffer.alloc(16);
entry.writeUInt8(width === 256 ? 0 : width, 0); // 0 表示 256
entry.writeUInt8(height === 256 ? 0 : height, 1);
entry.writeUInt8(0, 2); // 调色板颜色数（真彩图为 0）
entry.writeUInt8(0, 3); // reserved
entry.writeUInt16LE(1, 4); // planes
entry.writeUInt16LE(32, 6); // 位深
entry.writeUInt32LE(png.length, 8); // 图像字节数
entry.writeUInt32LE(header.length + entry.length, 12); // 图像偏移

mkdirSync(dirname(output), { recursive: true });
writeFileSync(output, Buffer.concat([header, entry, png]));
console.log(`${output}: ${width}x${height}, ${png.length} 字节 PNG 内嵌`);
