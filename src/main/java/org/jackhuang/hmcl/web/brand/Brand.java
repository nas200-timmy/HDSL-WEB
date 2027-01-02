/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.jackhuang.hmcl.web.brand;

import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.Map;

/// The third-party tool categories the panel can install and serve, beyond the
/// dsh and ZCode ones.
///
/// Each value is a static description of one upstream tool — what the panel
/// installs (an npm package or a git repository), what it launches, and how
/// that process announces its port. Behavioural differences (launch flags,
/// port strategy, readiness line) live in [BrandRuntime] and switch on this
/// enum; everything here is data.
///
/// These tools are **third-party**: the panel only installs, launches and
/// reverse-proxies them. Their functionality, security and billing belong to
/// their respective vendors.
@NotNullByDefault
public enum Brand {
    /// Kimi Code (Moonshot AI): `kimi web` serves its own web UI on a
    /// loopback port; `--port 0` yields an ephemeral port announced on stdout.
    /// 它的客户端按 `location.pathname` 路由（2.7.0 的 `/sessions/<id>`：
    /// 读是 `xxx(window.location.pathname)`，写是 `history.pushState`），所以
    /// 除了通用改写，还需要 OPENCODE 那套 router shim：读处剥挂载、写处补挂载，
    /// 否则点一下会话就跳到面板根路径 `/sessions/<id>`，`/i/<id>/` 整个不显示。
    KIMI("kimi", Source.NPM, "@moonshot-ai/kimi-code", "kimi", true),

    /// OpenCode: `opencode web` serves its own web UI; `--port 0` is NOT
    /// honoured (it falls back to 4096), so the panel pre-allocates a port.
    /// Its client **routes by `location.pathname`** (verified in its bundle
    /// and by serving it under any subpath: the shell renders, the content
    /// stays blank). Mounted like everything else, such a client needs the
    /// router shim that reads the mount away from the paths it routes by and
    /// puts it back on the addresses it writes — see [needsRouterShim].
    OPENCODE("opencode", Source.NPM, "opencode-ai", "opencode", true),

    /// Claude Web (ypyik0669/claude-web, MIT): a community workbench around
    /// the Claude Code CLI — and, through its bundled engine and provider
    /// system, around relay APIs. **Not** Anthropic's hosted "Claude Code on
    /// the web", which is a SaaS and cannot be self-hosted.
    ///
    /// Distributed as git tags, not an npm package. The panel reads them over
    /// the **GitHub REST API** and installs by downloading the tag's source
    /// zip — deliberately not the git protocol: on this deployment's network
    /// `github.com:443`'s git transport is cut mid-handshake (measured:
    /// `expected flush after ref listing`, GnuTLS resets, 130 s connect
    /// timeouts), while `api.github.com` and `codeload.github.com` answer in
    /// well under two seconds. Over HTTPS the whole source is a plain,
    /// retryable download — and the panel needs no `git` at all.
    ///
    /// The server is plain Node (`tsx server/src/index.ts`), honours a `PORT`
    /// environment variable, defaults to `127.0.0.1`, and prints `listening on
    /// http://127.0.0.1:<port>` — all verified in its source. Its web client
    /// builds with relative asset URLs (`base: './'`, chosen upstream so a
    /// phone shell can run the same build below a folder), talks to the server
    /// over a single WebSocket at `/ws`, and routes nothing by pathname, so a
    /// subpath mount under `/i/<id>/` works with the standard brand shim — no
    /// router shim.
    CLAUDE_WEB("claude-web", Source.GITHUB, "https://github.com/ypyik0669/claude-web", "v", false),

    /// Octop (TencentCloud/Octop, MIT): a self-hosted multi-user AI assistant
    /// whose dashboard is a Python/FastAPI server plus a React SPA.
    ///
    /// Its releases are **portable archives**, not a source checkout: each tag
    /// publishes `Octop-portable-<plat>-<version>.zip`, which already contains
    /// CPython 3.12, every Python dependency and the dashboard. The panel
    /// installs that archive and replaces only the dashboard directory with the
    /// patched build (`octop-dashboard-<version>.zip`), because Octop's own
    /// dashboard is built for `/` while an instance lives under `/i/<token>/`.
    ///
    /// The instance id is an opaque token (the same construction every brand
    /// uses), so several Octop servers can coexist without sharing storage
    /// keys; the patched dashboard namespaces `auth_token` by its mount.
    OCTOP("octop", Source.GITHUB_RELEASE, "https://github.com/TencentCloud/Octop", "v", false),

    /// Hermes Agent (Nous Research, MIT): a Python agent with its own web
    /// dashboard and an OpenAI-compatible gateway.
    ///
    /// Installed from the tag's source zip. Its packaging is deliberately not
    /// pip: `setup.py` raises for wheel/sdist builds outside a Nix build
    /// (editable installs are exempt, which is what `uv sync` does). Python
    /// 3.14 and the two front-end products come from the version's own
    /// `pm/lock.json` and the panel's Node; `hermes_cli/web_dist/index.html` is
    /// the marker.
    ///
    /// Two processes, one wrapper: `hermes gateway run` (the OpenAI-compatible
    /// API and the agent runtime) and `hermes dashboard` (the SPA the browser
    /// talks to). The dashboard is prefix-aware — it reads
    /// `X-Forwarded-Prefix` — so the proxy hands it the mount and stops
    /// rewriting its pages; see [#serverSidePrefix].
    HERMES("hermes", Source.GITHUB, "https://github.com/NousResearch/hermes-agent", "v", false),

    /// PI WEB (the Chinese-localization fork of pi-web, MIT): a browser
    /// control plane for the Pi Coding Agent, shipped as an npm package.
    ///
    /// **A release is a pair, not a package.** The web app reuses the host Pi
    /// SDK (`@earendil-works/pi-coding-agent`), and the Pi TUI in the same
    /// release is that same SDK's `pi` binary. The installer therefore adds
    /// both at once, and [#pairedSdkVersion] is the one table that says which
    /// Pi a given pi-web build may run on. Only pairs listed there are offered
    /// — see [#isVerifiedPair] — because a pi-web release outside its peer
    /// range loses the version-specific adapters it was built against.
    ///
    /// **Two processes, one wrapper**: `pi-web-sessiond` (sessions and tools)
    /// and `pi-web-server` (the web/API gateway). The web process connects to
    /// the daemon over a unix socket and deliberately does not start it; the
    /// generated wrapper starts the daemon first, waits for the socket, then
    /// execs the web process.
    ///
    /// **The client is deployment-relative**: Vite is built with `base: "./"`,
    /// every request is resolved once against `document.baseURI`, and routes
    /// live in the query string. A subpath mount therefore needs no HTML, shim
    /// or router patch — see [#relativeClient].
    PI_WEB("pi-web", Source.NPM, "@earendil-works/pi-coding-agent", "pi", false),

    /// Qwen Code (Alibaba, npm package `@qwen-code/qwen-code`): a terminal
    /// coding agent with a full-screen TUI. It also has a daemon mode
    /// (`qwen serve`) that serves a Web Shell, but the panel treats it as a
    /// **TUI brand**: the instance runs `qwen` in a PTY and has no web process,
    /// no port and no `/i/<id>/` mount.
    QWEN("qwen", Source.NPM, "@qwen-code/qwen-code", "qwen", false),

    /// MiMo Code (Xiaomi, npm package `@mimo-ai/cli`): an OpenCode-derived
    /// terminal agent. The published package is a small launcher that
    /// downloads the platform binary on install/first run. Its `web` command
    /// and embedded web UI are disabled upstream, so this is a TUI-only brand.
    MIMO("mimo", Source.NPM, "@mimo-ai/cli", "mimo", false),

    /// MiniMax Code (npm package `@minimax-ai/code`): a standalone TUI with
    /// managed accounts, BYOK models, plugins and ACP. The public source has
    /// no HTTP/web UI, so this is a TUI-only brand.
    MINIMAX("minimax", Source.NPM, "@minimax-ai/code", "mcode", false),

    /// Grok Build (xAI, Apache-2.0): a Rust coding agent shipped as an npm
    /// launcher (`@xai-official/grok`) whose `postinstall` (or first run)
    /// decompresses the platform binary into `$GROK_HOME/bin` — `~/.grok/bin`
    /// by default. It has a full-screen TUI and an ACP server
    /// (`grok agent serve`), but **no web UI the panel could mount**, so this
    /// is a TUI brand: the instance runs `grok` in a PTY, with no port and no
    /// `/i/<id>/` mount.
    GROK("grok", Source.NPM, "@xai-official/grok", "grok", false),

    /// Codex (OpenAI, Apache-2.0): a Rust coding agent whose npm package
    /// `@openai/codex` ships a musl-static native binary per platform through
    /// optionalDependencies. Two shapes, one installation:
    ///
    /// - **TUI**: the native `codex` binary in a PTY, with `CODEX_HOME` pinned
    ///   to the instance home (it must live under the instance volume — Codex
    ///   refuses a `CODEX_HOME` below `/tmp`).
    /// - **Web 工作台**: the panel-bundled codex-webui-lite host (MIT,
    ///   `hipldz/codex-webui-lite`, see the `/codex-web/host/` jar resources and
    ///   [org.jackhuang.hmcl.web.codex.CodexWebRuntime]), a plain
    ///   `node:http` server that spawns one `codex app-server --stdio` per
    ///   instance. Its SPA is built with `base: "./"`, routes in the query
    ///   string and derives the API prefix from `location.pathname`, so a
    ///   subpath mount needs no rewrite — [relativeClient]. The one absolute
    ///   prefix it reports (`meta.basePath`) is handed to it at launch as
    ///   `CODEX_WEB_PUBLIC_BASE_PATH`, because the proxy strips the mount.
    ///
    /// 容器里没有可用的 bubblewrap（非特权 user namespace 被 seccomp 拦住），
    /// 所以实例的 `config.toml` 由面板首次写入 `sandbox_mode =
    /// "danger-full-access"` + `approval_policy = "on-request"`：普通命令不再
    /// 走沙箱（不会因 bwrap 失败），需要提权的命令仍然弹审批。已存在的配置
    /// 永不覆盖——见 [org.jackhuang.hmcl.web.codex.CodexSource]。
    CODEX("codex", Source.NPM, "@openai/codex", "codex", false),

    /// HDSL Studio: the panel's own AI 美术生产台——与 Kimi Code、ComfyUI 一样
    /// 的「网页型实例」，但 jar 直接打进面板 jar（docs/studio.md §12.1 的
    /// 「面板自带」分发形态）。安装 = 从内嵌资源解出 `studio.jar` 到
    /// `releases/<version>/`；启动 = `java -jar studio.jar --port <p> --data <dir>
    /// --mode managed --launch-token <t>`。它的 SPA 全相对路径 + hash 路由，
    /// 代理**不做任何改写**（见 [relativeClient]）。
    STUDIO("studio", Source.EMBEDDED, "hdsl-studio", "studio.jar", false),

    /// ComfyUI (comfyanonymous/ComfyUI, GPL-3.0): a node-based image
    /// generation workbench served by its own Python server.
    ///
    /// Installed from the tag's source zip into `app/` beside a uv-built
    /// Python 3.12 venv — cp312 is the line whose CPU torch wheels are
    /// complete. The client is class A: it derives every request from
    /// `location.pathname`, so the standard mount needs no page rewrite and
    /// no patch artifact. `main.py --cpu --listen 127.0.0.1 --port <port>`
    /// is the whole launch; `--base-directory` keeps models and outputs under
    /// the instance's data directory.
    COMFY("comfy", Source.GITHUB, "https://github.com/comfyanonymous/ComfyUI", "v", false),

    /// Infinite Canvas (basketikun/infinite-canvas, MIT): an infinite-canvas
    /// workbench for AI image creation — canvas orchestration, image/video
    /// generation, reference editing and a prompt library, all stored in the
    /// instance's data directory.
    ///
    /// Installed from npm and launched as `infinite-canvas serve --data-dir
    /// <home>/data --port <p>`; the port flag is mandatory (1-65535, no
    /// ephemeral mode), so the panel pre-allocates. The server binds
    /// 127.0.0.1 **hardcoded** (`packages/server/src/index.ts`) and has no
    /// login of its own — upstream's "never expose it" warning is exactly the
    /// posture the panel already provides: loopback process behind the
    /// session-gated `/i/<id>/` mount. Readiness is its stdout line
    /// `打开地址：http://127.0.0.1:<port>`.
    ///
    /// The CLI UI routes with `createBrowserRouter` (pathname routing) and
    /// Vite builds with `base: "/"`, so a subpath mount needs the same
    /// generic rewrite plus router shim as Kimi — see [needsRouterShim].
    INFINITE_CANVAS("infinite-canvas", Source.NPM, "@basketikun/infinite-canvas", "infinite-canvas", true),

    /// MoeKoe Music (MoeKoeMusic/MoeKoeMusic, GPL-2.0-only): a third-party
    /// Kugou web player the panel adopts as its music front-end, extended by
    /// a first-party patch so it also plays the panel's media root (NAS
    /// music) instead of only the browser's File System Access API.
    ///
    /// Installed from the tag's source zip: the installer drops the Electron
    /// halves, applies the patch overlay carried in the panel jar
    /// (`/moekoe/` resources: a replacement `docker/app.js` gaining `PORT` /
    /// `MOEKOE_API_PORT` / `MEDIA_ROOT` plus `/library/*` endpoints, and a
    /// Node patch script that adds the NAS source to the local-music view),
    /// then builds the web app with a **relative** API base (`api`, not
    /// `/api`) so every request stays inside the `/i/<id>/` mount.
    ///
    /// Two ports, one process: the Express server (panel-allocated) and the
    /// embedded kugoumusicapi service (a second allocated port, handed over
    /// as `MOEKOE_API_PORT`). The client is hash-routed with `base: ''`
    /// assets, so with the relative API base it is [relativeClient] — the
    /// proxy does not rewrite a byte.
    MOEKOE("moekoe", Source.GITHUB, "https://github.com/MoeKoeMusic/MoeKoeMusic", "v", false);

    /// Where a brand's releases come from: an npm registry package, a GitHub
    /// repository's release tags (source zip over HTTPS, no git), a GitHub
    /// release's prebuilt portable archive, or the panel jar itself (embedded).
    public enum Source {
        NPM,
        GITHUB,
        GITHUB_RELEASE,
        /// Studio：面板构建时打进来的资源（docs/studio.md §12.1 面板自带），
        /// 零下载、零网络，离线环境开箱即用。
        EMBEDDED
    }

    /// What the brand runs on. `Brand` used to mean "an npm package or a
    /// GitHub product"; the image instances brought Python and a pinned
    /// Node major along, so the installer and the runtime pick their
    /// toolchain from this instead of assuming Node.
    public enum Runtime {
        /// Every existing brand: an npm package or a prebuilt Node product.
        NODE,
        /// ComfyUI: a uv-built venv with its own interpreter.
        PYTHON
    }

    /// The user-facing classification of a brand. The panel groups instance
    /// lists, the new-instance page and brand tabs by this instead of keeping a
    /// separate id whitelist in every view.
    ///
    /// [TUI] 是纯终端品牌；[WORKBENCH] 是面板或社区补网页工作台的编码品牌
    /// （Codex、MiniMax Code、PI WEB，仍保留各自终端入口）；[BRAND] 放上游自带
    /// 网页的品牌；[MEDIA_ART] 是媒体 / 艺术生产组。分类只决定导航分组，运行时
    /// 入口形态仍由 [Kind] 决定。
    public enum Category {
        /// 常规网页品牌（Kimi Code / OpenCode / Claude Web / Octop / Hermes / PI WEB）。
        BRAND("brand", "Brand"),
        /// 纯终端品牌（Qwen Code / MiMo Code / Grok Build）。
        TUI("tui", "TUI"),
        /// 工作台实例：上游开放 CLI/TUI，网页工作台由面板或社区适配提供。
        WORKBENCH("workbench", "Workbench"),
        /// 媒体 / 艺术实例：HDSL Studio 与 ComfyUI，负责 AI 生图、生视频与美术生产。
        MEDIA_ART("media-art", "Media / Art");

        private final String id;
        private final String label;

        Category(String id, String label) {
            this.id = id;
            this.label = label;
        }

        /// The stable category id used by the REST API and the web client.
        public String id() {
            return id;
        }

        /// The English category name (`Media / Art`); the Chinese UI keeps its
        /// own i18n string, which is a sentence rather than a bare label.
        public String label() {
            return label;
        }
    }

    /// The shape of a brand's instance, which decides what the panel offers:
    /// a web process behind `/i/<id>/`, a terminal only, or both.
    public enum Kind {
        /// The instance runs the brand's web server; the terminal is optional.
        WEB,
        /// The instance is a PTY running the brand's TUI. There is no web
        /// process, no port and no mount.
        TUI,
        /// The instance can be created either way (PI WEB today).
        HYBRID
    }

    private final String id;
    private final Source source;
    private final String locator;
    private final String aux;
    private final boolean needsRouterShim;

    /// The Pi SDK package a PI WEB release runs on.
    public static final String PI_SDK_PACKAGE = "@earendil-works/pi-coding-agent";

    /// The optional legacy pi-web gateway, bundled on full installs as the
    /// escape hatch. Its peer range lags behind the official SDK, so full
    /// installs relax strict peer checking.
    public static final String PI_LEGACY_WEB_PACKAGE = "@chainingintention/pi-web-cn";
    public static final String PI_LEGACY_WEB_LATEST = "2.202611.11";

    /// The first Hermes release that pins Node 26.
    ///
    /// 0.22.5's `engines.node` was `^22.22.0 || ^24.11.0 || >=26.0.0`; 0.22.6
    /// tightened it to `>=26`, and the repository's `.npmrc` sets
    /// `engine-strict=true`, so `npm ci` **fails** on Node 22/24 instead of
    /// warning. The panel can say so before a four-minute source download.
    public static final String HERMES_NODE_26_FROM = "0.22.6";

    /// The verified pi-web ↔ Pi SDK pairs.
    ///
    /// A pair is a contract, not a preference: PI WEB's peer range covers
    /// several Pi majors, and code paths keyed on the SDK's own `VERSION`
    /// (management MCP authentication, for one) only exist for some of them.
    /// The panel therefore offers **only** the pairs listed here — one at a
    /// time in the picker — while older releases stay on disk for the instances
    /// that pinned them. Adding a new pairing is this map plus an install
    /// audit, not a UI change.
    private static final Map<String, String> PI_WEB_PAIRS = Map.of(
            "2.202611.8", "1.10.0");

    /// @param locator the npm package (NPM) or the repository URL (GITHUB)
    /// @param aux the executable inside `node_modules/.bin/` (NPM) or the
    ///            tag prefix (GITHUB, e.g. `"v"` for `v0.2.1`)
    Brand(String id, Source source, String locator, String aux, boolean needsRouterShim) {
        this.id = id;
        this.source = source;
        this.locator = locator;
        this.aux = aux;
        this.needsRouterShim = needsRouterShim;
    }

    /// The stable category id used in API paths and directory names.
    public String id() {
        return id;
    }

    /// Where this brand's releases come from.
    public Source source() {
        return source;
    }

    /// What this brand runs on: a Node product or a uv-built Python venv.
    ///
    /// The default is [Runtime#NODE] so every existing brand keeps its
    /// behaviour; the image instances opt into [Runtime#PYTHON].
    public Runtime runtime() {
        return switch (this) {
            case COMFY -> Runtime.PYTHON;
            default -> Runtime.NODE;
        };
    }

    /// The category the panel groups this brand under.
    ///
    /// The server-side classification: capabilities report it and the web
    /// client mirrors it when grouping. Studio and ComfyUI are
    /// [Category#MEDIA_ART] even though they run like web brands, because the
    /// panel presents them as the media/art production group.
    public Category category() {
        return switch (this) {
            case STUDIO, COMFY, INFINITE_CANVAS, MOEKOE -> Category.MEDIA_ART;
            case QWEN, MIMO, GROK -> Category.TUI;
            case CODEX, MINIMAX, PI_WEB -> Category.WORKBENCH;
            default -> Category.BRAND;
        };
    }

    /// The shape of this brand's instances.
    ///
    /// TUI brands are the panel's second brand family: the instance is a PTY,
    /// there is no web process to launch, and no `/i/<id>/` mount exists. The
    /// API and the clients switch on this instead of hard-coding brand ids.
    public Kind kind() {
        return switch (this) {
            case QWEN, MIMO, MINIMAX, GROK -> Kind.TUI;
            case PI_WEB, CODEX -> Kind.HYBRID;
            default -> Kind.WEB;
        };
    }

    /// Whether this brand's instances are terminal-only.
    public boolean isTui() {
        return kind() == Kind.TUI;
    }

    /// Whether an instance of this brand exposes a web process at all.
    public boolean hasWeb() {
        return kind() != Kind.TUI;
    }

    /// Whether this brand exposes an interactive terminal.
    /// STUDIO 是纯网页实例（Java 进程 + SPA），没有 TUI 入口；Infinite Canvas
    /// 与 MoeKoe Music 同理——它们的进程就是网页服务本身，没有可交互的终端形态。
    public boolean hasTerminal() {
        return this != STUDIO && this != INFINITE_CANVAS && this != MOEKOE;
    }

    /// Whether the installer should use a hoisted `node_modules` layout on
    /// every platform.
    ///
    /// The panel already hoists on Windows. MiniMax Code ships a large
    /// pre-bundled CLI with native optional dependencies and is the one brand
    /// that resolves some of them from the hoisted tree; the isolated layout
    /// works for the other npm brands and is left alone.
    public boolean prefersHoistedNodeModules() {
        return this == MINIMAX;
    }

    /// Whether the panel prefers the managed Node.js runtime for this brand's
    /// install and TUI launch.
    ///
    /// TUI brands are the ones whose upstream engines range is narrow and
    /// whose install is a plain `pnpm add`; running them on whatever `node`
    /// happens to be on the host PATH is exactly the failure mode the managed
    /// runtime exists to avoid. The launcher still falls back to PATH when no
    /// managed runtime is installed.
    public boolean prefersManagedNode() {
        return isTui() || this == CODEX;
    }

    /// Whether releases come from a GitHub repository (source zip or a
    /// prebuilt release asset), as opposed to an npm registry package.
    public boolean fromGitHub() {
        return source == Source.GITHUB || source == Source.GITHUB_RELEASE;
    }

    /// The upstream npm package the installer fetches; `null` for GitHub brands.
    public @Nullable String npmPackage() {
        return source == Source.NPM ? locator : null;
    }

    /// The npm package for one version, when the major line changed its name.
    ///
    /// OpenCode 2.x publishes as `@opencode/cli`; the 1.x line stays on
    /// `opencode-ai`. Everything else keeps a single package for all versions.
    public @Nullable String npmPackage(String version) {
        if (this == OPENCODE) {
            return OpenCodeSource.packageName(version);
        }
        return npmPackage();
    }

    /// The executable inside the installed prefix's `node_modules/.bin/`;
    /// `null` for GitHub brands, whose launch is not a single binary.
    public @Nullable String binName() {
        return source == Source.NPM ? aux : null;
    }

    /// The upstream repository URL the installer fetches sources from; `null`
    /// for npm brands.
    public @Nullable String repoUrl() {
        return fromGitHub() ? locator : null;
    }

    /// The `owner/repo` slug of the repository — the form the GitHub REST API
    /// (`/repos/<slug>/tags`) and codeload (`/<slug>/zip/…`) address it by.
    /// Empty for npm brands.
    public String githubSlug() {
        if (!fromGitHub()) {
            return "";
        }
        String slug = locator;
        if (slug.startsWith("https://github.com/")) {
            slug = slug.substring("https://github.com/".length());
        }
        while (slug.endsWith("/")) {
            slug = slug.substring(0, slug.length() - 1);
        }
        if (slug.endsWith(".git")) {
            slug = slug.substring(0, slug.length() - ".git".length());
        }
        return slug;
    }

    /// The tag prefix a version is released under (`v` for `v0.2.1`). Empty
    /// for npm brands.
    public String tagPrefix() {
        return fromGitHub() ? aux : "";
    }

    /// The tag naming one version: the prefix plus the version (`v` + `0.2.1`
    /// → `v0.2.1`). The version alone for npm brands.
    public String releaseTag(String version) {
        return fromGitHub() ? aux + version : version;
    }

    /// The release-relative path whose existence proves an install: the
    /// package's executable (NPM) or the built web app (GITHUB). Octop's
    /// portable archive carries the SPA under `packages/octop/dashboard/`.
    public String installMarker() {
        if (this == HERMES) {
            // Published atomically by the upstream web build; its presence is the
            // strongest marker this installer can have (the venv and the TUI are
            // built before it).
            return "hermes_cli/web_dist/index.html";
        }
        if (this == OCTOP) {
            // Written by both installers (portable archive and local source),
            // so one marker proves either layout is complete.
            return "octop-install.json";
        }
        if (this == COMFY) {
            // Written last by each installer, after the venv or the web build
            // and the patch overlay, so one marker proves the whole layout.
            return "install.json";
        }
        if (this == STUDIO) {
            // 安装即从面板 jar 里解出这一个文件；它本身就是启动产物与标记。
            return "studio.jar";
        }
        if (this == MOEKOE) {
            // Written last by installMoeKoe, after the patch overlay, the web
            // build and the docker-side dependency install, so one marker
            // proves the whole layout.
            return "moekoe-install.json";
        }
        return source == Source.NPM ? "node_modules/.bin/" + aux : "web/dist/index.html";
    }

    /// Whether a tag/version is a release this panel should offer. Octop
    /// publishes beta tags such as `1.0.3b1`; the other brands are strict
    /// `x.y.z` to keep their CI noise out of the picker.
    public boolean isReleaseVersion(String version) {
        String pattern = switch (this) {
            case OCTOP -> "^\\d+\\.\\d+\\.\\d+(?:[A-Za-z][0-9A-Za-z.-]*)?$";
            // Hermes also publishes date tags (`v2026.9.24`) that satisfy a plain
            // three-part rule; a two-digit major keeps those and `+canary.*` out.
            case HERMES -> "^\\d{1,2}\\.\\d+\\.\\d+$";
            // Grok Build publishes an alpha line beside the stable one
            // (0.1.220-alpha.4 next to 1.0.104), and the 0.x packaging predates
            // the `$GROK_HOME` layout this adapter starts. Offer only 1.x: a
            // version we have not verified is a launch that fails after a
            // 35 MB download.
            case GROK -> "^1\\.\\d+\\.\\d+$";
            default -> "^\\d+\\.\\d+\\.\\d+$";
        };
        return version.matches(pattern);
    }

    /// What the panel calls the upstream in user-facing messages: the npm
    /// package or the repository URL.
    public String sourceLabel() {
        return locator;
    }

    /// Whether the tool's web client routes by URL path, making a subpath
    /// mount (like `/i/<id>/`) render a broken shell unless the proxy hands
    /// the origin root back to it. Such pages are served through the mount
    /// with an extra script that keeps `location.pathname` at `/` while the
    /// runtime shim keeps every request inside the mount.
    public boolean needsRouterShim() {
        return needsRouterShim;
    }

    /// Whether the brand's own server is prefix-aware: it reads
    /// `X-Forwarded-Prefix` and emits every reference under it, so the proxy
    /// must hand it the mount instead of rewriting its pages.
    ///
    /// A proxy that rewrote such a page anyway would double the mount
    /// (`/i/<id>/i/<id>/assets/…`) and inject a shim the SPA does not want.
    public boolean serverSidePrefix() {
        return this == HERMES;
    }

    /// Whether the brand's server enforces a loopback-only `Host` **and**
    /// requires any `Origin` to equal `http://<host>` — Infinite Canvas's
    /// DNS-rebinding guard (`packages/server/src/server/http.ts`: everything
    /// else gets a bare 403, and its WebSocket upgrade destroys the socket
    /// unless Origin matches exactly).
    ///
    /// The proxy presents itself as the loopback client for such a brand:
    /// `Host` is dropped (the HTTP client derives it from the loopback URI)
    /// and the browser's panel Origin is **replaced** with the loopback one —
    /// replaying it would be an instant 403 on every write.
    public boolean loopbackGuarded() {
        return this == INFINITE_CANVAS;
    }

    /// Whether the brand's web client resolves every request against the
    /// document base instead of owning the origin root.
    ///
    /// PI WEB is built that way on purpose (`base: "./"`, routes in the query
    /// string), so a mount under `/i/<id>/` needs no page rewrite, no runtime
    /// shim and no router patch — the references it builds are already inside
    /// the mount. The proxy uses this to leave its HTML and scripts untouched.
    ///
    /// Studio 同理（docs/studio.md §0 边界 2 / §12.2）：全相对路径 + hash 路由，
    /// 代理**不做任何 HTML/JS 改写**——整页改写的接入方式正是死在这里。
    ///
    /// MoeKoe Music 在安装时以**相对** API base（`api` 而非 `/api`）构建，
    /// 资源是 `base: ''` 相对路径、hash 路由——三个条件齐了才算 relativeClient，
    /// 缺一个（比如上游默认的 `/api`）挂到 `/i/<id>/` 下就会把请求打到面板根上。
    public boolean relativeClient() {
        return this == PI_WEB || this == STUDIO || this == MOEKOE || this == CODEX;
    }

    /// Whether the brand's terminal and its web mode can run at the same time.
    ///
    /// For PI WEB they share one `HOME`/Pi agent directory but run separate
    /// sessions, and the TUI does not start or replace the daemon — the same
    /// reason Hermes cannot do it (its TUI starts a detached gateway). Every
    /// other brand keeps the panel's "the terminal takes the instance over"
    /// rule.
    public boolean terminalCoexistsWithWeb() {
        return this == PI_WEB;
    }

    /// Whether the panel offers a **terminal-only** form for this brand: an
    /// instance that never starts the web process, for users who want the TUI
    /// and nothing else (or whose web install was degraded).
    public boolean supportsTerminalOnly() {
        return this == PI_WEB || this == CODEX;
    }

    /// The Pi SDK version a PI WEB release installs. Pure SDK versions (e.g.
    /// `1.10.0`) install themselves; a legacy `pi-web-cn` tag (`2.202611.8`)
    /// maps to the SDK it should carry so an in-place reinstall upgrades an
    /// old 1.4.0 tree instead of keeping it pinned forever.
    ///
    /// @param version the release or SDK version
    /// @return the SDK version, or `null` for other brands and invalid tags
    public static boolean isLegacyPiWebTag(String version) {
        return PI_WEB_PAIRS.containsKey(version);
    }

    public @Nullable String pairedSdkVersion(String version) {
        if (this != PI_WEB || version == null) {
            return null;
        }
        String mapped = PI_WEB_PAIRS.get(version);
        if (mapped != null) {
            return mapped;
        }
        return isReleaseVersion(version) ? version : null;
    }

    /// The Node requirement a release declares, known without installing it.
    ///
    /// Only Hermes has a threshold the panel can know up front: from
    /// [#HERMES_NODE_26_FROM] on, every release requires Node 26. Older Hermes
    /// releases still accept Node 22/24, so they answer `null` (no hint), not
    /// "any version".
    ///
    /// @param version the release version
    /// @return the range, or `null` when there is nothing to warn about
    public @Nullable String knownNodeRequirement(String version) {
        return switch (this) {
            // Declared by the published packages. The installer/runtime picks a
            // Node that satisfies these; the version picker can warn before an
            // install even when the package is not on disk yet.
            case QWEN -> ">=22.0.0";
            case MIMO -> ">=20.10.0";
            case MINIMAX -> ">=22.19.0 <23 || >=24.2.0 <27";
            // Declared by @xai-official/grok's package.json (engines.node).
            case GROK -> ">=20";
            // The CLI itself is a native binary; the floor is the bundled Web
            // 工作台 host（node:http + 结构化克隆等 API,Node 22.12 起）。
            case CODEX -> ">=22.12.0";
            case HERMES -> version == null || version.isBlank()
                    ? null
                    : (org.jackhuang.hmcl.dsh.NodeSemver.satisfies(version, ">=" + HERMES_NODE_26_FROM)
                            ? ">=26" : null);
            default -> null;
        };
    }

    /// Whether this brand offers a version in its picker. PI WEB lists every
    /// published `@earendil-works/pi-coding-agent` release, so upgrading the Pi
    /// TUI no longer waits for a panel-side pairing whitelist.
    ///
    /// @param version the upstream version
    /// @return whether the picker may show it
    public boolean offersVersion(String version) {
        return this != PI_WEB || isReleaseVersion(version);
    }

    /// Whether this brand offers the **last-resort** policy: one surviving
    /// instance and the fixed `/i/<brand>/` route to it.
    ///
    /// Only the two tools whose own agent can wedge hard enough to take the
    /// whole brand down need that fallback — Octop's dashboard and OpenCode's
    /// web client. Every other brand keeps plain multi-instance behaviour, and
    /// the policy API refuses the switches for them.
    public boolean supportsLastResort() {
        return this == OCTOP || this == OPENCODE;
    }

    /// Whether the brand may be limited to a single instance.
    ///
    /// The last-resort brands carry it because their own agent can wedge the
    /// tool; Studio carries it as a product decision — the normal deployment
    /// has one workspace, and creating a second one by accident splits where
    /// the data lives. Unlike the last-resort brands, Studio's switch is on by
    /// default ([BrandPolicy#defaultFor]) and can be turned off for a
    /// multi-workspace deployment.
    public boolean supportsSingleInstance() {
        return supportsLastResort() || this == STUDIO;
    }

    /// Whether the brand may publish the fixed `/i/<brand>/` alias. Studio has
    /// its own client route (`/studio/<id>`), so it never takes this door.
    public boolean supportsLockedRoute() {
        return supportsLastResort();
    }


    /// Whether the installer builds a Python environment from source (uv) rather
    /// than unpacking an npm package or a portable archive.
    public boolean pythonSource() {
        return this == HERMES || this == COMFY;
    }

    /// Whether this brand runs on a Python it brings itself.
    ///
    /// Octop's portable archive carries `runtime/bin/python3.12` and its source
    /// build runs `.venv/bin/octop`; Hermes is a uv-built Python application
    /// with `.venv`. Their children use `sys.executable`, so the panel's own
    /// interpreter must not be injected over it — the instance decides.
    ///
    /// @return whether the launch owns its interpreter
    public boolean providesPython() {
        return this == OCTOP || this == HERMES || this == COMFY;
    }

    /// Whether the brand runs as two supervised processes behind one wrapper
    /// script — the gateway and its dashboard.
    public boolean companionProcess() {
        return this == HERMES;
    }

    /// Whether this panel can install this brand on `os`.
    ///
    /// Hermes is Linux/macOS only, and the panel says so instead of failing later:
    /// its installer builds a Python environment from source and its launcher is a
    /// POSIX shell script that supervises two processes — neither has an equivalent
    /// on Windows (`\\Scripts` instead of `bin/`, no `sh`). A Windows user who wants
    /// Hermes can run the **panel** inside WSL2, where it is just Linux.
    ///
    /// @param os the platform the panel is running on
    /// @return whether an install is offered here
    public boolean installableOn(OperatingSystem os) {
        if (this == HERMES) {
            // Hermes 依赖 glibc CPython 与 Linux/macOS 轮子；Windows 无 wrapper，BSD 无锁定 Python。
            return os != OperatingSystem.WINDOWS && os != OperatingSystem.FREEBSD
                    && os != OperatingSystem.OPENBSD;
        }
        // The image instances build a POSIX venv (`bin/python`, shell bootstrap,
        // `sh -c` source build); none of that has a Windows layout yet.
        if (this == COMFY) {
            return os != OperatingSystem.WINDOWS && os != OperatingSystem.FREEBSD
                    && os != OperatingSystem.OPENBSD;
        }
        // opencode's npm package is only a launcher: the real CLI arrives as a
        // per-platform optionalDependency and upstream publishes no FreeBSD build,
        // so its postinstall fails instead of falling back to a JS implementation.
        if (this == OPENCODE) {
            return os != OperatingSystem.FREEBSD && os != OperatingSystem.OPENBSD;
        }
        // Grok ships platform packages for darwin/linux/win32 only; on FreeBSD
        // npm silently skips the optionalDependency and the install leaves no
        // executable behind (the postinstall exits 0 either way).
        // Codex 同理：原生二进制按平台 optionalDependencies 分发（darwin /
        // linux / win32）,FreeBSD / OpenBSD 上没有可执行的平台包。
        if (this == GROK || this == CODEX) {
            return os != OperatingSystem.FREEBSD && os != OperatingSystem.OPENBSD;
        }
        return true;
    }

    /// Why [#installableOn] says no, or `null` when it says yes.
    ///
    /// One sentence, user-facing: the brand page prints it verbatim under a
    /// disabled install button, so it has to be worth reading on its own.
    ///
    /// @param os the platform the panel is running on
    /// @return the reason, or `null`
    public @Nullable String notInstallableReason(OperatingSystem os) {
        return notInstallableReason(os, os == OperatingSystem.LINUX
                && org.jackhuang.hmcl.dsh.PythonRuntimeManager.isMusl());
    }

    /// The pure form with the host's libc named, so tests need not run on musl.
    @Nullable String notInstallableReason(OperatingSystem os, boolean musl) {
        if (!installableOn(os)) {
            return osReason(os);
        }
        if (musl && os == OperatingSystem.LINUX) {
            if (this == HERMES) {
                return "Hermes 暂不支持 musl（Alpine）：其 pm/lock.json 锁定的是 glibc 版"
                        + " CPython 与 uv，且要求 Python 3.14，musl 上无法运行。"
                        + "可改用原生支持 musl 的 OpenCode / MiMo Code，或纯 Node 的 Kimi Code。";
            }
            if (this == COMFY) {
                return "ComfyUI 暂不支持 musl（Alpine）：其核心依赖 PyTorch 只发布 glibc"
                        + "（manylinux）预编译包，没有 musl wheel。请在 glibc 主机或容器中使用。";
            }
            if (this == OCTOP) {
                return "Octop 暂不支持 musl（Alpine）：它的 Python 依赖（playwright、"
                        + "sqlite-vec、pynput/evdev 等）没有 musl 轮子，源码构建也会在编译阶段失败；"
                        + "砍掉这些依赖后浏览器、向量存储与桌面控制都不可用，装上也用不了。"
                        + "请在 glibc 主机或容器中使用，或改用纯 Node 品牌（Kimi Code、PI WEB 等）。";
            }
            if (this == GROK) {
                return "Grok Build 暂不支持 musl（Alpine）：上游只发布 grok-linux-x64 / arm64"
                        + " 平台包，没有 musl 构建。可改用原生提供 musl 包的 OpenCode / MiMo Code。";
            }
        }
        return null;
    }

    private @Nullable String osReason(OperatingSystem os) {
        if ((this == OPENCODE || this == GROK || this == CODEX) && os == OperatingSystem.OPENBSD) {
            return this.id() + " 上游只发布 Linux / macOS / Windows 的二进制包，没有 OpenBSD 构建。";
        }
        if (this == HERMES && (os == OperatingSystem.FREEBSD || os == OperatingSystem.OPENBSD)) {
            return "Hermes 锁定了 glibc CPython 与对应平台的 uv/二进制依赖，不支持 FreeBSD / OpenBSD。";
        }
        if (this == OPENCODE && os == OperatingSystem.FREEBSD) {
            return "opencode 没有 FreeBSD 构建：上游的可选依赖只有 Linux / macOS / Windows 的"
                    + "二进制包，安装会在 postinstall 阶段直接失败。";
        }
        if (this == GROK && os == OperatingSystem.FREEBSD) {
            return "Grok Build 只发 Linux / macOS / Windows 的平台包（darwin / linux / win32 的"
                    + " arm64 与 x64），FreeBSD 上安装会跳过可选依赖，装完没有可执行的二进制。";
        }
        if (this == CODEX && os == OperatingSystem.FREEBSD) {
            return "Codex 只发布 Linux / macOS / Windows 的原生平台包，FreeBSD 上 npm 会跳过"
                    + "可选依赖，装完没有可执行的 codex 二进制。";
        }
        if (this == COMFY) {
            return "图文实例目前只在 Linux / macOS 提供：安装要建 POSIX venv（bin/python），"
                    + "启动与源码构建也走 shell。想在 Windows 上用：把**面板本身**装进 WSL2，"
                    + "对面板来说那就是 Linux。";
        }
        return "Hermes 只能在 Linux / macOS 上安装：它要从源码建一套 Python 环境，"
                + "并且用一个 shell 脚本同时看住 gateway 与 dashboard 两个进程，"
                + "Windows 上没有这两样东西。想在 Windows 上用：把**面板本身**装进 WSL2，"
                + "对面板来说那就是 Linux，安装方式与文档里完全一样。";
    }

    /// Seconds the panel waits for a graceful stop.
    ///
    /// Hermes' gateway drains for up to 30 s by default (an active runtime is
    /// closed rather than killed), and the wrapper needs room to take both
    /// children down after that.
    public int stopWaitSeconds() {
        return this == HERMES ? 40 : 10;
    }

    /// Whether instances of this brand can carry **plugins** that the panel
    /// installs, enables and lists per instance — the capability behind
    /// `GET /api/brands/<brand>/instances/<id>/plugins`.
    ///
    /// No brand has a plugin story today, so every brand answers `false` and
    /// the panel's plugin dialog shows the reserved-slot note instead of a
    /// list. The endpoint and the dialog are data-driven on purpose: the day a
    /// brand grows plugins, this method (and whatever installs them) is the
    /// only thing that changes — the UI already renders what the endpoint
    /// returns.
    public boolean supportsPlugins() {
        return false;
    }

    /// Resolves a category id back to its brand.
    ///
    /// @param id the id from a URL path or manifest
    /// @return the brand, or `null` when the id names none
    public static @Nullable Brand fromId(@Nullable String id) {
        if (id == null) {
            return null;
        }
        for (Brand brand : values()) {
            if (brand.id.equals(id)) {
                return brand;
            }
        }
        return null;
    }
}
