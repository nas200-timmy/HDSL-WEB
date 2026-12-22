import { defineConfig } from "tsup";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

const packageJson = JSON.parse(readFileSync(new URL("./package.json", import.meta.url), "utf8")) as {
  dependencies?: Record<string, string>;
};
const expectedPiVersion = packageJson.dependencies?.["@earendil-works/pi-coding-agent"];
if (!expectedPiVersion || !/^\d+\.\d+\.\d+$/.test(expectedPiVersion)) {
  throw new Error("@earendil-works/pi-coding-agent must be an exact dependency");
}

export default defineConfig({
  entry: {
    "pi-host": "src/web/host-stdio.ts",
    "plugin-worker": "src/agent-host/plugin-worker.ts",
    "managed-process-worker": "src/agent-host/managed-process/worker.ts",
    "mcp-stdio-launcher": "src/agent-host/mcp/stdio-launcher.ts",
    "mcp-runtime-fixture": "src/agent-host/mcp/runtime-fixture.ts",
  },
  format: ["esm"],
  platform: "node",
  target: "node22",
  outDir: "out/host",
  clean: true,
  sourcemap: false,
  external: [
    "@earendil-works/pi-coding-agent",
    "@earendil-works/pi-ai",
    "@earendil-works/pi-agent-core",
    "@earendil-works/pi-tui",
    "@earendil-works/pi-mcp",
    "silk-wasm",
  ],
  noExternal: [
    "minimatch",
    "proper-lockfile",
    "rehype-sanitize",
    "remark-gfm",
    "remark-math",
    "semver",
    "tar",
    "typebox",
    "yaml",
    "yauzl",
  ],
  esbuildPlugins: [
    {
      name: "hdsl-panel-stubs",
      setup(build) {
        build.onResolve({ filter: /^@larksuiteoapi\/node-sdk$/ }, () => ({
          path: fileURLToPath(new URL("./src/web/stubs/lark-sdk.ts", import.meta.url)),
        }));
      },
    },
  ],
  splitting: true,
  treeshake: true,
  define: {
    "process.env.PI_DESKTOP_EXPECTED_PI_VERSION": JSON.stringify(expectedPiVersion),
  },
  banner: {
    js: 'import { createRequire as __hdslCreateRequire } from "node:module";\nconst require = __hdslCreateRequire(import.meta.url);',
  },
  outExtension() {
    return { js: ".mjs" };
  },
});
