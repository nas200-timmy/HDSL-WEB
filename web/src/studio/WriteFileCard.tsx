// 新建文件代码预览卡片：仿 Kimi Code「写入」卡片观感。
// 顶栏为文件路径 + 复制按钮；主体为带行号的等宽代码（内部限高滚动），
// 超过 maxLines 行默认先渲染前 N 行并提供一键展开全部，防止超长文件撑爆页面。

import { useEffect, useMemo, useRef, useState } from "react";
import { CheckIcon, ContentCopyIcon } from "../components/icons";
import { tryCopyClipboardText } from "../utils";
import { buildWritePreview } from "./writeFileCardModel";

export function WriteFileCard({
  path,
  content,
  maxLines = 400,
}: {
  path: string;
  content: string;
  maxLines?: number;
}) {
  const [showAll, setShowAll] = useState(false);
  const [copied, setCopied] = useState(false);
  const timerRef = useRef<number | null>(null);

  useEffect(() => {
    return () => {
      if (timerRef.current !== null) window.clearTimeout(timerRef.current);
    };
  }, []);

  const preview = useMemo(
    () => buildWritePreview(content, showAll ? Number.MAX_SAFE_INTEGER : maxLines),
    [content, showAll, maxLines],
  );

  const onCopy = async () => {
    const ok = await tryCopyClipboardText(content);
    if (!ok) return;
    setCopied(true);
    if (timerRef.current !== null) window.clearTimeout(timerRef.current);
    timerRef.current = window.setTimeout(() => setCopied(false), 2000);
  };

  return (
    <div className="write-file-card">
      <div className="write-file-head">
        <span className="write-file-path" title={path}>{path}</span>
        <span className="write-file-meta">{preview.totalLines} 行 · {preview.bytesLabel}</span>
        <button
          type="button"
          className={`write-file-copy${copied ? " is-copied" : ""}`}
          title="复制文件内容"
          aria-label="复制文件内容"
          onClick={(e) => { e.stopPropagation(); void onCopy(); }}
        >
          {copied ? <CheckIcon size={14} /> : <ContentCopyIcon size={14} />}
        </button>
      </div>
      <div className="write-file-body">
        {preview.lines.map((line, i) => (
          <div key={i} className="write-file-line">
            <span className="write-file-ln" aria-hidden="true">{i + 1}</span>
            <span className="write-file-code">{line || " "}</span>
          </div>
        ))}
        {preview.truncatedByView && (
          <button type="button" className="write-file-more" onClick={() => setShowAll(true)}>
            … 其余 {preview.totalLines - preview.lines.length} 行已折叠，点击展开全部
          </button>
        )}
      </div>
    </div>
  );
}
