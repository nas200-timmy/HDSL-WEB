import { defineConfig } from "vite";
import vue from "@vitejs/plugin-vue";

// The jar's StaticServlet serves this build from the classpath and rewrites
// root-absolute asset URLs at serve time for subpath mounts, so the build
// keeps Vite's default root-absolute references.
export default defineConfig({
  plugins: [vue()],
  build: {
    target: "es2020",
    chunkSizeWarningLimit: 1200,
  },
});
