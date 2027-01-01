import { useState, type ReactNode } from "react";
import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";
import rehypeSanitize from "rehype-sanitize";
import { findSecrets, maskedPreview, type SecretMatch } from "./secretPatterns";
import { sanitizeSchema } from "../pages/chat/markdown-schema";
import { tryCopyClipboardText } from "../utils";

/**
 * 单个密钥/私钥胶囊：默认 DOM 中只有掩码字符（截图、录屏、复制页面文本都不会泄露原文），
 * 点击「眼睛」按钮才在组件内部显示原文；再次点击收回。
 * 注意：不将原文放进 title / data-* / aria-label 等 DOM 属性。
 */
export function SecretChip({ match }: { match: SecretMatch }) {
  const [revealed, setRevealed] = useState(false);
  const [copied, setCopied] = useState(false);
  const label = match.kind === "private_key" ? "私钥" : match.kind === "password" ? "口令" : match.label;

  return (
    <span className={`rw-secret-chip${revealed ? " is-revealed" : ""}`} data-secret-kind={match.kind}>
      <span className="rw-secret-badge">{label}</span>
      {revealed ? (
        <code className="rw-secret-value">{match.value}</code>
      ) : (
        <code className="rw-secret-mask">{maskedPreview(match.value, match.kind)}</code>
      )}
      <button
        type="button"
        className="rw-secret-eye"
        title={revealed ? "隐藏原文" : "显示原文（注意周围是否有人在看）"}
        aria-label={revealed ? "隐藏密钥原文" : "显示密钥原文"}
        onClick={(e) => {
          e.stopPropagation();
          setRevealed((v) => !v);
        }}
      >
        {revealed ? "🙈" : "👁"}
      </button>
      {revealed && (
        <button
          type="button"
          className="rw-secret-copy"
          title="复制原文"
          onClick={(e) => {
            e.stopPropagation();
            void tryCopyClipboardText(match.value).then((ok) => {
              if (ok) {
                setCopied(true);
                window.setTimeout(() => setCopied(false), 1500);
              }
            });
          }}
        >
          {copied ? "已复制" : "复制"}
        </button>
      )}
    </span>
  );
}

/** 把纯文本切分成普通片段 + SecretChip（默认全部脱敏）。 */
export function maskPlainText(text: string, keyPrefix: string): ReactNode[] {
  const matches = findSecrets(text);
  if (matches.length === 0) return [text];
  const out: ReactNode[] = [];
  let cursor = 0;
  matches.forEach((m, i) => {
    if (m.start > cursor) out.push(text.slice(cursor, m.start));
    out.push(<SecretChip key={`${keyPrefix}-${i}-${m.start}`} match={m} />);
    cursor = m.end;
  });
  if (cursor < text.length) out.push(text.slice(cursor));
  return out;
}

/**
 * 针对含密钥文本节点的 rehype 插件：在 rehypeSanitize 之后运行，
 * 把 text 节点中的密钥区间替换为自定义标签 `secretchip`，原文放在 node.properties.secret
 * 仅供 ReactMarkdown components 映射取用——映射组件只渲染 SecretChip，不写入 DOM。
 */
export function rehypeSecretMask() {
  return (tree: any) => {
    const visit = (node: any) => {
      if (!node || !Array.isArray(node.children)) return;
      // 跳过 a 标签（链接内部不塞按钮）
      if (node.tagName === "a") return;
      const next: any[] = [];
      let counter = 0;
      for (const child of node.children) {
        if (child.type === "text" && typeof child.value === "string") {
          const matches = findSecrets(child.value);
          if (matches.length === 0) {
            next.push(child);
            continue;
          }
          let cursor = 0;
          matches.forEach((m) => {
            if (m.start > cursor) {
              next.push({ type: "text", value: child.value.slice(cursor, m.start) });
            }
            next.push({
              type: "element",
              tagName: "secretchip",
              properties: { secretValue: m.value, secretKind: m.kind, secretLabel: m.label },
              children: [{ type: "text", value: maskedPreview(m.value, m.kind) }],
            });
            counter++;
            cursor = m.end;
          });
          if (cursor < child.value.length) {
            next.push({ type: "text", value: child.value.slice(cursor) });
          }
          continue;
        }
        visit(child);
        next.push(child);
      }
      node.children = next;
    };
    visit(tree);
  };
}

function SecretElement({ node }: { node?: any }) {
  const props = node?.properties ?? {};
  const value = String(props.secretValue ?? "");
  const kind = (props.secretKind ?? "key") as SecretMatch["kind"];
  return <SecretChip match={{ start: 0, end: value.length, value, kind, label: String(props.secretLabel ?? "密钥") }} />;
}

const USER_MD_COMPONENTS = {
  secretchip: SecretElement,
} as any;

const USER_MD_SCHEMA = (() => {
  const clone: any = JSON.parse(JSON.stringify(sanitizeSchema));
  if (clone.tagNames && Array.isArray(clone.tagNames) && !clone.tagNames.includes("secretchip")) {
    clone.tagNames.push("secretchip");
  }
  if (!clone.attributes) clone.attributes = {};
  const attrs = clone.attributes["*"] || [];
  clone.attributes["*"] = Array.isArray(attrs)
    ? Array.from(new Set([...attrs, "secretValue", "secretKind", "secretLabel"]))
    : ["secretValue", "secretKind", "secretLabel"];
  return clone;
})();

/**
 * 用户气泡 Markdown：渲染配置与主流一致（GFM + sanitize + 保留单换行），
 * 但密钥/私钥一律先替换成 SecretChip 再进 DOM，防止截图/录屏泄露。
 */
export function MaskedMarkdown({ text, breaks }: { text: string; breaks?: boolean }) {
  const plugins = breaks
    ? [remarkGfm, remarkSoftBreaksPlugin]
    : [remarkGfm];
  return (
    <ReactMarkdown
      remarkPlugins={plugins as any}
      rehypePlugins={[[rehypeSanitize, USER_MD_SCHEMA], rehypeSecretMask] as any}
      components={USER_MD_COMPONENTS}
    >
      {text}
    </ReactMarkdown>
  );
}

function remarkSoftBreaksPlugin() {
  const visit = (node: any) => {
    if (!node || !Array.isArray(node.children)) return;
    const next: any[] = [];
    for (const child of node.children) {
      if (child.type === "text" && typeof child.value === "string" && child.value.includes("\n")) {
        const parts = child.value.split("\n");
        for (let i = 0; i < parts.length; i++) {
          if (i > 0) next.push({ type: "break" });
          if (parts[i]) next.push({ type: "text", value: parts[i] });
        }
      } else {
        visit(child);
        next.push(child);
      }
    }
    node.children = next;
  };
  return (tree: any) => visit(tree);
}
