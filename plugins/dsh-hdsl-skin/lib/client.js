window.__ModuleLoader__.load({
	id: "@nas200-timmy/dsh-hdsl-skin",
	factory: (require) => {
		var exports = {};
		Object.defineProperty(exports, Symbol.toStringTag, { value: "Module" });

		// ------------------------------------------------------------------
		// HDSL-web's skin for the DeepSeek Harness Web GUI.
		//
		// Three layers, in increasing order of intrusiveness:
		//
		// 1. `ctx.theme.overrideTokens` — the panel's Monet palette, re-stated in
		//    the harness's `--dsw-*` names. This keeps the user's light/dark/
		//    system preference and only changes colours, radii and fonts.
		// 2. One stylesheet — the panel's indigo user bubble and the rules for
		//    the top bar mounted below. The harness composer and sidebar keep
		//    their own layout; only the chrome is ours.
		// 3. One DOM node — the harness has no full-width title bar: its session
		//    header lives *inside* the centre column, so a bar above the sidebar
		//    has to be added rather than painted. It clones the app's own brand
		//    mark into a fixed 40px strip, shifts the app frame down by 40px and
		//    hides the sidebar's now-duplicated brand row. A build that renames
		//    things loses the decoration, never the page.
		// ------------------------------------------------------------------

		/** The panel's own key for the selected wallpaper (`web/src/wallpaper.ts`). */
		const WALLPAPER_KEY = "hdsl.wallpaper";
		/** The panel's Material seed (`web/src/theme.ts`, `DEFAULT_SEED`). */
		const SEED_KEY = "hdsl.theme.seed";
		const DEFAULT_SEED = "var(--hdsl-seed)";
		/** The panel's light/dark preference (`web/src/theme.ts`, `STORAGE_KEY`). */
		const MODE_KEY = "hdsl.theme.mode";
		/** CSS variable the stylesheet below reads; set only once an image loads. */
		const WALLPAPER_VAR = "--hdsl-skin-wallpaper";
		/** The panel's fallback wallpaper id/url (its `DEFAULT_WALLPAPER`). */
		const FALLBACK_ID = "builtin-2021-08-26";
		const FALLBACK_PATH = "/assets-img/wallpapers/2021-08-26.jpg";
		/** Same stack as the panel (`web/src/styles/base.css --font-sans`). */
		const FONT_STACK =
			'"Noto Sans CJK SC", "Noto Sans SC", "Source Han Sans SC", "Microsoft YaHei", system-ui, -apple-system, "Segoe UI", sans-serif';

		/**
		 * One `{ light, dark }` pair per token — the service rejects a bare string.
		 *
		 * The names are the ones the components actually read, not the ones the
		 * palette happens to define: the accent is `state-business-primary` (the
		 * send button, links, active rows) and the frosted surfaces are the
		 * `specific-*` tokens, while `bg-layer-*` only dresses dialogs and cards.
		 */
		const TOKENS = {
			// Accent: the panel's seed var(--hdsl-seed), primary #4352A5.
			"--dsw-alias-state-business-primary": { light: "color-mix(in srgb, var(--hdsl-seed) 82%, white)", dark: "color-mix(in srgb, var(--hdsl-seed) 55%, white)" },
			"--dsw-alias-state-business-tertiary": { light: "color-mix(in srgb, var(--hdsl-seed) 16%, transparent)", dark: "color-mix(in srgb, var(--hdsl-seed-on) 18%, transparent)" },
			"--dsw-alias-brand-primary": { light: "var(--hdsl-seed)", dark: "color-mix(in srgb, var(--hdsl-seed) 60%, white)" },
			"--dsw-alias-brand-text": { light: "color-mix(in srgb, var(--hdsl-seed) 72%, black)", dark: "color-mix(in srgb, var(--hdsl-seed) 38%, white)" },
			"--dsw-alias-button-primary-fill": { light: "color-mix(in srgb, var(--hdsl-seed) 78%, black)", dark: "color-mix(in srgb, var(--hdsl-seed) 80%, white)" },
			"--dsw-alias-button-primary-hover": { light: "color-mix(in srgb, var(--hdsl-seed) 70%, black)", dark: "color-mix(in srgb, var(--hdsl-seed) 72%, white)" },
			"--dsw-alias-label-primary-inverted": { light: "#FFFFFF", dark: "#0F1230" },

			// Canvas and glass. `bg-base` is the content column; the frame, the
			// sidebar column and the sidebar root each paint `specific-sidebar-fill`,
			// so three 0.55 layers compose to the panel's ~50% frosted look.
			"--dsw-alias-bg-base": { light: "rgba(251,248,255,0.42)", dark: "rgba(16,17,24,0.46)" },
			"--dsw-alias-bg-layer-1": { light: "rgba(251,248,255,0.68)", dark: "rgba(22,23,31,0.62)" },
			"--dsw-alias-bg-layer-2": { light: "rgba(246,243,252,0.74)", dark: "rgba(28,28,37,0.68)" },
			"--dsw-alias-bg-layer-3": { light: "rgba(240,237,248,0.80)", dark: "rgba(35,35,45,0.74)" },
			"--dsw-alias-bg-overlay": { light: "rgba(251,248,255,0.92)", dark: "rgba(16,17,24,0.92)" },
			"--dsw-specific-bubble": { light: "var(--hdsl-bubble)", dark: "var(--hdsl-bubble)" },
			"--dsw-specific-bubble-highlight": { light: "color-mix(in srgb, var(--hdsl-seed) 82%, white)", dark: "color-mix(in srgb, var(--hdsl-seed) 82%, white)" },
			"--dsw-specific-tip": { light: "rgba(244,242,252,0.90)", dark: "rgba(30,30,40,0.90)" },
			"--dsw-specific-menu": { light: "rgba(255,255,255,0.80)", dark: "rgba(26,27,36,0.80)" },
			"--dsw-menu-surface-fill": { light: "rgba(255,255,255,0.80)", dark: "rgba(26,27,36,0.80)" },
			"--dsw-menu-backdrop-filter": { light: "blur(28px) saturate(160%)", dark: "blur(28px) saturate(160%)" },

			// Sidebar rows: the panel's tinted pills instead of flat grey blocks.
			"--dsw-specific-sidebar-nav-item-active": { light: "color-mix(in srgb, var(--hdsl-seed) 16%, transparent)", dark: "color-mix(in srgb, var(--hdsl-seed-on) 16%, transparent)" },
			"--dsw-specific-sidebar-nav-item-active-accent": { light: "color-mix(in srgb, var(--hdsl-seed) 10%, transparent)", dark: "color-mix(in srgb, var(--hdsl-seed-on) 12%, transparent)" },
			"--dsw-specific-sidebar-nav-item-hover": { light: "color-mix(in srgb, var(--hdsl-seed) 8%, transparent)", dark: "color-mix(in srgb, var(--hdsl-seed-on) 10%, transparent)" },

			// Text and lines: Monet on-surface / on-surface-variant / outline.
			"--dsw-alias-label-primary": { light: "#1B1B21", dark: "#E7E5EE" },
			"--dsw-alias-label-secondary": { light: "#454651", dark: "#C6C4D0" },
			"--dsw-alias-label-tertiary": { light: "#5B5C68", dark: "#B4B2BF" },
			"--dsw-alias-label-caption": { light: "#767683", dark: "#8F909D" },
			"--dsw-alias-label-dimmed": { light: "rgba(69,70,81,0.62)", dark: "rgba(199,197,208,0.62)" },
			"--dsw-alias-border-l1": { light: "rgba(93,96,128,0.16)", dark: "rgba(199,197,208,0.12)" },
			"--dsw-alias-border-l2": { light: "rgba(93,96,128,0.28)", dark: "rgba(199,197,208,0.22)" },
			"--dsw-alias-border-l3": { light: "rgba(40,42,60,0.12)", dark: "rgba(255,255,255,0.16)" },
			"--dsw-alias-separator-primary": { light: "rgba(93,96,128,0.16)", dark: "rgba(199,197,208,0.12)" },
			"--dsw-alias-interactive-bg-hover": { light: "color-mix(in srgb, var(--hdsl-seed) 8%, transparent)", dark: "color-mix(in srgb, var(--hdsl-seed-on) 10%, transparent)" },
			"--dsw-alias-interactive-bg-hover-solid": { light: "color-mix(in srgb, var(--hdsl-seed) 10%, transparent)", dark: "color-mix(in srgb, var(--hdsl-seed-on) 12%, transparent)" },
			"--dsw-alias-interactive-bg-active": { light: "color-mix(in srgb, var(--hdsl-seed) 14%, transparent)", dark: "color-mix(in srgb, var(--hdsl-seed-on) 16%, transparent)" },
			"--dsw-alias-markdown-code-block": { light: "rgba(244,242,252,0.72)", dark: "rgba(26,26,34,0.72)" },

			// HMCL's tighter corner scale (4–10px, not the harness's 12px).
			"--dsw-radius-sm": { light: "4px", dark: "4px" },
			"--dsw-radius-md": { light: "4px", dark: "4px" },
			"--dsw-radius-lg": { light: "6px", dark: "6px" },
			"--dsw-radius-xl": { light: "10px", dark: "10px" },
			"--dsw-radius-panel": { light: "8px", dark: "8px" },

			// Typography: the panel's CJK-first stack, body and code roles.
			"--dsw-font-family": { light: FONT_STACK, dark: FONT_STACK },
			"--dsw-font-family-brand": { light: FONT_STACK, dark: FONT_STACK },
			"--dsh-font-family-text-default": { light: FONT_STACK, dark: FONT_STACK },
		};

		/// The panel rules that are classes rather than tokens: its 40px indigo
		/// title bar (`--monet-primary-container`), its indigo user bubble
		/// (`--monet-primary-container` + `--monet-on-primary-container`, 14/4
		/// corners) and its square fixed sidebar. The harness composer is left
		/// alone — its own card already fits this layout better.
		const STYLE_TEXT = [
			"html, body { background-color: transparent !important; }",
			"body {",
			"  --hdsl-skin-wash: rgba(251, 248, 255, 0.20);",
			"  background-image:",
			"    linear-gradient(var(--hdsl-skin-wash), var(--hdsl-skin-wash)),",
			"    var(--hdsl-skin-wallpaper, linear-gradient(160deg, #EEF0FF 0%, #FBF8FF 48%, #F6F1FF 100%));",
			"  background-size: cover, cover;",
			"  background-position: center bottom, center bottom;",
			"  background-repeat: no-repeat, no-repeat;",
			"  background-attachment: fixed, fixed;",
			"}",
			"body[data-ds-dark-theme] {",
			"  --hdsl-skin-wash: rgba(18, 19, 24, 0.28);",
			"  background-image:",
			"    linear-gradient(var(--hdsl-skin-wash), var(--hdsl-skin-wash)),",
			"    var(--hdsl-skin-wallpaper, linear-gradient(160deg, #1B1C22 0%, #121318 55%, #191527 100%));",
			"}",

			// Full-width top bar: the panel's title bar spans the whole window,
			// logo included, and the app starts below it. The bar is a flex child
			// of `body`, so the app aligns itself — no manual offset.
			"html, body { height: 100%; }",
			"body { display: flex; flex-direction: column; }",
			// Seed-driven palette. The panel keeps its Material seed in
			// `localStorage["hdsl.theme.seed"]` and regenerates `--monet-*` from it;
			// the skin reads the same key and derives its few accents with
			// `color-mix`, so changing the seed in the panel changes the top bar,
			// the user bubble and the primary buttons here too.
			// --hdsl-seed 由面板写入（localStorage["hdsl.theme.seed"]），这里是兜底。
			// --hdsl-seed-on 是暗色下更亮的那一档：以前这些 tint 写死成 #8E9BFF，
			// 于是面板换成橙色系种子色时，侧栏选中/悬停还是蓝的——整体就不像面板。
			":root { --hdsl-seed: #5C6BC0; --hdsl-seed-on: color-mix(in srgb, var(--hdsl-seed) 55%, white); }",
			"body { --hdsl-topbar: var(--hdsl-seed); --hdsl-bubble: var(--hdsl-seed); }",
			"body[data-ds-dark-theme] { --hdsl-topbar: color-mix(in srgb, var(--hdsl-seed) 72%, black); }",
			"#hdsl-topbar {",
			"  flex: 0 0 40px; height: 40px; z-index: 2147483000;",
			"  display: flex; align-items: center; gap: 10px; padding: 0 12px;",
			"  background: var(--hdsl-topbar); color: #FFFFFF;",
			"  font: 600 14px/40px " + FONT_STACK + ";",
			"  box-shadow: 0 1px 4px rgba(0, 0, 0, 0.18);",
			"}",
			"body > :not(#hdsl-topbar) { flex: 1 1 auto; min-height: 0; }",
			// Logo = the app's own whale mark (inverted to white) plus the word
			// "deepseek" set here. The HARNESS badge is deliberately not shown:
			// on a seed-coloured bar it reads as a black sticker.
			"#hdsl-topbar .hdsl-brand {",
			"  display: flex; align-items: center; gap: 8px; height: 40px;",
			"  background: transparent; color: #FFFFFF;",
			"}",
			"#hdsl-topbar .hdsl-brand svg, #hdsl-topbar .hdsl-brand img {",
			"  max-height: 22px; width: auto; filter: brightness(0) invert(1);",
			"}",
			"#hdsl-topbar .hdsl-logo-text {",
			"  color: #FFFFFF; font-size: 16px; font-weight: 600; letter-spacing: 0.01em; line-height: 1;",
			"}",
			'body.hdsl-topbar-on [class*="sidebarCol"] [class*="logoRow"] { display: none !important; }',
			// The collapse control is `position: fixed` inside the sidebar; with the
			// logo row gone it would float over the 新会话 button. Hide it there.
			'body.hdsl-topbar-on [class*="sidebarCol"] [class*="_toggle"] { display: none !important; }',

			// Buttons: the panel's filled primary action, 4px corners.
			'[class*="_newSession"] {',
			"  background: color-mix(in srgb, var(--hdsl-seed) 78%, black) !important;",
			"  color: #F8F6FF !important;",
			"  border: 1px solid transparent !important;",
			"  border-radius: 4px !important;",
			"}",
			'[class*="_newSession"] * { color: inherit !important; }',
			'[class*="_newSession"]:hover { background: color-mix(in srgb, var(--hdsl-seed) 70%, black) !important; }',

			// User bubble: the panel's solid primary-container with near-white text
			// and its asymmetric 14/4 corners (`.chat-msg.user .chat-bubble`).
			'[class*="_bubble"] {',
			"  background: var(--hdsl-bubble) !important;",
			"  color: #F8F6FF !important;",
			"  border-radius: 14px 4px 14px 14px !important;",
			"}",
			'[class*="_bubble"] :is(p, span, li, strong, em, a) { color: inherit !important; }',
			'[class*="_bubble"] code { background: rgba(255, 255, 255, 0.18) !important; color: inherit !important; }',
			'[class*="_bubble"] a { text-decoration: underline; }',

			"::selection { background: rgba(92, 107, 192, 0.28); }",
		].join("\n");

		/** The panel's current seed, or its default. */
		function panelSeed() {
			try {
				const value = (localStorage.getItem(SEED_KEY) || "").trim();
				return /^#[0-9a-fA-F]{6}$/.test(value) ? value : DEFAULT_SEED;
			} catch (error) {
				return DEFAULT_SEED;
			}
		}

		/** The panel's theme mode, when it is set and valid. */
		function panelMode() {
			try {
				const value = (localStorage.getItem(MODE_KEY) || "").trim();
				return value === "light" || value === "dark" || value === "system" ? value : "";
			} catch (error) {
				return "";
			}
		}

		/** Last mode this page saw; only a panel-side change re-applies it. */
		let lastMode = null;

		/** Follow the panel's light/dark preference once, and whenever it changes. */
		function applyMode(force) {
			const mode = panelMode();
			if (!mode) return;
			if (!force && lastMode === mode) return;
			lastMode = mode;
			try {
				const theme = context && context.theme;
				if (!theme || !theme.getTheme || !theme.setTheme) return;
				const snapshot = theme.getTheme();
				if (snapshot && snapshot.preference !== mode) theme.setTheme(mode);
			} catch (error) {
				// A theme service that refuses the write must not break the skin.
			}
		}

		/** Push the seed into the stylesheet; everything accent-coloured follows. */
		function applySeed() {
			try {
				document.documentElement.style.setProperty("--hdsl-seed", panelSeed());
			} catch (error) {
				// No documentElement: nothing to theme.
			}
		}

		/** Absolute URL for a panel-relative wallpaper path. */
		function absolute(path) {
			try {
				return new URL(path, location.origin + "/").toString();
			} catch (error) {
				return null;
			}
		}

		/** The wallpaper the panel user picked on this origin, or `""`. */
		function selectedId() {
			try {
				return localStorage.getItem(WALLPAPER_KEY) || "";
			} catch (error) {
				return "";
			}
		}

		function setWallpaperVariable(url) {
			try {
				document.documentElement.style.setProperty(WALLPAPER_VAR, 'url("' + url + '")');
			} catch (error) {
				// A stylesheet-less document is not worth failing the plugin over.
			}
		}

		/** Preload, then show; a dead URL must leave the gradient in place. */
		function show(url, allowFallback) {
			const fallback = allowFallback ? absolute(FALLBACK_PATH) : null;
			if (typeof Image !== "function") {
				setWallpaperVariable(url);
				return;
			}
			const image = new Image();
			image.onload = () => setWallpaperVariable(url);
			image.onerror = () => {
				if (fallback && fallback !== url) show(fallback, false);
			};
			image.src = url;
		}

		/** Resolve the panel's current wallpaper and apply it. */
		async function refresh() {
			const wanted = selectedId();
			let url = null;
			try {
				const response = await fetch("/api/wallpapers", {
					credentials: "same-origin",
					headers: { accept: "application/json" },
				});
				if (response.ok) {
					const body = await response.json();
					const list = Array.isArray(body && body.wallpapers) ? body.wallpapers : [];
					const hit =
						list.find((item) => item && item.id === wanted) ||
						list.find((item) => item && item.id === FALLBACK_ID) ||
						list[0];
					if (hit && typeof hit.url === "string" && hit.url) url = absolute(hit.url);
				}
			} catch (error) {
				// Not served by the panel: fall through to the panel's default.
			}
			if (!url) url = absolute(FALLBACK_PATH);
			if (url) show(url, true);
		}

		// ------------------------------------------------------------------
		// Full-width top bar
		// ------------------------------------------------------------------

		const TOPBAR_ID = "hdsl-topbar";
		const TOPBAR_BODY = "hdsl-topbar-on";

		let topbarElement = null;
		let topbarHolder = null;
		let brandCloned = false;

		/// The app renders its sidebar after this plugin activates, so the bar is
		/// built first and the logo is cloned as soon as it appears — a
		/// mount-time-only clone would capture nothing and leave the bar empty.
		function syncTopbar() {
			if (!topbarElement || !topbarHolder || brandCloned) return;
			// The mark, not the whole brand block: the block carries the HARNESS
			// badge, which has no counterpart in the panel's title bar.
			const mark =
				document.querySelector('[class*="brandMark"]') ||
				document.querySelector('[class*="brand"] svg');
			if (mark && mark.cloneNode) {
				const clone = mark.cloneNode(true);
				if (clone.querySelectorAll && clone.querySelectorAll("*").length === 0 && !clone.textContent) {
					return;
				}
				topbarHolder.textContent = "";
				topbarHolder.appendChild(clone);
				const word = document.createElement("span");
				word.className = "hdsl-logo-text";
				word.textContent = "deepseek";
				topbarHolder.appendChild(word);
				brandCloned = true;
			} else if (!topbarHolder.textContent) {
				topbarHolder.textContent = "deepseek";
			}
		}

		/** Build the bar once; the logo arrives through [syncTopbar]. */
		function mountTopbar() {
			if (!document.body || document.getElementById(TOPBAR_ID)) return;
			const bar = document.createElement("div");
			bar.id = TOPBAR_ID;
			const holder = document.createElement("div");
			holder.className = "hdsl-brand";
			bar.appendChild(holder);
			document.body.insertBefore(bar, document.body.firstChild || null);
			topbarElement = bar;
			topbarHolder = holder;
			brandCloned = false;
			if (document.body.classList) document.body.classList.add(TOPBAR_BODY);
			syncTopbar();
		}

		function unmountTopbar() {
			const bar = document.getElementById(TOPBAR_ID);
			if (bar && bar.remove) bar.remove();
			if (document.body && document.body.classList) document.body.classList.remove(TOPBAR_BODY);
			topbarElement = null;
			topbarHolder = null;
			brandCloned = false;
		}

		let context = null;

		function apply(ctx) {
			context = ctx;
			ctx.effect(() => {
				const style = document.createElement("style");
				style.setAttribute("data-hdsl-skin", "");
				style.textContent = STYLE_TEXT;
				document.head.appendChild(style);

				const releaseTokens = ctx.theme.overrideTokens("@nas200-timmy/dsh-hdsl-skin", TOKENS);

				const onStorage = (event) => {
					if (!event || event.key === null || event.key === SEED_KEY) applySeed();
					if (!event || event.key === null || event.key === MODE_KEY) applyMode(false);
					if (!event || event.key === null || event.key === WALLPAPER_KEY) void refresh();
				};
				const onVisible = () => {
					if (document.hidden) return;
					applySeed();
					applyMode(false);
					void refresh();
				};
				window.addEventListener("storage", onStorage);
				window.addEventListener("focus", onVisible);
				document.addEventListener("visibilitychange", onVisible);

				// The panel is usually another tab, which `storage` already covers;
				// this only catches a same-tab change and a missed event.
				// Same-origin other tabs announce changes through `storage`; the
				// poll is only a fallback for a missed event.
				const timer = setInterval(() => {
					if (!document.hidden) {
						applySeed();
						applyMode(false);
						void refresh();
					}
				}, 30000);

				mountTopbar();
				// Sidebar renders after activation: retry on mutations and on a
				// slow tick until the logo has been cloned.
				let observer = null;
				if (typeof MutationObserver === "function") {
					observer = new MutationObserver(() => syncTopbar());
					try {
						observer.observe(document.body, { childList: true, subtree: true });
					} catch (error) {
						observer = null;
					}
				}
				const syncTimer = setInterval(syncTopbar, 1000);

				applySeed();
				applyMode(true);
				void refresh();

				return () => {
					clearInterval(timer);
					clearInterval(syncTimer);
					if (observer) observer.disconnect();
					window.removeEventListener("storage", onStorage);
					window.removeEventListener("focus", onVisible);
					document.removeEventListener("visibilitychange", onVisible);
					unmountTopbar();
					releaseTokens();
					context = null;
					style.remove();
					try {
						document.documentElement.style.removeProperty(WALLPAPER_VAR);
					} catch (error) {
						// ignore
					}
				};
			});
		}

		exports.inject = ["theme"];
		exports.apply = apply;
		return exports;
	},
});
