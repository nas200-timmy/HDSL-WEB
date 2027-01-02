/*
 * Rescue 输入框草稿持久化（对齐 Kimi Code Web `useComposerDraft` 的设计）。
 *
 * - 按会话隔离 key：`rescue.draft.<sessionId>`，未创建的新会话统一用 `__new__`。
 * - 纯文本直接存字符串（非空才写、空串删 key），不包 JSON，写入开销最小。
 * - 所有 localStorage 访问都包 try/catch：隐私模式 / 配额满 / 存储被禁用时静默降级，
 *   绝不影响正常打字或发送。
 * - 新会话首发创建出真实 sessionId 后调用 `promoteNewDraft(newId)`，把 `__new__`
 *   的草稿迁移到真实会话 key 下，避免首发成功后草稿残留或丢失。
 */

import { hasSecret } from "./secretPatterns.ts";

export const NEW_SESSION_DRAFT_SCOPE = "__new__";
export const DRAFT_KEY_PREFIX = "rescue.draft.";
/** 含密钥/私钥的草稿只驻留在本页面内存 Map（刷新即清），绝不落 localStorage 明文。 */
const sensitiveDraftMemory = new Map<string, string>();

export interface DraftStorageLike {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
  removeItem(key: string): void;
}

export function composerDraftScope(sessionId?: string | null): string {
  return sessionId && sessionId.length > 0 ? sessionId : NEW_SESSION_DRAFT_SCOPE;
}

export function draftStorageKey(sessionId?: string | null): string {
  return DRAFT_KEY_PREFIX + composerDraftScope(sessionId);
}

function defaultStorage(): DraftStorageLike | null {
  try {
    return typeof globalThis.localStorage !== "undefined" ? globalThis.localStorage : null;
  } catch {
    return null;
  }
}

export function loadDraft(sessionId?: string | null, storage: DraftStorageLike | null = defaultStorage()): string {
  const key = draftStorageKey(sessionId);
  if (sensitiveDraftMemory.has(key)) return sensitiveDraftMemory.get(key) ?? "";
  if (!storage) return "";
  try {
    return storage.getItem(key) ?? "";
  } catch {
    return "";
  }
}

export function saveDraft(
  sessionId: string | null | undefined,
  value: string,
  storage: DraftStorageLike | null = defaultStorage(),
): void {
  const key = draftStorageKey(sessionId);
  if (value && hasSecret(value)) {
    sensitiveDraftMemory.set(key, value);
    if (storage) {
      try { storage.removeItem(key); } catch { /* ignore */ }
    }
    return;
  }
  sensitiveDraftMemory.delete(key);
  if (!storage) return;
  try {
    if (value) storage.setItem(key, value);
    else storage.removeItem(key);
  } catch {
    // 配额满 / 隐私模式下忽略，不影响内存中的草稿。
  }
}

export function clearDraft(
  sessionId?: string | null,
  storage: DraftStorageLike | null = defaultStorage(),
): void {
  saveDraft(sessionId, "", storage);
}

/**
 * 若未来需要把「新会话草稿」预置到已创建会话（非当前首发场景），可复用；
 * 当前首发走「发送成功才 clear」模式，不会遗留 `__new__` 草稿。
 */
export function promoteNewDraft(
  newSessionId: string,
  storage: DraftStorageLike | null = defaultStorage(),
): string {
  if (!newSessionId) return "";
  const pending = loadDraft(null, storage);
  if (!pending) return "";
  saveDraft(newSessionId, pending, storage);
  clearDraft(null, storage);
  return pending;
}
