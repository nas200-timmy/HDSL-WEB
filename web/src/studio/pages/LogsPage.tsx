// Studio 日志页——直接看实例自己的日志尾部（面板页内，不用 docker logs）。

import { useEffect, useRef, useState } from "react";
import { StudioSecondary, useStudio } from "../StudioContext";
import { api as panelApi } from "../../api";
import { RefreshIcon } from "../../components/icons";

export default function StudioLogsPage() {
  const { instanceId } = useStudio();
  const [lines, setLines] = useState<string[]>([]);
  const [tail, setTail] = useState(300);
  const [auto, setAuto] = useState(true);
  const [loading, setLoading] = useState(true);
  const bottomRef = useRef<HTMLDivElement | null>(null);

  /// 直接读面板收集的实例日志（/api/brands/studio/instances/{id}/logs），
  /// 不再维护 Studio 自己的 /api/logs 读取器。
  const load = async () => {
    try {
      const data = await panelApi.brandLogs("studio", instanceId, tail);
      setLines(Array.isArray(data.lines) ? data.lines : []);
    } catch {
      /* 实例没起时保留上一份 */
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    void load();
    if (!auto) return;
    const timer = window.setInterval(() => void load(), 3000);
    return () => window.clearInterval(timer);
  }, [instanceId, tail, auto]);

  useEffect(() => {
    bottomRef.current?.scrollIntoView({ block: "end" });
  }, [lines]);

  return (
    <>
      <StudioSecondary>
        <div className="studio-secondary-panel">
          <div className="studio-secondary-section">
            <div className="studio-secondary-label">日志行数</div>
            {[200, 500, 1000].map((value) => (
              <button
                key={value}
                type="button"
                className={`studio-side-item${tail === value ? " is-active" : ""}`}
                aria-pressed={tail === value}
                onClick={() => setTail(value)}
              >
                <span>{value} 行</span>
              </button>
            ))}
          </div>
          <div className="studio-secondary-section">
            <label className="studio-secondary-check">
              <input
                type="checkbox"
                checked={auto}
                onChange={(event) => setAuto(event.target.checked)}
              />
              <span>自动刷新（3s）</span>
            </label>
            <button className="btn btn-text" onClick={() => void load()}>
              <RefreshIcon size={15} /> 立即刷新
            </button>
          </div>
          <div className="studio-secondary-hint">面板收集的实例日志，滚动到底部自动跟随。</div>
        </div>
      </StudioSecondary>

      <div className="studio-logs">
        <div className="studio-log">
        {loading ? (
          <div className="studio-muted">加载中…</div>
        ) : lines.length === 0 ? (
          <div className="studio-muted">日志为空</div>
        ) : (
          lines.map((line, index) => (
            <div
              key={index}
              className={
                /(^|\s)(ERROR|SEVERE|Exception)/.test(line) ? "is-error"
                  : /(^|\s)(WARNING|WARN)/.test(line) ? "is-warn" : undefined
              }
            >
              {line}
            </div>
          ))
        )}
        <div ref={bottomRef} />
        </div>
      </div>
    </>
  );
}
