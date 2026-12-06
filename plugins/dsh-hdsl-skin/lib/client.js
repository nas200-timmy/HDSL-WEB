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

		/** One `{ light, dark }` pair per token — the service rejects a bare string. */
		const TOKENS = {
			// Canvas and surfaces: the wallpaper lives on `body`, so every layer
			// above it becomes translucent rather than opaque.
			"--dsw-alias-bg-base": { light: "transparent", dark: "transparent" },
			"--dsw-alias-bg-layer-1": { light: "rgba(251,248,255,0.86)", dark: "rgba(18,19,24,0.82)" },
			"--dsw-alias-bg-layer-2": { light: "rgba(245,242,250,0.90)", dark: "rgba(31,31,37,0.86)" },
			"--dsw-alias-bg-layer-3": { light: "rgba(239,237,245,0.94)", dark: "rgba(38,38,45,0.90)" },
			"--dsw-alias-bg-overlay": { light: "rgba(251,248,255,0.92)", dark: "rgba(18,19,24,0.92)" },
			"--dsw-specific-sidebar-fill": { light: "rgba(251,248,255,0.74)", dark: "rgba(18,19,24,0.66)" },

			// Text and lines: Monet on-surface / on-surface-variant / outline.
			"--dsw-alias-label-primary": { light: "#1B1B21", dark: "#E3E1E9" },
			"--dsw-alias-label-secondary": { light: "#454651", dark: "#C7C5D0" },
			"--dsw-alias-label-dimmed": { light: "rgba(69,70,81,0.62)", dark: "rgba(199,197,208,0.62)" },
			"--dsw-alias-border-l1": { light: "rgba(118,118,131,0.18)", dark: "rgba(199,197,208,0.14)" },
			"--dsw-alias-border-l2": { light: "rgba(118,118,131,0.30)", dark: "rgba(199,197,208,0.26)" },

			// Accent: the panel's seed #5C6BC0 (indigo), primary #4352A5.
			"--dsw-alias-brand-primary": { light: "#5C6BC0", dark: "#BAC3FF" },
			"--dsw-alias-brand-primary-invert": { light: "#FFFFFF", dark: "#101432" },
			"--dsw-alias-button-primary-fill": { light: "#4352A5", dark: "#4E5CBF" },
			"--dsw-alias-button-primary-hover": { light: "#4E5CBF", dark: "#5C6BC0" },
			"--dsw-alias-interactive-bg-hover": { light: "rgba(92,107,192,0.08)", dark: "rgba(186,195,255,0.12)" },
			"--dsw-alias-interactive-bg-active": { light: "rgba(92,107,192,0.14)", dark: "rgba(186,195,255,0.20)" },

			// HMCL's tighter corner scale (4–10px, not the harness's 12px).
			"--dsw-radius-sm": { light: "4px", dark: "4px" },
			"--dsw-radius-md": { light: "6px", dark: "6px" },
			"--dsw-radius-lg": { light: "8px", dark: "8px" },
			"--dsw-radius-xl": { light: "10px", dark: "10px" },
			"--dsw-radius-panel": { light: "8px", dark: "8px" },

			// Typography: the panel's CJK-first stack, body and code roles.
			"--dsw-font-family": { light: FONT_STACK, dark: FONT_STACK },
			"--dsh-font-family-text-default": { light: FONT_STACK, dark: FONT_STACK },
		};

		const STYLE_TEXT = [
			"html, body { background-color: transparent !important; }",
			"body {",
			"  background-image: var(" + WALLPAPER_VAR + ", linear-gradient(160deg, #EEF0FF 0%, #FBF8FF 48%, #F6F1FF 100%));",
			"  background-size: cover;",
			"  background-position: center bottom;",
			"  background-repeat: no-repeat;",
			"  background-attachment: fixed;",
			"}",
			"body[data-ds-dark-theme] {",
			"  background-image: var(" + WALLPAPER_VAR + ", linear-gradient(160deg, #1B1C22 0%, #121318 55%, #191527 100%));",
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
