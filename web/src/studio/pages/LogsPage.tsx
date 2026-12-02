// Studio 日志页——直接看实例自己的日志尾部（面板页内，不用 docker logs）。

import { useEffect, useRef, useState } from "react";
import { useStudio } from "../StudioContext";
import { RefreshIcon } from "../../components/icons";

export default function StudioLogsPage() {
  const { api } = useStudio();
  const [lines, setLines] = useState<string[]>([]);
  const [file, setFile] = useState("");
  const [tail, setTail] = useState(300);
  const [auto, setAuto] = useState(true);
  const [loading, setLoading] = useState(true);
  const bottomRef = useRef<HTMLDivElement | null>(null);

  const load = async () => {
    try {
      const data = await api.get<{ file?: string; lines?: string[] }>(`logs?tail=${tail}`);
      setLines(Array.isArray(data.lines) ? data.lines : []);
      setFile(data.file ?? "");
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
  }, [api, tail, auto]);

  useEffect(() => {
    bottomRef.current?.scrollIntoView({ block: "end" });
  }, [lines]);

  return (
    <div className="studio-logs">
      <div className="studio-filter-row">
        <button className="btn btn-text" onClick={() => void load()}>
          <RefreshIcon size={15} /> 刷新
        </button>
        <label className="studio-field">
          <span>行数</span>
          <select value={tail} onChange={(event) => setTail(Number(event.target.value))}>
            <option value={200}>200</option>
            <option value={500}>500</option>
            <option value={1000}>1000</option>
          </select>
        </label>
        <label className="studio-field">
          <input type="checkbox" checked={auto} onChange={(event) => setAuto(event.target.checked)} />
          <span>自动刷新（3s）</span>
        </label>
        <span className="spacer" />
        <span className="studio-muted" style={{ fontSize: 12 }}>
          {file || "暂无日志文件"}
        </span>
      </div>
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
  );
}
