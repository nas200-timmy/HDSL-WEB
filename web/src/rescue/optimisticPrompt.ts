/*
 * 乐观用户气泡插入 / SSE user 事件合并 / 失败回滚的纯函数逻辑。
 * 抽成纯模块是为了把「HTTP 响应与 SSE user 事件先后倒挂时绝不画两个用户气泡」
 * 写成可直接跑 node:test 的确定性测试，避免 React 组件内逻辑无测试覆盖。
 */

export interface PromptListItem {
  key: string;
  role: string;
  text?: string;
  attachments?: unknown[] | { length: number };
  live?: boolean;
  entries?: unknown[];
  turnOrdinal?: number;
}

/** 检查最近一段（默认末尾 24 个条目）里是否已存在同文本、同附件数的用户气泡。 */
export function hasRecentUserPrompt<T extends PromptListItem>(
  items: readonly T[], text: string, attachmentCount: number, windowSize = 24,
): boolean {
  const start = Math.max(0, items.length - windowSize);
  for (let i = items.length - 1; i >= start; i--) {
    const it = items[i];
    if (it.role !== "user") continue;
    const len = Array.isArray(it.attachments) ? it.attachments.length : (it.attachments?.length ?? 0);
    if (it.text === text && len === attachmentCount) return true;
  }
  return false;
}

/** 请求发出前乐观插入（若 SSE 已先到导致已存在同文本 user，则复用现有气泡，只补必要的空壳）。 */
export function appendOptimisticPrompt<
  T extends PromptListItem,
  A extends T,
>(items: readonly T[], userItem: A, assistantPlaceholder: A): T[] {
  if (hasRecentUserPrompt(items, userItem.text ?? "", Array.isArray(userItem.attachments) ? userItem.attachments.length : 0)) {
    return items as T[];
  }
  return [...items, userItem, assistantPlaceholder];
}

/** SSE `user` 事件到达时的追加（若乐观气泡或同文本 user 已存在则不追加）。 */
export function appendServerUserPrompt<T extends PromptListItem>(items: readonly T[], item: T): T[] {
  const len = Array.isArray(item.attachments) ? item.attachments.length : (item.attachments?.length ?? 0);
  if (hasRecentUserPrompt(items, item.text ?? "", len)) return items as T[];
  return [...items, item];
}

/** 发送失败时按本次乐观气泡的唯一 key 精准回滚，绝不动 SSE 已推送的真实消息或后续内容。 */
export function rollbackOptimisticPrompt<T extends { key: string }>(
  items: readonly T[], userKey: string, assistantKey: string,
): T[] {
  return items.filter((it) => it.key !== userKey && it.key !== assistantKey);
}
