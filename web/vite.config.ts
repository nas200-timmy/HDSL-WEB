import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// The panel is mounted at the root (HdslServer's context path is `/`); a
// relative base breaks deep links like /instances/<id> on refresh.
const DEV_TARGET = process.env.HDSL_DEV_TARGET || "http://127.0.0.1:3080";

export default defineConfig({
  base: "/",
  plugins: [react()],
  build: {
    outDir: "dist",
    target: "es2020",
  },
  server: {
    proxy: {
      "/api": DEV_TARGET,
      "/i": DEV_TARGET,
      "/plain": DEV_TARGET,
      "/ws": { target: DEV_TARGET, ws: true },
    },
  },
});
