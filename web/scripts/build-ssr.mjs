// Bundles scripts/render-markdown.mjs into dist-ssr/render-markdown.cjs —
// the CommonJS bundle MarkdownSsr (org.jackhuang.hmcl.web.plain) copies into
// the jar and runs with Node to render chat markdown for the legacy surface.
// Contract: one JSON object on stdin ({"content": "...", "sources": [...]?}),
// the rendered HTML fragment on stdout, non-zero exit on failure.
import { build } from "esbuild";
import { fileURLToPath } from "node:url";
import path from "node:path";

const root = path.dirname(path.dirname(fileURLToPath(import.meta.url)));

await build({
  entryPoints: [path.join(root, "scripts", "render-markdown.mjs")],
  outfile: path.join(root, "dist-ssr", "render-markdown.cjs"),
  bundle: true,
  platform: "node",
  format: "cjs",
  target: "node18",
  minify: false,
  sourcemap: false,
  define: { "process.env.NODE_ENV": '"production"' },
});

console.log("dist-ssr/render-markdown.cjs written");
