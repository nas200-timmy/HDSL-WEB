// Copies the launcher's static image assets (wallpapers, brand and instance
// icons) from src/main/resources/assets/img into web/public/assets-img so
// they ship inside dist — the jar's /api/wallpapers answers reference these
// files by relative URL, and the Dockerfile asserts the wallpapers exist in
// dist. Runs as the `prebuild` npm hook; a missing source directory is not
// fatal (the SPA still builds, only the built-in wallpapers would 404).
import { cpSync, existsSync, mkdirSync } from "node:fs";
import { fileURLToPath } from "node:url";
import path from "node:path";

const webRoot = path.dirname(path.dirname(fileURLToPath(import.meta.url)));
const source = path.join(webRoot, "..", "src", "main", "resources", "assets", "img");
const target = path.join(webRoot, "public", "assets-img");

if (!existsSync(source)) {
  console.warn(`[sync-assets] source missing (${source}); skipping`);
  process.exit(0);
}

mkdirSync(target, { recursive: true });
cpSync(source, target, { recursive: true });
console.log(`[sync-assets] ${source} -> ${target}`);
