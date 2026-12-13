// 兼容底线守门脚本（browserslist 的 CSS 侧执行者，见 docs/compatibility.md）：
// 把 Firefox 115 不支持、Vite/esbuild 又不会转译的 CSS 特性挡在 CI。
// JS 语法侧由同命令里的 es-check 负责（package.json 的 compat 脚本）；
// 语法检查抓不到「语法合法但运行时 API 缺失」——JS API 黑名单补这一层
// （2026-11 审计：AbortSignal.timeout 击穿 Safari 15.6 底线，全站 API 不可用）。

import { readFileSync, readdirSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const assets = join(root, "dist/assets");
const failures = [];

const BLACKLIST = [
  [/:has\(/, ":has()（Firefox 121+）"],
  [/text-wrap\s*:/, "text-wrap（Firefox 121+）"],
  [/\[popover\]/, "[popover] 选择器（Firefox 125+）"],
];
for (const name of readdirSync(assets)) {
  if (!name.endsWith(".css")) continue;
  const css = readFileSync(join(assets, name), "utf8");
  for (const [re, label] of BLACKLIST) {
    if (re.test(css)) failures.push(`dist/assets/${name} 出现 ${label}`);
  }
}

// minify:false 保留标识符，可以直接匹配。URLSearchParams.size 这类成员表达式
// 打包后与 Map/Set.size 无法区分，正则抓不准——那一类靠审查（源头已修）。
const JS_BLACKLIST = [
  [/AbortSignal\.timeout/, "AbortSignal.timeout（Safari 16+，底线 15.6）"],
  // 这些没有 polyfill，出现即说明有人在代码或依赖里用了超出底线的 API。
  // Edge 88（Win8.1 最后一条 Chromium Edge）全都没有：它连 Object.hasOwn 都没有——
  // 那一个由 src/polyfills.ts 补上，所以不在本表里，见下面的专项检查。
  [/\.toSorted\(/, "Array.prototype.toSorted（Chrome 110+）"],
  [/\.toReversed\(/, "Array.prototype.toReversed（Chrome 110+）"],
  [/\.toSpliced\(/, "Array.prototype.toSpliced（Chrome 110+）"],
  [/Array\.fromAsync/, "Array.fromAsync（Chrome 121+）"],
  [/Object\.groupBy/, "Object.groupBy（Chrome 117+）"],
];
// 不查 `structuredClone`：uuid 一类依赖写的是 `typeof structuredClone === "function" ? … : 回退`，
// 命中它只会得到一条假警报（chat chunk 里就有一处这种守卫写法）。其他几条是"出现即调用"，
// 查到就该看一眼。
for (const name of readdirSync(assets)) {
  if (!name.endsWith(".js")) continue;
  const js = readFileSync(join(assets, name), "utf8");
  for (const [re, label] of JS_BLACKLIST) {
    if (re.test(js)) failures.push(`dist/assets/${name} 出现 ${label}`);
  }
}

// `Object.hasOwn` 是依赖在用的（react-markdown / lowlight），Chrome 93 才有；Edge 88 上
// 它会抛 "Object.hasOwn is not a function"，Studio 这类渲染 markdown 的页面直接白屏。
// src/polyfills.ts 是标准答案，但 import 一旦被删掉构建不会报错——所以在这里对齐：
// 产物里出现调用，就必须同时出现补丁的定义。
const scripts = readdirSync(assets).filter((name) => name.endsWith(".js"));
const allScripts = scripts.map((name) => readFileSync(join(assets, name), "utf8")).join("\n");
if (/Object\.hasOwn/.test(allScripts) && !/defineProperty\(Object,\s*[\"']hasOwn/.test(allScripts)) {
  failures.push(
    "产物里调用了 Object.hasOwn，但没有 src/polyfills.ts 的定义（Edge 88 会直接抛错）",
  );
}

if (failures.length) {
  console.error("兼容检查未通过：\n\n" + failures.join("\n\n"));
  process.exit(1);
}
console.log("compat-check: OK");
