window.__ModuleLoader__.load({
	id: "@nas200-timmy/dsh-hdsl-skin",
	factory: (require) => {
		var exports = {};
		Object.defineProperty(exports, Symbol.toStringTag, { value: "Module" });

		// ------------------------------------------------------------------
		// HDSL-web's skin for the DeepSeek Harness Web GUI.
		//
		// The harness owns its theme service: `ctx.theme.overrideTokens` stacks
		// a per-mode token layer over whichever built-in palette the user picked,
		// so this plugin never replaces the light/dark preference, it only
		// restates the panel's Monet palette in the harness's own `--dsw-*` names.
		// The wallpaper is the panel's, not the harness's: the panel keeps the
		// choice in `localStorage["hdsl.wallpaper"]` and the list behind
		// `GET /api/wallpapers`, and a panel-proxied GUI is same-origin with
		// both — that is the only arrangement where this can work, so every
		// lookup degrades to the panel's default wallpaper and then to a static
		// gradient instead of throwing.
		// ------------------------------------------------------------------

		/** The panel's own key for the selected wallpaper (`web/src/wallpaper.ts`). */
		const WALLPAPER_KEY = "hdsl.wallpaper";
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
		 * Fills are deliberately low-alpha: the app frame, the sidebar column and
		 * the sidebar root each paint `specific-sidebar-fill`, so three 0.34
		 * layers compose to a readable ~0.71 glass instead of three 0.86 whites.
		 */
		const TOKENS = {
			// Accent: the panel's seed #5C6BC0, primary #4352A5.
			"--dsw-alias-state-business-primary": { light: "#4E5CBF", dark: "#8E9BFF" },
			"--dsw-alias-state-business-tertiary": { light: "rgba(92,107,192,0.16)", dark: "rgba(142,155,255,0.18)" },
			"--dsw-alias-brand-primary": { light: "#5C6BC0", dark: "#B9C2FF" },
			"--dsw-alias-brand-text": { light: "#3B4A9E", dark: "#C9D0FF" },
			"--dsw-alias-button-primary-fill": { light: "#4352A5", dark: "#4E5CBF" },
			"--dsw-alias-button-primary-hover": { light: "#4E5CBF", dark: "#5C6BC0" },
			"--dsw-alias-label-primary-inverted": { light: "#FFFFFF", dark: "#0F1230" },

			// Canvas and glass. `bg-base` is the content column behind the
			// conversation; `specific-sidebar-fill` is painted by the frame *and*
			// the sidebar, hence the low alpha.
			"--dsw-alias-bg-base": { light: "rgba(251,248,255,0.62)", dark: "rgba(16,17,24,0.62)" },
			"--dsw-alias-bg-layer-1": { light: "rgba(251,248,255,0.84)", dark: "rgba(22,23,31,0.78)" },
			"--dsw-alias-bg-layer-2": { light: "rgba(246,243,252,0.88)", dark: "rgba(28,28,37,0.82)" },
			"--dsw-alias-bg-layer-3": { light: "rgba(240,237,248,0.90)", dark: "rgba(35,35,45,0.86)" },
			"--dsw-alias-bg-overlay": { light: "rgba(251,248,255,0.92)", dark: "rgba(16,17,24,0.92)" },
			"--dsw-specific-sidebar-fill": { light: "rgba(250,249,255,0.55)", dark: "rgba(16,17,26,0.55)" },
			"--dsw-specific-bubble": { light: "rgba(92,107,192,0.12)", dark: "rgba(142,155,255,0.14)" },
			"--dsw-specific-bubble-highlight": { light: "rgba(92,107,192,0.20)", dark: "rgba(142,155,255,0.22)" },
			"--dsw-specific-input-major": { light: "rgba(255,255,255,0.86)", dark: "rgba(24,25,34,0.86)" },
			"--dsw-specific-tip": { light: "rgba(244,242,252,0.90)", dark: "rgba(30,30,40,0.90)" },
			"--dsw-specific-menu": { light: "rgba(255,255,255,0.80)", dark: "rgba(26,27,36,0.80)" },
			"--dsw-menu-surface-fill": { light: "rgba(255,255,255,0.80)", dark: "rgba(26,27,36,0.80)" },
			"--dsw-menu-backdrop-filter": { light: "blur(28px) saturate(160%)", dark: "blur(28px) saturate(160%)" },

			// Sidebar rows: the panel's tinted pills instead of flat grey blocks.
			"--dsw-specific-sidebar-nav-item-active": { light: "rgba(92,107,192,0.16)", dark: "rgba(142,155,255,0.16)" },
			"--dsw-specific-sidebar-nav-item-active-accent": { light: "rgba(92,107,192,0.10)", dark: "rgba(142,155,255,0.12)" },
			"--dsw-specific-sidebar-nav-item-hover": { light: "rgba(92,107,192,0.08)", dark: "rgba(142,155,255,0.10)" },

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
			"--dsw-alias-interactive-bg-hover": { light: "rgba(92,107,192,0.08)", dark: "rgba(142,155,255,0.10)" },
			"--dsw-alias-interactive-bg-hover-solid": { light: "rgba(92,107,192,0.10)", dark: "rgba(142,155,255,0.12)" },
			"--dsw-alias-interactive-bg-active": { light: "rgba(92,107,192,0.14)", dark: "rgba(142,155,255,0.16)" },
			"--dsw-alias-markdown-code-block": { light: "rgba(244,242,252,0.72)", dark: "rgba(26,26,34,0.72)" },

			// HMCL's tighter corner scale (4–10px, not the harness's 12px).
			"--dsw-radius-sm": { light: "4px", dark: "4px" },
			"--dsw-radius-md": { light: "6px", dark: "6px" },
			"--dsw-radius-lg": { light: "8px", dark: "8px" },
			"--dsw-radius-xl": { light: "10px", dark: "10px" },
			"--dsw-radius-panel": { light: "8px", dark: "8px" },

			// Typography: the panel's CJK-first stack, body and code roles.
			"--dsw-font-family": { light: FONT_STACK, dark: FONT_STACK },
			"--dsw-font-family-brand": { light: FONT_STACK, dark: FONT_STACK },
			"--dsh-font-family-text-default": { light: FONT_STACK, dark: FONT_STACK },
		};

		/// The panel's own look, restated where tokens cannot reach: its 40px indigo
		/// title bar is the browser chrome's business, but the *chat* signature is
		/// the indigo user bubble (`--monet-primary-container`, asymmetric 14/4
		/// corners), the 12px white composer card and the 4px-radius cards. Those
		/// three are classes, not tokens, so they are matched by their stable
		/// suffix — a renamed class makes a rule inert, never wrong.
		const STYLE_TEXT = [
			"html, body { background-color: transparent !important; }",
			"body {",
				"--hdsl-skin-wash: rgba(251, 248, 255, 0.38);",
				"background-image:",
					"linear-gradient(var(--hdsl-skin-wash), var(--hdsl-skin-wash)),",
					"var(--hdsl-skin-wallpaper, linear-gradient(160deg, #EEF0FF 0%, #FBF8FF 48%, #F6F1FF 100%));",
				"background-size: cover, cover;",
				"background-position: center bottom, center bottom;",
				"background-repeat: no-repeat, no-repeat;",
				"background-attachment: fixed, fixed;",
			"}",
			"body[data-ds-dark-theme] {",
				"--hdsl-skin-wash: rgba(18, 19, 24, 0.46);",
				"background-image:",
					"linear-gradient(var(--hdsl-skin-wash), var(--hdsl-skin-wash)),",
					"var(--hdsl-skin-wallpaper, linear-gradient(160deg, #1B1C22 0%, #121318 55%, #191527 100%));",
			"}",
			// The sidebar column paints its own token; this only adds the frost.
			'[class*="sidebarCol"] { -webkit-backdrop-filter: blur(14px) saturate(108%); backdrop-filter: blur(14px) saturate(108%); }',

			// HDSL's user bubble: solid primary-container, near-white text, the
			// 14/4 asymmetric corners. The harness bubble is a token fill, so the
			// text and the inner code/inline styles have to be re-stated with it.
			'[class*="_bubble"] {',
				"background: #5C6BC0;",
				"color: #F8F6FF;",
				"border-radius: 14px 4px 14px 14px;",
			"}",
			'[class*="_bubble"] :is(p, span, li, strong, em, a, code) { color: inherit; }',
			'[class*="_bubble"] code { background: rgba(255, 255, 255, 0.18); }',
			'[class*="_bubble"] a { text-decoration: underline; }',

			// HDSL's composer: a 12px card with a hairline border and a focus ring
			// in the seed colour.
			'[class*="composerStack"] {',
				"background: rgba(255, 255, 255, 0.86);",
				"border: 1px solid var(--dsw-alias-border-l2);",
				"border-radius: 12px;",
				"box-shadow: 0 1px 3px rgba(0, 0, 0, 0.06);",
			"}",
			'body[data-ds-dark-theme] [class*="composerStack"] { background: rgba(24, 25, 34, 0.86); }',
			'[class*="composerStack"]:focus-within {',
				"border-color: var(--dsw-alias-state-business-primary);",
				"box-shadow: 0 0 0 1px rgba(92, 107, 192, 0.45);",
			"}",
			"::selection { background: rgba(92, 107, 192, 0.28); }",
		].join("\n");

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

		function apply(ctx) {
			ctx.effect(() => {
				const style = document.createElement("style");
				style.setAttribute("data-hdsl-skin", "");
				style.textContent = STYLE_TEXT;
				document.head.appendChild(style);

				const releaseTokens = ctx.theme.overrideTokens("@nas200-timmy/dsh-hdsl-skin", TOKENS);

				const onStorage = (event) => {
					if (!event || event.key === null || event.key === WALLPAPER_KEY) void refresh();
				};
				const onVisibility = () => {
					if (!document.hidden) void refresh();
				};
				window.addEventListener("storage", onStorage);
				document.addEventListener("visibilitychange", onVisibility);
				// The panel is usually another tab, which `storage` already covers;
				// this only catches a same-tab change and a missed event.
				const timer = setInterval(() => {
					if (!document.hidden) void refresh();
				}, 180000);

				void refresh();

				return () => {
					clearInterval(timer);
					window.removeEventListener("storage", onStorage);
					document.removeEventListener("visibilitychange", onVisibility);
					releaseTokens();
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
