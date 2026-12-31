import { defineConfig, type Plugin } from "vite";
import react from "@vitejs/plugin-react";
import { resolve } from "node:path";
import { normalizePath } from "vite";

// base 必须是绝对根路径：SPA 用 BrowserRouter、API/WS/静态资源也都是绝对根路径，
// 面板只挂在根下（HdslServer 的 contextPath 就是 "/"；README 里那个「剥前缀」指的是
// /i/{id}/* 反代到 dsh 实例时剥前缀，与面板自身无关）。
//
// 曾经用相对 base "./"，那会让深链接（如 /instances/xxx）把 ./assets/… 解析成
// /instances/assets/…，落到 SPA 兜底返回 text/html，模块脚本被浏览器拒绝执行 → 白屏。
// 手机端刷新页面、把某个实例的链接加到主屏幕都会踩到，所以改成绝对路径。
export default defineConfig({
  base: "/",
  plugins: [react(), piEntry(), piAgegr()],
  resolve: {
    alias: {
      "@agegr": resolve(__dirname, "src/pi/agegr"),
      "@": resolve(__dirname, "src/pi/desktop"),
      "@contract": resolve(__dirname, "src/pi/contract"),
      "@shared": resolve(__dirname, "src/pi/shared"),
    },
  },
  define: {
    "import.meta.env.VITE_APP_VERSION": JSON.stringify("0.8.0"),
    "import.meta.env.VITE_PI_VERSION": JSON.stringify("1.10.0"),
    "process.env.NEXT_PUBLIC_APP_VERSION": JSON.stringify("0.25.0"),
    "process.env.NEXT_PUBLIC_PI_VERSION": JSON.stringify("1.11.0"),
    "process.env.NODE_ENV": JSON.stringify(process.env.NODE_ENV ?? "production"),
  },
  build: {
    outDir: "dist",
    target: "es2020",
    rollupOptions: {
      input: {
        main: resolve(__dirname, "index.html"),
        pi: resolve(__dirname, "pi.html"),
      },
    },
    // 不要压缩输出：esbuild 的语法压缩会破坏 xterm 6.0.0 里
    // `return f=…, p=…; var f,p` 这种写法，使 DECRQM（CSI ? Ps $ p）抛
    // ReferenceError，xterm 的写入队列随即停摆——opencode 启动时会连发 6 个
    // DECRQM，整个终端画面因此永远空白。体积代价实测约 +70 KB gzip，换来
    // 供应商代码原样执行。
    minify: false,
  },
  server: {
    proxy: {
      "/api": {
        target: "http://127.0.0.1:3080",
        // 保留 Host 头原样透传（后端与 dsh 反代都依赖 Host）
        changeOrigin: false,
      },
      "/ws": {
        target: "http://127.0.0.1:3080",
        ws: true,
        changeOrigin: false,
      },
      // 正则 key（^ 开头）：只匹配 /i、/i/…，避免把 SPA 自身的 /instances 路由误代理
      "^/i($|/)": {
        target: "http://127.0.0.1:3080",
        ws: true,
        changeOrigin: false,
      },
    },
  },
});

/// `/pi/<instanceId>` is a client-side route of the standalone entry. The
/// production server serves pi.html for it (StaticServlet); the dev server has
/// no such fallback, so rewrite the request to the entry while the browser URL
/// keeps the instance id the app reads.
function piEntry(): Plugin {
  return {
    name: "hdsl-pi-entry",
    configureServer(server) {
      server.middlewares.use((req, _res, next) => {
        const url = req.url ?? "";
        if (/^\/pi(\/|$|\?)/.test(url) && !/\./.test(url.split("?")[0] ?? "")) {
          const query = url.includes("?") ? url.slice(url.indexOf("?")) : "";
          req.url = "/pi.html" + query;
        }
        next();
      });
    },
  };
}

/// agegr/pi-web vendored frontend (`src/pi/agegr/`):
/// - resolves its `@/` imports to `src/pi/agegr/` (desktop owns `@/`),
///   resolved via a separate `@agegr/` alias in `resolve.alias` because Rollup
///   applies alias before custom resolveId unless pre-plugin handles it.
/// - maps next/navigation, next/dynamic, next/image to small browser shims;
/// - prefixes string/template literals starting with `/api/` with the instance's
///   runtime proxy base (`window.__PI_AGEGR_API_PREFIX__`).
function piAgegr(): Plugin {
  const dir = normalizePath(resolve(__dirname, "src/pi/agegr")) + "/";
  const shims = normalizePath(resolve(__dirname, "src/pi/agegr-shims"));
  return {
    name: "hdsl-pi-agegr",
    enforce: "pre",
    resolveId(source, importer) {
      const imp = importer ? normalizePath(importer.split("?")[0]) : "";
      if (!imp.startsWith(dir)) return null;
      if (source.startsWith("@/")) {
        return resolve(__dirname, "src/pi/agegr", source.slice(2));
      }
      if (source === "next/navigation") return `${shims}/navigation.ts`;
      if (source === "next/dynamic") return `${shims}/dynamic.tsx`;
      if (source === "next/image") return `${shims}/image.tsx`;
      return null;
    },
    transform(code, id) {
      const clean = normalizePath(id.split("?")[0]);
      if (!clean.startsWith(dir)) return null;
      // Only rewrite icon asset prefixes; `/api/` and `/pi-agegr/` URLs are routed
      // (including basePath 子路径前缀) by the runtime bridge in `src/pi/agegr/mount.tsx`
      // so TypeScript union types like `"/api/a" | "/api/b"` stay untouched.
      const finalCode = code
        .replace(/(["'\`])\/icons\//g, "$1/pi-agegr/icons/")
        .replace(/(["'\`])\/provider-icons\.svg/g, "$1/pi-agegr/provider-icons.svg");
      return { code: finalCode, map: null };
    },
  };
}
