import { createHash } from "node:crypto";
import { readdirSync, readFileSync, writeFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const outDir = path.join(root, "out", "host");
const pkg = JSON.parse(readFileSync(path.join(root, "package.json"), "utf8"));
const piVersion = pkg.dependencies?.["@earendil-works/pi-coding-agent"];
if (!piVersion) throw new Error("package.json is missing @earendil-works/pi-coding-agent");

const names = readdirSync(outDir)
  .filter((name) => name.endsWith(".mjs"))
  .sort();
if (!names.includes("pi-host.mjs")) {
  throw new Error("out/host/pi-host.mjs is missing; run tsup first");
}

const hash = createHash("sha256");
for (const name of names) hash.update(readFileSync(path.join(outDir, name)));
const revision = hash.digest("hex").slice(0, 16);

writeFileSync(
  path.join(outDir, "manifest.json"),
  `${JSON.stringify({ revision, piVersion, files: names }, null, 2)}\n`,
);
console.log(`pi-host manifest: revision=${revision} pi=${piVersion} files=${names.length}`);
