import { useEffect, useRef, useState } from "react";

/// 流式 Markdown 重解析节流：默认 ~8fps 把最新文本交给 Markdown，避免长回答每个 token 全量重解析。
export function useStreamText(value: string, streaming: boolean | undefined, intervalMs = 120): string {
  const [shown, setShown] = useState(value);
  const latest = useRef(value);
  latest.current = value;
  useEffect(() => {
    if (!streaming) {
      setShown(value);
      return;
    }
    setShown(value);
    const timer = window.setInterval(() => {
      setShown((previous) => (previous === latest.current ? previous : latest.current));
    }, intervalMs);
    return () => window.clearInterval(timer);
  }, [streaming, intervalMs]);
  return streaming ? shown : value;
}
