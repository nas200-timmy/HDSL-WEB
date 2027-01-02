import test from "node:test";
import assert from "node:assert/strict";

(globalThis as unknown as { window: unknown }).window = globalThis;
const { brandOpenTargetUrl } = await import("../src/brandOpenUrl.ts");

test("MiniMax 打开地址永远是面板原生页 /minimax/<id>，绝不回退 /i/<id>/", () => {
  assert.equal(
    brandOpenTargetUrl("minimax", { id: "G4NTDXn7FFJh", nativeUrl: "/minimax/G4NTDXn7FFJh" }, true),
    "/minimax/G4NTDXn7FFJh",
  );
  // store 旧缓存或后端未下发 nativeUrl 时，也不能落到 /i/ 反代挂载（否则 502 instance not running）。
  assert.equal(brandOpenTargetUrl("minimax", { id: "G4NTDXn7FFJh" }, true), "/minimax/G4NTDXn7FFJh");
  assert.equal(brandOpenTargetUrl("minimax", { id: "G4NTDXn7FFJh", url: "/minimax/G4NTDXn7FFJh" }), "/minimax/G4NTDXn7FFJh");
});

test("pi-web 等其他原生页与普通反代品牌各用各的地址", () => {
  assert.equal(brandOpenTargetUrl("pi-web", { id: "p1", nativeUrl: "/pi/p1", url: "/i/p1/" }, true), "/pi/p1");
  assert.equal(brandOpenTargetUrl("kimi", { id: "k1", url: "/i/k1/" }), "/i/k1/");
  assert.equal(brandOpenTargetUrl("kimi", { id: "k1" }), "/i/k1/");
});
