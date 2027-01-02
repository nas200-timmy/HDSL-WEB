// 面板构建脚本：vite build（es2020 补丁）→ 预压缩 dist → esbuild 单文件后端
// → out/host/{server/codex-web-host.mjs, dist/**, manifest.json}。
//
// 目录契约：后端用 `path.resolve(dirname(fileURLToPath(import.meta.url)), "..")`
// 找 root 再拼 `root/dist`，所以 bundle 必须在 out/host/server/ 下、dist 在
// out/host/dist/ 下。Java 侧（CodexWebRuntime）按 manifest.json 的 files
// 清单把整棵树物化到实例目录。
import { build } from "esbuild";
import { execFileSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, "..");
const outDir = path.join(root, "out/host");

const run = (command, args) =>
  execFileSync(command, args, { cwd: root, stdio: "inherit", env: process.env });
// 直接交给当前 node 跑 vite.js，不经过 node_modules/.bin/vite(.cmd)：
// Node 20.12+/22 的安全加固禁止不带 shell 直起 .cmd（Windows 打包时 spawnSync EINVAL）。
// 1. 前端（vite.config.ts 里已带 target: "es2020" 的 Win7 底线补丁）。
run(process.execPath, [path.join(root, "node_modules", "vite", "bin", "vite.js"), "build"]);
// 2. 预压缩 dist（上游 scripts/compress.mjs，产出 .gz/.br）。
run(process.execPath, [path.join(root, "scripts/compress.mjs")]);

// 3. 后端打成单文件。sharp（缩略图）与 vite（--dev）都是运行时懒加载，保持 external。
fs.rmSync(outDir, { recursive: true, force: true });
fs.mkdirSync(path.join(outDir, "server"), { recursive: true });
await build({
  entryPoints: [path.join(root, "server/index.ts")],
  bundle: true,
  platform: "node",
  format: "esm",
  target: "node22",
  outfile: path.join(outDir, "server/codex-web-host.mjs"),
  external: ["sharp", "vite"],
  banner: {
    js: "import { createRequire } from 'node:module'; const require = createRequire(import.meta.url);",
  },
  minify: false,
  sourcemap: false,
  legalComments: "eof",
});

// 4. dist 整树复制（含预压缩产物）。
fs.cpSync(path.join(root, "dist"), path.join(outDir, "dist"), { recursive: true });
fs.copyFileSync(path.join(root, "LICENSE"), path.join(outDir, "LICENSE"));

// 5. manifest：files 是整棵树的相对路径（正斜杠、排序），revision 是全部
// 内容拼起来的 sha256 —— Java 侧按它决定要不要重新物化。
const files = [];
const walk = (dir, prefix) => {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true }).sort((a, b) =>
    a.name.localeCompare(b.name),
  )) {
    const full = path.join(dir, entry.name);
    const rel = prefix ? `${prefix}/${entry.name}` : entry.name;
    if (entry.isDirectory()) walk(full, rel);
    else if (entry.isFile()) files.push(rel);
  }
};
walk(outDir, "");
const hash = crypto.createHash("sha256");
for (const rel of files) hash.update(fs.readFileSync(path.join(outDir, rel)));
const manifest = {
  revision: "codex-web-" + hash.digest("hex").slice(0, 16),
  upstream: "hipldz/codex-webui-lite",
  upstreamCommit: "832de09684d96cbf12bdc28f8099e711f7f10b3d",
  files,
};
fs.writeFileSync(path.join(outDir, "manifest.json"), JSON.stringify(manifest, null, 2) + "\n");
console.log(`Built codex-web-host (${files.length} files, revision ${manifest.revision})`);
