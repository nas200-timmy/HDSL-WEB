/*
 * HDSL-web — 聊天输入框与用户气泡的密钥/私钥识别规则（纯函数，可独立测试）。
 *
 * 目标：高置信度识别常见 API Key、Token、私钥 PEM 块与 password=... 赋值，
 * 尽量不误伤普通英文句子与文件路径。只用于前端视觉防窥/防截图打码，
 * 不改变发给后端与模型的原始字符串。
 */

export interface SecretMatch {
  /** 在原文中的起始下标（含）。 */
  start: number;
  /** 在原文中的结束下标（不含）。 */
  end: number;
  /** 命中的完整原文（仅内存持有，用于眼睛查看或复制）。 */
  value: string;
  /** 类别标签，用于胶囊显示，如 `API 密钥` / `私钥` / `密码`。 */
  kind: "key" | "private_key" | "token" | "password";
  /** 简要来源标签（例如 sk- / GitHub / PEM / key=value）。 */
  label: string;
}

/** PEM 私钥块（兼容 RSA / OPENSSH / EC / PGP PRIVATE KEY BLOCK，以及粘贴未闭合的半截）。 */
const PEM_PRIVATE_KEY_RE = /-----BEGIN [A-Z0-9 ]*PRIVATE KEY[A-Z0-9 ]*-----[\s\S]*?(?:-----END [A-Z0-9 ]*PRIVATE KEY[A-Z0-9 ]*-----|$)/g;

/** 常见固定前缀密钥（高置信度，误报率极低）。 */
const PREFIXED_KEY_RE = new RegExp([
  "\\bsk-(?:ant-|proj-|or-v1-|or-)?[A-Za-z0-9_-]{12,}\\b",      // OpenAI / DeepSeek / Anthropic / OpenRouter
  "\\bgh[pousr]_[A-Za-z0-9]{20,}\\b",                           // GitHub PAT / OAuth / user / server / refresh
  "\\bgithub_pat_[A-Za-z0-9_]{20,}\\b",                         // GitHub fine-grained PAT
  "\\bglpat-[A-Za-z0-9_-]{20,}\\b",                             // GitLab PAT
  "\\bAKIA[0-9A-Z]{16}\\b",                                     // AWS Access Key ID
  "\\bASIA[0-9A-Z]{16}\\b",                                     // AWS Temporary Key ID
  "\\bAIza[0-9A-Za-z_-]{35}\\b",                                // Google / Gemini API key
  "\\bxox[baprs]-[A-Za-z0-9-]{20,}\\b",                         // Slack token
  "\\bnpm_[A-Za-z0-9]{30,}\\b",                                 // npm access token
  "\\bdop_v1_[a-f0-9]{40,}\\b",                                 // DigitalOcean token
  "\\bhf_[A-Za-z0-9]{30,}\\b",                                  // HuggingFace token
  "\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{8,}\\b", // JWT
].join("|"), "g");

/** `Bearer xxxx` 凭证。 */
const BEARER_RE = /\bBearer\s+[A-Za-z0-9._~+/=-]{20,}/gi;

/**
 * password=... / api_key: "..." / passphrase='...' 形式：只遮 value 部分，保留键名方便理解语境。
 * 为避免误伤，裸英文单词仅在长度 >=16 时才算 value，含数字/符号时放宽到 >=6。
 */
const ASSIGNMENT_RE = /(\b(?:password|passwd|passphrase|api[_-]?key|apikey|secret|token|access[_-]?key|private[_-]?key)\b\s*[:=]\s*|(?:口令|密码|私钥口令|密钥)\s*[:=：是为]\s*)(?:"([^"\n]{1,4096})"|'([^'\n]{1,4096})'|([^\s,;"']{1,4096}))/gi;

/** 40 位以上长随机串兜底（可抓到无固定前缀的云 SecretKey / 私钥口令串）。 */
const LONG_RANDOM_RE = /\b[A-Za-z0-9][A-Za-z0-9+/=_-]{39,}\b/g;

function isWordSegment(name: string): boolean {
  if (name.length >= 30) return false;
  return /^[A-Z]?[a-z]*(?:[A-Z][a-z]+)*\d{0,2}$/.test(name) || /^(?:[a-z0-9]{1,6}|\d{1,8})$/.test(name);
}

/** 借鉴 Kimi promptMetadataText 的路径防误伤：形如目录/单词段拼成的长路径不当成密钥。 */
function looksLikeFilePath(run: string, before: string, after: string): boolean {
  const names = run.split("/");
  if (names.length === 1 || /[+=]/.test(run)) return false;
  const hasExtension = /^\.[A-Za-z]{1,5}\b/.test(after);
  const looksLikeNames = names.every((name, index) =>
    (hasExtension && index === names.length - 1 && name.length < 20)
    || name.split(/[_-]/).every(isWordSegment));
  const tailToken = before.slice(-2000).split(/\s/).at(-1) ?? "";
  const inUrl = tailToken.includes("://");
  return looksLikeNames && !inUrl;
}

function isPlausibleAssignmentValue(value: string): boolean {
  if (value.length < 6 || value.length > 8192) return false;
  if (/^[*•xX.]{4,}$/.test(value)) return false; // 已经是掩码
  if (/^[A-Za-z_]+$/.test(value) && value.length < 16) return false; // 普通英文单词占位
  // 仅排除明显的绝对文件路径（如 /etc/passwd、/home/user/key），不误伤 +/+/ 开头的口令
  if (/^\/[A-Za-z0-9_.-]{2,}(\/[A-Za-z0-9_.-]+)+\/?$/.test(value)) return false;
  return true;
}

function overlaps(sorted: SecretMatch[], start: number, end: number): boolean {
  for (const m of sorted) {
    if (start < m.end && end > m.start) return true;
  }
  return false;
}

/** 找出文本中所有需要隐藏的密钥/私钥区间，按 start 升序排列且互不重叠。 */
export function findSecrets(text: string | null | undefined): SecretMatch[] {
  if (!text) return [];
  const found: SecretMatch[] = [];

  const push = (start: number, end: number, kind: SecretMatch["kind"], label: string) => {
    if (start >= end) return;
    if (overlaps(found, start, end)) return;
    found.push({ start, end, value: text.slice(start, end), kind, label });
  };

  // 1. 私钥 PEM 块最高优先，整段吞掉（内含 base64 长串不会再重复匹配）
  for (const m of text.matchAll(PEM_PRIVATE_KEY_RE)) {
    if (m.index === undefined) continue;
    push(m.index, m.index + m[0].length, "private_key", "私钥");
  }

  // 2. key=value / password: "..." 赋值：只遮 value
  for (const m of text.matchAll(ASSIGNMENT_RE)) {
    if (m.index === undefined) continue;
    const prefixLen = m[1].length;
    const v = m[2] ?? m[3] ?? m[4] ?? "";
    if (!isPlausibleAssignmentValue(v)) continue;
    const valueStart = m.index + prefixLen + (m[2] !== undefined || m[3] !== undefined ? 1 : 0);
    push(valueStart, valueStart + v.length, "password", "口令/密钥");
  }

  // 3. Bearer 凭证
  for (const m of text.matchAll(BEARER_RE)) {
    if (m.index === undefined) continue;
    const spaceIdx = m[0].indexOf(" ");
    push(m.index + spaceIdx + 1, m.index + m[0].length, "token", "Bearer");
  }

  // 4. 固定前缀密钥 / JWT
  for (const m of text.matchAll(PREFIXED_KEY_RE)) {
    if (m.index === undefined) continue;
    const kind: SecretMatch["kind"] = m[0].startsWith("eyJ") ? "token" : "key";
    push(m.index, m.index + m[0].length, kind, kind === "token" ? "Token" : "API 密钥");
  }

  // 5. 无固定前缀的长随机串兜底（跳过文件路径与 URL）
  for (const m of text.matchAll(LONG_RANDOM_RE)) {
    if (m.index === undefined) continue;
    const before = text.slice(Math.max(0, m.index - 2000), m.index);
    const after = text.slice(m.index + m[0].length, m.index + m[0].length + 64);
    if (looksLikeFilePath(m[0], before, after)) continue;
    push(m.index, m.index + m[0].length, "key", "密钥");
  }

  found.sort((a, b) => a.start - b.start);
  return found;
}

/** 快速判断一段文本是否含密钥/私钥（输入框逐键触发，PEM 优先短路）。 */
export function hasSecret(text: string | null | undefined): boolean {
  if (!text) return false;
  if (text.length < 8) return false;
  if (PEM_PRIVATE_KEY_RE.test(text)) {
    PEM_PRIVATE_KEY_RE.lastIndex = 0;
    return true;
  }
  PEM_PRIVATE_KEY_RE.lastIndex = 0;
  return findSecrets(text).length > 0;
}

/** 纯字符串脱敏（列表摘要等非交互位置）：直接把密钥区间替换为固定圆点。 */
export function redactToMaskString(text: string): string {
  const matches = findSecrets(text);
  if (matches.length === 0) return text;
  let out = "";
  let cursor = 0;
  for (const m of matches) {
    out += text.slice(cursor, m.start) + "••••••••";
    cursor = m.end;
  }
  out += text.slice(cursor);
  return out;
}

/** 气泡默认显示的掩码文本：短 key 全圆点，长 key 留前 3 后 2 帮助区分不同 key，且不泄露有效长度感。 */
export function maskedPreview(value: string, kind: SecretMatch["kind"]): string {
  if (kind === "private_key") return "🔒 私钥内容已隐藏";
  if (value.length <= 10) return "••••••••";
  const head = value.slice(0, Math.min(4, Math.max(3, value.indexOf("-") + 1)));
  const tail = value.slice(-2);
  return `${head}••••••••${tail}`;
}
