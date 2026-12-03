import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// base './': the SPA is served under an arbitrary mount point (the panel's
// /i/<id>/ included) and only ever uses relative URLs — docs/studio.md §0.
export default defineConfig({
  base: "./",
  plugins: [react()],
  build: {
    outDir: "dist",
    assetsDir: "assets",
    target: "es2020",
  },
  server: {
    port: 5180,
    proxy: {
      "/api": {
        target: "http://localhost:3080",
        changeOrigin: false,
      },
    },
  },
});
