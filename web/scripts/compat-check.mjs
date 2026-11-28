// Compatibility gate (docs/compatibility.md baseline: Firefox 115 ESR —
// the last line for Windows 7/8.1). Two checks over the *built* output:
//
// 1. JS: every bundle must re-parse with esbuild at target es2020. Anything
//    newer (top-level await in a non-module context is fine, but e.g. class
//    static blocks, `Array.prototype.findLast` are syntax/API concerns the
//    transform or the grep below catches) fails the build.
// 2. CSS: a blacklist of features the baseline does not have.
//
// This script is deliberately dependency-light: esbuild is already a
// devDependency for the SSR bundle.
import { build } from "esbuild";
import { readdirSync, readFileSync, existsSync } from "node:fs";
import { fileURLToPath } from "node:url";
import path from "node:path";

const webRoot = path.dirname(path.dirname(fileURLToPath(import.meta.url)));
const dist = path.join(webRoot, "dist");

if (!existsSync(dist)) {
  console.error("compat-check: dist/ not found — run `npm run build` first");
  process.exit(1);
}

const assets = readdirSync(path.join(dist, "assets"));
let failures = 0;

// 1. JS at es2020
const jsFiles = assets.filter((name) => name.endsWith(".js"));
for (const file of jsFiles) {
  const full = path.join(dist, "assets", file);
  try {
    await build({
      entryPoints: [full],
      write: false,
      bundle: false,
      target: "es2020",
      format: "esm",
      logLevel: "silent",
    });
    console.log(`js   ok    ${file}`);
  } catch (error) {
    failures++;
    console.error(`js   FAIL  ${file}: ${error.message}`);
  }
}

// 2. CSS blacklist
const CSS_BLACKLIST = [
  [/:has\(/, ":has() selector (Firefox 121+)"],
  [/text-wrap\s*:/, "text-wrap (Firefox 121+)"],
  [/@property\b/, "@property (Firefox 128+)"],
  [/@scope\b/, "@scope (Firefox 128+)"],
  [/anchor-name\s*:/, "anchor positioning (not in baseline)"],
  [/view-timeline|animation-timeline\s*:/, "scroll-driven animations (Firefox 130+)"],
];
const cssFiles = assets.filter((name) => name.endsWith(".css"));
for (const file of cssFiles) {
  const text = readFileSync(path.join(dist, "assets", file), "utf8");
  let hit = false;
  for (const [pattern, label] of CSS_BLACKLIST) {
    if (pattern.test(text)) {
      failures++;
      hit = true;
      console.error(`css  FAIL  ${file}: ${label}`);
    }
  }
  if (!hit) console.log(`css  ok    ${file}`);
}

// 3. index.html must not pull in module features the gate script cannot
//    guard (it is the boot path for old browsers via the inline capability
//    check — that script itself must stay ES5).
const indexHtml = readFileSync(path.join(dist, "index.html"), "utf8");
const inline = indexHtml.match(/<script>([\s\S]*?)<\/script>/g) ?? [];
for (const block of inline) {
  const body = block.replace(/<\/?script>/g, "");
  if (/=>|\blet\b|\bconst\b|`/.test(body)) {
    failures++;
    console.error("html FAIL  inline gate script must stay ES5 (no arrows/let/const/templates)");
  } else {
    console.log("html ok    inline gate script is ES5");
  }
}

if (failures > 0) {
  console.error(`compat-check: ${failures} failure(s)`);
  process.exit(1);
}
console.log("compat-check: baseline holds");
