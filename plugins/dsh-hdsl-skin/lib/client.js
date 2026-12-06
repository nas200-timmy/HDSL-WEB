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
		// 2. One stylesheet — the panel's own rules that tokens cannot express:
		//    the indigo user bubble and the indigo title bar. (The harness
		//    composer is left alone on purpose: its own card fits this layout
		//    better than the panel's 12px box.)
		// 3. A tiny DOM pass — the harness has no single "app header" class we
		//    could express as a token, and its sidebar width is an inline grid
		//    column. Both are found structurally (topmost wide header inside the
		//    centre column; the grid that holds `sidebarCol`) and tagged with a
		//    stable class / one inline override, then re-applied if the app
		//    re-renders. Every step is best-effort: a build that renames things
		//    loses the decoration, never the page.
		// ------------------------------------------------------------------

		/** The panel's own key for the selected wallpaper (`web/src/wallpaper.ts`). */
		const WALLPAPER_KEY = "hdsl.wallpaper";
		/** CSS variable the stylesheet below reads; set only once an image loads. */
		const WALLPAPER_VAR = "--hdsl-skin-wallpaper";
		/** The panel's fallback wallpaper id/url (its `DEFAULT_WALLPAPER`). */
		const FALLBACK_ID = "builtin-2021-08-26";
		const FALLBACK_PATH = "/assets-img/wallpapers/2021-08-26.jpg";
		/** Marker class the stylesheet paints (title bar). */
		const TITLEBAR_CLASS = "hdsl-titlebar";
		/** The panel's fixed sidebar width (`web/src/styles/layout.css .sidebar-main`). */
		const SIDEBAR_WIDTH = 200;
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
			// Accent: the panel's seed #5C6BC0, primary #4352A5.
			"--dsw-alias-state-business-primary": { light: "#4E5CBF", dark: "#8E9BFF" },
			"--dsw-alias-state-business-tertiary": { light: "rgba(92,107,192,0.16)", dark: "rgba(142,155,255,0.18)" },
			"--dsw-alias-brand-primary": { light: "#5C6BC0", dark: "#B9C2FF" },
			"--dsw-alias-brand-text": { light: "#3B4A9E", dark: "#C9D0FF" },
			"--dsw-alias-button-primary-fill": { light: "#4352A5", dark: "#4E5CBF" },
			"--dsw-alias-button-primary-hover": { light: "#4E5CBF", dark: "#5C6BC0" },
			"--dsw-alias-label-primary-inverted": { light: "#FFFFFF", dark: "#0F1230" },

			// Canvas and glass. `bg-base` is the content column; the frame, the
			// sidebar column and the sidebar root each paint `specific-sidebar-fill`,
			// so three 0.55 layers compose to the panel's ~50% frosted look.
			"--dsw-alias-bg-base": { light: "rgba(251,248,255,0.55)", dark: "rgba(16,17,24,0.58)" },
			"--dsw-alias-bg-layer-1": { light: "rgba(251,248,255,0.84)", dark: "rgba(22,23,31,0.78)" },
			"--dsw-alias-bg-layer-2": { light: "rgba(246,243,252,0.88)", dark: "rgba(28,28,37,0.82)" },
			"--dsw-alias-bg-layer-3": { light: "rgba(240,237,248,0.90)", dark: "rgba(35,35,45,0.86)" },
			"--dsw-alias-bg-overlay": { light: "rgba(251,248,255,0.92)", dark: "rgba(16,17,24,0.92)" },
			"--dsw-specific-sidebar-fill": { light: "rgba(250,249,255,0.40)", dark: "rgba(16,17,26,0.44)" },
			"--dsw-specific-bubble": { light: "#5C6BC0", dark: "#5C6BC0" },
			"--dsw-specific-bubble-highlight": { light: "#6B78D6", dark: "#6B78D6" },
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
			"  --hdsl-skin-wash: rgba(251, 248, 255, 0.30);",
			"  background-image:",
			"    linear-gradient(var(--hdsl-skin-wash), var(--hdsl-skin-wash)),",
			"    var(--hdsl-skin-wallpaper, linear-gradient(160deg, #EEF0FF 0%, #FBF8FF 48%, #F6F1FF 100%));",
			"  background-size: cover, cover;",
			"  background-position: center bottom, center bottom;",
			"  background-repeat: no-repeat, no-repeat;",
			"  background-attachment: fixed, fixed;",
			"}",
			"body[data-ds-dark-theme] {",
			"  --hdsl-skin-wash: rgba(18, 19, 24, 0.40);",
			"  background-image:",
			"    linear-gradient(var(--hdsl-skin-wash), var(--hdsl-skin-wash)),",
			"    var(--hdsl-skin-wallpaper, linear-gradient(160deg, #1B1C22 0%, #121318 55%, #191527 100%));",
			"}",

			// Sidebar: square and frosted, the panel's `.sidebar-main`. The width
			// is pinned by the DOM pass below; this only owns the shape.
			'[class*="sidebarCol"] {',
			"  border-radius: 0 !important;",
			"  -webkit-backdrop-filter: blur(14px) saturate(108%);",
			"  backdrop-filter: blur(14px) saturate(108%);",
			"}",
			'[class*="sidebarCol"] > * { border-radius: 0 !important; }',

			// Title bar: the panel's 40px indigo strip, with its white tab strip
			// below it (the panel's brand tabs are a white bar with a primary
			// underline, and the harness keeps its 对话/轨迹 tabs in the header).
			".hdsl-titlebar {",
			"  background: #5C6BC0 !important;",
			"  border-bottom: none !important;",
			"  min-height: 0 !important;",
			"  padding: 0 16px 0 20px !important;",
			"  color: #F8F6FF !important;",
			"}",
			'.hdsl-titlebar [class*="titleRow"] { min-height: 40px !important; }',
			'.hdsl-titlebar [class*="titleRow"] *, .hdsl-titlebar [class*="headerActions"] *, .hdsl-titlebar [class*="headerCorner"] * { color: #F8F6FF !important; }',
			".hdsl-titlebar svg { color: #F8F6FF !important; }",
			".hdsl-titlebar button:hover, .hdsl-titlebar a:hover { background: rgba(255, 255, 255, 0.14) !important; border-radius: 6px; }",
			'.hdsl-titlebar [class*="tabs"] {',
			"  margin: 0 -16px 0 -20px !important;",
			"  padding: 2px 20px 0 !important;",
			"  background: rgba(251, 248, 255, 0.94) !important;",
			"  border-bottom: 1px solid rgba(70, 72, 100, 0.12) !important;",
			"}",
			'.hdsl-titlebar [class*="tabs"] [class*="tab"] {',
			"  color: #5B5C68 !important;",
			"  font-size: 12px !important;",
			"  padding-bottom: 6px !important;",
			"}",
			'.hdsl-titlebar [class*="tabActive"] { color: #4352A5 !important; }',
			'.hdsl-titlebar [class*="tabActive"]::after {',
			'  content: ""; position: absolute; left: 0; right: 0; bottom: -1px; height: 2px; background: #4352A5;',
			"}",

			// The panel's filled "新建会话" button, not a translucent card row.
			'[class*="_newSession"] {',
			"  background: #4352A5 !important;",
			"  color: #F8F6FF !important;",
			"  border: 1px solid transparent !important;",
			"  border-radius: 4px !important;",
			"}",
			'[class*="_newSession"] * { color: #F8F6FF !important; }',
			'[class*="_newSession"]:hover { background: #4E5CBF !important; }',

			// User bubble: the panel's solid primary-container with near-white text
			// and its asymmetric 14/4 corners (`.chat-msg.user .chat-bubble`).
			'[class*="_bubble"] {',
			"  background: #5C6BC0 !important;",
			"  color: #F8F6FF !important;",
			"  border-radius: 14px 4px 14px 14px !important;",
			"}",
			'[class*="_bubble"] :is(p, span, li, strong, em, a) { color: inherit !important; }',
			'[class*="_bubble"] code { background: rgba(255, 255, 255, 0.18) !important; color: inherit !important; }',
			'[class*="_bubble"] a { text-decoration: underline; }',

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

		// ------------------------------------------------------------------
		// DOM pass
		// ------------------------------------------------------------------

		/** The frame's inline grid before we pinned it, so it can be undone. */
		let gridFrame = null;
		let gridBefore = null;
		let decorateTimer = 0;

		/** Topmost wide header inside the centre column — the app's title bar. */
		function titlebar() {
			if (!document.querySelector || !document.querySelectorAll) return null;
			const centre = document.querySelector('[class*="centerCol"]');
			if (!centre) return null;
			const headers = centre.querySelectorAll('[class*="header"]');
			for (const header of headers) {
				if (header.classList && header.classList.contains(TITLEBAR_CLASS)) return header;
				try {
					const rect = header.getBoundingClientRect();
					if (rect.width > 240 && rect.height > 24 && rect.height < 160 && rect.top >= 0 && rect.top < 120) {
						return header;
					}
				} catch (error) {
					// Detached or zero-size nodes are not the title bar.
				}
			}
			return null;
		}

		/** Paint the title bar and pin the sidebar to the panel's geometry. */
		function decorate() {
			try {
				const bar = titlebar();
				if (bar && bar.classList) bar.classList.add(TITLEBAR_CLASS);
			} catch (error) {
				// Decoration only.
			}
			try {
				pinSidebar();
			} catch (error) {
				// Decoration only.
			}
		}

		function pinSidebar() {
			if (!document.querySelector) return;
			const column = document.querySelector('[class*="sidebarCol"]');
			if (!column) return;
			const frame = column.parentElement;
			const right = document.querySelector("[data-rightbar-col]");
			const rightWidth = right ? right.getBoundingClientRect().width : 0;
			if (frame && frame.style && rightWidth < 8) {
				if (gridFrame !== frame) {
					gridFrame = frame;
					gridBefore = frame.style.getPropertyValue("grid-template-columns");
				}
				frame.style.setProperty(
					"grid-template-columns",
					SIDEBAR_WIDTH + "px minmax(0, 1fr) 0px",
					"important",
				);
			} else if (gridFrame && rightWidth >= 8) {
				// The right sidebar is open: hand the grid back to the app.
				gridFrame.style.removeProperty("grid-template-columns");
				gridBefore = null;
				gridFrame = null;
			}
			const handles = document.querySelectorAll('[class*="handle"]');
			for (const handle of handles) {
				try {
					if (getComputedStyle(handle).cursor === "col-resize") {
						handle.style.setProperty("display", "none", "important");
					}
				} catch (error) {
					// A hidden resize handle is not worth a failure.
				}
			}
		}

		/** Coalesce the mutation stream into one decoration pass. */
		function scheduleDecorate() {
			if (decorateTimer) return;
			decorateTimer = setTimeout(() => {
				decorateTimer = 0;
				decorate();
			}, 200);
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

				let observer = null;
				if (typeof MutationObserver === "function") {
					observer = new MutationObserver(scheduleDecorate);
					try {
						observer.observe(document.body, { childList: true, subtree: true });
					} catch (error) {
						observer = null;
					}
				}
				// React may rewrite the inline grid without replacing nodes, which
				// the observer cannot see cheaply; a slow tick re-pins it.
				const decorTimer = setInterval(decorate, 2000);
				const onResize = () => decorate();
				window.addEventListener("resize", onResize);
				decorate();

				void refresh();

				return () => {
					clearInterval(timer);
					clearInterval(decorTimer);
					if (decorateTimer) {
						clearTimeout(decorateTimer);
						decorateTimer = 0;
					}
					window.removeEventListener("storage", onStorage);
					window.removeEventListener("resize", onResize);
					document.removeEventListener("visibilitychange", onVisibility);
					if (observer) observer.disconnect();
					if (gridFrame) {
						try {
							if (gridBefore) {
								gridFrame.style.setProperty("grid-template-columns", gridBefore);
							} else {
								gridFrame.style.removeProperty("grid-template-columns");
							}
						} catch (error) {
							// ignore
						}
						gridFrame = null;
						gridBefore = null;
					}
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
