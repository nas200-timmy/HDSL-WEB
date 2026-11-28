// Export artifacts (GET /api/exports): .dspack / .sspack files the instance
// and session exports leave behind, newest first.

import React, { useEffect, useState } from "react";
import { exportsApi } from "../api";
import type { ExportArtifact } from "../api/types";
import { Empty, ErrorNote, Spinner } from "../components/ui";
import { httpUrl } from "../lib/base";
import { formatBytes, formatTime } from "../lib/format";

export function ExportsPage() {
  const [items, setItems] = useState<ExportArtifact[] | null>(null);
  const [error, setError] = useState<unknown>(null);

  const reload = () => {
    exportsApi.list()
      .then((answer) => {
        setItems(Array.isArray(answer) ? answer : (answer as { exports?: ExportArtifact[] }).exports ?? []);
      })
      .catch(setError);
  };
  useEffect(reload, []);

  return (
    <div className="page">
      <div className="page-head">
        <h1>导出</h1>
        <span className="spacer" />
        <button className="btn" onClick={reload}>刷新</button>
      </div>
      {error != null && <ErrorNote error={error} onRetry={reload} />}
      {!items && !error && <Spinner label="加载导出列表…" />}
      {items && items.length === 0 && <Empty>还没有导出文件。在实例页可以导出实例（.dspack）或会话（.sspack）。</Empty>}

      {items && items.length > 0 && (
        <div className="table-wrap">
          <table className="table">
            <thead><tr><th>文件</th><th>大小</th><th>时间</th><th /></tr></thead>
            <tbody>
              {items.map((item) => (
                <tr key={item.filename}>
                  <td><code>{item.filename}</code></td>
                  <td>{formatBytes(item.sizeBytes)}</td>
                  <td>{formatTime(item.createdAt)}</td>
                  <td>
                    <a className="btn btn-sm" href={httpUrl(exportsApi.downloadUrl(item.filename))}
                      download={item.filename}>
                      下载
                    </a>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}
