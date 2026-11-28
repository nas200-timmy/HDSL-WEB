import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import { fileURLToPath, URL } from "node:url";

// The panel SPA. The production build is synced into src/main/resources/web by
// Gradle (syncWebDist) and served by StaticServlet, which injects <base href>
// and window.__HDSL_BASE__ for subpath mounts — so asset URLs stay root-absolute
// (default base "/") and runtime paths are resolved through the base at serve
// time. The dev server proxies the data planes to a locally running panel.
const devTarget = process.env.HDSL_DEV_TARGET ?? "http://127.0.0.1:3080";

export default defineConfig({
  plugins: [react()],
  resolve: {
    alias: {
      "@": fileURLToPath(new URL("./src", import.meta.url)),
    },
  },
  // Root-absolute asset refs (vite default base "/"): StaticServlet rewrites
  // every \"=/assets…\" occurrence with the base path for subpath mounts, and
  // injects <base href> + window.__HDSL_BASE__ for the runtime paths.
  build: {
    target: "es2020",
    outDir: "dist",
    emptyOutDir: true,
    chunkSizeWarningLimit: 1600,
  },
  server: {
    port: 5173,
    proxy: {
      "/api": { target: devTarget, changeOrigin: true },
      "/plain": { target: devTarget, changeOrigin: true },
      "/i": {
        target: devTarget,
        changeOrigin: true,
        ws: true,
      },
      "/ws": {
        target: devTarget,
        changeOrigin: true,
        ws: true,
      },
    },
  },
});
