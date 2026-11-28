import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// The panel is served at the mount point itself, so every runtime path is
// root-absolute. In development the API and WebSocket gateway are proxied to
// a locally running hdsl-web process.
const target = process.env.HDSL_DEV_BACKEND ?? "http://127.0.0.1:3080";

export default defineConfig({
  base: "/",
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      "/api": { target, changeOrigin: false },
      "^/i/": { target, changeOrigin: false },
      "/ws": { target, ws: true, changeOrigin: false },
      "/plain": { target, changeOrigin: false },
      "^/assets-img/": { target, changeOrigin: false },
    },
  },
  build: {
    target: "es2020",
    outDir: "dist",
    sourcemap: false,
  },
});
