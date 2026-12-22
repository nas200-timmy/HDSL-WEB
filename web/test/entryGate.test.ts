// 入口闸门的回归测试。
//
// 闸门是两段内联脚本（index.html / pi.html）——不是模块、不在 bundle 里，所以 tsconfig、
// es-check、compat-check 都看不见它。2026-12-13 的事故就是它只探测 `fetch + WebSocket +
// Promise + flex`：Edge 88 全部通过，于是加载了一个它跑不动的 bundle，Studio 页在
// `Object.hasOwn` 上整页白屏。这里的用例把“底线是版本，不是几个特性”钉住。

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { test } from "node:test";
import vm from "node:vm";

const root = join(dirname(new URL(import.meta.url).pathname), "..");

function gateSource(file: string): string {
  const html = readFileSync(join(root, file), "utf8");
  const match = /<script>\n([\s\S]*?)<\/script>/.exec(html);
  assert.ok(match, `${file} 必须带入口闸门`);
  return match[1];
}

/// 运行闸门，返回它送去纯文本版的地址（不跳转时返回 null）。
function redirectFor(ua: string, capable = true): string | null {
  let target: string | null = null;
  const window: Record<string, unknown> = {};
  if (capable) {
    window.fetch = () => undefined;
    window.WebSocket = function () {};
    window.Promise = function () {};
    window.CSS = { supports: () => true };
  }
  vm.runInNewContext(gateSource("index.html"), {
    navigator: { userAgent: ua },
    window,
    document: { getElementsByTagName: () => [{ getAttribute: () => "/" }] },
    location: {
      replace: (url: string) => {
        target = url;
      },
    },
  });
  return target;
}

function assertBelowFloor(ua: string): void {
  assert.equal(redirectFor(ua), "/plain?legacy=1", `${ua} 低于底线，应进兼容版`);
}

function assertSupported(ua: string): void {
  assert.equal(redirectFor(ua), null, `${ua} 在底线内，不应跳转`);
}

test("Chromium 底线是 109", () => {
  assertBelowFloor(
    "Mozilla/5.0 (Windows NT 6.3; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
      "Chrome/108.0.5359.125 Safari/537.36",
  );
  assertSupported(
    "Mozilla/5.0 (Windows NT 6.3; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
      "Chrome/109.0.5414.120 Safari/537.36",
  );
  assertSupported(
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) " +
      "Chrome/120.0.0.0 Safari/537.36",
  );
});

test("Chromium Edge 跟着 Chromium 版本走，EdgeHTML 一律算旧", () => {
  // 事故现场：Win8.1 上的 Edge 88
  assertBelowFloor(
    "Mozilla/5.0 (Windows NT 6.3; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
      "Chrome/88.0.705.81 Safari/537.36 Edg/88.0.705.81",
  );
  assertSupported(
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
      "Chrome/109.0.1518.78 Safari/537.36 Edg/109.0.1518.78",
  );
  assertBelowFloor(
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
      "Chrome/70.0.3538.102 Safari/537.36 Edge/18.19041",
  );
});

test("Firefox 底线是 115", () => {
  assertBelowFloor("Mozilla/5.0 (Windows NT 6.3; Win64; x64; rv:114.0) Gecko/20100101 Firefox/114.0");
  assertSupported("Mozilla/5.0 (Windows NT 6.3; Win64; x64; rv:115.0) Gecko/20100101 Firefox/115.0");
});

test("Safari 底线是 15.6", () => {
  assertBelowFloor(
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) " +
      "Version/15.5 Safari/605.1.15",
  );
  assertSupported(
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) " +
      "Version/15.6 Safari/605.1.15",
  );
});

test("IE 与 Opera 的老版本也走兼容版", () => {
  assertBelowFloor(
    "Mozilla/5.0 (Windows NT 6.1; Trident/7.0; rv:11.0) like Gecko",
  );
  assertBelowFloor(
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
      "Chrome/108.0.0.0 Safari/537.36 OPR/94.0.0.0",
  );
});

test("UA 认不出来时退回特性探测", () => {
  assert.equal(redirectFor("curl/8.7.1"), null, "特性齐全的未知 UA 不该被拒");
  assert.equal(redirectFor("curl/8.7.1", false), "/plain?legacy=1", "缺 fetch 就该进兼容版");
});

test("Pi 入口带着同一段闸门", () => {
  // 两段脚本必须逐字相同：改一处、忘另一处，Pi 页就会在老浏览器上白屏。
  assert.equal(gateSource("pi.html"), gateSource("index.html"));
});
