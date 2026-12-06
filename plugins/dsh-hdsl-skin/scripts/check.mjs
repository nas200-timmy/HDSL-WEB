#!/usr/bin/env node
/**
 * Offline check for the HDSL-web skin.
 *
 * No dependencies on purpose (the repository's first-party contract): the
 * harness side is a syntax check, the browser side runs in a stub DOM and must
 * prove three things — it registers as the package the host will look for, it
 * stacks a per-mode token layer, and it resolves the panel's wallpaper (then
 * survives a panel that is not there).
 */

import { readFileSync, existsSync } from "node:fs";
import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";
import vm from "node:vm";

const root = dirname(dirname(fileURLToPath(import.meta.url)));
const pkg = JSON.parse(readFileSync(join(root, "package.json"), "utf8"));

let failures = 0;
function check(name, run) {
	try {
		run();
		console.log(`ok   ${name}`);
	} catch (error) {
		failures += 1;
		console.error(`FAIL ${name}: ${error.message}`);
	}
}

function equal(actual, expected, what) {
	if (actual !== expected) {
		throw new Error(`${what}: expected ${JSON.stringify(expected)}, got ${JSON.stringify(actual)}`);
	}
}

function truthy(value, what) {
	if (!value) throw new Error(`${what}: expected a truthy value`);
}

function includes(haystack, needle, what) {
	if (!String(haystack).includes(needle)) {
		throw new Error(`${what}: ${JSON.stringify(needle)} not found`);
	}
}

// ---- manifest ------------------------------------------------------------

check("manifest declares the client half, the bundle patch and no runtime deps", () => {
	equal(pkg.name, "@nas200-timmy/dsh-hdsl-skin", "name");
	truthy(pkg.version, "version");
	equal(pkg.dsh.client.platform, "web", "dsh.client.platform");
	equal(pkg.dsh.bundle.patch, "./cordis.patch.yml", "dsh.bundle.patch");
	equal(pkg.dependencies, undefined, "dependencies");
	equal(pkg.exports["./client"].default, "./lib/client.js", "exports./client");
	for (const file of ["lib/client.js", "lib/index.js", "cordis.patch.yml", "NOTICE", "LICENSE"]) {
		if (!existsSync(join(root, file))) throw new Error(`missing ${file}`);
	}
});

check("the bundle patch inserts exactly one row, named after the package", () => {
	const patch = readFileSync(join(root, "cordis.patch.yml"), "utf8");
	const names = [...patch.matchAll(/name:\s*'([^']+)'/g)].map((m) => m[1]);
	equal(names.length, 1, "row count");
	equal(names[0], pkg.name, "row name");
	includes(patch, "id: hdsl-skin", "row id");
});

// ---- syntax --------------------------------------------------------------

for (const file of ["lib/index.js", "lib/client.js", "scripts/check.mjs"]) {
	check(`node --check ${file}`, () => {
		execFileSync(process.execPath, ["--check", join(root, file)], { stdio: "pipe" });
	});
}

// ---- browser half under a stub DOM --------------------------------------

function classList() {
	const set = new Set();
	return {
		add: (name) => set.add(name),
		remove: (name) => set.delete(name),
		contains: (name) => set.has(name),
		names: () => [...set],
	};
}

function stubEnvironment({ wallpaper = "custom-1", list, failFetch = false, dom, computedStyle, palette = null } = {}) {
	const listeners = { window: new Map(), document: new Map() };
	const elements = [];
	const variables = new Map();
	let loaded = null;
	let released = false;
	let disposed = false;

	const documentElement = {
		style: {
			setProperty(name, value) {
				variables.set(name, value);
			},
			removeProperty(name) {
				variables.delete(name);
			},
		},
	};

	const document = {
		body: {
			classList: classList(),
			children: [],
			appendChild(node) {
				this.children.push(node);
				node.appended = true;
			},
			insertBefore(node, before) {
				const index = before ? this.children.indexOf(before) : -1;
				if (index < 0) this.children.push(node);
				else this.children.splice(index, 0, node);
				node.appended = true;
			},
		},
		getElementById(id) {
			return elements.find((node) => node.id === id && !node.removed) || null;
		},
		querySelector: () => null,
		querySelectorAll: () => [],
		head: {
			appendChild(node) {
				node.appended = true;
			},
		},
		documentElement,
		hidden: false,
		createElement(tag) {
			const node = {
				tag: tag,
				id: "",
				className: "",
				textContent: "",
				attributes: new Map(),
				appended: false,
				removed: false,
				classList: classList(),
				children: [],
				setAttribute(name, value) {
					this.attributes.set(name, value);
				},
				appendChild(child) {
					this.children.push(child);
					child.parent = this;
				},
				cloneNode() {
					return { clone: true, classList: classList() };
				},
				remove() {
					this.removed = true;
				},
			};
			elements.push(node);
			return node;
		},
		addEventListener(type, handler) {
			listeners.document.set(type, handler);
		},
		removeEventListener(type) {
			listeners.document.delete(type);
		},
	};

	if (dom) dom(document);

	const window = {
		__ModuleLoader__: {
			load(entry) {
				loaded = entry;
			},
		},
		addEventListener(type, handler) {
			listeners.window.set(type, handler);
		},
		removeEventListener(type) {
			listeners.window.delete(type);
		},
	};

	const fetch = async (url) => {
		equal(url, "/api/wallpapers", "wallpaper API path");
		if (failFetch) throw new Error("no panel here");
		return {
			ok: true,
			async json() {
				return { wallpapers: list };
			},
		};
	};

	class Image {
		set src(value) {
			this._src = value;
			setTimeout(() => this.onload && this.onload(), 0);
		}
		get src() {
			return this._src;
		}
	}

	return {
		globals: {
			window,
			document,
			MutationObserver: class {
				observe() {}
				disconnect() {}
			},
			getComputedStyle: (element) =>
				computedStyle ? computedStyle(element) : { cursor: "auto" },
			location: { origin: "https://panel.example" },
			localStorage: {
				getItem(key) {
					if (key === "hdsl.wallpaper") return wallpaper;
					if (key === "hdsl.theme.palette" && palette) return JSON.stringify(palette);
					return null;
				},
			},
			fetch,
			Image,
			// The real timer would keep the process alive; the dispose path only
			// needs the handle to be clearable.
			setInterval: () => 1,
			clearInterval: () => {},
			clearTimeout: () => {},
			setTimeout,
		},
		get loaded() {
			return loaded;
		},
		elements,
		variables,
		listeners,
		markReleased() {
			released = true;
		},
		get released() {
			return released;
		},
		set disposed(value) {
			disposed = value;
		},
		get disposed() {
			return disposed;
		},
	};
}

async function runClient(environment) {
	const saved = {};
	for (const [key, value] of Object.entries(environment.globals)) {
		saved[key] = globalThis[key];
		globalThis[key] = value;
	}
	const restore = () => {
		for (const [key, value] of Object.entries(saved)) {
			if (value === undefined) delete globalThis[key];
			else globalThis[key] = value;
		}
	};

	try {
		const source = readFileSync(join(root, "lib/client.js"), "utf8");
		vm.runInThisContext(source, { filename: "lib/client.js" });
		truthy(environment.loaded, "module registration");

		const captured = { source: null, tokens: null };
		const exports = environment.loaded.factory(() => {
			throw new Error("the skin must not require any module");
		});
		const ctx = {
			effect(run) {
				ctx.cleanup = run();
			},
			theme: {
				overrideTokens(source, tokens) {
					captured.source = source;
					captured.tokens = tokens;
					return () => environment.markReleased();
				},
			},
		};
		exports.apply(ctx);
		await new Promise((resolve) => setTimeout(resolve, 30));
		return { exports, captured, ctx, restore };
	} catch (error) {
		restore();
		throw error;
	}
}

const list = [
	{ id: "custom-1", url: "/api/wallpapers/custom-1" },
	{ id: "builtin-2021-08-26", url: "assets-img/wallpapers/2021-08-26.jpg" },
];

const panel = stubEnvironment({ wallpaper: "custom-1", list });
const run = await runClient(panel);

check("registers under the package name", () => {
	equal(panel.loaded.id, pkg.name, "bundle id");
});

check("waits for the theme service", () => {
	truthy(run.exports.inject.includes("theme"), "inject includes theme");
});

check("stacks a per-mode token layer", () => {
	truthy(run.captured.tokens, "tokens captured");
	equal(run.captured.source, pkg.name, "override source");
	for (const token of [
		"--dsw-alias-bg-layer-1",
		"--dsw-alias-state-business-primary",
		"--dsw-alias-brand-primary",
		// The accent the components actually read: the send button, links and
		// active rows. Overriding only `brand-primary` is what made the first
		// build look untouched.
		"--dsw-specific-bubble",
		"--dsw-specific-bubble",
		"--dsw-radius-md",
	]) {
		const value = run.captured.tokens[token];
		truthy(value, `${token} present`);
		truthy(value.light, `${token}.light`);
		truthy(value.dark, `${token}.dark`);
		if (token === "--dsw-alias-state-business-primary") {
			includes(value.light, "var(--hdsl-accent)", "accent follows the panel palette");
		}
	}
});

check("injects one stylesheet that owns the wallpaper", () => {
	const style = panel.elements.find((node) => node.tag === "style");
	truthy(style, "style element");
	truthy(style.appended, "style appended");
	equal(style.attributes.get("data-hdsl-skin"), "", "style marker");
	includes(style.textContent, "--hdsl-skin-wallpaper", "wallpaper variable");
	includes(style.textContent, "--hdsl-skin-wash", "wallpaper wash");
	includes(style.textContent, "body[data-ds-dark-theme]", "dark fallback");
	includes(style.textContent, "_bubble", "indigo user bubble");
	includes(style.textContent, "#hdsl-topbar", "full-width top bar");
	includes(style.textContent, "--hdsl-seed", "seed variable");
	includes(style.textContent, "color-mix", "seed-derived accents");
	includes(style.textContent, "brightness(0) invert(1)", "logo inverted for the bar");
	includes(style.textContent, "flex: 0 0 40px", "bar participates in the body's flow");
	includes(style.textContent, "hdsl-brand", "logo holder");
	includes(style.textContent, "hdsl-logo-text", "wordmark set by the skin");
	includes(style.textContent, "_newSession", "filled primary button");
	truthy(!style.textContent.includes("composerStack"),
		"the harness composer must be left alone");
	truthy(!style.textContent.includes("_sessionRow"),
		"the session list keeps the harness's own rows");
	truthy(!style.textContent.includes("hdsl-topbar-shift"),
		"the app must align itself, not be offset by the plugin");
	truthy(!style.textContent.includes(".hdsl-titlebar"),
		"the in-column title bar painting is gone");
});

check("applies the panel's selected wallpaper", () => {
	equal(
		panel.variables.get("--hdsl-skin-wallpaper"),
		'url("https://panel.example/api/wallpapers/custom-1")',
		"wallpaper variable",
	);
});

// The whole point of the palette export: the bar/bubble/accent must be the
// panel's resolved roles, not a color-mix approximation of the raw seed.
const handed = stubEnvironment({
	list,
	palette: {
		seed: "#E1540C",
		light: { primary: "#A33800", onPrimary: "#FFFFFF", primaryContainer: "#CC4900", onPrimaryContainer: "#FFFBFF" },
		dark: { primary: "#FFB599", onPrimary: "#5A1B00", primaryContainer: "#F5621D", onPrimaryContainer: "#350D00" },
	},
});
const handedRun = await runClient(handed);

check("restates the panel's exported palette verbatim", () => {
	const style = handed.elements.find((node) => node.id === "hdsl-skin-palette");
	truthy(style, "palette style element");
	truthy(style.appended, "palette style appended");
	includes(style.textContent, "--hdsl-topbar: #CC4900", "top bar is the panel's primaryContainer");
	includes(style.textContent, "--hdsl-accent: #A33800", "accent is the panel's primary");
	includes(style.textContent, "--hdsl-bubble: #CC4900", "bubble is the panel's primaryContainer");
	includes(style.textContent, "--hdsl-on-bubble: #FFFBFF", "bubble text is onPrimaryContainer");
	includes(style.textContent, "body[data-ds-dark-theme]", "dark palette block");
	includes(style.textContent, "--hdsl-topbar: #F5621D", "dark top bar");
	// #FFFBFF is light → the cloned mark is inverted to white on the light bar…
	includes(style.textContent, "filter: brightness(0) invert(1);", "light-mode logo inverted");
	// …but #350D00 is dark text on a bright bar: no inversion there.
	includes(style.textContent, "filter: brightness(0);", "dark-mode logo stays dark");
	handedRun.ctx.cleanup();
	truthy(style.removed, "palette style removed on dispose");
	handedRun.restore();
});

check("dispose removes the stylesheet, the variable and the token layer", () => {
	truthy(typeof run.ctx.cleanup === "function", "disposer");
	run.ctx.cleanup();
	const style = panel.elements.find((node) => node.tag === "style");
	truthy(style.removed, "style removed");
	equal(panel.variables.get("--hdsl-skin-wallpaper"), undefined, "variable removed");
	truthy(panel.released, "token layer released");
	run.restore();
});

const orphan = stubEnvironment({ wallpaper: "", list, failFetch: true });
const orphanRun = await runClient(orphan);

check("falls back to the panel's default wallpaper when the panel is absent", () => {
	equal(
		orphan.variables.get("--hdsl-skin-wallpaper"),
		'url("https://panel.example/assets-img/wallpapers/2021-08-26.jpg")',
		"fallback wallpaper",
	);
	orphanRun.ctx.cleanup();
	orphanRun.restore();
});

const fakeBrand = {
	cloneNode: () => ({
		clone: "mark",
		textContent: "",
		classList: classList(),
		querySelectorAll: () => [{}],
	}),
};
const fakeFrame = { classList: classList() };

const topper = stubEnvironment({
	list,
	dom: (document) => {
		document.querySelector = (selector) => {
			if (selector.includes("brandMark") || selector.includes("brand")) return fakeBrand;
			return null;
		};
	},
});
const topperRun = await runClient(topper);
const topperDocument = topper.globals.document;

check("mounts the full-width top bar as the body's first row", () => {
	const bar = topperDocument.getElementById("hdsl-topbar");
	truthy(bar, "top bar mounted");
	truthy(bar.appended, "top bar appended to body");
	equal(topperDocument.body.children[0], bar, "top bar is the body's first row");
	truthy(topperDocument.body.classList.contains("hdsl-topbar-on"), "sidebar brand row hidden");
	const holder = bar.children[0];
	truthy(holder, "brand holder");
	equal(holder.children.length, 2, "the mark plus the skin's own wordmark");
	equal(bar.children.length, 1, "nothing else is cloned into the bar");
});

check("dispose removes the top bar and restores the sidebar brand", () => {
	topperRun.ctx.cleanup();
	equal(topperDocument.getElementById("hdsl-topbar"), null, "top bar removed");
	truthy(!topperDocument.body.classList.contains("hdsl-topbar-on"), "brand row restored");
	topperRun.restore();
});

if (failures > 0) {
	console.error(`\n${failures} check(s) failed`);
	process.exit(1);
}
console.log("\nall checks passed");
