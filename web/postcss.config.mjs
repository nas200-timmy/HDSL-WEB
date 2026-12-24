import tailwindcss from "@tailwindcss/postcss";
import colorMix from "@csstools/postcss-color-mix-function";
import oklab from "@csstools/postcss-oklab-function";

/**
 * Chrome 109 (<111) does not support `color-mix()`. The csstools plugin only
 * resolves literal mixes; mixes using `var()` or `currentColor` pass through.
 * Insert a theme-variable fallback before any declaration that still has one
 * (and lacks an earlier plain fallback for the same property).
 */
function colorMixVarFallback() {
  // Parse top-level comma-separated args inside the outermost color-mix(...) call,
  // respecting nested var(...) parentheses.
  function parseMix(fnValue) {
    const open = fnValue.indexOf("(");
    let depth = 0;
    let close = -1;
    for (let i = open; i < fnValue.length; i++) {
      if (fnValue[i] === "(") depth++;
      else if (fnValue[i] === ")") {
        depth--;
        if (depth === 0) { close = i; break; }
      }
    }
    if (close < 0) return null;
    const inner = fnValue.slice(open + 1, close);
    const args = [];
    let cur = "";
    let d = 0;
    for (const ch of inner) {
      if (ch === "(") d++;
      else if (ch === ")") d--;
      if (ch === "," && d === 0) { args.push(cur.trim()); cur = ""; }
      else cur += ch;
    }
    if (cur.trim()) args.push(cur.trim());
    // args[0] is "in srgb" (space-separated) or "in srgb longer hue ..."; colors start at args[1].
    const colors = args.slice(1);
    if (colors.length < 2) return null;
    const parseColorArg = (s) => {
      const pm = s.match(/^(.*\S)\s+(\d+(?:\.\d+)?)%\s*$/);
      return pm ? { color: pm[1].trim(), pct: Number(pm[2]) } : { color: s.trim(), pct: 50 };
    };
    return { c1: parseColorArg(colors[0]), c2: parseColorArg(colors[1]) };
  }

  function fallbackColor(c) {
    const col = c.color;
    // If mixed with transparent: pick a theme surface or tint variable that exists on 109.
    if (c2Transparent(col)) return null;
    return null;
  }
  function c2Transparent(col) { return /^transparent$/i.test(col); }

  function approxValue(mix) {
    const parsed = parseMix(mix);
    if (!parsed) return null;
    const { c1, c2 } = parsed;
    if (c2.color.toLowerCase() === "transparent") {
      // Soft tint: prefer a subtle theme surface rather than a solid accent block.
      if (/var\(--accent\)/.test(c1.color) && c1.pct <= 25) return "var(--bg)";
      if (/var\(--text/i.test(c1.color) && c1.pct <= 12) return "var(--bg-hover)";
      if (/currentcolor/i.test(c1.color) || /var\(--bg-panel\)/.test(c1.color)) return "var(--bg-hover)";
      if (/var\(--border\)/.test(c1.color)) return "var(--border)";
      if (/var\(--text-dim\)|var\(--text-muted\)/.test(c1.color)) return c1.pct > 60 ? "var(--text-dim)" : "var(--text-muted)";
      return "var(--bg-hover)";
    }
    // Two solid colors mixed: return the dominant color if >=65%, else the first color variable.
    if (c1.pct >= 65) return c1.color;
    if (/var\(--border\)/.test(c2.color)) return "var(--border)";
    return c1.color;
  }

  function replaceMixInValue(value) {
    // For composite values (e.g. `1px solid color-mix(...)`, gradients, shadows), replace
    // just the color-mix(...) function with its fallback color.
    let out = "";
    let i = 0;
    while (i < value.length) {
      const idx = value.indexOf("color-mix(", i);
      if (idx < 0) { out += value.slice(i); break; }
      out += value.slice(i, idx);
      // find matching paren
      let depth = 0;
      let j = idx + 10;
      while (j < value.length && depth >= 0) {
        if (value[j] === "(") depth++;
        else if (value[j] === ")") {
          depth--;
          if (depth === 0) { j++; break; }
        }
        j++;
      }
      const token = value.slice(idx, j);
      out += approxValue(token) || "var(--border)";
      i = j;
    }
    return out;
  }

  return {
    postcssPlugin: "hdsl-color-mix-var-fallback",
    Declaration(decl) {
      if (!decl.value || !decl.value.includes("color-mix(")) return;
      if (decl.prop.startsWith("--")) return;
      const prev = decl.prev();
      if (prev && prev.type === "decl" && prev.prop === decl.prop && !prev.value.includes("color-mix(")) return;
      const fallback = replaceMixInValue(decl.value);
      if (fallback && !fallback.includes("color-mix(")) {
        decl.cloneBefore({ value: fallback });
      }
    },
  };
}
colorMixVarFallback.postcss = true;

export default {
  plugins: [
    tailwindcss(),
    colorMix({ preserve: true }),
    oklab({ preserve: true }),
    colorMixVarFallback(),
  ],
};
