import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

export default defineConfig({
  base: "./",
  plugins: [react()],
  build: {
    outDir: "dist",
    emptyOutDir: true,
    // 面板补丁：Win7 浏览器底线（Chrome 109 / FF 115），产物必须过 es-check es2020。
    target: "es2020",
    rollupOptions: {
      output: {
        // Cache the runtime and Markdown dependencies independently of app changes.
        manualChunks: {
          "react-vendor": ["react", "react-dom/client", "react/jsx-runtime"],
          markdown: ["react-markdown", "remark-gfm"],
        },
      },
    },
  },
});
