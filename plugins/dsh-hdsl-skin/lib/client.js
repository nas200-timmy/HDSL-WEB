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
		//    the harness's `--dsw-*` names. The exact role values arrive through
		//    `localStorage["hdsl.theme.palette"]` (same origin, written by the
		//    panel's theme.ts); without that export the skin derives its accents
		//    from the raw seed with color-mix, which lands visibly off the
		//    panel's primary/primaryContainer tones.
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
		const DEFAULT_SEED = "#5C6BC0";
		/** The panel's resolved light/dark palettes (`web/src/theme.ts`). */
		const PALETTE_KEY = "hdsl.theme.palette";
		/** Runtime stylesheet carrying the resolved role colours. */
		const PALETTE_STYLE_ID = "hdsl-skin-palette";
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
			// Accent: the panel's resolved `primary`, handed over in
			// `hdsl.theme.palette` and restated as --hdsl-accent (seed-derived
			// fallback when the export is absent). The panel's filled button is
			// exactly `primary` on `onPrimary`, so these are plain references —
			// a color-mix of the raw seed lands one tone off.
			"--dsw-alias-state-business-primary": { light: "var(--hdsl-accent)", dark: "var(--hdsl-accent)" },
			"--dsw-alias-state-business-tertiary": { light: "color-mix(in srgb, var(--hdsl-accent) 16%, transparent)", dark: "color-mix(in srgb, var(--hdsl-accent) 16%, transparent)" },
			"--dsw-alias-brand-primary": { light: "var(--hdsl-accent)", dark: "var(--hdsl-accent)" },
			"--dsw-alias-brand-text": { light: "var(--hdsl-accent)", dark: "var(--hdsl-accent)" },
			"--dsw-alias-button-primary-fill": { light: "var(--hdsl-accent)", dark: "var(--hdsl-accent)" },
			"--dsw-alias-button-primary-hover": { light: "color-mix(in srgb, var(--hdsl-accent) 88%, black)", dark: "color-mix(in srgb, var(--hdsl-accent) 88%, white)" },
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
			"--dsw-specific-bubble-highlight": { light: "color-mix(in srgb, var(--hdsl-on-bubble) 22%, transparent)", dark: "color-mix(in srgb, var(--hdsl-on-bubble) 22%, transparent)" },
			"--dsw-specific-tip": { light: "rgba(244,242,252,0.90)", dark: "rgba(30,30,40,0.90)" },
			"--dsw-specific-menu": { light: "rgba(255,255,255,0.80)", dark: "rgba(26,27,36,0.80)" },
			"--dsw-menu-surface-fill": { light: "rgba(255,255,255,0.80)", dark: "rgba(26,27,36,0.80)" },
			"--dsw-menu-backdrop-filter": { light: "blur(28px) saturate(160%)", dark: "blur(28px) saturate(160%)" },

			// Sidebar rows: the panel's tinted pills instead of flat grey blocks.
			"--dsw-specific-sidebar-nav-item-active": { light: "color-mix(in srgb, var(--hdsl-accent) 16%, transparent)", dark: "color-mix(in srgb, var(--hdsl-accent) 16%, transparent)" },
			"--dsw-specific-sidebar-nav-item-active-accent": { light: "color-mix(in srgb, var(--hdsl-accent) 10%, transparent)", dark: "color-mix(in srgb, var(--hdsl-accent) 12%, transparent)" },
			"--dsw-specific-sidebar-nav-item-hover": { light: "color-mix(in srgb, var(--hdsl-accent) 8%, transparent)", dark: "color-mix(in srgb, var(--hdsl-accent) 10%, transparent)" },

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
			"--dsw-alias-interactive-bg-hover": { light: "color-mix(in srgb, var(--hdsl-accent) 8%, transparent)", dark: "color-mix(in srgb, var(--hdsl-accent) 10%, transparent)" },
			"--dsw-alias-interactive-bg-hover-solid": { light: "color-mix(in srgb, var(--hdsl-accent) 10%, transparent)", dark: "color-mix(in srgb, var(--hdsl-accent) 12%, transparent)" },
			"--dsw-alias-interactive-bg-active": { light: "color-mix(in srgb, var(--hdsl-accent) 14%, transparent)", dark: "color-mix(in srgb, var(--hdsl-accent) 16%, transparent)" },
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

		/// The panel rules that are classes rather than tokens: its 40px title bar
		/// (`--monet-primary-container` + on-primary-container), its user bubble
		/// (same pair, 14/4 corners) and its square fixed sidebar. The harness
		/// composer is left alone — its own card already fits this layout better.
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
			// Palette hand-off. The panel resolves its seed into full light/dark
			// palettes and exports them as `localStorage["hdsl.theme.palette"]`;
			// `applySeed()` below restates them in a runtime stylesheet as
			// --hdsl-accent/-topbar/-bubble, so the bar, the user bubble and the
			// primary buttons are *exactly* the panel's primary/primaryContainer
			// (seed #E1540C: panel bar #CC4900, a raw-seed mix lands on #E1540C).
			// The values here are the pre-JS / no-export fallback derived from
			// the seed alone; the runtime stylesheet overrides them whenever the
			// export exists.
			":root {",
			"  --hdsl-seed: #5C6BC0;",
			"  --hdsl-accent: var(--hdsl-seed); --hdsl-on-accent: #FFFFFF;",
			"  --hdsl-topbar: var(--hdsl-seed); --hdsl-on-topbar: #FFFFFF;",
			"  --hdsl-bubble: var(--hdsl-seed); --hdsl-on-bubble: #F8F6FF;",
			"}",
			"body[data-ds-dark-theme] {",
			"  --hdsl-accent: color-mix(in srgb, var(--hdsl-seed) 55%, white);",
			"  --hdsl-topbar: color-mix(in srgb, var(--hdsl-seed) 72%, black);",
			"}",
			"#hdsl-topbar {",
			"  flex: 0 0 40px; height: 40px; z-index: 2147483000;",
			"  display: flex; align-items: center; gap: 10px; padding: 0 12px;",
			"  background: var(--hdsl-topbar); color: var(--hdsl-on-topbar);",
			"  font: 600 14px/40px " + FONT_STACK + ";",
			"  box-shadow: 0 1px 4px rgba(0, 0, 0, 0.18);",
			"}",
			"body > :not(#hdsl-topbar) { flex: 1 1 auto; min-height: 0; }",
			// Logo = the app's own whale mark (inverted to white) plus the word
			// "deepseek" set here. The HARNESS badge is deliberately not shown:
			// on a seed-coloured bar it reads as a black sticker.
			"#hdsl-topbar .hdsl-brand {",
			"  display: flex; align-items: center; gap: 8px; height: 40px;",
			"  background: transparent; color: var(--hdsl-on-topbar);",
			"}",
			"#hdsl-topbar .hdsl-brand svg, #hdsl-topbar .hdsl-brand img {",
			"  max-height: 22px; width: auto; filter: brightness(0) invert(1);",
			"}",
			"#hdsl-topbar .hdsl-logo-text {",
			"  color: var(--hdsl-on-topbar); font-size: 16px; font-weight: 600; letter-spacing: 0.01em; line-height: 1;",
			"}",
			'body.hdsl-topbar-on [class*="sidebarCol"] [class*="logoRow"] { display: none !important; }',
			// The collapse control is `position: fixed` inside the sidebar; with the
			// logo row gone it would float over the 新会话 button. Hide it there.
			'body.hdsl-topbar-on [class*="sidebarCol"] [class*="_toggle"] { display: none !important; }',

			// Buttons: the panel's filled primary action (primary on onPrimary,
			// 4px corners); hover deepens the shadow, not the fill — same as
			// the panel's `.btn-raised`.
			'[class*="_newSession"] {',
			"  background: var(--hdsl-accent) !important;",
			"  color: var(--hdsl-on-accent) !important;",
			"  border: 1px solid transparent !important;",
			"  border-radius: 4px !important;",
			"}",
			'[class*="_newSession"] * { color: inherit !important; }',
			'[class*="_newSession"]:hover { box-shadow: 0 2px 6px rgba(0, 0, 0, 0.35) !important; }',

			// User bubble: the panel's primary-container with on-primary-container
			// text and its asymmetric 14/4 corners (`.chat-msg.user .chat-bubble`).
			'[class*="_bubble"] {',
			"  background: var(--hdsl-bubble) !important;",
			"  color: var(--hdsl-on-bubble) !important;",
			"  border-radius: 14px 4px 14px 14px !important;",
			"}",
			'[class*="_bubble"] :is(p, span, li, strong, em, a) { color: inherit !important; }',
			'[class*="_bubble"] code { background: color-mix(in srgb, var(--hdsl-on-bubble) 16%, transparent) !important; color: inherit !important; }',
			'[class*="_bubble"] a { text-decoration: underline; }',

			"::selection { background: color-mix(in srgb, var(--hdsl-accent) 28%, transparent); }",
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

		/** The panel's exported palettes, or null when absent or malformed. */
		function panelPalette() {
			let parsed = null;
			try {
				parsed = JSON.parse(localStorage.getItem(PALETTE_KEY) || "null");
			} catch (error) {
				return null;
			}
			const valid = (t) =>
				t &&
				typeof t.primary === "string" &&
				typeof t.onPrimary === "string" &&
				typeof t.primaryContainer === "string" &&
				typeof t.onPrimaryContainer === "string";
			if (!parsed || !valid(parsed.light) || !valid(parsed.dark)) return null;
			return parsed;
		}

		/** #RRGGBB → relative luminance, for picking the logo filter on the bar. */
		function luminance(hex) {
			const m = /^#?([0-9a-fA-F]{6})$/.exec(String(hex).trim());
			if (!m) return 1;
			const n = parseInt(m[1], 16);
			return (0.2126 * ((n >> 16) & 255) + 0.7152 * ((n >> 8) & 255) + 0.0722 * (n & 255)) / 255;
		}

		/** The cloned whale mark is dark-on-transparent: silhouette it, then
		 *  invert only when the bar's own text colour is light. */
		function logoFilter(onTopbar) {
			return luminance(onTopbar) > 0.55 ? "brightness(0) invert(1)" : "brightness(0)";
		}

		const LOGO_SELECTOR = "#hdsl-topbar .hdsl-brand svg, #hdsl-topbar .hdsl-brand img";

		/** Restate the panel's roles under the skin's variable names, verbatim. */
		function paletteCss(p) {
			const vars = (t) =>
				"--hdsl-accent: " + t.primary + "; " +
				"--hdsl-on-accent: " + t.onPrimary + "; " +
				"--hdsl-topbar: " + t.primaryContainer + "; " +
				"--hdsl-on-topbar: " + t.onPrimaryContainer + "; " +
				"--hdsl-bubble: " + t.primaryContainer + "; " +
				"--hdsl-on-bubble: " + t.onPrimaryContainer + ";";
			return (
				":root { " + vars(p.light) + " }\n" +
				"body[data-ds-dark-theme] { " + vars(p.dark) + " }\n" +
				LOGO_SELECTOR + " { filter: " + logoFilter(p.light.onPrimaryContainer) + "; }\n" +
				"body[data-ds-dark-theme] " + LOGO_SELECTOR + " { filter: " + logoFilter(p.dark.onPrimaryContainer) + "; }"
			);
		}

		/** Push the seed and the resolved palette into the stylesheets; every
		 *  accent-coloured rule follows the variables. */
		function applySeed() {
			try {
				document.documentElement.style.setProperty("--hdsl-seed", panelSeed());
				let style = document.getElementById(PALETTE_STYLE_ID);
				if (!style) {
					style = document.createElement("style");
					style.id = PALETTE_STYLE_ID;
					style.setAttribute("data-hdsl-skin", "");
					document.head.appendChild(style);
				}
				const palette = panelPalette();
				style.textContent = palette
					? paletteCss(palette)
					: LOGO_SELECTOR + " { filter: brightness(0) invert(1); }";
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
					if (!event || event.key === null || event.key === SEED_KEY || event.key === PALETTE_KEY) applySeed();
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
					const paletteStyle = document.getElementById(PALETTE_STYLE_ID);
					if (paletteStyle) paletteStyle.remove();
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
