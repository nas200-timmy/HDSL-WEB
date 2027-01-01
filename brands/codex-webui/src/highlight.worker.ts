import hljs from "highlight.js/lib/core";
import javascript from "highlight.js/lib/languages/javascript";
import typescript from "highlight.js/lib/languages/typescript";
import json from "highlight.js/lib/languages/json";
import bash from "highlight.js/lib/languages/bash";
import python from "highlight.js/lib/languages/python";
import css from "highlight.js/lib/languages/css";
import xml from "highlight.js/lib/languages/xml";
import sql from "highlight.js/lib/languages/sql";
import diff from "highlight.js/lib/languages/diff";

for (const [language, grammar] of Object.entries({
  javascript,
  typescript,
  json,
  bash,
  python,
  css,
  xml,
  sql,
  diff,
}))
  hljs.registerLanguage(language, grammar);

self.onmessage = ({
  data: { id, language, code },
}: MessageEvent<{ id: number; language: string; code: string }>) => {
  try {
    const html = hljs.highlight(code, { language, ignoreIllegals: true }).value;
    postMessage({ id, html });
  } catch {
    postMessage({ id, html: null });
  }
};
