import { build } from "esbuild";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, "..");
const outDir = path.join(root, "out/host");

fs.rmSync(outDir, { recursive: true, force: true });
fs.mkdirSync(outDir, { recursive: true });

await build({
  entryPoints: [path.join(root, "src/host-server.ts")],
  bundle: true,
  platform: "node",
  format: "esm",
  target: "node22",
  outfile: path.join(outDir, "pi-agegr-host.mjs"),
  external: ["@earendil-works/*", "node-pty"],
  alias: {
    "next/server": path.join(root, "shim/next-server.ts"),
  },
  tsconfig: path.join(root, "tsconfig.host.json"),
  banner: {
    js: "import { createRequire } from 'node:module'; const require = createRequire(import.meta.url);",
  },
  minify: false,
  sourcemap: false,
  legalComments: "eof",
});

fs.copyFileSync(path.join(root, "LICENSE.agegr"), path.join(outDir, "LICENSE.agegr"));
const pkg = JSON.parse(fs.readFileSync(path.join(root, "package.json"), "utf8"));
const files = fs.readdirSync(outDir).sort();
const hostBytes = fs.readFileSync(path.join(outDir, "pi-agegr-host.mjs"));
const contentHash = crypto.createHash("sha256").update(hostBytes).digest("hex").slice(0, 12);
const manifest = {
  revision: "agegr-" + pkg.version + "-" + contentHash,
  piVersion: pkg.dependencies["@earendil-works/pi-coding-agent"],
  upstream: "agegr/pi-web",
  upstreamVersion: pkg.version,
  files,
};
fs.writeFileSync(path.join(outDir, "manifest.json"), JSON.stringify(manifest, null, 2) + "\n");
console.log("Built pi-agegr-host.mjs and manifest.json");
