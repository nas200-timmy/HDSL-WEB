import test from "node:test";
import assert from "node:assert/strict";
import {
  clearDraft,
  draftStorageKey,
  loadDraft,
  NEW_SESSION_DRAFT_SCOPE,
  promoteNewDraft,
  saveDraft,
  type DraftStorageLike,
} from "../src/rescue/draftStore.ts";

function makeMemoryStorage(fail = false): DraftStorageLike & { map: Map<string, string> } {
  const map = new Map<string, string>();
  return {
    map,
    getItem(key) { if (fail) throw new Error("blocked"); return map.get(key) ?? null; },
    setItem(key, value) { if (fail) throw new Error("quota"); map.set(key, value); },
    removeItem(key) { if (fail) throw new Error("blocked"); map.delete(key); },
  };
}

test("草稿按会话隔离存储，空草稿清除 key", () => {
  const s = makeMemoryStorage();
  saveDraft("s1", "会话一的草稿", s);
  saveDraft("s2", "会话二的草稿", s);
  saveDraft(null, "新会话草稿", s);
  assert.equal(loadDraft("s1", s), "会话一的草稿");
  assert.equal(loadDraft("s2", s), "会话二的草稿");
  assert.equal(loadDraft(undefined, s), "新会话草稿");
  saveDraft("s1", "", s);
  assert.equal(loadDraft("s1", s), "");
  assert.equal(s.map.has(draftStorageKey("s1")), false);
  assert.equal(draftStorageKey(null), `rescue.draft.${NEW_SESSION_DRAFT_SCOPE}`);
});

test("__new__ 草稿晋升到新会话并清理原 key", () => {
  const s = makeMemoryStorage();
  saveDraft(null, "首发后还没删掉的草稿", s);
  promoteNewDraft("sess-123", s);
  assert.equal(loadDraft("sess-123", s), "首发后还没删掉的草稿");
  assert.equal(loadDraft(null, s), "");

  // __new__ 为空时不清除已有目标草稿
  saveDraft("sess-123", "已有草稿", s);
  assert.equal(promoteNewDraft("sess-123", s), "");
  assert.equal(loadDraft("sess-123", s), "已有草稿");
  clearDraft("sess-123", s);
  assert.equal(loadDraft("sess-123", s), "");
});

test("localStorage 不可用或抛异常时静默降级不抛错", () => {
  assert.equal(loadDraft("s1", null), "");
  saveDraft("s1", "abc", null);
  const broken = makeMemoryStorage(true);
  assert.equal(loadDraft("s1", broken), "");
  assert.doesNotThrow(() => saveDraft("s1", "abc", broken));
  assert.doesNotThrow(() => clearDraft("s1", broken));
});
