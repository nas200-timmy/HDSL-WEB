// The download page: the real npm release list for dsh (GET /api/versions,
// cached five minutes server-side).

import React, { useEffect, useState } from "react";
import { versionsApi } from "../api";
import { ErrorNote, Spinner } from "../components/ui";

interface VersionEntry {
  version: string;
  time?: string;
  channel?: string;
  installable?: boolean;
}

export function DownloadsPage() {
  const [versions, setVersions] = useState<VersionEntry[] | null>(null);
  const [extra, setExtra] = useState<Record<string, unknown>>({});
  const [error, setError] = useState<unknown>(null);

  useEffect(() => {
    versionsApi.list()
      .then((answer) => {
        const body = answer as Record<string, unknown>;
        setVersions(Array.isArray(body.versions) ? body.versions as VersionEntry[] : []);
        setExtra(body);
      })
      .catch(setError);
  }, []);

  return (
    <div className="page">
      <div className="page-head">
        <h1>下载</h1>
        <span className="hint">来自 npm 的真实版本列表；下载源可在「设置 → 下载源」切换。</span>
      </div>
      {error != null && <ErrorNote error={error} />}
      {!versions && !error && <Spinner label="拉取版本列表…" />}

      {versions && (
        <>
          {typeof extra.registry === "string" && (
            <p className="hint">当前源：<code>{extra.registry}</code></p>
          )}
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr><th>版本</th><th>通道</th><th>发布时间</th><th>可安装</th></tr>
              </thead>
              <tbody>
                {versions.map((entry) => (
                  <tr key={entry.version}>
                    <td><strong>{entry.version}</strong></td>
                    <td>{entry.channel ?? "—"}</td>
                    <td>{entry.time ?? "—"}</td>
                    <td>
                      {entry.installable === false
                        ? <span className="badge badge-bad">过旧</span>
                        : <span className="badge badge-ok">可安装</span>}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </>
      )}
    </div>
  );
}
