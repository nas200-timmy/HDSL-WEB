#!/usr/bin/env node
// 首屏 JS 预算闸门。
//
// `index.html` 直接拉到的 JS（entry + 它 modulepreload 的共享 chunk）决定「打开面板」
// 要解析多少代码。这道闸门现在守的是**别失控**，不是「必须拆分」。
//
// 历史（别再走一遍）：曾经把聊天/Studio/转码等 19 个页面改成 React.lazy，首屏从
// 4.1 MB 降到 1.17 MB。但用户的实际体验是**切页要么转圈、要么地址栏变了页面不动**
// （后者是 v7_startTransition 的副作用），比多等一次加载难受得多，于是整段回退了。
// 结论：这个面板是内网/本机服务，首屏多几百 KB 的代价远小于切页卡顿的代价。
// 要再提拆分，先拿出「切页零感知」的方案，别只看首屏数字。
//
// 预算按当前实测（约 4.0 MB）留 ~13% 余量。超了通常意味着有人把一个大依赖塞进了
// 首屏路径（比如把 markdown/KaTeX 那套引到了非聊天页面）——那时该看的是 import 链，
// 而不是抬预算。
import { readFileSync, statSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const webRoot = dirname(dirname(fileURLToPath(import.meta.url)));
const dist = join(webRoot, "dist");

/** 首屏 JS 预算（KB，未压缩）。当前实测约 4650 KB（插件列表行图标与标题），预算上限 4660 KB。 */
const BUDGET_KB = 4660;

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
      + "先看是谁进了首屏：大依赖（markdown / KaTeX / highlight.js / xterm）只该被真正\n"
      + "用到它的那条路径静态引入。确认是合理增长再抬 BUDGET_KB，并在提交里说明。",
  );
  process.exit(1);
}
