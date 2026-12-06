#!/usr/bin/env node
// 首屏 JS 预算闸门。
//
// `index.html` 直接拉到的 JS（entry + 它 modulepreload 的共享 chunk）决定「打开面板」
// 要解析多少代码。这个数字曾经涨到 4.1 MB（未压缩）：聊天那套 Markdown 渲染
// （react-markdown + KaTeX + highlight.js，1.2 MB）、Studio、转码全挂在 main 的静态
// 依赖上，index.html 还会 modulepreload 那个共享 chunk。弱一点的笔记本在登录页就把
// CPU 跑满，风扇当场起飞——而用户根本还没点开任何功能。
//
// 现在重页面全部走 React.lazy（见 web/src/App.tsx 的 lazyNamed），首屏只剩外壳与落地页。
// 这道闸门守住成果：谁把重页面接回静态导入，构建就红，而不是等有人在旧笔记本上发现。
import { readFileSync, statSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const webRoot = dirname(dirname(fileURLToPath(import.meta.url)));
const dist = join(webRoot, "dist");

/** 首屏 JS 预算（KB，未压缩）。当前实测约 1170 KB，留约 20% 余量。 */
const BUDGET_KB = 1400;

const html = readFileSync(join(dist, "index.html"), "utf8");

/** entry 与 modulepreload 都是「立刻下载并解析」的，一样算进首屏。 */
const refs = new Set();
for (const match of html.matchAll(/<script[^>]+src="([^"]+\.js)"/g)) refs.add(match[1]);
for (const match of html.matchAll(/<link[^>]+rel="modulepreload"[^>]+href="([^"]+\.js)"/g)) {
  refs.add(match[1]);
}

if (refs.size === 0) {
  console.error("[first-load] dist/index.html 里没找到任何模块脚本——构建产物不对？");
  process.exit(1);
}

let total = 0;
const rows = [];
for (const ref of refs) {
  // 引用是绝对路径（/assets/x.js）；子路径部署时服务端会改写，磁盘上按 assets/ 找。
  const rel = ref.replace(/^\.?\//, "").replace(/^.*?(assets\/)/, "$1");
  let size = 0;
  try {
    size = statSync(join(dist, rel)).size;
  } catch {
    console.error(`[first-load] 读不到 ${rel}（index.html 引用了它）`);
    process.exit(1);
  }
  total += size;
  rows.push(`  ${rel}  ${(size / 1024).toFixed(0)} KB`);
}

const totalKb = total / 1024;
console.log(`[first-load] 首屏 JS ${totalKb.toFixed(0)} KB / 预算 ${BUDGET_KB} KB`);
for (const row of rows) console.log(row);

if (totalKb > BUDGET_KB) {
  console.error(
    `\n[first-load] 超出预算 ${(totalKb - BUDGET_KB).toFixed(0)} KB。\n`
      + "多半是某个重页面又被静态导入了：去 web/src/App.tsx 把它改成 lazyNamed(...)，\n"
      + "或者确认新加的依赖真的要在首屏用。确实要抬预算就改本文件的 BUDGET_KB，并在提交里说明。",
  );
  process.exit(1);
}
