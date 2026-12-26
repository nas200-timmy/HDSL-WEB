import DOMPurify from "dompurify";

/**
 * HTML 产物沙箱预览策略（参考 dsh `HtmlBody` 的静态/交互双档模型）。
 * 所有 HTML 渲染都在 `<iframe sandbox=...>` 的不透明源（opaque origin）里进行：
 * 没有 allow-same-origin，模型脚本拿不到面板 Cookie、localStorage 或父窗口 DOM；
 * 再加上严格的断网 CSP，脚本连对外发请求都做不到。
 */

/** 静态档 CSP：零脚本、零联网、零表单、零嵌套框，只准内联样式与 data: 图片/字体。 */
export const STATIC_PREVIEW_CSP =
  "default-src 'none'; script-src 'none'; style-src 'unsafe-inline'; img-src data:; "
  + "font-src data:; media-src data:; connect-src 'none'; frame-src 'none'; "
  + "form-action 'none'; base-uri 'none'";

/** 交互档 CSP：允许内联与 blob 脚本跑动画/交互，但仍禁止一切网络连接与外框。 */
export const INTERACTIVE_PREVIEW_CSP =
  "default-src 'none'; script-src 'unsafe-inline' blob:; style-src 'unsafe-inline' blob: data:; "
  + "img-src data: blob:; font-src data: blob:; media-src data: blob:; connect-src 'none'; "
  + "frame-src 'none'; child-src blob:; form-action 'none'; base-uri 'none'";

export interface HtmlAsset {
  kind: "script" | "stylesheet";
  reference: string;
  text: string;
}

const FORBID_TAGS = [
  "noscript", "base", "link", "meta", "iframe", "frame", "object", "embed",
  "set", "animate", "animateMotion", "animateTransform",
];

/** 仅允许 HTML 所在目录内（含子目录）的相对 .js / .css 路径，拒绝绝对 URL、盘符、反斜杠、逃逸。 */
export function isSafeRelativeAssetRef(ref: string): boolean {
  if (!ref || ref.includes("\0") || ref.includes("\\")) return false;
  if (/^(?:[a-z][a-z\d+.-]*:|[/\\#?])/i.test(ref)) return false;
  const clean = ref.split(/[?#]/, 1)[0];
  const parts = clean.split("/");
  let depth = 0;
  for (const p of parts) {
    if (p === "" || p === ".") continue;
    if (p === "..") {
      depth -= 1;
      if (depth < 0) return false; // 不允许用 ../ 越出 HTML 所在目录
    } else {
      depth += 1;
    }
  }
  return true;
}

/** 静态档 HTML：DOMPurify 洗白 + 注入断网 CSP，用于 `<iframe sandbox="" srcDoc={...}>`. */
export function buildStaticPreviewHtml(rawHtml: string): string {
  const clean = DOMPurify.sanitize(rawHtml, {
    WHOLE_DOCUMENT: true,
    FORBID_TAGS,
    FORBID_ATTR: ["href", "xlink:href", "srcdoc"],
  });
  const doc = new DOMParser().parseFromString(clean, "text/html");
  const meta = doc.createElement("meta");
  meta.setAttribute("http-equiv", "Content-Security-Policy");
  meta.setAttribute("content", STATIC_PREVIEW_CSP);
  doc.head.prepend(meta);
  return `<!doctype html>${doc.documentElement.outerHTML}`;
}

function escapeScriptClose(text: string): string {
  return text.replace(/<\/script/gi, "<\\/script");
}

/**
 * 把 assets 打包进一段 bootstrap HTML，由 sandbox iframe 内部转成 Blob URL 替换本地引用并执行。
 * 注意 document.open() 会重建文档，因此必须把 CSP `<meta>` 注入**新文档**的 `<head>` 最前面，
 * 否则原始 HTML 里的脚本和外部资源会在没有 CSP 约束的情况下执行。
 */
export function buildInteractivePreviewHtml(rawHtml: string, assets: HtmlAsset[]): string {
  const payload = JSON.stringify({ html: rawHtml, assets, csp: INTERACTIVE_PREVIEW_CSP });
  // JSON 文本放在 `<script type="application/json">` 里并由 TextContent 读取，避免字符串转义问题。
  const cspMeta = `<meta http-equiv="Content-Security-Policy" content="${INTERACTIVE_PREVIEW_CSP}">`;
  return `<!doctype html><html><head><meta charset="utf-8">${cspMeta}</head><body>`
    + `<script id="__artifact-bundle" type="application/json">${escapeScriptClose(payload)}</script>`
    + `<script>(function(){`
    + `var b=JSON.parse(document.getElementById('__artifact-bundle').textContent);`
    + `var parsed=new DOMParser().parseFromString(b.html,'text/html');`
    + `var m=document.createElement('meta');m.setAttribute('http-equiv','Content-Security-Policy');m.setAttribute('content',b.csp);`
    + `parsed.head.prepend(m);`
    + `if(b.assets.length){`
    + `for(var i=0;i<b.assets.length;i++){`
    + `(function(a){`
    + `var isJs=a.kind==='script';`
    + `var url=URL.createObjectURL(new Blob([a.text],{type:isJs?'text/javascript':'text/css'}));`
    + `var els=parsed.querySelectorAll(isJs?'script[src]':'link[rel~="stylesheet" i][href]');`
    + `for(var j=0;j<els.length;j++){if(els[j].getAttribute(isJs?'src':'href')===a.reference){els[j].setAttribute(isJs?'src':'href',url);}}`
    + `})(b.assets[i]);`
    + `}`
    + `}`
    + `document.open();document.write('<!doctype html>'+parsed.documentElement.outerHTML);document.close();`
    + `})();</script>`
    + `</body></html>`;
}

/** 从 HTML 字符串里提取需要预读的本地相对 script[src] / stylesheet link[href] 引用（有限集合）。 */
export function extractLocalAssetRefs(rawHtml: string): string[] {
  const doc = new DOMParser().parseFromString(rawHtml, "text/html");
  const seen = new Set<string>();
  const out: string[] = [];
  const push = (ref: string | null, kind: "script" | "stylesheet") => {
    if (!ref) return;
    const clean = ref.split(/[?#]/, 1)[0];
    if (!isSafeRelativeAssetRef(ref)) return;
    if (kind === "script" && !/\.js$/i.test(clean)) return;
    if (kind === "stylesheet" && !/\.css$/i.test(clean)) return;
    if (!seen.has(ref)) { seen.add(ref); out.push(ref); }
  };
  doc.querySelectorAll("script[src]").forEach((el) => push(el.getAttribute("src"), "script"));
  doc.querySelectorAll('link[rel~="stylesheet" i][href]').forEach((el) => push(el.getAttribute("href"), "stylesheet"));
  return out.slice(0, 32);
}
