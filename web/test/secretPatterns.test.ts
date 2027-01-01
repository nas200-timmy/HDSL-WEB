import test from "node:test";
import assert from "node:assert/strict";
import { findSecrets, hasSecret, maskedPreview } from "../src/rescue/secretPatterns.ts";
import { loadDraft, saveDraft, type DraftStorageLike } from "../src/rescue/draftStore.ts";

test("常见 API Key 前缀全部命中", () => {
  const cases = [
    "sk-a1b2c3d4e5f6g7h8i9",
    "sk-ant-api03-abcdef1234567890abcd",
    "sk-proj-AbCdEf1234567890_-xyz",
    "ghp_" + "a".repeat(36),
    "gho_" + "1".repeat(40),
    "github_pat_" + "x".repeat(40),
    "glpat-1234567890abcdefghijkl",
    "AKIAIOSFODNN7EXAMPLE",
    "AIza" + "B".repeat(35),
    "xoxb-123456789012-abcdefghijkl",
    "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJVadQssw5c",
  ];
  for (const k of cases) {
    const found = findSecrets(`这是你的 key: ${k} 请妥善保管`);
    assert.equal(found.length, 1, `should detect ${k}`);
    assert.equal(found[0].value, k);
  }
});

test("完整 PEM 私钥块作为一个整体识别，内容不碎片化", () => {
  const pem = "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAMwAAAAtzc2gtZWQyNTUxOQAAACA1234567890abcdefABCDEFGHIJ\nKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=+\n-----END OPENSSH PRIVATE KEY-----";
  const text = `远端私钥如下：\n${pem}\n口令是 dummy-test-passphrase-99`;
  const matches = findSecrets(text);
  assert.equal(matches.length, 2);
  assert.equal(matches[0].kind, "private_key");
  assert.equal(matches[0].value, pem);
});

test("半截未闭合 PEM 私钥也能识别（用户粘贴失败常见）", () => {
  const partial = "-----BEGIN PRIVATE KEY-----\nMIIEvgIBADANBgkqhkiG9w0BAQEFAASCBKgwggSkAgEAAoIBAQC7VJTUt9Us8cKjMzEfYyjiWA4R4M";
  const matches = findSecrets(partial);
  assert.equal(matches.length, 1);
  assert.equal(matches[0].kind, "private_key");
});

test("password= / passphrase= 只遮 value 保留键名", () => {
  const text = "连接参数 password=\"SuperSecretPass123\" 或 passphrase=dummy-pass-778899";
  const matches = findSecrets(text);
  assert.equal(matches.length, 2);
  assert.equal(matches[0].value, "SuperSecretPass123");
  assert.equal(matches[1].value, "dummy-pass-778899");
  assert.equal(text.slice(0, matches[0].start).endsWith('password="'), true);
});

test("不误伤普通英文句子、短变量名或文件路径", () => {
  assert.equal(hasSecret("请帮我修改 src/main/java/com/example/project/MainApplication.java 里的 password 校验逻辑"), false);
  assert.equal(hasSecret("password is abc"), false); // 短普通单词
  assert.equal(hasSecret("commit 版本号 44068ee9 的改动没问题"), false);
});

test("掩码预览不包含完整原文且保留极少首尾提示", () => {
  const m = findSecrets("sk-1234567890abcdef1234567890abcdef")[0];
  const p = maskedPreview(m.value, m.kind);
  assert.ok(!p.includes("1234567890"), p);
  assert.ok(p.includes("••••"), p);
});

test("含密钥草稿绝不写入 localStorage 明文，只保存在内存草稿表", () => {
  const map = new Map<string, string>();
  const storage: DraftStorageLike = {
    getItem: (k) => map.get(k) ?? null,
    setItem: (k, v) => { map.set(k, v); },
    removeItem: (k) => { map.delete(k); },
  };
  // 先存一条普通草稿再覆盖为含密钥草稿，确保 localStorage 里的旧值也被移除
  saveDraft("sec-test", "普通草稿", storage);
  assert.equal(map.get("rescue.draft.sec-test"), "普通草稿");
  const secretDraft = "帮我配置 key sk-1234567890abcdef1234567890";
  saveDraft("sec-test", secretDraft, storage);
  assert.equal(map.has("rescue.draft.sec-test"), false, "localStorage must not contain the secret draft");
  assert.equal(loadDraft("sec-test", storage), secretDraft, "in-memory draft still restores within the page");

  saveDraft("sec-test", "", storage);
  assert.equal(loadDraft("sec-test", storage), "");
});
